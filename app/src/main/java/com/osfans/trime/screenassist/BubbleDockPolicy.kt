/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.screenassist

import kotlin.math.roundToInt

object BubbleDockPolicy {
    const val SIDE_NONE = 0
    const val SIDE_LEFT = -1
    const val SIDE_RIGHT = 1

    const val EXPOSE_THIRD = "third"
    const val EXPOSE_HALF = "half"

    data class BubblePlacement(
        val x: Int,
        val y: Int,
        val side: Int,
        val collapsed: Boolean,
    )

    fun exposeFraction(setting: String): Float = when (setting) {
        EXPOSE_HALF, "1/2", "0.5" -> 0.5f
        else -> 1f / 3f
    }

    fun visibleWidth(size: Int, setting: String): Int = (size * exposeFraction(setting)).roundToInt().coerceIn(1, size.coerceAtLeast(1))

    fun clampY(y: Int, size: Int, screenH: Int, minTop: Int, bottomMargin: Int): Int {
        val maxY = (screenH - size - bottomMargin).coerceAtLeast(minTop)
        return y.coerceIn(minTop.coerceAtLeast(0), maxY.coerceAtLeast(0))
    }

    fun dockedX(side: Int, size: Int, visibleW: Int, screenW: Int, collapsed: Boolean, currentX: Int): Int {
        val maxExpandedX = (screenW - size).coerceAtLeast(0)
        return when {
            collapsed && side == SIDE_LEFT -> -(size - visibleW)
            collapsed && side == SIDE_RIGHT -> (screenW - visibleW).coerceAtLeast(0)
            side == SIDE_LEFT && !collapsed -> 0
            side == SIDE_RIGHT && !collapsed -> maxExpandedX
            else -> currentX.coerceIn(0, maxExpandedX)
        }
    }

    fun sideAfterDrag(x: Int, size: Int, screenW: Int, edgeThreshold: Int): Int = when {
        x <= edgeThreshold -> SIDE_LEFT
        x + size >= screenW - edgeThreshold -> SIDE_RIGHT
        else -> SIDE_NONE
    }

    fun onDragRelease(
        x: Int,
        y: Int,
        size: Int,
        visibleW: Int,
        screenW: Int,
        screenH: Int,
        minTop: Int,
        bottomMargin: Int,
        edgeThreshold: Int,
    ): BubblePlacement {
        val clampedY = clampY(y, size, screenH, minTop, bottomMargin)
        val side = sideAfterDrag(x, size, screenW, edgeThreshold)
        return if (side != SIDE_NONE) {
            BubblePlacement(dockedX(side, size, visibleW, screenW, collapsed = true, currentX = x), clampedY, side, true)
        } else {
            val maxX = (screenW - size).coerceAtLeast(0)
            BubblePlacement(x.coerceIn(0, maxX), clampedY, SIDE_NONE, false)
        }
    }

    fun onExpandedClick(collapsed: Boolean): String = if (collapsed) "expand" else "open"

    fun correctForDisplay(
        placement: BubblePlacement,
        size: Int,
        visibleW: Int,
        screenW: Int,
        screenH: Int,
        minTop: Int,
        bottomMargin: Int,
    ): BubblePlacement {
        val safeSide = if (placement.side == SIDE_LEFT || placement.side == SIDE_RIGHT) placement.side else SIDE_NONE
        val safeCollapsed = placement.collapsed && safeSide != SIDE_NONE
        val x = dockedX(safeSide, size, visibleW, screenW, safeCollapsed, placement.x)
            .coerceIn(-(size - visibleW), (screenW - 1).coerceAtLeast(0))
        val y = clampY(placement.y, size, screenH, minTop, bottomMargin)
        return placement.copy(x = x, y = y, side = safeSide, collapsed = safeCollapsed)
    }
}
