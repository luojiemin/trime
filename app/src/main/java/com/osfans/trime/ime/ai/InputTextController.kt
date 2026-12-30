/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.ai

import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import com.osfans.trime.ime.core.TrimeInputMethodService

data class TextSnapshot(
    val fullText: String,
    val selectionStart: Int,
    val selectionEnd: Int,
) {
    private val normalizedStart: Int get() = minOf(selectionStart, selectionEnd)
    private val normalizedEnd: Int get() = maxOf(selectionStart, selectionEnd)

    fun hasValidSelection(): Boolean = normalizedStart >= 0 &&
        normalizedEnd > normalizedStart &&
        normalizedEnd <= fullText.length

    fun targetSpan(): Pair<Int, Int> = if (hasValidSelection()) {
        normalizedStart to normalizedEnd
    } else {
        0 to fullText.length
    }

    fun promptText(): String {
        val (start, end) = targetSpan()
        return fullText.substring(start, end)
    }
}

sealed interface TextEditPlan {
    data class Replace(
        val start: Int,
        val end: Int,
        val replacement: String,
        val newCursor: Int,
    ) : TextEditPlan

    data class Insert(
        val position: Int,
        val text: String,
        val newCursor: Int,
    ) : TextEditPlan

    data class Rejected(val reason: String) : TextEditPlan
}

object TextEditPlanner {
    fun planReplace(
        snapshot: TextSnapshot,
        currentFullText: String,
        replacement: String,
    ): TextEditPlan {
        if (replacement.isBlank()) return TextEditPlan.Rejected("AI 返回正文为空，未改动原文")
        if (currentFullText != snapshot.fullText) return TextEditPlan.Rejected("输入框原文已变化，为避免覆盖未自动替换")
        val (start, end) = snapshot.targetSpan()
        if (start < 0 || end > currentFullText.length || start >= end) {
            return TextEditPlan.Rejected("原文位置为空或已越界，未替换")
        }
        return TextEditPlan.Replace(
            start = start,
            end = end,
            replacement = replacement,
            newCursor = start + replacement.length,
        )
    }

    fun planAppend(
        currentFullText: String,
        cursorPosition: Int,
        text: String,
    ): TextEditPlan {
        if (text.isBlank()) return TextEditPlan.Rejected("AI 返回正文为空，未追加")
        val pos = cursorPosition.coerceIn(0, currentFullText.length)
        return TextEditPlan.Insert(position = pos, text = text, newCursor = pos + text.length)
    }
}

/**
 * Applies AI results via committed batch edits only (never setComposingText), so
 * cancelled or failed streams cannot leave composing text behind in the editor.
 */
class InputTextController(
    private val service: TrimeInputMethodService,
) {
    private fun readExtractedText(): Triple<String, Int, Int>? {
        val ic = service.currentInputConnection ?: return null
        val et = ic.getExtractedText(ExtractedTextRequest().apply { token = 0 }, 0)
        if (et != null) {
            val text = et.text?.toString() ?: ""
            val lo = minOf(et.selectionStart, et.selectionEnd).coerceIn(0, text.length)
            val hi = maxOf(et.selectionStart, et.selectionEnd).coerceIn(lo, text.length)
            return Triple(text, lo, hi)
        }
        val before = ic.getTextBeforeCursor(65536, 0)?.toString() ?: return null
        val selected = ic.getSelectedText(0)?.toString() ?: ""
        val after = ic.getTextAfterCursor(65536, 0)?.toString() ?: ""
        val full = before + selected + after
        return Triple(full, before.length, before.length + selected.length)
    }

    fun captureSnapshot(): TextSnapshot? {
        val ic = service.currentInputConnection ?: return null
        service.finishCompositionForTextEdit()
        val (text, start, end) = readExtractedText() ?: return null
        val safeStart = start.coerceIn(0, text.length)
        val safeEnd = end.coerceIn(0, text.length)
        return TextSnapshot(text, safeStart, safeEnd)
    }

    fun applyReplace(snapshot: TextSnapshot, replacement: String): Pair<Boolean, String> {
        val (currentText, _, _) = readExtractedText() ?: return false to "无法读取输入框连接，未替换"
        return when (val plan = TextEditPlanner.planReplace(snapshot, currentText, replacement)) {
            is TextEditPlan.Rejected -> false to plan.reason

            is TextEditPlan.Replace -> {
                val ok = applyBatch { ic -> ic.execReplace(plan) }
                if (ok) {
                    service.inputUndoRunner.recordSnapshot(currentText, plan.start, plan.end, plan.replacement, "AI 替换")
                }
                ok to if (ok) "已替换原文" else "编辑器拒绝写入，未替换"
            }

            else -> false to "非替换计划，未写入"
        }
    }

    fun applyAppend(text: String): Pair<Boolean, String> {
        val (currentText, _, cursorEnd) = readExtractedText() ?: return false to "无法读取输入框连接，未追加"
        return when (val plan = TextEditPlanner.planAppend(currentText, cursorEnd, text)) {
            is TextEditPlan.Rejected -> false to plan.reason

            is TextEditPlan.Insert -> {
                val ok = applyBatch { ic -> ic.execInsert(plan) }
                if (ok) {
                    service.inputUndoRunner.recordSnapshot(currentText, plan.position, plan.position, plan.text, "AI 追加")
                }
                ok to if (ok) "已追加到光标处" else "编辑器拒绝写入，未追加"
            }

            else -> false to "非追加计划，未写入"
        }
    }

    private inline fun applyBatch(crossinline block: (InputConnection) -> Boolean): Boolean {
        val ic = service.currentInputConnection ?: return false
        service.finishCompositionForTextEdit()
        ic.beginBatchEdit()
        var ended = false
        return try {
            val ok = block(ic)
            ic.endBatchEdit()
            ended = true
            ok
        } catch (_: Exception) {
            if (!ended) runCatching { ic.endBatchEdit() }
            false
        }
    }

    private fun InputConnection.execReplace(plan: TextEditPlan.Replace): Boolean {
        if (!setSelection(plan.start, plan.end)) return false
        return commitText(plan.replacement, 1)
    }

    private fun InputConnection.execInsert(plan: TextEditPlan.Insert): Boolean {
        if (!setSelection(plan.position, plan.position)) return false
        return commitText(plan.text, 1)
    }
}

class TextApplyOnceGuard {
    var applied: Boolean = false
        private set

    fun reset() {
        applied = false
    }

    fun tryMarkApplied(): Boolean {
        if (applied) return false
        applied = true
        return true
    }
}
