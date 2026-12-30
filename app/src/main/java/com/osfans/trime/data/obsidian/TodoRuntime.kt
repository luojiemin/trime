/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.data.obsidian

import android.content.Context
import com.osfans.trime.data.prefs.AppPrefs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Process-wide live todo state shared by the Obsidian settings screen, Todo panel,
 * dispatch bar and bottom marquee. One process is used by Trime settings and IME.
 */
object TodoRuntime {
    data class Snapshot(
        val todos: List<TodoItem>,
        val status: String,
        val error: Boolean,
        val updatedAtMs: Long,
    )

    private val _state = MutableStateFlow(Snapshot(emptyList(), "待办尚未同步", false, 0L))
    val state: StateFlow<Snapshot> = _state.asStateFlow()

    private val source: ObsidianSafTodoSource
        get() {
            val app = com.osfans.trime.TrimeApplication.getInstance()
            return ObsidianSafTodoSource(app.contentResolver, AppPrefs.defaultInstance().obsidian)
        }

    suspend fun refresh(updateStatus: Boolean = true) {
        val src = source
        try {
            val items = src.list()
            val openCount = items.count { !it.checked }
            val status = if (updateStatus) "已读取 Vault（未完成 $openCount 项）" else _state.value.status
            _state.value = Snapshot(items, status, false, System.currentTimeMillis())
        } catch (e: Exception) {
            val msg = e.message ?: e.javaClass.simpleName
            _state.value = _state.value.copy(
                status = "Vault 未就绪：$msg",
                error = true,
                updatedAtMs = System.currentTimeMillis(),
            )
        }
    }

    fun setStatus(text: String, isError: Boolean = false) {
        _state.value = _state.value.copy(status = text, error = isError, updatedAtMs = System.currentTimeMillis())
    }

    fun sourceFor(context: Context): ObsidianSafTodoSource = ObsidianSafTodoSource(
        context.applicationContext.contentResolver,
        AppPrefs.defaultInstance().obsidian,
    )
}
