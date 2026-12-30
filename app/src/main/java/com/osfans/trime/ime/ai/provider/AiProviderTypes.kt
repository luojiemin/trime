/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.ai.provider

import com.osfans.trime.ime.ai.KimiStreamEvent
import com.osfans.trime.ime.ai.KimiStreamReducer
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.serialization.Serializable

enum class AiProviderId(val wire: String, val displayName: String) {
    KIMI("kimi", "Kimi"),
    DEEPSEEK("deepseek", "DeepSeek"),
    GEMINI("gemini", "Gemini"),
    ;

    companion object {
        fun fromWire(raw: String?): AiProviderId = entries.firstOrNull { it.wire == raw } ?: KIMI
    }
}

object AiProviderDefaults {
    const val KIMI_BASE_URL = "https://api.kimi.com/coding/v1"
    const val KIMI_TEXT_MODEL = "k3.2-flash"
    const val DEEPSEEK_BASE_URL = "https://api.deepseek.com"
    const val DEEPSEEK_TEXT_MODEL = "deepseek-flash"
    const val DEEPSEEK_VISION_MODEL = "deepseek-flash"
    const val GEMINI_BASE_URL = "https://generativelanguage.googleapis.com/v1beta"
    const val GEMINI_TEXT_MODEL = "gemini-2.5-flash"
    const val GEMINI_VISION_MODEL = "gemini-2.5-flash"

    private val SAFE_MODEL_RE = Regex("^[A-Za-z0-9._-]{1,80}$")

    fun isSafeModelId(model: String): Boolean = SAFE_MODEL_RE.matches(model.trim())

    fun defaultTextModel(id: AiProviderId): String = when (id) {
        AiProviderId.KIMI -> KIMI_TEXT_MODEL
        AiProviderId.DEEPSEEK -> DEEPSEEK_TEXT_MODEL
        AiProviderId.GEMINI -> GEMINI_TEXT_MODEL
    }

    fun defaultVisionModel(id: AiProviderId): String = when (id) {
        AiProviderId.KIMI -> KIMI_TEXT_MODEL
        AiProviderId.DEEPSEEK -> DEEPSEEK_VISION_MODEL
        AiProviderId.GEMINI -> GEMINI_VISION_MODEL
    }

    fun defaultBaseUrl(id: AiProviderId): String = when (id) {
        AiProviderId.KIMI -> KIMI_BASE_URL
        AiProviderId.DEEPSEEK -> DEEPSEEK_BASE_URL
        AiProviderId.GEMINI -> GEMINI_BASE_URL
    }

    fun resolveModel(id: AiProviderId, raw: String?, vision: Boolean = false): String {
        val fallback = if (vision) defaultVisionModel(id) else defaultTextModel(id)
        val candidate = raw?.trim().orEmpty()
        return if (isSafeModelId(candidate)) candidate else fallback
    }
}

data class AiImagePart(
    val mimeType: String,
    val base64Data: String,
) {
    init {
        require(mimeType.startsWith("image/")) { "mimeType must be an image type" }
    }
}

@Serializable
data class AiChatMessage(
    val role: String,
    val content: String,
    val createdAtMs: Long = 0L,
    val truncated: Boolean = false,
    val finishReason: String? = null,
    val error: String? = null,
)

data class AiChatRequest(
    val model: String,
    val systemPrompt: String,
    val userText: String,
    val images: List<AiImagePart> = emptyList(),
    val jsonMode: Boolean = false,
    val reasoningEffort: String = "low",
    val maxTokens: Int? = null,
    val history: List<AiChatMessage> = emptyList(),
    val thinkingBudget: Int? = null,
    val deepSeekThinking: Boolean = false,
)

interface AiChatProvider {
    val id: AiProviderId

    fun streamChat(
        baseUrl: String,
        apiKey: String,
        request: AiChatRequest,
    ): Flow<KimiStreamEvent>
}

sealed interface AiCallResult {
    data class Success(
        val text: String,
        val httpStatus: Int,
        val model: String?,
        val elapsedMs: Long,
        val finishReason: String? = null,
    ) : AiCallResult {
        val isTruncated: Boolean get() = KimiStreamReducer.isLengthTruncated(finishReason)
    }

    data class Failure(
        val errorType: String,
        val message: String,
        val httpStatus: Int?,
        val partialText: String,
    ) : AiCallResult
}

suspend fun AiChatProvider.completeText(
    baseUrl: String,
    apiKey: String,
    request: AiChatRequest,
): AiCallResult {
    val started = System.currentTimeMillis()
    val text = StringBuilder()
    var status: Int? = null
    var model: String? = null
    var finishReason: String? = null
    var failure: AiCallResult.Failure? = null
    streamChat(baseUrl, apiKey, request).collect { ev ->
        when (ev) {
            is KimiStreamEvent.HttpMeta -> status = ev.httpStatus

            is KimiStreamEvent.Delta -> text.append(ev.content)

            is KimiStreamEvent.Done -> {
                status = ev.httpStatus
                model = ev.model ?: model
                finishReason = ev.finishReason ?: finishReason
            }

            is KimiStreamEvent.Failure -> {
                failure = AiCallResult.Failure(ev.errorType, ev.message, ev.httpStatus ?: status, text.toString())
            }
        }
    }
    failure?.let { return it }
    return if (text.isBlank()) {
        val errCode = if (KimiStreamReducer.isLengthTruncated(finishReason)) "length_empty" else "empty_result"
        val errMsg = if (KimiStreamReducer.isLengthTruncated(finishReason)) {
            "输出达到长度上限但正文为空（finish_reason=$finishReason）"
        } else {
            "模型未返回正文内容"
        }
        AiCallResult.Failure(errCode, errMsg, status, "")
    } else {
        AiCallResult.Success(text.toString(), status ?: 200, model, System.currentTimeMillis() - started, finishReason)
    }
}
