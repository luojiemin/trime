/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.core.data

object SchemaListPolicy {
    val SCHEMA_IDS: List<String> = listOf("rime_ice", "double_pinyin", "luna_pinyin", "melt_eng", "wenyan_poem")

    val CUSTOM_PATCH: String = buildString {
        appendLine("patch:")
        appendLine("  schema_list:")
        SCHEMA_IDS.forEach { appendLine("    - schema: $it") }
    }.trimEnd()

    fun isUpToDate(customText: String?): Boolean {
        if (customText == null) return false
        if (customText.contains("luna_pinyin_simp")) return false
        val schemas = customText.lines()
            .map { it.trim() }
            .filter { it.startsWith("- schema:") }
            .map { it.removePrefix("- schema:").trim() }
        return schemas == SCHEMA_IDS
    }
}
