/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.ai.provider

import com.osfans.trime.ime.ai.ParsedSseLine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

object OpenAiChatBodyBuilder {
    fun buildBody(
        provider: AiProviderId,
        request: AiChatRequest,
        stream: Boolean,
    ): String {
        require(provider == AiProviderId.KIMI || provider == AiProviderId.DEEPSEEK) {
            "OpenAI-compatible body builder supports Kimi and DeepSeek only"
        }
        require(AiProviderDefaults.isSafeModelId(request.model)) { "unsafe model id" }

        val systemMsg = JsonObject(mapOf("role" to JsonPrimitive("system"), "content" to JsonPrimitive(request.systemPrompt)))
        val userContent: JsonElement = if (request.images.isEmpty()) {
            JsonPrimitive(request.userText)
        } else {
            val parts = mutableListOf<JsonElement>(
                JsonObject(mapOf("type" to JsonPrimitive("text"), "text" to JsonPrimitive(request.userText))),
            )
            request.images.forEach { img ->
                val dataUrl = "data:${img.mimeType};base64,${img.base64Data}"
                parts.add(
                    JsonObject(
                        mapOf(
                            "type" to JsonPrimitive("image_url"),
                            "image_url" to JsonObject(mapOf("url" to JsonPrimitive(dataUrl))),
                        ),
                    ),
                )
            }
            JsonArray(parts)
        }
        val userMsg = JsonObject(mapOf("role" to JsonPrimitive("user"), "content" to userContent))
        val historyMsgs = request.history.map { turn ->
            val role = if (turn.role == "assistant") "assistant" else "user"
            JsonObject(mapOf("role" to JsonPrimitive(role), "content" to JsonPrimitive(turn.content)))
        }
        val root = mutableMapOf<String, JsonElement>(
            "model" to JsonPrimitive(request.model.trim()),
            "messages" to JsonArray(listOf(systemMsg) + historyMsgs + listOf(userMsg)),
            "stream" to JsonPrimitive(stream),
        )
        if (provider == AiProviderId.KIMI) {
            root["reasoning_effort"] = JsonPrimitive(request.reasoningEffort.ifBlank { "low" })
        } else {
            root["thinking"] = JsonObject(mapOf("type" to JsonPrimitive(if (request.deepSeekThinking) "enabled" else "disabled")))
        }
        request.maxTokens?.let { root["max_tokens"] = JsonPrimitive(it) }
        return JsonObject(root).toString()
    }
}

object GeminiBodyBuilder {
    fun buildBody(request: AiChatRequest): String {
        require(AiProviderDefaults.isSafeModelId(request.model)) { "unsafe model id" }
        val root = mutableMapOf<String, JsonElement>()
        if (request.systemPrompt.isNotBlank()) {
            root["system_instruction"] = JsonObject(
                mapOf("parts" to JsonArray(listOf(JsonObject(mapOf("text" to JsonPrimitive(request.systemPrompt)))))),
            )
        }
        val parts = mutableListOf<JsonElement>(JsonObject(mapOf("text" to JsonPrimitive(request.userText))))
        request.images.forEach { img ->
            parts.add(
                JsonObject(
                    mapOf(
                        "inline_data" to JsonObject(
                            mapOf("mime_type" to JsonPrimitive(img.mimeType), "data" to JsonPrimitive(img.base64Data)),
                        ),
                    ),
                ),
            )
        }
        val historyContents = request.history.map { turn ->
            val role = if (turn.role == "assistant") "model" else "user"
            JsonObject(
                mapOf(
                    "role" to JsonPrimitive(role),
                    "parts" to JsonArray(listOf(JsonObject(mapOf("text" to JsonPrimitive(turn.content))))),
                ),
            )
        }
        val currentUser = JsonObject(mapOf("role" to JsonPrimitive("user"), "parts" to JsonArray(parts)))
        root["contents"] = JsonArray(historyContents + listOf(currentUser))
        if (request.jsonMode || request.maxTokens != null || request.thinkingBudget != null) {
            val gc = mutableMapOf<String, JsonElement>()
            if (request.jsonMode) gc["responseMimeType"] = JsonPrimitive("application/json")
            request.maxTokens?.let { gc["maxOutputTokens"] = JsonPrimitive(it) }
            request.thinkingBudget?.let { budget ->
                gc["thinkingConfig"] = JsonObject(mapOf("thinkingBudget" to JsonPrimitive(budget)))
            }
            root["generationConfig"] = JsonObject(gc)
        }
        return JsonObject(root).toString()
    }

    fun endpoint(baseUrl: String, model: String): String {
        val cleanModel = if (AiProviderDefaults.isSafeModelId(model)) model.trim() else AiProviderDefaults.GEMINI_TEXT_MODEL
        return "${baseUrl.trim().trimEnd('/')}/models/$cleanModel:streamGenerateContent?alt=sse"
    }
}

object GeminiResponseParser {
    private val BLOCKED_FINISH_REASONS = setOf("SAFETY", "RECITATION", "PROHIBITED_CONTENT", "BLOCKLIST")

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    fun parseDataPayload(payload: String): ParsedSseLine? {
        val trimmed = payload.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed == "[DONE]") return ParsedSseLine(isDone = true)
        return runCatching {
            val element = json.parseToJsonElement(trimmed)
            val objects: List<JsonObject> = when (element) {
                is JsonArray -> element.mapNotNull { it as? JsonObject }
                is JsonObject -> listOf(element)
                else -> emptyList()
            }
            if (objects.isEmpty()) return ParsedSseLine(isDone = true)

            val deltas = StringBuilder()
            var finishReason: String? = null
            var model: String? = null
            var errorType: String? = null
            var errorMessage: String? = null

            for (obj in objects) {
                (obj["error"] as? JsonObject)?.let { err ->
                    errorType = str(err["status"]) ?: str(err["code"]) ?: "gemini_error"
                    errorMessage = str(err["message"]) ?: "Gemini 返回错误"
                }
                val feedback = obj["promptFeedback"] as? JsonObject
                val block = str(feedback?.get("blockReason"))
                if (block != null) {
                    errorType = "prompt_blocked"
                    errorMessage = "提示被 Gemini 安全策略拦截（$block）"
                }
                model = str(obj["modelVersion"]) ?: model
                val candidates = obj["candidates"] as? JsonArray
                val first = candidates?.firstOrNull() as? JsonObject
                if (first != null) {
                    finishReason = str(first["finishReason"]) ?: finishReason
                    val content = first["content"] as? JsonObject
                    val parts = content?.get("parts") as? JsonArray
                    parts?.forEach { p ->
                        val po = p as? JsonObject
                        val thought = po?.get("thought")?.let { (it as? JsonPrimitive)?.booleanOrNull }
                        if (thought != true) {
                            str(po?.get("text"))?.let { deltas.append(it) }
                        }
                    }
                }
            }
            if (errorType == null && deltas.isEmpty() && finishReason in BLOCKED_FINISH_REASONS) {
                errorType = "finish_blocked"
                errorMessage = "内容被 Gemini 安全策略拦截（$finishReason）"
            }
            if (errorType != null) {
                ParsedSseLine(errorType = errorType, errorMessage = errorMessage)
            } else {
                ParsedSseLine(contentDelta = deltas.toString(), model = model, finishReason = finishReason)
            }
        }.getOrElse {
            ParsedSseLine(errorType = "sse_parse_error", errorMessage = "Gemini 响应解析失败")
        }
    }

    fun parseHttpError(raw: String): Pair<String, String> {
        val parsed = runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
        val err = parsed?.get("error") as? JsonObject
        val type = str(err?.get("status")) ?: str(err?.get("code")) ?: "http_error"
        val msg = str(err?.get("message")) ?: "Gemini HTTP 请求失败"
        return type to msg.take(200)
    }

    private fun str(el: JsonElement?): String? {
        if (el == null || el is JsonNull) return null
        return (el as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
    }
}
