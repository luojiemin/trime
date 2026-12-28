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
                code.keys.size shouldBe 48
                code.keys.filter { it.click !is KeyActionToken.Plain && it.click !is KeyActionToken.Inline }.size shouldBe 0
            }

            then("brackets, backslash, quote and dollar commits decode literally") {
                val commits = code.keys.mapNotNull { (it.click as? KeyActionToken.Inline)?.commit }.toSet()
                setOf("{", "}", "[", "]", "\\", "\"", "'", "$", "#", "`", "\t", " ").all { it in commits } shouldBe true
                "\\".length shouldBe 1
            }
        }

        given("the P2 toolbar entries") {
            then("four mode buttons and the time button resolve to commands") {
                val actions = theme.toolBar.buttons.map { it.action }.toSet()
                setOf("Ime_mode_typing", "Ime_mode_code", "Ime_mode_voice", "Ime_mode_todo", "Insert_time").all { it in actions } shouldBe true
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
