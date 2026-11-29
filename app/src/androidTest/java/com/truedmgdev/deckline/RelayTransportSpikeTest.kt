package com.truedmgdev.deckline

import android.util.Base64
import androidx.test.platform.app.InstrumentationRegistry
import com.truedmgdev.deckline.data.relay.TunnelSocketFactory
import com.truedmgdev.deckline.data.remote.TrustedTransport
import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.net.Proxy
import java.net.URI
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Opt-in emulator-only fixture. Public test certificates are arguments, never real credentials. */
@HumanAcceptance
class RelayTransportSpikeTest {
    @Test fun androidPinnedHttpsAndWssOverOutboundRelay() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("relaySpike") == "true")
        val inner = Base64.decode(requireNotNull(args.getString("innerDer")), Base64.DEFAULT)
        val outer = Base64.decode(requireNotNull(args.getString("outerDer")), Base64.DEFAULT)
        val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null)
            setCertificateEntry(
                "fixture",
                CertificateFactory.getInstance("X.509")
                    .generateCertificate(ByteArrayInputStream(outer))
            )
        }
        val trust = TrustManagerFactory.getInstance(
            TrustManagerFactory.getDefaultAlgorithm()
        ).apply {
            init(store)
        }
        val outerTls = SSLContext.getInstance("TLS").apply { init(null, trust.trustManagers, null) }
        fun client(host: String, pin: ByteArray = inner): OkHttpClient =
            TrustedTransport.client(pin).newBuilder()
                .socketFactory(
                    TunnelSocketFactory(
                        URI("wss://127.0.0.1:18445/client"),
                        "Bearer fixture-outer-admission-not-production",
                        host,
                        443,
                        outerTls
                    )
                )
                .dns(object : Dns {
                    override fun lookup(requested: String): List<InetAddress> {
                        // Resolving the logical hostname through a real DNS server is forbidden.
                        assertEquals(host, requested)
                        return listOf(InetAddress.getByAddress(host, byteArrayOf(127, 0, 0, 1)))
                    }
                }).proxy(Proxy.NO_PROXY).build()
        fun close(client: OkHttpClient) {
            client.dispatcher.cancelAll()
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
        val valid = client("agent.invalid")
        try {
            val response = valid.newCall(
                Request.Builder().url("https://agent.invalid/api/v1/info")
                    .header("Authorization", "Bearer fixture-inner-token-not-production").build()
            ).execute()
            response.use {
                assertEquals(200, it.code)
                assertTrue(requireNotNull(it.body).string().contains("TLS spike"))
            }
            val arrived = CountDownLatch(3)
            var streamError: Throwable? = null
            var telemetry: String? = null
            val socket = valid.newWebSocket(
                Request.Builder()
                    .url("wss://agent.invalid/api/v1/telemetry/stream")
                    .header("Authorization", "Bearer fixture-inner-token-not-production").build(),
                object : WebSocketListener() {
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        telemetry = text
                        arrived.countDown()
                    }
                    override fun onFailure(
                        webSocket: WebSocket,
                        t: Throwable,
                        response: Response?
                    ) {
                        streamError = t
                        while (arrived.count > 0) arrived.countDown()
                    }
                }
            )
            try {
                assertTrue("Inner WSS did not respond", arrived.await(12, TimeUnit.SECONDS))
                streamError?.let { throw it }
                assertTrue(requireNotNull(telemetry).contains("ciphertext-marker-not-plaintext"))
            } finally {
                socket.cancel()
            }
        } finally {
            close(valid)
        }
        for ((host, pin) in listOf(
            "wrong.invalid" to inner,
            "agent.invalid" to
                inner.copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() }
        )) {
            val invalid = client(host, pin)
            try {
                try {
                    invalid.newCall(
                        Request.Builder().url("https://$host/api/v1/info")
                            .header(
                                "Authorization",
                                "Bearer fixture-inner-token-not-production"
                            ).build()
                    ).execute().close()
                    fail("Agent certificate/SAN substitution accepted")
                } catch (expected: javax.net.ssl.SSLException) {
                    // Exact pin and logical hostname are checked before sending the HTTP token.
                }
            } finally {
                close(invalid)
            }
        }
    }
}
