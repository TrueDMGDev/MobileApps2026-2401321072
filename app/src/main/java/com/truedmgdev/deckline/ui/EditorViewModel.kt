package com.truedmgdev.deckline.ui

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.truedmgdev.deckline.data.repository.PreferencesRepository
import com.truedmgdev.deckline.data.repository.WorkspaceRepository
import com.truedmgdev.deckline.domain.InputException
import com.truedmgdev.deckline.domain.model.EditorDraft
import com.truedmgdev.deckline.domain.model.WidgetConfig
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

data class EditorStatus(
    val busy: Boolean = false,
    val saved: Boolean = false,
    val failure: Boolean = false,
    val inputError: InputException? = null
)

@HiltViewModel
class EditorViewModel @Inject constructor(
    private val repository: WorkspaceRepository,
    private val preferences: PreferencesRepository,
    private val handle: SavedStateHandle
) : ViewModel() {
    val draft = handle.getStateFlow<EditorDraft?>("draft", null)
    private val mutableStatus = MutableStateFlow(EditorStatus())
    val status = mutableStatus.asStateFlow()
    init {
        viewModelScope.launch {
            if (draft.value != null) return@launch
            try {
                val kind = requireNotNull(handle.get<String>("kind"))
                val id = handle.get<String>("itemId")
                var value = EditorDraft(kind, id, handle["parentId"])
                if (id != null) {
                    val data = repository.workspace.first()
                    value = when (kind) {
                        "device" -> data.devices.first {
                            it.id == id
                        }.let {
                            value.copy(title = it.name, host = it.host, port = it.port.toString())
                        }

                        "dashboard" -> data.dashboards.first {
                            it.id == id
                        }.let { value.copy(title = it.name, parentId = it.deviceId) }

                        else -> data.widgets.first { it.id == id }.let { widget ->
                            value =
                                value.copy(
                                    title = widget.title,
                                    parentId = widget.dashboardId,
                                    fullWidth =
                                        widget.span == 2
                                )
                            when (val config = widget.config) {
                                is WidgetConfig.Metric -> value.copy(
                                    metric = config.key.ordinal,
                                    presentation = config.style.ordinal,
                                    gpuId = config.gpuId.orEmpty()
                                )

                                is WidgetConfig.Action -> value.copy(
                                    category = 1,
                                    reference = config.actionId,
                                    icon = config.icon.ordinal,
                                    accent = config.accent.ordinal
                                )

                                is WidgetConfig.Media -> value.copy(
                                    category = 2,
                                    reference = (config.playerId ?: config.targetId).orEmpty(),
                                    volume = config.showVolume,
                                    mediaKind = config.mediaKind.ordinal,
                                    icon = config.icon.ordinal,
                                    accent = config.accent.ordinal
                                )

                                WidgetConfig.Unsupported -> error("Unsupported widget")
                            }
                        }
                    }
                }
                handle["draft"] = value
            } catch (
                cancelled: CancellationException
            ) {
                throw cancelled
            } catch (
                _: Exception
            ) {
                mutableStatus.value = EditorStatus(failure = true)
            }
        }
    }
    suspend fun widgetDeviceId(): String? {
        val parent = draft.value?.parentId ?: return null
        return repository.workspace.first().dashboards.firstOrNull { it.id == parent }?.deviceId
    }
    fun update(value: EditorDraft) {
        handle["draft"] = value
    }
    fun save() {
        if (mutableStatus.value.busy || mutableStatus.value.saved) return
        val value = draft.value ?: return
        mutableStatus.value = EditorStatus(busy = true)
        viewModelScope.launch {
            try {
                when (value.kind) {
                    "device" -> {
                        val id = repository.saveDevice(
                            value.id,
                            value.title,
                            value.host,
                            value.port
                        )
                        if (value.id == null) preferences.select(id, null)
                    }

                    "dashboard" -> {
                        val id = repository.saveDashboard(
                            value.id,
                            requireNotNull(value.parentId),
                            value.title
                        )
                        if (value.id == null) preferences.select(value.parentId, id)
                    }

                    else -> repository.saveWidget(
                        value.id,
                        requireNotNull(value.parentId),
                        value.title,
                        if (value.fullWidth) 2 else 1,
                        value.widgetConfig()
                    )
                }
                mutableStatus.value = EditorStatus(saved = true)
            } catch (
                cancelled: CancellationException
            ) {
                throw cancelled
            } catch (
                error: InputException
            ) {
                mutableStatus.value = EditorStatus(inputError = error)
            } catch (
                _: Exception
            ) {
                mutableStatus.value = EditorStatus(failure = true)
            }
        }
    }
}
