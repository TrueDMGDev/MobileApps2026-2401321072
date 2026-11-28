package com.truedmgdev.deckline

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.truedmgdev.deckline.data.repository.DataStorePreferencesRepository
import com.truedmgdev.deckline.domain.model.ThemeChoice
import com.truedmgdev.deckline.domain.model.UserPreferences
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class PreferencesTest {
    @Test fun preferencesSurviveStoreReopenAndSelectionClearing() = runBlocking {
        val directory = Files.createTempDirectory("deckline-prefs").toFile()
        val file = directory.resolve("test.preferences_pb")
        var scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            var repository =
                DataStorePreferencesRepository(
                    PreferenceDataStoreFactory.create(scope = scope) {
                        file
                    }
                )
            assertEquals(UserPreferences(), repository.preferences.first())
            repository.appearance(false, ThemeChoice.DARK)
            repository.select("device", "dashboard")
            assertEquals(
                UserPreferences(false, ThemeChoice.DARK, "device", "dashboard"),
                repository.preferences.first()
            )
            scope.coroutineContext[Job]!!.cancelAndJoin()
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            repository =
                DataStorePreferencesRepository(
                    PreferenceDataStoreFactory.create(scope = scope) {
                        file
                    }
                )
            assertEquals(
                UserPreferences(false, ThemeChoice.DARK, "device", "dashboard"),
                repository.preferences.first()
            )
            repository.select(null, null)
            assertEquals(UserPreferences(false, ThemeChoice.DARK), repository.preferences.first())
        } finally {
            scope.coroutineContext[Job]!!.cancelAndJoin()
            directory.deleteRecursively()
        }
    }

    @Test fun unknownThemeFallsBackToSystem() {
        assertEquals(ThemeChoice.SYSTEM, DataStorePreferencesRepository.themeChoice(null))
        assertEquals(ThemeChoice.SYSTEM, DataStorePreferencesRepository.themeChoice("future"))
        assertEquals(ThemeChoice.LIGHT, DataStorePreferencesRepository.themeChoice("LIGHT"))
    }
}
