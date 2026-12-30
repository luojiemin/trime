/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.ai.session

import com.osfans.trime.ime.ai.provider.AiChatMessage
import com.osfans.trime.ime.ai.provider.AiImagePart
import com.osfans.trime.ime.ai.provider.AiProviderId

data class ContextSelection(
    val history: List<AiChatMessage>,
    val droppedSummary: String,
    val totalHistoryChars: Int,
    val droppedCount: Int,
)

object AiContextBudget {
    const val DEFAULT_MAX_TURNS = 10
    const val DEFAULT_MAX_CHARS = 12_000
    const val SUMMARY_MAX_CHARS = 1_200

    fun select(
        messages: List<AiChatMessage>,
        maxTurns: Int = DEFAULT_MAX_TURNS,
        maxChars: Int = DEFAULT_MAX_CHARS,
        summaryMaxChars: Int = SUMMARY_MAX_CHARS,
    ): ContextSelection {
        val clean = messages.filter { it.error == null && it.content.isNotBlank() && (it.role == "user" || it.role == "assistant") }
        val maxMessages = (maxTurns.coerceAtLeast(1)) * 2
        val budget = maxChars.coerceAtLeast(256)

        val selectedPairs = mutableListOf<Pair<Int, AiChatMessage>>()
        var usedChars = 0
        for (idx in clean.indices.reversed()) {
            if (selectedPairs.size >= maxMessages) break
            val m = clean[idx]
            val len = m.content.length
            if (selectedPairs.isNotEmpty() && usedChars + len > budget) break
            val capped = if (len > budget) m.copy(content = m.content.take(budget)) else m
            selectedPairs.add(idx to capped)
            usedChars += capped.content.length
        }
        val keptPairs = selectedPairs.sortedBy { it.first }.toMutableList()
        while (keptPairs.isNotEmpty() && keptPairs.first().second.role != "user") keptPairs.removeAt(0)
        val chronological = keptPairs.map { it.second }
        val keptIndices = keptPairs.map { it.first }.toSet()
        val dropped = clean.filterIndexed { idx, _ -> idx !in keptIndices }
        val summary = buildSummary(dropped, summaryMaxChars)
        return ContextSelection(
            history = chronological,
            droppedSummary = summary,
            totalHistoryChars = chronological.sumOf { it.content.length },
            droppedCount = dropped.size,
        )
    }

    private fun buildSummary(dropped: List<AiChatMessage>, maxChars: Int): String {
        val cap = maxChars.coerceAtLeast(0)
        if (dropped.isEmpty() || cap == 0) return ""
        val userLines = dropped.filter { it.role == "user" }.map { it.content.replace(Regex("\\s+"), " ").trim().take(100) }.filter { it.isNotEmpty() }
        if (userLines.isEmpty()) return ""
        val raw = userLines.joinToString("；")
        return ("较早对话要点（本地截取）：" + raw).take(cap)
    }
}

data class TurnPlanInput(
    val existingSession: AiChatSession?,
    val source: AiSessionSource,
    val userText: String,
    val storeUserText: String,
    val kind: AiTurnKind,
    val length: AiAnswerLength,
    val deepMode: Boolean,
    val provider: AiProviderId,
    val baseSystemPrompt: String,
    val attachImage: AiImagePart? = null,
)

data class PlannedTurn(
    val systemPrompt: String,
    val userText: String,
    val history: List<AiChatMessage>,
    val images: List<AiImagePart>,
    val storeUserMessage: String,
    val maxTokens: Int,
    val reasoningEffort: String,
    val thinkingBudget: Int?,
    val deepSeekThinkingEnabled: Boolean,
    val mergeWithPreviousAssistant: Boolean,
)

object AiTurnPlanner {
    fun plan(input: TurnPlanInput): PlannedTurn {
        val priorMessages = if (input.kind == AiTurnKind.NEW_TOPIC) emptyList() else (input.existingSession?.messages ?: emptyList())
        val isContinuation = input.kind == AiTurnKind.CONTINUE_TRUNCATED
        val budget = AiOutputPolicy.budget(input.provider, input.length, input.deepMode, isContinuation)
        val sys = AiOutputPolicy.systemPrompt(input.baseSystemPrompt, budget, input.deepMode)

        return when (input.kind) {
            AiTurnKind.NEW_TOPIC -> {
                val imgs = if (input.source == AiSessionSource.SCREEN_IMAGE) input.attachImage?.let { listOf(it) } ?: emptyList() else emptyList()
                PlannedTurn(
                    systemPrompt = sys,
                    userText = input.userText.trim().take(20_000),
                    history = emptyList(),
                    images = imgs,
                    storeUserMessage = input.storeUserText.trim().take(12_000),
                    maxTokens = budget.maxTokens,
                    reasoningEffort = budget.reasoningEffort,
                    thinkingBudget = budget.thinkingBudget,
                    deepSeekThinkingEnabled = budget.deepSeekThinkingEnabled,
                    mergeWithPreviousAssistant = false,
                )
            }

            AiTurnKind.FOLLOW_UP, AiTurnKind.EXPAND -> {
                val selection = AiContextBudget.select(priorMessages)
                val sysWithSummary = if (selection.droppedSummary.isNotBlank()) {
                    sys + "\n\n<<<EARLIER_CONVERSATION_SUMMARY\n" + selection.droppedSummary + "\nEARLIER_CONVERSATION_SUMMARY>>>"
                } else {
                    sys
                }
                val effectiveUser = if (input.kind == AiTurnKind.EXPAND) AiOutputPolicy.expandPrompt() else input.userText.trim().take(4_000)
                val storedUser = if (input.kind == AiTurnKind.EXPAND) "继续展开" else input.storeUserText.trim().take(12_000)
                PlannedTurn(
                    systemPrompt = sysWithSummary,
                    userText = effectiveUser,
                    history = selection.history,
                    images = emptyList(),
                    storeUserMessage = storedUser,
                    maxTokens = budget.maxTokens,
                    reasoningEffort = budget.reasoningEffort,
                    thinkingBudget = budget.thinkingBudget,
                    deepSeekThinkingEnabled = budget.deepSeekThinkingEnabled,
                    mergeWithPreviousAssistant = false,
                )
            }

            AiTurnKind.UPDATE_SNAPSHOT -> {
                val selection = AiContextBudget.select(priorMessages)
                val imgs = input.attachImage?.let { listOf(it) } ?: emptyList()
                PlannedTurn(
                    systemPrompt = sys,
                    userText = input.userText.trim().take(20_000),
                    history = selection.history,
                    images = imgs,
                    storeUserMessage = input.storeUserText.trim().take(12_000),
                    maxTokens = budget.maxTokens,
                    reasoningEffort = budget.reasoningEffort,
                    thinkingBudget = budget.thinkingBudget,
                    deepSeekThinkingEnabled = budget.deepSeekThinkingEnabled,
                    mergeWithPreviousAssistant = false,
                )
            }

            AiTurnKind.CONTINUE_TRUNCATED -> {
                val selection = AiContextBudget.select(priorMessages)
                val continueText = "请从上一轮回答中断处直接继续写完剩余内容，不要重复已输出文字，不要加客套话。"
                PlannedTurn(
                    systemPrompt = sys,
                    userText = continueText,
                    history = selection.history,
                    images = emptyList(),
                    storeUserMessage = "继续（接上文截断处）",
                    maxTokens = budget.maxTokens,
                    reasoningEffort = budget.reasoningEffort,
                    thinkingBudget = budget.thinkingBudget,
                    deepSeekThinkingEnabled = budget.deepSeekThinkingEnabled,
                    mergeWithPreviousAssistant = true,
                )
            }
        }
    }
}
