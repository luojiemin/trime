/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.data.voice

enum class HoldPhase {
    IDLE,
    HOLD_WAIT,
    RECORDING,
    FINALIZING,
    CANCELLED,
}

enum class HoldAction {
    NONE,
    START_CAPTURE,
    STOP_CAPTURE,
    DELIVER_FINAL_NOW,
    CANCEL_CAPTURE,
}

data class SpaceHoldState(
    val phase: HoldPhase = HoldPhase.IDLE,
    val token: Long = 0L,
    val finalArrived: Boolean = false,
    val delivered: Boolean = false,
    val blockNextSpaceClick: Boolean = false,
)

data class SpaceHoldTransition(
    val state: SpaceHoldState,
    val action: HoldAction = HoldAction.NONE,
    val allowSpaceClick: Boolean = false,
    val consumeBack: Boolean = false,
)

/** Pure state machine for hold-space push-to-talk. Never opens VoiceWindow; release vs short tap strictly separated. */
object SpaceHoldVoiceLogic {
    fun onSpaceDown(token: Long): SpaceHoldTransition = SpaceHoldTransition(
        SpaceHoldState(phase = HoldPhase.HOLD_WAIT, token = token),
        action = HoldAction.NONE,
        allowSpaceClick = false,
    )

    fun onThresholdReached(s: SpaceHoldState): SpaceHoldTransition {
        if (s.phase != HoldPhase.HOLD_WAIT) return SpaceHoldTransition(s, allowSpaceClick = false)
        return SpaceHoldTransition(s.copy(phase = HoldPhase.RECORDING), HoldAction.START_CAPTURE, allowSpaceClick = false)
    }

    fun onSlide(s: SpaceHoldState, outside: Boolean): SpaceHoldTransition {
        if (!outside || (s.phase != HoldPhase.HOLD_WAIT && s.phase != HoldPhase.RECORDING)) {
            return SpaceHoldTransition(s, allowSpaceClick = false)
        }
        return SpaceHoldTransition(
            s.copy(phase = HoldPhase.CANCELLED, blockNextSpaceClick = true),
            action = if (s.phase == HoldPhase.RECORDING) HoldAction.CANCEL_CAPTURE else HoldAction.NONE,
            allowSpaceClick = false,
        )
    }

    fun onBackCancel(s: SpaceHoldState): SpaceHoldTransition {
        if (s.phase != HoldPhase.HOLD_WAIT && s.phase != HoldPhase.RECORDING) {
            return SpaceHoldTransition(s, consumeBack = false, allowSpaceClick = false)
        }
        return SpaceHoldTransition(
            s.copy(phase = HoldPhase.CANCELLED, blockNextSpaceClick = true),
            action = if (s.phase == HoldPhase.RECORDING) HoldAction.CANCEL_CAPTURE else HoldAction.NONE,
            allowSpaceClick = false,
            consumeBack = true,
        )
    }

    /** Final ASR result callback while recording caches until finger release; after release delivers once. */
    fun onFinalArrived(s: SpaceHoldState): SpaceHoldTransition = when (s.phase) {
        HoldPhase.RECORDING -> SpaceHoldTransition(s.copy(finalArrived = true), HoldAction.NONE, allowSpaceClick = false)

        HoldPhase.FINALIZING -> {
            if (s.delivered) {
                SpaceHoldTransition(s, HoldAction.NONE, allowSpaceClick = false)
            } else {
                SpaceHoldTransition(s.copy(finalArrived = true, delivered = true), HoldAction.DELIVER_FINAL_NOW, allowSpaceClick = false)
            }
        }

        else -> SpaceHoldTransition(s, HoldAction.NONE, allowSpaceClick = false)
    }

    fun onSpaceUp(s: SpaceHoldState): SpaceHoldTransition = when (s.phase) {
        HoldPhase.HOLD_WAIT -> {
            if (s.blockNextSpaceClick) {
                SpaceHoldTransition(SpaceHoldState(), allowSpaceClick = false)
            } else {
                SpaceHoldTransition(SpaceHoldState(), action = HoldAction.NONE, allowSpaceClick = true)
            }
        }

        HoldPhase.RECORDING -> {
            if (s.finalArrived && !s.delivered) {
                SpaceHoldTransition(
                    s.copy(phase = HoldPhase.FINALIZING, delivered = true, blockNextSpaceClick = true),
                    HoldAction.DELIVER_FINAL_NOW,
                    allowSpaceClick = false,
                )
            } else {
                SpaceHoldTransition(
                    s.copy(phase = HoldPhase.FINALIZING, blockNextSpaceClick = true),
                    HoldAction.STOP_CAPTURE,
                    allowSpaceClick = false,
                )
            }
        }

        HoldPhase.FINALIZING -> SpaceHoldTransition(s, HoldAction.NONE, allowSpaceClick = false)

        else -> SpaceHoldTransition(s.copy(phase = HoldPhase.IDLE), allowSpaceClick = false)
    }

    /** Session change / keyboard hide: bump token so late async AI cleanup results can never commit. */
    fun onSessionEnded(s: SpaceHoldState, nextToken: Long): SpaceHoldTransition = SpaceHoldTransition(
        SpaceHoldState(phase = HoldPhase.IDLE, token = nextToken),
        action = if (s.phase == HoldPhase.RECORDING || s.phase == HoldPhase.FINALIZING) HoldAction.CANCEL_CAPTURE else HoldAction.NONE,
        allowSpaceClick = false,
    )

    fun canCommitFinal(s: SpaceHoldState, expectedToken: Long, currentToken: Long): Boolean = s.phase == HoldPhase.FINALIZING && s.token == expectedToken && currentToken == expectedToken

    /** Fallback to another installed RecognitionService component only while still holding and token unchanged. */
    fun nextSystemCandidateIndex(currentIndex: Int, totalCount: Int, phase: HoldPhase, tokenMatches: Boolean): Int? {
        if (!tokenMatches || phase != HoldPhase.RECORDING) return null
        val next = currentIndex + 1
        return if (next in 0 until totalCount) next else null
    }
}
