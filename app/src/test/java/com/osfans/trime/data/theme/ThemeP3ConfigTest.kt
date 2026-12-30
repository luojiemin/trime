/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.data.theme

import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import java.io.File

class ThemeP3ConfigTest :
    BehaviorSpec({
        val theme = ThemeTestSupport.decodeBuiltinTheme("trime.yaml")

        given("the P3 toolbar and Kimi preset commands") {
            then("polish and ask buttons resolve to kimi_ai command options") {
                theme.toolBar.buttons.size shouldBe 8
                val actions = theme.toolBar.buttons.map { it.action }.toSet()
                setOf("Kimi_polish", "Kimi_ask", "Toolbar_clipboard", "Toolbar_undo", "Ime_mode_typing", "Ime_mode_code", "Ime_mode_todo", "Insert_time")
                    .all { it in actions } shouldBe true
                ("Ime_mode_voice" in actions) shouldBe false

                val polish = theme.presetKeys.getValue("Kimi_polish")
                polish.command shouldBe "kimi_ai"
                polish.option shouldBe "polish"
                polish.label shouldBe "润色"

                val ask = theme.presetKeys.getValue("Kimi_ask")
                ask.command shouldBe "kimi_ai"
                ask.option shouldBe "ask"
                ask.label shouldBe "问AI"
            }
        }

        given("Todo toolbar short/long press and simplified OB entry without three-button bar") {
            then("Ime_mode_todo short press still opens todo mode and long press routes to ob_action inbox save") {
                val todoBtn = theme.toolBar.buttons.first { it.action == "Ime_mode_todo" }
                todoBtn.longPressAction shouldBe "Ob_save_todo"

                val todoPreset = theme.presetKeys.getValue("Ime_mode_todo")
                todoPreset.command shouldBe "ime_mode"
                todoPreset.option shouldBe "todo"

                val saveTodo = theme.presetKeys.getValue("Ob_save_todo")
                saveTodo.command shouldBe "ob_action"
                saveTodo.option shouldBe "todo"

                val otherButtons = theme.toolBar.buttons.filter { it.action != "Ime_mode_todo" }
                otherButtons.filter { it.longPressAction.isNotEmpty() }.map { it.action to it.longPressAction } shouldBe
                    listOf("Insert_time" to "Cycle_time_format")
            }

            then("P4 bottom bar and InputView contain no dispatchBar or three-button logic and Todo panel has save-daily action") {
                val p4Bottom = File("src/main/java/com/osfans/trime/ime/p4/P4BottomBar.kt").readText()
                val p4Controller = File("src/main/java/com/osfans/trime/ime/p4/P4DispatchController.kt").readText()
                val inputView = File("src/main/java/com/osfans/trime/ime/core/InputView.kt").readText()
                val todoWindow = File("src/main/java/com/osfans/trime/ime/mode/TodoWindow.kt").readText()

                listOf(p4Bottom, p4Controller, inputView).forEach { src ->
                    src.contains("dispatchBar") shouldBe false
                    src.contains("onSendApp") shouldBe false
                    src.contains("onSendAi") shouldBe false
                    src.contains("发应用") shouldBe false
                }
                p4Bottom.contains("发AI") shouldBe false
                p4Bottom.contains("存OB") shouldBe false
                p4Bottom.contains("marqueeView") shouldBe true
                todoWindow.contains("\"存日记\"") shouldBe true
                todoWindow.contains("p4DispatchController.saveDailyNote()") shouldBe true
                p4Controller.contains("saveTodo()") shouldBe true
            }
        }
    })
