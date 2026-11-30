package com.truedmgdev.deckline.data.repository

import com.google.gson.JsonObject
import com.truedmgdev.deckline.data.remote.ActionContext
import com.truedmgdev.deckline.data.remote.ActionFailure
import com.truedmgdev.deckline.data.remote.AgentTransport
import com.truedmgdev.deckline.data.remote.AudioSnapshot
import com.truedmgdev.deckline.data.remote.AudioTarget
import com.truedmgdev.deckline.data.remote.ConnectionRepository
import com.truedmgdev.deckline.data.remote.MediaGateway
import com.truedmgdev.deckline.data.remote.MediaPlayer
import com.truedmgdev.deckline.data.remote.MediaSnapshot
import com.truedmgdev.deckline.data.security.CredentialStore
import com.truedmgdev.deckline.domain.model.MediaKind
import com.truedmgdev.deckline.domain.model.WidgetConfig
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

data class MediaUiState(
    val context: ActionContext? = null,
    val media: MediaSnapshot? = null,
    val audio: AudioSnapshot? = null,
    val mediaError: String? = "offline",
    val audioError: String? = "offline",
    val busy: Boolean = false,
    val feedback: Map<String, String> = emptyMap()
) {
    fun player(config: WidgetConfig.Media): MediaPlayer? = media?.players?.firstOrNull {
        it.id == (config.playerId ?: media.active)
    }
    fun target(config: WidgetConfig.Media): AudioTarget? {
        val reference =
            config.targetId
                ?: if (config.mediaKind in setOf(MediaKind.MICROPHONE, MediaKind.INPUT_DEVICE)) {
                    "default.input"
                } else {
                    "default.output"
                }
        val id = when (reference) {
            "default.output" -> audio?.defaultOutput
            "default.input" -> audio?.defaultInput
            else -> reference
        }
        return audio?.targets?.firstOrNull { it.id == id }
    }
}
open class MediaController(
    private val target: () -> ActionContext?,
    private val open: suspend (ActionContext) -> MediaGateway,
    private val worker: CoroutineDispatcher = Dispatchers.Unconfined,
    private val uuid: () -> String = { UUID.randomUUID().toString() },
    private val now: () -> Long = System::currentTimeMillis
) {
    private val mutable = MutableStateFlow(MediaUiState())
    val state = mutable.asStateFlow()
    protected val consumers = mutable.subscriptionCount
    private val read = Mutex()
    private val command = Mutex()
    private val feedbackAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private fun pruneFeedback() {
        val expired = feedbackAt.filterValues { now() - it >= 10000 }.keys
        expired.forEach { feedbackAt.remove(it) }
        mutable.update { it.copy(feedback = it.feedback - expired) }
    }
    fun offline() {
        mutable.update {
            it.copy(
                context = null,
                media = null,
                audio = null,
                mediaError = "offline",
                audioError = "offline",
                busy = false
            )
        }
    }
    suspend fun refresh() {
        pruneFeedback()
        val context = target() ?: return offline()
        if (!read.tryLock()) return
        try {
            if (mutable.value.context?.device?.id !=
                context.device.id
            ) {
                mutable.value = MediaUiState()
            }
            if (mutable.value.context != context) {
                mutable.update {
                    it.copy(
                        context = context,
                        media = null,
                        audio = null,
                        mediaError = "loading",
                        audioError = "loading"
                    )
                }
            }
            var media: MediaSnapshot? = null
            var audio: AudioSnapshot? = null
            var mediaError: String? = "unsupported"
            var audioError: String? = "unsupported"
            if (context.capabilities.any { it == "media.v1" || it == "audio.v1" }) {
                withContext(worker) {
                    open(context).use { gateway ->
                        if ("media.v1" in context.capabilities) {
                            try {
                                media = gateway.media()
                                mediaError = null
                            } catch (
                                e: Exception
                            ) {
                                if (e is CancellationException) throw e
                                mediaError = failure(e)
                            }
                        }
                        if ("audio.v1" in context.capabilities) {
                            try {
                                audio = gateway.audio()
                                audioError = null
                            } catch (
                                e: Exception
                            ) {
                                if (e is CancellationException) throw e
                                audioError = failure(e)
                            }
                        }
                    }
                }
            }
            if (target() == context) {
                mutable.update {
                    it.copy(
                        context = context,
                        media = media,
                        audio = audio,
                        mediaError = mediaError,
                        audioError = audioError
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (target() == context) {
                mutable.update {
                    it.copy(
                        context = context,
                        media = null,
                        audio = null,
                        mediaError = failure(e),
                        audioError = failure(e)
                    )
                }
            }
        } finally {
            read.unlock()
        }
    }
    suspend fun control(context: ActionContext, domain: String, body: JsonObject) {
        if (!command.tryLock()) return
        val id = body.get("target")?.asString ?: ""
        var sent = false
        try {
            require(domain in setOf("media", "audio"))
            if (target() != context ||
                mutable.value.context != context
            ) {
                throw ActionFailure("offline")
            }
            if ("$domain.v1" !in context.capabilities) throw ActionFailure("unsupported")
            mutable.update { it.copy(busy = true, feedback = bounded(it.feedback, id, "pending")) }
            val request = body.deepCopy().apply { addProperty("requestId", uuid()) }
            withContext(worker) {
                open(context).use {
                    if (target() != context) throw ActionFailure("offline")
                    sent = true
                    val result = it.control(domain, request)
                    require(result.requestId == request.get("requestId").asString)
                    if (target() != context) throw ActionFailure("unknown_outcome", true)
                    feedback(context, id, result.status)
                }
            }
        } catch (e: CancellationException) {
            if (sent) feedback(context, id, "unknown_outcome")
            throw e
        } catch (e: Exception) {
            val code = if (sent && (
                    e !is ActionFailure || e.ambiguous ||
                        e.code in setOf("result_unknown", "invalid_response", "unknown_outcome")
                    )
            ) {
                "unknown_outcome"
            } else {
                failure(e)
            }
            feedback(context, id, code)
        } finally {
            mutable.update { it.copy(busy = false) }
            command.unlock()
        }
        if (target() == context) refresh()
    }
    private fun feedback(context: ActionContext, id: String, status: String) {
        if (mutable.value.context?.device?.id == context.device.id) {
            mutable.update {
                it.copy(feedback = bounded(it.feedback, id, status))
            }
        }
    }
    private fun bounded(map: Map<String, String>, id: String, value: String): Map<String, String> =
        map.toMutableMap().apply {
            if (size >= 64 && id !in this) {
                val first = keys.first()
                remove(first)
                feedbackAt.remove(first)
            }
            if (feedbackAt.size >= 64 && !feedbackAt.containsKey(id)) {
                feedbackAt.keys.firstOrNull()?.let { feedbackAt.remove(it) }
            }
            feedbackAt[id] = now()
            put(id, value)
        }
    private fun failure(e: Exception) = (e as? ActionFailure)?.let {
        if (it.ambiguous) "unknown_outcome" else it.code
    } ?: "backend_unavailable"
}

@Singleton
class MediaRepository @Inject constructor(
    private val connection: ConnectionRepository,
    private val credentials: CredentialStore
) : MediaController(
    { connection.actionContext() },
    { context ->
        AgentTransport(
            context.device,
            credentials.load(context.credentialDevice) ?: throw ActionFailure("offline")
        )
    },
    Dispatchers.IO
) {
    suspend fun artwork(context: ActionContext, player: String, id: String): ByteArray =
        withContext(Dispatchers.IO) {
            if (connection.actionContext() != context) throw ActionFailure("offline")
            AgentTransport(
                context.device,
                credentials.load(context.credentialDevice)
                    ?: throw ActionFailure("offline")
            ).use { gateway ->
                gateway.artwork(player, id).also {
                    if (connection.actionContext() != context) throw ActionFailure("offline")
                }
            }
        }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    init {
        scope.launch {
            connection.state.map {
                listOf(it.deviceId, it.status, it.stale, it.activeEndpoint, it.connectionPath)
            }.distinctUntilChanged().combine(consumers) { connection, count ->
                connection to (count > 0)
            }.distinctUntilChanged().collectLatest { (_, observed) ->
                val context = connection.actionContext()
                if (context == null || !observed) {
                    offline()
                } else {
                    while (connection.actionContext() == context) {
                        refresh()
                        delay(2000)
                    }
                }
            }
        }
    }
}
