/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.data.voice

import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe

class SpaceHoldVoiceLogicTest :
    BehaviorSpec({
        given("hold-to-talk state machine") {
            then("short press space up before threshold inserts space and never starts capture") {
                val down = SpaceHoldVoiceLogic.onSpaceDown(1L).state
                down.phase shouldBe HoldPhase.HOLD_WAIT
                val up = SpaceHoldVoiceLogic.onSpaceUp(down)
                up.allowSpaceClick shouldBe true
                up.action shouldBe HoldAction.NONE
                up.state.phase shouldBe HoldPhase.IDLE
            }

            then("hold past threshold starts capture; release stops capture with no extra space click") {
                var s = SpaceHoldVoiceLogic.onSpaceDown(1L).state
                val thr = SpaceHoldVoiceLogic.onThresholdReached(s)
                thr.action shouldBe HoldAction.START_CAPTURE
                s = thr.state
                s.phase shouldBe HoldPhase.RECORDING

                val up = SpaceHoldVoiceLogic.onSpaceUp(s)
                up.action shouldBe HoldAction.STOP_CAPTURE
                up.allowSpaceClick shouldBe false
                s = up.state
                s.phase shouldBe HoldPhase.FINALIZING

                // Final arrives after release -> deliver once
                val fin1 = SpaceHoldVoiceLogic.onFinalArrived(s)
                fin1.action shouldBe HoldAction.DELIVER_FINAL_NOW
                fin1.allowSpaceClick shouldBe false
                // Duplicate late final never delivers again
                val fin2 = SpaceHoldVoiceLogic.onFinalArrived(fin1.state)
                fin2.action shouldBe HoldAction.NONE
                // Extra release never inserts space
                SpaceHoldVoiceLogic.onSpaceUp(fin2.state).allowSpaceClick shouldBe false
            }

            then("final arriving early while still holding is cached until finger release") {
                var s = SpaceHoldVoiceLogic.onThresholdReached(SpaceHoldVoiceLogic.onSpaceDown(2L).state).state
                val early = SpaceHoldVoiceLogic.onFinalArrived(s)
                early.action shouldBe HoldAction.NONE
                s = early.state
                s.finalArrived shouldBe true

                val up = SpaceHoldVoiceLogic.onSpaceUp(s)
                up.action shouldBe HoldAction.DELIVER_FINAL_NOW
                up.allowSpaceClick shouldBe false
                SpaceHoldVoiceLogic.onFinalArrived(up.state).action shouldBe HoldAction.NONE
            }

            then("slide off cancels capture and neither commits nor inserts space even on later release") {
                val rec = SpaceHoldVoiceLogic.onThresholdReached(SpaceHoldVoiceLogic.onSpaceDown(3L).state).state
                val slid = SpaceHoldVoiceLogic.onSlide(rec, outside = true)
                slid.action shouldBe HoldAction.CANCEL_CAPTURE
                slid.state.phase shouldBe HoldPhase.CANCELLED

                SpaceHoldVoiceLogic.onFinalArrived(slid.state).action shouldBe HoldAction.NONE
                val up = SpaceHoldVoiceLogic.onSpaceUp(slid.state)
                up.allowSpaceClick shouldBe false
                up.action shouldBe HoldAction.NONE
                up.state.phase shouldBe HoldPhase.IDLE
            }

            then("slide off before threshold never starts mic and blocks later space click") {
                val wait = SpaceHoldVoiceLogic.onSpaceDown(4L).state
                val slid = SpaceHoldVoiceLogic.onSlide(wait, outside = true)
                slid.action shouldBe HoldAction.NONE
                // Slide back inside before release still cancelled
                val backIn = SpaceHoldVoiceLogic.onSlide(slid.state, outside = false)
                backIn.state.phase shouldBe HoldPhase.CANCELLED
                SpaceHoldVoiceLogic.onSpaceUp(backIn.state).allowSpaceClick shouldBe false
            }

            then("Back cancel works during hold and does not swallow Back when idle") {
                SpaceHoldVoiceLogic.onBackCancel(SpaceHoldState()).consumeBack shouldBe false
                val rec = SpaceHoldVoiceLogic.onThresholdReached(SpaceHoldVoiceLogic.onSpaceDown(5L).state).state
                val b = SpaceHoldVoiceLogic.onBackCancel(rec)
                b.consumeBack shouldBe true
                b.action shouldBe HoldAction.CANCEL_CAPTURE
                SpaceHoldVoiceLogic.onSpaceUp(b.state).allowSpaceClick shouldBe false
            }

            then("session end / keyboard hide cancels capture and stale session token cannot commit") {
                val fin = SpaceHoldVoiceLogic.onSpaceUp(
                    SpaceHoldVoiceLogic.onThresholdReached(SpaceHoldVoiceLogic.onSpaceDown(9L).state).state,
                ).state
                SpaceHoldVoiceLogic.canCommitFinal(fin, expectedToken = 9L, currentToken = 9L) shouldBe true

                val ended = SpaceHoldVoiceLogic.onSessionEnded(fin, nextToken = 10L)
                ended.action shouldBe HoldAction.CANCEL_CAPTURE
                ended.state.phase shouldBe HoldPhase.IDLE
                SpaceHoldVoiceLogic.canCommitFinal(ended.state, expectedToken = 9L, currentToken = 10L) shouldBe false
            }

            then("system recognizer candidate fallback only advances while holding with matching token and stops after last") {
                SpaceHoldVoiceLogic.nextSystemCandidateIndex(0, 2, HoldPhase.RECORDING, tokenMatches = true) shouldBe 1
                SpaceHoldVoiceLogic.nextSystemCandidateIndex(1, 2, HoldPhase.RECORDING, tokenMatches = true) shouldBe null
                SpaceHoldVoiceLogic.nextSystemCandidateIndex(0, 2, HoldPhase.FINALIZING, tokenMatches = true) shouldBe null
                SpaceHoldVoiceLogic.nextSystemCandidateIndex(0, 2, HoldPhase.CANCELLED, tokenMatches = true) shouldBe null
                SpaceHoldVoiceLogic.nextSystemCandidateIndex(0, 2, HoldPhase.RECORDING, tokenMatches = false) shouldBe null
            }
        }
    })
