/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.data.voice

import com.osfans.trime.ime.ai.provider.AiCallResult
import com.osfans.trime.ime.ai.provider.AiChatProvider
import com.osfans.trime.ime.ai.provider.AiChatRequest
import com.osfans.trime.ime.ai.provider.completeText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

object VoiceTextCleanup {
    const val OFF = "off"
    const val LIGHT = "light"
    const val DEFAULT_TIMEOUT_MS = 3_500L
    const val MIN_CHARS_FOR_AI = 5

    fun systemPrompt(): String = "你是语音转写文本的轻度整理助手。只做三件事：添加正确的标点符号、删除无意义的口头禅与重复字词、按语义合理分段。" +
        "必须保留原意与原语言（中英文混合保持原语言），不要回答问题、不要新增或删除事实、不要改写成正式公文。" +
        "直接输出整理后的正文，不加引号、标题、前缀或解释；不要扩写，整理后长度不得超过原文。"

    data class CleanupOutcome(
        val text: String,
        val usedAi: Boolean,
        val statusNote: String,
    )

    fun providerCaller(
        provider: AiChatProvider,
        baseUrl: String,
        apiKey: String,
        model: String,
    ): suspend (String, String) -> AiCallResult = { sys, user ->
        provider.completeText(
            baseUrl = baseUrl,
            apiKey = apiKey,
            request = AiChatRequest(
                model = model,
                systemPrompt = sys,
                userText = user,
                images = emptyList(),
                jsonMode = false,
                reasoningEffort = "low",
                maxTokens = (user.length * 2 + 32).coerceIn(48, 1024),
            ),
        )
    }

    suspend fun apply(
        rawText: String,
        mode: String,
        hasApiKey: Boolean,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        call: suspend (String, String) -> AiCallResult,
    ): CleanupOutcome {
        if (mode != LIGHT || rawText.isBlank()) return CleanupOutcome(rawText, usedAi = false, statusNote = "")
        if (rawText.trim().length < MIN_CHARS_FOR_AI) return CleanupOutcome(rawText, usedAi = false, statusNote = "")
        if (!hasApiKey) {
            return CleanupOutcome(rawText, usedAi = false, statusNote = "未配置语音整理API Key，已上屏原始语音结果")
        }
        val res = withTimeoutOrNull(timeoutMs) {
            try {
                call(systemPrompt(), rawText)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AiCallResult.Failure(e.javaClass.simpleName, e.message.orEmpty(), null, "")
            }
        }
        return when {
            res is AiCallResult.Success && res.isTruncated ->
                CleanupOutcome(rawText, usedAi = false, statusNote = "语音整理达到长度上限被截断，已上屏原始结果")

            res is AiCallResult.Success && res.text.isNotBlank() -> {
                val cleaned = res.text.trim()
                val maxAllowed = rawText.length + maxOf(8, rawText.length / 4)
                if (cleaned.length > maxAllowed) {
                    CleanupOutcome(rawText, usedAi = false, statusNote = "语音整理结果异常扩写，已上屏原始结果")
                } else if (!preservesMeaning(rawText, cleaned)) {
                    CleanupOutcome(rawText, usedAi = false, statusNote = "语音整理过度删改或偏离原意，已上屏原始结果")
                } else {
                    CleanupOutcome(cleaned, usedAi = true, statusNote = "语音已轻度整理上屏")
                }
            }

            res == null ->
                CleanupOutcome(rawText, usedAi = false, statusNote = "语音整理超时，已上屏原始结果")

            else ->
                CleanupOutcome(rawText, usedAi = false, statusNote = "语音整理失败，已上屏原始结果")
        }
    }

    /** Guards against catastrophic truncation or conversational replies that discard the dictation. */
    private fun preservesMeaning(rawText: String, cleaned: String): Boolean {
        val rawCore = rawText.filter { it.isLetterOrDigit() }.lowercase()
        val cleanCore = cleaned.filter { it.isLetterOrDigit() }.lowercase()
        if (rawCore.isEmpty()) return true
        if (cleanCore.isEmpty()) return false
        if (rawCore.length >= 10 && cleanCore.length < (rawCore.length * 0.55).toInt()) {
            return false
        }
        if (rawCore.length >= 8) {
            val rawCounts = mutableMapOf<Char, Int>()
            for (c in rawCore) rawCounts[c] = (rawCounts[c] ?: 0) + 1
            var matched = 0
            for (c in cleanCore) {
                val rem = rawCounts[c] ?: 0
                if (rem > 0) {
                    matched++
                    rawCounts[c] = rem - 1
                }
            }
            val recall = matched.toDouble() / rawCore.length.toDouble()
            if (recall < 0.45) return false
        }
        return true
    }
}
