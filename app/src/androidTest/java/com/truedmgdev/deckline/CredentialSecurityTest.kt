package com.truedmgdev.deckline

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.truedmgdev.deckline.data.local.DecklineDatabase
import com.truedmgdev.deckline.data.remote.FailureKind
import com.truedmgdev.deckline.data.remote.RemoteFailure
import com.truedmgdev.deckline.data.repository.LocalWorkspaceRepository
import com.truedmgdev.deckline.data.security.CredentialStore
import com.truedmgdev.deckline.data.security.Credentials
import com.truedmgdev.deckline.domain.model.Device
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

/** Uses disposable per-test records only; never removes or invalidates the shared Keystore key. */
@RunWith(AndroidJUnit4::class)
class CredentialSecurityTest {
    @Test fun encryptedStorageUsesFreshNoncesAndRejectsWrongAssociationAndTampering() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = CredentialStore(context)
        val device = Device(UUID.randomUUID().toString(), "Fixture", "localhost", 8443)
        val fake =
            Credentials(
                CredentialStore.endpoint(device),
                "fixture",
                byteArrayOf(1, 2, 3),
                "public-test-fixture"
            )
        val file = File(context.noBackupFilesDir, "credentials/${device.id}.bin")
        try {
            store.save(device, fake)
            val first = file.readBytes()
            assertFalse(String(first, Charsets.ISO_8859_1).contains(fake.token))
            assertArrayEquals(fake.certificate, store.load(device)!!.certificate)
            assertEquals(fake.agentId, store.load(device)!!.agentId)
            store.save(device, fake)
            assertNotEquals(first.toList(), file.readBytes().toList())
            try {
                store.load(device.copy(port = 8444))
                fail("endpoint reassociation")
            } catch (
                error: RemoteFailure
            ) {
                assertEquals(FailureKind.CREDENTIALS, error.kind)
            }
            // Failed association must not destroy the unrelated valid encrypted record.
            assertEquals(fake.token, store.load(device)!!.token)
            store.save(device, fake)
            val corrupt = file.readBytes().apply {
                this[lastIndex] =
                    (this[lastIndex].toInt() xor 1).toByte()
            }
            file.writeBytes(corrupt)
            try {
                store.load(device)
                fail("GCM tampering accepted")
            } catch (
                error: RemoteFailure
            ) {
                assertEquals(FailureKind.CREDENTIALS, error.kind)
            }
            assertArrayEquals(corrupt, file.readBytes())
            try {
                store.load(device)
                fail("corrupt record accepted on retry")
            } catch (
                error: RemoteFailure
            ) {
                assertEquals(FailureKind.CREDENTIALS, error.kind)
            }
        } finally {
            store.erase(device.id)
        }
    }

    @Test fun deviceDeletionAndEndpointEditingRemoveOnlyAssociatedCredentials() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, DecklineDatabase::class.java).build()
        val store = CredentialStore(context)
        val repository = LocalWorkspaceRepository(db, store)
        val id = repository.saveDevice(null, "Fixture", "localhost", "8443")
        val device = Device(id, "Fixture", "localhost", 8443)
        val fake =
            Credentials(
                CredentialStore.endpoint(device),
                "fixture",
                byteArrayOf(1),
                "public-test-fixture"
            )
        try {
            store.save(device, fake)
            repository.saveDevice(id, "Renamed", "localhost", "8443")
            assertEquals(fake.token, store.load(device)!!.token)
            repository.saveDevice(id, "Renamed", "localhost", "8444")
            assertNull(store.load(device))
            val updated = device.copy(port = 8444)
            store.save(
                updated,
                Credentials(
                    CredentialStore.endpoint(updated),
                    "fixture",
                    byteArrayOf(1),
                    "public-test-fixture"
                )
            )
            repository.deleteDevice(id)
            assertNull(store.load(updated))
        } finally {
            store.erase(id)
            db.close()
        }
    }

    @Test fun missingKeystoreKeyRequiresRepairAndNewPairingRecovers() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val alias = "deckline.test.${UUID.randomUUID()}"
        val store = CredentialStore(context, alias)
        val device = Device(UUID.randomUUID().toString(), "Fixture", "localhost", 8443)
        val fake =
            Credentials(
                CredentialStore.endpoint(device),
                "fixture",
                byteArrayOf(1),
                "public-test-fixture"
            )
        val keys = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        try {
            store.save(device, fake)
            keys.deleteEntry(alias)
            try {
                store.load(device)
                fail("Missing key accepted")
            } catch (
                error: RemoteFailure
            ) {
                assertEquals(FailureKind.CREDENTIALS, error.kind)
            }
            assertTrue(File(context.noBackupFilesDir, "credentials/${device.id}.bin").exists())
            store.save(device, fake)
            assertEquals(fake.agentId, store.load(device)!!.agentId)
        } finally {
            store.erase(device.id)
            keys.deleteEntry(alias)
        }
    }
}
