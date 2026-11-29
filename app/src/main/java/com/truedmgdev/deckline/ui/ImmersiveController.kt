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
            val regional = enabled && landscape && exact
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
        val rail = root.findViewById<View>(R.id.navigation)
        // Cutout rectangles are window coordinates. Convert each region's screen position into this window.
        val rootScreen = IntArray(2)
        val rootWindow = IntArray(2)
        root.getLocationOnScreen(rootScreen)
        root.getLocationInWindow(rootWindow)
        fun bounds(view: View): Rect {
            val location = IntArray(2)
            view.getLocationOnScreen(location)
            val x = location[0] - rootScreen[0] + rootWindow[0]
            val y = location[1] - rootScreen[1] + rootWindow[1]
            return Rect(x, y, x + view.width, y + view.height)
        }
        val density = root.resources.displayMetrics.density
        var requiredRailWidth = (96 * density).toInt()
        for (id in intArrayOf(R.id.dashboard, R.id.deck, R.id.devices, R.id.settings)) {
            val item = rail?.findViewById<View>(id) ?: continue
            if (item.paddingLeft !=
                0
            ) {
                item.setPadding(0, item.paddingTop, item.paddingRight, item.paddingBottom)
            }
            // A menu item's large hit rectangle can intersect the camera even when its label does not.
            // Protect the actual icon and label rectangles individually, preserving unaffected labels.
            for (childId in intArrayOf(
                com.google.android.material.R.id.navigation_bar_item_icon_container,
                com.google.android.material.R.id.navigation_bar_item_large_label_view,
                com.google.android.material.R.id.navigation_bar_item_small_label_view
            )) {
                val child = item.findViewById<View>(childId) ?: continue
                if (child.visibility != View.VISIBLE) {
                    child.translationX = 0f
                    continue
                }
                val area = bounds(child).apply { offset(-child.translationX.toInt(), 0) }
                val leftCamera = rectangles.filter {
                    it.left <= bounds(rail).left &&
                        it.top < area.bottom &&
                        it.bottom > area.top
                }
                if (child.visibility == View.VISIBLE && area.height() > 0) {
                    leftCamera.maxOfOrNull { it.right + child.width + (8 * density).toInt() }?.let {
                        requiredRailWidth = maxOf(requiredRailWidth, it)
                    }
                }
                val shift = rectangles.filter { Rect.intersects(it, area) && it.left <= area.left }
                    .maxOfOrNull { it.right + (4 * density).toInt() - area.left }?.coerceAtLeast(0)
                    ?: 0
                child.translationX = shift.toFloat()
                if (shift >
                    0
                ) {
                    requiredRailWidth =
                        maxOf(requiredRailWidth, area.right + shift + (4 * density).toInt())
                }
            }
            val itemArea = bounds(item)
            val overlap =
                rectangles.filter { Rect.intersects(it, itemArea) && it.left <= itemArea.left }
                    .maxOfOrNull { it.right } ?: 0
            if (overlap >
                0
            ) {
                requiredRailWidth = maxOf(requiredRailWidth, overlap + (48 * density).toInt())
            }
        }
        if (rail?.minimumWidth != requiredRailWidth &&
            landscape
        ) {
            rail?.minimumWidth = requiredRailWidth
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
