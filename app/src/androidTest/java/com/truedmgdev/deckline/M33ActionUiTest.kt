package com.truedmgdev.deckline

import android.Manifest
import android.content.Context
import android.content.pm.ActivityInfo
import android.os.Build
import android.util.Base64
import androidx.room.Room
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso.onData
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.closeSoftKeyboard
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isPlatformPopup
import androidx.test.espresso.matcher.ViewMatchers.hasDescendant
import androidx.test.espresso.matcher.ViewMatchers.isDescendantOfA
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.isEnabled
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.platform.app.InstrumentationRegistry
import com.truedmgdev.deckline.data.local.DecklineDatabase
import com.truedmgdev.deckline.data.remote.AgentTransport
import com.truedmgdev.deckline.data.remote.EnrollmentExchange
import com.truedmgdev.deckline.data.remote.PairingCodec
import com.truedmgdev.deckline.data.repository.ActionRepository
import com.truedmgdev.deckline.data.repository.DeviceRegistry
import com.truedmgdev.deckline.data.repository.PreferencesRepository
import com.truedmgdev.deckline.data.repository.WorkspaceRepository
import com.truedmgdev.deckline.data.security.CredentialStore
import com.truedmgdev.deckline.domain.model.Device
import com.truedmgdev.deckline.domain.model.MetricKey
import com.truedmgdev.deckline.domain.model.MetricStyle
import com.truedmgdev.deckline.domain.model.WidgetConfig
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.hamcrest.Matchers.allOf
import org.hamcrest.Matchers.equalTo
import org.hamcrest.Matchers.not
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Explicit emulator-only acceptance against a real isolated agent and harmless marker script. */
@HumanAcceptance
class M33ActionUiTest {
    @Test fun selectPersistExecuteConfirmAndRotateActionWidgets() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("m33Fixture") == "true")
        require(Build.FINGERPRINT.contains("generic") || Build.MODEL.contains("sdk"))
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        if (Build.VERSION.SDK_INT >= 37) {
            instrumentation.uiAutomation.grantRuntimePermission(
                "com.truedmgdev.deckline",
                Manifest.permission.ACCESS_LOCAL_NETWORK
            )
        }
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.databaseBuilder(context, DecklineDatabase::class.java, "deckline.db").build()
        val credentials = CredentialStore(context)
        val workspace = com.truedmgdev.deckline.data.repository.LocalWorkspaceRepository(
            db,
            credentials
        )
        val registry = DeviceRegistry(db, credentials)
        val code = PairingCodec.parse(
            String(Base64.decode(args.getString("fixture"), Base64.DEFAULT))
        )
        val credential = EnrollmentExchange.redeem(code, "M33 Android acceptance")
        val endpoint = okhttp3.HttpUrl.Companion.run { code.endpoints.first().toHttpUrl() }
        val id = workspace.saveDevice(
            null,
            "Action UI fixture",
            endpoint.host,
            endpoint.port.toString()
        )
        val device = Device(id, "Action UI fixture", endpoint.host, endpoint.port)
        try {
            credentials.save(device, credential)
            AgentTransport(device, credential).use {
                registry.remember(device, credential, it.info())
            }
            // Exercise an authenticated secondary transport while credential AAD
            // stays bound to the original primary endpoint.
            registry.addEndpoint(device, "localhost", endpoint.port.toString(), "Fixture secondary")
            val secondary = db.workspaceDao().endpoints(id).single { it.host == "localhost" }
            registry.prefer(device, secondary.id)
            val board = workspace.saveDashboard(null, id, "Action acceptance board")
            workspace.saveWidget(
                null,
                board,
                "CPU acceptance",
                1,
                WidgetConfig.Metric(MetricKey.CPU_USAGE, MetricStyle.NUMERIC)
            )
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                prepareDecklineWindow(scenario)
                lateinit var actions: ActionRepository
                lateinit var connection:
                    com.truedmgdev.deckline.data.remote.ConnectionRepository
                scenario.onActivity { activity ->
                    val provider = androidx.lifecycle.ViewModelProvider(activity)
                    actions =
                        provider[com.truedmgdev.deckline.ui.ActionViewModel::class.java].repository
                    val connectionModel =
                        provider[com.truedmgdev.deckline.ui.ConnectionViewModel::class.java]
                    connection = connectionModel.repository
                }
                onView(withId(R.id.dashboard)).perform(reveal(), click())
                onView(withId(R.id.choose_device)).perform(reveal(), click())
                onView(
                    withText("Action UI fixture")
                ).inRoot(androidx.test.espresso.matcher.RootMatchers.isDialog()).perform(click())
                onView(withId(R.id.choose_dashboard)).perform(reveal(), click())
                onView(
                    withText("Action acceptance board")
                ).inRoot(androidx.test.espresso.matcher.RootMatchers.isDialog()).perform(click())
                awaitUi {
                    assertEquals(
                        com.truedmgdev.deckline.data.remote.ConnectionStatus.CONNECTED,
                        connection.state.value.status
                    )
                    assertTrue(!connection.state.value.stale)
                }
                val actionContext = requireNotNull(connection.actionContext())
                assertEquals("localhost", actionContext.device.host)
                assertEquals(endpoint.host, actionContext.credentialDevice.host)
                val actionTarget = actionContext.device
                try {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        AgentTransport(
                            actionTarget,
                            requireNotNull(credentials.load(actionContext.credentialDevice))
                        ).use {
                            assertTrue(it.actions().any { action -> action.id == "fixture.action" })
                        }
                    }
                } catch (e: Exception) {
                    throw AssertionError("Isolated transport: ${e.javaClass.simpleName}")
                }
                onView(withId(R.id.manage_dashboards)).perform(reveal(), click())
                onView(withText(R.string.refresh_actions)).perform(click())
                awaitUi {
                    val state = actions.state.value
                    assertEquals(id, state.deviceId)
                    assertTrue(
                        "Action discovery: ${state.error}; " +
                            "connection ${connection.state.value.status}; " +
                            "context available ${connection.actionContext() != null}",
                        state.catalog.any { it.id == "fixture.action" }
                    )
                }
                addAction(scenario, "Fixture button", "Fixture action")
                actionButton("Fixture button").perform(reveal(), click())
                awaitUi { status("Fixture button", R.string.action_completed) }
                scenario.recreate()
                awaitUi { actionButton("Fixture button").check(matches(isEnabled())) }
                scenario.onActivity {
                    it.requestedOrientation =
                        ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                }
                awaitUi {
                    onView(withText("Action acceptance board")).check(matches(isDisplayed()))
                }
                captureDeckline(scenario, "m33-action-landscape")
                addAction(scenario, "Unavailable button", "Unavailable fixture")
                actionButton(
                    "Unavailable button"
                ).perform(reveal()).check(matches(not(isEnabled())))
                status("Unavailable button", R.string.action_unavailable)
                addAction(scenario, "Confirmed button", "Confirm fixture")
                actionButton("Confirmed button").perform(reveal(), click())
                awaitUi { onView(withText(R.string.execute_action)).check(matches(isDisplayed())) }
                scenario.recreate()
                // Recreation reconnects the foreground transport. An old confirmation
                // must not authorize a POST on its replacement generation.
                awaitUi {
                    assertEquals(null, actions.state.value.prompt)
                    assertTrue(connection.actionContext() != null)
                    actionButton("Confirmed button").check(matches(isEnabled()))
                }
                onView(withId(R.id.deck)).perform(reveal(), click())
                actionButton("Confirmed button").perform(reveal(), click())
                awaitUi { onView(withText(R.string.execute_action)).check(matches(isDisplayed())) }
                onView(withText(R.string.execute_action)).perform(click())
                awaitUi { status("Confirmed button", R.string.action_completed) }
                scenario.onActivity {
                    it.requestedOrientation =
                        ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
                }
                awaitUi { actionButton("Fixture button").check(matches(isEnabled())) }
                captureDeckline(scenario, "m33-action-reverse-landscape")
                val saved = workspace.workspace.first()
                assertEquals(
                    3,
                    saved.widgets.count {
                        it.dashboardId == board &&
                            it.config is WidgetConfig.Action
                    }
                )
                assertTrue(
                    saved.widgets.any {
                        it.dashboardId == board &&
                            it.config is WidgetConfig.Metric
                    }
                )
                assertEquals(
                    "fixture.action",
                    (
                        saved.widgets.single {
                            it.title == "Fixture button"
                        }.config as WidgetConfig.Action
                        ).actionId
                )
                assertTrue(connection.state.value.sample?.cpu != null)
            }
        } finally {
            workspace.deleteDevice(id)
            db.close()
        }
    }
    private fun addAction(scenario: ActivityScenario<MainActivity>, title: String, choice: String) {
        onView(withId(R.id.add_widget)).perform(reveal(), click())
        onView(withId(R.id.input_title)).perform(reveal(), replaceText(title), closeSoftKeyboard())
        onView(withId(R.id.input_category)).perform(reveal(), click())
        onData(equalTo("Action")).inRoot(isPlatformPopup()).perform(click())
        onView(withId(R.id.choose_action)).perform(reveal(), click())
        onView(withText(choice)).perform(click())
        onView(withText(R.string.save)).check(matches(isEnabled())).perform(reveal(), click())
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        val root = InstrumentationRegistry.getInstrumentation().uiAutomation.rootInActiveWindow
        val errors = root?.findAccessibilityNodeInfosByViewId(
            "com.truedmgdev.deckline:id/error"
        ).orEmpty().filter { it.isVisibleToUser }.map { it.text.toString() }
        assertTrue("Editor validation: $errors", errors.isEmpty())
        try {
            awaitUi { onView(withId(R.id.widgets)).perform(scrollItem(title)) }
        } catch (e: Throwable) {
            var detail = ""
            scenario.onActivity { activity ->
                fun visit(manager: androidx.fragment.app.FragmentManager) {
                    manager.fragments.forEach { fragment ->
                        if (fragment is com.truedmgdev.deckline.ui.EditorDialog) {
                            val model = androidx.lifecycle.ViewModelProvider(fragment)[
                                com.truedmgdev.deckline.ui.EditorViewModel::class.java
                            ]
                            detail = "${model.status.value}; draft ${model.draft.value}"
                        }
                        visit(fragment.childFragmentManager)
                    }
                }
                visit(activity.supportFragmentManager)
            }
            throw AssertionError("Widget Save did not close editor: $detail")
        }
    }
    private fun actionButton(title: String) = onView(
        allOf(
            withId(R.id.action),
            isDescendantOfA(allOf(withId(R.id.widget_card), hasDescendant(withText(title))))
        )
    )
    private fun status(title: String, label: Int) {
        onView(withId(R.id.widgets)).perform(scrollItem(title))
        onView(
            allOf(
                withId(R.id.status),
                isDescendantOfA(allOf(withId(R.id.widget_card), hasDescendant(withText(title))))
            )
        )
            .check(matches(withText(label)))
    }
}
