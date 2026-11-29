package com.truedmgdev.deckline.ui

import kotlin.math.abs

/** Pixel geometry only: horizontal cutout filtering and coordinate conversion belong to the view. */
internal object RailPlacement {
    data class Band(val top: Int, val bottom: Int) {
        val height: Int get() = bottom - top
    }
    data class Plan(val viewport: Band, val itemTops: List<Int>, val scrollable: Boolean)

    fun plan(
        height: Int,
        itemHeights: List<Int>,
        cutouts: List<Band>,
        clearance: Int,
        minimumTouch: Int
    ): Plan? {
        if (height <= 0 || itemHeights.isEmpty() ||
            itemHeights.any { it < minimumTouch }
        ) {
            return null
        }
        val blocked = cutouts.map {
            Band(
                (it.top - clearance).coerceIn(0, height),
                (it.bottom + clearance).coerceIn(0, height)
            )
        }.filter { it.height > 0 }.sortedBy { it.top }
        val free = mutableListOf<Band>()
        var end = 0
        for (band in blocked) {
            if (band.top > end) free += Band(end, band.top)
            end = maxOf(end, band.bottom)
        }
        if (end < height) free += Band(end, height)
        // Latest feasible positions reserve enough room for every later destination.
        val latest = IntArray(itemHeights.size)
        var limit = height
        var fits = true
        for (index in itemHeights.indices.reversed()) {
            val start = free.asReversed().firstNotNullOfOrNull { band ->
                val bottom = minOf(limit, band.bottom)
                (bottom - itemHeights[index]).takeIf { it >= band.top }
            }
            if (start == null) {
                fits = false
                break
            }
            latest[index] = start
            limit = start
        }
        if (fits) {
            val gap = (height - itemHeights.sum()).toDouble() / (itemHeights.size + 1)
            var previousBottom = 0
            var precedingHeight = 0
            val tops = itemHeights.mapIndexed { index, size ->
                val preferred = precedingHeight + gap * (index + 1)
                val start = free.mapNotNull { band ->
                    val low = maxOf(previousBottom, band.top)
                    val high = minOf(latest[index], band.bottom - size)
                    if (low <= high) preferred.toInt().coerceIn(low, high) else null
                }.minBy { abs(it - preferred) }
                precedingHeight += size
                previousBottom = start + size
                start
            }
            return Plan(Band(0, height), tops, false)
        }
        // Keep all destinations reachable by scrolling inside one unobstructed region.
        val viewport =
            free.maxByOrNull { it.height }?.takeIf { it.height >= minimumTouch } ?: return null
        var top = 0
        return Plan(viewport, itemHeights.map { size -> top.also { top += size } }, true)
    }
}
