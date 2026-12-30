/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.floating

import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe

class FloatingKeyboardPolicyTest :
    BehaviorSpec({
        given("floating mode decision across fullscreen, landscape, screen-assist and manual override") {
            then("auto floats in immersive fullscreen and landscape screen-assist editing, exits fullscreen to bottom") {
                val auto = FloatingKeyboardPolicy.MODE_AUTO
                FloatingKeyboardPolicy.shouldFloat(
                    FloatingKeyboardPolicy.SessionInput(auto, isLandscape = true, isImmersive = true, screenAssistEditing = false, manualOverride = null),
                ) shouldBe true
                FloatingKeyboardPolicy.shouldFloat(
                    FloatingKeyboardPolicy.SessionInput(auto, isLandscape = false, isImmersive = true, screenAssistEditing = false, manualOverride = null),
                ) shouldBe true
                FloatingKeyboardPolicy.shouldFloat(
                    FloatingKeyboardPolicy.SessionInput(auto, isLandscape = true, isImmersive = false, screenAssistEditing = true, manualOverride = null),
                ) shouldBe true
                FloatingKeyboardPolicy.shouldFloat(
                    FloatingKeyboardPolicy.SessionInput(auto, isLandscape = true, isImmersive = false, screenAssistEditing = false, manualOverride = null),
                ) shouldBe false
                FloatingKeyboardPolicy.shouldFloat(
                    FloatingKeyboardPolicy.SessionInput(auto, isLandscape = false, isImmersive = false, screenAssistEditing = false, manualOverride = null),
                ) shouldBe false
            }

            then("manual override and explicit mode settings win over auto detection") {
                FloatingKeyboardPolicy.shouldFloat(
                    FloatingKeyboardPolicy.SessionInput(FloatingKeyboardPolicy.MODE_AUTO, true, true, false, manualOverride = false),
                ) shouldBe false
                FloatingKeyboardPolicy.shouldFloat(
                    FloatingKeyboardPolicy.SessionInput(FloatingKeyboardPolicy.MODE_BOTTOM, false, false, false, manualOverride = true),
                ) shouldBe true
                FloatingKeyboardPolicy.shouldFloat(
                    FloatingKeyboardPolicy.SessionInput(FloatingKeyboardPolicy.MODE_FLOAT, false, false, false, null),
                ) shouldBe true
                FloatingKeyboardPolicy.shouldFloat(
                    FloatingKeyboardPolicy.SessionInput(FloatingKeyboardPolicy.MODE_BOTTOM, true, true, true, null),
                ) shouldBe false
            }
        }

        given("floating size and persisted position per orientation") {
            then("floating width is always strictly smaller than full screen width") {
                val landW = FloatingKeyboardPolicy.floatingWidth(2400, 1080)
                val portW = FloatingKeyboardPolicy.floatingWidth(1080, 2400)
                (landW < 2400) shouldBe true
                (portW < 1080) shouldBe true
                (landW / 2400.0 > 0.5) shouldBe true
            }

            then("position restores saved coordinates per orientation and clamps out-of-bounds values") {
                val p1 = FloatingKeyboardPolicy.defaultPosition(2400, 1080, 1488, 700, 36, 120, 250)
                p1 shouldBe PolicyPoint(120, 250)
                val p2 = FloatingKeyboardPolicy.defaultPosition(1080, 2400, 1015, 1300, 36, -1, -1)
                (p2.x >= 0 && p2.x + 1015 <= 1080) shouldBe true
                (p2.y >= 0 && p2.y + 1300 <= 2400) shouldBe true

                val rotated = FloatingKeyboardPolicy.clampPosition(2100, 1500, 1015, 1300, 1080, 2400)
                rotated.x shouldBe (1080 - 1015)
                rotated.y shouldBe (2400 - 1300)
                val offLeft = FloatingKeyboardPolicy.clampPosition(-400, -900, 1015, 1300, 1080, 2400)
                offLeft shouldBe PolicyPoint(0, 0)
            }

            then("near-edge drag snaps to side while center stays put") {
                FloatingKeyboardPolicy.snapX(10, 1488, 2400, 90) shouldBe 0
                FloatingKeyboardPolicy.snapX(2280, 1488, 2400, 90) shouldBe (2400 - 1488)
                FloatingKeyboardPolicy.snapX(400, 1488, 2400, 90) shouldBe 400
                FloatingKeyboardPolicy.dockX(FloatingKeyboardPolicy.SIDE_LEFT, 1488, 2400) shouldBe 0
                FloatingKeyboardPolicy.dockX(FloatingKeyboardPolicy.SIDE_RIGHT, 1488, 2400) shouldBe (2400 - 1488)
            }
        }

        given("rect overlap helper") {
            then("disjoint rects do not overlap and touching edges do not count as overlap") {
                val a = PolicyRect(0, 0, 100, 100)
                a.overlaps(PolicyRect(100, 0, 200, 100)) shouldBe false
                a.overlaps(PolicyRect(99, 0, 200, 100)) shouldBe true
                a.width shouldNotBe 0
            }
        }
    })
