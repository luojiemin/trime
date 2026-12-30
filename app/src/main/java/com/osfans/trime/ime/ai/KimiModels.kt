/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.ai

import com.osfans.trime.ime.ai.provider.AiChatMessage
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

object KimiConfig {
    const val DEFAULT_BASE_URL = "https://api.kimi.com/coding/v1"
    const val DEFAULT_MODEL = "k3.2-flash"

    fun resolveEndpoint(baseUrl: String): String {
        val cleaned = baseUrl.trim().trimEnd('/')
        return if (cleaned.endsWith("/chat/completions")) {
            cleaned
        } else {
            "$cleaned/chat/completions"
        }
    }

    fun maskApiKey(key: String?): String = when {
        key.isNullOrBlank() -> "未配置"
        key.length >= 4 -> "已配置（••••${key.takeLast(4)}）"
        else -> "已配置（••••）"
    }
}

@Serializable
private data class KimiChatMessage(
    val role: String,
    val content: String,
)

@Serializable
private data class KimiChatRequest(
    val model: String,
    val messages: List<KimiChatMessage>,
    @SerialName("reasoning_effort")
    val reasoningEffort: String = "low",
    val stream: Boolean = true,
    @SerialName("max_tokens")
    val maxTokens: Int? = null,
)

data class ParsedSseLine(
    val contentDelta: String = "",
    val model: String? = null,
    val finishReason: String? = null,
    val isDone: Boolean = false,
    val errorType: String? = null,
    val errorMessage: String? = null,
)

object KimiSseParser {
    private val requestJson = Json {
        encodeDefaults = true
        explicitNulls = false
        ignoreUnknownKeys = true
    }

    fun buildRequestBody(
        model: String,
        systemPrompt: String,
        userText: String,
        reasoningEffort: String = "low",
        maxTokens: Int? = null,
        history: List<AiChatMessage> = emptyList(),
    ): String {
        require(model.isNotBlank()) { "Kimi model must be explicitly specified" }
        val historyTurns = history.map { turn ->
            KimiChatMessage(role = if (turn.role == "assistant") "assistant" else "user", content = turn.content)
        }
        return requestJson.encodeToString(
            KimiChatRequest(
                model = model.trim(),
                messages = listOf(KimiChatMessage(role = "system", content = systemPrompt)) +
                    historyTurns +
                    listOf(KimiChatMessage(role = "user", content = userText)),
                reasoningEffort = reasoningEffort.ifBlank { "low" },
                stream = true,
                maxTokens = maxTokens,
            ),
        )
    }

    /**
     * Parses one SSE line. Only [ParsedSseLine.contentDelta] is returned as user text:
     * `reasoning_content` is intentionally never read.
     */
    fun parseLine(rawLine: String): ParsedSseLine? {
        val line = rawLine.trim()
        if (line.isEmpty() || line.startsWith(":") || !line.startsWith("data:")) return null
        val payload = line.removePrefix("data:").trimStart()
        if (payload.isEmpty()) return null
        if (payload == "[DONE]") return ParsedSseLine(isDone = true)

        return runCatching {
            val obj = streamJson.parseToJsonElement(payload) as? JsonObject
                ?: return@runCatching ParsedSseLine(errorType = "sse_parse_error", errorMessage = "非对象 JSON 分片")
            val errorObj = obj["error"] as? JsonObject
            if (errorObj != null) {
                val type = stringValue(errorObj["type"]) ?: "api_error"
                val msg = stringValue(errorObj["message"]) ?: stringValue(obj["error"]) ?: "服务端返回错误对象"
                return@runCatching ParsedSseLine(errorType = type, errorMessage = msg)
            }

            val choices = obj["choices"] as? JsonArray
            val first = choices?.firstOrNull() as? JsonObject
            val delta = first?.get("delta") as? JsonObject
            val content = stringValue(delta?.get("content")) ?: ""
            val finishReason = stringValue(first?.get("finish_reason"))
            val model = stringValue(obj["model"])?.takeIf { it.isNotBlank() }

            ParsedSseLine(
                contentDelta = content,
                model = model,
                finishReason = finishReason,
            )
        }.getOrElse {
            ParsedSseLine(errorType = "sse_parse_error", errorMessage = "SSE JSON 解析失败：${it.javaClass.simpleName}")
        }
    }

    fun parseHttpErrorBody(rawBody: String): Pair<String, String> {
        val parsed = runCatching { streamJson.parseToJsonElement(rawBody) as? JsonObject }.getOrNull()
        val errorObj = parsed?.get("error") as? JsonObject
        val type = stringValue(errorObj?.get("type")) ?: stringValue(parsed?.get("type")) ?: "http_error"
        val msg = stringValue(errorObj?.get("message"))
            ?: stringValue(parsed?.get("message"))
            ?: rawBody.take(200).ifBlank { "HTTP 请求失败" }
        return type to msg
    }

    private fun stringValue(element: kotlinx.serialization.json.JsonElement?): String? {
        if (element == null || element is JsonNull) return null
        return (element as? JsonPrimitive)?.contentOrNull
    }

    private val streamJson = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }
}
