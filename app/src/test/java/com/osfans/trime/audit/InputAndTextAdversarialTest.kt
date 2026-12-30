/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.audit

import com.osfans.trime.ime.ai.TextApplyOnceGuard
import com.osfans.trime.ime.ai.TextEditPlan
import com.osfans.trime.ime.ai.TextEditPlanner
import com.osfans.trime.ime.ai.TextSnapshot
import com.osfans.trime.ime.input.InputUndoLogic
import com.osfans.trime.ime.input.InputUndoRunner
import com.osfans.trime.ime.input.UndoHost
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlin.random.Random

/**
 * Area 1 adversarial suite: Input & text boundaries, Unicode/emoji/combining marks,
 * reversed selections, host external mutations, null IC, undo unsupported & double-apply guards.
 */
class InputAndTextAdversarialTest :
    BehaviorSpec({
        given("Reversed selection (selectionStart > selectionEnd) on TextSnapshot and TextEditPlanner") {
            then("REAL-BUG-REPRO: backwards selection must target only the selected span, never silently overwrite full text") {
                val snap = TextSnapshot(
                    fullText = "keep-prefix TARGET keep-suffix",
                    selectionStart = 18,
                    selectionEnd = 12,
                )
                // Android ExtractedText/InputConnection allows backwards selection where start > end.
                snap.hasValidSelection() shouldBe true
                snap.promptText() shouldBe "TARGET"
                val plan = TextEditPlanner.planReplace(snap, snap.fullText, "REPLACED")
                val rep = plan.shouldBeInstanceOf<TextEditPlan.Replace>()
                rep.start shouldBe 12
                rep.end shouldBe 18
                rep.newCursor shouldBe 12 + "REPLACED".length
            }

            then("REAL-BUG-REPRO: InputUndoLogic.buildSnapshot must normalize reversed selection so undo restores accurately") {
                val before = "keep-prefix TARGET keep-suffix"
                // Replacing backwards selection (18..12) actually produces "keep-prefix X keep-suffix"
                val actualAfter = "keep-prefix X keep-suffix"
                val snap = InputUndoLogic.buildSnapshot(before, selStart = 18, selEnd = 12, replacement = "X", label = "AI 替换")
                snap?.expectedAfterText shouldBe actualAfter
                InputUndoLogic.canRestoreSnapshot(actualAfter, snap) shouldBe true
            }
        }

        given("Fixed-seed property/fuzz stress on TextEditPlanner & InputUndoLogic with Unicode, emoji, combining marks and long strings") {
            then("deterministic fuzz over 250 mixed ASCII/CJK/ZWJ-emoji/combining/CRLF inputs preserves span invariants") {
                val rng = Random(0x5EED_0001L)
                val alphabet = listOf(
                    "a",
                    "Z",
                    "0",
                    " ",
                    "\n",
                    "\r\n",
                    "中",
                    "文",
                    "e\u0301",
                    "\uD83D\uDE00",
                    "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67\u200D\uD83D\uDC66",
                    "\uD83C\uDDE8\uD83C\uDDF3",
                )
                repeat(250) {
                    val lenTokens = rng.nextInt(1, 30)
                    val full = buildString {
                        repeat(lenTokens) { append(alphabet[rng.nextInt(alphabet.size)]) }
                    }
                    val a = rng.nextInt(0, full.length + 1)
                    val b = rng.nextInt(0, full.length + 1)
                    val lo = minOf(a, b)
                    val hi = maxOf(a, b)
                    val snap = TextSnapshot(full, lo, hi)
                    val replacement = "OK_${rng.nextInt(100)}"
                    val plan = TextEditPlanner.planReplace(snap, full, replacement)
                    if (full.isNotEmpty()) {
                        val rep = plan.shouldBeInstanceOf<TextEditPlan.Replace>()
                        (rep.start in 0..full.length) shouldBe true
                        (rep.end in rep.start..full.length) shouldBe true
                        rep.newCursor shouldBe rep.start + replacement.length

                        val undoSnap = InputUndoLogic.buildSnapshot(full, rep.start, rep.end, replacement, "fuzz")
                        val after = InputUndoLogic.textAfterSpanEdit(full, rep.start, rep.end, replacement)
                        if (after != full && full.length <= InputUndoLogic.MAX_UNDO_TEXT_CHARS && after.length <= InputUndoLogic.MAX_UNDO_TEXT_CHARS) {
                            InputUndoLogic.canRestoreSnapshot(after, undoSnap) shouldBe true
                            InputUndoLogic.canRestoreSnapshot("$after!", undoSnap) shouldBe false
                        }
                    }
                    val ins = TextEditPlanner.planAppend(full, rng.nextInt(-50, full.length + 50), replacement)
                        .shouldBeInstanceOf<TextEditPlan.Insert>()
                    (ins.position in 0..full.length) shouldBe true
                    ins.newCursor shouldBe ins.position + replacement.length
                }
            }

            then("overlong inputs (> MAX_UNDO_TEXT_CHARS) cleanly decline snapshot without OOM or crash") {
                val huge = "字".repeat(InputUndoLogic.MAX_UNDO_TEXT_CHARS + 1)
                InputUndoLogic.buildSnapshot(huge, 0, 1, "x", "huge") shouldBe null
                val atBoundary = "a".repeat(InputUndoLogic.MAX_UNDO_TEXT_CHARS)
                InputUndoLogic.buildSnapshot(atBoundary, atBoundary.length, atBoundary.length, "b", "overflow") shouldBe null
                val shrinking = InputUndoLogic.buildSnapshot(atBoundary, 0, 10, "b", "shrink")
                (shrinking != null) shouldBe true
            }
        }

        given("InputUndoRunner edge cases: null IC, external mutation, unsupported undo, partial write and rapid commits") {
            then("null InputConnection never throws and reports unavailable") {
                val statuses = mutableListOf<String>()
                val host = object : UndoHost {
                    override fun readText(): Triple<String, Int, Int>? = null
                    override fun trySystemUndo() {}
                    override fun replaceWholeText(expectedCurrent: String, newText: String, selStart: Int, selEnd: Int): Boolean = false
                    override fun notifyStatus(message: String) {
                        statuses.add(message)
                    }
                }
                val runner = InputUndoRunner(host)
                runner.recordSnapshot("abc", 3, 3, "def", "时间插入")
                runner.undo() shouldBe false
                statuses.last() shouldContain "无输入框"
            }

            then("external host text mutation blocks snapshot restore and does not touch text") {
                var current = "hello 2026-12-30"
                var replaceCalls = 0
                val host = object : UndoHost {
                    override fun readText() = Triple(current, current.length, current.length)
                    override fun trySystemUndo() {}
                    override fun replaceWholeText(expectedCurrent: String, newText: String, selStart: Int, selEnd: Int): Boolean {
                        replaceCalls++
                        current = newText
                        return true
                    }

                    override fun notifyStatus(message: String) {}
                }
                val runner = InputUndoRunner(host)
                runner.recordSnapshot("hello ", 6, 6, "2026-12-30", "时间插入")
                current = "hello 2026-12-30 [external edit]"
                runner.undo() shouldBe false
                replaceCalls shouldBe 0
                runner.lastStatus shouldContain "外部改动"
            }

            then("editor rejecting write or failing readback verification never falsely reports undo success") {
                val current = "before+added"
                val host = object : UndoHost {
                    override fun readText() = Triple(current, current.length, current.length)
                    override fun trySystemUndo() {}
                    override fun replaceWholeText(expectedCurrent: String, newText: String, selStart: Int, selEnd: Int): Boolean {
                        // Editor returns true but text did NOT actually change
                        return true
                    }

                    override fun notifyStatus(message: String) {}
                }
                val runner = InputUndoRunner(host)
                runner.recordSnapshot("before", 6, 6, "+added", "AI 追加")
                runner.undo() shouldBe false
                runner.lastStatus shouldContain "不假报成功"
            }

            then("TextApplyOnceGuard prevents duplicate rapid submissions across concurrent attempts and resets cleanly") {
                val guard = TextApplyOnceGuard()
                var appliedCount = 0
                repeat(20) {
                    if (guard.tryMarkApplied()) appliedCount++
                }
                appliedCount shouldBe 1
                guard.applied shouldBe true
                guard.reset()
                guard.applied shouldBe false
                guard.tryMarkApplied() shouldBe true
            }
        }
    })
