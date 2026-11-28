package com.truedmgdev.deckline.data.local

import androidx.room.Database
import androidx.room.RoomDatabase

@Database(
    entities = [DeviceEntity::class, DashboardEntity::class, WidgetEntity::class],
    version = 1,
    exportSchema = true
)
abstract class DecklineDatabase : RoomDatabase() {
    abstract fun workspaceDao(): WorkspaceDao
}
