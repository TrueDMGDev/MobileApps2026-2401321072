package com.truedmgdev.deckline.ui

import android.os.Bundle
import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.GridLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.truedmgdev.deckline.R
import com.truedmgdev.deckline.databinding.FragmentWorkspaceBinding
import com.truedmgdev.deckline.domain.model.WidgetConfig
import com.truedmgdev.deckline.ui.widgets.WidgetAdapter
import kotlinx.coroutines.launch

abstract class WorkspaceFragment(private val actionsOnly: Boolean) :
    Fragment(R.layout.fragment_workspace) {
    private val actions: ActionViewModel by activityViewModels()
    private val media: MediaViewModel by activityViewModels()
    private var actionConfirmation: androidx.appcompat.app.AlertDialog? = null
    private val connection: ConnectionViewModel by activityViewModels()
    private val viewModel: WorkspaceViewModel by activityViewModels()
    override fun onDestroyView() {
        actionConfirmation?.dismiss()
        actionConfirmation = null
        super.onDestroyView()
    }
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val b = FragmentWorkspaceBinding.bind(view)
        b.screenTitle.setText(if (actionsOnly) R.string.deck else R.string.dashboard)
        ViewCompat.setAccessibilityHeading(b.screenTitle, true)
        val adapter = WidgetAdapter { widget, action ->
            when (action) {
                RecordAction.SELECT -> (widget.config as? WidgetConfig.Action)?.let {
                    actions.activate(it.actionId)
                }

                RecordAction.EDIT -> EditorDialog.create(
                    "widget",
                    widget.id
                ).show(parentFragmentManager, "editor")

                RecordAction.DELETE -> MaterialAlertDialogBuilder(
                    requireContext()
                ).setTitle(
                    getString(R.string.delete_title, widget.title)
                ).setMessage(R.string.delete_widget_warning)
                    .setNegativeButton(R.string.cancel, null).setPositiveButton(R.string.delete) {
                            _,
                            _
                        ->
                        viewModel.deleteWidget(widget.id)
                    }.show()

                RecordAction.UP -> viewModel.moveWidget(widget.id, -1, actionsOnly)

                RecordAction.DOWN -> viewModel.moveWidget(widget.id, 1, actionsOnly)

                else -> Unit
            }
        }
        val grid = GridLayoutManager(requireContext(), 1)
        grid.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int) =
                if (adapter.currentList.getOrNull(position)?.span ==
                    2
                ) {
                    grid.spanCount
                } else {
                    1
                }
        }
        b.widgets.layoutManager = grid
        b.widgets.adapter = adapter
        b.widgets.addOnLayoutChangeListener { _, left, _, right, _, _, _, _, _ ->
            val minWidth =
                resources.getDimension(R.dimen.widget_min_width) *
                    maxOf(1f, resources.configuration.fontScale)
            val columns = ((right - left) / minWidth).toInt().coerceIn(1, 4)
            if (grid.spanCount != columns) {
                // Update outside the current measure/layout pass so wrap-content cards are
                // measured again with the new span widths after rotation.
                b.widgets.post {
                    if (grid.spanCount != columns) {
                        grid.spanCount = columns
                        b.widgets.requestLayout()
                    }
                }
            }
        }
        b.chooseDevice.setOnClickListener {
            val devices = viewModel.state.value.workspace.devices
            MaterialAlertDialogBuilder(requireContext()).setTitle(R.string.choose_device).setItems(
                devices.map {
                    it.name
                }.toTypedArray()
            ) { _, index -> viewModel.selectDevice(devices[index].id) }.show()
        }
        b.chooseDashboard.setOnClickListener {
            val state = viewModel.state.value
            val dashboards = state.workspace.dashboards.filter {
                it.deviceId ==
                    state.selection.device?.id
            }
            MaterialAlertDialogBuilder(
                requireContext()
            ).setTitle(R.string.choose_dashboard).setItems(
                dashboards.map {
                    it.name
                }.toTypedArray()
            ) { _, index -> viewModel.selectDashboard(dashboards[index].id) }.show()
        }
        b.manageDashboards.setOnClickListener {
            androidx.appcompat.widget.PopupMenu(requireContext(), b.manageDashboards).apply {
                menu.add(R.string.refresh_actions).setOnMenuItemClickListener {
                    actions.refresh()
                    true
                }
                menu.add(R.string.manage_dashboards).setOnMenuItemClickListener {
                    DashboardsDialog().show(parentFragmentManager, "dashboards")
                    true
                }
                show()
            }
        }
        b.editMode.setOnClickListener { viewModel.toggleEditing() }
        b.addWidget.setOnClickListener {
            viewModel.state.value.selection.dashboard?.id?.let {
                EditorDialog.create("widget", parentId = it).show(parentFragmentManager, "editor")
            }
        }
        b.retry.setOnClickListener { viewModel.retry() }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    adapter.mediaScope = viewLifecycleOwner.lifecycleScope
                    adapter.artwork = { context, player, id -> media.artwork(context, player, id) }
                    adapter.mediaControl =
                        { context, domain, body -> media.control(context, domain, body) }
                    media.repository.state.collect { adapter.media = it }
                }
                launch {
                    actions.repository.state.collect { state ->
                        adapter.actions = state
                        val prompt = state.prompt
                        if (prompt != null && actionConfirmation == null) {
                            actionConfirmation = MaterialAlertDialogBuilder(requireContext())
                                .setTitle(R.string.action_confirmation)
                                .setMessage(
                                    getString(
                                        if (prompt.uncertain) {
                                            R.string.action_unknown_confirm
                                        } else {
                                            R.string.action_confirm_message
                                        },
                                        prompt.action.name
                                    )
                                )
                                .setNegativeButton(R.string.cancel) { _, _ ->
                                    actions.repository.cancelConfirmation()
                                }
                                .setPositiveButton(R.string.execute_action) { _, _ ->
                                    actions.confirm()
                                }
                                .create().apply {
                                    setOnCancelListener { actions.repository.cancelConfirmation() }
                                    setOnDismissListener { actionConfirmation = null }
                                    show()
                                }
                        } else if (prompt == null) {
                            actionConfirmation?.dismiss()
                            actionConfirmation = null
                        }
                    }
                }
                launch {
                    connection.repository.state.collect { state ->
                        adapter.telemetry = state
                        b.screenDescription.text =
                            if (state.stale && state.sample != null) {
                                getString(R.string.telemetry_stale)
                            } else {
                                (
                                    state.transport?.let {
                                        it +
                                            state.connectionPath?.let { path ->
                                                " · $path"
                                            }.orEmpty()
                                    }
                                    )?.let {
                                    getString(
                                        R.string.connection_summary,
                                        getString(state.status.label()),
                                        it
                                    )
                                }
                                    ?: getString(state.status.label())
                            }
                    }
                }
                viewModel.state.collect { state ->
                    val items = state.workspace.widgets.filter {
                        it.dashboardId ==
                            state.selection.dashboard?.id &&
                            (
                                !actionsOnly || it.config is WidgetConfig.Action ||
                                    it.config is WidgetConfig.Media
                                )
                    }
                    adapter.editing = state.editing
                    adapter.submitList(items)
                    b.chooseDevice.text =
                        state.selection.device?.name ?: getString(R.string.choose_device)
                    b.chooseDashboard.text =
                        state.selection.dashboard?.name ?: getString(R.string.choose_dashboard)
                    b.chooseDevice.isEnabled = state.workspace.devices.isNotEmpty() && !state.busy
                    b.chooseDashboard.isEnabled = state.selection.dashboard != null && !state.busy
                    b.manageDashboards.isEnabled = state.selection.device != null && !state.busy
                    b.editMode.isEnabled = state.selection.dashboard != null && !state.busy
                    b.addWidget.isEnabled = state.selection.dashboard != null && !state.busy
                    b.editMode.setText(if (state.editing) R.string.done else R.string.edit_layout)
                    b.empty.isVisible = state.loading || state.error || items.isEmpty()
                    b.empty.setText(
                        when {
                            state.error -> R.string.storage_error
                            state.loading -> R.string.loading
                            state.selection.device == null -> R.string.no_device_workspace
                            state.selection.dashboard == null -> R.string.no_dashboards
                            actionsOnly -> R.string.no_actions
                            else -> R.string.no_widgets
                        }
                    )
                    b.retry.isVisible = state.error
                }
            }
        }
    }
}
