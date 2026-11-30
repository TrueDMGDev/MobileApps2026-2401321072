package com.truedmgdev.deckline.data.remote

import com.google.gson.JsonObject

class ActionFailure(val code: String, val ambiguous: Boolean = false) : java.io.IOException(code)
data class AgentAction(
    val id: String,
    val name: String,
    val description: String,
    val type: String,
    val enabled: Boolean,
    val confirmation: Boolean,
    val availability: String,
    val timeoutSeconds: Int
)
data class ActionExecution(
    val id: String,
    val requestId: String,
    val actionId: String,
    val state: String
)
interface ActionGateway : AutoCloseable {
    suspend fun actions(): List<AgentAction>
    suspend fun confirmation(id: String, request: String): String
    suspend fun execute(id: String, request: String, confirmation: String?): ActionExecution
    suspend fun execution(id: String): ActionExecution
}
object ActionCodec {
    private val id = Regex("[A-Za-z0-9_.-]{1,64}")
    private val states =
        setOf(
            "accepted",
            "running",
            "completed",
            "launched",
            "failed",
            "timed_out",
            "canceled",
            "unknown"
        )
    private fun JsonObject.text(key: String, max: Int = 256): String {
        val field = get(key).asJsonPrimitive
        require(field.isString)
        return field.asString.also { require(it.length <= max && it.none(Char::isISOControl)) }
    }
    private fun JsonObject.flag(key: String): Boolean = get(key).asJsonPrimitive.let {
        require(it.isBoolean)
        it.asBoolean
    }
    fun actions(text: String): List<AgentAction> = parse {
        val array = ApiCodec.objectFrom(text).getAsJsonArray("actions")
        require(array.size() <= 128)
        array.map {
            val a = it.asJsonObject
            AgentAction(
                a.text("id", 64).also { value -> require(id.matches(value)) },
                a.text("name", 64),
                a.text("description"),
                a.text("type", 32),
                a.flag("enabled"),
                a.flag("confirmation"),
                a.text("availability", 64),
                a.get("timeoutSeconds").asInt.also { value -> require(value in 1..60) }
            )
        }.also { require(it.map(AgentAction::id).distinct().size == it.size) }
    }
    fun execution(text: String): ActionExecution = parse {
        val a = ApiCodec.objectFrom(text)
        ActionExecution(
            a.text("id", 64).also { require(id.matches(it)) },
            a.text("requestId", 36).also {
                require(Regex("[a-f0-9-]{36}").matches(it))
            },
            a.text("actionId", 64).also { require(id.matches(it)) },
            a.text("state", 32).also { require(it in states) }
        )
    }
    fun confirmation(text: String): String = parse {
        ApiCodec.objectFrom(text).text("token", 43).also {
            require(Regex("[A-Za-z0-9_-]{43}").matches(it))
        }
    }
    fun error(text: String, status: Int): String = runCatching {
        ApiCodec.objectFrom(text).getAsJsonObject("error").text("code", 64).also {
            require(
                it in setOf(
                    "invalid_request", "action_unauthorized", "execution_unknown", "action_busy",
                    "action_limited", "action_unavailable",
                    "action_disabled", "confirmation_required",
                    "confirmation_not_required", "request_conflict", "unsupported", "unauthorized"
                )
            )
        }
    }.getOrDefault(
        if (status == 403 ||
            status == 401
        ) {
            "action_unauthorized"
        } else {
            "result_unknown"
        }
    )
    private inline fun <T> parse(block: () -> T): T = try {
        block()
    } catch (_: Exception) {
        throw ActionFailure("invalid_response")
    }
}

data class ActionContext(
    val device: com.truedmgdev.deckline.domain.model.Device,
    val epoch: Long,
    val capabilities: Set<String>,
    // Credential AAD remains bound to the saved primary, not a selected transport.
    val credentialDevice: com.truedmgdev.deckline.domain.model.Device = device
)
