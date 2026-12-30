/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.ai.provider

import com.osfans.trime.ime.ai.KimiClient
import com.osfans.trime.ime.ai.KimiSseParser
import com.osfans.trime.ime.ai.KimiStreamEvent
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

class OpenAiCompatProvider(
    override val id: AiProviderId,
    private val connectTimeoutMs: Int = 15_000,
    private val readTimeoutMs: Int = 120_000,
    private val connectionFactory: (URL) -> HttpURLConnection = { url -> url.openConnection() as HttpURLConnection },
) : AiChatProvider {
    init {
        require(id == AiProviderId.KIMI || id == AiProviderId.DEEPSEEK) { "OpenAICompatProvider only supports Kimi/DeepSeek" }
    }

    fun endpointFor(baseUrl: String): String {
        val cleaned = baseUrl.trim().trimEnd('/')
        return if (cleaned.endsWith("/chat/completions")) cleaned else "$cleaned/chat/completions"
    }

    override fun streamChat(
        baseUrl: String,
        apiKey: String,
        request: AiChatRequest,
    ): Flow<KimiStreamEvent> = flow {
        if (apiKey.isBlank() || request.model.isBlank()) {
            emit(KimiStreamEvent.Failure(null, "config_missing", "API Key 或 model 未配置"))
            return@flow
        }
        val endpoint = endpointFor(baseUrl)
        if (!ProviderUrlGuard.isHttpsEndpoint(endpoint)) {
            emit(KimiStreamEvent.Failure(null, "insecure_base_url", "API 端点必须使用 https:// 安全连接（已拦截明文 HTTP）"))
            return@flow
        }
        val body = try {
            OpenAiChatBodyBuilder.buildBody(id, request, stream = true)
        } catch (e: Exception) {
            emit(KimiStreamEvent.Failure(null, "invalid_request", sanitize(e.message, apiKey)))
            return@flow
        }
        val connection = try {
            connectionFactory(URL(endpoint))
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
                val errBody = readBounded(connection.errorStream?.let { BufferedReader(InputStreamReader(it, Charsets.UTF_8)) })
                val (type, msg) = KimiSseParser.parseHttpErrorBody(errBody)
                emit(KimiStreamEvent.Failure(status, type, sanitize(msg, apiKey)))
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
                        emit(KimiStreamEvent.Failure(status, parsed.errorType, sanitize(parsed.errorMessage ?: "流式接口返回错误", apiKey)))
                        terminalSent = true
                        break
                    }
                    parsed.model?.let { reportedModel = it }
                    if (parsed.contentDelta.isNotEmpty()) emit(KimiStreamEvent.Delta(parsed.contentDelta))
                    if (parsed.finishReason != null || parsed.isDone) {
                        emit(KimiStreamEvent.Done(status, reportedModel, parsed.finishReason ?: finishReason))
                        terminalSent = true
                        break
                    }
                }
                if (!terminalSent) emit(KimiStreamEvent.Failure(status, "stream_incomplete", "连接结束但未收到完成标记"))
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

    private fun readBounded(reader: BufferedReader?): String {
        if (reader == null) return ""
        return try {
            reader.use { r ->
                val out = StringBuilder()
                val buf = CharArray(2048)
                var n = r.read(buf)
                while (n >= 0 && out.length < 16_384) {
                    out.append(buf, 0, minOf(n, 16_384 - out.length))
                    n = r.read(buf)
                }
                out.toString()
            }
        } catch (_: Exception) {
            ""
        }
    }

    private fun sanitize(message: String?, apiKey: String): String {
        val raw = message?.takeIf { it.isNotBlank() } ?: "网络请求失败"
        return com.osfans.trime.jarvis.security.SecretRedactor.redact(raw, listOf(apiKey), 200)
    }
}

class KimiChatProviderAdapter(
    private val pureTextClient: KimiClient = KimiClient(),
    private val multimodal: OpenAiCompatProvider = OpenAiCompatProvider(AiProviderId.KIMI),
) : AiChatProvider {
    override val id: AiProviderId = AiProviderId.KIMI

    override fun streamChat(
        baseUrl: String,
        apiKey: String,
        request: AiChatRequest,
    ): Flow<KimiStreamEvent> = if (request.images.isEmpty()) {
        pureTextClient.streamChat(
            baseUrl = baseUrl,
            model = request.model,
            apiKey = apiKey,
            systemPrompt = request.systemPrompt,
            userText = request.userText,
            reasoningEffort = request.reasoningEffort,
            maxTokens = request.maxTokens,
            history = request.history,
        )
    } else {
        multimodal.streamChat(baseUrl, apiKey, request)
    }
}
