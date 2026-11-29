package com.truedmgdev.deckline

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.truedmgdev.deckline.data.local.DecklineDatabase
import com.truedmgdev.deckline.data.security.CredentialStore
import com.truedmgdev.deckline.domain.model.Device
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Explicit read-only audit: no save, erase, key creation or secret export. */
@HumanAcceptance
class CredentialPreservationAudit {
    @Test fun existingRecordsRemainReadableWithTheirOriginalKeystoreKey() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(arguments.getString("auditExistingCredentials") == "true")
        val expected = requireNotNull(arguments.getString("expectedCredentials")).toInt()
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.databaseBuilder(context, DecklineDatabase::class.java, "deckline.db").build()
        val store = CredentialStore(context)
        var checked = 0
        try {
            for (row in db.workspaceDao().devices()) {
                val file = File(context.noBackupFilesDir, "credentials/${row.id}.bin")
                if (!file.exists()) continue
                val before = digest(file)
                val device = Device(
                    row.id,
                    row.name,
                    row.host,
                    row.port,
                    row.agentId,
                    row.fingerprint
                )
                val credential = requireNotNull(store.load(device))
                if (row.agentId != null) assertEquals(row.agentId, credential.agentId)
                assertArrayEquals(before, digest(file))
                checked++
            }
            assertEquals(expected, checked)
            instrumentation.sendStatus(
                0,
                android.os.Bundle().apply {
                    putInt("credentialRecordsReadable", checked)
                    putBoolean("encryptedRecordsUnchanged", true)
                }
            )
        } finally {
            db.close()
        }
    }
    private fun digest(file: File): ByteArray {
        val hash = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                hash.update(buffer, 0, n)
            }
        }
        return hash.digest()
    }
}
