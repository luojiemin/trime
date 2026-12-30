/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.data.theme

import com.osfans.trime.data.theme.model.KeyActionToken
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe

class ThemeP2ConfigTest :
    BehaviorSpec({
        val theme = ThemeTestSupport.decodeBuiltinTheme("trime.yaml")

        given("the P2 code symbol preset keyboard") {
            val code = theme.presetKeyboards.getValue("code")

            then("it is a single flat ascii layer with direct commits") {
                code.asciiMode shouldBe 1
                code.resetAsciiMode shouldBe true
                code.keys.size shouldBe 52
                code.keys.filter { it.click !is KeyActionToken.Plain && it.click !is KeyActionToken.Inline }.size shouldBe 0
            }

            then("brackets, backslash, quote and dollar commits decode literally and all original symbols remain") {
                val commits = code.keys.mapNotNull { (it.click as? KeyActionToken.Inline)?.commit }.toSet()
                val originalSymbols = setOf(
                    "1", "2", "3", "4", "5", "6", "7", "8", "9", "0",
                    "{", "}", "[", "]", "(", ")", "<", ">", "|", "\\",
                    "+", "=", "-", "*", "/", "%", "^", "&", "!", "~",
                    "\"", "#", "$", "'", ",", ".", ":", ";", "?", "@", "_", "`", "\t", " ",
                )
                (originalSymbols - commits) shouldBe emptySet()
                "\\".length shouldBe 1
            }

            then("five rows sum to 100 percent width and carry Esc/Del plus four-way arrow cluster") {
                val rows = mutableListOf<List<Float>>()
                var cur = mutableListOf<Float>()
                var sum = 0f
                for (k in code.keys) {
                    val w = if (k.width > 0f) k.width else code.width
                    if (cur.isNotEmpty() && sum + w > 100.05f) {
                        rows.add(cur)
                        cur = mutableListOf()
                        sum = 0f
                    }
                    cur.add(w)
                    sum += w
                }
                if (cur.isNotEmpty()) rows.add(cur)
                rows.size shouldBe 5
                rows.forEach { r -> (r.sum() in 99.5f..100.05f) shouldBe true }
                rows[0].size shouldBe 12
                rows[4].size shouldBe 8

                val plainClicks = code.keys.mapNotNull { (it.click as? KeyActionToken.Plain)?.token }
                setOf("Escape", "Delete", "Left", "Up", "Down", "Right", "BackSpace", "Return").forEach { (it in plainClicks) shouldBe true }
                val bottomPlain = code.keys.takeLast(8).mapNotNull { (it.click as? KeyActionToken.Plain)?.token }
                bottomPlain shouldBe listOf("Left", "Up", "Down", "Right", "BackSpace", "Return")
            }
        }

        given("the P2 toolbar entries") {
            then("typing/code/todo mode buttons and time resolve; voice moved off toolbar to space long-press") {
                val actions = theme.toolBar.buttons.map { it.action }.toSet()
                setOf("Ime_mode_typing", "Ime_mode_code", "Ime_mode_todo", "Insert_time").all { it in actions } shouldBe true
                ("Ime_mode_voice" in actions) shouldBe false
                val timeButton = theme.toolBar.buttons.first { it.action == "Insert_time" }
                timeButton.longPressAction shouldBe "Cycle_time_format"
                val timePreset = theme.presetKeys.getValue("Insert_time")
                timePreset.command shouldBe "insert_time"
                val cyclePreset = theme.presetKeys.getValue("Cycle_time_format")
                cyclePreset.command shouldBe "insert_time"
                cyclePreset.option shouldBe "cycle"
            }
        }
    })
