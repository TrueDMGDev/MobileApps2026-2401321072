package com.truedmgdev.deckline.data.remote

import com.google.gson.JsonObject

data class MediaPlayer(
    val id: String,
    val instance: String,
    val name: String,
    val playback: String,
    val title: String,
    val artist: String,
    val album: String,
    val trackId: String,
    val durationMs: Long?,
    val positionMs: Long?,
    val controls: Set<String>,
    val shuffle: Boolean?,
    val repeat: String?,
    val volume: Double?,
    val artwork: String?
)
data class AudioTarget(
    val id: String,
    val kind: String,
    val name: String,
    val volume: Double,
    val mute: Boolean,
    val amplified: Boolean,
    val controls: Set<String>
)
data class MediaSnapshot(val players: List<MediaPlayer>, val active: String)
data class AudioSnapshot(
    val targets: List<AudioTarget>,
    val defaultOutput: String,
    val defaultInput: String
)
data class ControlReceipt(val requestId: String, val status: String)
interface MediaGateway : AutoCloseable {
    suspend fun media(): MediaSnapshot
    suspend fun audio(): AudioSnapshot
    suspend fun control(domain: String, body: JsonObject): ControlReceipt
    suspend fun artwork(player: String, id: String): ByteArray
}
object MediaCodec {
    private val id = Regex("[A-Za-z0-9_.-]{1,64}")
    private fun JsonObject.text(key: String, max: Int = 256): String =
        get(key).asJsonPrimitive.let {
            require(it.isString)
            it.asString.also { value ->
                require(value.length <= max && value.none(Char::isISOControl))
            }
        }
    private fun JsonObject.identity(key: String, empty: Boolean = false): String =
        text(key, 64).also {
            require((empty && it.isEmpty()) || id.matches(it))
        }
    private fun JsonObject.flag(key: String): Boolean = get(key).asJsonPrimitive.let {
        require(it.isBoolean)
        it.asBoolean
    }
    private fun JsonObject.number(key: String, max: Double): Double? {
        val value = get(key) ?: return null
        if (value.isJsonNull) return null
        val primitive = value.asJsonPrimitive
        require(primitive.isNumber)
        return primitive.asDouble.also { require(it.isFinite() && it in 0.0..max) }
    }
    private fun JsonObject.controls(): Set<String> {
        val a = getAsJsonArray("controls")
        require(a.size() <= 12)
        val values = a.map {
            require(it.asJsonPrimitive.isString)
            it.asString
        }
        require(values.distinct().size == values.size)
        require(
            values.all {
                it in setOf(
                    "play", "pause", "play_pause", "stop", "next", "previous", "seek",
                    "shuffle", "repeat", "volume", "mute", "default"
                )
            }
        )
        return values.toSet()
    }
    fun media(raw: String): MediaSnapshot = parse {
        val o = ApiCodec.objectFrom(raw)
        val list = o.getAsJsonArray("players")
        require(list.size() <= 8)
        val players = list.map { element ->
            val p = element.asJsonObject
            MediaPlayer(
                p.identity("id"), p.identity("instance"), p.text("name", 64),
                p.text("playback", 16).also {
                    require(it in setOf("Playing", "Paused", "Stopped"))
                },
                p.text("title"), p.text("artist"), p.text("album"), p.identity("trackId", true),
                p.number("durationMs", 604800000.0)?.toLong(),
                p.number("positionMs", 604800000.0)?.toLong(), p.controls(),
                p.get("shuffle")?.takeUnless { it.isJsonNull }?.let { p.flag("shuffle") },
                p.get("repeat")?.takeUnless { it.isJsonNull }?.let {
                    p.text("repeat", 16).also { require(it in setOf("None", "Track", "Playlist")) }
                },
                p.number("volume", 100.0),
                if (p.has("artwork")) p.identity("artwork") else null
            )
        }
        require(players.map { it.id }.distinct().size == players.size)
        val active = o.identity("active", true)
        require(active.isEmpty() || players.any { it.id == active })
        MediaSnapshot(players, active)
    }
    fun audio(raw: String): AudioSnapshot = parse {
        val o = ApiCodec.objectFrom(raw)
        val list = o.getAsJsonArray("targets")
        require(list.size() <= 64)
        val targets = list.map {
            val a = it.asJsonObject
            AudioTarget(
                a.identity("id"),
                a.text("kind", 16).also { value ->
                    require(value in setOf("input", "output", "stream"))
                },
                a.text("name", 128),
                requireNotNull(a.number("volume", 100.0)),
                a.flag("mute"),
                a.flag("amplified"),
                a.controls()
            )
        }
        require(targets.map { it.id }.distinct().size == targets.size)
        val output = o.identity("defaultOutput", true)
        val input = o.identity("defaultInput", true)
        require(output.isEmpty() || targets.any { it.id == output && it.kind == "output" })
        require(input.isEmpty() || targets.any { it.id == input && it.kind == "input" })
        AudioSnapshot(targets, output, input)
    }
    val errors = setOf(
        "permission_denied", "invalid_request", "unsupported", "player_unavailable",
        "target_unavailable", "stale_target", "request_conflict", "control_busy", "control_limited",
        "backend_failure", "backend_unavailable", "unknown_outcome"
    )
    fun receipt(raw: String): ControlReceipt = parse {
        val o = ApiCodec.objectFrom(raw)
        ControlReceipt(
            o.text("requestId", 36).also {
                require(Regex("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}").matches(it))
            },
            o.text("status", 32).also { require(it == "accepted" || it in errors) }
        )
    }
    fun error(raw: String): String = runCatching {
        ApiCodec.objectFrom(raw).getAsJsonObject("error").text("code", 32).also {
            require(it in errors)
        }
    }.getOrDefault("unknown_outcome")
    private inline fun <T> parse(block: () -> T): T = try {
        block()
    } catch (_: Exception) {
        throw ActionFailure("invalid_response")
    }
}
