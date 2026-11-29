package com.truedmgdev.deckline.data.remote

import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.truedmgdev.deckline.data.relay.RelayValidation
import com.truedmgdev.deckline.data.relay.TunnelSocketFactory
import com.truedmgdev.deckline.data.repository.DeviceRegistry
import com.truedmgdev.deckline.data.repository.DuplicateAgent
import com.truedmgdev.deckline.data.security.CredentialStore
import com.truedmgdev.deckline.data.security.Credentials
import com.truedmgdev.deckline.data.security.RelayAccess
import com.truedmgdev.deckline.domain.Validation
import com.truedmgdev.deckline.domain.model.Device
import com.truedmgdev.deckline.domain.model.RelayEndpoint
import java.io.StringReader
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

// No data class / toString: the single-use secret must not enter diagnostics or SavedStateHandle.
class PairingCode(
    val agentId: String,
    val name: String,
    val endpoints: List<String>,
    val fingerprint: String,
    val sessionId: String,
    val secret: String,
    val expiresAt: Long,
    val relay: RelayAccess? = null,
    val tlsEndpoint: String = endpoints.first()
)
enum class EnrollmentProblem { FORMAT, VERSION, EXPIRED, REJECTED, BUSY, STORAGE }
class EnrollmentFailure(
    val problem: EnrollmentProblem,
    val clientId: String? = null,
    val validationStage: String? = null
) : Exception(problem.name)

object PairingCodec {
    private fun reject(): Nothing = throw EnrollmentFailure(EnrollmentProblem.FORMAT)

    /** Strict JSON, including duplicate keys; parsing never performs DNS or network I/O. */
    private fun read(reader: JsonReader, depth: Int = 0): JsonElement {
        if (depth > 4) reject()
        return when (reader.peek()) {
            JsonToken.BEGIN_OBJECT -> JsonObject().apply {
                reader.beginObject()
                while (reader.hasNext()) {
                    val name = reader.nextName()
                    if (has(name)) reject()
                    add(
                        name,
                        read(
                            reader,
                            depth + 1
                        )
                    )
                }
                reader.endObject()
            }

            JsonToken.BEGIN_ARRAY -> com.google.gson.JsonArray().apply {
                reader.beginArray()
                while (reader.hasNext()) {
                    if (size() >=
                        8
                    ) {
                        reject()
                    }
                    add(read(reader, depth + 1))
                }
                reader.endArray()
            }

            JsonToken.STRING -> JsonPrimitive(reader.nextString())

            JsonToken.NUMBER -> JsonPrimitive(java.math.BigDecimal(reader.nextString()))

            JsonToken.NULL -> {
                reader.nextNull()
                JsonNull.INSTANCE
            }

            else -> reject()
        }
    }
    fun parse(text: String, now: Long = System.currentTimeMillis()): PairingCode {
        if (text.toByteArray().size > 4096) reject()
        var stage = "json"
        try {
            val decoded = if (text.startsWith("DLP2:")) inflate(text.substring(5)) else text
            val reader = JsonReader(StringReader(decoded)).apply { strictness = Strictness.STRICT }
            val q = read(reader).asJsonObject
            if (reader.peek() != JsonToken.END_DOCUMENT) reject()
            val version = q["version"]?.asString
            val expected =
                setOf(
                    "protocol", "version", "agentId", "name", "endpoints",
                    "fingerprint", "sessionId", "secret", "expiresAt"
                )
            if (q.keySet() !=
                (if (version == "2") expected + setOf("relay", "tlsEndpoint") else expected)
            ) {
                reject()
            }
            stage = "identity"
            fun string(key: String): String = q[key].asJsonPrimitive.let {
                if (!it.isString) reject()
                it.asString
            }
            if (string("protocol") != "deckline-pair") reject()
            if (!q["version"].asJsonPrimitive.isNumber ||
                q["version"].asString !in setOf("1", "2")
            ) {
                throw EnrollmentFailure(EnrollmentProblem.VERSION)
            }
            val id = string("agentId")
            if (!id.matches(Regex("[0-9a-f]{32}"))) reject()
            val name = string("name")
            if (name.length !in 1..64 || name.trim() != name ||
                name.any { it.isISOControl() }
            ) {
                reject()
            }
            val fp = string("fingerprint")
            if (!fp.matches(Regex("[A-F0-9]{64}"))) reject()
            val session = string("sessionId")
            if (!session.matches(Regex("[A-Za-z0-9_-]{22}"))) reject()
            val secret = string("secret")
            if (!secret.matches(Regex("[A-Za-z0-9_-]{43}"))) reject()
            if (!q["expiresAt"].asJsonPrimitive.isNumber) reject()
            stage = "expiry"
            val expires = q["expiresAt"].asBigDecimal.longValueExact()
            if (expires <= now) throw EnrollmentFailure(EnrollmentProblem.EXPIRED)
            if (expires > now + 130000) reject()
            stage = "endpoints"
            val endpoints = q["endpoints"].asJsonArray.map { element ->
                val e = element.asJsonObject
                if (e.entrySet().any {
                        !it.value.isJsonPrimitive ||
                            !it.value.asJsonPrimitive.isString
                    }
                ) {
                    reject()
                }
                if (e.keySet() != setOf("url", "label", "transport") ||
                    e["transport"].asString != "direct" ||
                    e["label"].asString.length !in 1..64
                ) {
                    reject()
                }
                endpoint(e["url"].asString)
            }
            if (endpoints.size !in 1..8 || endpoints.distinct().size != endpoints.size) reject()
            val relay = if (version == "2") {
                val e = q["relay"].asJsonObject
                if (e.keySet() != setOf("url", "route", "admission") ||
                    e.entrySet().any {
                        !it.value.isJsonPrimitive ||
                            !it.value.asJsonPrimitive.isString
                    }
                ) {
                    reject()
                }
                val logical = endpoint(string("tlsEndpoint"))
                if (logical !in endpoints) reject()
                val metadata = RelayEndpoint(
                    UUID.randomUUID().toString(),
                    endpoint(e["url"].asString),
                    e["route"].asString,
                    logical,
                    true
                )
                val admission = e["admission"].asString
                RelayValidation.check(metadata, admission)
                RelayAccess(metadata, admission)
            } else {
                null
            }
            return PairingCode(
                id, name, endpoints, fp, session, secret, expires, relay,
                relay?.endpoint?.tlsEndpoint ?: endpoints.first()
            )
        } catch (e: EnrollmentFailure) {
            if (e.problem == EnrollmentProblem.FORMAT && e.validationStage == null) {
                throw EnrollmentFailure(e.problem, validationStage = stage)
            }
            throw e
        } catch (e: Exception) {
            throw EnrollmentFailure(
                EnrollmentProblem.FORMAT,
                validationStage = "$stage:${e.javaClass.simpleName}"
            )
        }
    }
    private fun inflate(text: String): String {
        if (!text.matches(Regex("[A-Za-z0-9_-]+"))) reject()
        val compressed =
            okio.ByteString.Companion.run { text.decodeBase64() }?.toByteArray() ?: reject()
        val inflater = java.util.zip.Inflater()
        try {
            inflater.setInput(compressed)
            val bytes = ByteArray(4097)
            var n = 0
            while (!inflater.finished() && n < bytes.size) {
                val count = inflater.inflate(bytes, n, bytes.size - n)
                if (count == 0 && !inflater.finished()) reject()
                n += count
            }
            if (n > 4096 || !inflater.finished() || inflater.remaining != 0 ||
                inflater.needsDictionary()
            ) {
                reject()
            }
            return Charsets.UTF_8.newDecoder().onMalformedInput(
                java.nio.charset.CodingErrorAction.REPORT
            ).decode(java.nio.ByteBuffer.wrap(bytes, 0, n)).toString()
        } finally {
            inflater.end()
        }
    }
    fun endpoint(value: String): String {
        if (value.length > 320 || value.any { it.isWhitespace() || it.isISOControl() } ||
            value.contains('\\')
        ) {
            reject()
        }
        val raw = java.net.URI(value)
        if (raw.rawPath != null && raw.rawPath != "" && raw.rawPath != "/") reject()
        val u = value.toHttpUrl()
        if (u.scheme != "https" || u.username.isNotEmpty() || u.password.isNotEmpty() ||
            u.encodedPath != "/" ||
            u.query != null ||
            u.fragment != null
        ) {
            reject()
        }
        Validation.host(u.host)
        if (u.host == "0.0.0.0" || u.host == "::" || u.host == "255.255.255.255" ||
            (u.host.contains(':') && u.host.startsWith("ff", ignoreCase = true)) ||
            (u.host.matches(Regex("[0-9.]+")) && (u.host.substringBefore('.').toInt() >= 224))
        ) {
            reject()
        }
        return u.toString()
    }
}

/** A single direct enrollment exchange, also exercised with actual local TLS fixtures. */
object EnrollmentExchange {
    suspend fun redeem(
        code: PairingCode,
        clientName: String,
        outerTls: javax.net.ssl.SSLContext? = null
    ): Credentials = withContext(Dispatchers.IO) {
        if (code.expiresAt <=
            System.currentTimeMillis()
        ) {
            throw EnrollmentFailure(EnrollmentProblem.EXPIRED)
        }
        val url = code.tlsEndpoint.toHttpUrl()
        val target =
            Device(
                "inspection",
                code.name,
                url.host,
                url.port,
                selectedRelay = code.relay?.endpoint
            )
        val inspected = TrustedTransport.inspect(
            target,
            code.relay?.let { access ->
                val endpoint = access.endpoint
                TunnelSocketFactory(
                    java.net.URI(
                        endpoint.url.replaceFirst("https:", "wss:") +
                            "relay/v1/routes/${endpoint.route}/client"
                    ),
                    "Bearer ${access.admission}",
                    url.host,
                    url.port,
                    outerTls ?: javax.net.ssl.SSLContext.getDefault()
                )
            }
        )
        if (inspected.fingerprint !=
            code.fingerprint
        ) {
            throw RemoteFailure(FailureKind.CERTIFICATE)
        }
        coroutineContext.ensureActive()
        if (code.expiresAt <=
            System.currentTimeMillis()
        ) {
            throw EnrollmentFailure(EnrollmentProblem.EXPIRED)
        }
        val request = JsonObject().apply {
            addProperty("agentId", code.agentId)
            addProperty("sessionId", code.sessionId)
            addProperty("secret", code.secret)
            addProperty("clientName", clientName.take(64))
        }
        val provisional =
            Credentials(
                code.tlsEndpoint,
                code.agentId,
                inspected.der,
                "",
                relays = listOfNotNull(code.relay)
            )
        val client =
            code.relay?.let {
                RelayValidation.client(
                    it.endpoint,
                    provisional,
                    outerTls
                )
            }
                ?: TrustedTransport.client(inspected.der)
        try {
            val response = client.newCall(
                Request.Builder().url(code.tlsEndpoint + "api/v1/enroll")
                    .post(
                        request.toString().toRequestBody("application/json".toMediaType())
                    ).build()
            ).execute()
            val result = response.use {
                when (it.code) {
                    201 -> Unit
                    409 -> throw EnrollmentFailure(EnrollmentProblem.REJECTED)
                    429, 503 -> throw EnrollmentFailure(EnrollmentProblem.BUSY)
                    else -> throw RemoteFailure(FailureKind.MALFORMED)
                }
                val input = it.body ?: throw RemoteFailure(FailureKind.MALFORMED)
                val bytes = input.byteStream().use { stream ->
                    val out = java.io.ByteArrayOutputStream()
                    val buffer = ByteArray(512)
                    while (out.size() <= 2048) {
                        val count = stream.read(
                            buffer,
                            0,
                            minOf(buffer.size, 2049 - out.size())
                        )
                        if (count < 0) break
                        out.write(buffer, 0, count)
                    }
                    out.toByteArray()
                }
                if (bytes.size > 2048) throw RemoteFailure(FailureKind.MALFORMED)
                ApiCodec.objectFrom(String(bytes, Charsets.UTF_8))
            }
            if (result["agentId"].asString !=
                code.agentId
            ) {
                throw RemoteFailure(FailureKind.IDENTITY)
            }
            val clientId = result["clientId"].asString
            val token = result["token"].asString
            if (!clientId.matches(Regex("[A-Za-z0-9_-]{22}")) ||
                !token.matches(Regex("[A-Za-z0-9_-]{43}"))
            ) {
                throw RemoteFailure(FailureKind.MALFORMED)
            }
            Credentials(
                code.tlsEndpoint,
                code.agentId,
                inspected.der,
                token,
                clientId,
                relays = listOfNotNull(code.relay)
            )
        } finally {
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
    }
}

@Singleton
class EnrollmentRepository @Inject constructor(
    private val secrets: CredentialStore,
    private val registry: DeviceRegistry
) {
    suspend fun enroll(code: PairingCode, clientName: String, existing: Device? = null): Device =
        withContext(Dispatchers.IO) {
            val url = code.tlsEndpoint.toHttpUrl()
            val device =
                existing ?: Device(UUID.randomUUID().toString(), code.name, url.host, url.port)
            val duplicates = registry.matching(code.agentId, code.fingerprint)
            if (duplicates.any {
                    it.id != existing?.id
                }
            ) {
                throw DuplicateAgent(duplicates.first().id)
            }
            val old = runCatching { secrets.load(device) }.getOrNull()
            if ((device.agentId != null && device.agentId != code.agentId) ||
                (old != null && old.agentId != code.agentId)
            ) {
                throw RemoteFailure(FailureKind.IDENTITY)
            }
            val issued = EnrollmentExchange.redeem(code, clientName)
            val credential =
                Credentials(
                    CredentialStore.endpoint(device),
                    issued.agentId,
                    issued.certificate,
                    issued.token,
                    issued.clientId,
                    if (code.relay ==
                        null
                    ) {
                        listOf(issued.endpoint)
                    } else {
                        (
                            old?.allowedEndpoints
                                ?: listOf(CredentialStore.endpoint(device))
                            )
                    },
                    relays = if (code.relay ==
                        null
                    ) {
                        emptyList()
                    } else {
                        (
                            (old?.relays ?: emptyList()).filterNot {
                                it.endpoint.url ==
                                    code.relay.endpoint.url &&
                                    it.endpoint.route == code.relay.endpoint.route
                            } +
                                code.relay
                            ).takeLast(4)
                    }
                )
            try {
                coroutineContext.ensureActive()
                secrets.save(device, credential)
                val target = device.copy(
                    host = url.host,
                    port = url.port,
                    selectedRelay = code.relay?.endpoint
                )
                val info = AgentTransport(target, credential).use { it.info() }
                if (info.id != code.agentId) throw RemoteFailure(FailureKind.IDENTITY)
                registry.remember(target, credential, info)
                device
            } catch (e: Exception) {
                // Restore any previous working credential after a failed explicit re-pair.
                runCatching {
                    if (old !=
                        null
                    ) {
                        secrets.save(device, old)
                    } else {
                        secrets.erase(device.id)
                    }
                }
                if (e is kotlinx.coroutines.CancellationException) throw e
                if (e is RemoteFailure && e.kind == FailureKind.IDENTITY) throw e
                throw EnrollmentFailure(EnrollmentProblem.STORAGE, issued.clientId)
            }
        }
}
