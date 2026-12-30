/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.ai

import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf

class KimiStreamReducerTest :
    BehaviorSpec({
        given("a normal streamed answer") {
            `when`("content deltas and Done arrive") {
                then("only content is accumulated and the terminal result freezes") {
                    val reducer = KimiStreamReducer()
                    reducer.start(1000L)
                    reducer.onEvent(KimiStreamEvent.HttpMeta(200), 1020L)
                    reducer.onEvent(KimiStreamEvent.Delta("你好"), 1100L)
                    reducer.onEvent(KimiStreamEvent.Delta("世界"), 1150L)

                    val done = reducer.onEvent(KimiStreamEvent.Done(200, "k3.2-flash", "stop"), 1200L)
                    done.shouldBeInstanceOf<AiStreamState.Succeeded>()
                    done.text shouldBe "你好世界"
                    done.model shouldBe "k3.2-flash"
                    done.httpStatus shouldBe 200
                    done.elapsedMs shouldBe 200L

                    reducer.onEvent(KimiStreamEvent.Delta("迟到增量"), 1250L) shouldBe done
                    reducer.onEvent(KimiStreamEvent.Done(200, "k3.2-flash", "stop"), 1260L) shouldBe done
                }
            }
        }

        given("a stream with only reasoning or whitespace") {
            `when`("no visible content is produced before Done") {
                then("state is EmptyResult rather than a blank replacement") {
                    val reasoningOnly = KimiSseParser.parseLine(
                        """data: {"model":"k3.2-flash","choices":[{"index":0,"delta":{"reasoning_content":"想很多"},"finish_reason":null}]}""",
                    )
                    val reducer = KimiStreamReducer().apply { start(0L) }
                    reasoningOnly?.contentDelta?.takeIf { it.isNotEmpty() }?.let {
                        reducer.onEvent(KimiStreamEvent.Delta(it), 10L)
                    }
                    reducer.onEvent(KimiStreamEvent.Done(200, "k3.2-flash", "length"), 50L)
                        .shouldBeInstanceOf<AiStreamState.EmptyResult>()

                    val ws = KimiStreamReducer().apply { start(0L) }
                    ws.onEvent(KimiStreamEvent.Delta("  \n"), 10L)
                    ws.onEvent(KimiStreamEvent.Done(200, "k3.2-flash", "stop"), 20L)
                        .shouldBeInstanceOf<AiStreamState.EmptyResult>()
                }
            }
        }

        given("cancellation and late network callbacks") {
            `when`("cancel happens mid-stream") {
                then("state becomes Cancelled and ignores subsequent deltas, Done or Failure") {
                    val reducer = KimiStreamReducer().apply { start(100L) }
                    reducer.onEvent(KimiStreamEvent.Delta("半截"), 150L)
                    val cancelled = reducer.cancel(200L)
                    cancelled.shouldBeInstanceOf<AiStreamState.Cancelled>()
                    cancelled.partialText shouldBe "半截"
                    cancelled.elapsedMs shouldBe 100L

                    reducer.onEvent(KimiStreamEvent.Delta("更多"), 210L) shouldBe cancelled
                    reducer.onEvent(KimiStreamEvent.Done(200, "k3.2-flash", "stop"), 220L) shouldBe cancelled
                    reducer.onEvent(KimiStreamEvent.Failure(500, "io", "closed"), 230L) shouldBe cancelled
                }
            }

            `when`("an error arrives after partial content") {
                then("Failed records partial text separately and keeps it out of replacement") {
                    val reducer = KimiStreamReducer().apply { start(0L) }
                    reducer.onEvent(KimiStreamEvent.Delta("半截"), 10L)
                    val failed = reducer.onEvent(KimiStreamEvent.Failure(503, "rate_limit", "busy"), 30L)
                    failed.shouldBeInstanceOf<AiStreamState.Failed>()
                    failed.partialText shouldBe "半截"
                    failed.httpStatus shouldBe 503
                    failed.errorType shouldBe "rate_limit"
                }
            }
        }
    })
