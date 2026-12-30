/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.ai.session

import com.osfans.trime.ime.ai.AiStreamState
import com.osfans.trime.ime.ai.KimiStreamReducer
import com.osfans.trime.ime.ai.provider.AiChatMessage
import com.osfans.trime.ime.ai.provider.AiChatProvider
import com.osfans.trime.ime.ai.provider.AiChatRequest
import com.osfans.trime.ime.ai.provider.AiImagePart
import com.osfans.trime.ime.ai.provider.AiProviderId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.withContext

data class RunnerEndpoint(
    val baseUrl: String,
    val apiKey: String?,
    val model: String,
)

data class RunTurnParams(
    val sessionId: String,
    val source: AiSessionSource,
    val existingSession: AiChatSession?,
    val userText: String,
    val storeUserText: String,
    val kind: AiTurnKind,
    val provider: AiProviderId,
    val endpoint: RunnerEndpoint,
    val baseSystemPrompt: String,
    val length: AiAnswerLength,
    val deepMode: Boolean,
    val image: AiImagePart? = null,
    val allowNetwork: Boolean = true,
    val allowPersist: Boolean = true,
    val maxTokensOverride: Int? = null,
    val blockMessage: String = "当前输入或屏幕上下文受隐私安全闸保护，未发送、未写入历史",
    val isStale: () -> Boolean = { false },
    val onPartial: suspend (String) -> Unit = {},
)

sealed interface AiSessionResult {
    data class Ok(
        val session: AiChatSession,
        val answerText: String,
        val isTruncated: Boolean,
        val finishReason: String?,
        val httpStatus: Int,
        val elapsedMs: Long,
        val persisted: Boolean,
    ) : AiSessionResult

    data class Failed(
        val errorType: String,
        val message: String,
        val httpStatus: Int?,
        val session: AiChatSession?,
        val partialText: String = "",
    ) : AiSessionResult

    data class Blocked(val code: String, val message: String) : AiSessionResult

    data class Stale(val sessionId: String) : AiSessionResult
}

class AiSessionRunner(
    private val repository: AiHistoryRepository,
    private val providerFactory: (AiProviderId) -> AiChatProvider,
) {
    private class StaleAbortException : CancellationException("stale_ai_session_response")

    suspend fun runTurn(p: RunTurnParams): AiSessionResult {
        if (!p.allowNetwork) return AiSessionResult.Blocked("gate_blocked", p.blockMessage)
        if (p.kind in setOf(AiTurnKind.NEW_TOPIC, AiTurnKind.FOLLOW_UP, AiTurnKind.UPDATE_SNAPSHOT) && p.userText.isBlank()) {
            return AiSessionResult.Blocked("empty_question", "请先输入问题内容")
        }
        if (p.endpoint.apiKey.isNullOrBlank()) {
            return AiSessionResult.Failed("missing_api_key", "未配置 ${p.provider.displayName} API Key", null, null)
        }

        val now0 = System.currentTimeMillis()
        val base = if (p.kind == AiTurnKind.NEW_TOPIC || p.existingSession == null) {
            AiChatSession(
                sessionId = p.sessionId,
                mode = p.source.wire,
                title = AiHistoryPolicy.titleFor(p.storeUserText.ifBlank { p.userText }),
                createdAtMs = now0,
                updatedAtMs = now0,
                provider = p.provider.wire,
                model = p.endpoint.model,
            )
        } else {
            p.existingSession
        }

        val plan = AiTurnPlanner.plan(
            TurnPlanInput(
                existingSession = base,
                source = p.source,
                userText = p.userText,
                storeUserText = p.storeUserText,
                kind = p.kind,
                length = p.length,
                deepMode = p.deepMode,
                provider = p.provider,
                baseSystemPrompt = p.baseSystemPrompt,
                attachImage = p.image,
            ),
        )
        val request = AiChatRequest(
            model = p.endpoint.model,
            systemPrompt = plan.systemPrompt,
            userText = plan.userText,
            images = plan.images,
            reasoningEffort = plan.reasoningEffort,
            maxTokens = p.maxTokensOverride?.takeIf { it > 0 } ?: plan.maxTokens,
            history = plan.history,
            thinkingBudget = plan.thinkingBudget,
            deepSeekThinking = plan.deepSeekThinkingEnabled,
        )

        val provider: AiChatProvider = providerFactory(p.provider)
        val reducer = KimiStreamReducer()
        reducer.start(now0)
        try {
            provider.streamChat(p.endpoint.baseUrl, p.endpoint.apiKey, request).collect { ev ->
                if (p.isStale()) throw StaleAbortException()
                val next = reducer.onEvent(ev, System.currentTimeMillis())
                if (next is AiStreamState.Streaming) {
                    if (p.isStale()) throw StaleAbortException()
                    p.onPartial(next.text)
                }
            }
        } catch (e: StaleAbortException) {
            return AiSessionResult.Stale(base.sessionId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (p.isStale()) return AiSessionResult.Stale(base.sessionId)
            return persistFailure(p, base, "exception", e.message ?: e.javaClass.simpleName, null, "", now0)
        }

        if (p.isStale()) return AiSessionResult.Stale(base.sessionId)
        return when (val st = reducer.state) {
            is AiStreamState.Succeeded -> {
                val now = System.currentTimeMillis()
                val prevMessages = base.messages.toMutableList()
                val assistantMsg: AiChatMessage
                val displayAnswer: String
                val lastAssistantIdx = prevMessages.indexOfLast { it.role == "assistant" && it.error == null }
                if (plan.mergeWithPreviousAssistant && lastAssistantIdx >= 0) {
                    val prevA = prevMessages[lastAssistantIdx]
                    displayAnswer = prevA.content + st.text
                    assistantMsg = prevA.copy(content = displayAnswer, truncated = st.isTruncated, finishReason = st.finishReason, error = null)
                    prevMessages[lastAssistantIdx] = assistantMsg
                } else {
                    if (plan.storeUserMessage.isNotBlank()) {
                        prevMessages.add(AiChatMessage(role = "user", content = plan.storeUserMessage, createdAtMs = now))
                    }
                    displayAnswer = st.text
                    assistantMsg = AiChatMessage(
                        role = "assistant",
                        content = st.text,
                        createdAtMs = now,
                        truncated = st.isTruncated,
                        finishReason = st.finishReason,
                    )
                    prevMessages.add(assistantMsg)
                }
                val updated = base.copy(
                    updatedAtMs = now,
                    provider = p.provider.wire,
                    model = st.model ?: p.endpoint.model,
                    messages = prevMessages,
                    lastError = null,
                    lastTruncated = st.isTruncated,
                )
                val stored = persistIfAllowed(updated, p.allowPersist)
                AiSessionResult.Ok(
                    session = stored ?: updated,
                    answerText = displayAnswer,
                    isTruncated = st.isTruncated,
                    finishReason = st.finishReason,
                    httpStatus = st.httpStatus,
                    elapsedMs = st.elapsedMs,
                    persisted = stored != null,
                )
            }

            is AiStreamState.EmptyResult -> {
                val code = if (st.isTruncated) "length_empty" else "empty_result"
                val msg = if (st.isTruncated) {
                    "回答被长度截断且本轮正文为空（可能被思考预算占用，finishReason=${st.finishReason}），请点「继续」或切换更详细档位"
                } else {
                    "模型本轮未返回正文内容（finishReason=${st.finishReason ?: "-"}），可点重试"
                }
                persistFailure(p, base, code, msg, st.httpStatus, "", now0, truncatedFlag = st.isTruncated)
            }

            is AiStreamState.Failed -> persistFailure(p, base, st.errorType, st.message, st.httpStatus, st.partialText, now0)

            is AiStreamState.Streaming -> persistFailure(p, base, "stream_incomplete", "流式连接中断，未收到完成标记", st.httpStatus, st.text, now0)

            is AiStreamState.Cancelled -> AiSessionResult.Failed("cancelled", "请求已取消", null, null)

            AiStreamState.Idle -> AiSessionResult.Failed("stream_incomplete", "连接未进入生成状态", null, null)
        }
    }

    private suspend fun persistIfAllowed(session: AiChatSession, allowPersist: Boolean): AiChatSession? {
        if (!allowPersist) return null
        return runCatching {
            withContext(Dispatchers.IO) { repository.upsert(session) }
        }.getOrNull()
    }

    private suspend fun persistFailure(
        p: RunTurnParams,
        base: AiChatSession,
        code: String,
        msg: String,
        httpStatus: Int?,
        partial: String,
        nowMs: Long,
        truncatedFlag: Boolean = false,
    ): AiSessionResult.Failed {
        val now = System.currentTimeMillis()
        val list = base.messages.toMutableList()
        if (base.messages.isEmpty() || base.messages.lastOrNull()?.error == null) {
            if (p.kind != AiTurnKind.CONTINUE_TRUNCATED && base.messages.lastOrNull()?.role != "user") {
                list.add(AiChatMessage(role = "user", content = p.storeUserText.ifBlank { p.userText }.take(12_000), createdAtMs = now))
            }
        }
        list.add(
            AiChatMessage(
                role = "assistant",
                content = partial,
                createdAtMs = now,
                truncated = truncatedFlag,
                error = msg,
            ),
        )
        val updated = base.copy(
            updatedAtMs = now,
            messages = list,
            lastError = msg,
            lastTruncated = truncatedFlag,
        )
        val stored = persistIfAllowed(updated, p.allowPersist)
        return AiSessionResult.Failed(code, msg, httpStatus, stored ?: updated, partial)
    }
}
