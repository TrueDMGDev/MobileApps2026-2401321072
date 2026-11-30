package com.truedmgdev.deckline.data.local

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.truedmgdev.deckline.domain.Validation
import com.truedmgdev.deckline.domain.model.Accent
import com.truedmgdev.deckline.domain.model.IconKey
import com.truedmgdev.deckline.domain.model.MediaKind
import com.truedmgdev.deckline.domain.model.MetricKey
import com.truedmgdev.deckline.domain.model.MetricStyle
import com.truedmgdev.deckline.domain.model.WidgetConfig
import java.io.StringReader

/**
 * Explicit versioned codec: no reflective polymorphism or serialization of arbitrary class
 * names.
 */
object WidgetConfigCodec {
    fun kind(config: WidgetConfig): String = when (config) {
        is WidgetConfig.Metric -> "metric"
        is WidgetConfig.Action -> "action"
        is WidgetConfig.Media -> "media"
        WidgetConfig.Unsupported -> "unsupported"
    }
    fun encode(config: WidgetConfig): String {
        Validation.config(config)
        return JsonObject().apply {
            addProperty("version", 1)
            when (config) {
                is WidgetConfig.Metric -> {
                    addProperty("metric", config.key.name)
                    addProperty("presentation", config.style.name)
                    config.gpuId?.let { addProperty("gpuId", it) }
                }

                is WidgetConfig.Action -> {
                    addProperty("actionId", config.actionId)
                    addProperty("icon", config.icon.name)
                    addProperty("accent", config.accent.name)
                }

                is WidgetConfig.Media -> {
                    config.playerId?.let { addProperty("playerId", it) }
                    addProperty("showVolume", config.showVolume)
                    addProperty("mediaKind", config.mediaKind.name)
                    config.targetId?.let { addProperty("targetId", it) }
                    addProperty("icon", config.icon.name)
                    addProperty("accent", config.accent.name)
                }

                WidgetConfig.Unsupported -> error("Unsupported configuration")
            }
        }.toString()
    }
    fun decode(kind: String, json: String): WidgetConfig = runCatching {
        require(json.length <= 8192)
        val reader = JsonReader(StringReader(json)).apply { strictness = Strictness.STRICT }
        val obj = JsonParser.parseReader(reader).asJsonObject
        val version = obj.get("version").asJsonPrimitive
        require(version.isNumber && version.asString == "1")
        val config = when (kind) {
            "metric" -> WidgetConfig.Metric(
                MetricKey.valueOf(obj.requiredString("metric")),
                MetricStyle.valueOf(obj.requiredString("presentation")),
                obj.optionalString("gpuId")
            )

            "action" -> WidgetConfig.Action(
                obj.requiredString("actionId"),
                IconKey.valueOf(obj.requiredString("icon")),
                Accent.valueOf(obj.requiredString("accent"))
            )

            "media" -> WidgetConfig.Media(
                obj.optionalString("playerId"),
                obj.get("showVolume").asJsonPrimitive.let {
                    require(it.isBoolean)
                    it.asBoolean
                },
                obj.optionalString("mediaKind")?.let(MediaKind::valueOf) ?: MediaKind.NOW_PLAYING,
                obj.optionalString("targetId"),
                obj.optionalString("icon")?.let(IconKey::valueOf) ?: IconKey.MUSIC,
                obj.optionalString("accent")?.let(Accent::valueOf) ?: Accent.LAVENDER
            )

            else -> WidgetConfig.Unsupported
        }
        Validation.config(config)
        config
    }.getOrDefault(WidgetConfig.Unsupported)
    private fun JsonObject.requiredString(key: String): String = get(key).asJsonPrimitive.let {
        require(it.isString)
        it.asString
    }
    private fun JsonObject.optionalString(key: String): String? =
        if (has(key)) requiredString(key) else null
}
