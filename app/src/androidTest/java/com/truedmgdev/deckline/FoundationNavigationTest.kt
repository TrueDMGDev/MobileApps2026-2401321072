package com.truedmgdev.deckline

import android.content.res.Configuration
import androidx.appcompat.app.AppCompatDelegate
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.Espresso.pressBack
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FoundationNavigationTest {
    @Test
    fun navigationAndRecreationPreserveSelectedScreen() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            assertScreen(R.string.dashboard, R.string.dashboard_description)
            onView(withId(R.id.deck)).perform(click())
            assertScreen(R.string.deck, R.string.deck_description)
            onView(withId(R.id.devices)).perform(click())
            assertScreen(R.string.devices, R.string.devices_description)
            onView(withId(R.id.settings)).perform(click())
            assertScreen(R.string.settings, R.string.settings_description)
            onView(withId(R.id.app_version)).check(matches(withText("Version 0.1.0 (1)")))
            scenario.recreate()
            assertScreen(R.string.settings, R.string.settings_description)
            pressBack()
            assertScreen(R.string.dashboard, R.string.dashboard_description)
        }
    }

    @Test
    fun screensRenderInLightAndDarkMode() {
        for (mode in listOf(
            AppCompatDelegate.MODE_NIGHT_NO,
            AppCompatDelegate.MODE_NIGHT_YES
        )) {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { it.delegate.localNightMode = mode }
                assertScreen(R.string.dashboard, R.string.dashboard_description)
                onView(withId(R.id.settings)).perform(click())
                assertScreen(R.string.settings, R.string.settings_description)
                scenario.onActivity {
                    val expected = if (mode == AppCompatDelegate.MODE_NIGHT_YES) {
                        Configuration.UI_MODE_NIGHT_YES
                    } else {
                        Configuration.UI_MODE_NIGHT_NO
                    }
                    assertEquals(
                        expected,
                        it.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
                    )
                }
            }
        }
    }

    private fun assertScreen(title: Int, description: Int) {
        onView(withId(R.id.screen_title)).check(matches(withText(title)))
        onView(withId(R.id.screen_description)).check(matches(withText(description)))
        onView(withId(R.id.screen_title)).check(matches(isDisplayed()))
    }
}
