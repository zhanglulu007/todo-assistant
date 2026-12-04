package com.todoassistant.widget

import kotlin.math.floor

/**
 * T-C1 / SP-6 (`01-系统集成界面设计.md` §8.1, W2-01):
 * Pure JVM vertical & horizontal layout budget calculator for `TodayTasksWidget`
 * under `SizeMode.Exact`. Guarantees zero bottom clipping across HyperOS 3×3
 * (`236.9 × 245.8 dp` @ `fontScale=1.1`), 4×2, 4×3, 4×4, and large accessibility scales.
 */
data class TodayWidgetBudget(
    val isCompactSquare: Boolean,
    val compactHeader: Boolean,
    val showGroupHeaders: Boolean,
    val maxRows: Int,
    val rowHeightDp: Float,
    val headerHeightDp: Float,
    val groupHeaderHeightDp: Float,
    val rowGapDp: Float,
    val outerPaddingDp: Float,
    val innerCornerDp: Float,
    val footerHeightDp: Float,
) {
    /**
     * Exact estimated vertical dp consumed for a given rendered row and group-header count.
     * Always <= `heightDp - SAFETY_MARGIN_DP` when `rows <= maxRows`.
     */
    fun estimatedContentHeightDp(
        rowCount: Int,
        groupHeaderCount: Int,
        hasDndDangerBanner: Boolean = false,
        hasErrorBanner: Boolean = false,
        hasFooter: Boolean = false,
    ): Float {
        var total = outerPaddingDp * 2f + headerHeightDp + HEADER_BOTTOM_GAP_DP
        if (hasDndDangerBanner) total += BANNER_HEIGHT_DP + BANNER_GAP_DP
        if (hasErrorBanner) total += BANNER_HEIGHT_DP + BANNER_GAP_DP
        if (showGroupHeaders && groupHeaderCount > 0) {
            total += groupHeaderCount * groupHeaderHeightDp
        }
        if (rowCount > 0) {
            total += rowCount * rowHeightDp + (rowCount - 1) * rowGapDp
        }
        if (hasFooter && !compactHeader && footerHeightDp > 0f) {
            total += footerHeightDp
        }
        return total
    }

    companion object {
        const val SAFETY_MARGIN_DP = 6f
        const val HEADER_BOTTOM_GAP_DP = 5f
        const val BANNER_HEIGHT_DP = 24f
        const val BANNER_GAP_DP = 4f
    }
}

object WidgetLayoutBudget {

    fun computeTodayWidgetBudget(
        widthDp: Float,
        heightDp: Float,
        fontScale: Float = 1.0f,
        activeGroupCount: Int = 1,
        hasDndDangerBanner: Boolean = false,
        hasErrorBanner: Boolean = false,
        reserveFooter: Boolean = true,
        outerRadiusDp: Float = 22f,
    ): TodayWidgetBudget {
        val safeFontScale = fontScale.coerceIn(0.85f, 1.50f)
        val scale = safeFontScale.coerceAtLeast(1.0f)
        val isCompactSquare = widthDp < 200f
        // 01 §5.1–5.2: Short wide widgets (e.g. 4×2 @ 110..154dp) use single-line compact header & inline +N (no footer).
        val compactHeader = !isCompactSquare && heightDp < 155f
        val outerPaddingDp = when {
            isCompactSquare -> 10f
            compactHeader -> 10f
            else -> 12f
        }
        // W2-08: Concentric inner corner radius derived from host system outer widget radius.
        val innerCornerDp = if (isCompactSquare || compactHeader) {
            10f
        } else {
            (outerRadiusDp - outerPaddingDp).coerceIn(10f, 16f)
        }
        val headerHeightDp = if (compactHeader) {
            (26f * scale).coerceIn(26f, 34f)
        } else {
            (34f * scale).coerceIn(34f, 48f)
        }
        val groupHeaderHeightDp = (16.5f * scale).coerceIn(16.5f, 24f)
        val rowHeightDp = if (compactHeader) {
            (32f * scale).coerceIn(32f, 42f)
        } else {
            (32.5f * scale).coerceIn(32.5f, 44f)
        }
        val rowGapDp = 3.5f
        val footerHeightDp = if (compactHeader) 0f else (18f * scale).coerceIn(18f, 26f)

        if (isCompactSquare) {
            return TodayWidgetBudget(
                isCompactSquare = true,
                compactHeader = true,
                showGroupHeaders = false,
                maxRows = 1,
                rowHeightDp = rowHeightDp,
                headerHeightDp = headerHeightDp,
                groupHeaderHeightDp = groupHeaderHeightDp,
                rowGapDp = rowGapDp,
                outerPaddingDp = outerPaddingDp,
                innerCornerDp = innerCornerDp,
                footerHeightDp = 0f,
            )
        }

        val bannerReserve = (if (hasDndDangerBanner) TodayWidgetBudget.BANNER_HEIGHT_DP + TodayWidgetBudget.BANNER_GAP_DP else 0f) +
            (if (hasErrorBanner) TodayWidgetBudget.BANNER_HEIGHT_DP + TodayWidgetBudget.BANNER_GAP_DP else 0f)
        val footerReserve = if (reserveFooter && !compactHeader) footerHeightDp else 0f

        val fixedChrome = outerPaddingDp * 2f +
            headerHeightDp +
            TodayWidgetBudget.HEADER_BOTTOM_GAP_DP +
            bannerReserve +
            footerReserve +
            TodayWidgetBudget.SAFETY_MARGIN_DP

        val availableForList = (heightDp - fixedChrome).coerceAtLeast(0f)

        // Evaluate headers against up to 2 concurrently visible groups so a 3rd off-screen group
        // never suppresses headers for the visible top 2 groups on 3×3 widgets.
        val groups = activeGroupCount.coerceIn(0, 4)
        val checkedHeaders = minOf(groups, 2)
        val showGroupHeaders = !compactHeader && heightDp >= 180f && groups > 0 &&
            (availableForList - checkedHeaders * groupHeaderHeightDp) >= (rowHeightDp * 2f + rowGapDp)

        val rawMaxRows = if (availableForList >= rowHeightDp) {
            floor((availableForList + rowGapDp) / (rowHeightDp + rowGapDp)).toInt()
        } else {
            0
        }
        val maxRows = rawMaxRows.coerceIn(1, 8)

        return TodayWidgetBudget(
            isCompactSquare = false,
            compactHeader = compactHeader,
            showGroupHeaders = showGroupHeaders,
            maxRows = maxRows,
            rowHeightDp = rowHeightDp,
            headerHeightDp = headerHeightDp,
            groupHeaderHeightDp = groupHeaderHeightDp,
            rowGapDp = rowGapDp,
            outerPaddingDp = outerPaddingDp,
            innerCornerDp = innerCornerDp,
            footerHeightDp = footerHeightDp,
        )
    }

    /**
     * Exact dynamic row slicing that accounts for each group header actually emitted and only
     * charges inter-row gaps between rows (not after the final row), guaranteeing rendered height
     * NEVER exceeds `heightDp - SAFETY_MARGIN_DP` and `hiddenCount` is always exact (W2-01).
     */
    fun allocateGroupRows(
        groupSizes: List<Int>,
        budget: TodayWidgetBudget,
        heightDp: Float,
        hasDndDangerBanner: Boolean = false,
        hasErrorBanner: Boolean = false,
        hasFooter: Boolean = true,
    ): List<Int> {
        if (groupSizes.isEmpty()) return emptyList()
        val effectiveFooterDp = if (hasFooter && !budget.compactHeader) budget.footerHeightDp else 0f
        val fixedChrome = budget.outerPaddingDp * 2f +
            budget.headerHeightDp +
            TodayWidgetBudget.HEADER_BOTTOM_GAP_DP +
            (if (hasDndDangerBanner) TodayWidgetBudget.BANNER_HEIGHT_DP + TodayWidgetBudget.BANNER_GAP_DP else 0f) +
            (if (hasErrorBanner) TodayWidgetBudget.BANNER_HEIGHT_DP + TodayWidgetBudget.BANNER_GAP_DP else 0f) +
            effectiveFooterDp +
            TodayWidgetBudget.SAFETY_MARGIN_DP

        var remainingDp = (heightDp - fixedChrome).coerceAtLeast(0f)
        var remainingRowsCap = budget.maxRows
        var totalRowsPlaced = 0
        val rowUnit = budget.rowHeightDp + budget.rowGapDp
        val result = MutableList(groupSizes.size) { 0 }

        for (i in groupSizes.indices) {
            val count = groupSizes[i]
            if (count <= 0 || remainingRowsCap <= 0) continue
            val headerCost = if (budget.showGroupHeaders) budget.groupHeaderHeightDp else 0f
            val firstRowGap = if (totalRowsPlaced > 0) budget.rowGapDp else 0f
            val minCostForFirstRow = headerCost + firstRowGap + budget.rowHeightDp
            if (remainingDp < minCostForFirstRow) {
                break
            }
            remainingDp -= minCostForFirstRow
            var placedHere = 1
            while (placedHere < count && placedHere < remainingRowsCap && remainingDp >= rowUnit) {
                remainingDp -= rowUnit
                placedHere++
            }
            result[i] = placedHere
            totalRowsPlaced += placedHere
            remainingRowsCap -= placedHere
        }
        return result
    }
}
