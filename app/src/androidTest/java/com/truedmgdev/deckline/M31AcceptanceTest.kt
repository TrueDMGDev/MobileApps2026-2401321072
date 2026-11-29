package com.truedmgdev.deckline

import android.content.pm.ActivityInfo
import android.net.LocalServerSocket
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import androidx.lifecycle.ViewModelProvider
import androidx.room.Room
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.closeSoftKeyboard
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.platform.app.InstrumentationRegistry
import com.truedmgdev.deckline.data.local.DecklineDatabase
import com.truedmgdev.deckline.data.remote.AgentTransport
import com.truedmgdev.deckline.data.remote.ConnectionStatus
import com.truedmgdev.deckline.data.remote.EnrollmentRepository
import com.truedmgdev.deckline.data.remote.FailureKind
import com.truedmgdev.deckline.data.remote.PairingCodec
import com.truedmgdev.deckline.data.remote.RemoteFailure
import com.truedmgdev.deckline.data.repository.DeviceRegistry
import com.truedmgdev.deckline.data.repository.LocalWorkspaceRepository
import com.truedmgdev.deckline.data.security.CredentialStore
import com.truedmgdev.deckline.domain.model.MetricKey
import com.truedmgdev.deckline.domain.model.MetricStyle
import com.truedmgdev.deckline.domain.model.WidgetConfig
import com.truedmgdev.deckline.ui.ConnectionViewModel
import com.truedmgdev.deckline.ui.WorkspaceViewModel
import com.truedmgdev.deckline.ui.devices.EndpointDialog
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
annotation class HumanAcceptance

/** Explicit opt-in acceptance, excluded from unattended runs. Never auto-confirms camera or permissions. */
@HumanAcceptance
class M31AcceptanceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private fun progress(message: String) =
        instrumentation.sendStatus(0, Bundle().apply { putString("stream", "\n$message\n") })
    private fun awaitConnection(assertion: () -> Unit) {
        val deadline = SystemClock.elapsedRealtime() + 30000
        var last: AssertionError? = null
        do {
            try {
                assertion()
                return
            } catch (e: AssertionError) {
                last = e
            }
            SystemClock.sleep(100)
        } while (SystemClock.elapsedRealtime() < deadline)
        throw requireNotNull(last)
    }
    private fun database() = Room.databaseBuilder(
        instrumentation.targetContext,
        DecklineDatabase::class.java,
        "deckline.db"
    )
        .addMigrations(DecklineDatabase.MIGRATION_1_2).build()

    @Test fun physicalFinalScreens() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("m31Screens") == "true")
        val db = database()
        try {
            val state = LocalWorkspaceRepository(db).workspace.first()
            val device = state.devices.single {
                it.port == 9443 && it.credentialKind == "individual"
            }
            val board = state.dashboards.single {
                it.deviceId == device.id &&
                    it.name == "Gaming QR acceptance"
            }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                prepareDecklineWindow(scenario)
                lateinit var connection: ConnectionViewModel
                scenario.onActivity {
                    connection = ViewModelProvider(it)[ConnectionViewModel::class.java]
                    ViewModelProvider(it)[WorkspaceViewModel::class.java].selectDashboard(board.id)
                }
                awaitConnection {
                    assertEquals(
                        ConnectionStatus.CONNECTED,
                        connection.repository.state.value.status
                    )
                    assertFalse(connection.repository.state.value.stale)
                }
                onView(withId(R.id.dashboard)).perform(reveal(), click())
                onView(withText("NETWORK UPLOAD")).perform(reveal())
                captureDeckline(scenario, "m31-final-network-metrics")
                onView(withId(R.id.devices)).perform(reveal(), click())
                captureDeckline(scenario, "m31-devices-final")
                onView(withId(R.id.settings)).perform(reveal(), click())
                onView(
                    withId(R.id.app_version)
                ).perform(reveal()).check(matches(withText("Version 0.4.0 (4)")))
                captureDeckline(scenario, "m31-version-final")
                progress(
                    "FINAL_SCREENS_PASSED: Real lower metrics, readable device icons and version 0.4.0 (4)."
                )
            }
        } finally {
            db.close()
        }
    }

    @Test fun physicalQrAndIndependentWorkspaces() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("m31Physical") == "true")
        val db = database()
        val repository = LocalWorkspaceRepository(db)
        val evidence = File(instrumentation.targetContext.cacheDir, "m31-acceptance").apply {
            mkdirs()
        }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                prepareDecklineWindow(scenario)
                lateinit var workspace: WorkspaceViewModel
                lateinit var connection: ConnectionViewModel
                scenario.onActivity {
                    it.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    workspace = ViewModelProvider(it)[WorkspaceViewModel::class.java]
                    connection = ViewModelProvider(it)[ConnectionViewModel::class.java]
                }
                val remote = connection.repository
                progress(
                    "WAITING_FOR_CAMERA_QR: Use Devices > Add device > Scan QR for both approved agent identities. Confirm identity and permissions yourself."
                )
                val deadline = SystemClock.elapsedRealtime() + 900000
                var paired = repository.workspace.first().devices.filter {
                    it.credentialKind ==
                        "individual" &&
                        it.agentName?.startsWith("M3.1 ") == true
                }
                while (paired.size < 2) {
                    assertTrue(
                        "Human QR enrollment timeout",
                        SystemClock.elapsedRealtime() < deadline
                    )
                    SystemClock.sleep(500)
                    paired =
                        repository.workspace.first().devices.filter {
                            it.credentialKind ==
                                "individual" &&
                                it.agentName?.startsWith("M3.1 ") == true
                        }
                }
                val a = paired.single { it.port == 9443 }
                val b = paired.single { it.port == 9444 }
                assertTrue(a.agentId != b.agentId)
                val aBoard = repository.saveDashboard(null, a.id, "Gaming QR acceptance")
                val aOther = repository.saveDashboard(null, a.id, "Desktop QR acceptance")
                val bBoard = repository.saveDashboard(null, b.id, "Services QR acceptance")
                val bOther = repository.saveDashboard(null, b.id, "Storage QR acceptance")
                MetricKey.entries.forEachIndexed { i, metric ->
                    repository.saveWidget(
                        null,
                        aBoard,
                        metric.name.replace('_', ' '),
                        1,
                        WidgetConfig.Metric(
                            metric,
                            MetricStyle.entries[
                                i %
                                    4
                            ]
                        )
                    )
                }
                repository.saveWidget(
                    null,
                    aOther,
                    "Desktop CPU",
                    1,
                    WidgetConfig.Metric(MetricKey.CPU_USAGE, MetricStyle.NUMERIC)
                )
                repository.saveWidget(
                    null,
                    bBoard,
                    "Server RAM",
                    1,
                    WidgetConfig.Metric(MetricKey.RAM_USAGE, MetricStyle.BAR)
                )
                repository.saveWidget(
                    null,
                    bOther,
                    "Server upload",
                    1,
                    WidgetConfig.Metric(MetricKey.NETWORK_UPLOAD, MetricStyle.GRAPH)
                )
                fun connected(id: String) = awaitConnection {
                    assertEquals(id, remote.state.value.deviceId)
                    assertEquals(ConnectionStatus.CONNECTED, remote.state.value.status)
                    assertFalse(remote.state.value.stale)
                }
                scenario.onActivity { workspace.selectDashboard(aBoard) }
                connected(a.id)
                assertEquals(a.agentId, remote.state.value.info!!.id)
                onView(withId(R.id.dashboard)).perform(reveal(), click())
                captureDeckline(scenario, "m31-qr-portrait")
                for ((orientation, name) in listOf(
                    ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE to "m31-qr-landscape",
                    ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE to
                        "m31-qr-reverse-landscape"
                )) {
                    scenario.onActivity { it.requestedOrientation = orientation }
                    connected(a.id)
                    awaitUi {
                        scenario.onActivity {
                            assertTrue(
                                it.findViewById<android.view.View>(R.id.navigation).height > 0
                            )
                            assertTrue(
                                it.resources.configuration.orientation ==
                                    android.content.res.Configuration.ORIENTATION_LANDSCAPE
                            )
                        }
                    }
                    captureDeckline(scenario, name)
                }
                scenario.onActivity {
                    it.requestedOrientation =
                        ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                    workspace.selectDashboard(aOther)
                }
                awaitUi { assertEquals(aOther, workspace.state.value.selection.dashboard?.id) }
                scenario.onActivity { workspace.selectDashboard(bOther) }
                connected(b.id)
                assertEquals(b.agentId, remote.state.value.info!!.id)
                scenario.onActivity { workspace.selectDevice(a.id) }
                connected(a.id)
                awaitUi { assertEquals(aOther, workspace.state.value.selection.dashboard?.id) }
                assertTrue(
                    workspace.state.value.workspace.widgets.filter {
                        it.dashboardId == aOther
                    }.all {
                        it.title ==
                            "Desktop CPU"
                    }
                )
                scenario.onActivity { workspace.selectDevice(b.id) }
                connected(b.id)
                awaitUi { assertEquals(bOther, workspace.state.value.selection.dashboard?.id) }
                scenario.onActivity { workspace.selectDashboard(bBoard) }
                captureDeckline(scenario, "m31-second-agent")
                onView(withId(R.id.devices)).perform(reveal(), click())
                captureDeckline(scenario, "m31-devices")
                scenario.onActivity { workspace.selectDashboard(aBoard) }
                onView(withId(R.id.dashboard)).perform(reveal(), click())
                connected(a.id)
                progress(
                    "PHYSICAL_A_CONNECTED: Ready to revoke only the separate emulator client. Physical client must remain connected."
                )
                val marker = File(evidence, "revocation-complete")
                marker.delete()
                val until = SystemClock.elapsedRealtime() + 240000
                while (!marker.exists() && SystemClock.elapsedRealtime() < until) {
                    assertEquals(ConnectionStatus.CONNECTED, remote.state.value.status)
                    assertFalse(remote.state.value.stale)
                    SystemClock.sleep(500)
                }
                assertTrue("Revocation acceptance marker missing", marker.exists())
                connected(a.id)
                val snapshot = remote.state.value
                File(evidence, "summary.json").writeText(com.google.gson.Gson().toJson(snapshot))
                captureDeckline(scenario, "m31-after-independent-revocation")
                progress(
                    "PHYSICAL_ACCEPTANCE_PASSED: Two identities, independent dashboards, both rotations and unaffected physical client."
                )
            }
        } finally {
            db.close()
        }
    }

    @Test fun emulatorIndependentEnrollmentAndRevocation() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("m31UsbEnrollment") == "true")
        val db = database()
        val context = instrumentation.targetContext
        val secrets = CredentialStore(context)
        val registry = DeviceRegistry(db, secrets)
        val enrollment = EnrollmentRepository(secrets, registry)
        val socket = LocalServerSocket("deckline.m31.acceptance")
        val timeout = Thread {
            SystemClock.sleep(120000)
            runCatching { socket.close() }
        }.apply {
            isDaemon =
                true
            start()
        }
        try {
            progress(
                "PRIVATE_ADB_ENROLLMENT_READY: Enrollment payload accepted only from the ADB shell UID, kept in memory, never printed."
            )
            val text = socket.accept().use { peer ->
                assertTrue(
                    "Only shell/root may provide explicit test enrollment",
                    peer.peerCredentials.uid in listOf(0, 2000)
                )
                peer.soTimeout = 10000
                val input = java.io.DataInputStream(peer.inputStream)
                val size = input.readInt()
                assertTrue("Bounded payload", size in 1..4096)
                val data = ByteArray(size)
                input.readFully(data)
                peer.outputStream.write(1)
                peer.outputStream.flush()
                String(data, Charsets.UTF_8).also { data.fill(0) }
            }
            val parsed = try {
                PairingCodec.parse(text)
            } catch (
                failure: com.truedmgdev.deckline.data.remote.EnrollmentFailure
            ) {
                progress(
                    "QR_FORMAT_DIAGNOSTIC: stage=${failure.validationStage}, bytes=${text.toByteArray().size}"
                )
                throw failure
            }
            val device = enrollment.enroll(parsed, "Emulator M31 acceptance")
            progress("EMULATOR_ENROLLED: Independent client stored securely.")
            try {
                // The USB fixture uses device loopback, which needs no LAN permission. Exercise
                // actual Android TLS/WSS directly; this is not a camera or emulator UI acceptance.
                val credential = requireNotNull(secrets.load(device))
                AgentTransport(device, credential).use { transport ->
                    assertEquals(device.agentId ?: credential.agentId, transport.info().id)
                    var received = 0
                    try {
                        kotlinx.coroutines.withTimeout(600000) {
                            transport.stream {
                                received++
                                if (received ==
                                    1
                                ) {
                                    progress(
                                        "EMULATOR_CONNECTED: Real Android TLS/WSS over USB loopback. Revoke only Emulator M31 acceptance locally."
                                    )
                                }
                            }
                        }
                        throw AssertionError("Stream ended without explicit revocation")
                    } catch (failure: RemoteFailure) {
                        assertEquals(FailureKind.AUTHENTICATION, failure.kind)
                        assertTrue(received > 0)
                    }
                    progress(
                        "EMULATOR_REVOCATION_VERIFIED: Independent access rejected; physical client checked separately."
                    )
                }
            } finally {
                secrets.erase(device.id)
                LocalWorkspaceRepository(db).deleteDevice(device.id)
            }
        } finally {
            socket.close()
            timeout.interrupt()
            db.close()
        }
    }

    @Test fun physicalVerifiedEndpointAndReachabilityFallback() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("m31Endpoints") == "true")
        val db = database()
        val repository = LocalWorkspaceRepository(db)
        val registry = DeviceRegistry(db, CredentialStore(instrumentation.targetContext))
        val device = repository.workspace.first().devices.single {
            it.port == 9443 && it.credentialKind == "individual"
        }
        val original = device.endpoints.sortedBy { it.priority }.first()
        val evidence = File(instrumentation.targetContext.cacheDir, "m31-acceptance").apply {
            mkdirs()
        }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                prepareDecklineWindow(scenario)
                lateinit var workspace: WorkspaceViewModel
                lateinit var connection: ConnectionViewModel
                scenario.onActivity {
                    it.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    workspace = ViewModelProvider(it)[WorkspaceViewModel::class.java]
                    connection = ViewModelProvider(it)[ConnectionViewModel::class.java]
                    workspace.selectDevice(device.id)
                    EndpointDialog.create(device.id).show(it.supportFragmentManager, "endpoint")
                }
                onView(
                    withId(R.id.endpoint_label)
                ).inRoot(isDialog()).perform(replaceText("USB acceptance"))
                onView(
                    withId(R.id.endpoint_host)
                ).inRoot(isDialog()).perform(replaceText("127.0.0.1"))
                onView(
                    withId(R.id.endpoint_port)
                ).inRoot(isDialog()).perform(replaceText("9443"), closeSoftKeyboard())
                onView(withId(R.id.verify_endpoint)).inRoot(isDialog()).perform(reveal(), click())
                val updated = kotlinx.coroutines.withTimeout(30000) {
                    repository.workspace.first { state ->
                        state.devices.single { it.id == device.id }.endpoints.any {
                            it.host == "127.0.0.1" && it.port == 9443 && it.verified
                        }
                    }.devices.single { it.id == device.id }
                }
                val added = updated.endpoints.single { it.host == "127.0.0.1" && it.port == 9443 }
                registry.prefer(updated, added.id)
                awaitConnection {
                    assertEquals(
                        ConnectionStatus.CONNECTED,
                        connection.repository.state.value.status
                    )
                    assertFalse(connection.repository.state.value.stale)
                    assertEquals(
                        "https://127.0.0.1:9443/",
                        connection.repository.state.value.activeEndpoint
                    )
                }
                captureDeckline(scenario, "m31-verified-usb-endpoint")
                // A different agent/certificate must be rejected before credential forwarding.
                try {
                    registry.addEndpoint(updated, "192.168.0.161", "9444", "Wrong agent")
                    throw AssertionError("Different agent endpoint accepted")
                } catch (failure: RemoteFailure) {
                    assertEquals(FailureKind.CERTIFICATE, failure.kind)
                }
                val marker = File(evidence, "usb-reverse-removed")
                marker.delete()
                progress(
                    "ENDPOINT_USB_CONNECTED: Remove only the phone's temporary tcp:9443 ADB reverse, then write the acceptance marker."
                )
                val deadline = SystemClock.elapsedRealtime() + 120000
                while (!marker.exists() && SystemClock.elapsedRealtime() < deadline) {
                    SystemClock.sleep(100)
                }
                assertTrue("USB removal marker missing", marker.exists())
                val current = repository.workspace.first().devices.single { it.id == device.id }
                scenario.onActivity {
                    connection.repository.disconnect()
                    connection.repository.connect(current)
                }
                awaitConnection {
                    assertEquals(
                        ConnectionStatus.CONNECTED,
                        connection.repository.state.value.status
                    )
                    assertFalse(connection.repository.state.value.stale)
                    assertEquals(
                        "https://192.168.0.161:9443/",
                        connection.repository.state.value.activeEndpoint
                    )
                }
                captureDeckline(scenario, "m31-lan-endpoint-fallback")
                progress(
                    "PHYSICAL_ENDPOINTS_PASSED: UI verification, preferred USB WSS, wrong-certificate rejection and actual LAN reachability fallback."
                )
            }
        } finally {
            val current = repository.workspace.first().devices.single { it.id == device.id }
            registry.prefer(current, original.id)
            current.endpoints.filter { it.host == "127.0.0.1" && it.port == 9443 }.forEach {
                registry.removeEndpoint(current, it.id)
            }
            db.close()
        }
    }
}
