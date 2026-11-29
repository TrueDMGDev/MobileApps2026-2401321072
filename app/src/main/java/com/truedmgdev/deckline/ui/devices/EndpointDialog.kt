package com.truedmgdev.deckline.ui.devices

import android.app.Dialog
import android.os.Bundle
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.truedmgdev.deckline.R
import com.truedmgdev.deckline.databinding.DialogEndpointBinding
import com.truedmgdev.deckline.ui.WorkspaceViewModel
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch

@AndroidEntryPoint
class EndpointDialog : DialogFragment() {
    private val model: DeviceManagementViewModel by activityViewModels()
    private val workspace: WorkspaceViewModel by activityViewModels()
    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val b = DialogEndpointBinding.inflate(layoutInflater)
        b.verifyEndpoint.setOnClickListener {
            val device =
                workspace.state.value.workspace.devices.find {
                    it.id ==
                        requireArguments().getString("device")
                }
                    ?: return@setOnClickListener
            model.verify(
                device,
                b.endpointHost.text.toString(),
                b.endpointPort.text.toString(),
                b.endpointLabel.text.toString()
            ) {
                dismiss()
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    model.error.collect { b.endpointStatus.setText(it ?: R.string.endpoint_reason) }
                }
                model.busy.collect { b.verifyEndpoint.isEnabled = !it }
            }
        }
        return MaterialAlertDialogBuilder(
            requireContext()
        ).setTitle(R.string.add_endpoint).setView(b.root)
            .setNegativeButton(R.string.cancel, null).create()
    }
    companion object {
        fun create(id: String) = EndpointDialog().apply {
            arguments =
                Bundle().apply { putString("device", id) }
        }
    }
}
