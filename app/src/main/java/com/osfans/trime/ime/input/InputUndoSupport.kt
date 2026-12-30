/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.input

import android.view.KeyEvent
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import com.osfans.trime.ime.core.TrimeInputMethodService
import com.osfans.trime.util.toast

interface UndoHost {
    fun readText(): Triple<String, Int, Int>?

    fun trySystemUndo()

    fun replaceWholeText(expectedCurrent: String, newText: String, selStart: Int, selEnd: Int): Boolean

    fun notifyStatus(message: String)
}

data class InputUndoSnapshot(
    val beforeText: String,
    val selStart: Int,
    val selEnd: Int,
    val expectedAfterText: String,
    val label: String,
)

object InputUndoLogic {
    const val MAX_UNDO_TEXT_CHARS = 32768

    fun textAfterSpanEdit(fullText: String, start: Int, end: Int, replacement: String): String {
        val lo = minOf(start, end).coerceIn(0, fullText.length)
        val hi = maxOf(start, end).coerceIn(lo, fullText.length)
        return fullText.substring(0, lo) + replacement + fullText.substring(hi)
    }

    fun buildSnapshot(beforeText: String, selStart: Int, selEnd: Int, replacement: String, label: String): InputUndoSnapshot? {
        if (beforeText.length > MAX_UNDO_TEXT_CHARS) return null
        val s = minOf(selStart, selEnd).coerceIn(0, beforeText.length)
        val e = maxOf(selStart, selEnd).coerceIn(s, beforeText.length)
        val after = textAfterSpanEdit(beforeText, s, e, replacement)
        if (after == beforeText || after.length > MAX_UNDO_TEXT_CHARS) return null
        return InputUndoSnapshot(beforeText, s, e, after, label)
    }

    fun canRestoreSnapshot(currentText: String?, snapshot: InputUndoSnapshot?): Boolean = snapshot != null && currentText != null && currentText == snapshot.expectedAfterText
}

class InputUndoRunner(
    private val host: UndoHost,
) {
    var snapshot: InputUndoSnapshot? = null
        private set

    var lastStatus: String = ""
        private set

    fun recordSnapshot(beforeText: String, selStart: Int, selEnd: Int, replacement: String, label: String) {
        snapshot = InputUndoLogic.buildSnapshot(beforeText, selStart, selEnd, replacement, label)
    }

    private fun publish(message: String) {
        lastStatus = message
        host.notifyStatus(message)
    }

    fun undo(): Boolean {
        val beforeAttempt = host.readText()
        if (beforeAttempt == null) {
            publish("当前无输入框，无法撤回")
            return false
        }

        host.trySystemUndo()
        val afterSystem = host.readText()
        if (afterSystem != null && afterSystem.first != beforeAttempt.first) {
            snapshot = null
            publish("已执行系统撤回")
            return true
        }

        val curText = afterSystem?.first ?: beforeAttempt.first
        val snap = snapshot
        if (snap == null) {
            publish("当前输入框不支持撤回（未改动文字）")
            return false
        }
        if (!InputUndoLogic.canRestoreSnapshot(curText, snap)) {
            publish("输入框文字已被外部改动，跳过快照撤回（未改动文字）")
            return false
        }

        val ok = host.replaceWholeText(curText, snap.beforeText, snap.selStart, snap.selEnd)
        if (ok && host.readText()?.first == snap.beforeText) {
            snapshot = null
            publish("已撤回上次${snap.label}")
            return true
        }
        publish("撤回失败：编辑器未确认恢复（不假报成功）")
        return false
    }
}

class AndroidUndoHost(
    private val service: TrimeInputMethodService,
) : UndoHost {
    private fun ic(): InputConnection? = service.currentInputConnection

    override fun readText(): Triple<String, Int, Int>? {
        val conn = ic() ?: return null
        return runCatching {
            val et = conn.getExtractedText(ExtractedTextRequest(), 0)
            if (et != null) {
                val t = et.text?.toString() ?: ""
                val lo = minOf(et.selectionStart, et.selectionEnd).coerceIn(0, t.length)
                val hi = maxOf(et.selectionStart, et.selectionEnd).coerceIn(lo, t.length)
                Triple(t, lo, hi)
            } else {
                val before = conn.getTextBeforeCursor(InputUndoLogic.MAX_UNDO_TEXT_CHARS, 0)?.toString() ?: return null
                val selected = conn.getSelectedText(0)?.toString() ?: ""
                val after = conn.getTextAfterCursor(InputUndoLogic.MAX_UNDO_TEXT_CHARS, 0)?.toString() ?: ""
                Triple(before + selected + after, before.length, before.length + selected.length)
            }
        }.getOrNull()
    }

    override fun trySystemUndo() {
        val conn = ic() ?: return
        val menuOk = runCatching { conn.performContextMenuAction(android.R.id.undo) }.getOrDefault(false)
        if (!menuOk) {
            runCatching { service.sendDownUpKeyEvent(KeyEvent.KEYCODE_Z, KeyEvent.META_CTRL_ON) }
        }
    }

    override fun replaceWholeText(expectedCurrent: String, newText: String, selStart: Int, selEnd: Int): Boolean {
        val conn = ic() ?: return false
        if (expectedCurrent.length > InputUndoLogic.MAX_UNDO_TEXT_CHARS) return false
        val cur = readText() ?: return false
        if (cur.first != expectedCurrent) return false

        val ok = runCatching {
            conn.beginBatchEdit()
            try {
                val selectedAll = conn.setSelection(0, expectedCurrent.length)
                val committed = if (selectedAll) {
                    conn.commitText(newText, 1)
                } else {
                    false
                }
                if (committed) {
                    val s = selStart.coerceIn(0, newText.length)
                    val e = selEnd.coerceIn(s, newText.length)
                    conn.setSelection(s, e)
                }
                committed
            } finally {
                conn.endBatchEdit()
            }
        }.getOrDefault(false)
        return ok && readText()?.first == newText
    }

    override fun notifyStatus(message: String) {
        service.toast(message)
    }
}
