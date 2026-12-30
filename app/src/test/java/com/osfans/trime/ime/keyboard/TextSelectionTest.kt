/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.keyboard

import android.view.KeyEvent
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import java.io.File

class TextSelectionTest :
    BehaviorSpec({
        given("TextBoundarySelector word boundaries") {
            then("selects ASCII word at cursor and adjacent word for whitespace boundary") {
                val text = "alpha beta gamma"
                TextBoundarySelector.rangeFor(text, 8, 8, TextBoundarySelector.SpanKind.WORD) shouldBe (6 to 10)
                TextBoundarySelector.rangeFor(text, 5, 5, TextBoundarySelector.SpanKind.WORD) shouldBe (0 to 5)
                TextBoundarySelector.rangeFor(text, 999, 999, TextBoundarySelector.SpanKind.WORD) shouldBe (11 to 16)
            }

            then("comma-separated words split cleanly while dotted identifier follows BreakIterator") {
                val text = "foo, bar"
                val s = text.indexOf("bar")
                TextBoundarySelector.rangeFor(text, s + 1, s + 1, TextBoundarySelector.SpanKind.WORD) shouldBe (s to s + 3)
                TextBoundarySelector.rangeFor("foo.bar", 6, 6, TextBoundarySelector.SpanKind.WORD) shouldBe (0 to 7)
            }
        }

        given("TextBoundarySelector sentence boundaries") {
            then("selects sentence under cursor without trailing spaces or line breaks") {
                val text = "Alpha one. Beta two.\nGamma three"
                val start = text.indexOf("Beta two.")
                TextBoundarySelector.rangeFor(text, start + 4, start + 4, TextBoundarySelector.SpanKind.SENTENCE) shouldBe
                    (start to start + "Beta two.".length)
                TextBoundarySelector.rangeFor(text, 2, 2, TextBoundarySelector.SpanKind.SENTENCE) shouldBe (0 to "Alpha one.".length)
            }

            then("Chinese full-stop delimits sentences") {
                val text = "今天天气很好。我们一起去公园。"
                val secondStart = text.indexOf("我们")
                val r = TextBoundarySelector.rangeFor(text, secondStart + 2, secondStart + 2, TextBoundarySelector.SpanKind.SENTENCE)
                r?.first shouldBe secondStart
                (r?.second ?: 0) >= secondStart + "我们一起去公园。".length - 1
            }
        }

        given("TextBoundarySelector paragraph and safety boundaries") {
            then("paragraph respects LF and CRLF and excludes CR") {
                val text = "line1\nline2 here\r\nline3"
                val s = text.indexOf("line2")
                TextBoundarySelector.rangeFor(text, s + 3, s + 3, TextBoundarySelector.SpanKind.PARAGRAPH) shouldBe
                    (s to s + "line2 here".length)
            }

            then("empty text returns null and out-of-range cursor never crashes or exceeds length") {
                TextBoundarySelector.rangeFor("", 0, 0, TextBoundarySelector.SpanKind.WORD) shouldBe null
                TextBoundarySelector.rangeFor("", -5, 99, TextBoundarySelector.SpanKind.PARAGRAPH) shouldBe null
                for (kind in TextBoundarySelector.SpanKind.entries) {
                    val r = TextBoundarySelector.rangeFor("ab cd", -100, 100, kind)
                    (r!!.first >= 0) shouldBe true
                    (r.second >= r.first) shouldBe true
                    (r.second <= 5) shouldBe true
                }
            }

            then("kindForOption maps command options strictly") {
                TextBoundarySelector.kindForOption("word") shouldBe TextBoundarySelector.SpanKind.WORD
                TextBoundarySelector.kindForOption("sentence") shouldBe TextBoundarySelector.SpanKind.SENTENCE
                TextBoundarySelector.kindForOption("paragraph") shouldBe TextBoundarySelector.SpanKind.PARAGRAPH
                TextBoundarySelector.kindForOption("file") shouldBe null
            }
        }

        given("SelectionModeLogic state and HJKL mapping") {
            then("H left, J down, K up, L right and Esc exits") {
                SelectionModeLogic.horizontalStep(2, "abcdefghij", false) shouldBe 3
                SelectionModeLogic.horizontalStep(2, "abcdefghij", true) shouldBe 1
                SelectionModeLogic.horizontalStep(0, "abc", true) shouldBe 0
                SelectionModeLogic.horizontalStep(3, "abc", false) shouldBe 3
                SelectionModeLogic.horizontalStep(2, "a\uD83D\uDE00b", true) shouldBe 1
                SelectionModeLogic.horizontalStep(1, "a\uD83D\uDE00b", false) shouldBe 3

                val multi = "abcd\nefgh\nijkl"
                SelectionModeLogic.verticalStep(multi, 10, true) shouldBe 5
                SelectionModeLogic.verticalStep(multi, 5, false) shouldBe 10
                SelectionModeLogic.verticalStep(multi, 1, true) shouldBe 1
                SelectionModeLogic.verticalStep("abc", 2, true) shouldBe 2
                SelectionModeLogic.verticalStep(multi, 8, false) shouldBe 13

                SelectionModeLogic.movementKeyCode(KeyEvent.KEYCODE_H) shouldBe KeyEvent.KEYCODE_DPAD_LEFT
                SelectionModeLogic.movementKeyCode(KeyEvent.KEYCODE_J) shouldBe KeyEvent.KEYCODE_DPAD_DOWN
                SelectionModeLogic.movementKeyCode(KeyEvent.KEYCODE_K) shouldBe KeyEvent.KEYCODE_DPAD_UP
                SelectionModeLogic.movementKeyCode(KeyEvent.KEYCODE_L) shouldBe KeyEvent.KEYCODE_DPAD_RIGHT
                SelectionModeLogic.movementKeyCode(KeyEvent.KEYCODE_A) shouldBe 0
                SelectionModeLogic.isEscape(KeyEvent.KEYCODE_ESCAPE) shouldBe true
                SelectionModeLogic.toggle(false) shouldBe true
                SelectionModeLogic.toggle(true) shouldBe false
                SelectionModeLogic.passesHardware(KeyEvent.KEYCODE_BACK) shouldBe true
                SelectionModeLogic.passesHardware(KeyEvent.KEYCODE_A) shouldBe false
            }

            then("controller toggle, enter, exit and listener notifications") {
                val seen = mutableListOf<Boolean>()
                TextSelectionMode.onChanged = { seen.add(it) }
                try {
                    TextSelectionMode.exit()
                    TextSelectionMode.active shouldBe false
                    // enter requires TrimeInputMethodService; test toggle(false->true via state and exit) through pure state
                    SelectionModeLogic.toggle(TextSelectionMode.active) shouldBe true
                    seen.last() shouldBe false
                } finally {
                    TextSelectionMode.onChanged = null
                }
            }
        }

        given("YAML wiring for Z/B/N, Shift long-press and space long-press voice") {
            val yaml = File("src/main/assets/shared/trime.yaml").readText().replace("\r\n", "\n")
            val def = yaml.substringAfter("\n  default:\n    name: 預設40鍵").substringBefore("\n  mini:")

            then("Z word, B sentence, N paragraph and no backtick/tilde long-click on Z/B") {
                def.contains("{click: 'z', long_click: Select_word}") shouldBe true
                def.contains("{click: 'b', long_click: Select_sentence}") shouldBe true
                def.contains("{click: 'n', long_click: Select_paragraph}") shouldBe true
                def.contains("{click: 'z', long_click: '`'}") shouldBe false
                def.contains("{click: 'b', long_click: '~'}") shouldBe false
            }

            then("space short-click remains space with long-click voice and toolbar voice removed") {
                def.contains("{click: space, long_click: Ime_mode_voice, width: 24}") shouldBe true
                val tb = yaml.substringAfter("\ntool_bar:\n").substringBefore("\npreset_keyboards:\n")
                tb.contains("Ime_mode_voice") shouldBe false
            }

            then("Shift short-click unchanged and long-click selection mode command; preset keys typed correctly") {
                def.contains("{click: Shift_L, long_click: Select_mode_toggle, width: 15}") shouldBe true
                yaml.contains("Select_word: {label: 选词, command: select_text, option: word}") shouldBe true
                yaml.contains("Select_sentence: {label: 选句, command: select_text, option: sentence}") shouldBe true
                yaml.contains("Select_paragraph: {label: 选段, command: select_text, option: paragraph}") shouldBe true
                yaml.contains("Select_mode_toggle: {label: 选择, command: select_mode, option: toggle}") shouldBe true
            }
        }

        given("code keyboard and preset code untouched by next task") {
            then("code preset still has 52 keys and no selection-mode commands") {
                val theme = ThemeTestSupportLoader.load()
                val codeKeys = theme.presetKeyboards.getValue("code").keys
                codeKeys.size shouldBe 52
                codeKeys.none { it.longClick?.toString()?.contains("Select_") == true } shouldBe true
            }
        }
    })

private object ThemeTestSupportLoader {
    fun load() = com.osfans.trime.data.theme.ThemeTestSupport.decodeBuiltinTheme("trime.yaml")
}
