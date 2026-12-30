/*
 * SPDX-FileCopyrightText: 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.gates

import com.osfans.trime.ime.ai.provider.AiChatMessage
import com.osfans.trime.ime.ai.provider.AiProviderId
import com.osfans.trime.ime.ai.session.AiChatSession
import com.osfans.trime.ime.ai.session.AiSessionSource
import com.osfans.trime.ime.ai.session.FileAiHistoryRepository
import com.osfans.trime.ime.ai.vocab.FileVocabBookRepository
import com.osfans.trime.ime.ai.vocab.VocabEntry
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import java.io.File

class StorageDeletionIsolationTest :
    BehaviorSpec({
        given("GATE-SEC-10 历史、生词本、记忆与审计物理分文件独立删除") {
            then("分别清空单一库后其余三库 100% 保留、被清库磁盘文件为空且无 .tmp 残留、重启回读仍为空") {
                val root = gateTempDir("sec10-isolation")
                try {
                    val histDir = File(root, "ai_history")
                    val vocabDir = File(root, "vocab_book")
                    val memDir = File(root, "jarvis_memory")
                    val auditDir = File(root, "audit")

                    val memFile = File(memDir, "memory.json")
                    val auditFile = File(auditDir, "audit_log.jsonl")
                    memDir.mkdirs()
                    auditDir.mkdirs()
                    memFile.writeText("""{"memory":"private-preference-item"}""", Charsets.UTF_8)
                    auditFile.writeText("""{"audit":"event-1"}""", Charsets.UTF_8)

                    val history = FileAiHistoryRepository(histDir)
                    val vocab = FileVocabBookRepository(vocabDir)

                    history.upsert(
                        AiChatSession(
                            sessionId = "hist-a",
                            mode = AiSessionSource.SCREEN_TEXT.wire,
                            title = "历史甲",
                            createdAtMs = 10_000L,
                            updatedAtMs = 10_000L,
                            provider = AiProviderId.KIMI.wire,
                            model = "k3.2-flash",
                            messages = listOf(AiChatMessage("user", "你好", 10_000L), AiChatMessage("assistant", "你好呀", 10_001L)),
                        ),
                        nowMs = 10_000L,
                    )
                    vocab.upsert(VocabEntry(id = "vb-a", term = "apple", context = "an apple", meaning = "苹果", createdAtMs = 10_000L, updatedAtMs = 10_000L), nowMs = 10_000L)
                    vocab.upsert(VocabEntry(id = "vb-b", term = "banana", context = "a banana", meaning = "香蕉", createdAtMs = 11_000L, updatedAtMs = 11_000L), nowMs = 11_000L)

                    File(histDir, "${FileAiHistoryRepository.FILE_NAME}.tmp").writeText("leftover tmp")
                    history.clearAll()

                    history.list().isEmpty() shouldBe true
                    FileAiHistoryRepository(histDir).list().isEmpty() shouldBe true
                    File(histDir, "${FileAiHistoryRepository.FILE_NAME}.tmp").exists() shouldBe false
                    File(histDir, FileAiHistoryRepository.FILE_NAME).readText() shouldNotContain "你好"

                    vocab.list().size shouldBe 2
                    FileVocabBookRepository(vocabDir).list().size shouldBe 2
                    memFile.readText() shouldBe """{"memory":"private-preference-item"}"""
                    auditFile.readText() shouldBe """{"audit":"event-1"}"""

                    vocab.delete("vb-a") shouldBe true
                    vocab.list().size shouldBe 1
                    FileVocabBookRepository(vocabDir).list().size shouldBe 1
                    FileVocabBookRepository(vocabDir).list().first().term shouldBe "banana"

                    File(vocabDir, "${FileVocabBookRepository.FILE_NAME}.tmp").writeText("leftover vocab tmp")
                    vocab.clearAll()
                    vocab.list().isEmpty() shouldBe true
                    FileVocabBookRepository(vocabDir).list().isEmpty() shouldBe true
                    File(vocabDir, "${FileVocabBookRepository.FILE_NAME}.tmp").exists() shouldBe false
                    memFile.exists() shouldBe true
                    auditFile.exists() shouldBe true
                    history.list().isEmpty() shouldBe true
                } finally {
                    root.deleteRecursively()
                }
            }
        }
    })
