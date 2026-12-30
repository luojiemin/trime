/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.data.obsidian

import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.util.TimeZone

class MarkdownTodoParserTest :
    BehaviorSpec({
        given("markdown files with CRLF, code fences and normal bullets") {
            val content = "# 测试笔记\r\n- 普通列表项\r\n- [ ] 买牛奶\r\n\r\n```\r\n- [ ] 代码块里不算\r\n```\r\n  * [x] 已完成的任务\r\n+ [ ] 加号任务  \r\n最后无换行"

            then("only real checkbox lines outside code fences are parsed") {
                val items = MarkdownTodoParser.parse("todo.md", "doc1", content)
                items.size shouldBe 3
                items.map { it.checked } shouldBe listOf(false, true, false)
                items.map { it.text } shouldBe listOf("买牛奶", "已完成的任务", "加号任务")
            }

            then("toggle changes only the single bracket character and preserves every CRLF byte") {
                val item = MarkdownTodoParser.parse("todo.md", "doc1", content).first()
                val updated = MarkdownTodoParser.toggle(content, item)
                val expected = content.replaceFirst("- [ ] 买牛奶", "- [x] 买牛奶")
                updated shouldBe expected
                updated!!.count { it == '\r' } shouldBe content.count { it == '\r' }
            }

            then("lineIndex drift falls back to unique rawLine match but ambiguous duplicates are refused") {
                val base = MarkdownTodoParser.parse("todo.md", "doc1", "第一行\n- [ ] 任务A\n").first()
                val shifted = MarkdownTodoParser.toggle("插入了新行\n" + "第一行\n- [ ] 任务A\n", base)
                shifted shouldBe "插入了新行\n第一行\n- [x] 任务A\n"

                val dup = MarkdownTodoParser.parse("todo.md", "doc1", "- [ ] 重复\n- [ ] 重复\n").first()
                MarkdownTodoParser.toggle("头部\n- [ ] 重复\n- [ ] 重复\n", dup) shouldBe null
            }
        }

        given("appending todo and note lines") {
            then("append preserves existing content and never glues lines together") {
                val first = MarkdownTodoParser.appendCheckboxItem("已有内容", "新待办")
                first shouldBe "已有内容\n- [ ] 新待办\n"
                val second = MarkdownTodoParser.appendCheckboxItem(first!!, "第二条")
                second shouldBe "已有内容\n- [ ] 新待办\n- [ ] 第二条\n"
                second!!.lines().count { it.startsWith("- [ ]") } shouldBe 2

                MarkdownTodoParser.appendCheckboxItem("", "首条") shouldBe "- [ ] 首条\n"
                MarkdownTodoParser.appendCheckboxItem("旧行\r\n", "crlf") shouldBe "旧行\r\n- [ ] crlf\r\n"
                MarkdownTodoParser.appendCheckboxItem("任意", "   ") shouldBe null
            }
        }

        given("pure Obsidian rules") {
            then("daily filename uses fixed zone and repeat guard window works") {
                // 2026-12-28 00:30 in Asia/Shanghai (UTC+8) corresponds to 2026-12-27T16:30Z
                val epochMs = 1798398600000L
                ObsidianRules.dailyNoteFileName(epochMs, TimeZone.getTimeZone("UTC")) shouldBe "2026-12-27.md"
                ObsidianRules.dailyNoteFileName(epochMs, TimeZone.getTimeZone("Asia/Shanghai")) shouldBe "2026-12-28.md"

                ObsidianRules.shouldIgnoreRepeat(1000L, 1400L, 600L) shouldBe true
                ObsidianRules.shouldIgnoreRepeat(1000L, 1700L, 600L) shouldBe false
                ObsidianRules.shouldIgnoreRepeat(0L, 100L, 600L) shouldBe false
            }

            then("marquee text combines live status and first open todo") {
                val todos = listOf(
                    TodoItem("d", "a.md", 0, "- [x] 已完成", "已完成", true),
                    TodoItem("d", "a.md", 1, "- [ ] 待办甲", "待办甲", false),
                )
                ObsidianRules.marqueeText("已同步", todos) shouldBe "已同步 · 待办：待办甲（未完成 1/2）"
            }
        }
    })
