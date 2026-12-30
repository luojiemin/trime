/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.screenassist

import com.osfans.trime.ime.floating.PolicyRect

object ScreenAssistWindowPolicy {
    const val FLAG_NOT_FOCUSABLE = 0x00000008
    const val FLAG_NOT_TOUCH_MODAL = 0x00000020
    const val FLAG_ALT_FOCUSABLE_IM = 0x00020000

    const val IME_FLAG_NO_PERSONALIZED_LEARNING = 0x01000000
    const val IME_FLAG_NO_EXTRACT_UI = 0x10000000
    const val IME_FLAG_NO_FULLSCREEN = 0x02000000

    fun editingFlags(currentFlags: Int): Int {
        val cleared = currentFlags and (FLAG_NOT_FOCUSABLE or FLAG_ALT_FOCUSABLE_IM).inv()
        return cleared or FLAG_NOT_TOUCH_MODAL
    }

    fun idleFlags(currentFlags: Int): Int {
        val cleared = currentFlags and FLAG_ALT_FOCUSABLE_IM.inv()
        return cleared or FLAG_NOT_FOCUSABLE or FLAG_NOT_TOUCH_MODAL
    }

    fun promptImeOptions(noPersonalizedLearningFlag: Int = IME_FLAG_NO_PERSONALIZED_LEARNING): Int {
        val safe = IME_FLAG_NO_FULLSCREEN or IME_FLAG_NO_EXTRACT_UI
        return safe and noPersonalizedLearningFlag.inv()
    }

    data class PlacementRequest(
        val screenW: Int,
        val screenH: Int,
        val safeTop: Int,
        val safeBottom: Int,
        val margin: Int,
        val gap: Int,
        val preferredPortraitW: Int,
        val preferredLandscapeW: Int,
        val preferredMaxH: Int,
        val minSideW: Int,
        val minRegionH: Int,
        val keyboard: PolicyRect?,
        val isLandscape: Boolean,
    )

    private data class Candidate(val rect: PolicyRect, val centerH: Boolean, val alignEnd: Boolean, val weight: Int)

    fun placePanel(req: PlacementRequest): PolicyRect {
        val margin = req.margin
        val regionTop = (req.safeTop + margin).coerceAtLeast(0)
        val regionBottom = (req.screenH - req.safeBottom - margin).coerceAtLeast(regionTop)
        val fullLeft = margin.coerceAtLeast(0)
        val fullRight = (req.screenW - margin).coerceAtLeast(fullLeft)

        val candidates = mutableListOf<Candidate>()
        val kb = req.keyboard
        if (kb != null && kb.width > 0 && kb.height > 0) {
            val leftRegion = PolicyRect(fullLeft, regionTop, (kb.left - req.gap).coerceAtLeast(fullLeft), regionBottom)
            val rightRegion = PolicyRect(
                (kb.right + req.gap).coerceAtMost(fullRight),
                regionTop,
                fullRight,
                regionBottom,
            )
            val aboveRegion = PolicyRect(fullLeft, regionTop, fullRight, (kb.top - req.gap).coerceAtLeast(regionTop))
            val belowRegion = PolicyRect(fullLeft, (kb.bottom + req.gap).coerceAtMost(regionBottom), fullRight, regionBottom)

            if (req.isLandscape) {
                candidates.add(Candidate(leftRegion, centerH = false, alignEnd = false, weight = 4))
                candidates.add(Candidate(rightRegion, centerH = false, alignEnd = true, weight = 5))
                candidates.add(Candidate(aboveRegion, centerH = true, alignEnd = false, weight = 2))
                candidates.add(Candidate(belowRegion, centerH = true, alignEnd = false, weight = 1))
            } else {
                candidates.add(Candidate(aboveRegion, centerH = true, alignEnd = false, weight = 5))
                candidates.add(Candidate(leftRegion, centerH = false, alignEnd = false, weight = 3))
                candidates.add(Candidate(rightRegion, centerH = false, alignEnd = true, weight = 2))
                candidates.add(Candidate(belowRegion, centerH = true, alignEnd = false, weight = 1))
            }
        } else {
            candidates.add(Candidate(PolicyRect(fullLeft, regionTop, fullRight, regionBottom), centerH = true, alignEnd = false, weight = 5))
        }

        val preferredW = if (req.isLandscape) req.preferredLandscapeW else req.preferredPortraitW
        val valid = candidates.filter { c ->
            val minW = if (req.isLandscape && !c.centerH) req.minSideW else (preferredW / 2)
            c.rect.width >= minW && c.rect.height >= req.minRegionH
        }

        val best = if (valid.isEmpty()) {
            val bestNonEmpty = candidates
                .filter { it.rect.width >= 180 && it.rect.height >= 48 }
                .maxWithOrNull(
                    compareBy<Candidate>(
                        { c -> minOf(c.rect.width, preferredW).toLong() * minOf(c.rect.height, req.preferredMaxH).toLong() },
                        { c -> c.weight },
                    ),
                )
            if (bestNonEmpty != null) {
                bestNonEmpty
            } else {
                val fullW = (fullRight - fullLeft).coerceAtLeast(1)
                val fullH = (regionBottom - regionTop).coerceAtLeast(1)
                val fallbackW = preferredW.coerceAtMost(fullW).coerceAtLeast(minOf(fullW, req.minSideW).coerceAtLeast(1))
                val fallbackH = minOf(fullH, req.preferredMaxH).coerceAtLeast(minOf(fullH, req.minRegionH).coerceAtLeast(1))
                val fx = (fullLeft + (fullW - fallbackW) / 2).coerceIn(0, (req.screenW - fallbackW).coerceAtLeast(0))
                val fy = regionTop.coerceIn(0, (req.screenH - fallbackH).coerceAtLeast(0))
                return PolicyRect(fx, fy, fx + fallbackW, fy + fallbackH)
            }
        } else {
            valid.maxWithOrNull(
                compareBy<Candidate>(
                    { c -> minOf(c.rect.width, preferredW).toLong() * minOf(c.rect.height, req.preferredMaxH).toLong() * c.weight.toLong() },
                    { c -> c.weight },
                ),
            ) ?: candidates.first()
        }

        val r = best.rect
        val w = preferredW.coerceAtMost(r.width).coerceAtLeast(1)
        val h = minOf(r.height, req.preferredMaxH).coerceAtLeast(1)
        val x = when {
            best.alignEnd -> (r.right - w).coerceAtLeast(r.left)
            best.centerH -> r.left + (r.width - w) / 2
            else -> r.left
        }.coerceIn(0, (req.screenW - w).coerceAtLeast(0))
        val y = r.top.coerceIn(0, (req.screenH - h).coerceAtLeast(0))
        return PolicyRect(x, y, x + w, y + h)
    }
}

enum class PromptPhase {
    CLOSED,
    IDLE,
    EDITING,
}

data class PromptSessionState(
    val phase: PromptPhase = PromptPhase.CLOSED,
    val requestInFlight: Boolean = false,
    val seq: Long = 0L,
) {
    val panelOpen: Boolean get() = phase != PromptPhase.CLOSED
    val editing: Boolean get() = phase == PromptPhase.EDITING
    val windowFlags: Int
        get() = if (editing) {
            ScreenAssistWindowPolicy.editingFlags(0)
        } else {
            ScreenAssistWindowPolicy.idleFlags(0)
        }
}

object PromptSessionReducer {
    fun open(state: PromptSessionState): PromptSessionState = PromptSessionState(PromptPhase.EDITING, requestInFlight = false, seq = state.seq + 1L)

    fun promptTapped(state: PromptSessionState): PromptSessionState = if (!state.panelOpen || state.phase == PromptPhase.EDITING) state else state.copy(phase = PromptPhase.EDITING, seq = state.seq + 1L)

    fun keyboardHidden(state: PromptSessionState): PromptSessionState = if (state.editing) state.copy(phase = PromptPhase.IDLE) else state

    fun collapsed(state: PromptSessionState): PromptSessionState = if (state.panelOpen) state.copy(phase = PromptPhase.IDLE) else state

    fun requestStarted(state: PromptSessionState): PromptSessionState = if (state.panelOpen) state.copy(phase = PromptPhase.IDLE, requestInFlight = true) else state

    fun requestFinished(state: PromptSessionState): PromptSessionState {
        val nextPhase = when {
            !state.panelOpen -> PromptPhase.CLOSED
            state.phase == PromptPhase.EDITING -> PromptPhase.EDITING
            else -> PromptPhase.IDLE
        }
        return state.copy(phase = nextPhase, requestInFlight = false)
    }

    fun closed(state: PromptSessionState): PromptSessionState = PromptSessionState(PromptPhase.CLOSED, requestInFlight = false, seq = state.seq + 1L)

    fun shouldAutoCollapseBubble(state: PromptSessionState): Boolean = !state.panelOpen && !state.editing && !state.requestInFlight
}
