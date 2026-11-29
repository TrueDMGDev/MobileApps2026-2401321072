package com.truedmgdev.deckline.data.repository

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.truedmgdev.deckline.domain.model.ThemeChoice
import com.truedmgdev.deckline.domain.model.UserPreferences
import javax.inject.Inject
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

interface PreferencesRepository {
    val preferences: Flow<UserPreferences>
    suspend fun appearance(immersive: Boolean, theme: ThemeChoice)
    suspend fun select(deviceId: String?, dashboardId: String?)
}
class DataStorePreferencesRepository @Inject constructor(
    private val store: DataStore<Preferences>
) : PreferencesRepository {
    private val immersiveKey = booleanPreferencesKey("immersive")
    private val themeKey = stringPreferencesKey("theme")
    private val deviceKey = stringPreferencesKey("device")
    private val dashboardKey = stringPreferencesKey("dashboard")
    override val preferences = store.data.map { values ->
        UserPreferences(
            values[immersiveKey] ?: true,
            themeChoice(values[themeKey]),
            values[deviceKey],
            values[dashboardKey]
        )
    }
    override suspend fun appearance(immersive: Boolean, theme: ThemeChoice) {
        store.edit {
            it[immersiveKey] =
                immersive
            it[themeKey] = theme.name
        }
    }
    override suspend fun select(deviceId: String?, dashboardId: String?) {
        store.edit {
            val previousDevice = it[deviceKey]
            val previousDashboard = it[dashboardKey]
            if (previousDevice != null && previousDashboard != null) {
                it[stringPreferencesKey("dashboard.$previousDevice")] = previousDashboard
            }
            if (deviceId == null) it.remove(deviceKey) else it[deviceKey] = deviceId
            val restored =
                dashboardId ?: deviceId?.let { id -> it[stringPreferencesKey("dashboard.$id")] }
            if (restored == null) {
                it.remove(dashboardKey)
            } else {
                it[dashboardKey] = restored
                if (deviceId != null) it[stringPreferencesKey("dashboard.$deviceId")] = restored
            }
        }
    }
    companion object {
        fun themeChoice(value: String?): ThemeChoice = runCatching {
            ThemeChoice.valueOf(value ?: "SYSTEM")
        }.getOrDefault(ThemeChoice.SYSTEM)
    }
}
