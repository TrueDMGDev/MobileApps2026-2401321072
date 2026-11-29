package com.truedmgdev.deckline.ui

import android.app.Dialog
import android.os.Bundle
import android.view.WindowManager
import androidx.core.view.isVisible
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.truedmgdev.deckline.R
import com.truedmgdev.deckline.databinding.DialogPairingBinding
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch

@AndroidEntryPoint
class PairingDialog : DialogFragment() {
    private val model: ConnectionViewModel by activityViewModels()
    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val b = DialogPairingBinding.inflate(layoutInflater)
        val dialog = MaterialAlertDialogBuilder(
            requireContext()
        ).setTitle(R.string.pair_device).setView(b.root)
            .setNegativeButton(R.string.cancel, null).create()
        // The entire pairing window is protected, including masked-token entry and error states.
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        b.verify.setOnClickListener {
            MaterialAlertDialogBuilder(requireContext()).setTitle(R.string.verify_fingerprint)
                .setMessage(
                    R.string.fingerprint_confirmation
                ).setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.fingerprint_matches) { _, _ -> model.verified() }.show()
        }
        b.authenticate.setOnClickListener {
            val token = b.token.text?.toString().orEmpty()
            b.token.text?.clear()
            model.authenticate(token)
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                model.pairing.collect { state ->
                    if (state.success) {
                        dismiss()
                        return@collect
                    }
                    b.pairStatus.text = when {
                        state.error != null -> getString(state.error.label())

                        state.inspecting -> getString(R.string.connection_verifying)

                        state.busy -> getString(R.string.connection_authenticating)

                        state.certificate != null -> getString(
                            R.string.fingerprint_instructions,
                            state.certificate.identity
                        )

                        else -> getString(R.string.pairing_restart)
                    }
                    b.fingerprint.text =
                        state.certificate?.fingerprint?.chunked(8)?.joinToString(" ").orEmpty()
                    b.verify.isVisible = state.certificate != null && !state.verified
                    b.tokenLayout.isVisible = state.verified
                    b.authenticate.isVisible = state.verified
                    b.authenticate.isEnabled = !state.busy
                }
            }
        }
        return dialog
    }
    override fun onDismiss(dialog: android.content.DialogInterface) {
        super.onDismiss(dialog)
        model.end()
    }
}
