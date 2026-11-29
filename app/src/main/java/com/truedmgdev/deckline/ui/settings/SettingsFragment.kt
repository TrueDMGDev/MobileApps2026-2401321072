package com.truedmgdev.deckline.ui.settings

import android.os.Bundle
import android.view.View
import android.widget.ArrayAdapter
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.truedmgdev.deckline.R
import com.truedmgdev.deckline.databinding.FragmentSettingsBinding
import com.truedmgdev.deckline.domain.model.ThemeChoice
import com.truedmgdev.deckline.ui.WorkspaceViewModel
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch

@AndroidEntryPoint
class SettingsFragment : Fragment(R.layout.fragment_settings) {
    private val viewModel: SettingsViewModel by viewModels()
    private val workspace: WorkspaceViewModel by activityViewModels()
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val b = FragmentSettingsBinding.bind(view)
        ViewCompat.setAccessibilityHeading(b.screenTitle, true)
        val info = viewModel.appInfo
        b.appVersion.text = getString(R.string.app_version, info.versionName, info.versionCode)
        val themes = resources.getStringArray(R.array.themes)
        b.theme.setAdapter(
            ArrayAdapter(requireContext(), android.R.layout.simple_dropdown_item_1line, themes)
        )
        b.immersive.setOnCheckedChangeListener { _, checked ->
            val prefs = workspace.preferences.value
            if (prefs.immersive != checked) workspace.appearance(checked, prefs.theme)
        }
        b.theme.setOnClickListener { b.theme.showDropDown() }
        b.theme.setOnItemClickListener { _, _, index, _ ->
            workspace.appearance(workspace.preferences.value.immersive, ThemeChoice.entries[index])
        }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                workspace.state.collect { state ->
                    b.immersive.isChecked = state.preferences.immersive
                    b.immersive.isEnabled = !state.busy
                    b.theme.isEnabled = !state.busy
                    b.theme.setText(themes[state.preferences.theme.ordinal], false)
                    b.error.isVisible = state.error
                }
            }
        }
    }
}
