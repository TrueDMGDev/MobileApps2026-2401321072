package com.truedmgdev.deckline

import android.content.Context
import android.content.res.Configuration
import androidx.appcompat.app.AppCompatDelegate
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.Espresso.pressBack
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.truedmgdev.deckline.domain.model.ThemeChoice
import com.truedmgdev.deckline.domain.model.UserPreferences
import com.truedmgdev.deckline.ui.ConnectionViewModel
import com.truedmgdev.deckline.ui.WorkspaceViewModel
import com.truedmgdev.deckline.ui.label
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FoundationNavigationTest {
    @Test
    fun navigationAndRecreationPreserveSelectedScreen() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            prepareDecklineWindow(scenario)
            assertScreen(scenario, R.string.dashboard, R.string.offline_status)
            onView(withId(R.id.deck)).perform(click())
            assertScreen(scenario, R.string.deck, R.string.offline_status)
            onView(withId(R.id.devices)).perform(click())
            assertScreen(scenario, R.string.devices, R.string.offline_status)
            onView(withId(R.id.settings)).perform(click())
            assertScreen(scenario, R.string.settings, R.string.appearance_settings)
            onView(withId(R.id.app_version)).check(matches(withText("Version 0.6.0 (7)")))
            scenario.recreate()
            assertScreen(scenario, R.string.settings, R.string.appearance_settings)
            pressBack()
            assertScreen(scenario, R.string.dashboard, R.string.offline_status)
        }
    }

    @Test
    fun screensRenderInLightAndDarkMode() {
        var original: UserPreferences? = null
        try {
            for (mode in listOf(
                AppCompatDelegate.MODE_NIGHT_NO,
                AppCompatDelegate.MODE_NIGHT_YES
            )) {
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    prepareDecklineWindow(scenario)
                    awaitUi {
                        scenario.onActivity {
                            val vm = ViewModelProvider(
                                it
                            )[WorkspaceViewModel::class.java]
                            org.junit.Assert.assertFalse(vm.state.value.loading)
                            if (original == null) original = vm.preferences.value
                        }
                    }
                    val theme = if (mode ==
                        AppCompatDelegate.MODE_NIGHT_YES
                    ) {
                        ThemeChoice.DARK
                    } else {
                        ThemeChoice.LIGHT
                    }
                    scenario.onActivity {
                        ViewModelProvider(
                            it
                        )[WorkspaceViewModel::class.java].appearance(
                            true,
                            theme
                        )
                    }
                    awaitUi {
                        scenario.onActivity {
                            assertEquals(
                                theme,
                                ViewModelProvider(
                                    it
                                )[WorkspaceViewModel::class.java].preferences.value.theme
                            )
                        }
                    }
                    assertScreen(scenario, R.string.dashboard, R.string.offline_status)
                    onView(withId(R.id.settings)).perform(click())
                    assertScreen(scenario, R.string.settings, R.string.appearance_settings)
                    awaitUi {
                        scenario.onActivity {
                            val expected = if (mode ==
                                AppCompatDelegate.MODE_NIGHT_YES
                            ) {
                                Configuration.UI_MODE_NIGHT_YES
                            } else {
                                Configuration.UI_MODE_NIGHT_NO
                            }
                            assertEquals(
                                expected,
                                it.resources.configuration.uiMode and
                                    Configuration.UI_MODE_NIGHT_MASK
                            )
                        }
                    }
                }
            }
        } finally {
            original?.let { prefs ->
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    prepareDecklineWindow(scenario)
                    scenario.onActivity {
                        ViewModelProvider(
                            it
                        )[WorkspaceViewModel::class.java].appearance(
                            prefs.immersive,
                            prefs.theme
                        )
                    }
                    awaitUi {
                        scenario.onActivity {
                            assertEquals(
                                prefs.theme,
                                ViewModelProvider(
                                    it
                                )[WorkspaceViewModel::class.java].preferences.value.theme
                            )
                        }
                    }
                }
            }
        }
    }

    private fun assertScreen(
        scenario: ActivityScenario<MainActivity>,
        title: Int,
        description: Int
    ) {
        onView(withId(R.id.screen_title)).check(matches(withText(title)))
        awaitUi {
            var expected = description
            if (description == R.string.offline_status) {
                scenario.onActivity {
                    expected = ViewModelProvider(it)[ConnectionViewModel::class.java]
                        .repository.state.value.status.label()
                }
                // Live headers append transport/endpoint; read the current status on each retry.
                onView(withId(R.id.screen_description)).check(
                    matches(
                        withText(
                            org.hamcrest.Matchers.startsWith(
                                ApplicationProvider.getApplicationContext<Context>().getString(
                                    expected
                                )
                            )
                        )
                    )
                )
            } else {
                onView(withId(R.id.screen_description)).check(matches(withText(expected)))
            }
        }
        onView(withId(R.id.screen_title)).check(matches(isDisplayed()))
    }
}
