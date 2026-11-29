package com.truedmgdev.deckline

import android.content.pm.ActivityInfo
import android.os.Bundle
import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.room.Room
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.platform.app.InstrumentationRegistry
import com.truedmgdev.deckline.data.local.DecklineDatabase
import com.truedmgdev.deckline.data.remote.AgentTransport
import com.truedmgdev.deckline.data.remote.ConnectionStatus
import com.truedmgdev.deckline.data.remote.FailureKind
import com.truedmgdev.deckline.data.remote.RemoteFailure
import com.truedmgdev.deckline.data.remote.TrustedTransport
import com.truedmgdev.deckline.data.repository.LocalWorkspaceRepository
import com.truedmgdev.deckline.data.security.CredentialStore
import com.truedmgdev.deckline.data.security.Credentials
import com.truedmgdev.deckline.domain.model.Device
import com.truedmgdev.deckline.domain.model.MetricKey
import com.truedmgdev.deckline.domain.model.MetricStyle
import com.truedmgdev.deckline.domain.model.WidgetConfig
import com.truedmgdev.deckline.ui.ConnectionViewModel
import com.truedmgdev.deckline.ui.WorkspaceViewModel
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Opt-in human-assisted LAN acceptance. Never accepts trust, grants permission, or enters a token. */
class LanAcceptanceTest {
    @Test fun manualLanSession() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val arguments = InstrumentationRegistry.getArguments()
        val host = arguments.getString("lanHost")
        assumeTrue("Requires explicitly approved LAN host and human pairing", host != null)
        val context = instrumentation.targetContext
        val fixtureDb = Room.databaseBuilder(
            context,
            DecklineDatabase::class.java,
            "deckline.db"
        ).build()
        val repository = LocalWorkspaceRepository(fixtureDb)
        val prior = repository.workspace.first()
        val device =
            prior.devices.firstOrNull {
                it.name == "M2 LAN acceptance" && it.host == host &&
                    it.port == 8443
            }?.id
                ?: repository.saveDevice(null, "M2 LAN acceptance", requireNotNull(host), "8443")
        val dashboard =
            prior.dashboards.firstOrNull { it.deviceId == device && it.name == "Live overview" }?.id
                ?: repository.saveDashboard(null, device, "Live overview")
        if (prior.widgets.none { it.dashboardId == dashboard }) {
            MetricKey.entries.forEachIndexed { index, key ->
                repository.saveWidget(
                    null,
                    dashboard,
                    key.name.replace('_', ' '),
                    1,
                    WidgetConfig.Metric(key, MetricStyle.entries[index % 4])
                )
            }
        }
        val presentations =
            prior.dashboards.firstOrNull {
                it.deviceId == device && it.name == "Presentation checks"
            }?.id
                ?: repository.saveDashboard(null, device, "Presentation checks")
        if (prior.widgets.none { it.dashboardId == presentations }) {
            MetricStyle.entries.forEach { style ->
                repository.saveWidget(
                    null,
                    presentations,
                    "CPU ${style.name}",
                    1,
                    WidgetConfig.Metric(MetricKey.CPU_USAGE, style)
                )
            }
        }
        if (prior.widgets.none {
                it.dashboardId == dashboard && it.config is WidgetConfig.Action
            }
        ) {
            repository.saveWidget(
                null,
                dashboard,
                "Controls unavailable",
                1,
                WidgetConfig.Action(
                    "acceptance.disabled",
                    com.truedmgdev.deckline.domain.model.IconKey.TERMINAL,
                    com.truedmgdev.deckline.domain.model.Accent.LAVENDER
                )
            )
        }
        fixtureDb.close()
        File(context.cacheDir, "m2-acceptance").apply {
            mkdirs()
        }.resolve("device-id.txt").writeText(device)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            prepareDecklineWindow(scenario)
            scenario.onActivity {
                ViewModelProvider(it)[WorkspaceViewModel::class.java].selectDashboard(dashboard)
            }
            var connection: ConnectionViewModel? = null
            scenario.onActivity {
                connection =
                    ViewModelProvider(it)[ConnectionViewModel::class.java]
            }
            val remote = requireNotNull(connection).repository
            fun progress(message: String) {
                instrumentation.sendStatus(
                    0,
                    Bundle().apply {
                        putString("stream", "\n$message\n")
                    }
                )
            }
            progress(
                "WAITING_FOR_MANUAL_PAIRING: Devices > Connection > Pair device. Verify fingerprint and enter token privately."
            )
            val deadline = SystemClock.elapsedRealtime() + 600000
            while (remote.state.value.status != ConnectionStatus.CONNECTED ||
                remote.state.value.stale
            ) {
                assertTrue("Manual pairing timed out", SystemClock.elapsedRealtime() < deadline)
                SystemClock.sleep(300)
            }
            SystemClock.sleep(10000)
            onView(withId(R.id.dashboard)).perform(click())
            captureDeckline(scenario, "m2-live-portrait")
            val evidence = File(context.cacheDir, "m2-acceptance").apply { mkdirs() }
            File(evidence, "live.json").writeText(com.google.gson.Gson().toJson(remote.state.value))
            for ((orientation, name) in listOf(
                ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE to "m2-live-landscape",
                ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE to "m2-live-reverse-landscape"
            )) {
                scenario.onActivity { it.requestedOrientation = orientation }
                awaitUi {
                    assertEquals(ConnectionStatus.CONNECTED, remote.state.value.status)
                    assertTrue(!remote.state.value.stale)
                }
                captureDeckline(scenario, name)
            }
            onView(withId(R.id.deck)).perform(click())
            captureDeckline(scenario, "m2-live-deck")
            onView(withId(R.id.settings)).perform(click())
            captureDeckline(scenario, "m2-version-landscape")
            scenario.onActivity {
                it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            }
            scenario.moveToState(Lifecycle.State.CREATED)
            assertTrue(remote.state.value.stale)
            assertEquals(ConnectionStatus.DISCONNECTED, remote.state.value.status)
            scenario.moveToState(Lifecycle.State.RESUMED)
            awaitUi {
                assertEquals(ConnectionStatus.CONNECTED, remote.state.value.status)
                assertTrue(!remote.state.value.stale)
            }
            onView(withId(R.id.dashboard)).perform(click())
            scenario.onActivity {
                ViewModelProvider(it)[WorkspaceViewModel::class.java].selectDashboard(presentations)
            }
            captureDeckline(scenario, "m2-presentations")
            progress(
                "READY_FOR_STALE_CHECK: pause the approved host process briefly, then resume it."
            )
            val staleDeadline = SystemClock.elapsedRealtime() + 60000
            while (!remote.state.value.stale) {
                assertTrue(
                    "No stale interval observed",
                    SystemClock.elapsedRealtime() < staleDeadline
                )
                SystemClock.sleep(200)
            }
            captureDeckline(scenario, "m2-stale")
            val freshDeadline = SystemClock.elapsedRealtime() + 60000
            while (remote.state.value.stale) {
                assertTrue(
                    "Telemetry did not recover",
                    SystemClock.elapsedRealtime() < freshDeadline
                )
                SystemClock.sleep(200)
            }
            scenario.onActivity { remote.disconnect() }
            captureDeckline(scenario, "m2-disconnected")
            scenario.recreate()
            assertEquals(ConnectionStatus.DISCONNECTED, remote.state.value.status)
            scenario.onActivity {
                it.requestedOrientation =
                    ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
            progress(
                "LAN_ACCEPTANCE_COMPLETE: real telemetry, both landscape rotations, background/foreground, stale/recovery and manual disconnect checked."
            )
        }
    }

    @Test fun verifiedPeerRejectsInvalidTokenAndUnexpectedPin() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val idFile = File(context.cacheDir, "m2-acceptance/device-id.txt")
        assumeTrue("Requires completed manual pairing", idFile.exists())
        val db = Room.databaseBuilder(context, DecklineDatabase::class.java, "deckline.db").build()
        val row = requireNotNull(db.workspaceDao().device(idFile.readText()))
        db.close()
        val device = Device(row.id, row.name, row.host, row.port)
        val credential = requireNotNull(CredentialStore(context).load(device))
        val invalid = Credentials(
            credential.endpoint,
            credential.agentId,
            credential.certificate,
            "x".repeat(43)
        )
        AgentTransport(device, invalid).use {
            try {
                it.info()
                fail("Invalid token accepted")
            } catch (error: RemoteFailure) {
                assertEquals(FailureKind.AUTHENTICATION, error.kind)
            }
        }
        val different = credential.certificate.copyOf().apply {
            this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte()
        }
        val unexpected = Credentials(
            credential.endpoint,
            credential.agentId,
            different,
            "x".repeat(43)
        )
        AgentTransport(device, unexpected).use {
            try {
                it.info()
                fail("Unexpected pin accepted")
            } catch (error: RemoteFailure) {
                assertEquals(FailureKind.CERTIFICATE, error.kind)
            }
        }
        val certificate = TrustedTransport.certificate(credential.certificate)
        assertFalse(TrustedTransport.matchesHost("192.0.2.99", certificate))
    }
}
