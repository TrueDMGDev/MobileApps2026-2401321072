package com.truedmgdev.deckline

import android.content.Context
import android.database.Cursor
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.truedmgdev.deckline.data.local.DecklineDatabase
import java.io.File
import java.security.MessageDigest
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Explicit read-only audit. Only counts and digests leave the process. */
@HumanAcceptance
class WorkspacePreservationAudit {
    @Test fun recordLogicalWorkspaceAndPrivateFileDigests() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("preservationAudit") == "true")
        val label = requireNotNull(args.getString("auditLabel"))
        require(label in setOf("before", "after"))
        val context = ApplicationProvider.getApplicationContext<Context>()
        require(context.getDatabasePath("deckline.db").isFile)
        val db = Room.databaseBuilder(context, DecklineDatabase::class.java, "deckline.db").build()
        val tables = JSONObject()
        try {
            val sqlite = db.openHelper.readableDatabase
            sqlite.beginTransactionNonExclusive()
            try {
                for (table in listOf(
                    "devices",
                    "endpoints",
                    "relay_endpoints",
                    "dashboards",
                    "widgets"
                )) {
                    val hash = MessageDigest.getInstance("SHA-256")
                    var count = 0
                    sqlite.query("SELECT * FROM $table ORDER BY id").use { rows ->
                        while (rows.moveToNext()) {
                            count++
                            for (column in 0 until rows.columnCount) {
                                val type = rows.getType(column)
                                hash.update(type.toByte())
                                val value = when (type) {
                                    Cursor.FIELD_TYPE_NULL -> byteArrayOf()
                                    Cursor.FIELD_TYPE_BLOB -> rows.getBlob(column)
                                    else -> rows.getString(column).toByteArray(Charsets.UTF_8)
                                }
                                hash.update(value.size.toString().toByteArray(Charsets.US_ASCII))
                                hash.update(0.toByte())
                                hash.update(value)
                            }
                        }
                    }
                    tables.put(
                        table,
                        JSONObject().put("count", count).put("sha256", hex(hash.digest()))
                    )
                }
                sqlite.setTransactionSuccessful()
            } finally {
                sqlite.endTransaction()
            }
        } finally {
            db.close()
        }
        val result = JSONObject().put("tables", tables)
        result.put("credentials", files(File(context.noBackupFilesDir, "credentials")))
        result.put("preferences", files(File(context.filesDir, "datastore")))
        result.put(
            "sharedPreferences",
            files(File(context.applicationInfo.dataDir, "shared_prefs"))
        )
        File(context.cacheDir, "final-preservation-$label.json").writeText(result.toString(2))
    }

    private fun files(directory: File): JSONObject {
        val result = JSONObject()
        if (!directory.isDirectory) return result
        for (file in directory.walkTopDown().filter { it.isFile }.sortedBy { it.path }) {
            val hash = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(4096)
                while (true) {
                    val size = input.read(buffer)
                    if (size < 0) break
                    hash.update(buffer, 0, size)
                }
            }
            // Hash filenames too; no production profile names or file content are exported.
            val key = MessageDigest.getInstance("SHA-256")
                .digest(file.relativeTo(directory).path.toByteArray(Charsets.UTF_8))
            result.put(hex(key), hex(hash.digest()))
        }
        return result
    }

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }
}
