package com.truedmgdev.deckline

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.SystemClock
import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.NestedScrollView
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.UiController
import androidx.test.espresso.ViewAction
import androidx.test.espresso.matcher.ViewMatchers.isAssignableFrom
import androidx.test.platform.app.InstrumentationRegistry
import com.truedmgdev.deckline.ui.RecordAdapter
import com.truedmgdev.deckline.ui.widgets.WidgetAdapter
import java.io.File
import org.hamcrest.Matcher
import org.json.JSONObject

fun awaitUi(assertion: () -> Unit) {
    val until = SystemClock.uptimeMillis() + 8000
    var failure: Throwable? = null
    do {
        try {
            assertion()
            return
        } catch (
            error: AssertionError
        ) {
            failure = error
        } catch (error: androidx.test.espresso.NoMatchingViewException) {
            failure =
                error
        } catch (
            error: androidx.test.espresso.PerformException
        ) {
            failure = error
        }
        SystemClock.sleep(50)
    } while (SystemClock.uptimeMillis() <
        until
    )
    throw requireNotNull(failure)
}
fun reveal() = object : ViewAction {
    override fun getConstraints(): Matcher<View> = isAssignableFrom(View::class.java)
    override fun getDescription() = "Reveal form field without changing phone settings"
    override fun perform(ui: UiController, view: View) {
        view.requestRectangleOnScreen(Rect(0, 0, view.width, view.height), true)
        var ancestor = view.parent
        while (ancestor is View) {
            if (ancestor is NestedScrollView) {
                val bounds = Rect(0, 0, view.width, view.height)
                ancestor.offsetDescendantRectToMyCoords(view, bounds)
                ancestor.scrollTo(ancestor.scrollX, maxOf(0, bounds.top - ancestor.paddingTop - 16))
            }
            ancestor = ancestor.parent
        }
        // Let any focus-driven NestedScrollView animation finish before injecting a tap.
        ui.loopMainThreadForAtLeast(350)
        ui.loopMainThreadUntilIdle()
    }
}
fun scrollItem(name: String) = object : ViewAction {
    override fun getConstraints(): Matcher<View> = isAssignableFrom(RecyclerView::class.java)
    override fun getDescription() = "Scroll to configured item $name"
    override fun perform(ui: UiController, view: View) {
        val list = view as RecyclerView
        val index = when (val adapter = list.adapter) {
            is WidgetAdapter -> adapter.currentList.indexOfFirst { it.title == name }
            is RecordAdapter -> adapter.currentList.indexOfFirst { it.name == name }
            else -> -1
        }
        check(index >= 0)
        list.scrollToPosition(index)
        ui.loopMainThreadUntilIdle()
    }
}

/** Acknowledge only Android's app-triggered fullscreen education; never dismiss arbitrary dialogs. */
fun prepareDecklineWindow(scenario: androidx.test.core.app.ActivityScenario<MainActivity>) {
    scenario.onActivity {
        it.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }
    val instrumentation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
    val until = SystemClock.uptimeMillis() + 5000
    do {
        val root = instrumentation.uiAutomation.rootInActiveWindow
        if (root?.packageName?.toString() == "com.android.systemui" &&
            root.findAccessibilityNodeInfosByViewId(
                "com.android.systemui:id/immersive_cling_title"
            ).isNotEmpty()
        ) {
            root.findAccessibilityNodeInfosByViewId("com.android.systemui:id/ok").singleOrNull()
                ?.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)
        }
        var focused = false
        scenario.onActivity { focused = it.hasWindowFocus() }
        if (focused) return
        SystemClock.sleep(50)
    } while (SystemClock.uptimeMillis() < until)
    error("Deckline window is not focused; unlock device or resolve its system prompt")
}

fun captureDeckline(scenario: ActivityScenario<MainActivity>, name: String) {
    prepareDecklineWindow(scenario)
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    instrumentation.waitForIdleSync()
    android.os.SystemClock.sleep(1200)
    val root = instrumentation.uiAutomation.rootInActiveWindow
    check(root?.packageName?.toString() == "com.truedmgdev.deckline")
    val directory = File(instrumentation.targetContext.cacheDir, "m1-acceptance").apply {
        mkdirs()
    }
    val state = JSONObject()
    scenario.onActivity {
        val insets = ViewCompat.getRootWindowInsets(it.window.decorView)!!
        state.put("statusBarsVisible", insets.isVisible(WindowInsetsCompat.Type.statusBars()))
        state.put(
            "navigationBarsVisible",
            insets.isVisible(WindowInsetsCompat.Type.navigationBars())
        )
        state.put("imeVisible", insets.isVisible(WindowInsetsCompat.Type.ime()))
        state.put("orientation", it.resources.configuration.orientation)
        state.put("rotation", it.windowManager.defaultDisplay.rotation)
        state.put("cutouts", insets.displayCutout?.boundingRects?.joinToString())
        val rail = it.findViewById<View>(R.id.navigation)
        val location = IntArray(2)
        rail.getLocationOnScreen(location)
        state.put("navigationX", location[0])
        state.put("navigationWidth", rail.width)
        val content = it.findViewById<View>(R.id.main)
        state.put("rootPaddingLeft", content.paddingLeft)
        state.put("rootPaddingRight", content.paddingRight)
    }
    File(directory, "$name.json").writeText(state.toString(2))
    File(directory, "$name.png").outputStream().use {
        check(
            instrumentation.uiAutomation.takeScreenshot().compress(
                Bitmap.CompressFormat.PNG,
                100,
                it
            )
        )
    }
}
