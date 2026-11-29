package com.truedmgdev.deckline

import android.content.Context
import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.truedmgdev.deckline.data.local.DecklineDatabase
import com.truedmgdev.deckline.data.remote.TrustedTransport
import com.truedmgdev.deckline.data.repository.LocalWorkspaceRepository
import com.truedmgdev.deckline.data.security.CredentialStore
import com.truedmgdev.deckline.data.security.Credentials
import com.truedmgdev.deckline.data.security.RelayAccess
import com.truedmgdev.deckline.domain.model.Device
import com.truedmgdev.deckline.domain.model.RelayEndpoint
import java.io.File
import java.security.KeyStore
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class M32StorageTest {
    @get:Rule val migration =
        MigrationTestHelper(
            InstrumentationRegistry.getInstrumentation(),
            DecklineDatabase::class.java
        )

    @Test fun versionTwoWorkspaceMigratesWithoutRewritingEncryptedCredentials() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val id = UUID.randomUUID().toString()
        val alias = "deckline.m32.fixture.$id"
        val dbName = "m32-$id"
        val device = Device(id, "Existing profile", "localhost", 8443)
        val store = CredentialStore(context, alias)
        val credential =
            Credentials(
                CredentialStore.endpoint(device),
                "a".repeat(32),
                byteArrayOf(1, 2, 3),
                "nonoperational-test-token",
                "fixture-client"
            )
        // Preserve the original v2 AAD with a genuine Keystore-backed record.
        store.save(device, credential)
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(javax.crypto.Cipher.ENCRYPT_MODE, keys.getKey(alias, null))
        }
        val header = org.json.JSONObject().put(
            "id",
            credential.agentId
        ).put(
            "trust",
            TrustedTransport.fingerprint(credential.certificate)
        ).toString().toByteArray()
        cipher.updateAAD("$id|${credential.endpoint}|".toByteArray() + header)
        val clear = org.json.JSONObject().put(
            "endpoint",
            credential.endpoint
        ).put(
            "id",
            credential.agentId
        ).put(
            "certificate",
            android.util.Base64.encodeToString(credential.certificate, android.util.Base64.NO_WRAP)
        ).put(
            "token",
            credential.token
        ).put(
            "clientId",
            credential.clientId
        ).put(
            "allowedEndpoints",
            org.json.JSONArray(listOf(credential.endpoint))
        ).toString().toByteArray()
        val path = File(context.noBackupFilesDir, "credentials/$id.bin")
        path.writeBytes(
            byteArrayOf(2, 12, (header.size shr 8).toByte(), header.size.toByte()) + header +
                cipher.iv +
                cipher.doFinal(clear)
        )
        clear.fill(0)
        val before = path.readBytes()
        try {
            migration.createDatabase(dbName, 2).apply {
                execSQL(
                    "INSERT INTO devices (id,name,host,port,createdAt,updatedAt,agentId,fingerprint,credentialKind) VALUES (?,?,?,?,?,?,?,?,?)",
                    arrayOf<Any>(
                        id, device.name, device.host, device.port, 1, 2, credential.agentId,
                        TrustedTransport.fingerprint(credential.certificate),
                        "individual"
                    )
                )
                execSQL(
                    "INSERT INTO dashboards VALUES (?,?,?,?,?,?)",
                    arrayOf<Any>("board", id, "Existing dashboard", 0, 1, 2)
                )
                execSQL(
                    "INSERT INTO endpoints VALUES (?,?,?,?,?,?,?,?)",
                    arrayOf<Any>("endpoint", id, device.host, device.port, "LAN", 0, "direct", 1)
                )
                close()
            }
            migration.runMigrationsAndValidate(
                dbName,
                3,
                true,
                DecklineDatabase.MIGRATION_2_3
            ).close()
            val db = Room.databaseBuilder(
                context,
                DecklineDatabase::class.java,
                dbName
            ).addMigrations(DecklineDatabase.MIGRATION_2_3).build()
            try {
                val workspace = LocalWorkspaceRepository(db, store).workspace.first()
                assertEquals(id, workspace.devices.single().id)
                assertEquals("Existing dashboard", workspace.dashboards.single().name)
                assertTrue(workspace.devices.single().endpoints.single().verified)
                assertTrue(workspace.devices.single().relays.isEmpty())
                val loaded = store.load(device)!!
                assertEquals(credential.token, loaded.token)
                assertTrue(before.contentEquals(path.readBytes()))
                val relay =
                    RelayEndpoint(
                        "fixture-relay",
                        "https://relay.example/",
                        "r".repeat(22),
                        credential.endpoint,
                        true
                    )
                val admission = "t".repeat(43)
                store.save(
                    device,
                    Credentials(
                        loaded.endpoint,
                        loaded.agentId,
                        loaded.certificate,
                        loaded.token,
                        loaded.clientId,
                        loaded.allowedEndpoints,
                        relays = listOf(RelayAccess(relay, admission))
                    )
                )
                assertEquals(3, path.readBytes()[0].toInt())
                assertFalse(String(path.readBytes(), Charsets.ISO_8859_1).contains(admission))
                assertEquals(admission, store.load(device)!!.relays.single().admission)
                assertEquals(credential.token, store.load(device)!!.token)
            } finally {
                db.close()
            }
        } finally {
            store.erase(id)
            keys.deleteEntry(alias)
            context.deleteDatabase(dbName)
        }
    }
}
