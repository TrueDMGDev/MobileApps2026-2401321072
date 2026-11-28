package com.truedmgdev.deckline.ui

import android.os.Bundle
import android.view.View
import androidx.annotation.StringRes
import androidx.core.view.ViewCompat
import androidx.fragment.app.Fragment
import com.truedmgdev.deckline.R
import com.truedmgdev.deckline.databinding.FragmentFoundationBinding

/** Shared presentation for the static M0 screens. Subclasses have public no-arg constructors. */
abstract class FoundationFragment(
    @param:StringRes private val title: Int,
    @param:StringRes private val description: Int
) : Fragment(R.layout.fragment_foundation) {
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        FragmentFoundationBinding.bind(view).apply {
            screenTitle.setText(title)
            ViewCompat.setAccessibilityHeading(screenTitle, true)
            screenDescription.setText(description)
        }
    }
}
