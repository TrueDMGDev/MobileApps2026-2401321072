package com.truedmgdev.deckline

import com.truedmgdev.deckline.ui.RailPlacement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RailPlacementTest {
    @Test fun noCutoutUsesEvenSpacing() {
        val plan = RailPlacement.plan(400, List(4) { 80 }, emptyList(), 4, 48)!!
        assertEquals(listOf(16, 112, 208, 304), plan.itemTops)
        assertFalse(plan.scrollable)
    }

    @Test fun centeredCornerAndMultipleCutoutsKeepWholeTargetsClear() {
        for (cutouts in listOf(
            listOf(RailPlacement.Band(180, 205)),
            listOf(RailPlacement.Band(0, 50)),
            listOf(RailPlacement.Band(350, 400)),
            listOf(RailPlacement.Band(0, 20), RailPlacement.Band(200, 215)),
            listOf(RailPlacement.Band(175, 195), RailPlacement.Band(180, 200))
        )) {
            val plan = RailPlacement.plan(400, List(4) { 80 }, cutouts, 4, 48)!!
            assertFalse(plan.scrollable)
            plan.itemTops.forEachIndexed { index, top ->
                assertTrue(top >= 0 && top + 80 <= 400)
                if (index > 0) assertTrue(top >= plan.itemTops[index - 1] + 80)
                assertFalse(cutouts.any { top < it.bottom + 4 && top + 80 > it.top - 4 })
            }
        }
    }

    @Test fun limitedSpaceUsesScrollableSafeRegionWithoutShrinkingTargets() {
        val plan = RailPlacement.plan(
            240,
            List(4) {
                80
            },
            listOf(RailPlacement.Band(100, 130)),
            4,
            48
        )!!
        assertTrue(plan.scrollable)
        assertEquals(RailPlacement.Band(134, 240), plan.viewport)
        assertEquals(listOf(0, 80, 160, 240), plan.itemTops)
        assertNotNull(RailPlacement.plan(100, listOf(80, 80), emptyList(), 4, 48))
        assertNull(RailPlacement.plan(45, listOf(80), emptyList(), 4, 48))
        assertNull(RailPlacement.plan(100, listOf(80), listOf(RailPlacement.Band(0, 100)), 4, 48))
    }
}
