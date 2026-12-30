/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.data.obsidian

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import java.util.TimeZone

class ObsidianRelativePathTest :
    BehaviorSpec({
        val zone = TimeZone.getTimeZone("Asia/Shanghai")
        val epochMs = 1798398600000L // 2026-12-28 00:30 Asia/Shanghai

        given("default and custom relative path templates") {
            then("default Inbox and default daily template resolve to expected targets") {
                ObsidianRelativePath.resolveRelativePath(
                    ObsidianRelativePath.DEFAULT_INBOX_TEMPLATE,
                    epochMs,
                    zone,
                ) shouldBe "TrimeInbox.md"
                ObsidianRelativePath.resolveRelativePath(
                    ObsidianRelativePath.DEFAULT_DAILY_TEMPLATE,
                    epochMs,
                    zone,
                ) shouldBe "2026-12-28.md"
            }

            then("custom nested Journal and Inbox relative paths work and auto-append .md when missing") {
                ObsidianRelativePath.resolveRelativePath("Journal/YYYY-MM-DD.md", epochMs, zone) shouldBe "Journal/2026-12-28.md"
                ObsidianRelativePath.resolveRelativePath("Inbox/Todo.md", epochMs, zone) shouldBe "Inbox/Todo.md"
                ObsidianRelativePath.resolveRelativePath("Inbox/Todo", epochMs, zone) shouldBe "Inbox/Todo.md"
                ObsidianRelativePath.resolveRelativePath("a/YYYY/b/DD.md", epochMs, zone) shouldBe "a/2026/b/28.md"
            }

            then("option strings route to Inbox vs Daily targets deterministically") {
                ObsidianRelativePath.saveTargetForOption("todo") shouldBe ObsidianSaveTarget.INBOX_TODO
                ObsidianRelativePath.saveTargetForOption("daily") shouldBe ObsidianSaveTarget.DAILY_NOTE
                shouldThrow<ObsidianPathException> { ObsidianRelativePath.saveTargetForOption("unknown") }
            }
        }

        given("unsafe relative paths are rejected") {
            then("absolute, drive, backslash, dot-dot, empty and unsafe char paths throw") {
                val invalid = listOf(
                    "",
                    "   ",
                    "/root.md",
                    "~/.md",
                    "C:/abs.md",
                    "C:\\abs.md",
                    "\\evil.md",
                    "a\\b.md",
                    "../out.md",
                    "a/../b.md",
                    "./a.md",
                    "a/./b.md",
                    "a//b.md",
                    "a/",
                    ".md",
                    "a/.md",
                    ". ",
                    "a b /c.md",
                    "enddot./x.md",
                    "a:b.md",
                    "a*b.md",
                    "a?.md",
                    "a#b.md",
                    "a[b].md",
                    "bad\u0000name.md",
                    "a%2e%2e.md",
                )
                for (raw in invalid) {
                    shouldThrow<ObsidianPathException> {
                        ObsidianRelativePath.resolveRelativePath(raw, epochMs, zone)
                    }
                }
            }

            then("bare folder name auto-appends .md and is valid") {
                ObsidianRelativePath.resolveRelativePath("foo", epochMs, zone) shouldBe "foo.md"
            }
        }

        given("Inbox merge order and nested Inbox surgical toggle") {
            then("configured Inbox in subdirectory is always included once and placed first") {
                ObsidianRelativePath.mergeInboxAndRootIds("tree:root:Inbox/Todo.md", listOf("docA", "docB")) shouldBe
                    listOf("tree:root:Inbox/Todo.md", "docA", "docB")
                ObsidianRelativePath.mergeInboxAndRootIds("docInbox", listOf("docInbox", "docA")) shouldBe listOf("docInbox", "docA")
                ObsidianRelativePath.mergeInboxAndRootIds(null, listOf("docA")) shouldBe listOf("docA")
            }

            then("nested Inbox content toggles single bracket without touching other lines or CRLF") {
                val nested = "# Sub folder inbox\r\n- [ ] 嵌套待办A\r\n普通说明\r\n- [ ] 嵌套待办B\r\n"
                val items = MarkdownTodoParser.parse("Todo.md", "nested-doc-id", nested)
                val updated = MarkdownTodoParser.toggle(nested, items[1])
                updated shouldBe nested.replace("- [ ] 嵌套待办B", "- [x] 嵌套待办B")
                updated!!.count { it == '\r' } shouldBe nested.count { it == '\r' }
            }
        }
    })
