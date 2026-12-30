/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.ai

import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf

class TextEditPlannerTest :
    BehaviorSpec({
        given("text snapshots with or without selection") {
            then("prompt text and target span follow selection then fall back to full text") {
                val full = TextSnapshot("你好世界", 2, 2)
                full.targetSpan() shouldBe (0 to 4)
                full.promptText() shouldBe "你好世界"

                val selected = TextSnapshot("你好世界", 0, 2)
                selected.targetSpan() shouldBe (0 to 2)
                selected.promptText() shouldBe "你好"
            }
        }

        given("replacement plans") {
            `when`("input text is unchanged and replacement is non-blank") {
                then("full text replacement yields exact span and cursor") {
                    val snap = TextSnapshot("旧句子", 3, 3)
                    val plan = TextEditPlanner.planReplace(snap, "旧句子", "新的句子内容")
                    plan shouldBe TextEditPlan.Replace(0, 3, "新的句子内容", 6)
                }

                then("selection replacement only replaces the selected span") {
                    val snap = TextSnapshot("保留头-选区-保留尾", 4, 6)
                    val plan = TextEditPlanner.planReplace(snap, "保留头-选区-保留尾", "替换词")
                    plan shouldBe TextEditPlan.Replace(4, 6, "替换词", 7)
                }
            }

            `when`("replacement is empty or field changed mid-request") {
                then("plans are rejected without touching text") {
                    val snap = TextSnapshot("原文", 0, 0)
                    TextEditPlanner.planReplace(snap, "原文", "")
                        .shouldBeInstanceOf<TextEditPlan.Rejected>()
                    TextEditPlanner.planReplace(snap, "原文", "   ")
                        .shouldBeInstanceOf<TextEditPlan.Rejected>()
                    TextEditPlanner.planReplace(snap, "原文已被用户改动", "润色后")
                        .shouldBeInstanceOf<TextEditPlan.Rejected>()
                    TextEditPlanner.planReplace(TextSnapshot("", 0, 0), "", "内容")
                        .shouldBeInstanceOf<TextEditPlan.Rejected>()
                }
            }
        }

        given("append plans and single-apply guard") {
            then("append inserts once at collapsed cursor and guard blocks repeats") {
                TextEditPlanner.planAppend("abcd", 2, "新") shouldBe TextEditPlan.Insert(2, "新", 3)
                TextEditPlanner.planAppend("abcd", 99, "尾") shouldBe TextEditPlan.Insert(4, "尾", 5)
                TextEditPlanner.planAppend("abcd", 1, " ")
                    .shouldBeInstanceOf<TextEditPlan.Rejected>()

                val guard = TextApplyOnceGuard()
                guard.applied shouldBe false
                guard.tryMarkApplied() shouldBe true
                guard.applied shouldBe true
                guard.tryMarkApplied() shouldBe false
                guard.reset()
                guard.applied shouldBe false
                guard.tryMarkApplied() shouldBe true
            }
        }
    })
