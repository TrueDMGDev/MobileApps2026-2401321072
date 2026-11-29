package com.truedmgdev.deckline.data.remote

import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.truedmgdev.deckline.data.repository.DeviceRegistry
import com.truedmgdev.deckline.data.security.CredentialStore
import com.truedmgdev.deckline.data.security.Credentials
import com.truedmgdev.deckline.domain.Validation
import com.truedmgdev.deckline.domain.model.Device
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
    val expiresAt: Long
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
            val reader = JsonReader(StringReader(text)).apply { strictness = Strictness.STRICT }
            val q = read(reader).asJsonObject
            if (reader.peek() != JsonToken.END_DOCUMENT) reject()
            if (q.keySet() !=
                setOf(
                    "protocol", "version", "agentId", "name", "endpoints",
                    "fingerprint", "sessionId", "secret", "expiresAt"
                )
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
                q["version"].asString != "1"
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
            return PairingCode(id, name, endpoints, fp, session, secret, expires)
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
    suspend fun redeem(code: PairingCode, clientName: String): Credentials =
        withContext(Dispatchers.IO) {
            if (code.expiresAt <=
                System.currentTimeMillis()
            ) {
                throw EnrollmentFailure(EnrollmentProblem.EXPIRED)
            }
            val url = code.endpoints.first().toHttpUrl()
            val target = Device("inspection", code.name, url.host, url.port)
            val inspected = TrustedTransport.inspect(target)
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
            val client = TrustedTransport.client(inspected.der)
            try {
                val response = client.newCall(
                    Request.Builder().url(code.endpoints.first() + "api/v1/enroll")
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
                Credentials(code.endpoints.first(), code.agentId, inspected.der, token, clientId)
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
            val url = code.endpoints.first().toHttpUrl()
            val device =
                existing ?: Device(UUID.randomUUID().toString(), code.name, url.host, url.port)
            val duplicates = registry.matching(code.agentId, code.fingerprint)
            if (duplicates.any {
                    it.id != existing?.id
                }
            ) {
                throw com.truedmgdev.deckline.data.repository.DuplicateAgent(duplicates.first().id)
            }
            val old = runCatching { secrets.load(device) }.getOrNull()
            val issued = EnrollmentExchange.redeem(code, clientName)
            val credential =
                Credentials(
                    CredentialStore.endpoint(device),
                    issued.agentId,
                    issued.certificate,
                    issued.token,
                    issued.clientId,
                    listOf(issued.endpoint)
                )
            try {
                coroutineContext.ensureActive()
                secrets.save(device, credential)
                val target = device.copy(host = url.host, port = url.port)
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
