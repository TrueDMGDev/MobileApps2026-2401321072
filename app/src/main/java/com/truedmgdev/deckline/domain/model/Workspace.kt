package com.truedmgdev.deckline.domain.model

import java.io.Serializable

data class Endpoint(
    val id: String,
    val host: String,
    val port: Int,
    val label: String,
    val priority: Int = 0,
    val transport: String = "direct",
    val verified: Boolean = false
)
enum class ConnectionMode { AUTO, DIRECT, RELAY }
data class RelayEndpoint(
    val id: String,
    val url: String,
    val route: String,
    val tlsEndpoint: String,
    val verified: Boolean = false,
    val priority: Int = 0
)
data class Device(
    val id: String,
    val name: String,
    val host: String,
    val port: Int,
    val agentId: String? = null,
    val fingerprint: String? = null,
    val agentName: String? = null,
    val hardware: String? = null,
    val credentialKind: String? = null,
    val lastConnected: Long? = null,
    val endpoints: List<Endpoint> = emptyList(),
    val relays: List<RelayEndpoint> = emptyList(),
    val connectionMode: ConnectionMode = ConnectionMode.AUTO,
    val selectedRelay: RelayEndpoint? = null,
    val fastDirect: Boolean = false
)
data class Dashboard(val id: String, val deviceId: String, val name: String, val sortOrder: Int)
data class Widget(
    val id: String,
    val dashboardId: String,
    val title: String,
    val sortOrder: Int,
    val span: Int,
    val config: WidgetConfig
)
data class Workspace(
    val devices: List<Device> = emptyList(),
    val dashboards: List<Dashboard> = emptyList(),
    val widgets: List<Widget> = emptyList()
)
enum class MetricKey {
    CPU_USAGE,
    CPU_TEMPERATURE,
    GPU_USAGE,
    GPU_TEMPERATURE,
    RAM_USAGE,
    VRAM_USAGE,
    NETWORK_DOWNLOAD,
    NETWORK_UPLOAD
}
enum class MetricStyle { NUMERIC, BAR, GAUGE, GRAPH }
enum class IconKey { TERMINAL, GAME, LOCK, FOLDER, MUSIC, POWER }
enum class Accent { LAVENDER, BLUE, GREEN, AMBER, PINK, GRAY }
enum class MediaKind {
    NOW_PLAYING,
    PLAYBACK,
    VOLUME,
    MUTE,
    MICROPHONE,
    OUTPUT_DEVICE,
    INPUT_DEVICE
}
enum class ThemeChoice { SYSTEM, LIGHT, DARK }
sealed interface WidgetConfig {
    data class Metric(val key: MetricKey, val style: MetricStyle, val gpuId: String? = null) :
        WidgetConfig
    data class Action(val actionId: String, val icon: IconKey, val accent: Accent) : WidgetConfig
    data class Media(
        val playerId: String? = null,
        val showVolume: Boolean = true,
        val mediaKind: MediaKind = MediaKind.NOW_PLAYING,
        val targetId: String? = null,
        val icon: IconKey = IconKey.MUSIC,
        val accent: Accent = Accent.LAVENDER
    ) : WidgetConfig
    data object Unsupported : WidgetConfig
}
data class UserPreferences(
    val immersive: Boolean = true,
    val theme: ThemeChoice = ThemeChoice.SYSTEM,
    val deviceId: String? = null,
    val dashboardId: String? = null
)
data class Selection(val device: Device?, val dashboard: Dashboard?)

/**
 * Stable fallback uses the same ordered snapshot as the UI; invalid cross-device IDs cannot
 * leak through.
 */
fun resolveSelection(workspace: Workspace, preferences: UserPreferences): Selection {
    val device =
        workspace.devices.find { it.id == preferences.deviceId } ?: workspace.devices.firstOrNull()
    val dashboards = workspace.dashboards.filter { it.deviceId == device?.id }
    return Selection(
        device,
        dashboards.find { it.id == preferences.dashboardId } ?: dashboards.firstOrNull()
    )
}

fun <T> moveItem(items: List<T>, index: Int, delta: Int): List<T> {
    require(delta == -1 || delta == 1)
    require(index in items.indices)
    val target = index + delta
    if (target !in items.indices) return items
    return items.toMutableList().apply { add(target, removeAt(index)) }
}

/**
 * Small serializable draft lets SavedStateHandle retain an unsaved form across
 * recreation/process death.
 */
data class EditorDraft(
    val kind: String,
    val id: String? = null,
    val parentId: String? = null,
    val title: String = "",
    val host: String = "",
    val port: String = "8765",
    val category: Int = 0,
    val metric: Int = 0,
    val presentation: Int = 0,
    val reference: String = "",
    val gpuId: String = "",
    val icon: Int = 0,
    val accent: Int = 0,
    val fullWidth: Boolean = false,
    val volume: Boolean = true,
    val mediaKind: Int = 0
) : Serializable {
    fun widgetConfig(): WidgetConfig = when (category) {
        0 -> WidgetConfig.Metric(
            MetricKey.entries[metric],
            MetricStyle.entries[presentation],
            gpuId.trim().ifEmpty {
                null
            }
        )

        1 -> WidgetConfig.Action(reference.trim(), IconKey.entries[icon], Accent.entries[accent])

        else -> WidgetConfig.Media(
            reference.trim().ifEmpty { null }.takeIf { mediaKind <= 1 },
            volume,
            MediaKind.entries[mediaKind],
            reference.trim().ifEmpty { null }.takeIf { mediaKind > 1 },
            IconKey.entries[icon],
            Accent.entries[accent]
        )
    }
}
