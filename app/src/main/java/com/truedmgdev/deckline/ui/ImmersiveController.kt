package com.truedmgdev.deckline.ui

import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

/** Activity-scoped only. Never hides the IME or changes any global device setting. */
class ImmersiveController(private val activity: AppCompatActivity, private val root: View) {
    var enabled: Boolean = true
        set(value) {
            field = value
            ViewCompat.requestApplyInsets(root)
            apply()
        }
    init {
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            val bars = if (enabled) {
                cutout
            } else {
                insets.getInsetsIgnoringVisibility(
                    WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
                )
            }
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            view.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
            insets.let { WindowInsetsCompat.CONSUMED }
        }
    }
    fun apply() {
        if (!activity.hasWindowFocus()) return
        val controller = WindowCompat.getInsetsController(activity.window, root)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (!enabled) {
            controller.show(WindowInsetsCompat.Type.systemBars())
        } else if (ViewCompat.getRootWindowInsets(root)?.isVisible(WindowInsetsCompat.Type.ime()) !=
            true
        ) {
            controller.hide(WindowInsetsCompat.Type.systemBars())
        }
    }
}
