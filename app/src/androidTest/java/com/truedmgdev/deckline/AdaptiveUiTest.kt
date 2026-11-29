package com.truedmgdev.deckline

import android.content.pm.ActivityInfo
import android.content.res.Configuration
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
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
                scenario.onActivity { activity ->
                    val root = activity.findViewById<android.view.View>(R.id.main)
                    val nav = activity.findViewById<android.view.View>(R.id.navigation)
                    val bounds = androidx.core.view.ViewCompat.getRootWindowInsets(
                        root
                    )?.displayCutout?.boundingRects.orEmpty()
                    if (bounds.isNotEmpty()) assertEquals(0, nav.left)
                }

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

    private fun assertRailContentClear(scenario: ActivityScenario<MainActivity>) {
        scenario.onActivity { activity ->
            val rail = activity.findViewById<android.view.View>(R.id.navigation)
            val cutouts = ViewCompat.getRootWindowInsets(
                rail
            )?.displayCutout?.boundingRects.orEmpty()
            val protectedIds = setOf(
                com.google.android.material.R.id.navigation_bar_item_icon_container,
                com.google.android.material.R.id.navigation_bar_item_large_label_view,
                com.google.android.material.R.id.navigation_bar_item_small_label_view
            )
            fun verify(view: android.view.View) {
                if (view.visibility != android.view.View.VISIBLE) return
                if (view.id in protectedIds) {
                    val location = IntArray(2)
                    view.getLocationInWindow(location)
                    val bounds = android.graphics.Rect(
                        location[0],
                        location[1],
                        location[0] + view.width,
                        location[1] + view.height
                    )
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
