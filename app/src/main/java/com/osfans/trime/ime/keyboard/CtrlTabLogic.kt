/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.keyboard

import android.view.KeyEvent

data class KeyStep(
    val keyCode: Int,
    val metaState: Int,
    val isDown: Boolean,
)

data class CtrlTabState(
    val latched: Boolean = false,
)

data class CtrlComboResult(
    val nextState: CtrlTabState,
    val steps: List<KeyStep>,
    val executed: Boolean,
    val shiftRemainsActive: Boolean,
)

/** Pure Ctrl latch + Tab / combo state machine. Ctrl is one-shot latch for one combination and never produces text. */
object CtrlTabLogic {
    private val EXTRA_COMBO_CODES = setOf(
        KeyEvent.KEYCODE_TAB,
        KeyEvent.KEYCODE_SPACE,
        KeyEvent.KEYCODE_ENTER,
        KeyEvent.KEYCODE_DEL,
        KeyEvent.KEYCODE_FORWARD_DEL,
        KeyEvent.KEYCODE_MOVE_HOME,
        KeyEvent.KEYCODE_MOVE_END,
        KeyEvent.KEYCODE_PAGE_UP,
        KeyEvent.KEYCODE_PAGE_DOWN,
        KeyEvent.KEYCODE_LEFT_BRACKET,
        KeyEvent.KEYCODE_RIGHT_BRACKET,
        KeyEvent.KEYCODE_BACKSLASH,
        KeyEvent.KEYCODE_MINUS,
        KeyEvent.KEYCODE_EQUALS,
        KeyEvent.KEYCODE_SEMICOLON,
        KeyEvent.KEYCODE_APOSTROPHE,
        KeyEvent.KEYCODE_COMMA,
        KeyEvent.KEYCODE_PERIOD,
        KeyEvent.KEYCODE_SLASH,
        KeyEvent.KEYCODE_GRAVE,
    )

    fun onCtrlTap(s: CtrlTabState): CtrlTabState = CtrlTabState(latched = !s.latched)

    fun canInterceptCombo(s: CtrlTabState, actionCommand: String, actionCode: Int, isModifierKey: Boolean): Boolean {
        if (!s.latched || isModifierKey || actionCommand.isNotEmpty()) return false
        if (actionCode in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z) return true
        if (actionCode in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9) return true
        if (actionCode in KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_RIGHT) return true
        return actionCode in EXTRA_COMBO_CODES
    }

    private fun withCtrlKeySequence(targetKeyCode: Int, targetMeta: Int): List<KeyStep> {
        val targetOnlyMeta = targetMeta and KeyEvent.META_CTRL_ON.inv()
        return listOf(
            KeyStep(KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.META_CTRL_ON or targetOnlyMeta, isDown = true),
            KeyStep(targetKeyCode, targetMeta, isDown = true),
            KeyStep(targetKeyCode, targetMeta, isDown = false),
            KeyStep(KeyEvent.KEYCODE_CTRL_LEFT, targetOnlyMeta, isDown = false),
        )
    }

    /** Long press on the same Ctrl/Tab key: plain Tab by default (no Ctrl); Ctrl+Tab when latched; Ctrl+Shift+Tab when Shift active. */
    fun onTabLongPress(s: CtrlTabState, shiftActive: Boolean): CtrlComboResult {
        val meta = (if (s.latched) KeyEvent.META_CTRL_ON else 0) or (if (shiftActive) KeyEvent.META_SHIFT_ON else 0)
        val steps = if (s.latched) {
            withCtrlKeySequence(KeyEvent.KEYCODE_TAB, meta)
        } else {
            listOf(
                KeyStep(KeyEvent.KEYCODE_TAB, meta, isDown = true),
                KeyStep(KeyEvent.KEYCODE_TAB, meta, isDown = false),
            )
        }
        return CtrlComboResult(
            nextState = CtrlTabState(latched = false),
            steps = steps,
            executed = true,
            shiftRemainsActive = shiftActive,
        )
    }

    /** Sends Ctrl+key (e.g. Ctrl+C as real META_CTRL_ON key events to host/terminal, never a plain char or copy call). */
    fun onCtrlCombo(s: CtrlTabState, targetKeyCode: Int, shiftActive: Boolean): CtrlComboResult {
        if (!s.latched) return CtrlComboResult(s, emptyList(), executed = false, shiftRemainsActive = shiftActive)
        val meta = KeyEvent.META_CTRL_ON or (if (shiftActive) KeyEvent.META_SHIFT_ON else 0)
        return CtrlComboResult(
            nextState = CtrlTabState(latched = false),
            steps = withCtrlKeySequence(targetKeyCode, meta),
            executed = true,
            shiftRemainsActive = shiftActive,
        )
    }

    fun onBack(s: CtrlTabState): Pair<CtrlTabState, Boolean> = if (s.latched) Pair(CtrlTabState(latched = false), true) else Pair(s, false)
}
