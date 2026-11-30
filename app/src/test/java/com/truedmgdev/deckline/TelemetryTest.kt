package com.truedmgdev.deckline

import com.truedmgdev.deckline.data.remote.AgentInfo
import com.truedmgdev.deckline.data.remote.ApiCodec
import com.truedmgdev.deckline.data.remote.ConnectionPolicy
import com.truedmgdev.deckline.data.remote.ConnectionSession
import com.truedmgdev.deckline.data.remote.ConnectionStatus
import com.truedmgdev.deckline.data.remote.DeviceTransport
import com.truedmgdev.deckline.data.remote.FailureKind
import com.truedmgdev.deckline.data.remote.GPUReading
import com.truedmgdev.deckline.data.remote.InspectedCertificate
import com.truedmgdev.deckline.data.remote.Metrics
import com.truedmgdev.deckline.data.remote.RemoteFailure
import com.truedmgdev.deckline.data.remote.Telemetry
import com.truedmgdev.deckline.data.remote.TrustedTransport
import com.truedmgdev.deckline.data.security.Credentials
import com.truedmgdev.deckline.data.security.DeviceCredentials
import com.truedmgdev.deckline.data.security.RelayAccess
import com.truedmgdev.deckline.domain.model.ConnectionMode
import com.truedmgdev.deckline.domain.model.Device
import com.truedmgdev.deckline.domain.model.Endpoint
import com.truedmgdev.deckline.domain.model.MetricKey
import com.truedmgdev.deckline.domain.model.MetricStyle
import com.truedmgdev.deckline.domain.model.RelayEndpoint
import com.truedmgdev.deckline.domain.model.WidgetConfig
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TelemetryTest {
    private fun sample(at: Long = 10000) = Telemetry(
        at, 25.0, 40.0, 75.0, 100.0, 25.0, 75.0, 1024.0, 0.0,
        listOf(
            GPUReading("pci-1", "GPU", 50.0, 52.0, 60.0, 50.0, 100.0, 50.0)
        )
    )
    private val json =
        """{"type":"telemetry","apiVersion":1,"timestamp":"2026-11-29T00:00:00.125Z",""" +
            """"cpuUsagePercent":0,"cpuTemperatureC":null,"memoryUsedBytes":100,"gpus":[]}"""

    @Test fun parserPreservesNullableAndRealZero() {
        val parsed = ApiCodec.telemetry(json)
        assertEquals(0.0, parsed.cpu!!, 0.0)
        assertNull(parsed.cpuTemperature)
        assertNull(parsed.download)
        assertEquals(125, (parsed.timestamp % 1000).toInt())
        for (bad in listOf(
            "{}",
            "[]",
            json + " {}",
            json.replace(":0,", ":101,"),
            json.replace("2026-11-29", "2026-02-31"),
            json.replace(":null", ":\"NaN\""),
            "x".repeat(65537)
        )) {
            try {
                ApiCodec.telemetry(bad)
                fail("accepted malformed response")
            } catch (
                _: RemoteFailure
            ) { }
        }
        try {
            ApiCodec.telemetry(json.replace("apiVersion\":1", "apiVersion\":2"))
            fail()
        } catch (
            error: RemoteFailure
        ) {
            assertEquals(FailureKind.INCOMPATIBLE_API, error.kind)
        }
    }

    @Test fun mapsEveryMetricAndFormatsUnitsWithoutFabricatingMissingGPU() {
        val s = sample()
        val values = listOf(25.0, 40.0, 50.0, 52.0, 75.0, 50.0, 1024.0, 0.0)
        MetricKey.entries.forEachIndexed { index, key ->
            val config = WidgetConfig.Metric(key, MetricStyle.NUMERIC)
            val reading = Metrics.reading(config, s)
            assertEquals(values[index], reading.value!!, 0.0)
            assertNotNull(Metrics.formatted(reading))
            assertNull(Metrics.reading(config, null).value)
        }
        assertEquals(
            "1.0 KiB/s",
            Metrics.formatted(
                Metrics.reading(WidgetConfig.Metric(MetricKey.NETWORK_DOWNLOAD, MetricStyle.BAR), s)
            )
        )
        assertNull(
            Metrics.reading(
                WidgetConfig.Metric(MetricKey.GPU_USAGE, MetricStyle.GAUGE, "gone"),
                s
            ).value
        )
        assertFalse(
            Metrics.reading(
                WidgetConfig.Metric(MetricKey.CPU_TEMPERATURE, MetricStyle.GAUGE),
                s
            ).percentage
        )
        assertTrue(TrustedTransport.dnsMatches("agent.example", "*.example"))
        assertFalse(TrustedTransport.dnsMatches("a.b.example", "*.example"))
        assertFalse(TrustedTransport.dnsMatches("example", "*.example"))
    }

    @Test fun policyBoundsBackoffAndStopsUnsafeRetries() {
        assertEquals(800, ConnectionPolicy.retryDelay(0, 0.8).toInt())
        assertEquals(30000, ConnectionPolicy.retryDelay(100, 1.2).toInt())
        for (kind in FailureKind.entries) {
            assertEquals(
                kind !in
                    setOf(
                        FailureKind.UNREACHABLE,
                        FailureKind.AGENT_OFFLINE,
                        FailureKind.RELAY_BUSY,
                        FailureKind.RELAY_UNREACHABLE
                    ),
                ConnectionPolicy.terminal(kind)
            )
        }
        assertFalse(ConnectionPolicy.stale(100, 5099))
        assertTrue(ConnectionPolicy.stale(100, 5100))
    }
    private class Secrets : DeviceCredentials {
        val entries = mutableMapOf<String, Credentials>()
        override fun load(device: Device) = entries[device.id]
        override fun save(device: Device, credential: Credentials) {
            entries[device.id] = credential
        }
        override fun erase(id: String) {
            entries.remove(id)
        }
    }
    private class Transport(val infoFailure: FailureKind? = null) : DeviceTransport {
        val input = Channel<Telemetry>(Channel.UNLIMITED)
        var closed = false
        override suspend fun info(): AgentInfo {
            infoFailure?.let { throw RemoteFailure(it) }
            return AgentInfo(
                "agent", "Fixture", "0.3.0", 1, "linux", "CPU",
                listOf(
                    "telemetry"
                ),
                emptyList(), null
            )
        }
        override suspend fun sample(): Telemetry = input.receive()
        override suspend fun stream(consume: (Telemetry) -> Unit): Boolean {
            for (s in input) consume(s)
            return true
        }
        override fun close() {
            closed = true
        }
    }

    @Test fun sessionCancelsSwitchesStalesAndHonorsManualDisconnect() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val secrets = Secrets()
        val one = Device("one", "One", "127.0.0.1", 8443)
        val two = one.copy(id = "two")
        for (device in listOf(one, two)) {
            secrets.entries[device.id] =
                Credentials("https://127.0.0.1:8443/", "agent", byteArrayOf(), "fixture")
        }
        val transports = mutableListOf<Transport>()
        var allowed = true
        val session =
            ConnectionSession(secrets, {
                allowed
            }, { _, _ -> Transport().also { transports += it } }, backgroundScope, {
                10000 +
                    testScheduler.currentTime
            }, { testScheduler.currentTime }, dispatcher)
        session.foreground(true)
        session.connect(one)
        runCurrent()
        transports.last().input.send(sample())
        runCurrent()
        assertFalse(session.state.value.stale)
        advanceTimeBy(5001)
        runCurrent()
        assertTrue(session.state.value.stale)
        session.connect(two)
        runCurrent()
        assertTrue(transports.first().closed)
        assertNull(session.state.value.sample)
        assertEquals("two", session.state.value.deviceId)
        transports.first().input.trySend(sample(15500))
        runCurrent()
        assertNull(session.state.value.sample)
        repeat(125) { index ->
            transports.last().input.send(sample(15001L + index))
            runCurrent()
        }
        assertEquals(120, session.state.value.history.size)
        session.disconnect()
        runCurrent()
        val count = transports.size
        session.foreground(false)
        session.foreground(true)
        advanceTimeBy(30000)
        runCurrent()
        assertEquals(count, transports.size)
        assertEquals(ConnectionStatus.DISCONNECTED, session.state.value.status)
        allowed = false
        session.connect(two)
        runCurrent()
        assertEquals(ConnectionStatus.PERMISSION_DENIED, session.state.value.status)
    }

    @Test fun unreadableCredentialNeverCreatesAnAuthenticatedTransportOrRetries() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var transports = 0
        val unreadable = object : DeviceCredentials {
            override fun load(device: Device): Credentials =
                throw RemoteFailure(FailureKind.CREDENTIALS)
            override fun save(device: Device, credential: Credentials) =
                error("implicit credential replacement")
            override fun erase(id: String) = error("implicit credential deletion")
        }
        val session = ConnectionSession(
            unreadable,
            { true },
            { _, _ ->
                transports++
                Transport()
            },
            backgroundScope,
            { 10000 },
            { testScheduler.currentTime },
            dispatcher
        )
        session.foreground(true)
        session.connect(Device("unreadable", "Fixture", "localhost", 8443))
        runCurrent()
        assertEquals(ConnectionStatus.CREDENTIALS_UNAVAILABLE, session.state.value.status)
        assertEquals(0, transports)
        advanceTimeBy(60000)
        session.networkChanged()
        runCurrent()
        assertEquals(0, transports)
        assertEquals(ConnectionStatus.CREDENTIALS_UNAVAILABLE, session.state.value.status)
    }

    @Test fun relayFallbackNetworkReevaluationAndDisconnectSuppression() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val relay =
            RelayEndpoint(
                "relay",
                "https://relay.example/",
                "r".repeat(22),
                "https://localhost:8443/",
                true
            )
        val device =
            Device(
                "one",
                "One",
                "localhost",
                8443,
                endpoints = listOf(Endpoint("lan", "localhost", 8443, "LAN", verified = true)),
                relays = listOf(relay)
            )
        val secrets = Secrets()
        secrets.entries[device.id] =
            Credentials(
                relay.tlsEndpoint,
                "agent",
                byteArrayOf(),
                "fixture",
                relays = listOf(RelayAccess(relay, "t".repeat(43)))
            )
        val opened = mutableListOf<Device>()
        val session =
            ConnectionSession(secrets, { true }, { candidate, _ ->
                opened += candidate
                Transport(
                    if (candidate.selectedRelay ==
                        null
                    ) {
                        FailureKind.UNREACHABLE
                    } else {
                        null
                    }
                )
            }, backgroundScope, { 10000 }, { testScheduler.currentTime }, dispatcher)
        session.foreground(true)
        session.connect(device)
        runCurrent()
        assertEquals(listOf(null, relay), opened.map { it.selectedRelay })
        assertEquals("Relay", session.state.value.connectionPath)
        assertNull(session.actionContext()) // No telemetry yet: execution must remain unavailable.
        session.networkChanged()
        runCurrent()
        val count = opened.size
        session.networkChanged()
        runCurrent()
        assertEquals(count, opened.size)
        advanceTimeBy(10001)
        runCurrent()
        assertEquals(count + 2, opened.size)
        val afterCooldown = opened.size
        session.networkChanged()
        runCurrent()
        session.disconnect()
        runCurrent()
        session.select(device.copy(relays = listOf(relay.copy(priority = 1))))
        session.foreground(false)
        session.foreground(true)
        advanceTimeBy(30000)
        runCurrent()
        assertEquals(afterCooldown, opened.size)
        assertEquals(ConnectionStatus.DISCONNECTED, session.state.value.status)
    }

    @Test fun modesPreferLanFallBackAndRecoverWithSamples() = runTest {
        val relay =
            RelayEndpoint(
                "relay",
                "https://relay.example/",
                "r".repeat(22),
                "https://localhost:8443/",
                true
            )
        val device =
            Device(
                "one",
                "Synthetic",
                "localhost",
                8443,
                endpoints = listOf(Endpoint("lan", "localhost", 8443, "LAN", verified = true)),
                relays = listOf(relay)
            )
        val secrets = Secrets().apply {
            entries[device.id] =
                Credentials(
                    relay.tlsEndpoint,
                    "agent",
                    byteArrayOf(),
                    "fixture",
                    relays = listOf(RelayAccess(relay, "t".repeat(43)))
                )
        }
        var lan = true
        val opened = mutableListOf<Pair<Device, Transport>>()
        val session = ConnectionSession(secrets, { true }, { candidate, _ ->
            Transport(
                if (candidate.selectedRelay == null &&
                    !lan
                ) {
                    FailureKind.UNREACHABLE
                } else {
                    null
                }
            ).also { opened += candidate to it }
        }, backgroundScope, {
            10000 + testScheduler.currentTime
        }, { testScheduler.currentTime }, StandardTestDispatcher(testScheduler))
        session.foreground(true)
        fun assertFresh(path: String) {
            opened.last().second.input.trySend(sample(10000 + testScheduler.currentTime))
            runCurrent()
            assertEquals(path, session.state.value.connectionPath)
            assertEquals(ConnectionStatus.CONNECTED, session.state.value.status)
            assertNotNull(session.state.value.sample)
            assertFalse(session.state.value.stale)
            val actionContext = requireNotNull(session.actionContext())
            assertEquals(device.id, actionContext.credentialDevice.id)
            assertEquals(device.host, actionContext.credentialDevice.host)
            assertEquals(device.port, actionContext.credentialDevice.port)
            assertEquals(path == "Relay", actionContext.device.selectedRelay != null)
        }
        session.connect(device)
        runCurrent()
        assertFresh("LAN")
        lan = false
        session.networkChanged()
        runCurrent()
        assertFresh("Relay")
        lan = true
        session.networkChanged()
        runCurrent()
        assertEquals("Relay", session.state.value.connectionPath)
        advanceTimeBy(10001)
        runCurrent()
        assertFresh("LAN")
        session.connect(device.copy(connectionMode = ConnectionMode.RELAY))
        runCurrent()
        assertFresh("Relay")
        lan = false
        val count = opened.size
        session.connect(device.copy(connectionMode = ConnectionMode.DIRECT))
        runCurrent()
        assertTrue(opened.drop(count).all { it.first.selectedRelay == null })
        assertNull(session.state.value.sample)
        session.disconnect()
    }

    @Test fun everySecurityFailureStopsBeforeRelayFallback() = runTest {
        val relay =
            RelayEndpoint(
                "relay",
                "https://relay.example/",
                "r".repeat(22),
                "https://localhost:8443/",
                true
            )
        val device =
            Device(
                "one",
                "Synthetic",
                "localhost",
                8443,
                endpoints = listOf(Endpoint("lan", "localhost", 8443, "LAN", verified = true)),
                relays = listOf(relay)
            )
        for (failure in listOf(
            FailureKind.AUTHENTICATION,
            FailureKind.CERTIFICATE,
            FailureKind.IDENTITY
        )) {
            val secrets = Secrets().apply {
                entries[device.id] =
                    Credentials(
                        relay.tlsEndpoint,
                        "agent",
                        byteArrayOf(),
                        "fixture",
                        relays = listOf(RelayAccess(relay, "t".repeat(43)))
                    )
            }
            var attempts = 0
            val session =
                ConnectionSession(secrets, { true }, { _, _ ->
                    attempts++
                    Transport(failure)
                }, backgroundScope, {
                    10000
                }, { testScheduler.currentTime }, StandardTestDispatcher(testScheduler))
            session.foreground(true)
            session.connect(device)
            runCurrent()
            assertEquals(ConnectionPolicy.status(failure), session.state.value.status)
            session.networkChanged()
            advanceTimeBy(30000)
            runCurrent()
            assertEquals(1, attempts)
            session.disconnect()
        }
    }

    @Test fun sessionFailsClosedAndRequiresTrustBeforeSendingToken() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val secrets = Secrets()
        val device = Device("one", "One", "127.0.0.1", 8443)
        secrets.entries[device.id] =
            Credentials("https://127.0.0.1:8443/", "agent", byteArrayOf(), "fixture")
        var requests = 0
        val session =
            ConnectionSession(secrets, { true }, { _, _ ->
                requests++
                Transport(FailureKind.AUTHENTICATION)
            }, backgroundScope, { 10000 }, { testScheduler.currentTime }, dispatcher)
        try {
            session.pair(
                device,
                InspectedCertificate(byteArrayOf(), "fixture", "fingerprint"),
                false,
                "fixture"
            )
            fail()
        } catch (
            _: IllegalArgumentException
        ) { }
        assertEquals(0, requests)
        session.foreground(true)
        session.connect(device)
        runCurrent()
        assertEquals(ConnectionStatus.AUTHENTICATION_FAILED, session.state.value.status)
        advanceTimeBy(60000)
        runCurrent()
        assertEquals(1, requests)
        session.unpair(device)
        runCurrent()
        assertNull(secrets.load(device))
    }

    @Test fun retriesNetworkFailuresThenSuspendsAndResumesOneTransport() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val secrets = Secrets()
        val device = Device("one", "One", "localhost", 8443)
        var requests = 0
        val transports = mutableListOf<Transport>()
        val session = ConnectionSession(
            secrets,
            { true },
            { _, _ ->
                requests++
                Transport(
                    if (requests ==
                        1
                    ) {
                        FailureKind.UNREACHABLE
                    } else {
                        null
                    }
                ).also { transports += it }
            },
            backgroundScope,
            { 10000 + testScheduler.currentTime },
            { testScheduler.currentTime },
            dispatcher
        )
        session.foreground(true)
        session.connect(device)
        runCurrent()
        assertEquals(ConnectionStatus.UNPAIRED, session.state.value.status)
        assertEquals(0, requests)
        secrets.entries[device.id] =
            Credentials("https://localhost:8443/", "agent", byteArrayOf(), "fixture")
        session.connect(device)
        runCurrent()
        assertEquals(ConnectionStatus.UNREACHABLE, session.state.value.status)
        advanceTimeBy(1201)
        runCurrent()
        assertEquals(2, requests)
        assertEquals(ConnectionStatus.CONNECTED, session.state.value.status)
        session.foreground(false)
        runCurrent()
        assertTrue(transports.last().closed)
        session.foreground(true)
        runCurrent()
        assertEquals(3, requests)
        session.disconnect()
    }

    @Test fun pairingValidatesAuthenticationThenSavesAndChecksStableAgentIdentity() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val secrets = Secrets()
        val device = Device("one", "One", "localhost", 8443)
        val session = ConnectionSession(
            secrets,
            { true },
            { _, _ -> Transport() },
            backgroundScope,
            { 10000 },
            { testScheduler.currentTime },
            dispatcher
        )
        val inspected = InspectedCertificate(byteArrayOf(1), "localhost", "fingerprint")
        try {
            session.pair(device, inspected, true, "invalid")
            fail()
        } catch (
            error: RemoteFailure
        ) {
            assertEquals(FailureKind.AUTHENTICATION, error.kind)
        }
        assertNull(secrets.load(device))
        assertEquals("agent", session.pair(device, inspected, true, "x".repeat(43)).id)
        assertEquals("agent", secrets.load(device)!!.agentId)
        secrets.entries[device.id] =
            Credentials("https://localhost:8443/", "different-agent", byteArrayOf(), "fixture")
        session.foreground(true)
        session.connect(device)
        runCurrent()
        assertEquals(ConnectionStatus.CERTIFICATE_MISMATCH, session.state.value.status)
        session.foreground(false)
        session.foreground(true)
        runCurrent()
        assertEquals(ConnectionStatus.CERTIFICATE_MISMATCH, session.state.value.status)
    }

    @Test fun endpointFallbackUsesOnlyVerifiedAllowedEndpointsAndStopsOnSecurityErrors() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val secrets = Secrets()
        val device = Device(
            "one",
            "One",
            "localhost",
            8443,
            endpoints = listOf(
                Endpoint(
                    "first",
                    "localhost",
                    9443,
                    "Preferred",
                    0,
                    verified = true
                ),
                Endpoint(
                    "untrusted",
                    "evil.example",
                    9443,
                    "Unverified",
                    1
                ),
                Endpoint(
                    "forged",
                    "other.example",
                    9443,
                    "Room-only",
                    2,
                    verified = true
                )
            )
        )
        secrets.entries[device.id] =
            Credentials(
                "https://localhost:8443/",
                "agent",
                byteArrayOf(),
                "fixture",
                allowedEndpoints = listOf("https://localhost:8443/", "https://localhost:9443/")
            )
        for (failure in listOf(
            FailureKind.UNREACHABLE,
            FailureKind.AUTHENTICATION,
            FailureKind.CERTIFICATE,
            FailureKind.IDENTITY
        )) {
            val attempted = mutableListOf<Int>()
            val session = ConnectionSession(secrets, { true }, { candidate, _ ->
                attempted += candidate.port
                Transport(if (candidate.port == 9443) failure else null)
            }, backgroundScope, { 10000 }, { testScheduler.currentTime }, dispatcher)
            session.foreground(true)
            session.connect(device)
            runCurrent()
            if (failure == FailureKind.UNREACHABLE) {
                assertEquals(listOf(9443, 8443), attempted)
                assertEquals("https://localhost:8443/", session.state.value.activeEndpoint)
            } else {
                assertEquals(listOf(9443), attempted)
                assertEquals(ConnectionPolicy.status(failure), session.state.value.status)
                advanceTimeBy(60000)
                runCurrent()
                assertEquals(1, attempted.size)
            }
            session.disconnect()
        }
    }

    @Test fun infoParsesHardwareAndRejectsInvalidInventoryAndCapabilities() {
        val gpu = """{"id":"pci-1","name":"GPU","usagePercent":0,"temperatureC":45,""" +
            """"hotspotTemperatureC":55,"vramUsedBytes":50,"vramTotalBytes":100,"vramUsagePercent":50}"""
        val info = """{"id":"agent","name":"PC","version":"0.3.0","apiVersion":1,"os":"linux",""" +
            """"cpuModel":"CPU","capabilities":["telemetry"],"networkInterface":"eth0","gpus":[$gpu]}"""
        val parsed = ApiCodec.info(info)
        assertEquals("eth0", parsed.networkInterface)
        assertEquals(50.0, parsed.gpus.single().vramPercent!!, 0.0)
        assertEquals(55.0, parsed.gpus.single().hotspot!!, 0.0)
        assertEquals(listOf("telemetry"), parsed.capabilities)
        for (bad in listOf(
            info.replace("[$gpu]", "[$gpu,$gpu]"),
            info.replace("usagePercent\":0", "usagePercent\":true"),
            info.replace("\"GPU\"", "\"${"x".repeat(257)}\""),
            info.replace("[\"telemetry\"]", "[1]"),
            info.replace("[\"telemetry\"]", "[${List(33) { "\"telemetry\"" }.joinToString()}]")
        )) {
            try {
                ApiCodec.info(bad)
                fail("Invalid API info accepted")
            } catch (
                error: RemoteFailure
            ) {
                assertEquals(FailureKind.MALFORMED, error.kind)
            }
        }
    }
}
