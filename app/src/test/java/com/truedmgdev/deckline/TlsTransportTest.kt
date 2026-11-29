package com.truedmgdev.deckline

import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import com.truedmgdev.deckline.data.remote.AgentTransport
import com.truedmgdev.deckline.data.remote.EnrollmentExchange
import com.truedmgdev.deckline.data.remote.FailureKind
import com.truedmgdev.deckline.data.remote.PairingCode
import com.truedmgdev.deckline.data.remote.RemoteFailure
import com.truedmgdev.deckline.data.remote.TrustedTransport
import com.truedmgdev.deckline.data.security.Credentials
import com.truedmgdev.deckline.domain.model.Device
import java.net.InetSocketAddress
import java.nio.file.Files
import java.security.KeyStore
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class TlsTransportTest {
    @Test fun actualTlsPinsHostnamesAndNeverSendsTokenDuringInspection() = runBlocking {
        val directory = Files.createTempDirectory("deckline-tls-fixture").toFile()
        val keyStoreFile = java.io.File(directory, "fixture.p12")
        val process = ProcessBuilder(
            java.io.File(System.getProperty("java.home"), "bin/keytool").absolutePath,
            "-genkeypair", "-alias", "fixture", "-keystore", keyStoreFile.absolutePath,
            "-storetype", "PKCS12", "-storepass", "fixture-only", "-keyalg", "EC",
            "-groupname", "secp256r1", "-dname", "CN=localhost", "-ext", "SAN=dns:localhost",
            "-validity", "2", "-noprompt"
        ).redirectErrorStream(true).redirectOutput(java.io.File(directory, "keytool.log")).start()
        assertTrue(process.waitFor(15, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(0, process.exitValue())
        val keyStore = KeyStore.getInstance("PKCS12").apply {
            keyStoreFile.inputStream().use { load(it, "fixture-only".toCharArray()) }
        }
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(keyStore, "fixture-only".toCharArray())
        }
        val ssl = SSLContext.getInstance("TLS").apply { init(keys.keyManagers, null, null) }
        val server = HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 8)
        server.httpsConfigurator = HttpsConfigurator(ssl)
        val requests = AtomicInteger()
        server.createContext("/api/v1/info") { exchange ->
            requests.incrementAndGet()
            val authorized = exchange.requestHeaders.getFirst("Authorization") == "Bearer fixture"
            val body = if (authorized) {
                """{"id":"fixture","name":"Fixture","version":"0.3.0","apiVersion":1,""" +
                    """"os":"linux","cpuModel":"Test CPU","capabilities":["telemetry"],"gpus":[]}"""
            } else {
                "{}"
            }
            exchange.sendResponseHeaders(
                if (authorized) 200 else 401,
                body.toByteArray().size.toLong()
            )
            exchange.responseBody.use { it.write(body.toByteArray()) }
        }
        val enrollmentRequests = AtomicInteger()
        var wrongIdentity = false
        var enrollmentStatus = 201
        server.createContext("/api/v1/enroll") { exchange ->
            enrollmentRequests.incrementAndGet()
            val request = exchange.requestBody.bufferedReader().use { it.readText() }
            assertTrue(request.contains("\"secret\":\"${"x".repeat(43)}\""))
            val agentId = if (wrongIdentity) "b".repeat(32) else "a".repeat(32)
            val body = """{"agentId":"$agentId","clientId":"${"c".repeat(
                22
            )}","token":"${"t".repeat(43)}","enrolledAt":1}"""
            exchange.sendResponseHeaders(enrollmentStatus, body.toByteArray().size.toLong())
            exchange.responseBody.use { it.write(body.toByteArray()) }
        }
        server.start()
        try {
            val device = Device("fixture", "Fixture", "localhost", server.address.port)
            val inspected = TrustedTransport.inspect(device)
            assertEquals(0, requests.get())
            assertEquals(64, inspected.fingerprint.length)
            fun code(fp: String = inspected.fingerprint, host: String = "localhost") = PairingCode(
                "a".repeat(32),
                "Fixture",
                listOf("https://$host:${server.address.port}/"),
                fp,
                "s".repeat(22),
                "x".repeat(43),
                System.currentTimeMillis() + 120000
            )
            for (bad in listOf(code("F".repeat(64)), code(host = "127.0.0.1"))) {
                try {
                    EnrollmentExchange.redeem(bad, "Fixture")
                    fail("secret sent before verifying QR trust/SAN")
                } catch (
                    error: RemoteFailure
                ) {
                    assertEquals(FailureKind.CERTIFICATE, error.kind)
                }
            }
            assertEquals(0, enrollmentRequests.get())
            val issued = EnrollmentExchange.redeem(code(), "Fixture")
            assertEquals("c".repeat(22), issued.clientId)
            assertEquals(1, enrollmentRequests.get())
            wrongIdentity = true
            try {
                EnrollmentExchange.redeem(code(), "Fixture")
                fail("identity mismatch accepted")
            } catch (
                error: RemoteFailure
            ) {
                assertEquals(FailureKind.IDENTITY, error.kind)
            }
            for ((status, expected) in listOf(
                409 to com.truedmgdev.deckline.data.remote.EnrollmentProblem.REJECTED,
                429 to com.truedmgdev.deckline.data.remote.EnrollmentProblem.BUSY
            )) {
                enrollmentStatus = status
                try {
                    EnrollmentExchange.redeem(code(), "Fixture")
                    fail("enrollment error accepted")
                } catch (error: com.truedmgdev.deckline.data.remote.EnrollmentFailure) {
                    assertEquals(expected, error.problem)
                }
            }
            enrollmentStatus = 400
            try {
                EnrollmentExchange.redeem(code(), "Fixture")
                fail("malformed request reported as an expired session")
            } catch (error: RemoteFailure) {
                assertEquals(FailureKind.MALFORMED, error.kind)
            }

            val cert = TrustedTransport.certificate(inspected.der)
            assertTrue(TrustedTransport.matchesHost("localhost", cert))
            assertFalse(TrustedTransport.matchesHost("127.0.0.1", cert))
            try {
                TrustedTransport.inspect(device.copy(host = "127.0.0.1"))
                fail("IP SAN mismatch")
            } catch (
                error: RemoteFailure
            ) {
                assertEquals(FailureKind.CERTIFICATE, error.kind)
            }
            AgentTransport(device, Credentials("", "fixture", inspected.der, "fixture")).use {
                assertEquals("fixture", it.info().id)
            }
            AgentTransport(device, Credentials("", "fixture", inspected.der, "invalid")).use {
                try {
                    it.info()
                    fail("authentication bypass")
                } catch (
                    error: RemoteFailure
                ) {
                    assertEquals(FailureKind.AUTHENTICATION, error.kind)
                }
            }
            val changed = inspected.der.copyOf().apply {
                this[lastIndex] =
                    (this[lastIndex].toInt() xor 1).toByte()
            }
            val before = requests.get()
            AgentTransport(device, Credentials("", "fixture", changed, "fixture")).use {
                try {
                    it.info()
                    fail("unexpected certificate accepted")
                } catch (
                    error: RemoteFailure
                ) {
                    assertEquals(FailureKind.CERTIFICATE, error.kind)
                }
            }
            assertEquals(before, requests.get())
        } finally {
            server.stop(0)
            directory.deleteRecursively()
        }
    }
}
