package com.truedmgdev.deckline.ui.devices

import android.os.Bundle
import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.truedmgdev.deckline.R
import com.truedmgdev.deckline.databinding.FragmentDevicesBinding
import com.truedmgdev.deckline.ui.EditorDialog
import com.truedmgdev.deckline.ui.RecordAction
import com.truedmgdev.deckline.ui.RecordAdapter
import com.truedmgdev.deckline.ui.RecordRow
import com.truedmgdev.deckline.ui.WorkspaceViewModel
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch

@AndroidEntryPoint
class DevicesFragment : Fragment(R.layout.fragment_devices) {
    private val viewModel: WorkspaceViewModel by activityViewModels()
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val b = FragmentDevicesBinding.bind(view)
        ViewCompat.setAccessibilityHeading(b.screenTitle, true)
        val adapter = RecordAdapter(false) { row, action ->
            when (action) {
                RecordAction.SELECT -> viewModel.selectDevice(row.id)

                RecordAction.EDIT -> EditorDialog.create(
                    "device",
                    row.id
                ).show(parentFragmentManager, "editor")

                RecordAction.DELETE -> MaterialAlertDialogBuilder(
                    requireContext()
                ).setTitle(
                    getString(R.string.delete_title, row.name)
                ).setMessage(R.string.delete_device_warning)
                    .setNegativeButton(R.string.cancel, null).setPositiveButton(R.string.delete) {
                            _,
                            _
                        ->
                        viewModel.deleteDevice(row.id)
                    }.show()

                else -> Unit
            }
        }
        b.items.layoutManager = LinearLayoutManager(requireContext())
        b.items.adapter = adapter
        b.addDevice.setOnClickListener {
            EditorDialog.create("device").show(parentFragmentManager, "editor")
        }
        b.retry.setOnClickListener { viewModel.retry() }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.state.collect { state ->
                    adapter.submitList(
                        state.workspace.devices.map {
                            RecordRow(
                                it.id,
                                it.name,
                                getString(R.string.record_address, it.host, it.port),
                                it.id == state.selection.device?.id
                            )
                        }
                    )
                    b.empty.isVisible =
                        state.loading || state.error || state.workspace.devices.isEmpty()
                    b.empty.setText(
                        when {
                            state.error -> R.string.storage_error
                            state.loading -> R.string.loading
                            else -> R.string.no_devices
                        }
                    )
                    b.retry.isVisible = state.error
                    b.addDevice.isEnabled = !state.busy && !state.loading
                }
            }
        }
    }
}
