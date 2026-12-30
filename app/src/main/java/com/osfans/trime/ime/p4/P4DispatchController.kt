/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.p4

import android.view.inputmethod.ExtractedTextRequest
import androidx.lifecycle.lifecycleScope
import com.osfans.trime.data.obsidian.ObsidianRelativePath
import com.osfans.trime.data.obsidian.ObsidianRules
import com.osfans.trime.data.obsidian.ObsidianSafTodoSource
import com.osfans.trime.data.obsidian.ObsidianSaveTarget
import com.osfans.trime.data.obsidian.TodoRuntime
import com.osfans.trime.data.prefs.AppPrefs
import com.osfans.trime.ime.core.TrimeInputMethodService
import com.osfans.trime.ime.input.InputPrivacyGuard
import kotlinx.coroutines.launch
import org.kodein.di.DI
import org.kodein.di.DIAware
import org.kodein.di.instance

/** Handles OB save actions triggered from toolbar long-press (Inbox) or Todo panel (Daily note). */
class P4DispatchController(override val di: DI) : DIAware {
    private val service: TrimeInputMethodService by instance()

    private var lastSaveAtMs: Long = 0L

    private fun source() = ObsidianSafTodoSource(service.contentResolver, AppPrefs.defaultInstance().obsidian)

    fun runOption(option: String) {
        when (ObsidianRelativePath.saveTargetForOption(option)) {
            ObsidianSaveTarget.INBOX_TODO -> saveTodo()
            ObsidianSaveTarget.DAILY_NOTE -> saveDailyNote()
        }
    }

    fun saveTodo() = launchSave(ObsidianSaveTarget.INBOX_TODO)

    fun saveDailyNote() = launchSave(ObsidianSaveTarget.DAILY_NOTE)

    private fun launchSave(target: ObsidianSaveTarget) {
        val now = System.currentTimeMillis()
        if (ObsidianRules.shouldIgnoreRepeat(lastSaveAtMs, now)) return
        lastSaveAtMs = now

        val label = when (target) {
            ObsidianSaveTarget.INBOX_TODO -> "存待办"
            ObsidianSaveTarget.DAILY_NOTE -> "存日记"
        }
        val privacyBlock = InputPrivacyGuard.blockReason(service.currentInputEditorInfo)
        if (privacyBlock != null) {
            TodoRuntime.setStatus("$label 已拦截：$privacyBlock", isError = true)
            return
        }
        val raw = readInputText()
        if (raw.isNullOrEmpty()) {
            TodoRuntime.setStatus("$label 失败：输入框没有可保存的文字", isError = true)
            return
        }

        service.lifecycleScope.launch {
            try {
                TodoRuntime.setStatus("$label 写入 Vault 中…")
                val savedRelPath = when (target) {
                    ObsidianSaveTarget.INBOX_TODO -> source().addTodo(raw)
                    ObsidianSaveTarget.DAILY_NOTE -> source().saveDailyNote(raw)
                }
                TodoRuntime.setStatus("已${label}到 $savedRelPath")
                TodoRuntime.refresh(updateStatus = false)
            } catch (e: Exception) {
                TodoRuntime.setStatus("$label 失败：${e.message ?: e.javaClass.simpleName}", isError = true)
            }
        }
    }

    private fun readInputText(): String? {
        val ic = service.currentInputConnection ?: return null
        val et = ic.getExtractedText(ExtractedTextRequest().apply { token = 0 }, 0) ?: return null
        val full = et.text?.toString().orEmpty()
        val lo = minOf(et.selectionStart, et.selectionEnd).coerceIn(0, full.length)
        val hi = maxOf(et.selectionStart, et.selectionEnd).coerceIn(lo, full.length)
        return (if (hi > lo) full.substring(lo, hi) else full).trim().ifEmpty { null }
    }
}
