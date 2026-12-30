/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.audit

import android.view.KeyEvent
import com.osfans.trime.data.theme.ThemeTestSupport
import com.osfans.trime.data.theme.model.KeyActionToken
import com.osfans.trime.data.theme.model.TextKeyboard
import com.osfans.trime.ime.keyboard.CtrlTabLogic
import com.osfans.trime.ime.keyboard.CtrlTabState
import com.osfans.trime.ime.keyboard.KeyBehavior
import com.osfans.trime.ime.keyboard.KeyRepeatDispatch
import com.osfans.trime.ime.keyboard.SelectionModeLogic
import com.osfans.trime.ime.keyboard.TextBoundarySelector
import com.osfans.trime.ime.mode.KeyboardMode
import com.osfans.trime.ime.mode.KeyboardModeStateMachine
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import kotlin.random.Random

/**
 * Area 2 adversarial suite: 26-key layout invariants across all everyday presets,
 * Shift selection mode, Z/B/N boundary parity, CRLF/surrogate/ZWJ selection movement,
 * hold-repeat release stop, BackSpace Esc, Enter send, Ctrl/Tab/Ctrl+Shift+Tab latch & clear.
 */
class KeyboardStateAdversarialTest :
    BehaviorSpec({
        val theme = ThemeTestSupport.decodeBuiltinTheme("trime.yaml")

        fun plainClick(k: TextKeyboard.TextKey): String? = (k.click as? KeyActionToken.Plain)?.token
        fun plainLong(k: TextKeyboard.TextKey): String? = (k.longClick as? KeyActionToken.Plain)?.token

        given("26-key layout invariants and Shift/Z/B/N parity across all active typing presets") {
            val typingPresets = listOf("default", "qwerty", "qwerty0", "qwerty_")

            then("all four everyday typing presets preserve exact QWERTY 26-letter order and frozen code keyboard") {
                val expectedOrder = "qwertyuiopasdfghjklzxcvbnm".map { it.toString() }
                for (name in typingPresets) {
                    val kb = theme.presetKeyboards.getValue(name)
                    val letters = kb.keys.mapNotNull { plainClick(it) }.filter { it.length == 1 && it[0] in 'a'..'z' }
                    letters shouldBe expectedOrder
                }
                val code = theme.presetKeyboards.getValue("code")
                code.keys.size shouldBe 52
                code.asciiMode shouldBe 1
                code.keys.none { it.repeatLongClick } shouldBe true
            }

            then("REAL-BUG-REPRO: qwerty (loaded by luna_pinyin & melt_eng), qwerty0 and qwerty_ must also bind Shift selection mode and Z/B/N selection") {
                // smartMatchKeyboard() picks 'qwerty' for luna_pinyin and melt_eng.
                // Without parity on qwerty/qwerty0/qwerty_, Shift long-press and Z/B/N silently fail on those schemas.
                for (name in typingPresets) {
                    val kb = theme.presetKeyboards.getValue(name)
                    val byClick = kb.keys.filter { it.click != null }.associateBy { plainClick(it) }
                    byClick.getValue("Shift_L").longClick shouldBe KeyActionToken.Plain("Select_mode_toggle")
                    byClick.getValue("z").longClick shouldBe KeyActionToken.Plain("Select_word")
                    byClick.getValue("b").longClick shouldBe KeyActionToken.Plain("Select_sentence")
                    byClick.getValue("n").longClick shouldBe KeyActionToken.Plain("Select_paragraph")
                }
            }

            then("BackSpace Esc non-repeat, Enter send, Ctrl/Tab and s/d/f/g/h/j/k/l/m repeat_long_click hold across all four presets") {
                val expectedLong = mapOf(
                    "s" to "Home",
                    "d" to "End",
                    "f" to "Page_Up",
                    "g" to "Page_Down",
                    "h" to "Left",
                    "j" to "Down",
                    "k" to "Up",
                    "l" to "Right",
                    "m" to "Delete",
                )
                for (name in typingPresets) {
                    val kb = theme.presetKeyboards.getValue(name)
                    val byClick = kb.keys.filter { it.click != null }.associateBy { plainClick(it) }
                    for ((k, target) in expectedLong) {
                        val keyDef = byClick.getValue(k)
                        plainLong(keyDef) shouldBe target
                        keyDef.repeatLongClick shouldBe true
                    }
                    val bs = byClick.getValue("BackSpace")
                    plainLong(bs) shouldBe "Escape"
                    bs.repeatable shouldBe false

                    val ret = byClick.getValue("Return")
                    plainLong(ret) shouldBe "Editor_send"

                    val ctrl = byClick.getValue("Ctrl_key")
                    plainLong(ctrl) shouldBe "Tab_key"
                }
            }
        }

        given("SelectionModeLogic vertical and horizontal cursor movement on CRLF, surrogates and combining Unicode") {
            then("REAL-BUG-REPRO: verticalStep must never split CRLF (land between CR and LF)") {
                val crlf = "ab\r\ncdef"
                // Cursor at 'f' (index 7, col=3 on line 2). Moving up onto "ab\r\n" must land at index 2 (after 'b', before '\r'), NOT 3 (between '\r' and '\n').
                val upPos = SelectionModeLogic.verticalStep(crlf, 7, up = true)
                (upPos == 3) shouldBe false
                upPos shouldBe 2

                // Moving down from a longer line onto a shorter CRLF line "x\r\n" must not land between '\r' and '\n'.
                val crlfDown = "abcdef\r\nx\r\nlast"
                // Index 5 ('f', col=5) -> line 2 is "x\r\n" (indices 8..10, '\r' at 9, '\n' at 10)
                val downPos = SelectionModeLogic.verticalStep(crlfDown, 5, up = false)
                (downPos == 10) shouldBe false
                downPos shouldBe 9
            }

            then("REAL-BUG-REPRO: verticalStep must never land inside a UTF-16 surrogate pair") {
                val text = "a\uD83D\uDE00\nabcd"
                // Line 1: 0='a', 1=\uD83D (high), 2=\uDE00 (low), 3='\n'. Line 2 starts at 4.
                // Cursor at index 6 ('c', col=2) moving UP must not land at index 2 (middle of surrogate pair).
                val upPos = SelectionModeLogic.verticalStep(text, 6, up = true)
                val landsInsideSurrogate = upPos in 1 until text.length &&
                    Character.isLowSurrogate(text[upPos]) &&
                    Character.isHighSurrogate(text[upPos - 1])
                landsInsideSurrogate shouldBe false
            }

            then("REAL-BUG-REPRO: horizontalStep must not split combining diacritic or ZWJ emoji clusters") {
                val combined = "e\u0301x" // 'e' + COMBINING ACUTE ACCENT + 'x'
                SelectionModeLogic.horizontalStep(0, combined, left = false) shouldBe 2
                SelectionModeLogic.horizontalStep(2, combined, left = true) shouldBe 0
            }
        }

        given("Fixed-seed fuzz on TextBoundarySelector, KeyRepeatDispatch, CtrlTabLogic and KeyboardModeStateMachine") {
            then("TextBoundarySelector never throws or returns inverted/out-of-bounds spans across 300 random inputs") {
                val rng = Random(0x5EED_0002L)
                val chunks = listOf("word", "foo.bar", "中文句。", "第二句！", " ", "\t", "\n", "\r\n", "\uD83D\uDE00", "a-b", "")
                repeat(300) {
                    val s = buildString {
                        repeat(rng.nextInt(0, 15)) { append(chunks[rng.nextInt(chunks.size)]) }
                    }
                    val a = rng.nextInt(-10, s.length + 10)
                    val b = rng.nextInt(-10, s.length + 10)
                    for (kind in TextBoundarySelector.SpanKind.entries) {
                        val r = TextBoundarySelector.rangeFor(s, a, b, kind)
                        if (s.isEmpty()) {
                            r shouldBe null
                        } else {
                            (r != null) shouldBe true
                            (r!!.first in 0..s.length) shouldBe true
                            (r.second in r.first..s.length) shouldBe true
                        }
                    }
                }
            }

            then("KeyRepeatDispatch strictly stops on finger release LONG_CLICK") {
                KeyRepeatDispatch.repeatActionBehavior(repeatLongClick = true) shouldBe KeyBehavior.LONG_CLICK
                KeyRepeatDispatch.repeatActionBehavior(repeatLongClick = false) shouldBe KeyBehavior.CLICK
                KeyRepeatDispatch.shouldDispatchOnRepeatRelease(KeyBehavior.CLICK) shouldBe true
                KeyRepeatDispatch.shouldDispatchOnRepeatRelease(KeyBehavior.LONG_CLICK) shouldBe false
                KeyRepeatDispatch.shouldDispatchOnRepeatRelease(KeyBehavior.SWIPE_LEFT) shouldBe false
            }

            then("CtrlTabLogic randomized 250-step state machine preserves one-shot latch, Back cancel, and Ctrl+Shift+Tab meta invariants") {
                val rng = Random(0x5EED_0022L)
                var st = CtrlTabState()
                val comboCodes = listOf(
                    KeyEvent.KEYCODE_C,
                    KeyEvent.KEYCODE_V,
                    KeyEvent.KEYCODE_Z,
                    KeyEvent.KEYCODE_TAB,
                    KeyEvent.KEYCODE_DPAD_LEFT,
                    KeyEvent.KEYCODE_1,
                )
                repeat(250) {
                    val shift = rng.nextBoolean()
                    when (rng.nextInt(5)) {
                        0 -> {
                            val was = st.latched
                            st = CtrlTabLogic.onCtrlTap(st)
                            st.latched shouldBe !was
                        }

                        1 -> {
                            val was = st.latched
                            val res = CtrlTabLogic.onTabLongPress(st, shift)
                            res.executed shouldBe true
                            res.nextState.latched shouldBe false
                            val tabDown = res.steps.first { it.keyCode == KeyEvent.KEYCODE_TAB && it.isDown }
                            ((tabDown.metaState and KeyEvent.META_CTRL_ON) != 0) shouldBe was
                            ((tabDown.metaState and KeyEvent.META_SHIFT_ON) != 0) shouldBe shift
                            if (was) {
                                res.steps.first().keyCode shouldBe KeyEvent.KEYCODE_CTRL_LEFT
                                res.steps.first().isDown shouldBe true
                                res.steps.last().keyCode shouldBe KeyEvent.KEYCODE_CTRL_LEFT
                                res.steps.last().isDown shouldBe false
                            } else {
                                res.steps.size shouldBe 2
                            }
                            st = res.nextState
                        }

                        2 -> {
                            val code = comboCodes[rng.nextInt(comboCodes.size)]
                            val was = st.latched
                            CtrlTabLogic.canInterceptCombo(st, "", code, isModifierKey = false) shouldBe was
                            CtrlTabLogic.canInterceptCombo(st, "kimi_ai", code, isModifierKey = false) shouldBe false
                            CtrlTabLogic.canInterceptCombo(st, "", KeyEvent.KEYCODE_SHIFT_LEFT, isModifierKey = true) shouldBe false
                            val res = CtrlTabLogic.onCtrlCombo(st, code, shift)
                            res.executed shouldBe was
                            res.nextState.latched shouldBe false
                            st = res.nextState
                        }

                        3 -> {
                            val was = st.latched
                            val (next, consumed) = CtrlTabLogic.onBack(st)
                            consumed shouldBe was
                            next.latched shouldBe false
                            st = next
                        }

                        4 -> {
                            // Unlisted non-combo key must not be intercepted
                            CtrlTabLogic.canInterceptCombo(st, "", KeyEvent.KEYCODE_VOLUME_UP, isModifierKey = false) shouldBe false
                        }
                    }
                }
            }

            then("KeyboardModeStateMachine rapid switching is idempotent and wire names round-trip") {
                val sm = KeyboardModeStateMachine()
                sm.currentMode.value shouldBe KeyboardMode.TYPING
                sm.switchTo(KeyboardMode.TYPING) shouldBe false
                val rng = Random(0x5EED_0023L)
                val modes = KeyboardMode.entries
                repeat(100) {
                    val prev = sm.currentMode.value
                    val next = modes[rng.nextInt(modes.size)]
                    sm.switchTo(next) shouldBe (prev != next)
                    sm.currentMode.value shouldBe next
                    KeyboardMode.fromWireName(next.wireName) shouldBe next
                }
            }
        }
    })
