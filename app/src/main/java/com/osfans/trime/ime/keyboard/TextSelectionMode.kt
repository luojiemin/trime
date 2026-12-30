/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.keyboard

import android.view.KeyEvent
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import com.osfans.trime.ime.core.TrimeInputMethodService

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
        val p = pos.coerceIn(0, text.length)
        if (left) {
            if (p <= 0) return 0
            val prev = p - 1
            if (prev > 0 && Character.isLowSurrogate(text[prev]) && Character.isHighSurrogate(text[prev - 1])) return prev - 1
            return prev
        }
        if (p >= text.length) return text.length
        val next = p + 1
        if (next < text.length && Character.isHighSurrogate(text[p]) && Character.isLowSurrogate(text[next])) return p + 2
        return next
    }

    fun verticalStep(text: CharSequence, pos: Int, up: Boolean): Int {
        val p = pos.coerceIn(0, text.length)
        val s = text.toString()
        val curStart = if (p == 0) 0 else (s.lastIndexOf('\n', p - 1).let { if (it < 0) 0 else it + 1 })
        val col = (p - curStart).coerceAtLeast(0)
        if (up) {
            if (curStart <= 0 || s.lastIndexOf('\n', (p - 1).coerceAtLeast(0)) < 0) return p
            val prevLineEnd = curStart - 1
            val prevStart = if (prevLineEnd == 0) 0 else (s.lastIndexOf('\n', prevLineEnd - 1).let { if (it < 0) 0 else it + 1 })
            val prevLen = (prevLineEnd - prevStart).coerceAtLeast(0)
            return prevStart + col.coerceAtMost(prevLen)
        } else {
            val curEndIdx = s.indexOf('\n', p)
            if (curEndIdx < 0) return p
            val nextStart = curEndIdx + 1
            val nextEndIdx = s.indexOf('\n', nextStart).let { if (it < 0) s.length else it }
            val nextLen = (nextEndIdx - nextStart).coerceAtLeast(0)
            return nextStart + col.coerceAtMost(nextLen)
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
        val curAnchor = anchorPos ?: before.first.coerceIn(0, text.length)
        val curActive = activePos ?: before.second.coerceIn(0, text.length)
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
