/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.keyboard

import android.view.KeyEvent
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import java.io.File

class CtrlTabLogicTest :
    BehaviorSpec({
        given("CtrlTabLogic latch and combination state machine") {
            then("short Ctrl tap latches without producing text; Ctrl+C emits real META_CTRL_ON key sequence then clears latch") {
                val latched = CtrlTabLogic.onCtrlTap(CtrlTabState())
                latched.latched shouldBe true
                CtrlTabLogic.canInterceptCombo(latched, actionCommand = "", actionCode = KeyEvent.KEYCODE_C, isModifierKey = false) shouldBe true
                // Ctrl commands themselves are never intercepted by generic combo handler
                CtrlTabLogic.canInterceptCombo(latched, actionCommand = "ctrl_key_tap", actionCode = 9999, isModifierKey = false) shouldBe false

                val combo = CtrlTabLogic.onCtrlCombo(latched, KeyEvent.KEYCODE_C, shiftActive = false)
                combo.executed shouldBe true
                combo.nextState.latched shouldBe false
                combo.steps.any { it.keyCode == KeyEvent.KEYCODE_C && it.metaState == KeyEvent.META_CTRL_ON && it.isDown } shouldBe true
                combo.steps.first().keyCode shouldBe KeyEvent.KEYCODE_CTRL_LEFT
                combo.steps.last().isDown shouldBe false
            }

            then("long Tab default sends plain KEYCODE_TAB without Ctrl") {
                val res = CtrlTabLogic.onTabLongPress(CtrlTabState(latched = false), shiftActive = false)
                res.steps.map { it.keyCode }.distinct() shouldBe listOf(KeyEvent.KEYCODE_TAB)
                res.steps.all { (it.metaState and KeyEvent.META_CTRL_ON) == 0 } shouldBe true
            }

            then("Ctrl latched then long-press same key sends Ctrl+Tab; with Shift also locked sends Ctrl+Shift+Tab and keeps Shift state") {
                val latched = CtrlTabState(latched = true)
                val r1 = CtrlTabLogic.onTabLongPress(latched, shiftActive = false)
                r1.steps.any { it.keyCode == KeyEvent.KEYCODE_TAB && (it.metaState and KeyEvent.META_CTRL_ON) != 0 } shouldBe true
                r1.steps.none { (it.metaState and KeyEvent.META_SHIFT_ON) != 0 } shouldBe true
                r1.nextState.latched shouldBe false

                val r2 = CtrlTabLogic.onTabLongPress(latched, shiftActive = true)
                r2.steps.any {
                    it.keyCode == KeyEvent.KEYCODE_TAB &&
                        (it.metaState and KeyEvent.META_CTRL_ON) != 0 &&
                        (it.metaState and KeyEvent.META_SHIFT_ON) != 0
                } shouldBe true
                r2.shiftRemainsActive shouldBe true
                r2.nextState.latched shouldBe false
            }

            then("Ctrl latch cleared on second tap, Back or session reset; non-combo commands do not swallow latch") {
                val twice = CtrlTabLogic.onCtrlTap(CtrlTabLogic.onCtrlTap(CtrlTabState()))
                twice.latched shouldBe false
                CtrlTabLogic.canInterceptCombo(CtrlTabState(latched = true), "input_undo", KeyEvent.KEYCODE_FUNCTION, false) shouldBe false
                val (s1, b1) = CtrlTabLogic.onBack(CtrlTabState(latched = true))
                s1.latched shouldBe false
                b1 shouldBe true
                CtrlTabLogic.onBack(s1).second shouldBe false
            }

            then("controller sends real sendKeyEvent KeyEvents to host (never clipboard copy or char text) and yaml/menu wiring intact") {
                val ctrlSrc = File("src/main/java/com/osfans/trime/ime/keyboard/CtrlKeyController.kt").readText()
                ctrlSrc.contains("ic.sendKeyEvent(") shouldBe true
                ctrlSrc.contains("clipboardManager") shouldBe false
                ctrlSrc.contains("commitText(") shouldBe false

                val yaml = File("src/main/assets/shared/trime.yaml").readText().replace("\r\n", "\n")
                val pre = yaml.substringBefore("\npreset_keyboards:\n")
                pre.contains("Ctrl_key: {label: Ctrl, command: ctrl_key_tap}") shouldBe true
                pre.contains("Tab_key: {label: Tab, command: tab_key_long}") shouldBe true

                val pkLines = yaml.substringAfter("\npreset_keyboards:\n").lines()
                fun blockOf(id: String): String {
                    val st = pkLines.indexOfFirst { it.trimEnd() == "  $id:" }
                    val en = ((st + 1) until pkLines.size).firstOrNull {
                        pkLines[it].startsWith("  ") && !pkLines[it].startsWith("    ") && pkLines[it].contains(":")
                    } ?: pkLines.size
                    return pkLines.subList(st, en).joinToString("\n")
                }
                for (name in listOf("default", "qwerty0", "qwerty_", "qwerty")) {
                    val block = blockOf(name)
                    block.contains("click: Ctrl_key, long_click: Tab_key") shouldBe true
                    block.contains("click: Keyboard_symbols") shouldBe false
                }
                blockOf("code").contains("Ctrl_key") shouldBe false
                val sw = File("src/main/java/com/osfans/trime/ime/switches/SwitchOptionWindow.kt").readText()
                sw.contains("SymbolsKeyboard") shouldBe true
                sw.contains("NumberKeyboard") shouldBe true
                sw.contains("ic_baseline_symbols_24") shouldBe true
                sw.contains("ic_baseline_number_24") shouldBe true
            }
        }
    })
