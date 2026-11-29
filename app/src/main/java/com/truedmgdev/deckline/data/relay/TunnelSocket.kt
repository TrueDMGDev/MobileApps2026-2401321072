package com.truedmgdev.deckline.data.relay

import com.truedmgdev.deckline.data.remote.FailureKind
import com.truedmgdev.deckline.data.remote.RemoteFailure
import io.netty.bootstrap.Bootstrap
import io.netty.buffer.Unpooled
import io.netty.channel.Channel
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelInitializer
import io.netty.channel.ChannelOption
import io.netty.channel.SimpleChannelInboundHandler
import io.netty.channel.nio.NioEventLoopGroup
import io.netty.channel.socket.SocketChannel
import io.netty.channel.socket.nio.NioSocketChannel
import io.netty.handler.codec.CorruptedFrameException
import io.netty.handler.codec.http.DefaultHttpHeaders
import io.netty.handler.codec.http.HttpClientCodec
import io.netty.handler.codec.http.HttpObjectAggregator
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame
import io.netty.handler.codec.http.websocketx.CloseWebSocketFrame
import io.netty.handler.codec.http.websocketx.WebSocketClientHandshakeException
import io.netty.handler.codec.http.websocketx.WebSocketClientProtocolConfig
import io.netty.handler.codec.http.websocketx.WebSocketClientProtocolHandler
import io.netty.handler.codec.http.websocketx.WebSocketClientProtocolHandler.ClientHandshakeStateEvent
import io.netty.handler.codec.http.websocketx.WebSocketFrame
import io.netty.handler.codec.http.websocketx.WebSocketFrameAggregator
import io.netty.handler.ssl.SslHandler
import io.netty.handler.timeout.WriteTimeoutHandler
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketImpl
import java.net.SocketTimeoutException
import java.net.URI
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import javax.net.ssl.SSLContext

/** One private outbound WSS byte stream; no listener, arbitrary destination or plaintext API. */
class TunnelSocket(
    private val relay: URI,
    private val authorization: String,
    private val logicalHost: String,
    private val logicalPort: Int,
    private val outerTls: SSLContext = SSLContext.getDefault()
) : Socket(null as SocketImpl?) {
    private val incoming = ArrayBlockingQueue<ByteArray>(4)
    private val ready = CountDownLatch(1)
    private val group = NioEventLoopGroup(1)

    @Volatile private var channel: Channel? = null

    @Volatile private var ended = false

    @Volatile private var connected = false

    @Volatile private var failure: IOException? = null
    private var timeout = 8000
    private var current = byteArrayOf()
    private var offset = 0

    override fun connect(endpoint: SocketAddress, timeout: Int) {
        check(!connected && !ended)
        require(
            relay.scheme == "wss" && relay.host != null && relay.userInfo == null &&
                relay.rawQuery == null && relay.fragment == null
        )
        val target = endpoint as? InetSocketAddress ?: throw IOException("Invalid logical address")
        require(target.port == logicalPort && target.hostString == logicalHost)
        val port = if (relay.port == -1) 443 else relay.port
        try {
            val bootstrap = Bootstrap().group(group).channel(NioSocketChannel::class.java)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, timeout.coerceIn(100, 8000))
                .option(ChannelOption.SO_RCVBUF, 32768)
                .handler(object : ChannelInitializer<SocketChannel>() {
                    override fun initChannel(ch: SocketChannel) {
                        val engine = outerTls.createSSLEngine(relay.host, port).apply {
                            useClientMode = true
                            enabledProtocols =
                                enabledProtocols.filter {
                                    it == "TLSv1.2" || it == "TLSv1.3"
                                }.toTypedArray()
                            sslParameters = sslParameters.apply {
                                endpointIdentificationAlgorithm = "HTTPS"
                            }
                        }
                        val protocol = WebSocketClientProtocolConfig.newBuilder()
                            .webSocketUri(relay).allowExtensions(false)
                            .maxFramePayloadLength(16384).handshakeTimeoutMillis(8000)
                            .customHeaders(DefaultHttpHeaders().set("Authorization", authorization))
                            .build()
                        ch.pipeline().addLast(
                            SslHandler(engine),
                            HttpClientCodec(4096, 8192, 16384),
                            HttpObjectAggregator(8192),
                            WebSocketClientProtocolHandler(protocol),
                            WebSocketFrameAggregator(16384),
                            WriteTimeoutHandler(5),
                            object : SimpleChannelInboundHandler<WebSocketFrame>() {
                                override fun userEventTriggered(
                                    ctx: ChannelHandlerContext,
                                    event: Any
                                ) {
                                    if (event ==
                                        ClientHandshakeStateEvent.HANDSHAKE_COMPLETE
                                    ) {
                                        connected = true
                                        ctx.channel().config().isAutoRead = false
                                        ready.countDown()
                                        ctx.read()
                                    } else {
                                        super.userEventTriggered(ctx, event)
                                    }
                                }
                                override fun channelRead0(
                                    ctx: ChannelHandlerContext,
                                    frame: WebSocketFrame
                                ) {
                                    when (frame) {
                                        is BinaryWebSocketFrame -> {
                                            val data = ByteArray(frame.content().readableBytes())
                                            frame.content().readBytes(data)
                                            if (data.isNotEmpty() && !incoming.offer(data)) {
                                                fail(IOException("Relay receive budget exceeded"))
                                            }
                                        }

                                        is CloseWebSocketFrame -> fail(IOException("Relay closed"))

                                        else -> fail(IOException("Unexpected relay message"))
                                    }
                                }
                                override fun channelReadComplete(ctx: ChannelHandlerContext) {
                                    if (incoming.remainingCapacity() > 0 && !ended) ctx.read()
                                }
                                override fun exceptionCaught(
                                    ctx: ChannelHandlerContext,
                                    cause: Throwable
                                ) {
                                    // Never expose headers or server-controlled text in errors.
                                    val handshake = cause as? WebSocketClientHandshakeException
                                    val kind = when (handshake?.response()?.status()?.code()) {
                                        401, 403 -> FailureKind.RELAY_DENIED

                                        404, 503, 504 -> FailureKind.AGENT_OFFLINE

                                        429, 409 -> FailureKind.RELAY_BUSY

                                        else -> {
                                            val chain = generateSequence(cause) {
                                                it.cause
                                            }.take(12).toList()
                                            when {
                                                chain.any {
                                                    it is javax.net.ssl.SSLException
                                                } -> FailureKind.CERTIFICATE

                                                chain.any {
                                                    it is CorruptedFrameException
                                                } -> FailureKind.MALFORMED

                                                else -> FailureKind.RELAY_UNREACHABLE
                                            }
                                        }
                                    }
                                    fail(RemoteFailure(kind))
                                }
                                override fun channelInactive(ctx: ChannelHandlerContext) {
                                    ended = true
                                    ready.countDown()
                                    group.shutdownGracefully(0, 1, TimeUnit.SECONDS)
                                }
                            }
                        )
                    }
                })
            val attempt = bootstrap.connect(relay.host, port)
            channel = attempt.channel()
            if (!attempt.await(timeout.coerceIn(100, 8000).toLong()) || !attempt.isSuccess ||
                !ready.await(8, TimeUnit.SECONDS) || !connected || ended
            ) {
                throw failure ?: IOException("Relay connection unavailable")
            }
        } catch (error: Exception) {
            close()
            throw error
        }
    }
    private fun fail(error: IOException) {
        failure = error
        ended = true
        ready.countDown()
        channel?.close()
    }
    override fun connect(endpoint: SocketAddress) = connect(endpoint, 8000)
    override fun isConnected() = connected
    override fun isClosed() = ended
    override fun getPort() = logicalPort
    override fun getLocalPort() = 0
    override fun getLocalAddress(): InetAddress = InetAddress.getLoopbackAddress()
    override fun getInetAddress(): InetAddress =
        InetAddress.getByAddress(logicalHost, byteArrayOf(127, 0, 0, 1))
    override fun getRemoteSocketAddress(): SocketAddress =
        InetSocketAddress.createUnresolved(logicalHost, logicalPort)
    override fun setSoTimeout(value: Int) {
        timeout = value
    }
    override fun getSoTimeout() = timeout
    override fun setTcpNoDelay(value: Boolean) = Unit
    override fun getTcpNoDelay() = true
    override fun setKeepAlive(value: Boolean) = Unit
    override fun setReuseAddress(value: Boolean) = Unit
    override fun getInputStream(): InputStream = object : InputStream() {
        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 255
        }
        override fun read(bytes: ByteArray, start: Int, count: Int): Int {
            if (count == 0) return 0
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeout.toLong())
            while (offset == current.size) {
                failure?.let { throw it }
                if (ended && incoming.isEmpty()) return -1
                channel?.read()
                val next = incoming.poll(50, TimeUnit.MILLISECONDS)
                if (next != null) {
                    current = next
                    offset = 0
                    break
                }
                if (timeout > 0 &&
                    System.nanoTime() >= deadline
                ) {
                    throw SocketTimeoutException("Relay read timeout")
                }
            }
            val size = minOf(count, current.size - offset)
            current.copyInto(bytes, start, offset, offset + size)
            offset += size
            return size
        }
    }
    override fun getOutputStream(): OutputStream = object : OutputStream() {
        override fun write(value: Int) = write(byteArrayOf(value.toByte()))

        @Synchronized override fun write(bytes: ByteArray, start: Int, count: Int) {
            var at = start
            while (at < start + count) {
                failure?.let { throw it }
                if (ended) throw IOException("Relay closed")
                val end = minOf(start + count, at + 16384)
                val write = requireNotNull(channel).writeAndFlush(
                    BinaryWebSocketFrame(Unpooled.wrappedBuffer(bytes.copyOfRange(at, end)))
                )
                if (!write.await(5, TimeUnit.SECONDS) || !write.isSuccess) {
                    close()
                    throw IOException("Relay write timeout")
                }
                at = end
            }
        }
    }
    override fun close() {
        ended = true
        connected = false
        ready.countDown()
        channel?.close()
        group.shutdownGracefully(0, 1, TimeUnit.SECONDS)
        incoming.clear()
    }
}

class TunnelSocketFactory(
    private val relay: URI,
    private val authorization: String,
    private val logicalHost: String,
    private val logicalPort: Int,
    private val tls: SSLContext = SSLContext.getDefault()
) : SocketFactory() {
    override fun createSocket(): Socket =
        TunnelSocket(relay, authorization, logicalHost, logicalPort, tls)
    override fun createSocket(host: String, port: Int): Socket = createSocket().apply {
        require(host == logicalHost && port == logicalPort)
        connect(InetSocketAddress.createUnresolved(host, port), 8000)
    }
    override fun createSocket(host: InetAddress, port: Int): Socket =
        createSocket(logicalHost, port)
    override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket =
        throw IOException("Local bind is unsupported")
    override fun createSocket(
        host: InetAddress,
        port: Int,
        local: InetAddress,
        localPort: Int
    ): Socket = throw IOException("Local bind is unsupported")
}
