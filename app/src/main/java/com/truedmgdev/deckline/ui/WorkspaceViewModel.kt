package com.truedmgdev.deckline.ui

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.truedmgdev.deckline.data.repository.PreferencesRepository
import com.truedmgdev.deckline.data.repository.WorkspaceRepository
import com.truedmgdev.deckline.domain.model.Selection
import com.truedmgdev.deckline.domain.model.ThemeChoice
import com.truedmgdev.deckline.domain.model.UserPreferences
import com.truedmgdev.deckline.domain.model.Workspace
import com.truedmgdev.deckline.domain.model.resolveSelection
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class WorkspaceState(
    val workspace: Workspace = Workspace(),
    val preferences: UserPreferences = UserPreferences(),
    val selection: Selection = Selection(null, null),
    val editing: Boolean = false,
    val loading: Boolean = true,
    val error: Boolean = false,
    val busy: Boolean = false
)

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class WorkspaceViewModel @Inject constructor(
    private val repository: WorkspaceRepository,
    private val preferencesRepository: PreferencesRepository,
    private val savedState: SavedStateHandle
) : ViewModel() {
    private val mutex = Mutex()
    private val failure = MutableStateFlow(false)
    private val busy = MutableStateFlow(false)
    private val reload = MutableStateFlow(0)
    val preferences = reload.flatMapLatest {
        preferencesRepository.preferences.catch {
            failure.value =
                true
        }
    }
        .stateIn(viewModelScope, SharingStarted.Eagerly, UserPreferences())
    private val editing = savedState.getStateFlow("editing", false)
    private val snapshots = reload.flatMapLatest {
        repository.workspace.map { it to false }.catch { emit(Workspace() to true) }
    }
    val state = combine(snapshots, preferences, editing, failure, busy) {
            snapshot,
            prefs,
            edit,
            error,
            working
        ->
        WorkspaceState(
            snapshot.first,
            prefs,
            resolveSelection(snapshot.first, prefs),
            edit,
            false,
            error || snapshot.second,
            working
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), WorkspaceState())

    fun retry() {
        failure.value = false
        reload.value++
    }
    fun toggleEditing() {
        savedState["editing"] = !editing.value
    }
    fun selectDevice(id: String) = operate {
        require(repository.workspace.first().devices.any { it.id == id })
        preferencesRepository.select(id, null)
    }
    fun selectDashboard(id: String) = operate {
        val item = repository.workspace.first().dashboards.first { it.id == id }
        preferencesRepository.select(item.deviceId, id)
    }
    fun appearance(immersive: Boolean, theme: ThemeChoice) =
        operate { preferencesRepository.appearance(immersive, theme) }
    fun deleteDevice(id: String) = operate {
        repository.deleteDevice(id)
        repairSelection()
    }
    fun deleteDashboard(id: String) = operate {
        repository.deleteDashboard(id)
        repairSelection()
    }
    fun deleteWidget(id: String) = operate { repository.deleteWidget(id) }
    fun moveDashboard(id: String, delta: Int) = operate { repository.moveDashboard(id, delta) }
    fun moveWidget(id: String, delta: Int, actionsOnly: Boolean = false) =
        operate { repository.moveWidget(id, delta, actionsOnly) }
    private suspend fun repairSelection() {
        val selection =
            resolveSelection(
                repository.workspace.first(),
                preferencesRepository.preferences.first()
            )
        preferencesRepository.select(selection.device?.id, selection.dashboard?.id)
    }
    private fun operate(block: suspend () -> Unit) = viewModelScope.launch {
        mutex.withLock {
            busy.value = true
            failure.value = false
            try {
                block()
            } catch (
                cancelled: CancellationException
            ) {
                throw cancelled
            } catch (
                _: Exception
            ) {
                failure.value = true
            } finally {
                busy.value = false
            }
        }
    }
}
