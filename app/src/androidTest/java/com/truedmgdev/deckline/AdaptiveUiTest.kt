package com.truedmgdev.deckline

import android.content.pm.ActivityInfo
import android.content.res.Configuration
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.android.material.navigationrail.NavigationRailView
import com.truedmgdev.deckline.domain.model.ThemeChoice
import com.truedmgdev.deckline.domain.model.UserPreferences
import com.truedmgdev.deckline.ui.WorkspaceViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** App-local orientation/theme changes only; does not change system settings. */
@RunWith(AndroidJUnit4::class)
class AdaptiveUiTest {
    @Test
    fun adaptiveNavigationFullscreenAndAppearancePersist() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            prepareDecklineWindow(scenario)
            var original = UserPreferences()
            awaitUi {
                scenario.onActivity {
                    val vm = ViewModelProvider(it)[WorkspaceViewModel::class.java]
                    assertFalse(vm.state.value.loading)
                    original = vm.preferences.value
                }
            }
            var firstRailWidth = 0
            try {
                appearance(scenario, true, ThemeChoice.DARK)
                awaitUi {
                    scenario.onActivity {
                        val insets = ViewCompat.getRootWindowInsets(it.window.decorView)!!
                        assertFalse(insets.isVisible(WindowInsetsCompat.Type.statusBars()))
                    }
                }
                captureDeckline(scenario, "portrait-fullscreen-dark")
                onView(withId(R.id.settings)).perform(click())
                scenario.onActivity {
                    it.requestedOrientation =
                        ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                }
                awaitUi {
                    scenario.onActivity {
                        assertEquals(
                            Configuration.ORIENTATION_LANDSCAPE,
                            it.resources.configuration.orientation
                        )
                        assertTrue(
                            it.findViewById<android.view.View>(
                                R.id.navigation
                            ) is NavigationRailView
                        )
                    }
                }
                onView(withId(R.id.screen_title)).check(matches(withText(R.string.settings)))
                captureDeckline(scenario, "landscape-fullscreen-dark")
                onView(withId(R.id.dashboard)).perform(click())
                captureDeckline(scenario, "landscape-workspace")
                assertRailContentClear(scenario)
                scenario.onActivity {
                    firstRailWidth =
                        it.findViewById<android.view.View>(R.id.navigation).width
                }
                exerciseLandscapeDestinations(scenario)
                scenario.onActivity {
                    it.requestedOrientation =
                        ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
                }
                awaitUi {
                    scenario.onActivity {
                        assertEquals(
                            Configuration.ORIENTATION_LANDSCAPE,
                            it.resources.configuration.orientation
                        )
                    }
                }
                captureDeckline(scenario, "landscape-reverse-workspace")
                assertRailContentClear(scenario)
                exerciseLandscapeDestinations(scenario)
                scenario.onActivity { activity ->
                    assertEquals(
                        firstRailWidth,
                        activity.findViewById<android.view.View>(R.id.navigation).width
                    )
                    val root = activity.findViewById<android.view.View>(R.id.main)
                    val nav = activity.findViewById<android.view.View>(R.id.navigation)
                    val bounds = androidx.core.view.ViewCompat.getRootWindowInsets(
                        root
                    )?.displayCutout?.boundingRects.orEmpty()
                    if (bounds.isNotEmpty()) assertEquals(0, nav.left)
                }

                scenario.onActivity {
                    androidx.core.view.WindowCompat.getInsetsController(
                        it.window,
                        it.window.decorView
                    )
                        .show(WindowInsetsCompat.Type.systemBars())
                }
                awaitUi {
                    scenario.onActivity {
                        assertTrue(
                            ViewCompat.getRootWindowInsets(
                                it.window.decorView
                            )!!.isVisible(WindowInsetsCompat.Type.statusBars())
                        )
                    }
                }
                scenario.onActivity {
                    androidx.core.view.WindowCompat.getInsetsController(
                        it.window,
                        it.window.decorView
                    )
                        .hide(WindowInsetsCompat.Type.systemBars())
                }
                awaitUi {
                    scenario.onActivity {
                        assertFalse(
                            ViewCompat.getRootWindowInsets(
                                it.window.decorView
                            )!!.isVisible(WindowInsetsCompat.Type.statusBars())
                        )
                    }
                }
                assertRailContentClear(scenario)
                onView(withId(R.id.deck)).perform(click())
                captureDeckline(scenario, "landscape-deck")
                onView(withId(R.id.settings)).perform(click())
                onView(withId(R.id.immersive)).perform(click())
                awaitUi {
                    scenario.onActivity {
                        assertFalse(
                            ViewModelProvider(
                                it
                            )[WorkspaceViewModel::class.java].preferences.value.immersive
                        )
                        assertTrue(
                            ViewCompat.getRootWindowInsets(
                                it.window.decorView
                            )!!.isVisible(WindowInsetsCompat.Type.statusBars())
                        )
                    }
                }
                captureDeckline(scenario, "landscape-system-bars")
                scenario.recreate()
                awaitUi {
                    scenario.onActivity {
                        assertFalse(
                            ViewModelProvider(
                                it
                            )[WorkspaceViewModel::class.java].preferences.value.immersive
                        )
                    }
                }
                onView(withId(R.id.screen_title)).check(matches(withText(R.string.settings)))
                appearance(scenario, true, ThemeChoice.LIGHT)
                awaitUi {
                    scenario.onActivity {
                        assertEquals(
                            Configuration.UI_MODE_NIGHT_NO,
                            it.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
                        )
                    }
                }
                captureDeckline(scenario, "landscape-fullscreen-light")
                scenario.onActivity {
                    it.requestedOrientation =
                        ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                }
                awaitUi {
                    scenario.onActivity {
                        assertEquals(
                            Configuration.ORIENTATION_PORTRAIT,
                            it.resources.configuration.orientation
                        )
                    }
                }
                captureDeckline(scenario, "portrait-fullscreen-light")
            } finally {
                appearance(scenario, original.immersive, original.theme)
                scenario.onActivity {
                    it.requestedOrientation =
                        ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                }
            }
        }
    }

    @Test fun compactLandscapeRailKeepsDestinationsReachable() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            prepareDecklineWindow(scenario)
            var original = UserPreferences()
            awaitUi {
                scenario.onActivity {
                    val vm = ViewModelProvider(it)[WorkspaceViewModel::class.java]
                    assertFalse(vm.state.value.loading)
                    original = vm.preferences.value
                }
            }
            try {
                appearance(scenario, true, ThemeChoice.DARK)
                scenario.onActivity {
                    it.requestedOrientation =
                        ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                }
                awaitUi {
                    scenario.onActivity {
                        assertTrue(
                            it.findViewById<android.view.View>(
                                R.id.navigation
                            ) is NavigationRailView
                        )
                    }
                }
                scenario.onActivity {
                    val rail = it.findViewById<android.view.View>(R.id.navigation)
                    rail.layoutParams =
                        rail.layoutParams.apply {
                            height =
                                (240 * rail.resources.displayMetrics.density).toInt()
                        }
                }
                for ((destination, title) in listOf(
                    R.id.dashboard to R.string.dashboard,
                    R.id.deck to R.string.deck,
                    R.id.devices to R.string.devices,
                    R.id.settings to R.string.settings
                )) {
                    onView(withId(destination)).perform(scrollTo(), click())
                    onView(withId(R.id.screen_title)).check(matches(withText(title)))
                    awaitUi {
                        scenario.onActivity {
                            val item = it.findViewById<android.view.View>(destination)
                            val visible = android.graphics.Rect()
                            assertTrue(item.getGlobalVisibleRect(visible))
                            val minimum = (48 * item.resources.displayMetrics.density).toInt()
                            assertTrue(
                                "Destination $destination visible bounds $visible",
                                visible.height() >= minimum && visible.width() >= minimum
                            )
                            val location = IntArray(2).also { item.getLocationInWindow(it) }
                            val window = android.graphics.Rect(
                                location[0],
                                location[1],
                                location[0] + item.width,
                                location[1] + item.height
                            )
                            assertFalse(
                                ViewCompat.getRootWindowInsets(
                                    item
                                )?.displayCutout?.boundingRects.orEmpty().any {
                                    android.graphics.Rect.intersects(it, window)
                                }
                            )
                        }
                    }
                }
                captureDeckline(scenario, "landscape-compact-scroll")
            } finally {
                scenario.onActivity {
                    it.findViewById<android.view.View>(R.id.navigation)?.let { rail ->
                        rail.layoutParams = rail.layoutParams.apply { height = 0 }
                    }
                }
                appearance(scenario, original.immersive, original.theme)
                scenario.onActivity {
                    it.requestedOrientation =
                        ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                }
            }
        }
    }

    private fun exerciseLandscapeDestinations(scenario: ActivityScenario<MainActivity>) {
        for ((destination, title) in listOf(
            R.id.devices to R.string.devices,
            R.id.settings to R.string.settings,
            R.id.deck to R.string.deck,
            R.id.dashboard to R.string.dashboard
        )) {
            onView(withId(destination)).perform(click())
            onView(withId(R.id.screen_title)).check(matches(withText(title)))
            assertRailContentClear(scenario)
        }
    }

    private fun assertRailContentClear(scenario: ActivityScenario<MainActivity>) {
        scenario.onActivity { activity ->
            val rail = activity.findViewById<android.view.View>(R.id.navigation)
            val cutouts = ViewCompat.getRootWindowInsets(
                rail
            )?.displayCutout?.boundingRects.orEmpty()
            assertEquals(0, rail.left)
            assertEquals((96 * rail.resources.displayMetrics.density).toInt(), rail.width)
            val railPosition = IntArray(2).also { rail.getLocationInWindow(it) }
            val axis = railPosition[0] + rail.width / 2f
            val protectedIds = setOf(
                com.google.android.material.R.id.navigation_bar_item_icon_container,
                com.google.android.material.R.id.navigation_bar_item_icon_view,
                com.google.android.material.R.id.navigation_bar_item_large_label_view,
                com.google.android.material.R.id.navigation_bar_item_small_label_view
            )
            fun verify(view: android.view.View) {
                if (view.visibility != android.view.View.VISIBLE) return
                assertEquals("Individual horizontal translation", 0f, view.translationX, 0f)
                if (view.id in setOf(R.id.dashboard, R.id.deck, R.id.devices, R.id.settings)) {
                    val position = IntArray(2).also { view.getLocationInWindow(it) }
                    val target = android.graphics.Rect(
                        position[0],
                        position[1],
                        position[0] + view.width,
                        position[1] + view.height
                    )
                    assertFalse(
                        "Touch target obstructed by camera",
                        cutouts.any {
                            android.graphics.Rect.intersects(it, target)
                        }
                    )
                    val minimum = (48 * view.resources.displayMetrics.density).toInt()
                    assertTrue(view.width >= minimum && view.height >= minimum)
                }
                if (view.id in protectedIds) {
                    val location = IntArray(2)
                    view.getLocationInWindow(location)
                    val bounds = android.graphics.Rect(
                        location[0],
                        location[1],
                        location[0] + view.width,
                        location[1] + view.height
                    )
                    assertEquals("Navigation center axis", axis, location[0] + view.width / 2f, 2f)
                    assertFalse(
                        "Rail icon or label obstructed by camera",
                        cutouts.any {
                            android.graphics.Rect.intersects(it, bounds)
                        }
                    )
                    if (view is android.widget.TextView) {
                        view.layout?.let { layout ->
                            for (line in 0 until layout.lineCount) {
                                assertEquals(
                                    "Clipped navigation label",
                                    0,
                                    layout.getEllipsisCount(line)
                                )
                            }
                        }
                    }
                }
                if (view is android.view.ViewGroup) {
                    for (index in 0 until view.childCount) {
                        verify(
                            view.getChildAt(index)
                        )
                    }
                }
            }
            verify(rail)
        }
    }

    private fun appearance(
        scenario: ActivityScenario<MainActivity>,
        immersive: Boolean,
        theme: ThemeChoice
    ) {
        scenario.onActivity {
            ViewModelProvider(it)[WorkspaceViewModel::class.java].appearance(immersive, theme)
        }
        awaitUi {
            scenario.onActivity {
                val prefs = ViewModelProvider(it)[WorkspaceViewModel::class.java].preferences.value
                assertEquals(immersive, prefs.immersive)
                assertEquals(theme, prefs.theme)
            }
        }
        prepareDecklineWindow(scenario)
    }
}
