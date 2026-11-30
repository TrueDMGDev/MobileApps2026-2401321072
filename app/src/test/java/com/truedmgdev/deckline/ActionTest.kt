package com.truedmgdev.deckline

import com.truedmgdev.deckline.data.remote.ActionCodec
import com.truedmgdev.deckline.data.remote.ActionContext
import com.truedmgdev.deckline.data.remote.ActionExecution
import com.truedmgdev.deckline.data.remote.ActionFailure
import com.truedmgdev.deckline.data.remote.ActionGateway
import com.truedmgdev.deckline.data.remote.AgentAction
import com.truedmgdev.deckline.data.repository.ActionController
import com.truedmgdev.deckline.domain.model.Device
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ActionTest {
    private val action =
        AgentAction("fixture.action", "Fixture", "Harmless", "command", true, false, "available", 1)
    private val context =
        ActionContext(Device("profile", "PC", "127.0.0.1", 8443), 1, setOf("actions.v1"))
    private class Gateway(var catalog: List<AgentAction>) : ActionGateway {
        var posts = 0
        var confirmations = 0
        var reads = 0
        var failure: Exception? = null
        var status = "completed"
        var statusFailure: Exception? = null
        var pending = false
        var onExecute: (() -> Unit)? = null
        var lastRequest = ""
        var lastAction = ""
        override suspend fun actions(): List<AgentAction> = catalog
        override suspend fun confirmation(id: String, request: String): String {
            confirmations++
            return "fixture-confirmation"
        }
        override suspend fun execute(
            id: String,
            request: String,
            confirmation: String?
        ): ActionExecution {
            posts++
            lastAction = id
            lastRequest = request
            onExecute?.invoke()
            failure?.let { throw it }
            return ActionExecution("execution", request, id, if (pending) "accepted" else status)
        }
        override suspend fun execution(id: String): ActionExecution {
            reads++
            statusFailure?.let { throw it }
            return ActionExecution(id, lastRequest, lastAction, status)
        }
        override fun close() = Unit
    }

    @Test fun discoveryCapabilityAndOfflineFailClosed() = runTest {
        var selected: ActionContext? = null
        var opened = 0
        val gateway = Gateway(listOf(action))
        val controller = ActionController({ selected }, {
            opened++
            gateway
        })
        controller.activate(action.id)
        assertEquals("offline", controller.state.value.error)
        assertEquals(0, opened)
        selected = context.copy(capabilities = setOf("telemetry"))
        controller.refresh()
        controller.activate(action.id)
        assertEquals("unsupported", controller.state.value.error)
        assertEquals(0, gateway.posts)
        selected = context
        controller.refresh()
        assertEquals(listOf(action), controller.state.value.catalog)
        assertNull(controller.state.value.error)
        controller.offline("another-profile")
        assertTrue(controller.state.value.catalog.isEmpty())
        assertTrue(controller.state.value.feedback.isEmpty())
    }

    @Test fun successfulActionIsSentOnceAndStatusIsVerified() = runTest {
        val gateway = Gateway(listOf(action)).apply { pending = true }
        val controller = ActionController({ context }, { gateway }, { testScheduler.currentTime })
        controller.refresh()
        controller.activate(action.id)
        assertEquals(1, gateway.posts)
        assertEquals(1, gateway.reads)
        assertEquals("completed", controller.state.value.feedback[action.id]?.state)
        assertFalse(controller.state.value.busy)
    }

    @Test fun serverMetadataControlsConfirmationAndCancellation() = runTest {
        val gateway = Gateway(listOf(action.copy(confirmation = true)))
        val controller = ActionController({ context }, { gateway })
        controller.refresh()
        controller.activate(action.id)
        assertNotNull(controller.state.value.prompt)
        assertEquals(0, gateway.posts)
        controller.activate(action.id)
        assertEquals(0, gateway.posts)
        controller.cancelConfirmation()
        assertNull(controller.state.value.prompt)
        assertFalse(controller.state.value.busy)
        controller.activate(action.id)
        controller.confirm()
        assertEquals(1, gateway.confirmations)
        assertEquals(1, gateway.posts)
        controller.confirm()
        assertEquals(1, gateway.posts)
    }

    @Test fun changedProfileOrTransportInvalidatesPendingConfirmation() = runTest {
        var selected = context
        val gateway = Gateway(listOf(action.copy(confirmation = true)))
        val controller = ActionController({ selected }, { gateway })
        controller.refresh()
        controller.activate(action.id)
        selected = selected.copy(epoch = 2)
        controller.confirm()
        assertEquals(0, gateway.posts)
        assertEquals("offline", controller.state.value.feedback[action.id]?.state)
        assertFalse(controller.state.value.busy)
    }

    @Test fun ambiguousFailureIsUnknownAndNeverReplayedOnReconnect() = runTest {
        var selected = context
        val gateway = Gateway(listOf(action)).apply {
            failure =
                ActionFailure("result_unknown", true)
        }
        val controller = ActionController({ selected }, { gateway })
        controller.refresh()
        controller.activate(action.id)
        assertEquals(1, gateway.posts)
        assertEquals("unknown", controller.state.value.feedback[action.id]?.state)
        selected = selected.copy(epoch = 2)
        controller.refresh()
        assertEquals(1, gateway.posts)
        controller.activate(action.id)
        assertTrue(controller.state.value.prompt?.uncertain == true)
        assertEquals(1, gateway.posts)
        controller.cancelConfirmation()
    }

    @Test fun disconnectDuringPollingDoesNotSwitchOrResendExecution() = runTest {
        var selected: ActionContext? = context
        val gateway = Gateway(listOf(action)).apply {
            pending = true
            onExecute = { selected = null }
        }
        val controller = ActionController({ selected }, { gateway })
        controller.refresh()
        controller.activate(action.id)
        assertEquals("unknown", controller.state.value.feedback[action.id]?.state)
        assertEquals(1, gateway.posts)
        assertEquals(0, gateway.reads)
    }

    @Test fun missingDisabledUnavailableAndUnauthorizedActionsHaveClearFailures() = runTest {
        val gateway = Gateway(emptyList())
        val controller = ActionController({ context }, { gateway })
        controller.refresh()
        controller.activate(action.id)
        assertEquals("action_unavailable", controller.state.value.feedback[action.id]?.state)
        for (a in listOf(
            action.copy(enabled = false),
            action.copy(availability = "shortcut_backend_unavailable")
        )) {
            gateway.catalog = listOf(a)
            controller.activate(action.id)
            assertEquals("action_unavailable", controller.state.value.feedback[action.id]?.state)
        }
        gateway.catalog = listOf(action)
        gateway.failure = ActionFailure("action_unauthorized")
        controller.activate(action.id)
        assertEquals("action_unauthorized", controller.state.value.feedback[action.id]?.state)
        assertEquals(1, gateway.posts)
    }

    @Test fun rapidActivationWhileRunningCannotCreateAnotherRequest() = runTest {
        val gateway = Gateway(listOf(action)).apply {
            pending = true
            status = "running"
        }
        val controller = ActionController({ context }, { gateway }, { testScheduler.currentTime })
        controller.refresh()
        val first = async { controller.activate(action.id) }
        runCurrent()
        controller.activate(action.id)
        assertEquals(1, gateway.posts)
        gateway.status = "completed"
        advanceTimeBy(400)
        first.await()
        assertEquals(1, gateway.posts)
    }

    @Test fun executionResultMismatchIsUnknownRatherThanSuccess() = runTest {
        val gateway = object : ActionGateway {
            override suspend fun actions() = listOf(action)
            override suspend fun confirmation(id: String, request: String) = "fixture"
            override suspend fun execute(id: String, request: String, confirmation: String?) =
                ActionExecution("execution", "wrong-request", id, "completed")
            override suspend fun execution(id: String) = error("not called")
            override fun close() = Unit
        }
        val controller = ActionController({ context }, { gateway })
        controller.refresh()
        controller.activate(action.id)
        assertEquals("unknown", controller.state.value.feedback[action.id]?.state)
    }

    @Test fun failureReadingAnAcceptedExecutionIsAlwaysUnknown() = runTest {
        val gateway = Gateway(listOf(action)).apply {
            pending = true
            statusFailure = ActionFailure("action_unavailable")
        }
        val controller = ActionController({ context }, { gateway })
        controller.refresh()
        controller.activate(action.id)
        assertEquals(1, gateway.posts)
        assertEquals(1, gateway.reads)
        assertEquals("unknown", controller.state.value.feedback[action.id]?.state)
    }

    @Test fun discoveryFailureAndOfflineConfirmationDoNotLeaveActivationStuck() = runTest {
        val broken = object : ActionGateway {
            override suspend fun actions(): List<AgentAction> =
                throw ActionFailure("action_unauthorized")
            override suspend fun confirmation(id: String, request: String) = error("not called")
            override suspend fun execute(id: String, request: String, confirmation: String?) =
                error("not called")
            override suspend fun execution(id: String) = error("not called")
            override fun close() = Unit
        }
        val rejected = ActionController({ context }, { broken })
        rejected.refresh()
        assertEquals("action_unauthorized", rejected.state.value.error)
        assertFalse(rejected.state.value.loading)
        val gateway = Gateway(listOf(action.copy(confirmation = true)))
        val controller = ActionController({ context }, { gateway })
        controller.refresh()
        controller.activate(action.id)
        controller.offline(context.device.id)
        assertFalse(controller.state.value.busy)
        assertNull(controller.state.value.prompt)
        controller.refresh()
        controller.activate(action.id)
        controller.confirm()
        assertEquals(1, gateway.posts)
    }

    @Test fun canceledStatusPollingRetainsUnknownOutcomeWithoutRetry() = runTest {
        val gateway = Gateway(listOf(action)).apply {
            pending = true
            status = "running"
        }
        val controller = ActionController({ context }, { gateway }, { testScheduler.currentTime })
        controller.refresh()
        val operation = async { controller.activate(action.id) }
        runCurrent()
        operation.cancel()
        runCurrent()
        assertEquals(1, gateway.posts)
        assertEquals("unknown", controller.state.value.feedback[action.id]?.state)
        assertFalse(controller.state.value.busy)
    }

    @Test fun publicCodecAcceptsMetadataAndRejectsOversizeDuplicateAndInvalidResults() {
        val item =
            """{"id":"fixture.action","name":"Fixture","description":"","type":"command","enabled":true,"confirmation":false,"availability":"available","timeoutSeconds":1}"""
        assertEquals("fixture.action", ActionCodec.actions("{\"actions\":[$item]}").single().id)
        for (bad in listOf(
            "{}",
            "{\"actions\":[$item,$item]}",
            "{\"actions\":[${item.replace("\"enabled\":true", "\"enabled\":1")}]}",
            "x".repeat(65537)
        )) {
            assertThrows(ActionFailure::class.java) { ActionCodec.actions(bad) }
        }
        assertEquals("action_unauthorized", ActionCodec.error("{}", 403))
        assertEquals("result_unknown", ActionCodec.error("{}", 500))
        assertEquals(
            "action_busy",
            ActionCodec.error("{\"error\":{\"code\":\"action_busy\"}}", 429)
        )
        assertThrows(ActionFailure::class.java) { ActionCodec.confirmation("{\"token\":\"bad\"}") }
        assertEquals("a".repeat(43), ActionCodec.confirmation("{\"token\":\"${"a".repeat(43)}\"}"))
        assertThrows(ActionFailure::class.java) {
            ActionCodec.execution("{\"state\":\"fabricated\"}")
        }
    }
}
