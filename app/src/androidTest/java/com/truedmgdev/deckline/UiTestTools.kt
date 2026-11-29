package com.truedmgdev.deckline

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.SystemClock
import android.view.View
import android.view.WindowManager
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
    prepareDecklineWindow(scenario)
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
        val targets = org.json.JSONArray()
        for (id in intArrayOf(R.id.dashboard, R.id.deck, R.id.devices, R.id.settings)) {
            val item = rail.findViewById<View>(id) ?: continue
            val itemPosition = IntArray(2).also { item.getLocationInWindow(it) }
            val icon = item.findViewById<View>(
                com.google.android.material.R.id.navigation_bar_item_icon_view
            )
            val iconPosition = IntArray(2).also { icon?.getLocationInWindow(it) }
            targets.put(
                JSONObject().apply {
                    put("id", item.resources.getResourceEntryName(id))
                    put(
                        "bounds",
                        Rect(
                            itemPosition[0],
                            itemPosition[1],
                            itemPosition[0] + item.width,
                            itemPosition[1] + item.height
                        ).toShortString()
                    )
                    put("iconCenterX", iconPosition[0] + (icon?.width ?: 0) / 2f)
                    put("iconTranslationX", icon?.translationX)
                }
            )
        }
        state.put("navigationTargets", targets)
        val content = it.findViewById<View>(R.id.main)
        state.put("rootPaddingLeft", content.paddingLeft)
        state.put("rootPaddingRight", content.paddingRight)
    }
    File(directory, "$name.json").writeText(state.toString(2))
    val hierarchy = org.json.JSONArray()
    fun record(node: android.view.accessibility.AccessibilityNodeInfo) {
        if (node.packageName?.toString() != "com.truedmgdev.deckline") return
        val bounds = Rect().also { node.getBoundsInScreen(it) }
        hierarchy.put(
            JSONObject().apply {
                put("id", node.viewIdResourceName)
                put("text", node.text?.toString())
                put("description", node.contentDescription?.toString())
                put("bounds", bounds.toShortString())
            }
        )
        for (index in 0 until node.childCount) node.getChild(index)?.let(::record)
    }
    record(requireNotNull(root))
    File(directory, "$name-hierarchy.json").writeText(hierarchy.toString(2))
    // Copy this application's rendered window only. A foreground-package check alone
    // cannot exclude a transient notification drawn by a separate system window.
    lateinit var screenshot: Bitmap
    val copied = java.util.concurrent.CountDownLatch(1)
    var copyResult = android.view.PixelCopy.SUCCESS
    scenario.onActivity { activity ->
        val decor = activity.window.decorView
        check(
            activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE ==
                0
        )
        screenshot = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            android.view.PixelCopy.request(
                activity.window,
                screenshot,
                { result ->
                    copyResult = result
                    copied.countDown()
                },
                android.os.Handler(android.os.Looper.getMainLooper())
            )
        } else {
            decor.draw(android.graphics.Canvas(screenshot))
            copied.countDown()
        }
    }
    check(copied.await(5, java.util.concurrent.TimeUnit.SECONDS))
    check(copyResult == android.view.PixelCopy.SUCCESS)
    File(directory, "$name.png").outputStream().use {
        check(
            screenshot.compress(
                Bitmap.CompressFormat.PNG,
                100,
                it
            )
        )
    }
    // Check actual drawn contrast; a hierarchy alone does not prove an icon rendered.
    scenario.onActivity { activity ->
        val rail =
            activity.findViewById<View>(
                R.id.navigation
            ) as? com.truedmgdev.deckline.ui.CutoutNavigationRailView
                ?: return@onActivity
        for (id in intArrayOf(R.id.dashboard, R.id.deck, R.id.devices, R.id.settings)) {
            val item = rail.findViewById<View>(id) ?: continue
            val icon = item.findViewById<View>(
                com.google.android.material.R.id.navigation_bar_item_icon_view
            )
            val area = Rect()
            val full =
                icon.getGlobalVisibleRect(area) && area.width() == icon.width &&
                    area.height() == icon.height
            if (rail.isNavigationScrollable && !full) continue
            org.junit.Assert.assertTrue(
                "Navigation icon clipped: ${item.resources.getResourceEntryName(id)} ($area)",
                full
            )
            val background = screenshot.getPixel(area.left, area.top)
            var drawn = false
            for (y in area.top until area.bottom) {
                for (x in area.left until area.right) {
                    val actual = screenshot.getPixel(x, y)
                    val contrast =
                        kotlin.math.abs(
                            android.graphics.Color.red(actual) -
                                android.graphics.Color.red(background)
                        ) +
                            kotlin.math.abs(
                                android.graphics.Color.green(actual) -
                                    android.graphics.Color.green(background)
                            ) +
                            kotlin.math.abs(
                                android.graphics.Color.blue(actual) -
                                    android.graphics.Color.blue(background)
                            )
                    if (contrast > 150) drawn = true
                }
            }
            org.junit.Assert.assertTrue(
                "Navigation icon not drawn: ${item.resources.getResourceEntryName(id)}",
                drawn
            )
        }
    }
}
