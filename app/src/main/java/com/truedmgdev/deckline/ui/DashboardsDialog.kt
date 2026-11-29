package com.truedmgdev.deckline.ui

import android.app.Dialog
import android.os.Bundle
import androidx.core.view.isVisible
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.truedmgdev.deckline.R
import com.truedmgdev.deckline.databinding.DialogDashboardsBinding
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch

@AndroidEntryPoint
class DashboardsDialog : DialogFragment() {
    private val viewModel: WorkspaceViewModel by activityViewModels()
    private var binding: DialogDashboardsBinding? = null
    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val b = DialogDashboardsBinding.inflate(layoutInflater)
        binding = b
        val adapter = RecordAdapter(true) { row, action ->
            when (action) {
                RecordAction.CONNECTION -> Unit

                RecordAction.SELECT -> viewModel.selectDashboard(row.id)

                RecordAction.EDIT -> EditorDialog.create(
                    "dashboard",
                    row.id
                ).show(parentFragmentManager, "editor")

                RecordAction.DELETE -> MaterialAlertDialogBuilder(
                    requireContext()
                ).setTitle(
                    getString(R.string.delete_title, row.name)
                ).setMessage(R.string.delete_dashboard_warning)
                    .setNegativeButton(R.string.cancel, null).setPositiveButton(R.string.delete) {
                            _,
                            _
                        ->
                        viewModel.deleteDashboard(row.id)
                    }.show()

                RecordAction.UP -> viewModel.moveDashboard(row.id, -1)

                RecordAction.DOWN -> viewModel.moveDashboard(row.id, 1)
            }
        }
        b.items.layoutManager = LinearLayoutManager(requireContext())
        b.items.adapter = adapter
        b.addDashboard.setOnClickListener {
            viewModel.state.value.selection.device?.id?.let {
                EditorDialog.create(
                    "dashboard",
                    parentId = it
                ).show(parentFragmentManager, "editor")
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.state.collect { state ->
                    val dashboards = state.workspace.dashboards.filter {
                        it.deviceId ==
                            state.selection.device?.id
                    }
                    adapter.submitList(
                        dashboards.mapIndexed { index, d ->
                            RecordRow(
                                d.id,
                                d.name,
                                getString(
                                    R.string.dashboard_position,
                                    index + 1
                                ),
                                d.id == state.selection.dashboard?.id,
                                index > 0,
                                index < dashboards.lastIndex
                            )
                        }
                    )
                    binding?.empty?.isVisible = dashboards.isEmpty()
                    binding?.addDashboard?.isEnabled = state.selection.device != null && !state.busy
                }
            }
        }
        return MaterialAlertDialogBuilder(
            requireContext()
        ).setTitle(
            R.string.manage_dashboards
        ).setView(b.root).setPositiveButton(R.string.done, null).create()
    }
    override fun onDestroyView() {
        binding = null
        super.onDestroyView()
    }
}
