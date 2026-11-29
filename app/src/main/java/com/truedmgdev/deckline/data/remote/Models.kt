package com.truedmgdev.deckline.data.remote

import com.truedmgdev.deckline.domain.model.MetricKey
import com.truedmgdev.deckline.domain.model.WidgetConfig
import java.util.Locale

// Epoch times are used here so API 24 does not require java.time desugaring.
data class GPUReading(
    val id: String,
    val name: String,
    val usage: Double?,
    val temperature: Double?,
    val hotspot: Double?,
    val vramUsed: Double?,
    val vramTotal: Double?,
    val vramPercent: Double?
)
data class AgentInfo(
    val id: String,
    val name: String,
    val version: String,
    val apiVersion: Int,
    val os: String,
    val cpuModel: String,
    val capabilities: List<String>,
    val gpus: List<GPUReading>,
    val networkInterface: String?
)
data class Telemetry(
    val timestamp: Long,
    val cpu: Double?,
    val cpuTemperature: Double?,
    val memoryUsed: Double?,
    val memoryTotal: Double?,
    val memoryAvailable: Double?,
    val memoryPercent: Double?,
    val download: Double?,
    val upload: Double?,
    val gpus: List<GPUReading>
)
data class Observation(val at: Long, val value: Double?)
data class MetricReading(
    val value: Double?,
    val unit: String,
    val maximum: Double?,
    val percentage: Boolean
)

object Metrics {
    fun reading(config: WidgetConfig.Metric, sample: Telemetry?): MetricReading {
        val gpu = if (config.gpuId ==
            null
        ) {
            sample?.gpus?.firstOrNull()
        } else {
            sample?.gpus?.find { it.id == config.gpuId }
        }
        return when (config.key) {
            MetricKey.CPU_USAGE -> MetricReading(sample?.cpu, "%", 100.0, true)
            MetricKey.CPU_TEMPERATURE -> MetricReading(sample?.cpuTemperature, "°C", 110.0, false)
            MetricKey.GPU_USAGE -> MetricReading(gpu?.usage, "%", 100.0, true)
            MetricKey.GPU_TEMPERATURE -> MetricReading(gpu?.temperature, "°C", 110.0, false)
            MetricKey.RAM_USAGE -> MetricReading(sample?.memoryPercent, "%", 100.0, true)
            MetricKey.VRAM_USAGE -> MetricReading(gpu?.vramPercent, "%", 100.0, true)
            MetricKey.NETWORK_DOWNLOAD -> MetricReading(sample?.download, "B/s", null, false)
            MetricKey.NETWORK_UPLOAD -> MetricReading(sample?.upload, "B/s", null, false)
        }
    }
    fun formatted(reading: MetricReading): String? = reading.value?.let { value ->
        if (reading.unit == "B/s") {
            val scale = when {
                value >= 1048576 -> 1048576.0
                value >= 1024 -> 1024.0
                else -> 1.0
            }
            val unit = when (scale) {
                1048576.0 -> "MiB/s"
                1024.0 -> "KiB/s"
                else -> "B/s"
            }
            String.format(Locale.ROOT, "%.1f %s", value / scale, unit)
        } else {
            String.format(Locale.ROOT, "%.1f %s", value, reading.unit)
        }
    }
}
