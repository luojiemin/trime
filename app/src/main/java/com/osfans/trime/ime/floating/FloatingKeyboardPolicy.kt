/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.floating

import kotlin.math.roundToInt

data class PolicyRect(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)

    fun overlaps(other: PolicyRect): Boolean = left < other.right && right > other.left && top < other.bottom && bottom > other.top
}

data class PolicyPoint(val x: Int, val y: Int)

object FloatingKeyboardPolicy {
    const val MODE_AUTO = "auto"
    const val MODE_FLOAT = "float"
    const val MODE_BOTTOM = "bottom"

    const val FLOATING_HEIGHT_FACTOR = 0.72f
    const val LAND_WIDTH_RATIO = 0.62f
    const val PORT_WIDTH_RATIO = 0.94f

    const val SIDE_LEFT = -1
    const val SIDE_RIGHT = 1

    data class SessionInput(
        val modeSetting: String,
        val isLandscape: Boolean,
        val isImmersive: Boolean,
        val screenAssistEditing: Boolean,
        val manualOverride: Boolean?,
    )

    fun shouldFloat(input: SessionInput): Boolean {
        input.manualOverride?.let { return it }
        return when (input.modeSetting) {
            MODE_FLOAT -> true
            MODE_BOTTOM -> false
            else -> input.isImmersive || (input.isLandscape && input.screenAssistEditing)
        }
    }

    fun floatingWidth(screenW: Int, screenH: Int): Int {
        val ratio = if (screenW > screenH) LAND_WIDTH_RATIO else PORT_WIDTH_RATIO
        val raw = (screenW * ratio).roundToInt()
        val maxAllowed = (screenW - (screenW * 0.03f).roundToInt().coerceAtLeast(4)).coerceAtLeast(1)
        return raw.coerceIn(1, maxAllowed)
    }

    fun clampPosition(
        x: Int,
        y: Int,
        floatW: Int,
        floatH: Int,
        screenW: Int,
        screenH: Int,
        minTop: Int = 0,
    ): PolicyPoint {
        val maxX = (screenW - floatW).coerceAtLeast(0)
        val maxY = (screenH - floatH).coerceAtLeast(minTop)
        return PolicyPoint(x.coerceIn(0, maxX), y.coerceIn(minTop, maxY))
    }

    fun defaultPosition(
        screenW: Int,
        screenH: Int,
        floatW: Int,
        floatH: Int,
        margin: Int,
        savedX: Int,
        savedY: Int,
        minTop: Int = 0,
    ): PolicyPoint {
        val fallbackX = if (screenW > screenH) {
            (screenW - floatW - margin).coerceAtLeast(0)
        } else {
            ((screenW - floatW) / 2).coerceAtLeast(0)
        }
        val fallbackY = (screenH - floatH - margin).coerceAtLeast(minTop)
        val baseX = if (savedX >= 0) savedX else fallbackX
        val baseY = if (savedY >= 0) savedY else fallbackY
        return clampPosition(baseX, baseY, floatW, floatH, screenW, screenH, minTop)
    }

    fun snapX(x: Int, floatW: Int, screenW: Int, snapThreshold: Int): Int {
        val maxX = (screenW - floatW).coerceAtLeast(0)
        return when {
            x <= snapThreshold -> 0
            x + floatW >= screenW - snapThreshold -> maxX
            else -> x.coerceIn(0, maxX)
        }
    }

    fun dockX(side: Int, floatW: Int, screenW: Int): Int {
        val maxX = (screenW - floatW).coerceAtLeast(0)
        return if (side == SIDE_LEFT) 0 else maxX
    }
}
