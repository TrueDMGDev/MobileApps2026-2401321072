package com.truedmgdev.deckline.ui

import android.app.Dialog
import android.os.Bundle
import android.widget.ArrayAdapter
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.activityViewModels
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.truedmgdev.deckline.R
import com.truedmgdev.deckline.databinding.DialogEditorBinding
import com.truedmgdev.deckline.domain.InputField
import com.truedmgdev.deckline.domain.InputReason
import com.truedmgdev.deckline.domain.model.EditorDraft
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch

@AndroidEntryPoint
class EditorDialog : DialogFragment() {
    private val viewModel: EditorViewModel by viewModels()
    private var binding: DialogEditorBinding? = null
    private var rendering = false
    private val actions: ActionViewModel by activityViewModels()
    private val media: MediaViewModel by activityViewModels()
    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val b = DialogEditorBinding.inflate(layoutInflater)
        binding = b
        fun update(change: (EditorDraft) -> EditorDraft) {
            if (!rendering) viewModel.draft.value?.let { viewModel.update(change(it)) }
        }
        b.inputTitle.doAfterTextChanged { value -> update { it.copy(title = value.toString()) } }
        b.inputHost.doAfterTextChanged { value -> update { it.copy(host = value.toString()) } }
        b.inputPort.doAfterTextChanged { value -> update { it.copy(port = value.toString()) } }
        b.inputReference.doAfterTextChanged { value ->
            update { it.copy(reference = value.toString()) }
        }
        b.inputGpu.doAfterTextChanged { value -> update { it.copy(gpuId = value.toString()) } }
        fun choice(
            view: MaterialAutoCompleteTextView,
            array: Int,
            change: (EditorDraft, Int) -> EditorDraft
        ) {
            view.setAdapter(
                ArrayAdapter(
                    requireContext(),
                    android.R.layout.simple_dropdown_item_1line,
                    resources.getStringArray(array)
                )
            )
            view.setOnClickListener { view.showDropDown() }
            view.setOnItemClickListener { _, _, index, _ -> update { change(it, index) } }
        }
        choice(b.inputCategory, R.array.categories) { d, n -> d.copy(category = n, reference = "") }
        choice(b.inputMediaKind, R.array.media_kinds) { d, n ->
            d.copy(mediaKind = n, reference = "")
        }
        b.chooseMediaTarget.setOnClickListener {
            lifecycleScope.launch {
                val deviceId = viewModel.widgetDeviceId()
                b.chooseMediaTarget.isEnabled = false
                try {
                    media.repository.refresh()
                } finally {
                    if (binding === b) b.chooseMediaTarget.isEnabled = true
                }
                if (binding !== b) return@launch
                val state = media.repository.state.value
                val draft = viewModel.draft.value ?: return@launch
                if (state.context?.device?.id != deviceId) {
                    MaterialAlertDialogBuilder(
                        requireContext()
                    ).setMessage(R.string.actions_wrong_device)
                        .setPositiveButton(android.R.string.ok, null).show()
                    return@launch
                }
                val options = mutableListOf<Pair<String, String>>()
                if (draft.mediaKind <= 1) {
                    options += "" to getString(R.string.media_automatic)
                    options += state.media?.players.orEmpty().map { it.id to it.name }
                } else {
                    val microphone = draft.mediaKind == 4
                    options += if (microphone) {
                        "default.input" to getString(R.string.audio_default_input)
                    } else {
                        "default.output" to getString(R.string.audio_default_output)
                    }
                    options += state.audio?.targets.orEmpty().filter {
                        if (microphone) it.kind == "input" else it.kind in setOf("output", "stream")
                    }.map { it.id to it.name }
                }
                val error = if (draft.mediaKind <= 1) state.mediaError else state.audioError
                if (error != null) {
                    MaterialAlertDialogBuilder(requireContext()).setMessage(mediaLabel(error))
                        .setPositiveButton(android.R.string.ok, null).show()
                } else {
                    MaterialAlertDialogBuilder(
                        requireContext()
                    ).setTitle(R.string.media_choose_target)
                        .setItems(options.map { it.second }.toTypedArray()) { _, n ->
                            update { it.copy(reference = options[n].first) }
                        }.show()
                }
            }
        }
        choice(b.inputMetric, R.array.metrics) { d, n -> d.copy(metric = n) }
        choice(b.inputPresentation, R.array.presentations) { d, n -> d.copy(presentation = n) }
        choice(b.inputIcon, R.array.icons) { d, n -> d.copy(icon = n) }
        choice(b.inputAccent, R.array.accents) { d, n -> d.copy(accent = n) }
        choice(b.inputSize, R.array.sizes) { d, n -> d.copy(fullWidth = n == 1) }
        b.showVolume.setOnCheckedChangeListener { _, checked ->
            update { it.copy(volume = checked) }
        }
        b.chooseAction.setOnClickListener {
            lifecycleScope.launch {
                val device = viewModel.widgetDeviceId()
                b.chooseAction.isEnabled = false
                b.chooseAction.setText(R.string.actions_loading)
                try {
                    actions.repository.refresh()
                } finally {
                    if (binding === b) {
                        b.chooseAction.isEnabled = true
                        b.chooseAction.setText(R.string.choose_action)
                    }
                }
                val state = actions.repository.state.value
                if (binding == null) return@launch
                if (device == null || state.deviceId != device) {
                    MaterialAlertDialogBuilder(
                        requireContext()
                    ).setMessage(
                        R.string.actions_wrong_device
                    ).setPositiveButton(android.R.string.ok, null).show()
                } else if (state.error != null || state.catalog.isEmpty()) {
                    MaterialAlertDialogBuilder(
                        requireContext()
                    ).setMessage(
                        state.error?.let(::actionLabel) ?: R.string.actions_empty
                    ).setPositiveButton(android.R.string.ok, null).show()
                } else {
                    val options = state.catalog
                    MaterialAlertDialogBuilder(requireContext()).setTitle(R.string.choose_action)
                        .setItems(options.map { it.name }.toTypedArray()) { _, index ->
                            val selected = options[index]
                            update {
                                it.copy(
                                    reference = selected.id,
                                    title = it.title.ifBlank {
                                        selected.name
                                    }
                                )
                            }
                        }.show()
                }
            }
        }
        val kind = requireArguments().getString("kind")
        val label =
            getString(
                when (kind) {
                    "device" -> R.string.devices
                    "dashboard" -> R.string.dashboard
                    else -> R.string.add_widget
                }
            )
        observeEditor()
        return MaterialAlertDialogBuilder(
            requireContext()
        ).setTitle(getString(R.string.editor_title, label))
            .setView(
                b.root
            ).setNegativeButton(
                R.string.cancel,
                null
            ).setPositiveButton(R.string.save, null).create()
    }
    override fun onStart() {
        super.onStart()
        (dialog as? androidx.appcompat.app.AlertDialog)?.getButton(
            Dialog.BUTTON_POSITIVE
        )?.setOnClickListener {
            viewModel.save()
        }
    }
    private fun observeEditor() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.draft.collect { it?.let(::render) } }
                launch {
                    viewModel.status.collect { status ->
                        if (status.saved) {
                            dismiss()
                            return@collect
                        }
                        binding?.let { b ->
                            (dialog as? androidx.appcompat.app.AlertDialog)?.getButton(
                                Dialog.BUTTON_POSITIVE
                            )?.isEnabled =
                                !status.busy && viewModel.draft.value != null
                            val error = status.inputError
                            val field =
                                getString(
                                    when (error?.field) {
                                        InputField.HOST -> R.string.host
                                        InputField.PORT -> R.string.port
                                        InputField.REFERENCE -> R.string.action_reference
                                        else -> R.string.field_title
                                    }
                                )
                            b.error.text =
                                if (error ==
                                    null
                                ) {
                                    getString(R.string.storage_error)
                                } else {
                                    when (error.reason) {
                                        InputReason.REQUIRED -> getString(
                                            R.string.error_required,
                                            field
                                        )

                                        InputReason.TOO_LONG -> getString(
                                            R.string.error_too_long,
                                            field
                                        )

                                        InputReason.INVALID_HOST -> getString(R.string.error_host)

                                        InputReason.INVALID_PORT -> getString(R.string.error_port)

                                        InputReason.INVALID_REFERENCE -> getString(
                                            R.string.error_reference
                                        )

                                        InputReason.UNSUPPORTED -> getString(
                                            R.string.error_unsupported
                                        )
                                    }
                                }
                            b.error.isVisible = status.failure || error != null
                        }
                    }
                }
            }
        }
    }
    private fun render(d: EditorDraft) {
        val b = binding ?: return
        rendering = true
        fun text(view: android.widget.EditText, value: String) {
            if (view.text.toString() !=
                value
            ) {
                view.setText(value)
            }
        }
        text(b.inputTitle, d.title)
        text(b.inputHost, d.host)
        text(b.inputPort, d.port)
        text(b.inputReference, d.reference)
        text(b.inputGpu, d.gpuId)
        fun choice(view: MaterialAutoCompleteTextView, array: Int, index: Int) {
            view.setText(resources.getStringArray(array)[index], false)
        }
        choice(b.inputCategory, R.array.categories, d.category)
        choice(b.inputMetric, R.array.metrics, d.metric)
        choice(b.inputPresentation, R.array.presentations, d.presentation)
        choice(b.inputIcon, R.array.icons, d.icon)
        choice(b.inputAccent, R.array.accents, d.accent)
        choice(b.inputSize, R.array.sizes, if (d.fullWidth) 1 else 0)
        choice(b.inputMediaKind, R.array.media_kinds, d.mediaKind)
        val widget = d.kind == "widget"
        b.hostLayout.isVisible = d.kind == "device"
        b.portLayout.isVisible = d.kind == "device"
        b.categoryLayout.isVisible = widget
        b.sizeLayout.isVisible = widget
        b.metricLayout.isVisible = widget && d.category == 0
        b.presentationLayout.isVisible =
            widget && d.category == 0
        b.gpuLayout.isVisible = widget && d.category == 0 && d.metric in listOf(2, 3, 5)
        b.chooseAction.isVisible = widget && d.category == 1
        b.iconLayout.isVisible = widget && d.category != 0
        b.accentLayout.isVisible =
            widget && d.category != 0
        b.mediaKindLayout.isVisible = widget && d.category == 2
        b.chooseMediaTarget.isVisible = widget && d.category == 2 && d.mediaKind < 5
        b.referenceLayout.isVisible =
            widget && d.category != 0 && (d.category == 1 || d.mediaKind < 5)
        b.referenceLayout.setHint(
            if (d.category ==
                2
            ) {
                R.string.player_reference
            } else {
                R.string.action_reference
            }
        )
        b.showVolume.isVisible = widget && d.category == 2 && d.mediaKind == 0
        b.showVolume.isChecked = d.volume
        rendering = false
        (dialog as? androidx.appcompat.app.AlertDialog)?.getButton(
            Dialog.BUTTON_POSITIVE
        )?.isEnabled =
            !viewModel.status.value.busy
    }
    override fun onDestroyView() {
        binding = null
        super.onDestroyView()
    }
    companion object {
        fun create(kind: String, id: String? = null, parentId: String? = null) =
            EditorDialog().apply {
                arguments =
                    Bundle().apply {
                        putString("kind", kind)
                        putString("itemId", id)
                        putString("parentId", parentId)
                    }
            }
    }
}
