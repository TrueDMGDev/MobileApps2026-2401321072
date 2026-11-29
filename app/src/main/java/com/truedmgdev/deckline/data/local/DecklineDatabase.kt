package com.truedmgdev.deckline.data.local

import androidx.room.Database
import androidx.room.RoomDatabase

@Database(
    entities = [
        DeviceEntity::class, DashboardEntity::class, WidgetEntity::class,
        EndpointEntity::class
    ],
    version = 2,
    exportSchema = true
)
abstract class DecklineDatabase : RoomDatabase() {
    abstract fun workspaceDao(): WorkspaceDao
    companion object {
        val MIGRATION_1_2 = object : androidx.room.migration.Migration(1, 2) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                listOf(
                    "agentId",
                    "fingerprint",
                    "agentName",
                    "hardware",
                    "credentialKind"
                ).forEach {
                    db.execSQL("ALTER TABLE devices ADD COLUMN $it TEXT")
                }
                db.execSQL("ALTER TABLE devices ADD COLUMN lastConnected INTEGER")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS endpoints (id TEXT NOT NULL, deviceId TEXT NOT NULL, host TEXT NOT NULL, port INTEGER NOT NULL, label TEXT NOT NULL, priority INTEGER NOT NULL, transport TEXT NOT NULL, verified INTEGER NOT NULL, PRIMARY KEY(id), FOREIGN KEY(deviceId) REFERENCES devices(id) ON UPDATE NO ACTION ON DELETE CASCADE)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_endpoints_deviceId ON endpoints(deviceId)"
                )
                db.execSQL(
                    "INSERT INTO endpoints SELECT id || '-primary', id, host, port, 'Direct', 0, 'direct', 0 FROM devices"
                )
            }
        }
    }
}
