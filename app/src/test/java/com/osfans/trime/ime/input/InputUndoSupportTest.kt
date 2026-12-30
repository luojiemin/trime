/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.input

import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe

private class FakeUndoHost(var text: String, var systemUndoWorks: Boolean = false) : UndoHost {
    var cursor: Int = text.length
    var messages: MutableList<String> = mutableListOf()
    var allowReplace: Boolean = true
    var systemUndoCalls: Int = 0

    override fun readText(): Triple<String, Int, Int>? = Triple(text, cursor.coerceIn(0, text.length), cursor.coerceIn(0, text.length))

    override fun trySystemUndo() {
        systemUndoCalls++
        if (systemUndoWorks && text.isNotEmpty()) {
            text = text.dropLast(1)
        }
    }

    override fun replaceWholeText(expectedCurrent: String, newText: String, selStart: Int, selEnd: Int): Boolean {
        if (!allowReplace || text != expectedCurrent) return false
        text = newText
        cursor = selEnd
        return true
    }

    override fun notifyStatus(message: String) {
        messages.add(message)
    }
}

class InputUndoSupportTest :
    BehaviorSpec({
        given("InputUndoLogic snapshot builder") {
            then("computes expected after text for span replace and rejects no-op or oversized snapshots") {
                InputUndoLogic.textAfterSpanEdit("hello world", 0, 5, "hi") shouldBe "hi world"
                InputUndoLogic.buildSnapshot("abc", 0, 3, "abc", "noop") shouldBe null
                InputUndoLogic.buildSnapshot("x".repeat(40000), 0, 1, "y", "big") shouldBe null
                val snap = InputUndoLogic.buildSnapshot("你好", 2, 2, "时间插入", "时间插入")!!
                snap.expectedAfterText shouldBe "你好时间插入"
                snap.selStart shouldBe 2
                snap.selEnd shouldBe 2
            }
        }

        given("InputUndoRunner") {
            then("system undo taking effect is used first and clears snapshot") {
                val host = FakeUndoHost("originalABC", systemUndoWorks = true)
                val runner = InputUndoRunner(host)
                runner.recordSnapshot("original", 0, 8, "ABC", "AI 追加")
                runner.undo() shouldBe true
                host.text shouldBe "originalAB"
                runner.lastStatus shouldBe "已执行系统撤回"
                host.messages.last() shouldBe "已执行系统撤回"
            }

            then("unsupported host undo falls back to exact Trime snapshot restore once and verifies field") {
                val host = FakeUndoHost("hello2026", systemUndoWorks = false)
                val runner = InputUndoRunner(host)
                runner.recordSnapshot("hello", 5, 5, "2026", "时间插入")
                runner.undo() shouldBe true
                host.text shouldBe "hello"
                runner.lastStatus shouldBe "已撤回上次时间插入"

                // Second undo must not repeat or fake success
                runner.undo() shouldBe false
                host.text shouldBe "hello"
                runner.lastStatus shouldBe "当前输入框不支持撤回（未改动文字）"
            }

            then("refuses snapshot restore when field changed externally after snapshot") {
                val host = FakeUndoHost("typed later by user", systemUndoWorks = false)
                val runner = InputUndoRunner(host)
                runner.recordSnapshot("initial", 0, 7, "inserted", "AI 替换")
                runner.undo() shouldBe false
                host.text shouldBe "typed later by user"
                runner.lastStatus shouldBe "输入框文字已被外部改动，跳过快照撤回（未改动文字）"
            }

            then("reports failure when editor does not confirm restored text instead of claiming success") {
                val host = FakeUndoHost("abcXYZ", systemUndoWorks = false)
                host.allowReplace = false
                val runner = InputUndoRunner(host)
                runner.recordSnapshot("abc", 3, 3, "XYZ", "AI 替换")
                runner.undo() shouldBe false
                host.text shouldBe "abcXYZ"
                runner.lastStatus shouldBe "撤回失败：编辑器未确认恢复（不假报成功）"
            }
        }
    })
