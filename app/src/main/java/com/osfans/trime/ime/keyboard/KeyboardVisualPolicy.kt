/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.keyboard

object KeyboardVisualPolicy {
    const val HEIGHT_COMPACT = "compact"
    const val HEIGHT_STANDARD = "standard"
    const val HEIGHT_COMFORTABLE = "comfortable"
    const val DEFAULT_HEIGHT = HEIGHT_STANDARD

    const val STYLE_CLASSIC = "classic"
    const val STYLE_CLEAN = "clean"
    const val DEFAULT_STYLE = STYLE_CLEAN

    const val CLEAN_HORIZONTAL_GAP_DP = 4
    const val CLEAN_VERTICAL_GAP_DP = 5
    const val CLEAN_MIN_ROUND_CORNER_DP = 8f

    fun isClean(style: String, eligible: Boolean): Boolean = eligible && style == STYLE_CLEAN

    fun heightFactor(level: String): Float = when (level) {
        HEIGHT_COMPACT -> 0.88f
        HEIGHT_COMFORTABLE -> 1.10f
        else -> 1.0f
    }

    fun horizontalGapDp(clean: Boolean, fallbackDp: Int): Int = if (clean) CLEAN_HORIZONTAL_GAP_DP else fallbackDp

    fun verticalGapDp(clean: Boolean, fallbackDp: Int): Int = if (clean) CLEAN_VERTICAL_GAP_DP else fallbackDp

    fun roundCornerDp(clean: Boolean, fallbackDp: Float): Float = if (clean) maxOf(fallbackDp, CLEAN_MIN_ROUND_CORNER_DP) else fallbackDp

    fun mainTextScale(clean: Boolean, isLongLabel: Boolean): Float = when {
        !clean -> 1.0f
        isLongLabel -> 0.96f
        else -> 1.06f
    }

    fun hintTextScale(clean: Boolean, isIcon: Boolean): Float = if (clean && !isIcon) 0.92f else 1.0f

    fun auxHintColor(color: Int, clean: Boolean): Int {
        if (!clean) return color
        val a = (color ushr 24) and 0xFF
        val nextAlpha = (a * 0.72f).toInt().coerceIn(0, 255)
        return (nextAlpha shl 24) or (color and 0x00FFFFFF)
    }
}
