/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.mode

import com.osfans.trime.ime.keyboard.TimeInsertFormat
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe

class KeyboardModeTest :
    BehaviorSpec({
        given("the four-mode state machine") {
            `when`("it starts") {
                then("it starts in typing mode and resolves wire names") {
                    KeyboardModeStateMachine().currentMode.value shouldBe KeyboardMode.TYPING
                    KeyboardMode.fromWireName("typing") shouldBe KeyboardMode.TYPING
                    KeyboardMode.fromWireName("CODE") shouldBe KeyboardMode.CODE
                    KeyboardMode.fromWireName("voice") shouldBe KeyboardMode.VOICE
                    KeyboardMode.fromWireName("todo") shouldBe KeyboardMode.TODO
                    KeyboardMode.fromWireName("unknown") shouldBe null
                }
            }

            `when`("switching across all four modes") {
                then("modes are mutually exclusive and idempotent") {
                    val machine = KeyboardModeStateMachine()
                    machine.switchTo(KeyboardMode.CODE) shouldBe true
                    machine.currentMode.value shouldBe KeyboardMode.CODE
                    machine.switchTo(KeyboardMode.CODE) shouldBe false
                    machine.switchTo(KeyboardMode.VOICE) shouldBe true
                    machine.currentMode.value shouldBe KeyboardMode.VOICE
                    machine.switchTo(KeyboardMode.TODO) shouldBe true
                    machine.currentMode.value shouldBe KeyboardMode.TODO
                    machine.switchTo(KeyboardMode.TYPING) shouldBe true
                    machine.currentMode.value shouldBe KeyboardMode.TYPING
                }
            }

            `when`("mode buttons expose stable theme action tokens") {
                then("each mode maps back from its action token") {
                    KeyboardMode.entries.forEach { mode ->
                        mode.actionToken.removePrefix("Ime_mode_") shouldBe mode.wireName
                    }
                }
            }
        }

        given("the time insert format cycle") {
            `when`("long press cycles formats") {
                then("it visits date-time, pure date, seconds, then wraps around") {
                    TimeInsertFormat.DATE_TIME_MINUTE.next() shouldBe TimeInsertFormat.DATE_ONLY
                    TimeInsertFormat.DATE_ONLY.next() shouldBe TimeInsertFormat.DATE_TIME_SECOND
                    TimeInsertFormat.DATE_TIME_SECOND.next() shouldBe TimeInsertFormat.DATE_TIME_MINUTE
                    TimeInsertFormat.DATE_ONLY.pattern shouldBe "yyyy-MM-dd"
                    TimeInsertFormat.DATE_TIME_SECOND.pattern shouldBe "yyyy-MM-dd HH:mm:ss"
                }
            }
        }
    })
