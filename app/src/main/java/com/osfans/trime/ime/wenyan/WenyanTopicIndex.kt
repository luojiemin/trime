/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.wenyan

data class ThemeEntry(val label: String, val fullPinyinCode: String, val naturalCode: String)

object WenyanThemeData {
    val THEMES = listOf(
        ThemeEntry("明月", "mingyue", "myyt"),
        ThemeEntry("月夜", "yueye", "ytye"),
        ThemeEntry("思乡", "sixiang", "sixd"),
        ThemeEntry("故乡", "guxiang", "guxd"),
        ThemeEntry("山水", "shanshui", "ujuv"),
        ThemeEntry("友情", "youqing", "ybqy"),
        ThemeEntry("离别", "libie", "libx"),
        ThemeEntry("爱情", "aiqing", "aiqy"),
        ThemeEntry("相思", "xiangsi", "xdsi"),
        ThemeEntry("爱国", "aiguo", "aigo"),
        ThemeEntry("边塞", "biansai", "bmsl"),
        ThemeEntry("田园", "tianyuan", "tmyr"),
        ThemeEntry("哲理", "zheli", "veli"),
        ThemeEntry("时光", "shiguang", "uigd"),
        ThemeEntry("励志", "lizhi", "livi"),
        ThemeEntry("春天", "chuntian", "iptm"),
        ThemeEntry("秋天", "qiutian", "qqtm"),
        ThemeEntry("长江", "changjiang", "ihjd"),
        ThemeEntry("黄河", "huanghe", "hdhe"),
        ThemeEntry("酒", "jiu", "jq"),
        ThemeEntry("雪", "xue", "xt"),
        ThemeEntry("壮志", "zhuangzhi", "vdvi"),
    )
}

object WenyanLocalThemeIndex {
    private val themeCodeToLabel: Map<String, String> = WenyanThemeData.THEMES.associate { it.fullPinyinCode to it.label }
    private val normCodesToLabel: Map<String, String> = WenyanThemeData.THEMES
        .flatMap { listOf(it.fullPinyinCode to it.label, it.naturalCode to it.label) }
        .toMap()

    /** Parses weight-85 theme tag lines from wenyan_poem.dict.yaml (code like "ming yue"). */
    fun parseThemeMap(dictText: String): Map<String, List<String>> {
        val start = dictText.lines().indexOfFirst { it.trim() == "..." }
        if (start < 0) return emptyMap()
        val out = LinkedHashMap<String, MutableList<String>>()
        for (line in dictText.lines().drop(start + 1)) {
            if (line.isBlank() || line.startsWith("#")) continue
            val parts = line.split("\t")
            if (parts.size < 3 || parts[2].trim() != "85") continue
            val normCode = parts[1].trim().replace(" ", "")
            val label = themeCodeToLabel[normCode] ?: continue
            val text = parts[0].trim()
            if (text.isNotEmpty()) {
                val list = out.getOrPut(label) { mutableListOf() }
                if (text !in list) list.add(text)
            }
        }
        return out
    }

    fun themeLabelForCode(rawCode: String): String? {
        val norm = rawCode.filter { it.isLetter() }.lowercase()
        if (norm.isEmpty()) return null
        normCodesToLabel[norm]?.let { return it }
        val spacedNorm = rawCode.trim().split(Regex("[\\s']+")).filter { it.isNotEmpty() }.joinToString("")
        return normCodesToLabel[spacedNorm]
    }

    fun recommendByQuery(themeMap: Map<String, List<String>>, corpusLines: List<String>, query: String, maxItems: Int = 4): List<String> {
        val q = query.trim().take(24)
        if (q.isEmpty() || !q.any { it in '一'..'鿿' }) return emptyList()
        val matchedLabels = WenyanThemeData.THEMES.map { it.label }
            .filter { label -> if (label.length == 1) q == label else q.contains(label) }
            .sortedByDescending { it.length }
        val result = mutableListOf<String>()
        for (label in matchedLabels) {
            for (poem in themeMap[label].orEmpty()) {
                if (poem !in result) result.add(poem)
                if (result.size >= maxItems) return result
            }
        }
        if (result.isEmpty() && q.length >= 2) {
            for (poem in corpusLines) {
                if (poem.contains(q) || (q.length >= 3 && q.contains(poem.take(4)))) {
                    if (poem !in result) result.add(poem)
                    if (result.size >= maxItems) break
                }
            }
        }
        return result
    }

    fun hasCjk(text: String): Boolean = text.any { it in '一'..'鿿' }

    fun isCleanChineseQuery(text: String?): Boolean {
        if (text.isNullOrBlank()) return false
        val t = text.trim()
        return t.length in 1..16 && hasCjk(t) && t.none { it.code < 128 && it.isLetter() }
    }

    /**
     * Resolves semantic query in priority order per spec: Rime first Chinese candidate -> theme label from
     * input code -> Chinese preedit -> last user-committed Chinese topic. Never returns raw pinyin codes.
     */
    fun resolveQuery(
        rawCode: String,
        preeditChinese: String?,
        firstChineseCandidate: String?,
        lastCommittedTopic: String?,
    ): Pair<String, String>? {
        if (isCleanChineseQuery(firstChineseCandidate)) {
            val c = firstChineseCandidate!!.trim()
            val theme = themeLabelForCode(rawCode)
            if (theme != null && c.length > 8) return theme to "theme"
            return c to "candidate"
        }
        val theme = themeLabelForCode(rawCode)
        if (theme != null) return theme to "theme"
        if (isCleanChineseQuery(preeditChinese)) return preeditChinese!!.trim() to "preedit"
        if (isCleanChineseQuery(lastCommittedTopic)) return lastCommittedTopic!!.trim() to "committed"
        return null
    }
}

object WenyanCommittedTopics {
    @Volatile
    var lastTopic: String = ""
        private set

    fun recordCommitted(text: String) {
        val t = text.trim()
        if (WenyanLocalThemeIndex.isCleanChineseQuery(t) && t.length <= 12) {
            lastTopic = t
        }
    }

    fun clear() {
        lastTopic = ""
    }
}
