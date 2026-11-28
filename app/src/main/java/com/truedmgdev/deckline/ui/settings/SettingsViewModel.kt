package com.truedmgdev.deckline.ui.settings

import androidx.lifecycle.ViewModel
import com.truedmgdev.deckline.data.repository.AppInfoRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject

@HiltViewModel
class SettingsViewModel @Inject constructor(repository: AppInfoRepository) : ViewModel() {
    // Build metadata is immutable. No polling or reactive subscription is needed in M0.
    val appInfo = repository.getAppInfo()
}
