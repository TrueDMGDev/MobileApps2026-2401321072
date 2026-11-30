package com.truedmgdev.deckline.data.remote

import com.truedmgdev.deckline.data.relay.RelayValidation
import com.truedmgdev.deckline.data.security.CredentialStore
import com.truedmgdev.deckline.data.security.Credentials
import com.truedmgdev.deckline.domain.model.Device
import java.io.ByteArrayInputStream
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import retrofit2.Retrofit
import retrofit2.http.GET
import retrofit2.http.Streaming

class InspectedCertificate(val der: ByteArray, val identity: String, val fingerprint: String)

/** Inspection sends no HTTP bytes. A valid self-signed certificate still requires manual fingerprint verification. */
object TrustedTransport {
    fun certificate(der: ByteArray): X509Certificate = CertificateFactory.getInstance("X.509")
        .generateCertificate(ByteArrayInputStream(der)) as X509Certificate
    fun fingerprint(der: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(der)
        .joinToString("") { "%02X".format(it.toInt() and 255) }
    private fun manager(expected: ByteArray?): X509TrustManager = object : X509TrustManager {
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String): Unit =
            throw java.security.cert.CertificateException("client certificates unsupported")
        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
            require(chain.isNotEmpty() && chain.size <= 8)
            chain[0].checkValidity()
            if (expected != null) {
                if (!MessageDigest.isEqual(
                        chain[0].encoded,
                        expected
                    )
                ) {
                    throw java.security.cert.CertificateException("certificate mismatch")
                }
            } else {
                // Inspection is restricted to a cryptographically valid self-signed leaf, not a trust-all manager.
                chain[0].verify(chain[0].publicKey)
                require(chain[0].subjectX500Principal == chain[0].issuerX500Principal)
            }
        }
    }
    fun inspect(device: Device, tunnel: javax.net.SocketFactory? = null): InspectedCertificate {
        try {
            val context = SSLContext.getInstance("TLS").apply {
                init(null, arrayOf(manager(null)), null)
            }
            val socket = if (tunnel == null) {
                context.socketFactory.createSocket() as SSLSocket
            } else {
                val raw = tunnel.createSocket()
                try {
                    raw.connect(
                        java.net.InetSocketAddress.createUnresolved(device.host, device.port),
                        5000
                    )
                    context.socketFactory.createSocket(
                        raw,
                        device.host,
                        device.port,
                        true
                    ) as SSLSocket
                } catch (e: Exception) {
                    raw.close()
                    throw e
                }
            }
            socket.use {
                it.soTimeout = 5000
                if (tunnel ==
                    null
                ) {
                    it.connect(java.net.InetSocketAddress(device.host, device.port), 5000)
                }
                it.sslParameters =
                    it.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
                it.startHandshake()
                val cert = it.session.peerCertificates[0] as X509Certificate
                if (!matchesHost(
                        device.host,
                        cert
                    )
                ) {
                    throw javax.net.ssl.SSLPeerUnverifiedException("SAN mismatch")
                }
                return InspectedCertificate(
                    cert.encoded,
                    cert.subjectX500Principal.name,
                    fingerprint(cert.encoded)
                )
            }
        } catch (e: RemoteFailure) {
            throw e
        } catch (
            e: javax.net.ssl.SSLException
        ) {
            throw RemoteFailure(FailureKind.CERTIFICATE)
        } catch (
            _: Exception
        ) {
            throw RemoteFailure(FailureKind.UNREACHABLE)
        }
    }
    fun matchesHost(host: String, cert: X509Certificate): Boolean {
        val clean = host.removePrefix("[").removeSuffix("]").lowercase(java.util.Locale.ROOT)
        val ip = clean.contains(':') || clean.matches(Regex("[0-9.]+"))
        return cert.subjectAlternativeNames.orEmpty().any { entry ->
            val type = entry.getOrNull(0) as? Int
            val name = entry.getOrNull(1) as? String ?: return@any false
            if (ip &&
                type == 7
            ) {
                runCatching {
                    java.net.InetAddress.getByName(
                        clean
                    ).address.contentEquals(java.net.InetAddress.getByName(name).address)
                }.getOrDefault(false)
            } else if (!ip && type == 2) {
                dnsMatches(clean, name)
            } else {
                false
            }
        }
    }
    fun dnsMatches(host: String, pattern: String): Boolean {
        val expected = pattern.lowercase(java.util.Locale.ROOT)
        if (!expected.contains('*')) return host == expected
        if (!expected.startsWith("*.") || expected.count { it == '*' } != 1) return false
        val suffix = expected.substring(1)
        return host.endsWith(suffix) && host.length > suffix.length &&
            !host.dropLast(suffix.length).contains('.')
    }
    fun client(der: ByteArray): OkHttpClient {
        val trust = manager(der)
        val context = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
        return OkHttpClient.Builder().sslSocketFactory(context.socketFactory, trust)
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .connectTimeout(5, TimeUnit.SECONDS).readTimeout(6, TimeUnit.SECONDS)
            .writeTimeout(5, TimeUnit.SECONDS).callTimeout(8, TimeUnit.SECONDS)
            .pingInterval(15, TimeUnit.SECONDS).build()
    }
    fun failure(error: Throwable): RemoteFailure {
        var current: Throwable? = error
        repeat(12) {
            if (current is RemoteFailure) return current as RemoteFailure
            current = current?.cause
        }
        return when (error) {
            is RemoteFailure -> error
            is javax.net.ssl.SSLException -> RemoteFailure(FailureKind.CERTIFICATE)
            is SecurityException -> RemoteFailure(FailureKind.PERMISSION)
            else -> RemoteFailure(FailureKind.UNREACHABLE)
        }
    }
}

private interface AgentApi {
    @Streaming
    @GET("api/v1/{domain}")
    fun controlsState(
        @retrofit2.http.Header("Authorization") authorization: String,
        @retrofit2.http.Path("domain") domain: String
    ): retrofit2.Call<ResponseBody>

    @Streaming
    @retrofit2.http.POST("api/v1/{domain}/control")
    fun controlsCommand(
        @retrofit2.http.Header("Authorization") authorization: String,
        @retrofit2.http.Path("domain") domain: String,
        @retrofit2.http.Body body: okhttp3.RequestBody
    ): retrofit2.Call<ResponseBody>

    @Streaming
    @GET("api/v1/info")
    fun info(
        @retrofit2.http.Header("Authorization") authorization: String
    ): retrofit2.Call<ResponseBody>

    @Streaming
    @GET("api/v1/telemetry")
    fun telemetry(
        @retrofit2.http.Header("Authorization") authorization: String
    ): retrofit2.Call<ResponseBody>

    @Streaming
    @retrofit2.http.GET("api/v1/actions")
    fun actions(
        @retrofit2.http.Header("Authorization") authorization: String
    ): retrofit2.Call<ResponseBody>

    @Streaming
    @retrofit2.http.POST("api/v1/actions/{id}/{operation}")
    fun action(
        @retrofit2.http.Header("Authorization") authorization: String,
        @retrofit2.http.Path("id") id: String,
        @retrofit2.http.Path("operation") operation: String,
        @retrofit2.http.Body body: okhttp3.RequestBody
    ): retrofit2.Call<ResponseBody>

    @Streaming
    @retrofit2.http.GET("api/v1/executions/{id}")
    fun execution(
        @retrofit2.http.Header("Authorization") authorization: String,
        @retrofit2.http.Path("id") id: String
    ): retrofit2.Call<ResponseBody>
}

interface DeviceTransport : AutoCloseable {
    suspend fun info(): AgentInfo
    suspend fun sample(): Telemetry
    suspend fun stream(consume: (Telemetry) -> Unit): Boolean
}

class AgentTransport(
    private val device: Device,
    private val credential: Credentials,
    outerTls: javax.net.ssl.SSLContext? = null
) : DeviceTransport,
    ActionGateway,
    MediaGateway {
    private val client =
        device.selectedRelay?.let {
            RelayValidation.client(it, credential, outerTls)
        }
            ?: TrustedTransport.client(credential.certificate).let {
                if (device.fastDirect) {
                    it.newBuilder().connectTimeout(
                        1500,
                        TimeUnit.MILLISECONDS
                    ).callTimeout(3, TimeUnit.SECONDS).build()
                } else {
                    it
                }
            }

    // Retrofit buffers unsuccessful bodies even with @Streaming. Bound them before
    // they reach Retrofit; success bodies are streamed and bounded in request().
    private val actionClient = client.newBuilder().addInterceptor { chain ->
        val response = chain.proceed(chain.request())
        val path = response.request.url.encodedPath
        if (!response.isSuccessful &&
            (
                path.startsWith("/api/v1/actions") || path.startsWith("/api/v1/executions") ||
                    path.startsWith("/api/v1/media") || path.startsWith("/api/v1/audio")
                )
        ) {
            val bytes = response.body?.use { body ->
                body.byteStream().use { input ->
                    val out = java.io.ByteArrayOutputStream()
                    val buffer = ByteArray(1025)
                    while (out.size() < buffer.size) {
                        val n = input.read(buffer, 0, buffer.size - out.size())
                        if (n < 0) break
                        out.write(buffer, 0, n)
                    }
                    out.toByteArray().takeIf { it.size <= 1024 } ?: byteArrayOf()
                }
            } ?: byteArrayOf()
            response.newBuilder().body(
                okhttp3.ResponseBody.Companion.run { bytes.toResponseBody() }
            ).build()
        } else {
            response
        }
    }.build()
    private val api = Retrofit.Builder().baseUrl(
        CredentialStore.endpoint(device)
    ).client(actionClient).build().create(AgentApi::class.java)
    private suspend fun request(
        call: retrofit2.Call<ResponseBody>,
        action: Boolean = false,
        control: Boolean = false
    ): String = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : retrofit2.Callback<ResponseBody> {
            override fun onFailure(call: retrofit2.Call<ResponseBody>, error: Throwable) {
                if (continuation.isActive) {
                    continuation.resumeWithException(
                        if (action) {
                            val execution = (
                                call.request().url.encodedPath.endsWith("/execute") ||
                                    call.request().url.encodedPath.endsWith("/control")
                                )
                            ActionFailure(
                                if (execution) "result_unknown" else "action_unavailable",
                                execution
                            )
                        } else {
                            TrustedTransport.failure(error)
                        }
                    )
                }
            }
            override fun onResponse(
                call: retrofit2.Call<ResponseBody>,
                response: retrofit2.Response<ResponseBody>
            ) {
                try {
                    if (action && !response.isSuccessful) {
                        val error = response.errorBody()?.use { body ->
                            val bytes = ByteArray(1025)
                            val count = body.byteStream().use { input ->
                                var size = 0
                                while (size < bytes.size) {
                                    val n = input.read(bytes, size, bytes.size - size)
                                    if (n < 0) break
                                    size += n
                                }
                                size
                            }
                            if (count in
                                1..1024
                            ) {
                                String(bytes, 0, count, Charsets.UTF_8)
                            } else {
                                ""
                            }
                        }.orEmpty()
                        throw ActionFailure(
                            if (control) {
                                MediaCodec.error(
                                    error
                                )
                            } else {
                                ActionCodec.error(error, response.code())
                            }
                        )
                    }
                    response.errorBody()?.close()
                    if (!response.isSuccessful) {
                        throw RemoteFailure(
                            if (response.code() == 401 ||
                                response.code() == 403 || response.code() == 429
                            ) {
                                FailureKind.AUTHENTICATION
                            } else if (response.code() ==
                                404
                            ) {
                                FailureKind.INCOMPATIBLE_API
                            } else {
                                FailureKind.UNREACHABLE
                            }
                        )
                    }
                    val text = (
                        response.body() ?: throw RemoteFailure(
                            FailureKind.MALFORMED
                        )
                        ).use { body ->
                        val data = body.byteStream().use { input ->
                            val out = java.io.ByteArrayOutputStream()
                            val buffer = ByteArray(4096)
                            while (out.size() <=
                                65536
                            ) {
                                val n = input.read(
                                    buffer,
                                    0,
                                    minOf(
                                        buffer.size,
                                        65537 - out.size()
                                    )
                                )
                                if (n <
                                    0
                                ) {
                                    break
                                }
                                out.write(buffer, 0, n)
                            }
                            out.toByteArray()
                        }
                        if (data.size > 65536) throw RemoteFailure(FailureKind.MALFORMED)
                        try {
                            Charsets.UTF_8.newDecoder().onMalformedInput(
                                java.nio.charset.CodingErrorAction.REPORT
                            ).decode(java.nio.ByteBuffer.wrap(data)).toString()
                        } catch (
                            _: java.nio.charset.CharacterCodingException
                        ) {
                            throw RemoteFailure(FailureKind.MALFORMED)
                        }
                    }
                    if (continuation.isActive) continuation.resume(text)
                } catch (
                    e: Exception
                ) {
                    response.body()?.close()
                    if (continuation.isActive) {
                        continuation.resumeWithException(
                            if (e is ActionFailure) e else TrustedTransport.failure(e)
                        )
                    }
                }
            }
        })
    }
    override suspend fun media(): MediaSnapshot = MediaCodec.media(
        request(api.controlsState("Bearer ${credential.token}", "media"), true, true)
    )
    override suspend fun audio(): AudioSnapshot = MediaCodec.audio(
        request(api.controlsState("Bearer ${credential.token}", "audio"), true, true)
    )
    override suspend fun control(domain: String, body: com.google.gson.JsonObject): ControlReceipt {
        require(domain in setOf("media", "audio"))
        val requestBody = okhttp3.RequestBody.Companion.run {
            body.toString().toRequestBody(
                okhttp3.MediaType.Companion.run { "application/json".toMediaType() }
            )
        }
        return MediaCodec.receipt(
            request(
                api.controlsCommand("Bearer ${credential.token}", domain, requestBody),
                true,
                true
            )
        )
    }
    override suspend fun artwork(player: String, id: String): ByteArray =
        suspendCancellableCoroutine { continuation ->
            require(Regex("[A-Za-z0-9_.-]{1,64}").matches(player))
            require(Regex("[A-Za-z0-9_.-]{1,64}").matches(id))
            val url = okhttp3.HttpUrl.Companion.run {
                CredentialStore.endpoint(device).toHttpUrl().newBuilder()
                    .addPathSegments("api/v1/media/artwork").addPathSegment(player)
                    .addPathSegment(id).build()
            }
            val call = client.newCall(
                Request.Builder().url(url)
                    .header("Authorization", "Bearer ${credential.token}").build()
            )
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: java.io.IOException) {
                    if (continuation.isActive) {
                        continuation.resumeWithException(
                            ActionFailure("backend_unavailable")
                        )
                    }
                }
                override fun onResponse(call: Call, response: Response) {
                    try {
                        val data = response.use {
                            require(it.isSuccessful)
                            require(it.header("Content-Type") in setOf("image/png", "image/jpeg"))
                            val input = requireNotNull(it.body).byteStream()
                            val output = java.io.ByteArrayOutputStream()
                            val buffer = ByteArray(4096)
                            while (output.size() <= 524288) {
                                val n = input.read(
                                    buffer,
                                    0,
                                    minOf(
                                        buffer.size,
                                        524289 - output.size()
                                    )
                                )
                                if (n < 0) break
                                output.write(buffer, 0, n)
                            }
                            output.toByteArray().also { bytes -> require(bytes.size <= 524288) }
                        }
                        if (continuation.isActive) continuation.resume(data)
                    } catch (_: Exception) {
                        if (continuation.isActive) {
                            continuation.resumeWithException(
                                ActionFailure("backend_unavailable")
                            )
                        }
                    }
                }
            })
        }
    override suspend fun actions(): List<AgentAction> =
        ActionCodec.actions(request(api.actions("Bearer ${credential.token}"), true))
    private fun actionBody(request: String, confirmation: String?): okhttp3.RequestBody {
        val value = com.google.gson.JsonObject().apply {
            addProperty("requestId", request)
            confirmation?.let { addProperty("confirmation", it) }
        }
        return okhttp3.RequestBody.Companion.run {
            value.toString().toRequestBody(
                okhttp3.MediaType.Companion.run {
                    "application/json".toMediaType()
                }
            )
        }
    }
    override suspend fun confirmation(id: String, request: String): String =
        ActionCodec.confirmation(
            this.request(
                api.action(
                    "Bearer ${credential.token}",
                    id,
                    "confirmations",
                    actionBody(request, null)
                ),
                true
            )
        )
    override suspend fun execute(
        id: String,
        request: String,
        confirmation: String?
    ): ActionExecution = ActionCodec.execution(
        this.request(
            api.action(
                "Bearer ${credential.token}",
                id,
                "execute",
                actionBody(request, confirmation)
            ),
            true
        )
    )
    override suspend fun execution(id: String): ActionExecution =
        ActionCodec.execution(request(api.execution("Bearer ${credential.token}", id), true))
    override suspend fun info(): AgentInfo =
        ApiCodec.info(request(api.info("Bearer ${credential.token}")))
    override suspend fun sample(): Telemetry =
        ApiCodec.telemetry(request(api.telemetry("Bearer ${credential.token}")))
    override suspend fun stream(consume: (Telemetry) -> Unit): Boolean {
        val events = Channel<Result<Telemetry>>(Channel.CONFLATED)
        var fallback = false
        val request = Request.Builder().url(
            CredentialStore.endpoint(device) + "api/v1/telemetry/stream"
        )
            .header("Authorization", "Bearer ${credential.token}").build()
        val socket = client.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (text.length >
                        65536
                    ) {
                        webSocket.cancel()
                        events.trySend(Result.failure(RemoteFailure(FailureKind.MALFORMED)))
                        return
                    }
                    events.trySend(runCatching { ApiCodec.telemetry(text) })
                }
                override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
                    webSocket.cancel()
                    events.trySend(Result.failure(RemoteFailure(FailureKind.MALFORMED)))
                }
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    fallback = response?.code == 404 || response?.code == 426
                    response?.close()
                    events.trySend(
                        Result.failure(
                            if (response?.code == 401 ||
                                response?.code == 403
                            ) {
                                RemoteFailure(FailureKind.AUTHENTICATION)
                            } else {
                                TrustedTransport.failure(t)
                            }
                        )
                    )
                }
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, null)
                    events.trySend(
                        Result.failure(
                            RemoteFailure(
                                if (code ==
                                    1008
                                ) {
                                    FailureKind.AUTHENTICATION
                                } else {
                                    FailureKind.UNREACHABLE
                                }
                            )
                        )
                    )
                }
            }
        )
        try {
            for (event in events) {
                if (fallback) return false
                consume(event.getOrThrow())
            }
        } finally {
            socket.cancel()
            events.close()
        }
        return true
    }
    override fun close() {
        client.dispatcher.cancelAll()
        client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdown()
    }
}
