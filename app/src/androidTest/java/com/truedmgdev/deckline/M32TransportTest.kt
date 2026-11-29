package com.truedmgdev.deckline

import android.util.Base64
import androidx.test.platform.app.InstrumentationRegistry
import com.truedmgdev.deckline.data.remote.AgentTransport
import com.truedmgdev.deckline.data.remote.EnrollmentExchange
import com.truedmgdev.deckline.data.remote.FailureKind
import com.truedmgdev.deckline.data.remote.PairingCode
import com.truedmgdev.deckline.data.remote.PairingCodec
import com.truedmgdev.deckline.data.remote.RemoteFailure
import com.truedmgdev.deckline.data.remote.TrustedTransport
import com.truedmgdev.deckline.data.security.RelayAccess
import com.truedmgdev.deckline.domain.model.Device
import java.io.ByteArrayInputStream
import java.security.KeyStore
import java.security.cert.CertificateFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Opt-in emulator trust is scoped to the generated fixture CA. */
@HumanAcceptance
class M32TransportTest {
    private class Complete : Exception()

    @Test fun enrollmentAndTelemetryUseProductionBrokerAndRejectMaliciousRouting() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("m32Fixture") == "true")
        require(
            android.os.Build.FINGERPRINT.contains("generic") ||
                android.os.Build.MODEL.contains("sdk")
        )
        val q = JSONObject(String(Base64.decode(args.getString("fixture"), Base64.DEFAULT)))
        val inner = Base64.decode(q.getString("innerDer"), Base64.DEFAULT)
        val outer = Base64.decode(q.getString("outerDer"), Base64.DEFAULT)
        val roots = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null)
            setCertificateEntry(
                "fixture",
                CertificateFactory.getInstance(
                    "X.509"
                ).generateCertificate(ByteArrayInputStream(outer))
            )
        }
        val trust = TrustManagerFactory.getInstance(
            TrustManagerFactory.getDefaultAlgorithm()
        ).apply {
            init(roots)
        }
        val tls = SSLContext.getInstance("TLS").apply { init(null, trust.trustManagers, null) }
        val logical = "https://agent.invalid/"
        val payload = JSONObject().put(
            "protocol",
            "deckline-pair"
        ).put("version", 2).put("agentId", "a".repeat(32)).put("name", "Relay fixture")
            .put(
                "endpoints",
                JSONArray().put(
                    JSONObject().put(
                        "url",
                        logical
                    ).put("label", "Logical TLS").put("transport", "direct")
                )
            )
            .put(
                "tlsEndpoint",
                logical
            ).put(
                "fingerprint",
                TrustedTransport.fingerprint(inner)
            ).put("sessionId", "s".repeat(22)).put("secret", "x".repeat(43)).put(
                "expiresAt",
                System.currentTimeMillis() + 120000
            )
            .put(
                "relay",
                JSONObject().put(
                    "url",
                    "https://127.0.0.1:18446/"
                ).put("route", q.getString("route")).put("admission", q.getString("admission"))
            )
        val code = PairingCodec.parse(payload.toString())
        val credential = EnrollmentExchange.redeem(code, "Emulator fixture", tls)
        assertEquals("a".repeat(32), credential.agentId)
        val device =
            Device(
                "isolated-test",
                "Fixture",
                "agent.invalid",
                443,
                selectedRelay = code.relay!!.endpoint
            )
        AgentTransport(device, credential, tls).use { transport ->
            assertEquals(credential.agentId, transport.info().id)
            var count = 0
            try {
                withTimeout(8000) {
                    transport.stream { sample ->
                        assertEquals(12.5, sample.cpu!!, 0.0)
                        count++
                        if (count ==
                            3
                        ) {
                            throw Complete()
                        }
                    }
                }
            } catch (_: Complete) {}
            assertEquals(3, count)
        }
        for ((route, admission, expected) in listOf(
            Triple(
                q.getString("wrongRoute"),
                q.getString("wrongAdmission"),
                FailureKind.CERTIFICATE
            ),
            Triple(q.getString("route"), "d".repeat(43), FailureKind.RELAY_DENIED)
        )) {
            val access = RelayAccess(code.relay!!.endpoint.copy(route = route), admission)
            val malicious =
                PairingCode(
                    code.agentId, code.name, code.endpoints, code.fingerprint,
                    code.sessionId, code.secret, code.expiresAt, access, logical
                )
            try {
                EnrollmentExchange.redeem(malicious, "Must not enroll", tls)
                fail("malicious routing accepted")
            } catch (
                e: RemoteFailure
            ) {
                assertEquals(expected, e.kind)
            }
        }
        assertTrue(credential.token == "t".repeat(43))
    }
}
