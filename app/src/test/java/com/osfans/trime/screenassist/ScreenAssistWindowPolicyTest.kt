/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.screenassist

import com.osfans.trime.ime.floating.PolicyRect
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe

class ScreenAssistWindowPolicyTest :
    BehaviorSpec({
        given("overlay window flags for prompt editing versus idle") {
            then("editing clears FLAG_NOT_FOCUSABLE and FLAG_ALT_FOCUSABLE_IM and keeps FLAG_NOT_TOUCH_MODAL") {
                val noisy = ScreenAssistWindowPolicy.FLAG_NOT_FOCUSABLE or
                    ScreenAssistWindowPolicy.FLAG_ALT_FOCUSABLE_IM or
                    0x00000100
                val editing = ScreenAssistWindowPolicy.editingFlags(noisy)
                (editing and ScreenAssistWindowPolicy.FLAG_NOT_FOCUSABLE) shouldBe 0
                (editing and ScreenAssistWindowPolicy.FLAG_ALT_FOCUSABLE_IM) shouldBe 0
                (editing and ScreenAssistWindowPolicy.FLAG_NOT_TOUCH_MODAL) shouldBe ScreenAssistWindowPolicy.FLAG_NOT_TOUCH_MODAL
                (editing and 0x00000100) shouldBe 0x00000100
            }

            then("idle restores non-focusable and non-touch-modal and never sets ALT_FOCUSABLE_IM") {
                val idle = ScreenAssistWindowPolicy.idleFlags(ScreenAssistWindowPolicy.FLAG_ALT_FOCUSABLE_IM)
                (idle and ScreenAssistWindowPolicy.FLAG_NOT_FOCUSABLE) shouldBe ScreenAssistWindowPolicy.FLAG_NOT_FOCUSABLE
                (idle and ScreenAssistWindowPolicy.FLAG_NOT_TOUCH_MODAL) shouldBe ScreenAssistWindowPolicy.FLAG_NOT_TOUCH_MODAL
                (idle and ScreenAssistWindowPolicy.FLAG_ALT_FOCUSABLE_IM) shouldBe 0
            }

            then("prompt imeOptions forbid extract/fullscreen UI and never set personalized-learning opt-out") {
                val opts = ScreenAssistWindowPolicy.promptImeOptions()
                (opts and ScreenAssistWindowPolicy.IME_FLAG_NO_FULLSCREEN) shouldBe ScreenAssistWindowPolicy.IME_FLAG_NO_FULLSCREEN
                (opts and ScreenAssistWindowPolicy.IME_FLAG_NO_EXTRACT_UI) shouldBe ScreenAssistWindowPolicy.IME_FLAG_NO_EXTRACT_UI
                (opts and ScreenAssistWindowPolicy.IME_FLAG_NO_PERSONALIZED_LEARNING) shouldBe 0
            }
        }

        given("panel placement avoids keyboard rectangle in portrait and landscape") {
            then("extreme full-width keyboard leaves panel non-overlapping and inside display bounds") {
                val kb = PolicyRect(0, 107, 2313, 1080)
                val r = ScreenAssistWindowPolicy.placePanel(
                    ScreenAssistWindowPolicy.PlacementRequest(
                        screenW = 2313,
                        screenH = 1080,
                        safeTop = 0,
                        safeBottom = 24,
                        margin = 20,
                        gap = 20,
                        preferredPortraitW = 980,
                        preferredLandscapeW = 820,
                        preferredMaxH = 1040,
                        minSideW = 520,
                        minRegionH = 360,
                        keyboard = kb,
                        isLandscape = true,
                    ),
                )
                r.overlaps(kb) shouldBe false
                (r.width >= 200) shouldBe true
                (r.left >= 0 && r.right <= 2313 && r.top >= 0 && r.bottom <= 1080) shouldBe true
            }

            then("landscape floating keyboard leaves full-height side strip panel and portrait bottom panel avoids overlap") {
                val floatKb = PolicyRect(900, 330, 2380, 1050)
                val land = ScreenAssistWindowPolicy.placePanel(
                    ScreenAssistWindowPolicy.PlacementRequest(
                        screenW = 2400,
                        screenH = 1080,
                        safeTop = 0,
                        safeBottom = 24,
                        margin = 24,
                        gap = 24,
                        preferredPortraitW = 1000,
                        preferredLandscapeW = 820,
                        preferredMaxH = 1030,
                        minSideW = 600,
                        minRegionH = 400,
                        keyboard = floatKb,
                        isLandscape = true,
                    ),
                )
                land.overlaps(floatKb) shouldBe false
                (land.right <= floatKb.left) shouldBe true
                (land.height >= 900) shouldBe true
                (land.width >= 600) shouldBe true

                val portKb = PolicyRect(0, 1350, 1080, 2400)
                val port = ScreenAssistWindowPolicy.placePanel(
                    ScreenAssistWindowPolicy.PlacementRequest(
                        screenW = 1080,
                        screenH = 2400,
                        safeTop = 106,
                        safeBottom = 0,
                        margin = 24,
                        gap = 24,
                        preferredPortraitW = 1032,
                        preferredLandscapeW = 820,
                        preferredMaxH = 1150,
                        minSideW = 600,
                        minRegionH = 400,
                        keyboard = portKb,
                        isLandscape = false,
                    ),
                )
                port.overlaps(portKb) shouldBe false
                (port.bottom <= portKb.top) shouldBe true
            }

            then("no keyboard uses bounded centered panel") {
                val p = ScreenAssistWindowPolicy.placePanel(
                    ScreenAssistWindowPolicy.PlacementRequest(
                        2400, 1080, 0, 24, 24, 24, 1000, 820, 900, 600, 400, null, true,
                    ),
                )
                (p.left >= 0 && p.right <= 2400 && p.top >= 0 && p.bottom <= 1080) shouldBe true
            }
        }

        given("prompt input session state machine and bubble auto-collapse guard") {
            then("open auto-edits, keyboard hide/collapse restores idle flags, cancel closes and bumps seq") {
                val s0 = PromptSessionState()
                s0.windowFlags shouldBe ScreenAssistWindowPolicy.idleFlags(0)
                val s1 = PromptSessionReducer.open(s0)
                s1.editing shouldBe true
                (s1.windowFlags and ScreenAssistWindowPolicy.FLAG_NOT_FOCUSABLE) shouldBe 0
                s1.seq shouldBe (s0.seq + 1L)

                val s2 = PromptSessionReducer.keyboardHidden(s1)
                s2.phase shouldBe PromptPhase.IDLE
                (s2.windowFlags and ScreenAssistWindowPolicy.FLAG_NOT_FOCUSABLE) shouldNotBe 0

                val s3 = PromptSessionReducer.promptTapped(s2)
                s3.editing shouldBe true
                val s4 = PromptSessionReducer.requestStarted(s3)
                s4.requestInFlight shouldBe true
                val s5 = PromptSessionReducer.requestFinished(s4)
                s5.requestInFlight shouldBe false
                s5.phase shouldBe PromptPhase.IDLE
                val s6 = PromptSessionReducer.closed(s5)
                s6.panelOpen shouldBe false
                s6.seq shouldBe (s5.seq + 1L)
            }

            then("bubble auto-collapse is blocked while panel open, editing or request in flight") {
                val openState = PromptSessionReducer.open(PromptSessionState())
                PromptSessionReducer.shouldAutoCollapseBubble(openState) shouldBe false
                val idleWithPanel = PromptSessionReducer.keyboardHidden(openState)
                PromptSessionReducer.shouldAutoCollapseBubble(idleWithPanel) shouldBe false
                val closedNoRequest = PromptSessionReducer.closed(openState)
                PromptSessionReducer.shouldAutoCollapseBubble(closedNoRequest) shouldBe true
                PromptSessionReducer.shouldAutoCollapseBubble(closedNoRequest.copy(requestInFlight = true)) shouldBe false
            }
        }
    })
