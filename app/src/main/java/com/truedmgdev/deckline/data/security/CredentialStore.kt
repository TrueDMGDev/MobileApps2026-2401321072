package com.truedmgdev.deckline.data.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import com.truedmgdev.deckline.data.remote.FailureKind
import com.truedmgdev.deckline.data.remote.RemoteFailure
import com.truedmgdev.deckline.domain.model.Device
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
class Credentials(
    val endpoint: String,
    val agentId: String,
    val certificate: ByteArray,
    val token: String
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
            val cipher = encryptionCipher().apply {
                updateAAD("${device.id}|${credential.endpoint}".toByteArray())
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
                .put("token", credential.token).toString().toByteArray()
            val encrypted = try {
                cipher.doFinal(json)
            } finally {
                json.fill(0)
            }
            val target = file(device.id)
            val stream = target.startWrite()
            try {
                stream.write(byteArrayOf(1, cipher.iv.size.toByte()))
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
            require(bytes.size > 30 && bytes[0] == 1.toByte() && bytes[1] == 12.toByte())
            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(
                    Cipher.DECRYPT_MODE,
                    key(false),
                    GCMParameterSpec(128, bytes.copyOfRange(2, 14))
                )
                updateAAD("${device.id}|${endpoint(device)}".toByteArray())
            }
            val clear = cipher.doFinal(bytes.copyOfRange(14, bytes.size))
            val json = JSONObject(String(clear))
            clear.fill(0)
            require(json.getString("endpoint") == endpoint(device))
            return Credentials(
                endpoint(device),
                json.getString("id"),
                android.util.Base64.decode(
                    json.getString("certificate"),
                    android.util.Base64.NO_WRAP
                ),
                json.getString("token")
            )
        } catch (_: Exception) {
            target.delete()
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
