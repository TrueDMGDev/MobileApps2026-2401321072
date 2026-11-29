package com.truedmgdev.deckline

import android.content.Context
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.view.View
import androidx.core.widget.NestedScrollView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.room.Room
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso.onData
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.closeSoftKeyboard
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.RootMatchers.isPlatformPopup
import androidx.test.espresso.matcher.ViewMatchers.hasDescendant
import androidx.test.espresso.matcher.ViewMatchers.isDescendantOfA
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.truedmgdev.deckline.data.local.DecklineDatabase
import com.truedmgdev.deckline.data.repository.LocalWorkspaceRepository
import com.truedmgdev.deckline.domain.model.WidgetConfig
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.hamcrest.Matchers.allOf
import org.hamcrest.Matchers.equalTo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WorkspaceScenarioTest {
    @Test fun completeOfflineWorkspaceScenario() {
        val suffix = System.currentTimeMillis().toString().takeLast(6)
        val device = "UITest PC $suffix"
        val dashboard = "UITest Board $suffix"
        val first = "CPU $suffix"
        val renamed = "CPU edited $suffix"
        val second = "CPU gauge $suffix"
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.databaseBuilder(context, DecklineDatabase::class.java, "deckline.db").build()
        val repository = LocalWorkspaceRepository(db)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                prepareDecklineWindow(scenario)
                onView(withId(R.id.devices)).perform(reveal(), click())
                onView(withId(R.id.add_device)).perform(reveal(), click())
                onView(withText(R.string.configure_manually)).perform(click())
                input(R.id.input_title, device)
                input(R.id.input_host, "localhost")
                input(R.id.input_port, "8765")
                save()
                awaitUi { onView(withText(device)).check(matches(isDisplayed())) }
                onView(withId(R.id.dashboard)).perform(reveal(), click())
                onView(withId(R.id.manage_dashboards)).perform(reveal(), click())
                onView(withText(R.string.manage_dashboards)).perform(click())
                onView(withId(R.id.add_dashboard)).perform(reveal(), click())
                input(R.id.input_title, dashboard)
                save()
                awaitUi { onView(withText(dashboard)).check(matches(isDisplayed())) }
                onView(withText(R.string.done)).perform(reveal(), click())
                awaitUi { onView(withId(R.id.add_dashboard)).check(doesNotExist()) }
                addMetric(first)
                addMetric(second, true)
                onView(withId(R.id.edit_mode)).perform(reveal(), click())
                row(first, R.id.edit).perform(reveal(), click())
                input(R.id.input_title, renamed)
                scenario.recreate()
                awaitUi {
                    scenario.onActivity {
                        val editor = it.supportFragmentManager.findFragmentById(R.id.nav_host)
                            ?.childFragmentManager?.findFragmentByTag("editor")
                            as? androidx.fragment.app.DialogFragment
                        assertTrue(editor?.dialog?.window?.decorView?.hasWindowFocus() == true)
                    }
                }
                awaitUi {
                    onView(
                        withId(R.id.input_title)
                    ).inRoot(isDialog()).check(matches(withText(renamed)))
                }
                save()
                awaitUi { onView(withId(R.id.widgets)).perform(scrollItem(renamed)) }
                onView(withId(R.id.widgets)).perform(scrollItem(second))
                row(second, R.id.up).perform(reveal(), click())
                awaitUi {
                    val saved = runBlocking { repository.workspace.first() }
                    val board = saved.dashboards.single { it.name == dashboard }
                    assertEquals(
                        listOf(second, renamed),
                        saved.widgets.filter {
                            it.dashboardId ==
                                board.id
                        }.map { it.title }
                    )
                }
                onView(withId(R.id.add_widget)).perform(reveal(), click())
                input(R.id.input_title, "Action $suffix")
                choose(R.id.input_category, "Action")
                input(R.id.input_reference, "acceptance.action")
                choose(R.id.input_icon, "Game")
                choose(R.id.input_accent, "Green")
                save()
                onView(withId(R.id.add_widget)).perform(reveal(), click())
                input(R.id.input_title, "Media $suffix")
                choose(R.id.input_category, "Media")
                choose(R.id.input_size, "Full width")
                save()
                awaitUi {
                    val widgets = runBlocking { repository.workspace.first() }.widgets
                    assertTrue(
                        widgets.any {
                            it.title == "Action $suffix" &&
                                it.config is WidgetConfig.Action
                        }
                    )
                    assertTrue(
                        widgets.any {
                            it.title == "Media $suffix" &&
                                it.config is WidgetConfig.Media &&
                                it.span == 2
                        }
                    )
                }
                onView(withId(R.id.edit_mode)).perform(reveal(), click())
                awaitUi {
                    onView(withId(R.id.edit_mode)).check(matches(withText(R.string.edit_layout)))
                }
                scenario.onActivity {
                    it.findViewById<NestedScrollView>(R.id.workspace_scroll).scrollTo(0, 0)
                }
                captureDeckline(scenario, "populated-portrait")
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
                    }
                }
                onView(withId(R.id.choose_dashboard)).check(matches(withText(dashboard)))
                awaitUi {
                    scenario.onActivity {
                        val list = it.findViewById<RecyclerView>(R.id.widgets)
                        val grid = list.layoutManager as GridLayoutManager
                        assertTrue("Landscape grid must use multiple columns", grid.spanCount >= 2)
                        val card = list.findViewHolderForAdapterPosition(0)!!.itemView
                        assertTrue(
                            "Compact card must reflow within its column",
                            card.width > 0 && card.width <= list.width / 2
                        )
                    }
                }
                scenario.onActivity {
                    it.findViewById<NestedScrollView>(R.id.workspace_scroll).scrollTo(0, 0)
                }
                captureDeckline(scenario, "populated-landscape")
                scenario.onActivity {
                    it.findViewById<NestedScrollView>(
                        R.id.workspace_scroll
                    ).fullScroll(View.FOCUS_DOWN)
                }
                captureDeckline(scenario, "populated-media")
                onView(withId(R.id.deck)).perform(click())
                awaitUi { onView(withId(R.id.widgets)).perform(scrollItem("Action $suffix")) }
                onView(
                    withId(R.id.widgets)
                ).check(matches(hasDescendant(withText("Action $suffix"))))
                onView(withText(second)).check(doesNotExist())
                captureDeckline(scenario, "populated-deck")
                onView(withId(R.id.dashboard)).perform(click())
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
                prepareDecklineWindow(scenario)
                onView(withId(R.id.edit_mode)).check(matches(withText(R.string.edit_layout)))
                onView(withId(R.id.edit_mode)).perform(reveal(), click())
                awaitUi {
                    onView(withId(R.id.edit_mode)).check(matches(withText(R.string.done)))
                }
                scenario.recreate()
                awaitUi {
                    onView(withId(R.id.choose_dashboard)).check(matches(withText(dashboard)))
                }
                onView(withId(R.id.widgets)).perform(scrollItem(renamed))
                awaitUi {
                    onView(withId(R.id.edit_mode)).check(matches(withText(R.string.done)))
                    row(renamed, R.id.delete).perform(reveal(), click())
                }
                onView(withText(R.string.delete)).perform(reveal(), click())
                awaitUi {
                    assertFalse(
                        runBlocking { repository.workspace.first() }.widgets.any {
                            it.title ==
                                renamed
                        }
                    )
                }
                onView(withId(R.id.devices)).perform(reveal(), click())
                onView(withId(R.id.items)).perform(scrollItem(device))
                onView(
                    allOf(
                        withId(R.id.delete),
                        isDescendantOfA(
                            allOf(withId(R.id.record_card), hasDescendant(withText(device)))
                        )
                    )
                ).perform(reveal(), click())
                onView(withText(R.string.delete)).perform(reveal(), click())
                awaitUi {
                    assertFalse(
                        runBlocking { repository.workspace.first() }.devices.any {
                            it.name ==
                                device
                        }
                    )
                }
            }
        } finally {
            runBlocking {
                repository.workspace.first().devices.filter {
                    it.name == device
                }.forEach { repository.deleteDevice(it.id) }
            }
            db.close()
        }
    }
    private fun addMetric(title: String, gauge: Boolean = false) {
        onView(withId(R.id.add_widget)).perform(reveal(), click())
        input(R.id.input_title, title)
        if (gauge) {
            choose(R.id.input_presentation, "Gauge")
        }
        save()
        awaitUi { onView(withId(R.id.widgets)).perform(scrollItem(title)) }
    }
    private fun choose(id: Int, value: String) {
        onView(withId(id)).inRoot(isDialog()).perform(reveal(), click())
        onData(equalTo(value)).inRoot(isPlatformPopup()).perform(click())
    }
    private fun input(id: Int, text: String) {
        onView(withId(id)).inRoot(isDialog())
            .perform(reveal(), click(), replaceText(text), closeSoftKeyboard())
    }
    private fun save() {
        onView(withText(R.string.save)).inRoot(isDialog()).perform(reveal(), click())
        awaitUi { onView(withText(R.string.save)).check(doesNotExist()) }
    }
    private fun row(title: String, id: Int) = onView(
        allOf(
            withId(id),
            isDescendantOfA(allOf(withId(R.id.widget_card), hasDescendant(withText(title))))
        )
    )
}
