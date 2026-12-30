/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.keyboard

import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import java.io.File

class KeyboardRepeatAndSendYamlTest :
    BehaviorSpec({
        given("KeyRepeatDispatch") {
            then("repeat long-click keys dispatch LONG_CLICK and release UP event does not fire extra tick") {
                KeyRepeatDispatch.repeatActionBehavior(true) shouldBe KeyBehavior.LONG_CLICK
                KeyRepeatDispatch.repeatActionBehavior(false) shouldBe KeyBehavior.CLICK
                KeyRepeatDispatch.shouldDispatchOnRepeatRelease(KeyBehavior.CLICK) shouldBe true
                KeyRepeatDispatch.shouldDispatchOnRepeatRelease(KeyBehavior.LONG_CLICK) shouldBe false
            }
        }

        given("four everyday typing presets") {
            val yaml = File("src/main/assets/shared/trime.yaml").readText().replace("\r\n", "\n")
            val pk = yaml.substringAfter("\npreset_keyboards:\n")
            fun blockOf(id: String): String {
                val lines = pk.lines()
                val start = lines.indexOfFirst { it.trimEnd() == "  $id:" }
                val end = ((start + 1) until lines.size).firstOrNull {
                    lines[it].startsWith("  ") && !lines[it].startsWith("    ") && lines[it].contains(":")
                } ?: lines.size
                return lines.subList(start, end).joinToString("\n")
            }

            then("s/d/f/g/h/j/k/l/m bind expected long actions with repeat_long_click and BackSpace Escape non-repeat") {
                val expected = mapOf(
                    "'s'" to "Home",
                    "'d'" to "End",
                    "'f'" to "Page_Up",
                    "'g'" to "Page_Down",
                    "'h'" to "Left",
                    "'j'" to "Down",
                    "'k'" to "Up",
                    "'l'" to "Right",
                    "'m'" to "Delete",
                )
                for (preset in listOf("default", "qwerty0", "qwerty_", "qwerty")) {
                    val b = blockOf(preset)
                    for ((click, long) in expected) {
                        val line = b.lines().first { it.contains("click: $click,") || it.contains("click: $click}") }
                        line.contains("long_click: $long") shouldBe true
                        line.contains("repeat_long_click: true") shouldBe true
                    }
                    val bsLine = b.lines().first { it.contains("click: BackSpace") }
                    bsLine.contains("long_click: Escape") shouldBe true
                    bsLine.contains("repeatable: false") shouldBe true

                    val spaceLine = b.lines().first { it.contains("click: space") }
                    spaceLine.contains("label_symbol: ic@microphone") shouldBe true
                    spaceLine.contains("key_text_offset_y: 0") shouldBe true
                    spaceLine.contains("long_click: Space_hold_voice") shouldBe true

                    val retLine = b.lines().first { it.contains("click: Return") }
                    retLine.contains("long_click: Editor_send") shouldBe true
                    retLine.contains("click: Return") shouldBe true
                    retLine.contains("CommitComment") shouldBe false
                }
            }

            then("Enter Editor_send preset is label 发送 and host command; code preset remains frozen") {
                yaml.contains("Editor_send: {label: 发送, command: editor_send}") shouldBe true
                val code = blockOf("code")
                code.contains("Editor_send") shouldBe false
                code.contains("CommitComment") shouldBe false
                code.contains("repeat_long_click") shouldBe false
                code.contains("Escape") shouldBe true
            }

            then("toolbar has compact vector undo button configurable and preserves time long-press and AskAI") {
                yaml.contains("Toolbar_undo: {label: 撤回, command: input_undo}") shouldBe true
                val tb = yaml.substringAfter("\ntool_bar:\n").substringBefore("\npreset_keyboards:\n")
                tb.contains("action: Toolbar_undo") shouldBe true
                tb.contains("size: [32, 32]") shouldBe true
                tb.contains("style: \"ic@undo\"") shouldBe true
                tb.contains("long_press_action: Cycle_time_format") shouldBe true
                tb.contains("action: Kimi_ask") shouldBe true
                tb.contains("action: Ime_mode_typing") shouldBe true
            }
        }
    })
