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
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.truedmgdev.deckline.R
import com.truedmgdev.deckline.data.remote.ConnectionStatus
import com.truedmgdev.deckline.databinding.FragmentDevicesBinding
import com.truedmgdev.deckline.domain.model.ConnectionMode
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
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

@AndroidEntryPoint
class DevicesFragment : Fragment(R.layout.fragment_devices) {
    private val viewModel: WorkspaceViewModel by activityViewModels()
    private val connection: ConnectionViewModel by activityViewModels()
    private val management: DeviceManagementViewModel by activityViewModels()
    private var pending: (() -> Unit)? = null
    private val permission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val action = pending
            pending = null
            if (granted) action?.invoke() else connection.repository.permissionDenied()
        }
    private fun withPermission(action: () -> Unit) {
        if (android.os.Build.VERSION.SDK_INT < 37 || connection.repository.permitted()) {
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
                R.string.device_information,
                R.string.endpoints,
                R.string.open_workspace,
                R.string.scan_qr, R.string.connection_mode
            )
        val popup = PopupMenu(requireContext(), anchor)
        labels.forEachIndexed { index, label -> popup.menu.add(0, index, index, label) }
        popup.menu.getItem(2).isEnabled = connection.repository.state.value.deviceId == device.id
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                0, 3 -> {
                    val begin = {
                        withPermission {
                            viewModel.selectDevice(device.id)
                            connection.repository.select(device)
                            connection.repository.disconnect()
                            connection.begin(device)
                            PairingDialog().show(parentFragmentManager, "pairing")
                        }
                    }
                    if (device.agentId !=
                        null
                    ) {
                        MaterialAlertDialogBuilder(requireContext()).setTitle(R.string.re_pair)
                            .setMessage(
                                R.string.re_pair_reason
                            ).setNegativeButton(R.string.cancel, null)
                            .setPositiveButton(R.string.continue_action) { _, _ -> begin() }.show()
                    } else {
                        begin()
                    }
                }

                1 -> {
                    val action = {
                        viewModel.selectDevice(device.id)
                        connection.repository.connect(device)
                    }
                    if (connection.repository.canUseRelay(
                            device
                        )
                    ) {
                        action()
                    } else {
                        withPermission(action)
                    }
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

                9 -> MaterialAlertDialogBuilder(requireContext()).setTitle(R.string.connection_mode)
                    .setSingleChoiceItems(
                        arrayOf(
                            getString(R.string.mode_auto),
                            getString(R.string.mode_direct),
                            getString(R.string.mode_relay)
                        ),
                        device.connectionMode.ordinal
                    ) {
                            dialog,
                            index
                        ->
                        management.mode(
                            device,
                            ConnectionMode.entries[index]
                        )
                        dialog.dismiss()
                    }.setNegativeButton(R.string.cancel, null).show()

                6 -> endpoints(device)

                7 -> {
                    viewModel.selectDevice(device.id)
                    findNavController().navigate(R.id.dashboard)
                }

                8 -> ScannerDialog.forProfile(device.id).show(parentFragmentManager, "scanner")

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
    private fun endpoints(device: Device) {
        val all = device.endpoints.sortedBy { it.priority }
        val rows = all.map {
            getString(
                R.string.endpoint_verified,
                it.label,
                it.host,
                it.port,
                getString(if (it.verified) R.string.verified else R.string.unverified)
            )
        } +
            getString(R.string.add_endpoint)
        val relayRows = device.relays.sortedBy { it.priority }
        val choices =
            rows + relayRows.map {
                getString(R.string.relay_review, it.url, it.route, it.tlsEndpoint)
            } +
                getString(R.string.add_relay_qr)
        MaterialAlertDialogBuilder(
            requireContext()
        ).setTitle(R.string.endpoints).setItems(choices.toTypedArray()) {
                _,
                index
            ->
            if (index == choices.lastIndex) {
                ScannerDialog.forProfile(device.id).show(parentFragmentManager, "scanner")
            } else if (index > all.size) {
                val relay = relayRows[index - all.size - 1]
                MaterialAlertDialogBuilder(
                    requireContext()
                ).setTitle(R.string.endpoint_remove).setMessage(relay.url)
                    .setNegativeButton(
                        R.string.cancel,
                        null
                    ).setPositiveButton(R.string.endpoint_remove) {
                            _,
                            _
                        ->
                        management.removeRelay(device, relay.id)
                    }.show()
            } else if (index ==
                all.size
            ) {
                withPermission {
                    EndpointDialog.create(device.id).show(parentFragmentManager, "endpoint")
                }
            } else {
                val endpoint = all[index]
                val choices = if (endpoint.verified) {
                    arrayOf(
                        getString(R.string.endpoint_preferred),
                        getString(R.string.endpoint_remove)
                    )
                } else {
                    arrayOf(getString(R.string.pair_device))
                }
                MaterialAlertDialogBuilder(
                    requireContext()
                ).setTitle(rows[index]).setItems(choices) {
                        _,
                        action
                    ->
                    when {
                        !endpoint.verified -> withPermission {
                            connection.begin(device)
                            PairingDialog().show(parentFragmentManager, "pairing")
                        }

                        action == 0 -> management.prefer(device, endpoint.id)

                        endpoint.host == device.host &&
                            endpoint.port == device.port -> MaterialAlertDialogBuilder(
                            requireContext()
                        ).setMessage(
                            R.string.endpoint_primary
                        ).setPositiveButton(android.R.string.ok, null).show()

                        else -> management.remove(device, endpoint.id)
                    }
                }.show()
            }
        }.setNegativeButton(R.string.cancel, null).show()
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
        parentFragmentManager.setFragmentResultListener("manual-device", viewLifecycleOwner) {
                _,
                _
            ->
            EditorDialog.create("device").show(parentFragmentManager, "editor")
        }
        parentFragmentManager.setFragmentResultListener("enrolled-device", viewLifecycleOwner) {
                _,
                _
            ->
            findNavController().navigate(R.id.dashboard)
        }
        b.addDevice.setOnClickListener {
            MaterialAlertDialogBuilder(requireContext()).setTitle(R.string.add_device)
                .setItems(
                    arrayOf(getString(R.string.scan_qr), getString(R.string.configure_manually))
                ) {
                        _,
                        choice
                    ->
                    if (choice == 0) {
                        ScannerDialog().show(parentFragmentManager, "scanner")
                    } else {
                        EditorDialog.create("device").show(parentFragmentManager, "editor")
                    }
                }.setNegativeButton(R.string.cancel, null).show()
        }
        b.retry.setOnClickListener { viewModel.retry() }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    management.error.collect { error ->
                        if (error !=
                            null
                        ) {
                            b.screenDescription.setText(error)
                        }
                    }
                }
                combine(viewModel.state, connection.repository.state) { a, c ->
                    a to c
                }.collect { (state, active) ->
                    b.screenDescription.text = active.activeEndpoint?.let {
                        getString(
                            R.string.status_with_endpoint,
                            getString(active.status.label()) +
                                active.connectionPath?.let { path -> " · $path" }.orEmpty(),
                            it
                        )
                    } ?: getString(active.status.label())
                    adapter.submitList(
                        state.workspace.devices.map { device ->
                            val selected = device.id == active.deviceId
                            val pairing = when (device.credentialKind) {
                                "individual" -> R.string.device_individual

                                "legacy" -> R.string.device_legacy

                                else -> if (selected &&
                                    active.status ==
                                    ConnectionStatus.UNPAIRED
                                ) {
                                    R.string.connection_unpaired
                                } else {
                                    R.string.device_pairing_unknown
                                }
                            }
                            val detail = listOfNotNull(
                                device.agentName,
                                device.relays.takeIf {
                                    it.isNotEmpty()
                                }?.joinToString { "Relay: ${it.url}" },
                                device.hardware,
                                getString(pairing),
                                getString(
                                    if (selected) {
                                        active.status.label()
                                    } else {
                                        R.string.device_not_monitored
                                    }
                                ),
                                device.lastConnected?.let {
                                    getString(
                                        R.string.last_connected,
                                        java.text.DateFormat.getDateTimeInstance().format(
                                            java.util.Date(it)
                                        )
                                    )
                                },
                                device.endpoints.takeIf {
                                    it.isNotEmpty()
                                }?.joinToString {
                                    "${it.label}: ${it.host}:${it.port} · ${it.transport}"
                                }
                                    ?: getString(R.string.record_address, device.host, device.port)
                            ).joinToString("\n")
                            RecordRow(
                                device.id,
                                device.name,
                                detail,
                                device.id == state.selection.device?.id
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
