/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.ai.session

import com.osfans.trime.ime.ai.provider.AiProviderId

data class AiOutputPlan(
    val maxTokens: Int,
    val reasoningEffort: String,
    val thinkingBudget: Int? = null,
    val deepSeekThinkingEnabled: Boolean = false,
    val stylePrompt: String,
)

object AiOutputPolicy {
    const val DEEP_MODE_STATUS_NOTE = "深入模式：预计更慢/更耗额度"

    fun budget(
        provider: AiProviderId,
        length: AiAnswerLength,
        deepMode: Boolean = false,
        isTruncationContinuation: Boolean = false,
    ): AiOutputPlan {
        val style = stylePrompt(length)
        return when (provider) {
            AiProviderId.KIMI -> {
                val baseTokens = when (length) {
                    AiAnswerLength.BRIEF -> 2_048
                    AiAnswerLength.STANDARD -> 4_096
                    AiAnswerLength.DETAILED -> 8_192
                }
                val deepTokens = when (length) {
                    AiAnswerLength.BRIEF -> 4_096
                    AiAnswerLength.STANDARD -> 8_192
                    AiAnswerLength.DETAILED -> 12_288
                }
                val maxTokens = when {
                    isTruncationContinuation -> maxOf(deepMode.let { if (it) deepTokens else baseTokens }, 8_192)
                    deepMode -> deepTokens
                    else -> baseTokens
                }
                AiOutputPlan(
                    maxTokens = maxTokens,
                    reasoningEffort = if (deepMode) "high" else "low",
                    stylePrompt = style,
                )
            }

            AiProviderId.DEEPSEEK -> {
                val normalTokens = when (length) {
                    AiAnswerLength.BRIEF -> 1_024
                    AiAnswerLength.STANDARD -> 2_048
                    AiAnswerLength.DETAILED -> 4_096
                }
                val deepTokens = when (length) {
                    AiAnswerLength.BRIEF -> 4_096
                    AiAnswerLength.STANDARD -> 8_192
                    AiAnswerLength.DETAILED -> 12_288
                }
                val maxTokens = when {
                    isTruncationContinuation -> maxOf(if (deepMode) deepTokens else normalTokens, 6_144)
                    deepMode -> deepTokens
                    else -> normalTokens
                }
                AiOutputPlan(
                    maxTokens = maxTokens,
                    reasoningEffort = if (deepMode) "high" else "low",
                    deepSeekThinkingEnabled = deepMode || isTruncationContinuation,
                    stylePrompt = style,
                )
            }

            AiProviderId.GEMINI -> {
                val normalOut = when (length) {
                    AiAnswerLength.BRIEF -> 2_048
                    AiAnswerLength.STANDARD -> 4_096
                    AiAnswerLength.DETAILED -> 8_192
                }
                val normalThink = when (length) {
                    AiAnswerLength.BRIEF -> 0
                    AiAnswerLength.STANDARD -> 1_024
                    AiAnswerLength.DETAILED -> 2_048
                }
                val deepOut = when (length) {
                    AiAnswerLength.BRIEF -> 4_096
                    AiAnswerLength.STANDARD -> 8_192
                    AiAnswerLength.DETAILED -> 12_288
                }
                val deepThink = when (length) {
                    AiAnswerLength.BRIEF -> 2_048
                    AiAnswerLength.STANDARD -> 4_096
                    AiAnswerLength.DETAILED -> 8_192
                }
                val thinkingBudget = if (isTruncationContinuation && !deepMode) {
                    1_024
                } else if (deepMode) {
                    deepThink
                } else {
                    normalThink
                }
                val baseOut = if (deepMode) deepOut else normalOut
                val maxTokens = if (isTruncationContinuation) maxOf(baseOut, thinkingBudget + 4_096) else maxOf(baseOut, thinkingBudget + 1_024)
                AiOutputPlan(
                    maxTokens = maxTokens,
                    reasoningEffort = if (deepMode) "high" else "low",
                    thinkingBudget = thinkingBudget,
                    stylePrompt = style,
                )
            }
        }
    }

    fun stylePrompt(length: AiAnswerLength): String = when (length) {
        AiAnswerLength.BRIEF -> "请用简洁方式回答：直奔结论与关键要点（控制在短段落或3至6个要点内），不展开无关背景。"
        AiAnswerLength.STANDARD -> "请用标准篇幅作答：先给清晰结论，再分要点说明关键细节，结构清楚、内容适量。"
        AiAnswerLength.DETAILED -> "请给出详细、结构化的回答：包含必要的背景原理、具体步骤、例子和注意事项（按问题适用程度组织）。"
    }

    fun systemPrompt(baseSystemPrompt: String, plan: AiOutputPlan, deepMode: Boolean): String = buildString {
        append(baseSystemPrompt.trim())
        if (isNotEmpty()) append("\n\n")
        append(plan.stylePrompt)
        if (deepMode) {
            append("\n")
            append("用户开启了深入模式，请做更严谨的分步推理与核对，确保正文完整非空。")
        }
    }

    fun expandPrompt(): String = "请在上一条回答基础上继续展开：补充背景原理、关键步骤、具体例子和注意事项，不要简单重复已说内容，直接输出展开后的正文。"
}
