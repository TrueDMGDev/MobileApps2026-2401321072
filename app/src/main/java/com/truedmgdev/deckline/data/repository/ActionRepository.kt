package com.truedmgdev.deckline.data.repository

import com.truedmgdev.deckline.data.remote.ActionContext
import com.truedmgdev.deckline.data.remote.ActionExecution
import com.truedmgdev.deckline.data.remote.ActionFailure
import com.truedmgdev.deckline.data.remote.ActionGateway
import com.truedmgdev.deckline.data.remote.AgentAction
import com.truedmgdev.deckline.data.remote.AgentTransport
import com.truedmgdev.deckline.data.remote.ConnectionRepository
import com.truedmgdev.deckline.data.security.CredentialStore
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

data class ActionFeedback(val state: String, val at: Long)
data class ActionPrompt(
    val context: ActionContext,
    val action: AgentAction,
    val request: String,
    val uncertain: Boolean
)
data class ActionState(
    val deviceId: String? = null,
    val catalog: List<AgentAction> = emptyList(),
    val loading: Boolean = false,
    val error: String? = "offline",
    val busy: Boolean = false,
    val prompt: ActionPrompt? = null,
    val feedback: Map<String, ActionFeedback> = emptyMap()
)

/** One explicit POST on one authenticated transport. Never queues/retries/falls back. */
open class ActionController(
    private val target: () -> ActionContext?,
    private val open: suspend (ActionContext) -> ActionGateway,
    private val now: () -> Long = System::currentTimeMillis,
    private val newRequest: () -> String = { UUID.randomUUID().toString() },
    private val transportDispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.Unconfined
) {
    private val mutable = MutableStateFlow(ActionState())
    val state = mutable.asStateFlow()
    private val operation = Mutex()
    private val discovery = Mutex()
    fun offline(deviceId: String?) {
        mutable.value = if (mutable.value.deviceId == deviceId) {
            mutable.value.copy(error = "offline", loading = false, prompt = null, busy = false)
        } else {
            ActionState(deviceId)
        }
    }
    private suspend fun <T> gateway(
        context: ActionContext,
        block: suspend (ActionGateway) -> T
    ): T = withContext(transportDispatcher) { open(context).use { block(it) } }
    suspend fun refresh() {
        val context = target() ?: return offline(mutable.value.deviceId)
        if (!discovery.tryLock()) return
        try {
            if (mutable.value.deviceId !=
                context.device.id
            ) {
                mutable.value = ActionState(context.device.id)
            }
            if ("actions.v1" !in context.capabilities) {
                mutable.value = mutable.value.copy(error = "unsupported", catalog = emptyList())
                return
            }
            mutable.value = mutable.value.copy(loading = true)
            val catalog = gateway(context) { it.actions() }
            if (target() ==
                context
            ) {
                mutable.value = mutable.value.copy(catalog = catalog, error = null)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (target() == context) mutable.value = mutable.value.copy(error = failure(e))
        } finally {
            mutable.value = mutable.value.copy(loading = false)
            discovery.unlock()
        }
    }
    suspend fun activate(id: String) {
        if (!operation.tryLock()) return
        var context: ActionContext? = null
        try {
            if (mutable.value.busy) return
            context = requireTarget()
            requireSupported(context)
            mutable.value = mutable.value.copy(deviceId = context.device.id, busy = true)
            val action = gateway(context) { it.actions() }.firstOrNull { it.id == id }
                ?: throw ActionFailure("action_unavailable")
            if (!action.enabled ||
                action.availability != "available"
            ) {
                throw ActionFailure("action_unavailable")
            }
            val request = newRequest()
            val uncertain = mutable.value.feedback[id]?.state == "unknown"
            if (action.confirmation || uncertain) {
                mutable.value =
                    mutable.value.copy(prompt = ActionPrompt(context, action, request, uncertain))
                feedback(context, id, "confirmation_required")
            } else {
                perform(context, action, request)
            }
        } catch (e: CancellationException) {
            context?.let { feedback(it, id, "unknown") }
            throw e
        } catch (e: Exception) {
            if (context !=
                null
            ) {
                feedback(context, id, failure(e))
            } else {
                mutable.value =
                    mutable.value.copy(error = failure(e))
            }
        } finally {
            if (mutable.value.prompt == null) mutable.value = mutable.value.copy(busy = false)
            operation.unlock()
        }
    }
    fun cancelConfirmation() {
        val prompt = mutable.value.prompt ?: return
        feedback(prompt.context, prompt.action.id, "available")
        mutable.value = mutable.value.copy(prompt = null, busy = false)
    }
    suspend fun confirm() {
        if (!operation.tryLock()) return
        val prompt = mutable.value.prompt
        try {
            if (prompt == null) return
            mutable.value = mutable.value.copy(prompt = null)
            perform(prompt.context, prompt.action, prompt.request)
        } catch (e: CancellationException) {
            prompt?.let { feedback(it.context, it.action.id, "unknown") }
            throw e
        } catch (e: Exception) {
            prompt?.let { feedback(it.context, it.action.id, failure(e)) }
        } finally {
            mutable.value = mutable.value.copy(busy = false)
            operation.unlock()
        }
    }
    private fun requireTarget(): ActionContext = target() ?: throw ActionFailure("offline")
    private fun requireSupported(context: ActionContext) {
        if ("actions.v1" !in context.capabilities) throw ActionFailure("unsupported")
    }
    private suspend fun perform(context: ActionContext, action: AgentAction, request: String) {
        if (target() != context) throw ActionFailure("offline")
        feedback(context, action.id, "pending")
        var sent = false
        var acknowledged = false
        try {
            gateway(context) { gateway ->
                val confirmation = if (action.confirmation) {
                    gateway.confirmation(
                        action.id,
                        request
                    )
                } else {
                    null
                }
                if (target() != context) throw ActionFailure("offline")
                sent = true
                var result = gateway.execute(action.id, request, confirmation)
                acknowledged = true
                withTimeout(65000) {
                    while (true) {
                        require(result.requestId == request && result.actionId == action.id)
                        feedback(context, action.id, result.state)
                        if (result.state !in setOf("accepted", "running")) break
                        delay(350)
                        if (target() != context) throw ActionFailure("result_unknown", true)
                        val next = gateway.execution(result.id)
                        require(next.id == result.id)
                        result = next
                    }
                }
            }
        } catch (e: CancellationException) {
            if (sent) feedback(context, action.id, "unknown")
            throw e
        } catch (e: Exception) {
            val certainRejection =
                e is ActionFailure && !e.ambiguous &&
                    e.code !in setOf("result_unknown", "invalid_response", "execution_unknown")
            if (acknowledged ||
                (sent && !certainRejection)
            ) {
                throw ActionFailure("result_unknown", true)
            }
            throw e
        }
    }
    private fun feedback(context: ActionContext, id: String, status: String) {
        if (mutable.value.deviceId != context.device.id) return
        val recent = mutable.value.feedback.filterValues {
            now() - it.at < 10000 ||
                it.state == "unknown"
        }.toMutableMap()
        if (recent.size >= 128 && id !in recent) recent.remove(recent.keys.first())
        recent[id] = ActionFeedback(status, now())
        mutable.value = mutable.value.copy(feedback = recent)
    }
    private fun failure(e: Exception): String = when (e) {
        is ActionFailure -> if (e.ambiguous) "unknown" else e.code
        else -> "action_unavailable"
    }
}

@Singleton
class ActionRepository @Inject constructor(
    connection: ConnectionRepository,
    credentials: CredentialStore
) : ActionController(
    { connection.actionContext() },
    { context ->
        withContext(Dispatchers.IO) {
            AgentTransport(
                context.device,
                credentials.load(context.credentialDevice) ?: throw ActionFailure("offline")
            )
        }
    },
    transportDispatcher = Dispatchers.IO
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    init {
        scope.launch {
            connection.state.map {
                listOf(it.deviceId, it.status, it.stale, it.activeEndpoint, it.connectionPath)
            }.distinctUntilChanged().collect {
                if (connection.actionContext() ==
                    null
                ) {
                    offline(connection.state.value.deviceId)
                } else {
                    refresh()
                }
            }
        }
    }
}
