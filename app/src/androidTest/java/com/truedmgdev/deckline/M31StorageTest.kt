package com.truedmgdev.deckline

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.truedmgdev.deckline.data.local.DecklineDatabase
import com.truedmgdev.deckline.data.remote.AgentInfo
import com.truedmgdev.deckline.data.remote.TrustedTransport
import com.truedmgdev.deckline.data.repository.DeviceRegistry
import com.truedmgdev.deckline.data.repository.DuplicateAgent
import com.truedmgdev.deckline.data.repository.LocalWorkspaceRepository
import com.truedmgdev.deckline.data.security.CredentialStore
import com.truedmgdev.deckline.data.security.Credentials
import com.truedmgdev.deckline.domain.model.Device
import java.io.File
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class M31StorageTest {
    @get:Rule val migration =
        MigrationTestHelper(
            InstrumentationRegistry.getInstrumentation(),
            DecklineDatabase::class.java
        )

    @Test fun actualM2MigrationPreservesWorkspaceAndLegacyEncryptedPairing() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "m31-migration-${UUID.randomUUID()}"
        val id = UUID.randomUUID().toString()
        val alias = "deckline.migration.$id"
        val device = Device(id, "M2 fixture", "localhost", 8443)
        val credential =
            Credentials(
                CredentialStore.endpoint(device),
                "a".repeat(32),
                byteArrayOf(1, 2, 3),
                "fixture-not-issued"
            )
        val store = CredentialStore(context, alias)
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val secret = KeyGenerator.getInstance("AES", "AndroidKeyStore").apply {
            init(
                KeyGenParameterSpec.Builder(
                    alias,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes("GCM").setEncryptionPaddings("NoPadding").setKeySize(256).build()
            )
        }.generateKey()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, secret)
            updateAAD("$id|${credential.endpoint}".toByteArray())
        }
        val clear = JSONObject().put("endpoint", credential.endpoint).put("id", credential.agentId)
            .put(
                "certificate",
                android.util.Base64.encodeToString(
                    credential.certificate,
                    android.util.Base64.NO_WRAP
                )
            )
            .put("token", credential.token).toString().toByteArray()
        val path = File(context.noBackupFilesDir, "credentials/$id.bin").apply {
            parentFile!!.mkdirs()
        }
        path.writeBytes(byteArrayOf(1, 12) + cipher.iv + cipher.doFinal(clear))
        clear.fill(0)
        val config = "{\"metric\":\"CPU_USAGE\",\"presentation\":\"NUMERIC\"}"
        try {
            migration.createDatabase(dbName, 1).apply {
                execSQL(
                    "INSERT INTO devices VALUES (?, ?, ?, ?, ?, ?)",
                    arrayOf(id, "M2 fixture", "localhost", 8443, 1, 2)
                )
                execSQL(
                    "INSERT INTO dashboards VALUES (?, ?, ?, ?, ?, ?)",
                    arrayOf("board", id, "Gaming", 0, 1, 2)
                )
                execSQL(
                    "INSERT INTO widgets VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    arrayOf("widget", "board", "metric", "CPU", 0, 1, config, 1, 2)
                )
                close()
            }
            migration.runMigrationsAndValidate(
                dbName,
                2,
                true,
                DecklineDatabase.MIGRATION_1_2
            ).close()
            val db = Room.databaseBuilder(
                context,
                DecklineDatabase::class.java,
                dbName
            ).addMigrations(DecklineDatabase.MIGRATION_1_2, DecklineDatabase.MIGRATION_2_3).build()
            try {
                val dao = db.workspaceDao()
                assertEquals(id, dao.device(id)!!.id)
                assertEquals(config, dao.widget("widget")!!.configJson)
                assertEquals("Gaming", dao.dashboard("board")!!.name)
                assertEquals(false, dao.endpoints(id).single().verified)
                val loaded = store.load(device)!!
                assertEquals(credential.token, loaded.token)
                assertTrue(loaded.legacyRecord)
                assertNull(loaded.clientId)
                assertEquals(listOf(credential.endpoint), loaded.allowedEndpoints)
                // Explicit re-pair upgrades the record, keeping the same local identity and workspace.
                store.save(
                    device,
                    Credentials(
                        credential.endpoint,
                        credential.agentId,
                        credential.certificate,
                        "new-nonoperational-fixture",
                        "client-fixture"
                    )
                )
                assertFalse(store.load(device)!!.legacyRecord)
                assertEquals("client-fixture", store.load(device)!!.clientId)
                assertEquals(config, dao.widget("widget")!!.configJson)
            } finally {
                db.close()
            }
        } finally {
            store.erase(id)
            keys.deleteEntry(alias)
            context.deleteDatabase(dbName)
        }
    }

    @Test fun verifiedDuplicateCannotSilentlyReassignOrDeleteWorkspace() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, DecklineDatabase::class.java).build()
        val store = CredentialStore(context)
        val repository = LocalWorkspaceRepository(db, store)
        val registry = DeviceRegistry(db, store)
        val a = repository.saveDevice(null, "First", "localhost", "8443")
        val b = repository.saveDevice(null, "Second", "localhost", "9443")
        val first = Device(a, "First", "localhost", 8443)
        val second = Device(b, "Second", "localhost", 9443)
        val credential =
            Credentials(
                CredentialStore.endpoint(first),
                "a".repeat(32),
                byteArrayOf(1),
                "fixture",
                "client"
            )
        val info =
            AgentInfo(
                credential.agentId, "Agent", "0.4.0", 1, "linux", "CPU",
                emptyList(), emptyList(), null
            )
        try {
            val board = repository.saveDashboard(null, a, "Gaming")
            store.save(first, credential)
            registry.remember(first, credential, info)
            assertEquals(
                a,
                registry.matching(
                    credential.agentId,
                    TrustedTransport.fingerprint(
                        credential.certificate
                    )
                ).single().id
            )
            try {
                registry.remember(second, credential, info)
                fail("silent duplicate")
            } catch (
                _: DuplicateAgent
            ) { }
            assertEquals(board, repository.workspace.first().dashboards.single().id)
            registry.clearPairing(first)
            assertNull(store.load(first))
            assertEquals(board, repository.workspace.first().dashboards.single().id)
            assertNull(db.workspaceDao().device(a)!!.agentId)
            assertFalse(db.workspaceDao().endpoints(a).single().verified)
            repository.deleteDevice(a)
            assertTrue(db.workspaceDao().endpoints(a).isEmpty())
            assertNotNull(db.workspaceDao().device(b))
        } finally {
            store.erase(a)
            store.erase(b)
            db.close()
        }
    }
}
