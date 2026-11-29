package com.truedmgdev.deckline.ui

import android.content.res.Configuration
import android.graphics.Rect
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.truedmgdev.deckline.R

/** Keeps the rail background flush while protecting camera-adjacent interactive regions. */
class ImmersiveController(private val activity: AppCompatActivity, private val root: View) {
    var enabled: Boolean = true
        set(value) {
            if (field !=
                value
            ) {
                field = value
                ViewCompat.requestApplyInsets(root)
            }
            apply()
        }
    private var latest: WindowInsetsCompat? = null
    private var fallbackGeometry: String? = null

    private fun geometry() = "${root.width}:${root.height}:${latest?.displayCutout?.boundingRects}"
    init {
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            latest = insets
            val landscape =
                activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            val cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            val bars = if (enabled) {
                cutout
            } else {
                insets.getInsetsIgnoringVisibility(
                    WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
                )
            }
            val exact = !insets.displayCutout?.boundingRects.isNullOrEmpty()
            val regional = enabled && landscape && exact && fallbackGeometry != geometry()
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            view.setPadding(
                if (regional) 0 else bars.left,
                bars.top,
                if (regional) 0 else bars.right,
                maxOf(bars.bottom, ime.bottom)
            )
            root.post { protectRegions() }
            WindowInsetsCompat.CONSUMED
        }
        root.viewTreeObserver.addOnGlobalLayoutListener { protectRegions() }
    }
    private fun protectRegions() {
        val insets = latest ?: return
        val landscape =
            activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val rectangles = if (enabled &&
            landscape
        ) {
            insets.displayCutout?.boundingRects.orEmpty()
        } else {
            emptyList()
        }
        if (!landscape) return
        val rail = root.findViewById<View>(R.id.navigation) as? CutoutNavigationRailView ?: return
        val regional = enabled && rectangles.isNotEmpty() && fallbackGeometry != geometry()
        rail.onSafeSpaceUnavailable = {
            if (fallbackGeometry != geometry()) {
                fallbackGeometry = geometry()
                ViewCompat.requestApplyInsets(root)
            }
        }
        rail.setDisplayCutout(if (regional) insets.displayCutout else null)
        fun bounds(view: View): Rect {
            val location = IntArray(2)
            view.getLocationInWindow(location)
            return Rect(
                location[0],
                location[1],
                location[0] + view.width,
                location[1] + view.height
            )
        }
        val content = root.findViewById<View>(R.id.nav_host) ?: return
        val area = bounds(content)
        val right =
            rectangles.filter { Rect.intersects(it, area) && it.right >= area.right }.maxOfOrNull {
                area.right -
                    it.left
            }
                ?: 0
        if (content.paddingRight != right) content.setPadding(0, 0, right, 0)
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
