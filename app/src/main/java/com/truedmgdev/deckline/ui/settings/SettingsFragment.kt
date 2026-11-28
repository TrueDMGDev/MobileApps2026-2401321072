package com.truedmgdev.deckline.ui.settings

import android.os.Bundle
import android.view.View
import androidx.core.view.isVisible
import androidx.fragment.app.viewModels
import com.truedmgdev.deckline.R
import com.truedmgdev.deckline.databinding.FragmentFoundationBinding
import com.truedmgdev.deckline.ui.FoundationFragment
import dagger.hilt.android.AndroidEntryPoint

@AndroidEntryPoint
class SettingsFragment : FoundationFragment(R.string.settings, R.string.settings_description) {
    private val viewModel: SettingsViewModel by viewModels()

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        FragmentFoundationBinding.bind(view).appVersion.apply {
            val info = viewModel.appInfo
            text = getString(R.string.app_version, info.versionName, info.versionCode)
            isVisible = true
        }
    }
}
