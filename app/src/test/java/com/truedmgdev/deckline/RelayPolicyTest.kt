package com.truedmgdev.deckline

import com.google.gson.JsonObject
import com.truedmgdev.deckline.data.relay.RelayValidation
import com.truedmgdev.deckline.data.remote.ConnectionPolicy
import com.truedmgdev.deckline.data.remote.EnrollmentFailure
import com.truedmgdev.deckline.data.remote.FailureKind
import com.truedmgdev.deckline.data.remote.PairingCodec
import com.truedmgdev.deckline.data.remote.RemoteFailure
import com.truedmgdev.deckline.data.remote.TransportPolicy
import com.truedmgdev.deckline.data.security.Credentials
import com.truedmgdev.deckline.data.security.RelayAccess
import com.truedmgdev.deckline.domain.model.ConnectionMode
import com.truedmgdev.deckline.domain.model.Device
import com.truedmgdev.deckline.domain.model.Endpoint
import com.truedmgdev.deckline.domain.model.RelayEndpoint
import java.io.ByteArrayOutputStream
import java.util.zip.DeflaterOutputStream
import okio.ByteString.Companion.toByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class RelayPolicyTest {
    private val relay =
        RelayEndpoint(
            "fixture",
            "https://relay.example/",
            "r".repeat(22),
            "https://192.0.2.1:8443/",
            true
        )
    private val device =
        Device(
            "fixture",
            "Agent",
            "192.0.2.1",
            8443,
            endpoints = listOf(Endpoint("direct", "192.0.2.1", 8443, "LAN", verified = true)),
            relays = listOf(relay)
        )
    private val credential =
        Credentials(
            relay.tlsEndpoint,
            "a".repeat(32),
            byteArrayOf(1),
            "inner-test-token",
            relays = listOf(RelayAccess(relay, "t".repeat(43)))
        )

    @Test fun modesAndPermissionGateEveryDirectCandidate() {
        val auto = TransportPolicy.candidates(device, credential, true)
        assertEquals(2, auto.size)
        assertNull(auto[0].selectedRelay)
        assertTrue(auto[0].fastDirect)
        assertEquals(relay, auto[1].selectedRelay)
        assertEquals(
            listOf(relay),
            TransportPolicy.candidates(device, credential, false).map {
                it.selectedRelay
            }
        )
        assertEquals(
            1,
            TransportPolicy.candidates(
                device.copy(connectionMode = ConnectionMode.DIRECT),
                credential,
                true
            ).size
        )
        assertEquals(
            relay,
            TransportPolicy.candidates(
                device.copy(connectionMode = ConnectionMode.RELAY),
                credential,
                true
            ).single().selectedRelay
        )
        assertTrue(
            TransportPolicy.candidates(device.copy(endpoints = emptyList()), credential, true).all {
                it.selectedRelay !=
                    null
            }
        )
    }

    @Test fun roomMetadataCannotAuthorizeAnotherRelayOrDevice() {
        val altered = relay.copy(route = "s".repeat(22))
        assertFalse(RelayValidation.same(relay, altered))
        try {
            TransportPolicy.candidates(
                device.copy(relays = listOf(altered), connectionMode = ConnectionMode.RELAY),
                credential,
                true
            )
            fail()
        } catch (
            e: RemoteFailure
        ) {
            assertEquals(FailureKind.CREDENTIALS, e.kind)
        }
        assertFalse(ConnectionPolicy.terminal(FailureKind.RELAY_UNREACHABLE))
        assertTrue(ConnectionPolicy.terminal(FailureKind.RELAY_DENIED))
        assertTrue(ConnectionPolicy.terminal(FailureKind.IDENTITY))
        assertTrue(ConnectionPolicy.terminal(FailureKind.CERTIFICATE))
    }
    private fun payload(): JsonObject = JsonObject().apply {
        addProperty("protocol", "deckline-pair")
        addProperty("version", 2)
        addProperty("agentId", "a".repeat(32))
        addProperty("name", "Relay fixture")
        add(
            "endpoints",
            com.google.gson.JsonArray().apply {
                add(
                    JsonObject().apply {
                        addProperty("url", relay.tlsEndpoint)
                        addProperty("label", "LAN")
                        addProperty("transport", "direct")
                    }
                )
            }
        )
        addProperty("tlsEndpoint", relay.tlsEndpoint)
        addProperty("fingerprint", "F".repeat(64))
        addProperty("sessionId", "s".repeat(22))
        addProperty("secret", "x".repeat(43))
        addProperty("expiresAt", 1120000)
        add(
            "relay",
            JsonObject().apply {
                addProperty("url", relay.url)
                addProperty("route", relay.route)
                addProperty("admission", "t".repeat(43))
            }
        )
    }
    private fun compressed(text: String): String {
        val out = ByteArrayOutputStream()
        DeflaterOutputStream(out).use { it.write(text.toByteArray()) }
        return "DLP2:" +
            out.toByteArray().toByteString().base64Url().trimEnd('=')
    }

    @Test fun compactQrRetainsLogicalIdentityAndSeparatesCapabilities() {
        val q = PairingCodec.parse(compressed(payload().toString()), 1000000)
        assertEquals(relay.tlsEndpoint, q.tlsEndpoint)
        assertEquals(relay.url, q.relay!!.endpoint.url)
        assertEquals("t".repeat(43), q.relay!!.admission)
        assertEquals("x".repeat(43), q.secret)
        assertFalse(q.toString().contains(q.secret))
        assertFalse(q.relay.toString().contains(q.relay!!.admission))
    }

    @Test fun compressedBombTrailingDataAndUntrustedRoutingAreRejectedOffline() {
        val p = payload()
        val invalid =
            mutableListOf(
                compressed("x".repeat(5000)),
                compressed(p.toString()) + "AAAA",
                "DLP2:!",
                compressed(p.toString().dropLast(1) + ",\"version\":2}")
            )
        p.getAsJsonObject("relay").addProperty("agentToken", "forbidden")
        invalid += compressed(p.toString())
        p.getAsJsonObject("relay").remove("agentToken")
        p.addProperty("tlsEndpoint", "https://other.example/")
        invalid += compressed(p.toString())
        for (text in invalid) {
            try {
                PairingCodec.parse(text, 1000000)
                fail("invalid QR accepted")
            } catch (
                _: EnrollmentFailure
            ) {}
        }
    }
}
