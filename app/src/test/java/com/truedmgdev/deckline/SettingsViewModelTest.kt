package com.truedmgdev.deckline

import com.truedmgdev.deckline.data.repository.AppInfoRepository
import com.truedmgdev.deckline.data.repository.BuildAppInfoRepository
import com.truedmgdev.deckline.domain.model.AppInfo
import com.truedmgdev.deckline.ui.settings.SettingsViewModel
import org.junit.Assert.assertEquals
import org.junit.Test

class SettingsViewModelTest {
    @Test
    fun settingsShowsMetadataSuppliedByRepository() {
        val metadata = AppInfo("3.2.1", 42)
        val repository = object : AppInfoRepository {
            override fun getAppInfo() = metadata
        }

        assertEquals(metadata, SettingsViewModel(repository).appInfo)
    }

    @Test
    fun buildRepositoryUsesPackagedVersion() {
        val info = BuildAppInfoRepository().getAppInfo()

        assertEquals(BuildConfig.VERSION_NAME, info.versionName)
        assertEquals(BuildConfig.VERSION_CODE, info.versionCode)
        assertEquals("0.5.0", info.versionName)
        assertEquals(5, info.versionCode)
    }
}
