/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.screenassist

import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe

class BubbleDockPolicyTest :
    BehaviorSpec({
        given("edge exposure fraction settings") {
            then("default is one third and optional half is supported") {
                BubbleDockPolicy.exposeFraction("third") shouldBe (1f / 3f)
                BubbleDockPolicy.exposeFraction("unknown") shouldBe (1f / 3f)
                BubbleDockPolicy.exposeFraction("half") shouldBe 0.5f
                val size = 150
                val wThird = BubbleDockPolicy.visibleWidth(size, "third")
                val wHalf = BubbleDockPolicy.visibleWidth(size, "half")
                wThird shouldBe 50
                wHalf shouldBe 75
            }
        }

        given("drag to left or right edge docks partially off-screen with mirrored visibility") {
            then("left dock exposes rightmost 1/3 on screen; right dock exposes leftmost 1/3") {
                val size = 150
                val vis = BubbleDockPolicy.visibleWidth(size, "third")
                val left = BubbleDockPolicy.onDragRelease(4, 400, size, vis, 1080, 2400, 90, 80, 60)
                left.collapsed shouldBe true
                left.side shouldBe BubbleDockPolicy.SIDE_LEFT
                left.x shouldBe -(size - vis)
                val leftVisiblePx = (left.x + size).coerceAtMost(1080) - left.x.coerceAtLeast(0)
                leftVisiblePx shouldBe vis

                val right = BubbleDockPolicy.onDragRelease(1070, 400, size, vis, 1080, 2400, 90, 80, 60)
                right.collapsed shouldBe true
                right.side shouldBe BubbleDockPolicy.SIDE_RIGHT
                right.x shouldBe (1080 - vis)
                val rightVisiblePx = (right.x + size).coerceAtMost(1080) - right.x.coerceAtLeast(0)
                rightVisiblePx shouldBe vis
            }

            then("center release stays expanded and clamped inside screen") {
                val mid = BubbleDockPolicy.onDragRelease(450, 900, 150, 50, 1080, 2400, 90, 80, 60)
                mid.collapsed shouldBe false
                mid.side shouldBe BubbleDockPolicy.SIDE_NONE
                (mid.x >= 0 && mid.x + 150 <= 1080) shouldBe true
            }
        }

        given("expand-then-open click sequence and rotation bounds") {
            then("first click expands, second opens") {
                BubbleDockPolicy.onExpandedClick(true) shouldBe "expand"
                BubbleDockPolicy.onExpandedClick(false) shouldBe "open"
            }

            then("rotation recomputes docked x for new width and clamps y so bubble never disappears") {
                val size = 150
                val vis = 50
                val rightCollapsed = BubbleDockPolicy.BubblePlacement(1030, 2300, BubbleDockPolicy.SIDE_RIGHT, true)
                val afterRotate = BubbleDockPolicy.correctForDisplay(rightCollapsed, size, vis, 2400, 1080, 90, 40)
                afterRotate.x shouldBe (2400 - vis)
                (afterRotate.y >= 90 && afterRotate.y + size <= 1080 - 40) shouldBe true

                val leftCollapsed = rightCollapsed.copy(x = -100, y = -500, side = BubbleDockPolicy.SIDE_LEFT)
                val afterLeftRotate = BubbleDockPolicy.correctForDisplay(leftCollapsed, size, vis, 1080, 2400, 90, 80)
                afterLeftRotate.x shouldBe -(size - vis)
                afterLeftRotate.y shouldBe 90
            }
        }
    })
