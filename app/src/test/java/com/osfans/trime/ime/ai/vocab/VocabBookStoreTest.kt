/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.ai.vocab

import com.osfans.trime.ime.ai.session.AiChatSession
import com.osfans.trime.ime.ai.session.FileAiHistoryRepository
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import java.nio.file.Files

class VocabBookStoreTest :
    BehaviorSpec({
        fun entry(term: String, context: String = "ctx", meaning: String = "", id: String = "id-" + term + context.hashCode()) = VocabEntry(
            id = id,
            term = term,
            context = context,
            meaning = meaning,
            pageTitle = "示例页",
            sourceUrl = "https://example.com/a",
            createdAtMs = 1_000L,
            updatedAtMs = 1_000L,
        )

        fun <T> withTempDir(block: (java.io.File) -> T): T {
            val dir = Files.createTempDirectory("vocab-book-test").toFile()
            try {
                return block(dir)
            } finally {
                dir.deleteRecursively()
            }
        }

        given("词条判定与选区提取") {
            then("单词/短语长度与标点边界") {
                VocabBookPolicy.isWordOrPhrase(" apple ") shouldBe true
                VocabBookPolicy.isWordOrPhrase("phrasal verb") shouldBe true
                VocabBookPolicy.isWordOrPhrase("") shouldBe false
                VocabBookPolicy.isWordOrPhrase("   ") shouldBe false
                VocabBookPolicy.isWordOrPhrase("a".repeat(81)) shouldBe false
                VocabBookPolicy.isWordOrPhrase("这是一句完整的话。") shouldBe false
                VocabBookPolicy.isWordOrPhrase("第一行\n第二行") shouldBe false
            }

            then("有合法选区取选区文本，无选区回退短字段文本且可判长短") {
                VocabBookPolicy.candidateFromBounds("hello world here", 0, 5) shouldBe "hello"
                VocabBookPolicy.candidateFromBounds("single", 3, 3) shouldBe "single"
                val longSent = "这是一个非常长的句子".repeat(30)
                VocabBookPolicy.isWordOrPhrase(VocabBookPolicy.candidateFromBounds(longSent, 0, 0)) shouldBe false
            }
        }

        given("去重、更新、搜索、编辑与删除") {
            then("同词同语境重复加入只更新不重复建行且保留 createdAt") {
                val repo = InMemoryVocabBookRepository()
                val e1 = repo.upsert(entry("Apple", "I ate an apple", meaning = "苹果(初版)"), nowMs = 1_000L)
                val e2 = repo.upsert(entry("apple", "I ate an apple", meaning = "苹果；苹果树"), nowMs = 2_000L)
                e1.id shouldBe e2.id
                e2.createdAtMs shouldBe 1_000L
                e2.updatedAtMs shouldBe 2_000L
                e2.meaning shouldBe "苹果；苹果树"
                repo.list().size shouldBe 1
            }

            then("同词不同语境可分别留存；新释义为空时不覆盖旧释义") {
                val repo = InMemoryVocabBookRepository()
                repo.upsert(entry("apple", "fruit context", meaning = "水果"), nowMs = 10)
                repo.upsert(entry("apple", "company context", meaning = "苹果公司"), nowMs = 20)
                repo.upsert(entry("apple", "fruit context", meaning = ""), nowMs = 30)
                repo.list().size shouldBe 2
                VocabBookPolicy.search(repo.list(), "fruit").first().meaning shouldBe "水果"
            }

            then("搜索覆盖词条、释义与语境且不区分大小写；编辑与删除精确生效") {
                val repo = InMemoryVocabBookRepository()
                val a = repo.upsert(entry("Serendipity", "lucky chance", "意外发现珍奇事物"), nowMs = 1)
                repo.upsert(entry("ephemeral", "lasting shortly", "短暂的"), nowMs = 2)
                VocabBookPolicy.search(repo.list(), "SERENDIP").map { it.id } shouldBe listOf(a.id)
                VocabBookPolicy.search(repo.list(), "短暂").size shouldBe 1
                VocabBookPolicy.search(repo.list(), "lucky").size shouldBe 1
                repo.updateMeaning(a.id, "更新后的释义", nowMs = 99)?.meaning shouldBe "更新后的释义"
                repo.delete(a.id) shouldBe true
                repo.get(a.id) shouldBe null
                repo.list().size shouldBe 1
            }
        }

        given("导出 Markdown/CSV 格式") {
            then("Markdown 含词条、释义、语境与来源；CSV 正确转义逗号与引号") {
                val e = entry("apple, \"red\"", context = "line1\nline2", meaning = "苹果 \"果\"，红", id = "x1")
                val md = VocabBookPolicy.toMarkdown(listOf(e))
                md shouldContain "## apple"
                md shouldContain "来源：示例页"
                val csv = VocabBookPolicy.toCsv(listOf(e))
                csv.trim().lines().size shouldBe 2
                csv shouldContain "\"apple, \"\"red\"\"\""
                csv shouldContain "\"苹果 \"\"果\"\"，红\""
                csv shouldContain "\"line1 line2\""
            }
        }

        given("容量上限、原子写与重启留存") {
            then("超出 maxEntries 按 updatedAt 淘汰最旧词条") {
                val repo = InMemoryVocabBookRepository(maxEntries = 5)
                for (i in 1..12) {
                    repo.upsert(entry("w$i", "ctx$i", "m$i"), nowMs = i.toLong())
                }
                val ids = repo.list().map { it.term }
                ids.size shouldBe 5
                ids shouldBe listOf("w12", "w11", "w10", "w9", "w8")
            }

            then("文件仓库写入后新实例读取仍在，损坏文件回退不崩溃，.tmp 不残留") {
                withTempDir { dir ->
                    val r1 = FileVocabBookRepository(dir)
                    r1.upsert(entry("persist", "ctx", "释义"), nowMs = 5_000L)
                    val r2 = FileVocabBookRepository(dir)
                    r2.list().size shouldBe 1
                    r2.list().first().term shouldBe "persist"
                    java.io.File(dir, FileVocabBookRepository.FILE_NAME + ".tmp").exists() shouldBe false

                    java.io.File(dir, FileVocabBookRepository.FILE_NAME).writeText("{broken json")
                    val r3 = FileVocabBookRepository(dir)
                    r3.list() shouldBe emptyList()
                }
            }

            then("清理问历史不会删除生词本（目录与仓库完全分离）") {
                withTempDir { root ->
                    val histDir = java.io.File(root, "ai_history")
                    val vocabDir = java.io.File(root, "vocab_book")
                    val vocabRepo = FileVocabBookRepository(vocabDir)
                    vocabRepo.upsert(entry("keepme", "ctx", "保留"), nowMs = 10)

                    val histRepo = FileAiHistoryRepository(histDir)
                    histRepo.upsert(
                        AiChatSession("s1", "screen_text", "历史标题", 1, 1, "kimi", "k3.2-flash"),
                        nowMs = 10,
                    )
                    histRepo.clearAll()

                    val reloadedVocab = FileVocabBookRepository(vocabDir)
                    reloadedVocab.list().map { it.term } shouldBe listOf("keepme")
                }
            }
        }

        given("AI 释义触发隐私与设置规则") {
            then("只有显式点击或用户开启自动设置且隐私闸通过才请求 AI") {
                VocabBookPolicy.shouldRequestAiMeaning(autoSettingEnabled = false, userExplicitTap = false, gateAllowed = true) shouldBe false
                VocabBookPolicy.shouldRequestAiMeaning(autoSettingEnabled = false, userExplicitTap = true, gateAllowed = true) shouldBe true
                VocabBookPolicy.shouldRequestAiMeaning(autoSettingEnabled = true, userExplicitTap = false, gateAllowed = true) shouldBe true
                VocabBookPolicy.shouldRequestAiMeaning(autoSettingEnabled = true, userExplicitTap = true, gateAllowed = false) shouldBe false
            }
        }
    })
