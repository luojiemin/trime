/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.keyboard

import android.view.KeyEvent
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import com.osfans.trime.ime.core.TrimeInputMethodService
import java.text.BreakIterator

object SelectionModeLogic {
    fun toggle(active: Boolean): Boolean = !active

    /** Returns Android dpad keycode for H/J/K/L (left/down/up/right), or 0 for non-movement keys. */
    fun movementKeyCode(keyCode: Int, textHint: String = ""): Int = when {
        keyCode == KeyEvent.KEYCODE_DPAD_LEFT ||
            keyCode == KeyEvent.KEYCODE_H || textHint.equals("h", ignoreCase = true) -> KeyEvent.KEYCODE_DPAD_LEFT

        keyCode == KeyEvent.KEYCODE_DPAD_DOWN ||
            keyCode == KeyEvent.KEYCODE_J || textHint.equals("j", ignoreCase = true) -> KeyEvent.KEYCODE_DPAD_DOWN

        keyCode == KeyEvent.KEYCODE_DPAD_UP ||
            keyCode == KeyEvent.KEYCODE_K || textHint.equals("k", ignoreCase = true) -> KeyEvent.KEYCODE_DPAD_UP

        keyCode == KeyEvent.KEYCODE_DPAD_RIGHT ||
            keyCode == KeyEvent.KEYCODE_L || textHint.equals("l", ignoreCase = true) -> KeyEvent.KEYCODE_DPAD_RIGHT

        else -> 0
    }

    fun isEscape(keyCode: Int): Boolean = keyCode == KeyEvent.KEYCODE_ESCAPE

    fun isShiftKey(keyCode: Int): Boolean = keyCode == KeyEvent.KEYCODE_SHIFT_LEFT || keyCode == KeyEvent.KEYCODE_SHIFT_RIGHT

    /** Hardware keys allowed to pass without side effects while selection mode is active. */
    fun passesHardware(keyCode: Int): Boolean = isShiftKey(keyCode) || keyCode == KeyEvent.KEYCODE_BACK || keyCode in KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_RIGHT

    fun horizontalStep(pos: Int, text: CharSequence, left: Boolean): Int {
        val s = text.toString()
        val p = pos.coerceIn(0, s.length)
        if (s.isEmpty()) return 0
        val bi = BreakIterator.getCharacterInstance()
        bi.setText(s)
        return if (left) {
            if (p <= 0) return 0
            val prev = bi.preceding(p)
            if (prev == BreakIterator.DONE) 0 else prev
        } else {
            if (p >= s.length) return s.length
            val next = bi.following(p)
            if (next == BreakIterator.DONE) s.length else next
        }
    }

    private fun alignOffSurrogateMidpoint(s: String, pos: Int): Int {
        val clamped = pos.coerceIn(0, s.length)
        return if (clamped in 1 until s.length &&
            Character.isLowSurrogate(s[clamped]) &&
            Character.isHighSurrogate(s[clamped - 1])
        ) {
            clamped - 1
        } else {
            clamped
        }
    }

    fun verticalStep(text: CharSequence, pos: Int, up: Boolean): Int {
        val p = pos.coerceIn(0, text.length)
        val s = text.toString()
        val curStart = if (p == 0) 0 else (s.lastIndexOf('\n', p - 1).let { if (it < 0) 0 else it + 1 })
        val col = (p - curStart).coerceAtLeast(0)
        if (up) {
            if (curStart <= 0 || s.lastIndexOf('\n', (p - 1).coerceAtLeast(0)) < 0) return p
            var prevLineEnd = curStart - 1
            if (prevLineEnd > 0 && s[prevLineEnd - 1] == '\r') prevLineEnd--
            val prevStart = if (curStart - 1 == 0) 0 else (s.lastIndexOf('\n', curStart - 2).let { if (it < 0) 0 else it + 1 })
            val prevLen = (prevLineEnd - prevStart).coerceAtLeast(0)
            return alignOffSurrogateMidpoint(s, prevStart + col.coerceAtMost(prevLen))
        } else {
            val curEndIdx = s.indexOf('\n', p)
            if (curEndIdx < 0) return p
            val nextStart = curEndIdx + 1
            var nextEndIdx = s.indexOf('\n', nextStart).let { if (it < 0) s.length else it }
            if (nextEndIdx > nextStart && s[nextEndIdx - 1] == '\r') nextEndIdx--
            val nextLen = (nextEndIdx - nextStart).coerceAtLeast(0)
            return alignOffSurrogateMidpoint(s, nextStart + col.coerceAtMost(nextLen))
        }
    }
}

object TextSelectionMode {
    var active: Boolean = false
        private set

    var onChanged: ((Boolean) -> Unit)? = null

    private var anchorPos: Int? = null
    private var activePos: Int? = null

    fun toggle(service: TrimeInputMethodService) {
        if (active) exit() else enter(service)
    }

    fun enter(service: TrimeInputMethodService) {
        service.finishCompositionForTextEdit()
        anchorPos = null
        activePos = null
        active = true
        onChanged?.invoke(true)
    }

    fun exit() {
        anchorPos = null
        activePos = null
        active = false
        onChanged?.invoke(false)
    }

    /** Extends selection via InputConnection.setSelection with tracked anchor/active ends. */
    fun sendShiftMove(service: TrimeInputMethodService, dpadKeyCode: Int) {
        val ic: InputConnection = service.currentInputConnection ?: return
        val before = readSelection(ic) ?: return
        applyMove(ic, dpadKeyCode, before)
    }

    private fun applyMove(ic: InputConnection, dpadKeyCode: Int, before: Pair<Int, Int>) {
        val text = try {
            ic.getExtractedText(ExtractedTextRequest(), 0)?.text?.toString()
        } catch (_: Exception) {
            null
        } ?: ""
        if (text.isEmpty()) return
        val curAnchor = (anchorPos ?: before.first).coerceIn(0, text.length)
        val curActive = (activePos ?: before.second).coerceIn(0, text.length)
        val newActive = when (dpadKeyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> SelectionModeLogic.horizontalStep(curActive, text, true)
            KeyEvent.KEYCODE_DPAD_RIGHT -> SelectionModeLogic.horizontalStep(curActive, text, false)
            KeyEvent.KEYCODE_DPAD_UP -> SelectionModeLogic.verticalStep(text, curActive, true)
            KeyEvent.KEYCODE_DPAD_DOWN -> SelectionModeLogic.verticalStep(text, curActive, false)
            else -> curActive
        }.coerceIn(0, text.length)
        anchorPos = curAnchor
        activePos = newActive
        ic.setSelection(minOf(curAnchor, newActive), maxOf(curAnchor, newActive))
    }

    private fun readSelection(ic: InputConnection): Pair<Int, Int>? = try {
        val et = ic.getExtractedText(ExtractedTextRequest(), 0)
        if (et != null) Pair(et.selectionStart, et.selectionEnd) else null
    } catch (_: Exception) {
        null
    }

    fun handleHardwareDown(service: TrimeInputMethodService, keyCode: Int): Boolean {
        if (SelectionModeLogic.isEscape(keyCode)) {
            exit()
            return true
        }
        val move = SelectionModeLogic.movementKeyCode(keyCode)
        if (move != 0) {
            sendShiftMove(service, move)
            return true
        }
        return !SelectionModeLogic.passesHardware(keyCode)
    }
}
