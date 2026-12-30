/*
 * SPDX-FileCopyrightText: 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.gates

import com.osfans.trime.ime.ai.provider.AiChatMessage
import com.osfans.trime.ime.ai.provider.AiChatRequest
import com.osfans.trime.ime.ai.provider.AiProviderId
import com.osfans.trime.ime.ai.provider.OpenAiCompatProvider
import com.osfans.trime.ime.ai.session.AiAnswerLength
import com.osfans.trime.ime.ai.session.AiChatSession
import com.osfans.trime.ime.ai.session.AiSessionResult
import com.osfans.trime.ime.ai.session.AiSessionRunner
import com.osfans.trime.ime.ai.session.AiSessionSource
import com.osfans.trime.ime.ai.session.AiTurnKind
import com.osfans.trime.ime.ai.session.FileAiHistoryRepository
import com.osfans.trime.ime.ai.session.RunTurnParams
import com.osfans.trime.ime.ai.session.RunnerEndpoint
import com.osfans.trime.ime.ai.vocab.FileVocabBookRepository
import com.osfans.trime.ime.ai.vocab.VocabBookPolicy
import com.osfans.trime.ime.ai.vocab.VocabEntry
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking

class OfflineDegradationGateTest :
    BehaviorSpec({
        given("GATE-SEC-01 本地优先与无 Key 优雅降级") {
            then("无 API Key 且网络通道阻断时生词本增删改查导出与历史浏览删除全可用，网络调用 == 0") {
                val root = gateTempDir("sec01-offline")
                val now = System.currentTimeMillis()
                try {
                    var httpOpenCount = 0
                    val provider = OpenAiCompatProvider(
                        id = AiProviderId.KIMI,
                        connectionFactory = {
                            httpOpenCount++
                            throw IllegalStateException("network must not be used")
                        },
                    )

                    val vocab = FileVocabBookRepository(java.io.File(root, "vocab"))
                    val saved = vocab.upsert(
                        VocabEntry(id = "v1", term = "serendipity", context = "a happy accident", meaning = "意外之喜", pageTitle = "合成页", createdAtMs = now, updatedAtMs = now),
                        nowMs = now,
                    )
                    vocab.list() shouldHaveSize 1
                    vocab.get(saved.id)!!.meaning shouldBe "意外之喜"
                    vocab.updateMeaning(saved.id, "意外之喜；机缘", nowMs = now + 1_000L)!!.meaning shouldContain "机缘"
                    VocabBookPolicy.toMarkdown(vocab.list()) shouldContain "serendipity"
                    VocabBookPolicy.toCsv(vocab.list()) shouldContain "serendipity"
                    VocabBookPolicy.search(vocab.list(), "机缘") shouldHaveSize 1
                    VocabBookPolicy.isWordOrPhrase("serendipity") shouldBe true
                    vocab.delete(saved.id) shouldBe true
                    vocab.upsert(saved, nowMs = now + 2_000L)

                    val history = FileAiHistoryRepository(java.io.File(root, "ai_history"))
                    val session = AiChatSession(
                        sessionId = "s1",
                        mode = AiSessionSource.KEYBOARD_ASK.wire,
                        title = "离线会话",
                        createdAtMs = now,
                        updatedAtMs = now,
                        provider = AiProviderId.KIMI.wire,
                        model = "k3.2-flash",
                        messages = listOf(AiChatMessage(role = "user", content = "你好", createdAtMs = now)),
                    )
                    history.upsert(session, nowMs = now) shouldNotBe null
                    history.list() shouldHaveSize 1
                    history.get("s1")!!.title shouldBe "离线会话"
                    history.search("离线") shouldHaveSize 1
                    history.delete("s1") shouldBe true
                    history.list() shouldHaveSize 0
                    history.upsert(session, nowMs = now + 3_000L)
                    history.clearAll()
                    history.list() shouldHaveSize 0

                    runBlocking {
                        val cfgEvents = provider.streamChat(
                            baseUrl = "https://api.kimi.com/coding/v1",
                            apiKey = "",
                            request = AiChatRequest(model = "k3.2-flash", systemPrompt = "sys", userText = "hi"),
                        ).toList()
                        cfgEvents.single().shouldBeInstanceOf<com.osfans.trime.ime.ai.KimiStreamEvent.Failure>().errorType shouldBe "config_missing"

                        val countingProvider = CountingFakeProvider()
                        val runner = AiSessionRunner(history) { countingProvider }
                        val r = runner.runTurn(
                            RunTurnParams(
                                sessionId = "offline-run",
                                source = AiSessionSource.SCREEN_TEXT,
                                existingSession = null,
                                userText = "总结",
                                storeUserText = "总结",
                                kind = AiTurnKind.NEW_TOPIC,
                                provider = AiProviderId.KIMI,
                                endpoint = RunnerEndpoint("https://api.kimi.com/coding/v1", null, "k3.2-flash"),
                                baseSystemPrompt = "sys",
                                length = AiAnswerLength.STANDARD,
                                deepMode = false,
                            ),
                        )
                        r.shouldBeInstanceOf<AiSessionResult.Failed>().errorType shouldBe "missing_api_key"
                        countingProvider.calls.get() shouldBe 0
                    }
                    httpOpenCount shouldBe 0
                } finally {
                    root.deleteRecursively()
                }
            }
        }
    })
