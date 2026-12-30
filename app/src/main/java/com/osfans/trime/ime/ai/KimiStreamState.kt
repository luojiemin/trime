/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.ai

sealed interface AiStreamState {
    data object Idle : AiStreamState

    data class Streaming(
        val text: String,
        val startedAtMs: Long,
        val firstTokenAtMs: Long?,
        val httpStatus: Int?,
        val model: String?,
    ) : AiStreamState

    data class Succeeded(
        val text: String,
        val model: String?,
        val httpStatus: Int,
        val elapsedMs: Long,
    ) : AiStreamState

    data class EmptyResult(
        val model: String?,
        val httpStatus: Int,
        val elapsedMs: Long,
    ) : AiStreamState

    data class Cancelled(
        val partialText: String,
        val elapsedMs: Long,
    ) : AiStreamState

    data class Failed(
        val errorType: String,
        val message: String,
        val httpStatus: Int?,
        val partialText: String,
        val elapsedMs: Long,
    ) : AiStreamState
}

sealed interface KimiStreamEvent {
    data class HttpMeta(val httpStatus: Int, val model: String? = null) : KimiStreamEvent
    data class Delta(val content: String) : KimiStreamEvent
    data class Done(val httpStatus: Int, val model: String?, val finishReason: String?) : KimiStreamEvent
    data class Failure(
        val httpStatus: Int?,
        val errorType: String,
        val message: String,
    ) : KimiStreamEvent
}

/**
 * Pure stream accumulator. Terminal states never accept late deltas or duplicate
 * completion events, which keeps cancellation and post-apply updates idempotent.
 */
class KimiStreamReducer(initial: AiStreamState = AiStreamState.Idle) {
    var state: AiStreamState = initial
        private set

    fun start(startedAtMs: Long): AiStreamState {
        val next = AiStreamState.Streaming(
            text = "",
            startedAtMs = startedAtMs,
            firstTokenAtMs = null,
            httpStatus = null,
            model = null,
        )
        state = next
        return next
    }

    fun onEvent(event: KimiStreamEvent, nowMs: Long): AiStreamState {
        val current = state
        if (current !is AiStreamState.Streaming) return current

        val next = when (event) {
            is KimiStreamEvent.HttpMeta -> current.copy(
                httpStatus = event.httpStatus,
                model = event.model ?: current.model,
            )

            is KimiStreamEvent.Delta -> {
                if (event.content.isEmpty()) {
                    current
                } else {
                    current.copy(
                        text = current.text + event.content,
                        firstTokenAtMs = current.firstTokenAtMs ?: nowMs,
                    )
                }
            }

            is KimiStreamEvent.Done -> {
                if (current.text.isBlank()) {
                    AiStreamState.EmptyResult(
                        model = event.model ?: current.model,
                        httpStatus = event.httpStatus,
                        elapsedMs = (nowMs - current.startedAtMs).coerceAtLeast(0L),
                    )
                } else {
                    AiStreamState.Succeeded(
                        text = current.text,
                        model = event.model ?: current.model,
                        httpStatus = event.httpStatus,
                        elapsedMs = (nowMs - current.startedAtMs).coerceAtLeast(0L),
                    )
                }
            }

            is KimiStreamEvent.Failure -> AiStreamState.Failed(
                errorType = event.errorType,
                message = event.message,
                httpStatus = event.httpStatus ?: current.httpStatus,
                partialText = current.text,
                elapsedMs = (nowMs - current.startedAtMs).coerceAtLeast(0L),
            )
        }
        state = next
        return next
    }

    fun cancel(nowMs: Long): AiStreamState {
        val current = state
        if (current is AiStreamState.Streaming) {
            state = AiStreamState.Cancelled(
                partialText = current.text,
                elapsedMs = (nowMs - current.startedAtMs).coerceAtLeast(0L),
            )
        }
        return state
    }
}
