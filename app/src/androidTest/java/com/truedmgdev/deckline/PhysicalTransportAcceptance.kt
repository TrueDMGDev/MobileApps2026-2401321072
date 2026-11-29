package com.truedmgdev.deckline

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.truedmgdev.deckline.data.local.DecklineDatabase
import com.truedmgdev.deckline.data.remote.AgentTransport
import com.truedmgdev.deckline.data.remote.ConnectionSession
import com.truedmgdev.deckline.data.remote.ConnectionStatus
import com.truedmgdev.deckline.data.remote.TrustedTransport
import com.truedmgdev.deckline.data.security.CredentialStore
import com.truedmgdev.deckline.data.security.Credentials
import com.truedmgdev.deckline.data.security.DeviceCredentials
import com.truedmgdev.deckline.domain.model.ConnectionMode
import com.truedmgdev.deckline.domain.model.Device
import com.truedmgdev.deckline.domain.model.Endpoint
import com.truedmgdev.deckline.domain.model.RelayEndpoint
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Explicit owner-assisted test. Reads existing state; all modes/session state are
 * ephemeral, with no registry callback, saves, erase, key creation or UI capture.
 * Only the owner changes phone networks. No production client/route is revoked. */
@HumanAcceptance
class PhysicalTransportAcceptance {
    @Test fun authenticatedModesAndOwnerControlledNetworkTransitions() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("physicalSwitching") == "true")
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.databaseBuilder(context, DecklineDatabase::class.java, "deckline.db").build()
        val dao = db.workspaceDao()
        val store = CredentialStore(context)
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val attempts = AtomicInteger()
        val evidence = File(context.cacheDir, "final-transport-status.txt")
        fun stage(value: String) {
            evidence.writeText(value)
            InstrumentationRegistry.getInstrumentation().sendStatus(
                0,
                Bundle().apply {
                    putString("acceptancePhase", value)
                }
            )
        }
        fun networkType(): Int {
            val capabilities = manager.getNetworkCapabilities(manager.activeNetwork) ?: return -1
            return when {
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> -2

                capabilities.hasTransport(
                    NetworkCapabilities.TRANSPORT_WIFI
                ) -> NetworkCapabilities.TRANSPORT_WIFI

                capabilities.hasTransport(
                    NetworkCapabilities.TRANSPORT_CELLULAR
                ) -> NetworkCapabilities.TRANSPORT_CELLULAR

                else -> -3
            }
        }
        suspend fun awaitNetwork(kind: Int) = withTimeout(180000) {
            while (networkType() !=
                kind
            ) {
                delay(250)
            }
        }
        var session: ConnectionSession? = null
        var debounce: Job? = null
        var registered = false
        val callback = object : ConnectivityManager.NetworkCallback() {
            private fun changed() {
                debounce?.cancel()
                debounce = scope.launch {
                    delay(750)
                    session?.networkChanged()
                }
            }
            override fun onAvailable(network: Network) = changed()
            override fun onLost(network: Network) = changed()
        }
        try {
            val host = requireNotNull(args.getString("acceptanceHost"))
            val port = requireNotNull(args.getString("acceptancePort")).toInt()
            val origin = requireNotNull(args.getString("acceptanceOrigin")).trimEnd('/')
            val row = dao.devices().singleOrNull { it.host == host && it.port == port }
                ?: error("Expected paired SteamOS profile unavailable; no records changed")
            var device = Device(
                row.id,
                "Acceptance profile",
                row.host,
                row.port,
                row.agentId,
                row.fingerprint,
                endpoints = dao.endpoints(row.id).map {
                    Endpoint(
                        it.id,
                        it.host,
                        it.port,
                        "Endpoint",
                        it.priority,
                        it.transport,
                        it.verified
                    )
                },
                relays = dao.relays(row.id).map {
                    RelayEndpoint(it.id, it.url, it.route, it.tlsEndpoint, it.verified, it.priority)
                }
            )
            require(
                device.relays.any {
                    it.url.trimEnd('/') == origin && it.verified
                }
            ) { "Expected verified public relay unavailable" }
            val credential = requireNotNull(store.load(device))
            var testCredential = credential
            val encrypted = File(context.noBackupFilesDir, "credentials/${device.id}.bin")
            val before = MessageDigest.getInstance("SHA-256").digest(encrypted.readBytes())
            val readOnly = object : DeviceCredentials {
                override fun load(device: Device): Credentials = testCredential
                override fun save(device: Device, credential: Credentials): Unit =
                    error("Credential writes prohibited")
                override fun erase(id: String): Unit = error("Credential deletion prohibited")
            }
            val active = ConnectionSession(
                readOnly,
                {
                    Build.VERSION.SDK_INT < 37 ||
                        ContextCompat.checkSelfPermission(
                            context,
                            Manifest.permission.ACCESS_LOCAL_NETWORK
                        ) ==
                        PackageManager.PERMISSION_GRANTED
                },
                { candidate, saved ->
                    attempts.incrementAndGet()
                    AgentTransport(candidate, saved)
                },
                scope,
                {
                    System.currentTimeMillis()
                },
                { SystemClock.elapsedRealtime() },
                Dispatchers.IO
            )
            session = active
            manager.registerDefaultNetworkCallback(callback)
            registered = true
            active.foreground(true)
            suspend fun samples(path: String) = withTimeout(45000) {
                val stamps = mutableSetOf<Long>()
                var previous = ""
                while (stamps.size < 2) {
                    val state = active.state.value
                    val observation = "${state.status}_${state.connectionPath ?: "NONE"}"
                    if (observation != previous) {
                        previous = observation
                        InstrumentationRegistry.getInstrumentation().sendStatus(
                            0,
                            Bundle().apply { putString("connectionObservation", observation) }
                        )
                    }
                    val sample = state.sample
                    if (state.connectionPath == path &&
                        state.status == ConnectionStatus.CONNECTED &&
                        !state.stale &&
                        state.info?.id == credential.agentId &&
                        sample != null
                    ) {
                        val cpu = sample.cpu
                        val total = sample.memoryTotal
                        require(cpu != null && cpu in 0.0..100.0 && total != null && total > 0)
                        require(
                            kotlin.math.abs(System.currentTimeMillis() - sample.timestamp) < 15000
                        )
                        stamps += sample.timestamp
                    }
                    delay(100)
                }
            }
            stage("WAIT_WIFI")
            awaitNetwork(NetworkCapabilities.TRANSPORT_WIFI)
            active.connect(device.copy(connectionMode = ConnectionMode.RELAY))
            samples("Relay")
            stage("PASS_SAVED_PROFILE_RELAY_TWO_AUTHENTICATED_SAMPLES")
            // A relay-first profile may have no saved LAN endpoint. Follow the
            // production endpoint-verification checks, but retain the verified
            // endpoint and allow-list only in memory for this acceptance session.
            // This does not claim the saved profile has LAN access configured.
            val certificate = TrustedTransport.inspect(device)
            require(MessageDigest.isEqual(certificate.der, credential.certificate))
            AgentTransport(device, credential).use {
                require(it.info().id == credential.agentId)
            }
            val directUrl = CredentialStore.endpoint(device)
            testCredential = Credentials(
                credential.endpoint,
                credential.agentId,
                credential.certificate,
                credential.token,
                credential.clientId,
                (credential.allowedEndpoints + directUrl).distinct(),
                credential.legacyRecord,
                credential.relays
            )
            device = device.copy(
                endpoints = device.endpoints + Endpoint(
                    "acceptance-direct",
                    device.host,
                    device.port,
                    "Acceptance LAN",
                    0,
                    "direct",
                    true
                )
            )
            stage("PASS_EPHEMERAL_LAN_VERIFICATION_NO_STORAGE_CHANGES")
            for ((mode, path) in listOf(
                ConnectionMode.DIRECT to "LAN",
                ConnectionMode.RELAY to "Relay",
                ConnectionMode.AUTO to "LAN"
            )) {
                stage("CHECK_${mode.name}")
                active.connect(device.copy(connectionMode = mode))
                samples(path)
                stage("PASS_${mode.name}_TWO_AUTHENTICATED_SAMPLES")
            }
            stage("WAIT_CELLULAR")
            awaitNetwork(NetworkCapabilities.TRANSPORT_CELLULAR)
            samples("Relay")
            stage("WAIT_WIFI_RECOVERY")
            awaitNetwork(NetworkCapabilities.TRANSPORT_WIFI)
            samples("LAN")
            stage("WAIT_OFFLINE")
            awaitNetwork(-1)
            withTimeout(45000) {
                while (!active.state.value.stale ||
                    active.state.value.sample != null
                ) {
                    delay(100)
                }
            }
            stage("WAIT_WIFI_RESTORE")
            awaitNetwork(NetworkCapabilities.TRANSPORT_WIFI)
            samples("LAN")
            active.disconnect()
            val count = attempts.get()
            active.networkChanged()
            active.foreground(false)
            active.foreground(true)
            delay(2000)
            assertEquals(ConnectionStatus.DISCONNECTED, active.state.value.status)
            assertEquals(count, attempts.get())
            assertTrue(
                before.contentEquals(
                    MessageDigest.getInstance("SHA-256").digest(encrypted.readBytes())
                )
            )
            stage("PASS_ALL_NETWORK_TRANSITIONS_AND_MANUAL_DISCONNECT")
        } finally {
            session?.disconnect()
            session?.foreground(false)
            if (registered) manager.unregisterNetworkCallback(callback)
            scope.cancel()
            db.close()
        }
    }
}
