/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.ai

import com.osfans.trime.ime.ai.provider.AiChatMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.job
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

/**
 * Minimal streaming client over the platform HttpURLConnection so we reuse the
 * app's existing coroutines/serialization stack without adding OkHttp.
 */
class KimiClient(
    private val connectTimeoutMs: Int = 15_000,
    private val readTimeoutMs: Int = 120_000,
) {
    fun streamChat(
        baseUrl: String,
        model: String,
        apiKey: String,
        systemPrompt: String,
        userText: String,
        reasoningEffort: String = "low",
        maxTokens: Int? = null,
        history: List<AiChatMessage> = emptyList(),
    ): Flow<KimiStreamEvent> = flow {
        if (apiKey.isBlank() || model.isBlank()) {
            emit(KimiStreamEvent.Failure(null, "config_missing", "API Key 或 model 未配置"))
            return@flow
        }
        val body = try {
            KimiSseParser.buildRequestBody(
                model = model,
                systemPrompt = systemPrompt,
                userText = userText,
                reasoningEffort = reasoningEffort,
                maxTokens = maxTokens,
                history = history,
            )
        } catch (e: Exception) {
            emit(KimiStreamEvent.Failure(null, "invalid_request", sanitize(e.message, apiKey)))
            return@flow
        }
        val endpoint = KimiConfig.resolveEndpoint(baseUrl)
        if (!com.osfans.trime.ime.ai.provider.ProviderUrlGuard.isHttpsEndpoint(endpoint)) {
            emit(KimiStreamEvent.Failure(null, "insecure_base_url", "API 端点必须使用 https:// 安全连接（已拦截明文 HTTP）"))
            return@flow
        }
        val connection = try {
            URL(endpoint).openConnection() as HttpURLConnection
        } catch (e: Exception) {
            emit(KimiStreamEvent.Failure(null, e.javaClass.simpleName, sanitize(e.message, apiKey)))
            return@flow
        }
        connection.instanceFollowRedirects = false

        val cancelHandle = currentCoroutineContext().job.invokeOnCompletion { cause ->
            if (cause is CancellationException) runCatching { connection.disconnect() }
        }

        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = connectTimeoutMs
            connection.readTimeout = readTimeoutMs
            connection.doOutput = true
            connection.setRequestProperty("Authorization", "Bearer $apiKey")
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            connection.setRequestProperty("Accept", "text/event-stream")
            connection.setRequestProperty("Accept-Encoding", "identity")
            val bodyBytes = body.toByteArray(Charsets.UTF_8)
            connection.setFixedLengthStreamingMode(bodyBytes.size)
            connection.outputStream.use { out ->
                out.write(bodyBytes)
                out.flush()
            }

            val status = connection.responseCode
            if (status !in 200..299) {
                val errorBody = readBounded(connection.errorStream?.let { BufferedReader(InputStreamReader(it, Charsets.UTF_8)) }, MAX_ERROR_CHARS)
                val (type, message) = KimiSseParser.parseHttpErrorBody(errorBody)
                emit(KimiStreamEvent.Failure(status, type, sanitize(message, apiKey)))
                return@flow
            }

            emit(KimiStreamEvent.HttpMeta(status))
            val reader = BufferedReader(InputStreamReader(connection.inputStream, Charsets.UTF_8))
            var reportedModel: String? = null
            var finishReason: String? = null
            var terminalSent = false
            try {
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val line = reader.readLine() ?: break
                    val parsed = KimiSseParser.parseLine(line) ?: continue
                    if (parsed.errorType != null) {
                        emit(
                            KimiStreamEvent.Failure(
                                httpStatus = status,
                                errorType = parsed.errorType,
                                message = sanitize(parsed.errorMessage ?: "流式接口返回错误", apiKey),
                            ),
                        )
                        terminalSent = true
                        break
                    }
                    parsed.model?.let { reportedModel = it }
                    if (parsed.contentDelta.isNotEmpty()) {
                        emit(KimiStreamEvent.Delta(parsed.contentDelta))
                    }
                    if (parsed.finishReason != null) {
                        finishReason = parsed.finishReason
                        emit(KimiStreamEvent.Done(status, reportedModel, finishReason))
                        terminalSent = true
                        break
                    }
                    if (parsed.isDone) {
                        emit(KimiStreamEvent.Done(status, reportedModel, finishReason))
                        terminalSent = true
                        break
                    }
                }
                if (!terminalSent) {
                    emit(KimiStreamEvent.Failure(status, "stream_incomplete", "连接结束但未收到完成标记"))
                }
            } finally {
                runCatching { reader.close() }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            emit(KimiStreamEvent.Failure(null, e.javaClass.simpleName, sanitize(e.message, apiKey)))
        } finally {
            cancelHandle.dispose()
            runCatching { connection.disconnect() }
        }
    }.flowOn(Dispatchers.IO)

    private fun readBounded(reader: BufferedReader?, limit: Int): String {
        if (reader == null) return ""
        return try {
            reader.use { r ->
                val out = StringBuilder()
                val buf = CharArray(2048)
                var count = r.read(buf)
                while (count >= 0 && out.length < limit) {
                    out.append(buf, 0, minOf(count, limit - out.length))
                    count = r.read(buf)
                }
                out.toString()
            }
        } catch (_: Exception) {
            ""
        }
    }

    private fun sanitize(message: String?, apiKey: String): String {
        val raw = message?.takeIf { it.isNotBlank() } ?: "未知网络错误"
        return com.osfans.trime.jarvis.security.SecretRedactor.redact(raw, listOf(apiKey), 200)
    }

    companion object {
        private const val MAX_ERROR_CHARS = 16_384
    }
}
