package com.truedmgdev.deckline

import android.content.Context
import android.content.pm.ActivityInfo
import androidx.room.Room
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.platform.app.InstrumentationRegistry
import com.truedmgdev.deckline.data.local.DecklineDatabase
import com.truedmgdev.deckline.data.remote.ActionContext
import com.truedmgdev.deckline.data.remote.AgentTransport
import com.truedmgdev.deckline.data.repository.MediaController
import com.truedmgdev.deckline.data.security.CredentialStore
import com.truedmgdev.deckline.domain.model.Device
import com.truedmgdev.deckline.domain.model.RelayEndpoint
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Audited physical acceptance: GET only; no control POST, workspace or credential writes. */
@HumanAcceptance
class M34PhysicalCompatibility {
    @Test fun existingAgentPreservesAuthenticatedTelemetryAndActionDiscovery() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("m34Physical") == "true")
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.databaseBuilder(context, DecklineDatabase::class.java, "deckline.db").build()
        try {
            val row = db.workspaceDao().devices().single()
            val primary = Device(row.id, "Existing computer", row.host, row.port)
            val credentials = requireNotNull(CredentialStore(context).load(primary))
            val relay = db.workspaceDao().relays(row.id).first { it.verified }.let {
                RelayEndpoint(it.id, it.url, it.route, it.tlsEndpoint, it.verified, it.priority)
            }
            val endpoint = relay.tlsEndpoint.toHttpUrl()
            val routed = primary.copy(
                host = endpoint.host,
                port = endpoint.port,
                selectedRelay = relay
            )
            AgentTransport(routed, credentials).use { gateway ->
                val info = gateway.info()
                assertEquals(credentials.agentId, info.id)
                assertEquals("0.6.0", info.version)
                assertTrue("telemetry" in info.capabilities)
                assertTrue("actions.v1" in info.capabilities)
                gateway.actions() // Discovery only; never executes an owner action.
                val sample = gateway.sample()
                assertTrue(sample.memoryTotal != null && sample.memoryTotal > 0)
                assertTrue(kotlin.math.abs(System.currentTimeMillis() - sample.timestamp) < 15000)
                val actionContext = ActionContext(routed, 0, info.capabilities.toSet(), primary)
                val controller = MediaController({ actionContext }, {
                    error("An older agent must not receive media/audio requests")
                })
                controller.refresh()
                assertEquals("unsupported", controller.state.value.mediaError)
                assertEquals("unsupported", controller.state.value.audioError)
            }
        } finally {
            db.close()
        }
    }

    @Test fun existingWorkspaceNavigationAndBothLandscapeRotations() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("m34Physical") == "true")
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.databaseBuilder(context, DecklineDatabase::class.java, "deckline.db").build()
        val before = db.workspaceDao().devices()
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                prepareDecklineWindow(scenario)
                onView(withId(R.id.dashboard)).perform(reveal(), click())
                captureDeckline(scenario, "m34-phone-portrait")
                for ((orientation, name) in listOf(
                    ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE to "m34-phone-landscape",
                    ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE to
                        "m34-phone-reverse-landscape"
                )) {
                    scenario.onActivity { it.requestedOrientation = orientation }
                    for (id in listOf(R.id.deck, R.id.devices, R.id.settings, R.id.dashboard)) {
                        onView(withId(id)).perform(reveal(), click())
                        onView(withId(R.id.navigation)).check(matches(isDisplayed()))
                    }
                    captureDeckline(scenario, name)
                }
                scenario.onActivity {
                    it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                }
            }
            val after = db.workspaceDao().devices()
            assertEquals(
                before.map { it.copy(lastConnected = null) },
                after.map { it.copy(lastConnected = null) }
            )
            val result = org.json.JSONObject()
                .put("allFieldsExceptLastConnectedUnchanged", true)
                .put(
                    "lastConnectedChanged",
                    before.map { it.lastConnected } != after.map { it.lastConnected }
                )
            java.io.File(
                context.cacheDir,
                "m34-device-metadata-audit.json"
            ).writeText(result.toString(2))
        } finally {
            db.close()
        }
    }
}
