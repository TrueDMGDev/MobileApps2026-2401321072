package com.truedmgdev.deckline.ui

import android.content.Context
import android.graphics.Rect
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView
import androidx.core.view.DisplayCutoutCompat
import com.google.android.material.navigationrail.NavigationRailView

/** Performs cutout-aware vertical placement during layout, preserving Material's horizontal alignment. */
class CutoutNavigationRailView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : NavigationRailView(context, attrs) {
    private var windowCutouts: List<Rect> = emptyList()
    internal var isNavigationScrollable = false
        private set
    var onSafeSpaceUnavailable: (() -> Unit)? = null

    fun setDisplayCutout(cutout: DisplayCutoutCompat?) {
        val bounds = cutout?.boundingRects.orEmpty().map(::Rect)
        if (bounds == windowCutouts) return
        windowCutouts = bounds
        requestLayout()
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (!placeNavigation()) post { onSafeSpaceUnavailable?.invoke() }
    }

    private fun placeNavigation(): Boolean {
        val rail = this
        if (rail.height == 0) return true
        val menu = rail.menuViewGroup
        val frame = menu.parent as? ViewGroup ?: return false
        val viewport = frame.parent as? ScrollView ?: return false
        val items = (0 until menu.childCount).map(menu::getChildAt).filter {
            it.visibility ==
                View.VISIBLE
        }
        if (items.isEmpty()) return true
        val railLocation = IntArray(2)
        rail.getLocationInWindow(railLocation)
        val top = rail.paddingTop
        val available = rail.height - top - rail.paddingBottom
        // WindowInsetsCompat's cutout is window-relative; subtract the rail's window origin,
        // then its vertical padding to express obstructions in the navigation viewport.
        val localCutouts = windowCutouts.map { windowBounds ->
            Rect(windowBounds).apply { offset(-railLocation[0], -railLocation[1]) }
        }.filter { it.left < rail.width && it.right > 0 && it.top < rail.height && it.bottom > 0 }
        val density = rail.resources.displayMetrics.density
        val plan = RailPlacement.plan(
            available,
            items.map { it.measuredHeight },
            localCutouts.map { RailPlacement.Band(it.top - top, it.bottom - top) },
            (4 * density).toInt(),
            (48 * density).toInt()
        ) ?: return false
        isNavigationScrollable = plan.scrollable
        // Layout actual hit rectangles, not icon translations. The full-width rail background stays put.
        viewport.layout(
            rail.paddingLeft,
            top + plan.viewport.top,
            rail.width - rail.paddingRight,
            top + plan.viewport.bottom
        )
        val contentHeight = if (plan.scrollable) {
            maxOf(
                plan.viewport.height,
                items.sumOf {
                    it.measuredHeight
                }
            )
        } else {
            available
        }
        frame.layout(0, 0, viewport.width, contentHeight)
        val menuLeft = (frame.width - menu.measuredWidth) / 2
        menu.layout(menuLeft, 0, menuLeft + menu.measuredWidth, contentHeight)
        items.forEachIndexed { index, item ->
            item.layout(
                item.left,
                plan.itemTops[index],
                item.right,
                plan.itemTops[index] + item.measuredHeight
            )
        }
        if (!plan.scrollable) {
            viewport.scrollTo(0, 0)
        } else {
            items.firstOrNull { it.id == selectedItemId }?.let { selected ->
                val minimum = (selected.bottom - viewport.height).coerceAtLeast(0)
                val maximum = selected.top.coerceAtLeast(minimum)
                viewport.scrollTo(0, viewport.scrollY.coerceIn(minimum, maximum))
            }
        }
        return true
    }
}
