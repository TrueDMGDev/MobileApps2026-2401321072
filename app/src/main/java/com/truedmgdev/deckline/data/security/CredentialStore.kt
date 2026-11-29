package com.truedmgdev.deckline.data.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import com.truedmgdev.deckline.data.relay.RelayValidation
import com.truedmgdev.deckline.data.remote.FailureKind
import com.truedmgdev.deckline.data.remote.RemoteFailure
import com.truedmgdev.deckline.data.remote.TrustedTransport
import com.truedmgdev.deckline.domain.model.Device
import com.truedmgdev.deckline.domain.model.RelayEndpoint
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.inject.Inject
import javax.inject.Singleton
import org.json.JSONObject

/** Deliberately has no generated toString: neither token nor certificate should enter logs. */
class RelayAccess(val endpoint: RelayEndpoint, val admission: String)

class Credentials(
    val endpoint: String,
    val agentId: String,
    val certificate: ByteArray,
    val token: String,
    val clientId: String? = null,
    val allowedEndpoints: List<String> = listOf(endpoint),
    val legacyRecord: Boolean = false,
    val relays: List<RelayAccess> = emptyList()
)

interface DeviceCredentials {
    fun load(device: Device): Credentials?
    fun save(device: Device, credential: Credentials)
    fun erase(id: String)
}

@Singleton
class CredentialStore internal constructor(context: Context, private val alias: String) :
    DeviceCredentials {
    @Inject constructor(
        @ApplicationContext context: Context
    ) : this(context, "deckline.credentials.v1")
    private val directory = File(context.noBackupFilesDir, "credentials")
    private fun file(id: String): AtomicFile {
        require(id.matches(Regex("[A-Za-z0-9-]{1,64}")))
        return AtomicFile(File(directory, "$id.bin"))
    }
    private fun key(create: Boolean): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        try {
            (store.getKey(alias, null) as? SecretKey)?.let { return it }
        } catch (
            _: java.security.UnrecoverableKeyException
        ) {
            if (!create) throw RemoteFailure(FailureKind.CREDENTIALS)
            store.deleteEntry(alias)
        }
        if (!create) throw RemoteFailure(FailureKind.CREDENTIALS)
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(
                KeyGenParameterSpec.Builder(
                    alias,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(
                        KeyProperties.BLOCK_MODE_GCM
                    ).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256).setRandomizedEncryptionRequired(true).build()
            )
        }.generateKey()
    }

    private fun encryptionCipher(): Cipher {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        try {
            cipher.init(Cipher.ENCRYPT_MODE, key(true))
        } catch (
            _: android.security.keystore.KeyPermanentlyInvalidatedException
        ) {
            // Existing records are already unrecoverable.
            // A new explicit pairing can provision a new key.
            KeyStore.getInstance("AndroidKeyStore").apply {
                load(null)
                deleteEntry(alias)
            }
            cipher.init(Cipher.ENCRYPT_MODE, key(true))
        }
        return cipher
    }

    @Synchronized override fun save(device: Device, credential: Credentials) {
        try {
            require(credential.endpoint == endpoint(device))
            directory.mkdirs()
            val header = JSONObject().put("id", credential.agentId).put(
                "trust",
                TrustedTransport.fingerprint(
                    credential.certificate
                )
            )
                .toString().toByteArray()
            require(header.size <= 1024)
            val cipher = encryptionCipher().apply {
                updateAAD("v3|${device.id}|${credential.endpoint}|".toByteArray() + header)
            }
            val json = JSONObject().put(
                "endpoint",
                credential.endpoint
            ).put("id", credential.agentId)
                .put(
                    "certificate",
                    android.util.Base64.encodeToString(
                        credential.certificate,
                        android.util.Base64.NO_WRAP
                    )
                )
                .put("token", credential.token).put("clientId", credential.clientId)
                .put("allowedEndpoints", org.json.JSONArray(credential.allowedEndpoints))
                .put(
                    "relays",
                    org.json.JSONArray().apply {
                        credential.relays.forEach { r ->
                            put(
                                JSONObject().put(
                                    "id",
                                    r.endpoint.id
                                ).put("url", r.endpoint.url).put("route", r.endpoint.route)
                                    .put(
                                        "tlsEndpoint",
                                        r.endpoint.tlsEndpoint
                                    ).put("admission", r.admission)
                            )
                        }
                    }
                )
                .toString().toByteArray()
            val encrypted = try {
                cipher.doFinal(json)
            } finally {
                json.fill(0)
            }
            val target = file(device.id)
            val stream = target.startWrite()
            try {
                stream.write(byteArrayOf(3, cipher.iv.size.toByte()))
                stream.write(byteArrayOf((header.size shr 8).toByte(), header.size.toByte()))
                stream.write(header)
                stream.write(cipher.iv)
                stream.write(encrypted)
                target.finishWrite(stream)
            } catch (
                e: Exception
            ) {
                target.failWrite(stream)
                throw RemoteFailure(FailureKind.CREDENTIALS)
            }
        } catch (_: Exception) {
            throw RemoteFailure(FailureKind.CREDENTIALS)
        }
    }

    @Synchronized override fun load(device: Device): Credentials? {
        val target = file(device.id)
        if (!target.baseFile.exists()) return null
        try {
            val bytes = target.openRead().use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(1024)
                while (out.size() <=
                    16384
                ) {
                    val n = input.read(buffer, 0, minOf(buffer.size, 16385 - out.size()))
                    if (n <
                        0
                    ) {
                        break
                    }
                    out.write(buffer, 0, n)
                }
                out.toByteArray().also { require(it.size <= 16384) }
            }
            require(bytes.size > 30 && bytes[0] in byteArrayOf(1, 2, 3) && bytes[1] == 12.toByte())
            val version = bytes[0].toInt()
            val headerSize = if (version >=
                2
            ) {
                ((bytes[2].toInt() and 255) shl 8) + (bytes[3].toInt() and 255)
            } else {
                0
            }
            require(headerSize in 0..1024)
            val offset = if (version >= 2) 4 + headerSize else 2
            require(bytes.size > offset + 28)
            val header = if (version >= 2) bytes.copyOfRange(4, offset) else byteArrayOf()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(
                    Cipher.DECRYPT_MODE,
                    key(false),
                    GCMParameterSpec(
                        128,
                        bytes.copyOfRange(
                            offset,
                            offset + 12
                        )
                    )
                )
                updateAAD(
                    if (version == 1) {
                        "${device.id}|${endpoint(device)}".toByteArray()
                    } else {
                        (
                            if (version ==
                                3
                            ) {
                                "v3|${device.id}|${endpoint(device)}|"
                            } else {
                                "${device.id}|${endpoint(device)}|"
                            }
                            ).toByteArray() +
                            header
                    }
                )
            }
            val clear = cipher.doFinal(bytes.copyOfRange(offset + 12, bytes.size))
            val json = try {
                JSONObject(String(clear))
            } finally {
                clear.fill(0)
            }
            require(json.getString("endpoint") == endpoint(device))
            val agentId = json.getString("id")
            val certificate = android.util.Base64.decode(
                json.getString("certificate"),
                android.util.Base64.NO_WRAP
            )
            if (version >= 2) {
                val metadata = JSONObject(String(header))
                require(metadata.getString("id") == agentId)
                require(
                    metadata.getString("trust") ==
                        TrustedTransport.fingerprint(
                            certificate
                        )
                )
                require(device.agentId == null || device.agentId == agentId)
                require(
                    device.fingerprint == null || device.fingerprint == metadata.getString("trust")
                )
            }
            val endpoints = json.optJSONArray("allowedEndpoints")?.let { a ->
                (0 until a.length()).map { a.getString(it) }
            } ?: listOf(endpoint(device))
            require(endpoints.size in 1..8)
            return Credentials(
                endpoint(device),
                agentId,
                certificate,
                json.getString("token"),
                json.optString("clientId").takeIf { it.isNotEmpty() && it != "null" },
                endpoints,
                version == 1,
                if (version == 3) {
                    json.getJSONArray("relays").let { a ->
                        require(a.length() <= 4)
                        (0 until a.length()).map { index ->
                            val r = a.getJSONObject(index)
                            val endpoint = RelayEndpoint(
                                r.getString("id"),
                                r.getString("url"),
                                r.getString("route"),
                                r.getString("tlsEndpoint"),
                                true
                            )
                            RelayValidation.check(
                                endpoint,
                                r.getString("admission")
                            )
                            RelayAccess(endpoint, r.getString("admission"))
                        }
                    }
                } else {
                    emptyList()
                }
            )
        } catch (_: Exception) {
            // Keep the encrypted record available for recovery after a failed read.
            throw RemoteFailure(FailureKind.CREDENTIALS)
        }
    }

    @Synchronized override fun erase(id: String) {
        file(id).delete()
    }
    companion object {
        fun endpoint(device: Device): String = okhttp3.HttpUrl.Builder().scheme(
            "https"
        ).host(device.host).port(device.port).build().toString()
    }
}
