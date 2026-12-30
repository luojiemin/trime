/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.ai.session

import com.osfans.trime.ime.ai.provider.AiChatMessage
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import java.io.File

class AiHistoryStoreTest :
    BehaviorSpec({
        fun session(id: String, updatedAt: Long, title: String = "标题$id", body: String = "内容$id", mode: String = AiSessionSource.SCREEN_TEXT.wire) = AiChatSession(
            sessionId = id,
            mode = mode,
            title = title,
            createdAtMs = updatedAt - 1_000L,
            updatedAtMs = updatedAt,
            provider = "kimi",
            model = "k3.2-flash",
            messages = listOf(
                AiChatMessage(role = "user", content = body, createdAtMs = updatedAt - 900L),
                AiChatMessage(role = "assistant", content = "回答$body", createdAtMs = updatedAt),
            ),
        )

        given("FileAiHistoryRepository 私有 JSON 持久化、重启留存与序列化字段") {
            then("新实例（模拟进程重启）读回 sessionId/mode/title/时间/provider/model/消息role与截断错误状态") {
                val dir = java.nio.file.Files.createTempDirectory("ai-hist-persist").toFile()
                try {
                    val now = System.currentTimeMillis()
                    val store1 = FileAiHistoryRepository(dir)
                    val s = session("s-restart", now, mode = AiSessionSource.SCREEN_IMAGE.wire).copy(
                        lastTruncated = true,
                        lastError = "上次某轮调用失败说明",
                        messages = listOf(
                            AiChatMessage(role = "user", content = "屏幕文字摘要问题", createdAtMs = now - 100),
                            AiChatMessage(role = "assistant", content = "半截回答", createdAtMs = now, truncated = true, finishReason = "length"),
                        ),
                    )
                    store1.upsert(s, nowMs = now) != null
                    val store2 = FileAiHistoryRepository(dir)
                    val loaded = store2.get("s-restart")
                    loaded?.sessionId shouldBe "s-restart"
                    loaded?.mode shouldBe AiSessionSource.SCREEN_IMAGE.wire
                    loaded?.provider shouldBe "kimi"
                    loaded?.model shouldBe "k3.2-flash"
                    loaded?.lastTruncated shouldBe true
                    loaded?.lastError shouldContain "失败"
                    loaded?.messages?.size shouldBe 2
                    loaded?.messages?.get(1)?.role shouldBe "assistant"
                    loaded?.messages?.get(1)?.truncated shouldBe true
                    loaded?.messages?.get(1)?.finishReason shouldBe "length"
                } finally {
                    dir.deleteRecursively()
                }
            }

            then("磁盘只含文字：图片 data URL/base64/API Key 被清洗，字段中无图片base64结构") {
                val dir = java.nio.file.Files.createTempDirectory("ai-hist-clean").toFile()
                try {
                    val now = System.currentTimeMillis()
                    val store = FileAiHistoryRepository(dir)
                    val payload = "A".repeat(400)
                    val dirty = session(
                        "s-dirty",
                        now,
                        body = "图 data:image/jpeg;base64,$payload 尾 key=sk-abcdef1234567890 g=AIzaSyDUMMY1234567890abcdefg",
                    )
                    store.upsert(dirty, nowMs = now)
                    val rawFile = File(dir, FileAiHistoryRepository.FILE_NAME).readText(Charsets.UTF_8)
                    rawFile shouldNotContain payload
                    rawFile shouldNotContain "data:image/jpeg"
                    rawFile shouldNotContain "sk-abcdef1234567890"
                    rawFile shouldNotContain "AIzaSyDUMMY1234567890abcdefg"
                    rawFile shouldNotContain "base64Data"
                    rawFile shouldContain "[REDACTED_KEY]"
                } finally {
                    dir.deleteRecursively()
                }
            }
        }

        given("保留期选项 7天/默认30天/永久与容量上限确定性淘汰") {
            then("默认 30 天：29 天保留、30天+1ms 淘汰；7 天选项淘汰 8 天前；forever 保留 400 天前") {
                val base = System.currentTimeMillis()
                val repo = InMemoryAiHistoryRepository()
                repo.upsert(session("d29", base - 29 * AiHistoryPolicy.DAY_MS), nowMs = base)
                repo.upsert(session("d31", base - 30 * AiHistoryPolicy.DAY_MS - 2L), nowMs = base - 30 * AiHistoryPolicy.DAY_MS - 2L)
                repo.upsert(session("exact30", base - 30 * AiHistoryPolicy.DAY_MS), nowMs = base - 30 * AiHistoryPolicy.DAY_MS)
                // list() without pruning other sessions must evaluate all against fixed nowMs
                val with30 = AiHistoryPolicy.prune(
                    listOf(
                        session("d29", base - 29 * AiHistoryPolicy.DAY_MS),
                        session("d30expired", base - 30 * AiHistoryPolicy.DAY_MS - 1L),
                        session("exact30", base - 30 * AiHistoryPolicy.DAY_MS),
                    ),
                    nowMs = base,
                    retentionSetting = "30",
                ).map { it.sessionId }
                with30 shouldBe listOf("d29", "exact30")

                val with7 = AiHistoryPolicy.prune(
                    listOf(session("d6", base - 6 * AiHistoryPolicy.DAY_MS), session("d8", base - 8 * AiHistoryPolicy.DAY_MS)),
                    nowMs = base,
                    retentionSetting = "7",
                ).map { it.sessionId }
                with7 shouldBe listOf("d6")

                val forever = AiHistoryPolicy.prune(
                    listOf(session("d400", base - 400 * AiHistoryPolicy.DAY_MS)),
                    nowMs = base,
                    retentionSetting = "forever",
                ).map { it.sessionId }
                forever shouldBe listOf("d400")
                AiHistoryPolicy.retentionWindowMs("unknown") shouldBe (30 * AiHistoryPolicy.DAY_MS)
                AiHistoryPolicy.retentionWindowMs("30") shouldBe (30 * AiHistoryPolicy.DAY_MS)
            }

            then("maxSessions 按 updatedAtMs 最旧淘汰且同时间按 sessionId 稳定排序；maxTotalChars 淘汰最旧会话") {
                val base = System.currentTimeMillis()
                val bigBody = "x".repeat(60)
                val sessions = listOf(
                    session("c", base - 100, body = bigBody),
                    session("b", base - 200, body = bigBody),
                    session("a", base - 300, body = bigBody),
                    session("d", base, body = bigBody),
                )
                val cappedCount = AiHistoryPolicy.prune(sessions, base, "forever", maxSessions = 2)
                cappedCount.map { it.sessionId } shouldBe listOf("d", "c")
                val tie = AiHistoryPolicy.prune(
                    listOf(session("z", base), session("a", base)),
                    base,
                    "forever",
                    maxSessions = 1,
                )
                tie.single().sessionId shouldBe "a"

                val cappedChars = AiHistoryPolicy.prune(sessions, base, "forever", maxTotalChars = 250)
                cappedChars.sumOf { AiHistoryPolicy.sessionChars(it) } shouldBe 250
                cappedChars.map { it.sessionId } shouldBe listOf("d", "c")
            }

            then("list/upsert 集成保留期并原子落盘；文件路径在指定私有目录") {
                val dir = java.nio.file.Files.createTempDirectory("ai-hist-ret").toFile()
                try {
                    val now = System.currentTimeMillis()
                    val repo = FileAiHistoryRepository(dir, retentionSetting = { "7" })
                    repo.storageFilePath().contains("ai_chat_history.json") shouldBe true
                    repo.upsert(session("old8", now - 8 * AiHistoryPolicy.DAY_MS), nowMs = now - 8 * AiHistoryPolicy.DAY_MS)
                    repo.upsert(session("new1", now), nowMs = now)
                    val listed = repo.list(nowMs = now).map { it.sessionId }
                    listed shouldBe listOf("new1")
                } finally {
                    dir.deleteRecursively()
                }
            }
        }

        given("历史搜索、单条删除与二次确认清空语义对应的存储操作") {
            then("搜索匹配标题或正文且忽略大小写、按最近更新排序、单条删除只删目标、清空后可重载验证为空") {
                val dir = java.nio.file.Files.createTempDirectory("ai-hist-crud").toFile()
                try {
                    val now = System.currentTimeMillis()
                    val store = FileAiHistoryRepository(dir)
                    store.upsert(session("s1", now - 200, title = "Kotlin 协程", body = "flow 用法"), nowMs = now - 200)
                    store.upsert(session("s2", now - 100, title = "旅游计划", body = "去杭州看湖"), nowMs = now - 100)
                    store.upsert(session("s3", now, title = "英语拼读", body = "PHONICS 练习"), nowMs = now)

                    store.search("协程", nowMs = now).map { it.sessionId } shouldBe listOf("s1")
                    store.search("phonics", nowMs = now).map { it.sessionId } shouldBe listOf("s3")
                    store.search("", nowMs = now).map { it.sessionId } shouldBe listOf("s3", "s2", "s1")
                    val previewSession = session("p", now).copy(messages = listOf(AiChatMessage(role = "user", content = "第一行\n第二行预览")))
                    AiHistoryPolicy.previewOf(previewSession).startsWith("第一行") shouldBe true

                    store.delete("s2") shouldBe true
                    store.delete("s2") shouldBe false
                    val storeReloaded = FileAiHistoryRepository(dir)
                    storeReloaded.list(now).map { it.sessionId } shouldBe listOf("s3", "s1")

                    storeReloaded.clearAll()
                    FileAiHistoryRepository(dir).list(now) shouldBe emptyList()
                } finally {
                    dir.deleteRecursively()
                }
            }
        }
    })
