package com.truedmgdev.deckline.data.remote

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.StringReader
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

class RemoteFailure(val kind: FailureKind) : java.io.IOException(kind.name)
enum class FailureKind {
    RELAY_DENIED,
    AGENT_OFFLINE,
    RELAY_BUSY,
    RELAY_UNREACHABLE,
    AUTHENTICATION,
    CERTIFICATE,
    IDENTITY,
    INCOMPATIBLE_API,
    UNREACHABLE,
    MALFORMED,
    PERMISSION,
    CREDENTIALS
}

object ApiCodec {
    fun objectFrom(text: String): JsonObject {
        if (text.length > 65536) throw RemoteFailure(FailureKind.MALFORMED)
        return try {
            val reader = JsonReader(StringReader(text)).apply { strictness = Strictness.STRICT }
            val obj = JsonParser.parseReader(reader).asJsonObject
            require(reader.peek() == JsonToken.END_DOCUMENT)
            obj
        } catch (_: Exception) {
            throw RemoteFailure(FailureKind.MALFORMED)
        }
    }
    private fun JsonObject.string(name: String): String {
        val p = get(name)?.asJsonPrimitive ?: error("missing field")
        require(p.isString && p.asString.length <= 256)
        return p.asString
    }
    private fun JsonObject.number(name: String, max: Double = 1e18, min: Double = 0.0): Double? {
        val element = get(name) ?: return null
        if (element.isJsonNull) return null
        val p = element.asJsonPrimitive
        require(p.isNumber)
        return p.asDouble.also { require(it.isFinite() && it in min..max) }
    }
    private fun JsonObject.version() {
        val p = get("apiVersion")?.asJsonPrimitive ?: error("missing API version")
        require(p.isNumber)
        if (p.asString != "1") throw RemoteFailure(FailureKind.INCOMPATIBLE_API)
    }
    private fun JsonObject.gpus(): List<GPUReading> {
        val items = getAsJsonArray("gpus") ?: error("missing GPUs")
        require(items.size() <= 16)
        val result = items.map { element ->
            val g = element.asJsonObject
            GPUReading(
                g.string("id"),
                g.string("name"),
                g.number("usagePercent", 100.0),
                g.number("temperatureC", 200.0, -50.0),
                g.number("hotspotTemperatureC", 200.0, -50.0),
                g.number("vramUsedBytes"),
                g.number("vramTotalBytes"),
                g.number("vramUsagePercent", 100.0)
            )
        }
        require(result.map { it.id }.distinct().size == result.size)
        return result
    }
    private inline fun <T> parse(text: String, block: (JsonObject) -> T): T = try {
        block(objectFrom(text))
    } catch (
        e: RemoteFailure
    ) {
        throw e
    } catch (_: Exception) {
        throw RemoteFailure(FailureKind.MALFORMED)
    }
    fun info(text: String): AgentInfo = parse(text) { o ->
        o.version()
        val caps = o.getAsJsonArray("capabilities")
        require(caps != null && caps.size() <= 32)
        val capabilities = caps.map {
            require(it.asJsonPrimitive.isString)
            it.asString.also { s -> require(s.length <= 64) }
        }
        AgentInfo(
            o.string(
                "id"
            ),
            o.string(
                "name"
            ),
            o.string(
                "version"
            ),
            1, o.string("os"), o.string("cpuModel"), capabilities, o.gpus(),
            o.get("networkInterface")?.takeUnless {
                it.isJsonNull
            }?.asString
        )
    }
    fun telemetry(text: String): Telemetry = parse(text) { o ->
        o.version()
        require(o.string("type") == "telemetry")
        val timestamp = o.string("timestamp")
        require(
            timestamp.matches(Regex("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d{1,9})?Z"))
        )
        val normalized = timestamp.substringBefore('.').removeSuffix("Z") + "Z"
        val date =
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT).apply {
                timeZone =
                    TimeZone.getTimeZone("UTC")
                isLenient = false
            }.parse(normalized)
                ?: error("timestamp")
        val millis =
            timestamp.substringAfter(
                '.',
                ""
            ).removeSuffix("Z").take(3).padEnd(3, '0').toLongOrNull()
                ?: 0
        Telemetry(
            date.time + millis,
            o.number(
                "cpuUsagePercent",
                100.0
            ),
            o.number(
                "cpuTemperatureC",
                200.0,
                -50.0
            ),
            o.number(
                "memoryUsedBytes"
            ),
            o.number(
                "memoryTotalBytes"
            ),
            o.number(
                "memoryAvailableBytes"
            ),
            o.number(
                "memoryUsagePercent",
                100.0
            ),
            o.number(
                "networkDownloadBytesPerSecond"
            ),
            o.number("networkUploadBytesPerSecond"), o.gpus()
        )
    }
}
