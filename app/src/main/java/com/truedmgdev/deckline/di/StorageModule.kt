package com.truedmgdev.deckline.di

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.preferencesDataStoreFile
import androidx.room.Room
import com.truedmgdev.deckline.data.local.DecklineDatabase
import com.truedmgdev.deckline.data.repository.DataStorePreferencesRepository
import com.truedmgdev.deckline.data.repository.LocalWorkspaceRepository
import com.truedmgdev.deckline.data.repository.PreferencesRepository
import com.truedmgdev.deckline.data.repository.WorkspaceRepository
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class StorageModule {
    @Binds @Singleton
    abstract fun workspace(repository: LocalWorkspaceRepository): WorkspaceRepository

    @Binds @Singleton
    abstract fun preferences(repository: DataStorePreferencesRepository): PreferencesRepository
    companion object {
        @Provides @Singleton
        fun preferencesStore(@ApplicationContext context: Context): DataStore<Preferences> =
            PreferenceDataStoreFactory.create {
                context.preferencesDataStoreFile("workspace_preferences")
            }

        @Provides @Singleton
        fun database(@ApplicationContext context: Context): DecklineDatabase = Room.databaseBuilder(
            context,
            DecklineDatabase::class.java,
            "deckline.db"
        ).addMigrations(DecklineDatabase.MIGRATION_1_2, DecklineDatabase.MIGRATION_2_3).build()
    }
}
