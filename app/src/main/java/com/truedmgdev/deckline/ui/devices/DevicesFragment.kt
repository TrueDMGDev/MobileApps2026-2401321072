package com.truedmgdev.deckline.ui.devices

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.widget.PopupMenu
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
import com.truedmgdev.deckline.domain.model.Device
import com.truedmgdev.deckline.ui.ConnectionViewModel
import com.truedmgdev.deckline.ui.EditorDialog
import com.truedmgdev.deckline.ui.PairingDialog
import com.truedmgdev.deckline.ui.RecordAction
import com.truedmgdev.deckline.ui.RecordAdapter
import com.truedmgdev.deckline.ui.RecordRow
import com.truedmgdev.deckline.ui.WorkspaceViewModel
import com.truedmgdev.deckline.ui.label
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch

@AndroidEntryPoint
class DevicesFragment : Fragment(R.layout.fragment_devices) {
    private val viewModel: WorkspaceViewModel by activityViewModels()
    private val connection: ConnectionViewModel by activityViewModels()
    private var pending: (() -> Unit)? = null
    private val permission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val action = pending
            pending = null
            if (granted) action?.invoke() else connection.repository.permissionDenied()
        }
    private fun withPermission(action: () -> Unit) {
        if (connection.repository.permitted()) {
            action()
            return
        }
        val preferences = requireContext().getSharedPreferences("network_permission", 0)
        val asked = preferences.getBoolean("asked", false)
        MaterialAlertDialogBuilder(requireContext()).setTitle(R.string.network_permission_title)
            .setMessage(R.string.network_permission_reason).setNegativeButton(R.string.cancel, null)
            .setPositiveButton(
                if (asked &&
                    !shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_LOCAL_NETWORK)
                ) {
                    R.string.open_app_settings
                } else {
                    R.string.continue_action
                }
            ) { _, _ ->
                if (asked &&
                    !shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_LOCAL_NETWORK)
                ) {
                    startActivity(
                        Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:${requireContext().packageName}")
                        )
                    )
                } else {
                    pending = action
                    preferences.edit().putBoolean("asked", true).apply()
                    permission.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
                }
            }.show()
    }
    private fun menu(device: Device, anchor: View) {
        val labels =
            listOf(
                R.string.pair_device,
                R.string.connect,
                R.string.disconnect,
                R.string.re_pair,
                R.string.unpair,
                R.string.device_information
            )
        val popup = PopupMenu(requireContext(), anchor)
        labels.forEachIndexed { index, label -> popup.menu.add(0, index, index, label) }
        popup.menu.getItem(2).isEnabled = connection.repository.state.value.deviceId == device.id
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                0, 3 -> withPermission {
                    viewModel.selectDevice(device.id)
                    connection.repository.select(device)
                    connection.repository.disconnect()
                    connection.begin(device)
                    PairingDialog().show(parentFragmentManager, "pairing")
                }

                1 -> withPermission {
                    viewModel.selectDevice(device.id)
                    connection.repository.connect(device)
                }

                2 -> connection.repository.disconnect()

                4 -> MaterialAlertDialogBuilder(
                    requireContext()
                ).setTitle(R.string.unpair).setMessage(R.string.unpair_confirmation)
                    .setNegativeButton(R.string.cancel, null).setPositiveButton(R.string.unpair) {
                            _,
                            _
                        ->
                        connection.repository.unpair(device)
                    }.show()

                5 -> {
                    val state = connection.repository.state.value
                    val info = state.info.takeIf { state.deviceId == device.id }
                    val detail =
                        info?.let {
                            getString(
                                R.string.hardware_info,
                                it.name,
                                it.version,
                                it.cpuModel,
                                it.gpus.joinToString { gpu ->
                                    "${gpu.name} [${gpu.id}]"
                                },
                                it.networkInterface ?: getString(R.string.unavailable)
                            )
                        }
                            ?: getString(R.string.connection_disconnected)
                    MaterialAlertDialogBuilder(
                        requireContext()
                    ).setTitle(
                        R.string.device_information
                    ).setMessage(detail).setPositiveButton(android.R.string.ok, null).show()
                }
            }
            true
        }
        popup.show()
    }
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val b = FragmentDevicesBinding.bind(view)
        ViewCompat.setAccessibilityHeading(b.screenTitle, true)
        val adapter = RecordAdapter(false, connections = true) { row, action ->
            when (action) {
                RecordAction.CONNECTION -> viewModel.state.value.workspace.devices.find {
                    it.id ==
                        row.id
                }?.let { menu(it, b.addDevice) }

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
                launch {
                    connection.repository.state.collect { state ->
                        b.screenDescription.setText(state.status.label())
                    }
                }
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
