/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.screenassist

enum class TextContextSource(val wire: String, val chipLabel: String) {
    SELECTION("selection", "选中文字"),
    PAGE("page", "当前页面"),
    MANUAL_ONLY("manual", "仅提问"),
}

object ScreenTextContextPolicy {
    const val MAX_CONTEXT_CHARS = 6_000
    const val SELECTION_MAX_CHARS = 6_000
    const val FOCUSED_NEARBY_MAX_CHARS = 2_000
    const val PREVIEW_COLLAPSED_CHARS = 60
    const val QUESTION_MAX_CHARS = 500

    fun isSnapshotRefreshAllowed(mode: ScreenPanelMode): Boolean = mode == ScreenPanelMode.ASK_SCREEN

    fun panelStatusMessage(
        isAskText: Boolean,
        source: TextContextSource,
        planAllowed: Boolean,
        planMessage: String,
        defaultOkMessage: String,
    ): String {
        if (!planAllowed) return planMessage
        if (isAskText) {
            return if (source != TextContextSource.MANUAL_ONLY) {
                "将发送${source.chipLabel}上下文（纯文本无截图），确认后外发"
            } else {
                "仅发送你输入的问题"
            }
        }
        return defaultOkMessage
    }

    data class NodeTextInfo(
        val text: String?,
        val isPassword: Boolean,
        val isFocused: Boolean = false,
        val selectionStart: Int = -1,
        val selectionEnd: Int = -1,
        val isSelected: Boolean = false,
    )

    fun extractSelection(nodes: List<NodeTextInfo>, maxChars: Int = SELECTION_MAX_CHARS): String {
        val cap = maxChars.coerceAtLeast(0)
        if (cap == 0) return ""
        val rangeParts = mutableListOf<String>()
        val selectedParts = mutableListOf<String>()
        for (n in nodes) {
            if (n.isPassword) continue
            val t = n.text ?: continue
            val s = n.selectionStart
            val e = n.selectionEnd
            if (s >= 0 && e > s && s < t.length && e <= t.length) {
                val slice = t.substring(s, e).trim()
                if (slice.isNotEmpty()) rangeParts.add(slice)
            } else if (n.isSelected && t.isNotBlank()) {
                selectedParts.add(t.trim())
            }
        }
        val chosen = if (rangeParts.isNotEmpty()) rangeParts else selectedParts
        val joined = chosen.joinToString("\n").replace(Regex("\\s+"), " ").trim()
        return joined.take(cap)
    }

    fun focusedTextsFromNodes(nodes: List<NodeTextInfo>): List<String> = nodes
        .filter { !it.isPassword && it.isFocused && !it.text.isNullOrBlank() }
        .mapNotNull { n -> n.text?.replace(Regex("\\s+"), " ")?.trim()?.take(FOCUSED_NEARBY_MAX_CHARS)?.takeIf { it.isNotEmpty() } }
        .distinct()
        .take(4)

    data class TextContextDecision(
        val source: TextContextSource,
        val contextText: String,
        val contextChars: Int,
        val questionChars: Int,
        val chipText: String,
        val collapsedPreview: String,
        val expandedPreview: String,
    )

    fun buildDecision(
        selectedText: String,
        focusedTexts: List<String>,
        pageSummary: String,
        question: String,
        maxContextChars: Int = MAX_CONTEXT_CHARS,
    ): TextContextDecision {
        val cap = maxContextChars.coerceAtLeast(0)
        val sel = selectedText.replace(Regex("\\s+"), " ").trim().take(cap)
        val source: TextContextSource
        val contextText: String
        if (sel.isNotEmpty()) {
            source = TextContextSource.SELECTION
            contextText = sel
        } else {
            val near = mutableListOf<String>()
            var nearLen = 0
            val nearCap = minOf(FOCUSED_NEARBY_MAX_CHARS, cap)
            for (raw in focusedTexts) {
                val clean = raw.replace(Regex("\\s+"), " ").trim()
                if (clean.isEmpty() || near.contains(clean)) continue
                if (nearLen + clean.length > nearCap) {
                    val room = nearCap - nearLen
                    if (room > 0) near.add(clean.take(room))
                    break
                }
                near.add(clean)
                nearLen += clean.length
            }
            val nearJoined = near.joinToString(" ")
            val nearBudgeted = nearJoined.take(nearCap)
            val pageCap = (cap - nearBudgeted.length - if (nearBudgeted.isEmpty()) 0 else 1).coerceAtLeast(0)
            val pageLines = pageSummary.lines().map { it.replace(Regex("\\s+"), " ").trim() }.filter { it.length >= 2 }
            val pageExtra = StringBuilder()
            val seen = near.toMutableSet()
            for (line in pageLines) {
                if (seen.any { line in it || it in line }) continue
                seen.add(line)
                val nextLen = pageExtra.length + line.length + 1
                if (nextLen > pageCap) break
                pageExtra.append(line).append(' ')
            }
            val combined = (if (nearBudgeted.isNotEmpty()) "$nearBudgeted " else "") + pageExtra.toString().trim()
            val boundedPage = combined.trim().take(cap)
            if (boundedPage.isNotEmpty()) {
                source = TextContextSource.PAGE
                contextText = boundedPage
            } else {
                source = TextContextSource.MANUAL_ONLY
                contextText = ""
            }
        }

        val q = question.trim().ifBlank { ScreenSendPlanner.DEFAULT_PROMPT }.take(QUESTION_MAX_CHARS)
        val collapsedPreview = if (contextText.isEmpty()) {
            "（无可用页面文字，仅发送你的问题）"
        } else {
            contextText.take(PREVIEW_COLLAPSED_CHARS) + (if (contextText.length > PREVIEW_COLLAPSED_CHARS) "…" else "")
        }
        val expandedPreview = contextText.ifBlank { "（无页面上下文，仅发送你的问题）" }
        val chipText = "${source.chipLabel} · 上下文 ${contextText.length} 字 · 问题 ${q.length} 字"
        return TextContextDecision(
            source = source,
            contextText = contextText,
            contextChars = contextText.length,
            questionChars = q.length,
            chipText = chipText,
            collapsedPreview = collapsedPreview,
            expandedPreview = expandedPreview,
        )
    }

    fun previewText(decision: TextContextDecision, expanded: Boolean): String = if (expanded) decision.expandedPreview + "\n（点此处折叠预览）" else decision.collapsedPreview + "\n（点此处展开预览）"

    fun modelPromptFor(decision: TextContextDecision, question: String): String {
        val q = question.trim().ifBlank { ScreenSendPlanner.DEFAULT_PROMPT }.take(QUESTION_MAX_CHARS)
        if (decision.source == TextContextSource.MANUAL_ONLY || decision.contextText.isBlank()) return q
        return buildString {
            append(ScreenPromptBuilder.START_MARK).append('\n')
            append("[上下文来源：").append(decision.source.chipLabel).append("]\n")
            append(ScreenPromptBuilder.sanitizeUntrustedText(decision.contextText.take(MAX_CONTEXT_CHARS)))
            append('\n').append(ScreenPromptBuilder.END_MARK).append("\n\n")
            append("用户问题：").append(q)
        }
    }

    fun sourceForSessionFirstMessage(session: com.osfans.trime.ime.ai.session.AiChatSession): TextContextSource {
        val first = session.messages.firstOrNull()?.content.orEmpty()
        return when {
            first.contains("[上下文来源：选中文字]") -> TextContextSource.SELECTION
            first.contains("[上下文来源：当前页面]") -> TextContextSource.PAGE
            else -> TextContextSource.MANUAL_ONLY
        }
    }

    fun sessionFollowupChipText(source: TextContextSource): String = if (source == TextContextSource.MANUAL_ONLY) "仅提问 · 会话纯文字追问" else "${source.chipLabel} · 沿用本会话已存文字上下文"

    fun sessionContextPreviews(session: com.osfans.trime.ime.ai.session.AiChatSession): Pair<String, String> {
        val firstText = session.messages.firstOrNull { it.role == "user" }?.content.orEmpty()
        val short = firstText.take(PREVIEW_COLLAPSED_CHARS) + (if (firstText.length > PREVIEW_COLLAPSED_CHARS) "…" else "")
        val full = firstText.take(MAX_CONTEXT_CHARS).ifBlank { "（该会话首轮无页面文字）" }
        return Pair(short, full)
    }
}
