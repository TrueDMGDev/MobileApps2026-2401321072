package com.truedmgdev.deckline

import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import com.truedmgdev.deckline.data.remote.ActionFailure
import com.truedmgdev.deckline.data.remote.AgentTransport
import com.truedmgdev.deckline.data.security.Credentials
import com.truedmgdev.deckline.data.security.RelayAccess
import com.truedmgdev.deckline.domain.model.Device
import com.truedmgdev.deckline.domain.model.RelayEndpoint
import io.netty.bootstrap.ServerBootstrap
import io.netty.buffer.Unpooled
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelInboundHandlerAdapter
import io.netty.channel.ChannelInitializer
import io.netty.channel.SimpleChannelInboundHandler
import io.netty.channel.nio.NioEventLoopGroup
import io.netty.channel.socket.SocketChannel
import io.netty.channel.socket.nio.NioServerSocketChannel
import io.netty.handler.codec.http.DefaultFullHttpResponse
import io.netty.handler.codec.http.FullHttpRequest
import io.netty.handler.codec.http.HttpObjectAggregator
import io.netty.handler.codec.http.HttpResponseStatus
import io.netty.handler.codec.http.HttpServerCodec
import io.netty.handler.codec.http.HttpVersion
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame
import io.netty.handler.codec.http.websocketx.WebSocketFrame
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandler
import io.netty.handler.ssl.SslContextBuilder
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.file.Files
import java.security.KeyStore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Exercises the actual Android action gateway and tunnel implementation on the JVM.
 * The WS adapter is an isolated byte bridge.
 * Production broker authorization is tested in Go.
 */
class ActionTlsTest {
    @Test fun actionGatewayUsesPinnedTlsInsideTunnelAndNeverRetriesPost() = runBlocking {
        val directory = Files.createTempDirectory("deckline-action-tls").toFile()
        val keyFile = java.io.File(directory, "fixture.p12")
        val keytool =
            java.io.File(System.getProperty("java.home"), "bin/keytool").absolutePath
        val generated = ProcessBuilder(
            keytool, "-genkeypair", "-alias", "fixture", "-keystore", keyFile.path,
            "-storetype", "PKCS12", "-storepass", "fixture-only", "-keyalg", "EC",
            "-groupname", "secp256r1",
            "-dname", "CN=localhost", "-ext", "SAN=dns:localhost", "-validity", "2", "-noprompt"
        )
            .redirectErrorStream(
                true
            ).redirectOutput(java.io.File(directory, "keytool.log")).start()
        assertTrue(generated.waitFor(15, TimeUnit.SECONDS))
        assertEquals(0, generated.exitValue())
        val keys = KeyStore.getInstance("PKCS12").apply {
            keyFile.inputStream().use { load(it, "fixture-only".toCharArray()) }
        }
        val keyManagers = KeyManagerFactory.getInstance(
            KeyManagerFactory.getDefaultAlgorithm()
        ).apply {
            init(keys, "fixture-only".toCharArray())
        }
        val trust = TrustManagerFactory.getInstance(
            TrustManagerFactory.getDefaultAlgorithm()
        ).apply {
            init(keys)
        }
        val tls = SSLContext.getInstance("TLS").apply {
            init(keyManagers.keyManagers, trust.trustManagers, null)
        }
        val server = HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 8)
        server.httpsConfigurator = HttpsConfigurator(tls)
        val posts = AtomicInteger()
        val received = AtomicInteger()
        val mediaPosts = AtomicInteger()
        val level = AtomicInteger(40)
        val request = "00000000-0000-0000-0000-000000000001"
        val result = """{"id":"execution","requestId":"$request","actionId":"fixture",""" +
            """"state":"completed"}"""
        server.createContext("/api/v1/") { exchange ->
            received.incrementAndGet()
            assertEquals("Bearer fixture-token", exchange.requestHeaders.getFirst("Authorization"))
            val path = exchange.requestURI.path
            val body: String
            val status: Int
            when {
                path == "/api/v1/media" -> {
                    status = 200
                    body = """{"players":[{"id":"player","instance":"instance","name":"Fixture",
                        "playback":"Playing","title":"Track ${mediaPosts.get()}","artist":"",
                        "album":"","trackId":"track","durationMs":10000,"positionMs":1000,
                        "controls":["next"],"shuffle":null,"repeat":null,"volume":null}],
                        "active":"player"}
                    """.trimIndent()
                }

                path == "/api/v1/audio" -> {
                    status = 200
                    body = """{"targets":[{"id":"output","kind":"output","name":"Fixture",
                        "volume":${level.get()},"mute":true,"amplified":false,
                        "controls":["volume","mute"]}],"defaultOutput":"output",
                        "defaultInput":""}
                    """.trimIndent()
                }

                path.endsWith("/control") -> {
                    val sent = com.google.gson.JsonParser.parseString(
                        exchange.requestBody.bufferedReader().readText()
                    ).asJsonObject
                    if (path.contains("/media/")) {
                        mediaPosts.incrementAndGet()
                    } else {
                        level.set(sent.get("volume").asInt)
                    }
                    status = 202
                    body = """{"requestId":"$request","status":"accepted"}"""
                }

                path == "/api/v1/actions" -> {
                    status = 200
                    body =
                        """{"actions":[{"id":"fixture","name":"Fixture","description":"","type":"command","enabled":true,"confirmation":true,"availability":"available","timeoutSeconds":1}]}"""
                }

                path.endsWith("/confirmations") -> {
                    assertTrue(exchange.requestBody.bufferedReader().readText().contains(request))
                    status = 201
                    body = """{"token":"${"c".repeat(43)}","expiresAt":1}"""
                }

                path == "/api/v1/actions/oversized/execute" -> {
                    status = 503
                    body = "x".repeat(100000)
                }

                path == "/api/v1/actions/fixture/execute" -> {
                    posts.incrementAndGet()
                    val sent = exchange.requestBody.bufferedReader().readText()
                    assertTrue(sent.contains(request))
                    assertTrue(sent.contains("confirmation"))
                    status = 202
                    body = result
                }

                path.contains("/executions/") -> {
                    status = 200
                    body = result
                }

                path.endsWith("/stream") -> {
                    status = 404
                    body = "{}"
                }

                else -> {
                    status = 403
                    body = """{"error":{"code":"action_unauthorized"}}"""
                }
            }
            exchange.sendResponseHeaders(status, body.toByteArray().size.toLong())
            exchange.responseBody.use { it.write(body.toByteArray()) }
        }
        server.start()
        val boss = NioEventLoopGroup(1)
        val workers = NioEventLoopGroup(1)
        val admission = "a".repeat(43)
        val route = "r".repeat(22)
        val ssl = SslContextBuilder.forServer(keyManagers).build()
        val channel = ServerBootstrap().group(
            boss,
            workers
        ).channel(NioServerSocketChannel::class.java)
            .childHandler(object : ChannelInitializer<SocketChannel>() {
                override fun initChannel(ch: SocketChannel) {
                    ch.pipeline().addLast(
                        ssl.newHandler(ch.alloc()),
                        HttpServerCodec(),
                        HttpObjectAggregator(8192)
                    )
                    ch.pipeline().addLast(object : ChannelInboundHandlerAdapter() {
                        override fun channelRead(ctx: ChannelHandlerContext, message: Any) {
                            if (message is FullHttpRequest &&
                                message.headers().get("Authorization") != "Bearer $admission"
                            ) {
                                io.netty.util.ReferenceCountUtil.release(message)
                                ctx.writeAndFlush(
                                    DefaultFullHttpResponse(
                                        HttpVersion.HTTP_1_1,
                                        HttpResponseStatus.FORBIDDEN
                                    )
                                ).addListener {
                                    ctx.close()
                                }
                            } else {
                                ctx.fireChannelRead(message)
                            }
                        }
                    })
                    ch.pipeline().addLast(
                        WebSocketServerProtocolHandler(
                            "/relay/v1/routes/$route/client",
                            null,
                            false,
                            16384
                        )
                    )
                    ch.pipeline().addLast(object : SimpleChannelInboundHandler<WebSocketFrame>() {
                        @Volatile private var socket: Socket? = null
                        override fun userEventTriggered(ctx: ChannelHandlerContext, event: Any) {
                            if (event is WebSocketServerProtocolHandler.HandshakeComplete) {
                                val inner = Socket("127.0.0.1", server.address.port)
                                socket = inner
                                Thread {
                                    try {
                                        val buffer = ByteArray(4096)
                                        while (true) {
                                            val n = inner.getInputStream().read(buffer)
                                            if (n < 0) break
                                            ctx.writeAndFlush(
                                                BinaryWebSocketFrame(
                                                    Unpooled.copiedBuffer(buffer, 0, n)
                                                )
                                            ).syncUninterruptibly()
                                        }
                                    } catch (_: Exception) {
                                    } finally {
                                        inner.close()
                                        ctx.close()
                                    }
                                }.apply {
                                    isDaemon = true
                                    start()
                                }
                            } else {
                                ctx.fireUserEventTriggered(event)
                            }
                        }
                        override fun channelRead0(
                            ctx: ChannelHandlerContext,
                            frame: WebSocketFrame
                        ) {
                            if (frame is BinaryWebSocketFrame) {
                                val bytes = ByteArray(frame.content().readableBytes())
                                frame.content().readBytes(bytes)
                                requireNotNull(socket).getOutputStream().apply {
                                    write(bytes)
                                    flush()
                                }
                            }
                        }
                        override fun channelInactive(ctx: ChannelHandlerContext) {
                            socket?.close()
                        }
                    })
                }
            }).bind("127.0.0.1", 0).sync().channel()
        try {
            val port = (channel.localAddress() as InetSocketAddress).port
            val endpoint =
                RelayEndpoint(
                    "fixture",
                    "https://localhost:$port/",
                    route,
                    "https://localhost:${server.address.port}/",
                    true
                )
            val device =
                Device(
                    "fixture",
                    "Fixture",
                    "localhost",
                    server.address.port,
                    selectedRelay = endpoint
                )
            val credential =
                Credentials(
                    endpoint.tlsEndpoint,
                    "fixture",
                    keys.getCertificate("fixture").encoded,
                    "fixture-token",
                    relays = listOf(RelayAccess(endpoint, admission))
                )
            AgentTransport(device, credential, tls).use { gateway ->
                assertEquals("Track 0", gateway.media().players.single().title)
                assertEquals(40.0, gateway.audio().targets.single().volume, 0.0)
                val mediaCommand = com.google.gson.JsonObject().apply {
                    addProperty("requestId", request)
                    addProperty("target", "player")
                    addProperty("instance", "instance")
                    addProperty("command", "next")
                }
                assertEquals("accepted", gateway.control("media", mediaCommand).status)
                assertEquals("Track 1", gateway.media().players.single().title)
                assertEquals(1, mediaPosts.get())
                val audioCommand = com.google.gson.JsonObject().apply {
                    addProperty("requestId", request)
                    addProperty("target", "output")
                    addProperty("command", "volume")
                    addProperty("volume", 55)
                }
                assertEquals("accepted", gateway.control("audio", audioCommand).status)
                val observed = gateway.audio().targets.single()
                assertEquals(55.0, observed.volume, 0.0)
                assertTrue(observed.mute)
                AgentTransport(device.copy(selectedRelay = null), credential).use { direct ->
                    assertEquals("Track 1", direct.media().players.single().title)
                    assertEquals(55.0, direct.audio().targets.single().volume, 0.0)
                }
                assertEquals("fixture", gateway.actions().single().id)
                val confirmation = gateway.confirmation("fixture", request)
                assertEquals("c".repeat(43), confirmation)
                assertEquals("completed", gateway.execute("fixture", request, confirmation).state)
                assertEquals("completed", gateway.execution("execution").state)
                assertEquals(1, posts.get())
                try {
                    gateway.execute("denied", request, null)
                    fail("unauthorized")
                } catch (
                    e: ActionFailure
                ) {
                    assertEquals("action_unauthorized", e.code)
                }
                try {
                    gateway.execute("oversized", request, null)
                    fail("oversized error body")
                } catch (e: ActionFailure) {
                    assertEquals("result_unknown", e.code)
                }
                assertTrue(!gateway.stream { error("404 must fall back to polling") })
            }
            val before = received.get()
            val denied =
                Credentials(
                    endpoint.tlsEndpoint,
                    "fixture",
                    credential.certificate,
                    "fixture-token",
                    relays = listOf(RelayAccess(endpoint, "b".repeat(43)))
                )
            AgentTransport(device, denied, tls).use { gateway ->
                try {
                    gateway.actions()
                    fail("outer admission")
                } catch (_: ActionFailure) {}
            }
            assertEquals(before, received.get())
            assertEquals(1, posts.get())
        } finally {
            channel.close().sync()
            boss.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync()
            workers.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync()
            server.stop(0)
            directory.deleteRecursively()
        }
    }
}
