package com.truedmgdev.deckline

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.truedmgdev.deckline.data.local.DecklineDatabase
import com.truedmgdev.deckline.data.remote.ActionContext
import com.truedmgdev.deckline.data.remote.AgentTransport
import com.truedmgdev.deckline.data.repository.ActionController
import com.truedmgdev.deckline.data.security.CredentialStore
import com.truedmgdev.deckline.domain.model.Device
import com.truedmgdev.deckline.domain.model.RelayEndpoint
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Read-only compatibility acceptance: never launches UI, saves credentials or executes an action. */
@HumanAcceptance
class M33PhysicalCompatibility {
    private class Complete : Exception()

    @Test fun legacyAgentTelemetryAndUnsupportedActionsPreserveExistingPairing() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("m33PhysicalCompatibility") == "true")
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.databaseBuilder(context, DecklineDatabase::class.java, "deckline.db").build()
        try {
            val row = db.workspaceDao().devices().single {
                it.host == args.getString("acceptanceHost") &&
                    it.port.toString() == args.getString("acceptancePort")
            }
            val saved = Device(row.id, "Acceptance profile", row.host, row.port)
            val credential = requireNotNull(CredentialStore(context).load(saved))
            val encrypted = File(context.noBackupFilesDir, "credentials/${row.id}.bin")
            val before = MessageDigest.getInstance("SHA-256").digest(encrypted.readBytes())
            val relay = db.workspaceDao().relays(row.id).first {
                it.verified &&
                    it.url.trimEnd('/') == args.getString("acceptanceOrigin")?.trimEnd('/')
            }.let {
                RelayEndpoint(it.id, it.url, it.route, it.tlsEndpoint, it.verified, it.priority)
            }
            val logical = relay.tlsEndpoint.toHttpUrl()
            val device = saved.copy(host = logical.host, port = logical.port, selectedRelay = relay)
            AgentTransport(device, credential).use { transport ->
                val info = transport.info()
                assertEquals(credential.agentId, info.id)
                assertEquals("0.5.1", info.version)
                assertTrue("telemetry" in info.capabilities)
                val controller = ActionController(
                    { ActionContext(device, 0, info.capabilities.toSet()) },
                    { error("Older agent must never receive action requests") }
                )
                controller.refresh()
                controller.activate("compatibility.action")
                assertEquals("unsupported", controller.state.value.error)
                val stamps = mutableSetOf<Long>()
                try {
                    withTimeout(20000) {
                        transport.stream { sample ->
                            require(
                                sample.cpu != null && sample.memoryTotal != null &&
                                    sample.memoryTotal > 0
                            )
                            require(
                                kotlin.math.abs(System.currentTimeMillis() - sample.timestamp) <
                                    15000
                            )
                            stamps += sample.timestamp
                            if (stamps.size == 2) throw Complete()
                        }
                    }
                } catch (_: Complete) {}
                assertEquals(2, stamps.size)
            }
            assertTrue(
                before.contentEquals(
                    MessageDigest.getInstance("SHA-256").digest(encrypted.readBytes())
                )
            )
        } finally {
            db.close()
        }
    }
}
