package com.truedmgdev.deckline.data.repository

import androidx.room.withTransaction
import com.truedmgdev.deckline.data.local.DashboardEntity
import com.truedmgdev.deckline.data.local.DecklineDatabase
import com.truedmgdev.deckline.data.local.DeviceEntity
import com.truedmgdev.deckline.data.local.WidgetConfigCodec
import com.truedmgdev.deckline.data.local.WidgetEntity
import com.truedmgdev.deckline.data.security.CredentialStore
import com.truedmgdev.deckline.domain.InputField
import com.truedmgdev.deckline.domain.Validation
import com.truedmgdev.deckline.domain.model.ConnectionMode
import com.truedmgdev.deckline.domain.model.Dashboard
import com.truedmgdev.deckline.domain.model.Device
import com.truedmgdev.deckline.domain.model.Endpoint
import com.truedmgdev.deckline.domain.model.RelayEndpoint
import com.truedmgdev.deckline.domain.model.Widget
import com.truedmgdev.deckline.domain.model.WidgetConfig
import com.truedmgdev.deckline.domain.model.Workspace
import com.truedmgdev.deckline.domain.model.moveItem
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map

class LocalWorkspaceRepository @Inject constructor(
    private val database: DecklineDatabase,
    private val credentials: CredentialStore? = null
) : WorkspaceRepository {
    private val dao = database.workspaceDao()
    override val workspace = dao.observeWorkspace().map { rows ->
        val devices = rows.map {
            it.device.let { d ->
                Device(
                    d.id, d.name, d.host, d.port, d.agentId, d.fingerprint, d.agentName,
                    d.hardware, d.credentialKind, d.lastConnected,
                    it.endpoints.map { e ->
                        Endpoint(
                            e.id,
                            e.host,
                            e.port,
                            e.label,
                            e.priority,
                            e.transport,
                            e.verified
                        )
                    },
                    it.relays.map { r ->
                        RelayEndpoint(
                            r.id,
                            r.url,
                            r.route,
                            r.tlsEndpoint,
                            r.verified,
                            r.priority
                        )
                    },
                    runCatching {
                        ConnectionMode.valueOf(
                            d.connectionMode
                        )
                    }.getOrDefault(ConnectionMode.AUTO)
                )
            }
        }
        val dashboardRows = rows.flatMap {
            it.dashboards
        }.sortedWith(compareBy({ it.dashboard.sortOrder }, { it.dashboard.id }))
        val dashboards = dashboardRows.map {
            it.dashboard.let { d -> Dashboard(d.id, d.deviceId, d.name, d.sortOrder) }
        }
        val widgets = dashboardRows.flatMap {
            it.widgets
        }.sortedWith(compareBy({ it.sortOrder }, { it.id })).map { w ->
            Widget(
                w.id,
                w.dashboardId,
                w.title,
                w.sortOrder,
                w.span,
                WidgetConfigCodec.decode(w.kind, w.configJson)
            )
        }
        Workspace(devices, dashboards, widgets)
    }.flowOn(Dispatchers.Default)

    override suspend fun saveDevice(id: String?, name: String, host: String, port: String): String =
        database.withTransaction {
            val now = System.currentTimeMillis()
            val old = id?.let { requireNotNull(dao.device(it)) }
            val item =
                DeviceEntity(
                    id ?: UUID.randomUUID().toString(),
                    Validation.name(name),
                    Validation.host(host),
                    Validation.port(port),
                    old?.createdAt ?: now,
                    now
                )
            if (old != null &&
                (old.host != item.host || old.port != item.port)
            ) {
                credentials?.erase(item.id)
            }
            if (old == null) {
                dao.insertDevice(item)
            } else {
                val same = old.host == item.host && old.port == item.port
                if (!same) {
                    dao.clearEndpoints(item.id)
                    dao.clearRelays(item.id)
                }
                dao.updateDevice(if (same) old.copy(name = item.name, updatedAt = now) else item)
            }
            item.id
        }
    override suspend fun saveDashboard(id: String?, deviceId: String, name: String): String =
        database.withTransaction {
            requireNotNull(dao.device(deviceId))
            val old = id?.let { requireNotNull(dao.dashboard(it)) }
            require(old == null || old.deviceId == deviceId)
            val now = System.currentTimeMillis()
            val item =
                DashboardEntity(
                    id ?: UUID.randomUUID().toString(),
                    deviceId,
                    Validation.name(name),
                    old?.sortOrder ?: dao.dashboards(deviceId).size,
                    old?.createdAt ?: now,
                    now
                )
            if (old == null) dao.insertDashboard(item) else dao.updateDashboard(item)
            item.id
        }
    override suspend fun saveWidget(
        id: String?,
        dashboardId: String,
        title: String,
        span: Int,
        config: WidgetConfig
    ): String = database.withTransaction {
        requireNotNull(dao.dashboard(dashboardId))
        Validation.span(span)
        val old = id?.let { requireNotNull(dao.widget(it)) }
        require(old == null || old.dashboardId == dashboardId)
        val now = System.currentTimeMillis()
        val item =
            WidgetEntity(
                id ?: UUID.randomUUID().toString(), dashboardId,
                WidgetConfigCodec.kind(
                    config
                ),
                Validation.name(title, InputField.TITLE),
                old?.sortOrder ?: dao.widgets(
                    dashboardId
                ).size,
                span, WidgetConfigCodec.encode(config),
                old?.createdAt ?: now, now
            )
        if (old == null) dao.insertWidget(item) else dao.updateWidget(item)
        item.id
    }
    override suspend fun deleteDevice(id: String) = database.withTransaction {
        credentials?.erase(id)
        dao.deleteDevice(id)
    }
    override suspend fun deleteDashboard(id: String) = database.withTransaction {
        val parent = dao.dashboard(id)?.deviceId ?: return@withTransaction
        dao.deleteDashboard(id)
        dao.dashboards(parent).forEachIndexed { index, item ->
            dao.updateDashboard(item.copy(sortOrder = index))
        }
    }
    override suspend fun deleteWidget(id: String) = database.withTransaction {
        val parent = dao.widget(id)?.dashboardId ?: return@withTransaction
        dao.deleteWidget(id)
        dao.widgets(parent).forEachIndexed { index, item ->
            dao.updateWidget(item.copy(sortOrder = index))
        }
    }
    override suspend fun moveDashboard(id: String, delta: Int) = database.withTransaction {
        val item = requireNotNull(dao.dashboard(id))
        val all = dao.dashboards(item.deviceId)
        moveItem(
            all,
            all.indexOfFirst {
                it.id == id
            },
            delta
        ).forEachIndexed { index, row ->
            dao.updateDashboard(row.copy(sortOrder = index, updatedAt = System.currentTimeMillis()))
        }
    }
    override suspend fun moveWidget(id: String, delta: Int, actionsOnly: Boolean) =
        database.withTransaction {
            val item = requireNotNull(dao.widget(id))
            val all = dao.widgets(item.dashboardId)
            val ordered = if (actionsOnly) {
                val actions = all.filter { it.kind == "action" || it.kind == "media" }
                val moved = moveItem(
                    actions,
                    actions.indexOfFirst {
                        it.id == id
                    },
                    delta
                ).iterator()
                all.map { if (it.kind == "action" || it.kind == "media") moved.next() else it }
            } else {
                moveItem(all, all.indexOfFirst { it.id == id }, delta)
            }
            ordered.forEachIndexed { index, row ->
                dao.updateWidget(
                    row.copy(sortOrder = index, updatedAt = System.currentTimeMillis())
                )
            }
        }
}
