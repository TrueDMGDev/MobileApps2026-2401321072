package com.truedmgdev.deckline

import android.Manifest
import android.content.Context
import android.content.pm.ActivityInfo
import android.os.Build
import android.util.Base64
import android.view.View
import androidx.room.Room
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso.onData
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.UiController
import androidx.test.espresso.ViewAction
import androidx.test.espresso.action.GeneralSwipeAction
import androidx.test.espresso.action.Press
import androidx.test.espresso.action.Swipe
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.closeSoftKeyboard
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.RootMatchers.isPlatformPopup
import androidx.test.espresso.matcher.ViewMatchers.hasDescendant
import androidx.test.espresso.matcher.ViewMatchers.isAssignableFrom
import androidx.test.espresso.matcher.ViewMatchers.isDescendantOfA
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.isEnabled
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.material.slider.Slider
import com.truedmgdev.deckline.data.local.DecklineDatabase
import com.truedmgdev.deckline.data.remote.AgentTransport
import com.truedmgdev.deckline.data.remote.EnrollmentExchange
import com.truedmgdev.deckline.data.remote.PairingCodec
import com.truedmgdev.deckline.data.repository.DeviceRegistry
import com.truedmgdev.deckline.data.repository.LocalWorkspaceRepository
import com.truedmgdev.deckline.data.security.CredentialStore
import com.truedmgdev.deckline.domain.model.Device
import com.truedmgdev.deckline.domain.model.MediaKind
import com.truedmgdev.deckline.domain.model.MetricKey
import com.truedmgdev.deckline.domain.model.MetricStyle
import com.truedmgdev.deckline.domain.model.WidgetConfig
import com.truedmgdev.deckline.ui.MediaViewModel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.hamcrest.Matcher
import org.hamcrest.Matchers.allOf
import org.hamcrest.Matchers.equalTo
import org.hamcrest.Matchers.not
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Workspace mutation and all controls are restricted to the explicit loopback fixture/emulator. */
@HumanAcceptance
class M34MediaUiTest {
    @Test fun createControlObservePersistAndRotateMediaWidgets() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("m34Fixture") == "true")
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
        val workspace = LocalWorkspaceRepository(db, credentials)
        val registry = DeviceRegistry(db, credentials)
        val code = PairingCodec.parse(
            String(Base64.decode(args.getString("fixture"), Base64.DEFAULT))
        )
        require(code.endpoints.single().startsWith("https://127.0.0.1:18874"))
        val credential = EnrollmentExchange.redeem(code, "M34 Android fixture")
        val id = workspace.saveDevice(null, "Media UI fixture", "127.0.0.1", "18874")
        val device = Device(id, "Media UI fixture", "127.0.0.1", 18874)
        try {
            credentials.save(device, credential)
            AgentTransport(device, credential).use {
                registry.remember(device, credential, it.info())
            }
            val board = workspace.saveDashboard(null, id, "Media acceptance board")
            workspace.saveWidget(
                null,
                board,
                "Preserved CPU",
                1,
                WidgetConfig.Metric(MetricKey.CPU_USAGE, MetricStyle.NUMERIC)
            )
            workspace.saveWidget(
                null,
                board,
                "Preserved action",
                1,
                WidgetConfig.Action(
                    "absent",
                    com.truedmgdev.deckline.domain.model.IconKey.TERMINAL,
                    com.truedmgdev.deckline.domain.model.Accent.LAVENDER
                )
            )
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                prepareDecklineWindow(scenario)
                // First-launch immersive education can arrive after the initial focus event.
                android.os.SystemClock.sleep(1500)
                prepareDecklineWindow(scenario)
                lateinit var model: MediaViewModel
                lateinit var connection: com.truedmgdev.deckline.data.remote.ConnectionRepository
                scenario.onActivity {
                    model =
                        androidx.lifecycle.ViewModelProvider(it)[MediaViewModel::class.java]
                    connection = androidx.lifecycle.ViewModelProvider(it)[
                        com.truedmgdev.deckline.ui.ConnectionViewModel::class.java
                    ].repository
                }
                onView(withId(R.id.dashboard)).perform(reveal(), click())
                onView(withId(R.id.choose_device)).perform(reveal(), click())
                onView(withText("Media UI fixture")).inRoot(isDialog()).perform(click())
                onView(withId(R.id.choose_dashboard)).perform(reveal(), click())
                onView(withText("Media acceptance board")).inRoot(isDialog()).perform(click())
                awaitUi {
                    assertEquals(
                        "Media: ${model.repository.state.value.mediaError}; " +
                            "connection: ${connection.state.value.status}, " +
                            "stale: ${connection.state.value.stale}",
                        "Controlled track",
                        model.repository.state.value.media?.players?.single()?.title
                    )
                    assertEquals(40.0, model.repository.state.value.audio?.targets?.first()?.volume)
                }
                addMedia("Now Playing", "Now Playing", "Controlled player", full = true)
                row("Now Playing", R.id.track_title).check(matches(withText("Controlled track")))
                row("Now Playing", R.id.next).perform(reveal(), click())
                awaitUi {
                    onView(withId(R.id.widgets)).perform(scrollItem("Now Playing"))
                    row(
                        "Now Playing",
                        R.id.track_title
                    ).check(matches(withText("Controlled track 1")))
                }
                addMedia("Playback", "Playback controls", "Follow active player")
                row("Playback", R.id.play).perform(reveal(), click())
                awaitUi {
                    assertEquals(
                        "Paused",
                        model.repository.state.value.media?.players?.single()?.playback
                    )
                }
                addMedia("Output volume", "Volume slider", "Follow default output")
                // Programmatic observed-state binding must not invoke the gateway.
                row("Output volume", R.id.audio_level).perform(setObservedLevel(62f))
                assertEquals(40.0, model.repository.state.value.audio?.targets?.first()?.volume)
                row("Output volume", R.id.audio_level).perform(reveal(), sliderDrag())
                awaitUi {
                    assertTrue(
                        (model.repository.state.value.audio?.targets?.first()?.volume ?: 40.0) > 65
                    )
                }
                assertTrue(model.repository.state.value.audio!!.targets.first().mute)
                addMedia("Output mute", "Mute button", "Follow default output")
                row("Output mute", R.id.volume).perform(reveal(), click())
                awaitUi {
                    assertEquals(false, model.repository.state.value.audio?.targets?.first()?.mute)
                }
                addMedia("Microphone", "Microphone", "Follow default input")
                row("Microphone", R.id.volume).perform(reveal(), click())
                awaitUi {
                    assertEquals(
                        false,
                        model.repository.state.value.audio?.targets?.first {
                            it.kind ==
                                "input"
                        }?.mute
                    )
                }
                addMedia("Output selector", "Output device selector")
                row("Output selector", R.id.select_audio_device).perform(reveal(), click())
                onView(withText("Controlled headset")).inRoot(isDialog()).perform(click())
                awaitUi {
                    assertEquals("output2", model.repository.state.value.audio?.defaultOutput)
                }
                addMedia("Input selector", "Input device selector")
                row("Input selector", R.id.select_audio_device).perform(reveal(), click())
                onView(withText("Controlled input")).inRoot(isDialog()).perform(click())
                scenario.recreate()
                awaitUi { assertTrue(model.repository.state.value.context != null) }
                val saved = workspace.workspace.first().widgets.filter { it.dashboardId == board }
                assertEquals(9, saved.size)
                assertEquals(
                    MediaKind.entries.toSet(),
                    saved.mapNotNull {
                        (it.config as? WidgetConfig.Media)?.mediaKind
                    }.toSet()
                )
                assertTrue(saved.any { it.config is WidgetConfig.Action })
                assertTrue(saved.any { it.config is WidgetConfig.Metric })
                for ((orientation, name) in listOf(
                    ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE to "m34-landscape",
                    ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE to "m34-reverse-landscape",
                    ActivityInfo.SCREEN_ORIENTATION_PORTRAIT to "m34-portrait"
                )) {
                    scenario.onActivity { it.requestedOrientation = orientation }
                    awaitUi {
                        onView(withId(R.id.widgets)).perform(scrollItem("Now Playing"))
                        row("Now Playing", R.id.track_title).perform(reveal())
                            .check(matches(isDisplayed()))
                    }
                    captureDeckline(scenario, name)
                }
                onView(withId(R.id.deck)).perform(reveal(), click())
                onView(withId(R.id.widgets)).perform(scrollItem("Now Playing"))
                row("Now Playing", R.id.next).perform(reveal(), click())
                awaitUi {
                    assertTrue(model.repository.state.value.media?.players?.isEmpty() == true)
                    row("Now Playing", R.id.next).check(matches(not(isEnabled())))
                }
                val restored = workspace.workspace.first().widgets.filter {
                    it.dashboardId == board
                }
                assertEquals(saved, restored)
            }
        } finally {
            workspace.deleteDevice(id)
            db.close()
        }
    }
    private fun addMedia(
        title: String,
        subtype: String,
        target: String? = null,
        full: Boolean = false
    ) {
        onView(withId(R.id.add_widget)).perform(reveal(), click())
        onView(withId(R.id.input_title)).perform(reveal(), replaceText(title), closeSoftKeyboard())
        onView(withId(R.id.input_category)).perform(reveal(), click())
        onData(equalTo("Media")).inRoot(isPlatformPopup()).perform(click())
        onView(withId(R.id.input_media_kind)).perform(reveal(), click())
        onData(equalTo(subtype)).inRoot(isPlatformPopup()).perform(click())
        if (target != null) {
            onView(withId(R.id.choose_media_target)).perform(reveal(), click())
            onView(withText(target)).inRoot(isDialog()).perform(click())
        }
        if (full) {
            onView(withId(R.id.input_size)).perform(reveal(), click())
            onData(equalTo("Full width")).inRoot(isPlatformPopup()).perform(click())
        }
        onView(withText(R.string.save)).perform(reveal(), click())
        awaitUi { onView(withId(R.id.widgets)).perform(scrollItem(title)) }
    }
    private fun row(title: String, id: Int) = onView(
        allOf(
            withId(id),
            isDescendantOfA(allOf(withId(R.id.widget_card), hasDescendant(withText(title))))
        )
    )
    private fun setObservedLevel(value: Float) = object : ViewAction {
        override fun getConstraints(): Matcher<View> = isAssignableFrom(Slider::class.java)
        override fun getDescription() = "Apply observed slider value without user input"
        override fun perform(ui: UiController, view: View) {
            (view as Slider).value = value
        }
    }
    private fun sliderDrag() = GeneralSwipeAction(Swipe.SLOW, { view ->
        val point = IntArray(2).also { view.getLocationOnScreen(it) }
        floatArrayOf(point[0] + view.width * 0.4f, point[1] + view.height / 2f)
    }, { view ->
        val point = IntArray(2).also { view.getLocationOnScreen(it) }
        floatArrayOf(point[0] + view.width * 0.8f, point[1] + view.height / 2f)
    }, Press.FINGER)
}
