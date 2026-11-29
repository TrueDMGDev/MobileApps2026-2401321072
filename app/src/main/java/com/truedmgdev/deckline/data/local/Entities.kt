package com.truedmgdev.deckline.data.local

import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.Relation

@Entity(tableName = "devices")
data class DeviceEntity(
    @PrimaryKey val id: String,
    val name: String,
    val host: String,
    val port: Int,
    val createdAt: Long,
    val updatedAt: Long,
    val agentId: String? = null,
    val fingerprint: String? = null,
    val agentName: String? = null,
    val hardware: String? = null,
    val credentialKind: String? = null,
    val lastConnected: Long? = null,
    @androidx.room.ColumnInfo(defaultValue = "'AUTO'") val connectionMode: String = "AUTO"
)

@Entity(
    tableName = "dashboards",
    foreignKeys = [
        ForeignKey(
            entity = DeviceEntity::class,
            parentColumns = ["id"],
            childColumns = ["deviceId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index("deviceId")]
)
data class DashboardEntity(
    @PrimaryKey val id: String,
    val deviceId: String,
    val name: String,
    val sortOrder: Int,
    val createdAt: Long,
    val updatedAt: Long
)

@Entity(
    tableName = "widgets",
    foreignKeys = [
        ForeignKey(
            entity = DashboardEntity::class,
            parentColumns = ["id"],
            childColumns = ["dashboardId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index("dashboardId")]
)
data class WidgetEntity(
    @PrimaryKey val id: String,
    val dashboardId: String,
    val kind: String,
    val title: String,
    val sortOrder: Int,
    val span: Int,
    val configJson: String,
    val createdAt: Long,
    val updatedAt: Long
)
data class DashboardWithWidgets(
    @Embedded val dashboard: DashboardEntity,
    @Relation(parentColumn = "id", entityColumn = "dashboardId") val widgets: List<WidgetEntity>
)
data class DeviceWorkspace(
    @Embedded val device: DeviceEntity,
    @Relation(
        entity = DashboardEntity::class,
        parentColumn = "id",
        entityColumn = "deviceId"
    ) val dashboards: List<DashboardWithWidgets>,
    @Relation(parentColumn = "id", entityColumn = "deviceId") val endpoints: List<EndpointEntity>,
    @Relation(parentColumn = "id", entityColumn = "deviceId") val relays: List<RelayEntity>
)

@Entity(
    tableName = "endpoints",
    foreignKeys = [
        ForeignKey(
            entity = DeviceEntity::class,
            parentColumns = ["id"],
            childColumns = ["deviceId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index("deviceId")]
)
data class EndpointEntity(
    @PrimaryKey val id: String,
    val deviceId: String,
    val host: String,
    val port: Int,
    val label: String,
    val priority: Int,
    val transport: String,
    val verified: Boolean
)

@Entity(
    tableName = "relay_endpoints",
    foreignKeys = [
        ForeignKey(
            entity = DeviceEntity::class,
            parentColumns = ["id"],
            childColumns = ["deviceId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index("deviceId")]
)
data class RelayEntity(
    @PrimaryKey val id: String,
    val deviceId: String,
    val url: String,
    val route: String,
    val tlsEndpoint: String,
    val verified: Boolean,
    val priority: Int
)
