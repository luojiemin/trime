/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.data.obsidian

data class TodoItem(
    val documentId: String,
    val fileName: String,
    val lineIndex: Int,
    val rawLine: String,
    val text: String,
    val checked: Boolean,
)

interface TodoSource {
    suspend fun list(): List<TodoItem>

    suspend fun toggle(item: TodoItem): Boolean

    suspend fun add(text: String): Boolean
}

class ObsidianVaultException(message: String) : Exception(message)
