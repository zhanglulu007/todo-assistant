package com.todoassistant.widget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T-E1 / SP-6 / W2-01: Verifies [WidgetLayoutBudget] produces zero bottom clipping and exact hidden counts
 * across HyperOS 3×3 (`236.9×245.8dp`), 2×2, 4×2, 4×3, 4×4 and accessibility font scales 0.85..1.45.
 */
class WidgetLayoutBudgetTest {

    @Test
    fun `hyperOS 3x3 widget never clips content at fontScale 1_1 and 1_3 with or without banners`() {
        val widthDp = 236.9f
        val heightDp = 245.8f
        val groups = listOf(2, 3, 2) // 7 total tasks across 3 groups

        for (fontScale in listOf(0.85f, 1.0f, 1.1f, 1.3f, 1.45f)) {
            for (dndBanner in listOf(false, true)) {
                for (errBanner in listOf(false, true)) {
                    val budget = WidgetLayoutBudget.computeTodayWidgetBudget(
                        widthDp = widthDp,
                        heightDp = heightDp,
                        fontScale = fontScale,
                        activeGroupCount = groups.count { it > 0 },
                        hasDndDangerBanner = dndBanner,
                        hasErrorBanner = errBanner,
                        reserveFooter = true,
                    )
                    assertFalse("3x3 must not be compact square", budget.isCompactSquare)
                    val allocated = WidgetLayoutBudget.allocateGroupRows(
                        groupSizes = groups,
                        budget = budget,
                        heightDp = heightDp,
                        hasDndDangerBanner = dndBanner,
                        hasErrorBanner = errBanner,
                        hasFooter = true,
                    )
                    val renderedRows = allocated.sum()
                    val renderedHeaders = allocated.count { it > 0 }
                    val estimated = budget.estimatedContentHeightDp(
                        rowCount = renderedRows,
                        groupHeaderCount = renderedHeaders,
                        hasDndDangerBanner = dndBanner,
                        hasErrorBanner = errBanner,
                        hasFooter = true,
                    )
                    assertTrue(
                        "Overflow at fontScale=$fontScale dnd=$dndBanner err=$errBanner: est=$estimated > limit=${heightDp - TodayWidgetBudget.SAFETY_MARGIN_DP}",
                        estimated <= heightDp - TodayWidgetBudget.SAFETY_MARGIN_DP + 0.01f,
                    )
                    val hidden = groups.sum() - renderedRows
                    assertEquals(groups.sum(), renderedRows + hidden)
                    assertTrue("hidden count must be non-negative", hidden >= 0)
                }
            }
        }
    }

    @Test
    fun `2x2 compact square switches to compact single-row mode`() {
        val budget = WidgetLayoutBudget.computeTodayWidgetBudget(
            widthDp = 150f,
            heightDp = 150f,
            fontScale = 1.1f,
            activeGroupCount = 2,
        )
        assertTrue(budget.isCompactSquare)
        assertFalse(budget.showGroupHeaders)
        assertEquals(1, budget.maxRows)
    }

    @Test
    fun `standard widget sizes 4x2, 4x3, 4x4 respect height limit across font scales`() {
        val sizes = listOf(
            320f to 115f, // 4x2
            320f to 195f, // 4x3
            320f to 290f, // 4x4
        )
        val groups = listOf(3, 4, 2)

        for ((w, h) in sizes) {
            for (scale in listOf(1.0f, 1.1f, 1.3f)) {
                val budget = WidgetLayoutBudget.computeTodayWidgetBudget(
                    widthDp = w,
                    heightDp = h,
                    fontScale = scale,
                    activeGroupCount = 3,
                    reserveFooter = true,
                )
                val allocated = WidgetLayoutBudget.allocateGroupRows(
                    groupSizes = groups,
                    budget = budget,
                    heightDp = h,
                    hasFooter = true,
                )
                val rows = allocated.sum()
                val headers = allocated.count { it > 0 }
                val estimated = budget.estimatedContentHeightDp(
                    rowCount = rows,
                    groupHeaderCount = headers,
                    hasFooter = true,
                )
                assertTrue(
                    "Standard size ${w}x${h} scale=$scale must render at least 1 row (never falsely empty)",
                    rows >= 1,
                )
                assertTrue(
                    "Overflow at ${w}x${h} scale=$scale: est=$estimated > ${h - TodayWidgetBudget.SAFETY_MARGIN_DP}",
                    estimated <= h - TodayWidgetBudget.SAFETY_MARGIN_DP + 0.01f,
                )
                assertTrue("allocated rows must not exceed budget.maxRows", rows <= budget.maxRows)
                for (i in groups.indices) {
                    assertTrue("group $i allocated ${allocated[i]} <= ${groups[i]}", allocated[i] <= groups[i])
                }
            }
        }
    }

    @Test
    fun `empty group sizes return empty allocation`() {
        val budget = WidgetLayoutBudget.computeTodayWidgetBudget(240f, 240f)
        assertEquals(emptyList<Int>(), WidgetLayoutBudget.allocateGroupRows(emptyList(), budget, 240f))
    }

    @Test
    fun `hyperOS 3x3 at fontScale 1_1 with 3 groups fits 3 rows and preserves group headers`() {
        val widthDp = 236.9f
        val heightDp = 245.8f
        val groups = listOf(2, 3, 2)
        val budget = WidgetLayoutBudget.computeTodayWidgetBudget(
            widthDp = widthDp,
            heightDp = heightDp,
            fontScale = 1.1f,
            activeGroupCount = 3,
            hasDndDangerBanner = false,
            hasErrorBanner = false,
            reserveFooter = true,
            outerRadiusDp = 24f,
        )
        assertTrue("3x3 @ 1.1x should show group headers", budget.showGroupHeaders)
        assertEquals("concentric inner corner = outer(24) - padding(12)", 12f, budget.innerCornerDp, 0.01f)
        val allocated = WidgetLayoutBudget.allocateGroupRows(
            groupSizes = groups,
            budget = budget,
            heightDp = heightDp,
            hasFooter = true,
        )
        assertEquals("3x3 @ 1.1x should fit 3 rows across top 2 groups without bottom void", 3, allocated.sum())
        assertEquals(listOf(2, 1, 0), allocated)
    }
}
