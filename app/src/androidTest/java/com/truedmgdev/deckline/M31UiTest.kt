package com.truedmgdev.deckline

import android.view.WindowManager
import androidx.fragment.app.DialogFragment
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class M31UiTest {
    @Test fun qrScannerIsProtectedAndManualAlternativeRemainsAccessible() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            prepareDecklineWindow(scenario)
            onView(withId(R.id.devices)).perform(reveal(), click())
            onView(withId(R.id.add_device)).perform(reveal(), click())
            onView(withText(R.string.scan_qr)).perform(click())
            awaitUi {
                scenario.onActivity { activity ->
                    val host = activity.supportFragmentManager.findFragmentById(R.id.nav_host)!!
                    val scanner = host.childFragmentManager.findFragmentByTag(
                        "scanner"
                    ) as DialogFragment
                    assertTrue(
                        scanner.dialog!!.window!!.attributes.flags and
                            WindowManager.LayoutParams.FLAG_SECURE !=
                            0
                    )
                }
            }
            onView(withId(R.id.manual)).perform(reveal()).check(matches(isDisplayed()))
            onView(withId(R.id.manual)).perform(click())
            onView(withId(R.id.input_host)).perform(reveal()).check(matches(isDisplayed()))
            onView(withText(R.string.cancel)).perform(click())
        }
    }
}
