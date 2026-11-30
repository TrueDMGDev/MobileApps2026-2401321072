package com.truedmgdev.deckline

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.truedmgdev.deckline.data.local.DashboardEntity
import com.truedmgdev.deckline.data.local.DecklineDatabase
import com.truedmgdev.deckline.data.local.WidgetEntity
import com.truedmgdev.deckline.data.repository.LocalWorkspaceRepository
import com.truedmgdev.deckline.domain.model.Accent
import com.truedmgdev.deckline.domain.model.IconKey
import com.truedmgdev.deckline.domain.model.MetricKey
import com.truedmgdev.deckline.domain.model.MetricStyle
import com.truedmgdev.deckline.domain.model.WidgetConfig
import com.truedmgdev.deckline.domain.model.Workspace
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RoomWorkspaceTest {
    private lateinit var db: DecklineDatabase
    private lateinit var repository: LocalWorkspaceRepository

    @Before fun open() {
        db =
            Room.inMemoryDatabaseBuilder(
                ApplicationProvider.getApplicationContext(),
                DecklineDatabase::class.java
            ).build()
        repository =
            LocalWorkspaceRepository(db)
    }

    @After fun close() {
        db.close()
    }

    @Test fun deckReorderIncludesMediaWithoutMovingMetricSlots() = runBlocking {
        val device = repository.saveDevice(null, "Fixture PC", "localhost", "8765")
        val board = repository.saveDashboard(null, device, "Mixed board")
        val metric = repository.saveWidget(
            null,
            board,
            "Metric",
            1,
            WidgetConfig.Metric(MetricKey.CPU_USAGE, MetricStyle.NUMERIC)
        )
        val action = repository.saveWidget(
            null,
            board,
            "Action",
            1,
            WidgetConfig.Action("fixture", IconKey.TERMINAL, Accent.LAVENDER)
        )
        val media = repository.saveWidget(null, board, "Media", 1, WidgetConfig.Media())
        val secondMetric = repository.saveWidget(
            null,
            board,
            "Second metric",
            1,
            WidgetConfig.Metric(MetricKey.RAM_USAGE, MetricStyle.NUMERIC)
        )
        repository.moveWidget(media, -1, true)
        assertEquals(
            listOf(metric, media, action, secondMetric),
            repository.workspace.first().widgets.sortedBy { it.sortOrder }.map { it.id }
        )
        val config = repository.workspace.first().widgets.single { it.id == media }.config
        assertEquals(WidgetConfig.Media(), config)
    }

    @Test fun deviceCrud() = runBlocking {
        val id = repository.saveDevice(null, "PC", "localhost", "8765")
        val created = db.workspaceDao().device(id)!!
        repository.saveDevice(id, "Edited", "[::1]", "443")
        val data = repository.workspace.first().devices.single()
        assertEquals("Edited", data.name)
        assertEquals("::1", data.host)
        assertEquals(443, data.port)
        assertEquals(created.createdAt, db.workspaceDao().device(id)!!.createdAt)
        repository.deleteDevice(id)
        assertTrue(repository.workspace.first().devices.isEmpty())
    }

    @Test fun dashboardAndWidgetCrud() = runBlocking {
        val device = repository.saveDevice(null, "PC", "localhost", "8765")
        val dashboard = repository.saveDashboard(null, device, "General")
        repository.saveDashboard(dashboard, device, "Gaming")
        val widget = repository.saveWidget(
            null,
            dashboard,
            "CPU",
            1,
            WidgetConfig.Metric(MetricKey.CPU_USAGE, MetricStyle.GRAPH)
        )
        repository.saveWidget(
            widget,
            dashboard,
            "Memory",
            2,
            WidgetConfig.Metric(MetricKey.RAM_USAGE, MetricStyle.BAR)
        )
        val data = repository.workspace.first()
        assertEquals("Gaming", data.dashboards.single().name)
        assertEquals("Memory", data.widgets.single().title)
        assertEquals(2, data.widgets.single().span)
        repository.deleteWidget(widget)
        assertTrue(repository.workspace.first().widgets.isEmpty())
        repository.deleteDashboard(dashboard)
        assertTrue(repository.workspace.first().dashboards.isEmpty())
    }

    @Test fun foreignKeysRejectOrphans() = runBlocking {
        assertThrows(Exception::class.java) {
            runBlocking {
                db.workspaceDao().insertDashboard(
                    DashboardEntity(UUID.randomUUID().toString(), "missing", "No parent", 0, 1, 1)
                )
            }
        }
        assertThrows(Exception::class.java) {
            runBlocking {
                db.workspaceDao().insertWidget(
                    WidgetEntity(
                        UUID.randomUUID().toString(),
                        "missing",
                        "media",
                        "No parent",
                        0,
                        1,
                        "{}",
                        1,
                        1
                    )
                )
            }
        }
        assertTrue(repository.workspace.first().devices.isEmpty())
    }

    @Test fun cascadingDeletionRemovesOnlyOwnedData() = runBlocking {
        val a = repository.saveDevice(null, "A", "localhost", "1")
        val b = repository.saveDevice(null, "B", "localhost", "2")
        val x = repository.saveDashboard(null, a, "X")
        val y = repository.saveDashboard(null, b, "Y")
        repository.saveWidget(null, x, "A widget", 1, WidgetConfig.Media())
        repository.saveWidget(null, y, "B widget", 1, WidgetConfig.Media())
        repository.deleteDevice(a)
        val data = repository.workspace.first()
        assertEquals(listOf(b), data.devices.map { it.id })
        assertEquals(listOf(y), data.dashboards.map { it.id })
        assertEquals("B widget", data.widgets.single().title)
        repository.deleteDashboard(y)
        assertTrue(repository.workspace.first().widgets.isEmpty())
    }

    @Test fun transactionalReorderingAndFilteredDeckShareOneOrder() = runBlocking {
        val d = repository.saveDevice(null, "PC", "localhost", "1")
        val a = repository.saveDashboard(null, d, "A")
        val b = repository.saveDashboard(null, d, "B")
        repository.moveDashboard(b, -1)
        assertEquals(listOf(b, a), repository.workspace.first().dashboards.map { it.id })
        val first = repository.saveWidget(
            null,
            a,
            "First",
            1,
            WidgetConfig.Action("first", IconKey.GAME, Accent.BLUE)
        )
        val metric = repository.saveWidget(
            null,
            a,
            "CPU",
            1,
            WidgetConfig.Metric(MetricKey.CPU_USAGE, MetricStyle.NUMERIC)
        )
        val second = repository.saveWidget(
            null,
            a,
            "Second",
            1,
            WidgetConfig.Action("second", IconKey.TERMINAL, Accent.PINK)
        )
        repository.moveWidget(second, -1, true)
        assertEquals(
            listOf(second, metric, first),
            repository.workspace.first().widgets.map {
                it.id
            }
        )
        repository.moveWidget(first, -1, false)
        assertEquals(
            listOf(second, first, metric),
            repository.workspace.first().widgets.map {
                it.id
            }
        )
        repository.deleteWidget(second)
        assertEquals(listOf(0, 1), repository.workspace.first().widgets.map { it.sortOrder })
    }

    @Test fun invalidEditDoesNotPartiallyWriteAndFlowUpdates() = runBlocking {
        val waiting =
            async(Dispatchers.Default) {
                withTimeout(5000) { repository.workspace.first { it.devices.isNotEmpty() } }
            }
        val id = repository.saveDevice(null, "PC", "localhost", "8765")
        assertEquals(id, waiting.await().devices.single().id)
        assertThrows(Exception::class.java) {
            runBlocking { repository.saveDevice(id, "Bad", "invalid/path", "8765") }
        }
        assertEquals("PC", repository.workspace.first().devices.single().name)
    }

    @Test fun fileDatabaseSurvivesCloseAndReopen() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "room-acceptance-${UUID.randomUUID()}.db"
        var fileDb = Room.databaseBuilder(context, DecklineDatabase::class.java, name).build()
        try {
            var repo = LocalWorkspaceRepository(fileDb)
            val d = repo.saveDevice(null, "Persistent", "localhost", "8765")
            val dash = repo.saveDashboard(null, d, "Workspace")
            repo.saveWidget(null, dash, "Media", 2, WidgetConfig.Media("player", false))
            fileDb.close()
            fileDb =
                Room.databaseBuilder(context, DecklineDatabase::class.java, name).build()
            repo =
                LocalWorkspaceRepository(fileDb)
            val data = repo.workspace.first()
            assertEquals("Persistent", data.devices.single().name)
            assertEquals(dash, data.widgets.single().dashboardId)
            assertEquals(WidgetConfig.Media("player", false), data.widgets.single().config)
        } finally {
            fileDb.close()
            context.deleteDatabase(name)
        }
    }
}
