package com.truedmgdev.deckline

import androidx.lifecycle.SavedStateHandle
import com.truedmgdev.deckline.data.repository.PreferencesRepository
import com.truedmgdev.deckline.data.repository.WorkspaceRepository
import com.truedmgdev.deckline.domain.model.Dashboard
import com.truedmgdev.deckline.domain.model.Device
import com.truedmgdev.deckline.domain.model.ThemeChoice
import com.truedmgdev.deckline.domain.model.UserPreferences
import com.truedmgdev.deckline.domain.model.WidgetConfig
import com.truedmgdev.deckline.domain.model.Workspace
import com.truedmgdev.deckline.ui.EditorViewModel
import com.truedmgdev.deckline.ui.WorkspaceViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakePreferences : PreferencesRepository {
    override val preferences = MutableStateFlow(UserPreferences())
    override suspend fun appearance(immersive: Boolean, theme: ThemeChoice) {
        preferences.value =
            preferences.value.copy(immersive = immersive, theme = theme)
    }
    override suspend fun select(deviceId: String?, dashboardId: String?) {
        preferences.value =
            preferences.value.copy(deviceId = deviceId, dashboardId = dashboardId)
    }
}
private class FakeWorkspace : WorkspaceRepository {
    override val workspace =
        MutableStateFlow(
            Workspace(
                listOf(Device("a", "PC", "localhost", 8765)),
                listOf(Dashboard("x", "a", "General", 0))
            )
        )
    var fail = false
    override suspend fun saveDevice(id: String?, name: String, host: String, port: String): String {
        com.truedmgdev.deckline.domain.Validation.host(host)
        if (fail) error("storage")
        return id
            ?: "new"
    }
    override suspend fun saveDashboard(id: String?, deviceId: String, name: String) = "dashboard"
    override suspend fun saveWidget(
        id: String?,
        dashboardId: String,
        title: String,
        span: Int,
        config: WidgetConfig
    ) = "widget"
    override suspend fun deleteDevice(id: String) {
        workspace.value = Workspace()
    }
    override suspend fun deleteDashboard(id: String) {
        workspace.value =
            workspace.value.copy(dashboards = emptyList())
    }
    override suspend fun deleteWidget(id: String) {}
    override suspend fun moveDashboard(id: String, delta: Int) {
        if (fail) error("storage")
    }
    override suspend fun moveWidget(id: String, delta: Int, actionsOnly: Boolean) {}
}

@OptIn(ExperimentalCoroutinesApi::class)
class ViewModelTest {
    @After fun resetDispatcher() {
        Dispatchers.resetMain()
    }

    @Test fun workspaceLoadsSelectsAndFallsBackAfterDeletion() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val repo = FakeWorkspace()
            val prefs = FakePreferences()
            val vm = WorkspaceViewModel(repo, prefs, SavedStateHandle())
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }
            runCurrent()
            assertFalse(vm.state.value.loading)
            assertEquals("a", vm.state.value.selection.device?.id)
            vm.selectDashboard("x")
            runCurrent()
            assertEquals("x", prefs.preferences.value.dashboardId)
            vm.toggleEditing()
            runCurrent()
            assertTrue(vm.state.value.editing)
            vm.deleteDevice("a")
            runCurrent()
            assertNull(vm.state.value.selection.device)
            assertNull(prefs.preferences.value.deviceId)
            vm.appearance(false, ThemeChoice.LIGHT)
            runCurrent()
            assertFalse(vm.preferences.value.immersive)
        } finally {
            backgroundScope.cancel()
            runCurrent()
        }
    }

    @Test fun workspaceReportsWriteFailuresWithoutSuccessState() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val repo = FakeWorkspace()
            val vm = WorkspaceViewModel(repo, FakePreferences(), SavedStateHandle())
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.state.collect() }
            runCurrent()
            repo.fail = true
            vm.moveDashboard("x", 1)
            runCurrent()
            assertTrue(vm.state.value.error)
            assertFalse(vm.state.value.busy)
        } finally {
            backgroundScope.cancel()
            runCurrent()
        }
    }

    @Test fun editorPreservesDraftAndReportsValidationAndSaveResults() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val repo = FakeWorkspace()
            val prefs = FakePreferences()
            val handle = SavedStateHandle(mapOf("kind" to "device"))
            val vm = EditorViewModel(repo, prefs, handle)
            runCurrent()
            vm.update(vm.draft.value!!.copy(title = "Draft", host = "bad/address"))
            vm.save()
            runCurrent()
            assertNotNull(vm.status.value.inputError)
            assertFalse(vm.status.value.saved)
            assertEquals("Draft", EditorViewModel(repo, prefs, handle).draft.value!!.title)
            vm.update(vm.draft.value!!.copy(host = "localhost"))
            vm.save()
            runCurrent()
            assertTrue(vm.status.value.saved)
            assertEquals("new", prefs.preferences.value.deviceId)
        } finally {
            backgroundScope.cancel()
            runCurrent()
        }
    }
}
