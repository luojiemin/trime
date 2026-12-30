/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.ai.session

import com.osfans.trime.ime.ai.KimiStreamEvent
import com.osfans.trime.ime.ai.provider.AiChatProvider
import com.osfans.trime.ime.ai.provider.AiChatRequest
import com.osfans.trime.ime.ai.provider.AiImagePart
import com.osfans.trime.ime.ai.provider.AiProviderId
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import java.io.File

private class ThreeEntryFakeProvider : AiChatProvider {
    override val id: AiProviderId = AiProviderId.KIMI
    val seen = mutableListOf<AiChatRequest>()

    override fun streamChat(baseUrl: String, apiKey: String, request: AiChatRequest): Flow<KimiStreamEvent> {
        seen.add(request)
        val events: List<KimiStreamEvent> = when {
            request.userText.contains("触发截断") -> listOf(KimiStreamEvent.Delta("详细第一段"), KimiStreamEvent.Done(200, "k3.2-flash", "length"))
            request.userText.contains("继续写完剩余") -> listOf(KimiStreamEvent.Delta("，详细第二段（补全）"), KimiStreamEvent.Done(200, "k3.2-flash", "stop"))
            request.userText.contains("展开") || request.systemPrompt.contains("继续展开") -> listOf(KimiStreamEvent.Delta("展开补充：例子与注意事项"), KimiStreamEvent.Done(200, "k3.2-flash", "stop"))
            request.images.isNotEmpty() -> listOf(KimiStreamEvent.Delta("首轮看图回答"), KimiStreamEvent.Done(200, "k3.2-flash", "stop"))
            else -> listOf(KimiStreamEvent.Delta("回答：" + request.userText.take(12)), KimiStreamEvent.Done(200, "k3.2-flash", "stop"))
        }
        return flow { events.forEach { emit(it) } }
    }
}

class AiThreeEntryIntegrationTest :
    BehaviorSpec({
        given("三入口本地合成集成：问键盘/问屏幕/问文字共库、追问不自动附图、重启留存、搜索与继续展开/截断继续") {
            then("一条 Runner 跑通三种来源并跨实例重启恢复；详细与继续展开及截断继续行为真实落库") {
                runBlocking {
                    val dir = java.nio.file.Files.createTempDirectory("ai-387-e2e").toFile()
                    val fake = ThreeEntryFakeProvider()
                    var retention = "30"
                    try {
                        val repo1 = FileAiHistoryRepository(dir, retentionSetting = { retention })
                        val runner = AiSessionRunner(repo1) { fake }
                        val ep = RunnerEndpoint("https://local.fake", "test-key-never-store", "k3.2-flash")

                        val kb = runner.runTurn(
                            RunTurnParams(
                                "s-kb-1", AiSessionSource.KEYBOARD_ASK, null, "键盘问：什么是合成概念", "键盘问：什么是合成概念",
                                AiTurnKind.NEW_TOPIC, AiProviderId.KIMI, ep, "base", AiAnswerLength.STANDARD, false,
                            ),
                        ) as AiSessionResult.Ok

                        val secretImgPayload = "QUJDREVGR0hJSktMTU5P" + "X".repeat(300)
                        val scFirst = runner.runTurn(
                            RunTurnParams(
                                "s-sc-1", AiSessionSource.SCREEN_IMAGE, null, "屏幕首轮问题", "合成屏幕摘要文字SCREEN_TXT\n问：屏幕上是什么",
                                AiTurnKind.NEW_TOPIC, AiProviderId.KIMI, ep, "screen base", AiAnswerLength.STANDARD, false,
                                image = AiImagePart("image/jpeg", secretImgPayload),
                            ),
                        ) as AiSessionResult.Ok

                        val scFollow = runner.runTurn(
                            RunTurnParams(
                                "s-sc-1", AiSessionSource.SCREEN_IMAGE, scFirst.session, "屏幕后续文字追问", "屏幕后续文字追问",
                                AiTurnKind.FOLLOW_UP, AiProviderId.KIMI, ep, "screen base", AiAnswerLength.STANDARD, false,
                                image = AiImagePart("image/jpeg", secretImgPayload),
                            ),
                        ) as AiSessionResult.Ok

                        val txtFirst = runner.runTurn(
                            RunTurnParams(
                                "s-txt-1", AiSessionSource.SCREEN_TEXT, null, "纯文字问历史前的问题", "纯文字问历史前的问题",
                                AiTurnKind.NEW_TOPIC, AiProviderId.KIMI, ep, "base", AiAnswerLength.BRIEF, false,
                            ),
                        ) as AiSessionResult.Ok

                        // 详细档 + 截断继续（同一会话）
                        val truncTurn = runner.runTurn(
                            RunTurnParams(
                                "s-det", AiSessionSource.KEYBOARD_ASK, null, "触发截断的复杂问题", "触发截断的复杂问题",
                                AiTurnKind.NEW_TOPIC, AiProviderId.KIMI, ep, "base", AiAnswerLength.DETAILED, false,
                            ),
                        ) as AiSessionResult.Ok
                        val contTurn = runner.runTurn(
                            RunTurnParams(
                                "s-det", AiSessionSource.KEYBOARD_ASK, truncTurn.session, "", "继续",
                                AiTurnKind.CONTINUE_TRUNCATED, AiProviderId.KIMI, ep, "base", AiAnswerLength.DETAILED, false,
                            ),
                        ) as AiSessionResult.Ok
                        val expandTurn = runner.runTurn(
                            RunTurnParams(
                                "s-det", AiSessionSource.KEYBOARD_ASK, contTurn.session, "", "继续展开",
                                AiTurnKind.EXPAND, AiProviderId.KIMI, ep, "base", AiAnswerLength.DETAILED, false,
                            ),
                        ) as AiSessionResult.Ok

                        // 核对请求层：键盘首轮详细 8192、截断续答 >=8192、继续展开使用所选详细档、屏追问未附图
                        fake.seen[0].images shouldBe emptyList()
                        fake.seen[1].images.size shouldBe 1
                        fake.seen[2].images shouldBe emptyList()
                        fake.seen[2].history.joinToString("\n") { it.content } shouldContain "SCREEN_TXT"
                        fake.seen.first { it.userText == "触发截断的复杂问题" }.maxTokens shouldBe 8_192
                        fake.seen.first { it.userText.contains("请在上一条回答基础上继续展开") }.maxTokens shouldBe 8_192

                        contTurn.answerText shouldBe "详细第一段，详细第二段（补全）"
                        contTurn.isTruncated shouldBe false
                        expandTurn.answerText shouldContain "展开补充"

                        // 模拟重启：全新 Repository 实例与全新内存会话对象，从磁盘加载打开历史并继续追问
                        val repo2 = FileAiHistoryRepository(dir, retentionSetting = { retention })
                        val runner2 = AiSessionRunner(repo2) { fake }
                        val all = repo2.list(nowMs = System.currentTimeMillis())
                        all.map { it.source }.toSet() shouldBe setOf(AiSessionSource.KEYBOARD_ASK, AiSessionSource.SCREEN_IMAGE, AiSessionSource.SCREEN_TEXT)
                        repo2.search("SCREEN_TXT", nowMs = System.currentTimeMillis()).map { it.sessionId } shouldBe listOf("s-sc-1")

                        val reopened = repo2.get("s-kb-1")!!
                        val afterRestartFollow = runner2.runTurn(
                            RunTurnParams(
                                reopened.sessionId, reopened.source, reopened, "重启后的追问", "重启后的追问",
                                AiTurnKind.FOLLOW_UP, AiProviderId.KIMI, ep, "base", AiAnswerLength.BRIEF, false,
                            ),
                        ) as AiSessionResult.Ok
                        afterRestartFollow.session.messages.size shouldBe 4
                        (kb.session.messages.size == 2) shouldBe true
                        (txtFirst.session.messages.size == 2) shouldBe true
                        (scFollow.session.source == AiSessionSource.SCREEN_IMAGE) shouldBe true

                        // 原始磁盘文件无截图 base64、无 API Key
                        val raw = File(dir, FileAiHistoryRepository.FILE_NAME).readText(Charsets.UTF_8)
                        raw shouldNotContain secretImgPayload
                        raw shouldNotContain "data:image"
                        raw shouldNotContain "test-key-never-store"
                        raw shouldContain "详细第一段，详细第二段（补全）"

                        // 默认 30 天保留设置下插入 31 天前更新会话被修剪，保留近 1 天会话
                        val baseNow = System.currentTimeMillis()
                        val expiredOld = kb.session.copy(sessionId = "s-old31", updatedAtMs = baseNow - 31 * AiHistoryPolicy.DAY_MS, createdAtMs = baseNow - 31 * AiHistoryPolicy.DAY_MS)
                        repo2.upsert(expiredOld, nowMs = expiredOld.updatedAtMs)
                        retention = "30"
                        val prunedIds = repo2.list(nowMs = baseNow).map { it.sessionId }
                        (prunedIds.contains("s-old31")) shouldBe false
                        (prunedIds.contains("s-det")) shouldBe true

                        (AiHistoryPolicy.retentionWindowMs("30") == 30 * AiHistoryPolicy.DAY_MS) shouldBe true
                    } finally {
                        dir.deleteRecursively()
                    }
                }
            }
        }
    })
