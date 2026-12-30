/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.data.obsidian

import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

enum class ObsidianSaveTarget {
    INBOX_TODO,
    DAILY_NOTE,
}

class ObsidianPathException(message: String) : IllegalArgumentException(message)

/**
 * Pure Vault-relative path rules (no Android types). Only paths inside the selected tree are produced;
 * absolute paths, backslashes, .. segments, empty filenames and unsafe characters are rejected.
 * Date placeholders YYYY, MM and DD are expanded with the given timezone before the final check.
 */
object ObsidianRelativePath {
    const val DEFAULT_DAILY_TEMPLATE = "YYYY-MM-DD.md"
    const val DEFAULT_INBOX_TEMPLATE = "TrimeInbox.md"

    private const val MAX_PATH_CHARS = 120
    private const val MAX_SEGMENT_CHARS = 60
    private val UNSAFE_CHARS = charArrayOf(':', '*', '?', '"', '<', '>', '|', '#', '[', ']', '^', '%')
    private val WINDOWS_DRIVE = Regex("^[A-Za-z]:")

    fun saveTargetForOption(option: String): ObsidianSaveTarget = when (option) {
        "todo", "inbox" -> ObsidianSaveTarget.INBOX_TODO
        "daily", "daily_note" -> ObsidianSaveTarget.DAILY_NOTE
        else -> throw ObsidianPathException("未知的 OB 保存动作：$option")
    }

    fun expandDatePlaceholders(text: String, timeMillis: Long, timeZone: TimeZone = TimeZone.getDefault()): String {
        val cal = Calendar.getInstance(timeZone, Locale.US).apply { timeInMillis = timeMillis }
        val year = cal.get(Calendar.YEAR).toString().padStart(4, '0')
        val month = (cal.get(Calendar.MONTH) + 1).toString().padStart(2, '0')
        val day = cal.get(Calendar.DAY_OF_MONTH).toString().padStart(2, '0')
        return text.replace("YYYY", year).replace("MM", month).replace("DD", day)
    }

    fun resolveRelativePath(
        template: String,
        timeMillis: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault(),
        expandDate: Boolean = true,
    ): String {
        val trimmed = template.trim()
        validateSegments(trimmed)
        val expanded = if (expandDate) expandDatePlaceholders(trimmed, timeMillis, timeZone) else trimmed
        val segments = expanded.split("/").toMutableList()
        val fileName = segments.removeAt(segments.lastIndex)
        val withExt = if (fileName.endsWith(".md", ignoreCase = true)) fileName else "$fileName.md"
        segments.add(withExt)
        val normalized = segments.joinToString("/")
        validateSegments(normalized)
        return normalized
    }

    fun mergeInboxAndRootIds(inboxDocId: String?, rootDocIds: List<String>): List<String> {
        val result = mutableListOf<String>()
        if (inboxDocId != null) result.add(inboxDocId)
        for (id in rootDocIds) {
            if (id != inboxDocId) result.add(id)
        }
        return result
    }

    private fun validateSegments(path: String) {
        if (path.isEmpty()) throw ObsidianPathException("相对路径不能为空")
        if (path.length > MAX_PATH_CHARS) throw ObsidianPathException("相对路径过长（最多 $MAX_PATH_CHARS 字符）")
        if (path.startsWith("/") || path.startsWith("~")) throw ObsidianPathException("必须使用 Vault 内相对路径，不能以 / 或 ~ 开头")
        if (WINDOWS_DRIVE.containsMatchIn(path)) throw ObsidianPathException("不允许盘符或绝对路径")
        if (path.contains('\\')) throw ObsidianPathException("路径分隔符请用 /，不允许反斜杠 \\")
        if (path.endsWith("/")) throw ObsidianPathException("路径必须以文件名结尾，不能以 / 结尾")

        val parts = path.split("/")
        for (part in parts) {
            if (part.isEmpty()) throw ObsidianPathException("路径中不允许空目录名或连续 //")
            if (part == "." || part == "..") throw ObsidianPathException("路径中不允许 . 或 .. 目录跳转")
            if (part.startsWith(" ") || part.endsWith(" ") || part.endsWith(".")) {
                throw ObsidianPathException("目录或文件名不允许以空格或点结尾/开头：$part")
            }
            if (part.equals(".md", ignoreCase = true)) throw ObsidianPathException("文件名不能为空（不能只有 .md）")
            if (part.length > MAX_SEGMENT_CHARS) throw ObsidianPathException("单段名称过长（最多 $MAX_SEGMENT_CHARS 字符）：$part")
            for (ch in part) {
                if (ch.code < 32 || ch.code == 127 || ch in UNSAFE_CHARS) {
                    throw ObsidianPathException("路径含不安全字符「$ch」")
                }
            }
        }
    }
}
