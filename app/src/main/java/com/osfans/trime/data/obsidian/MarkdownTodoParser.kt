/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.data.obsidian

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Line-surgical Markdown checkbox parser/editor. Only the single bracket state
 * character of the matched task line is ever changed; all other bytes, line
 * endings and trailing newlines are preserved.
 */
object MarkdownTodoParser {
    private val TODO_PATTERN = Regex("""^(\s*)([-*+])\s+\[([ xX])\]\s+([^\r]*)$""")
    private val CHECKBOX_PATTERN = Regex("""([-+*]\s*)\[[ xX]\]""")
    private val FENCE_PATTERN = Regex("""^\s*(```|~~~)""")

    fun parse(fileName: String, documentId: String, content: String): List<TodoItem> {
        val parts = content.split('\n')
        val items = mutableListOf<TodoItem>()
        var inFence = false
        for ((index, rawPart) in parts.withIndex()) {
            if (FENCE_PATTERN.containsMatchIn(rawPart)) {
                inFence = !inFence
                continue
            }
            if (inFence) continue
            val rawLine = rawPart.removeSuffix("\r")
            val matchLine = if (index == 0) rawLine.removePrefix("\uFEFF") else rawLine
            val m = TODO_PATTERN.matchEntire(matchLine) ?: continue
            val (check, body) = m.destructured.let { it.component3() to it.component4() }
            items.add(
                TodoItem(
                    documentId = documentId,
                    fileName = fileName,
                    lineIndex = index,
                    rawLine = rawLine,
                    text = body.trimEnd(),
                    checked = check.equals("x", ignoreCase = true),
                ),
            )
        }
        return items
    }

    /**
     * Returns updated content or null when the original task line can no longer be
     * located uniquely and safely.
     */
    fun toggle(content: String, item: TodoItem, targetChecked: Boolean = !item.checked): String? {
        val parts = content.split('\n').toMutableList()

        fun lineMatches(index: Int): Boolean {
            val part = parts.getOrNull(index) ?: return false
            val rawLine = part.removeSuffix("\r")
            val matchLine = if (index == 0) rawLine.removePrefix("\uFEFF") else rawLine
            return rawLine == item.rawLine && TODO_PATTERN.matchEntire(matchLine) != null && !insideFence(parts, index)
        }

        val index = when {
            lineMatches(item.lineIndex) -> item.lineIndex

            else -> {
                val candidates = parts.indices.filter { lineMatches(it) }
                if (candidates.size == 1) candidates.first() else return null
            }
        }

        val part = parts[index]
        val match = CHECKBOX_PATTERN.find(part) ?: return null
        val openBracket = part.indexOf('[', match.range.first)
        val closeBracket = part.indexOf(']', openBracket)
        if (openBracket < 0 || closeBracket != openBracket + 2) return null
        val stateChar = if (targetChecked) 'x' else ' '
        parts[index] = part.substring(0, openBracket + 1) + stateChar + part.substring(closeBracket)
        return parts.joinToString("\n")
    }

    fun appendCheckboxItem(content: String, text: String): String? {
        val clean = cleanLine(text)
        if (clean.isEmpty()) return null
        return appendRawLine(content, "- [ ] $clean")
    }

    fun appendNoteLine(content: String, text: String): String? {
        val clean = cleanLine(text)
        if (clean.isEmpty()) return null
        return appendRawLine(content, "- $clean")
    }

    fun appendRawLine(content: String, formattedLine: String): String? {
        val clean = cleanLine(formattedLine)
        if (clean.isEmpty()) return null
        return appendLine(content, clean)
    }

    fun normalizeTodoInput(text: String): String = cleanLine(text)

    fun appendMarkdownBlock(content: String, block: String): String? {
        val normalized = block.replace("\r\n", "\n").replace('\r', '\n').trim()
        if (normalized.isEmpty()) return null
        val clean = normalized.split('\n').joinToString("\n") { line -> line.trimEnd() }
        val eol = if (content.contains("\r\n")) "\r\n" else "\n"
        val body = clean.replace("\n", eol)
        val sep = when {
            content.isEmpty() -> ""
            content.endsWith("$eol$eol") || content.endsWith("\n\n") -> ""
            content.endsWith("\n") -> eol
            else -> eol + eol
        }
        return "$content$sep$body$eol"
    }

    fun findUniqueTodo(content: String, fileName: String, matchText: String, lineIndexHint: Int = -1): TodoItem? {
        val items = parse(fileName, "ai-plan", content)
        if (lineIndexHint >= 0) {
            val exact = items.firstOrNull { it.lineIndex == lineIndexHint }
            if (exact != null) {
                val q = cleanLine(matchText)
                if (q.isEmpty() || exact.text.contains(q) || q.contains(exact.text)) return exact
            }
        }
        val query = cleanLine(matchText)
        if (query.isEmpty()) return null
        val exactMatches = items.filter { it.text.trim() == query }
        if (exactMatches.size == 1) return exactMatches.first()
        if (exactMatches.size > 1) return null
        val fuzzy = items.filter { (it.text.length >= 2 && query.contains(it.text)) || (query.length >= 2 && it.text.contains(query)) }
        return if (fuzzy.size == 1) fuzzy.first() else null
    }

    private fun cleanLine(text: String): String = text.replace(Regex("\\s*[\\r\\n]+\\s*"), " ").trim()

    private fun appendLine(content: String, lineToAppend: String): String {
        val eol = if (content.contains("\r\n")) "\r\n" else "\n"
        val prefix = when {
            content.isEmpty() -> ""
            content.endsWith("\n") -> ""
            else -> eol
        }
        return "$content$prefix$lineToAppend$eol"
    }

    private fun insideFence(parts: List<String>, targetIndex: Int): Boolean {
        var inFence = false
        for (i in 0..targetIndex) {
            if (FENCE_PATTERN.containsMatchIn(parts[i])) {
                if (i == targetIndex) return inFence
                inFence = !inFence
            }
        }
        return inFence
    }
}

object ObsidianRules {
    fun dailyNoteFileName(timeMillis: Long, timeZone: TimeZone = TimeZone.getDefault()): String {
        val format = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        format.timeZone = timeZone
        return format.format(Date(timeMillis)) + ".md"
    }

    fun shouldIgnoreRepeat(lastActionMs: Long, nowMs: Long, windowMs: Long = 600L): Boolean = lastActionMs > 0L && nowMs - lastActionMs in 0 until windowMs

    const val MARQUEE_SHOW_STATUS = "obsidian_marquee_show_status"
    const val MARQUEE_SHOW_OPEN = "obsidian_marquee_show_open"
    const val MARQUEE_SHOW_DONE = "obsidian_marquee_show_done"

    fun marqueeText(
        status: String,
        todos: List<TodoItem>,
        showStatus: Boolean = true,
        showOpen: Boolean = true,
        showDone: Boolean = false,
    ): String {
        val open = todos.filter { !it.checked }
        val done = todos.filter { it.checked }
        val parts = mutableListOf<String>()
        if (showStatus) parts.add(status.ifBlank { "待办状态" })
        if (showOpen) {
            val first = open.firstOrNull()?.text?.take(40)
            parts.add(if (first != null) "待办：$first（未完成 ${open.size}/${todos.size}）" else "暂无未完成待办")
        }
        if (showDone) {
            val firstDone = done.firstOrNull()?.text?.take(20)
            parts.add(if (firstDone != null) "已完成：$firstDone（已完成 ${done.size} 项）" else "暂无已完成待办")
        }
        val joined = parts.filter { it.isNotBlank() }.joinToString(" · ")
        return joined.ifBlank { status.ifBlank { "待办状态" } }
    }

    fun cleanFileName(name: String): String {
        val trimmed = name.trim()
        val base = trimmed.substringAfterLast('/').ifBlank { "TrimeInbox.md" }
        return if (base.endsWith(".md", ignoreCase = true)) base else "$base.md"
    }
}
