/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.audit

import com.osfans.trime.data.obsidian.MarkdownTodoParser
import com.osfans.trime.data.obsidian.ObsidianAiConfirmationLedger
import com.osfans.trime.data.obsidian.ObsidianAiToolModel
import com.osfans.trime.data.obsidian.ObsidianAiToolPlan
import com.osfans.trime.data.obsidian.ObsidianPathException
import com.osfans.trime.data.obsidian.ObsidianRelativePath
import com.osfans.trime.data.obsidian.ObsidianRules
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicInteger

/**
 * Area 5 adversarial suite: Obsidian & AI tools — path traversal, date-placeholder corruption of normal filenames,
 * unknown tools/extra fields/malformed boolean, concurrent replay token race, CancellationException swallowing,
 * snapshot changes, CRLF/UTF-8 BOM preservation, growthCap on CRLF, duplicate append, and Vault boundary guards.
 */
class ObsidianAndAiToolAdversarialTest :
    BehaviorSpec({
        val vault = "content://com.android.externalstorage.documents/tree/primary%3ADocuments%2FTrimeTestVault"
        val otherVault = "content://com.android.externalstorage.documents/tree/primary%3ADocuments%2FPersonalVault"
        val tz = TimeZone.getTimeZone("Asia/Shanghai")
        val ts = 1_767_110_400_000L // 2025-12-31 00:00 Asia/Shanghai

        given("Vault path security & filename integrity") {
            then("REAL-BUG-REPRO: append_markdown / toggle_todo must NOT corrupt normal uppercase filenames containing MM, DD or YYYY") {
                // SUMMARY.md contains "MM", HIDDEN.md & TDD.md contain "DD", COMMAND.md contains "MM".
                // Date placeholder expansion must only apply to configured templates (daily/inbox), never literal target note names.
                val summaryPlan = ObsidianAiToolPlan.buildPlan(
                    req = ObsidianAiToolPlan.Request(ObsidianAiToolPlan.Tool.APPEND_MARKDOWN, vault, "Notes/SUMMARY.md", "bullet"),
                    selectedVaultTreeUri = vault,
                    existingFileText = "# Summary\n",
                    fileExists = true,
                    nowMs = ts,
                    timeZone = tz,
                ).shouldBeInstanceOf<ObsidianAiToolPlan.PlanResult.Ready>()
                summaryPlan.plan.relativePath shouldBe "Notes/SUMMARY.md"

                val tddPlan = ObsidianAiToolPlan.buildPlan(
                    req = ObsidianAiToolPlan.Request(ObsidianAiToolPlan.Tool.APPEND_MARKDOWN, vault, "Docs/TDD.md", "test case"),
                    selectedVaultTreeUri = vault,
                    existingFileText = "",
                    fileExists = false,
                    nowMs = ts,
                    timeZone = tz,
                ).shouldBeInstanceOf<ObsidianAiToolPlan.PlanResult.Ready>()
                tddPlan.plan.relativePath shouldBe "Docs/TDD.md"
            }

            then("path traversal, drive letters, backslashes, control chars, URL escapes and dot segments are all rejected") {
                val attacks = listOf(
                    "",
                    "   ",
                    "../secret.md",
                    "Notes/../../secret.md",
                    "..\\secret.md",
                    "Notes\\a.md",
                    "/etc/passwd.md",
                    "~/notes.md",
                    "C:/Windows/win.md",
                    "D:evil.md",
                    "Notes//a.md",
                    "Notes/./a.md",
                    "Notes/",
                    ".md",
                    "Notes/.md",
                    "Notes/bad /a.md",
                    "Notes/ bad.md",
                    "Notes/dot.",
                    "Notes/null\u0000.md",
                    "Notes/tab\t.md",
                    "Notes/nl\n.md",
                    "Notes/%2e%2e/a.md",
                    "Notes/a:b.md",
                    "Notes/a*b.md",
                    "Notes/a?b.md",
                    "Notes/a|b.md",
                    "Notes/${"a".repeat(65)}.md",
                    "${"dir/".repeat(35)}a.md",
                )
                for (bad in attacks) {
                    shouldThrow<ObsidianPathException> {
                        ObsidianRelativePath.resolveRelativePath(bad, ts, tz)
                    }
                    val planRes = ObsidianAiToolPlan.buildPlan(
                        ObsidianAiToolPlan.Request(ObsidianAiToolPlan.Tool.APPEND_MARKDOWN, vault, bad, "hello"),
                        vault,
                        "",
                        false,
                        ts,
                        tz,
                    )
                    planRes.shouldBeInstanceOf<ObsidianAiToolPlan.PlanResult.Refused>()
                }
            }
        }

        given("CRLF, UTF-8 BOM and multiline append integrity") {
            then("REAL-BUG-REPRO: appendMarkdownBlock must recognize CRLF blank line ending without inserting a third blank line") {
                val crlfWithBlank = "line1\r\n\r\n"
                val out = MarkdownTodoParser.appendMarkdownBlock(crlfWithBlank, "added")
                // Expected single blank line separator already present: "line1\r\n\r\nadded\r\n", NOT "line1\r\n\r\n\r\nadded\r\n"
                out shouldBe "line1\r\n\r\nadded\r\n"
            }

            then("REAL-BUG-REPRO: valid MAX_NOTE_CHARS multiline append into a CRLF file must not fail growthCap check") {
                // 40 lines totaling 7999 chars <= MAX_NOTE_CHARS (8000): in CRLF file each \n becomes \r\n (+39 chars), exceeding limit + 16!
                val lines = (1..40).joinToString("\n") { "x".repeat(199) } // 40*199 + 39 = 7999 <= 8000
                (lines.length <= ObsidianAiToolPlan.MAX_NOTE_CHARS) shouldBe true
                val planRes = ObsidianAiToolPlan.buildPlan(
                    ObsidianAiToolPlan.Request(ObsidianAiToolPlan.Tool.APPEND_MARKDOWN, vault, "Notes/log.md", lines),
                    vault,
                    "existing\r\n",
                    true,
                    ts,
                    tz,
                )
                planRes.shouldBeInstanceOf<ObsidianAiToolPlan.PlanResult.Ready>()
            }

            then("REAL-BUG-REPRO: MarkdownTodoParser.parse must handle UTF-8 BOM on line 0") {
                val bomContent = "\uFEFF- [ ] buy milk\r\n- [ ] second\r\n"
                val items = MarkdownTodoParser.parse("Inbox.md", "doc1", bomContent)
                items.size shouldBe 2
                items.first().text shouldBe "buy milk"
            }

            then("toggle preserves CRLF line endings and ignores checkboxes inside fenced code blocks") {
                val content = "# Title\r\n```\r\n- [ ] fake in code\r\n```\r\n- [ ] real task\r\n"
                val items = MarkdownTodoParser.parse("a.md", "d1", content)
                items.size shouldBe 1
                items.single().text shouldBe "real task"
                val toggled = MarkdownTodoParser.toggle(content, items.single(), targetChecked = true)
                toggled shouldBe "# Title\r\n```\r\n- [ ] fake in code\r\n```\r\n- [x] real task\r\n"
            }
        }

        given("Model JSON parsing, tool allowlist and malformed field rejection") {
            then("REAL-BUG-REPRO: malformed non-boolean checked value must be rejected, never silently coerced to checked=true") {
                val malformed = """{"tool":"toggle_todo","todo_text":"买牛奶","checked":"no"}"""
                val parsed = ObsidianAiToolModel.parseModelOutput(malformed, vault, "TrimeInbox.md", "2026-12-31.md")
                parsed.shouldBeInstanceOf<ObsidianAiToolModel.ParseResult.Error>()
            }

            then("REAL-BUG-REPRO: top-level JSON array must be rejected instead of extracting inner object") {
                val arrOutput = """[{"tool":"append_inbox_todo","text":"array"}]"""
                ObsidianAiToolModel.parseModelOutput(arrOutput, vault, "TrimeInbox.md", "2026-12-31.md")
                    .shouldBeInstanceOf<ObsidianAiToolModel.ParseResult.Error>()
            }

            then("rejects unknown tools, create_note, delete/overwrite, extra fields and non-JSON text") {
                val badOutputs = listOf(
                    """{"tool":"create_note","relative_path":"a.md","text":"x"}""",
                    """{"tool":"delete_file","relative_path":"a.md"}""",
                    """{"tool":"overwrite","relative_path":"a.md","text":"x"}""",
                    """{"tool":"exec","text":"sh"}""",
                    """{"tool":"append_inbox_todo","text":"ok","extra_injected":1}""",
                    """{"tool":"append_markdown","text":"missing path"}""",
                    "plain text no json",
                )
                for (raw in badOutputs) {
                    ObsidianAiToolModel.parseModelOutput(raw, vault, "TrimeInbox.md", "2026-12-31.md")
                        .shouldBeInstanceOf<ObsidianAiToolModel.ParseResult.Error>()
                }
            }
        }

        given("Confirmation ledger atomicity, concurrent replay race, CancellationException and cross-vault guards") {
            then("REAL-BUG-REPRO: confirmAndExecuteSuspend must rethrow CancellationException instead of swallowing it") {
                runBlocking {
                    val ready = ObsidianAiToolPlan.buildPlan(
                        ObsidianAiToolPlan.Request(ObsidianAiToolPlan.Tool.APPEND_INBOX_TODO, vault, "TrimeInbox.md", "task"),
                        vault,
                        "",
                        false,
                        ts,
                        tz,
                    ).shouldBeInstanceOf<ObsidianAiToolPlan.PlanResult.Ready>()
                    val ledger = ObsidianAiConfirmationLedger()
                    var propagated = false
                    try {
                        ledger.confirmAndExecuteSuspend(ready.plan, ready.userToken, vault, ts + 10L) {
                            throw CancellationException("card dismissed mid-write")
                        }
                    } catch (_: CancellationException) {
                        propagated = true
                    }
                    propagated shouldBe true
                }
            }

            then("16 concurrent coroutines racing to confirm the same plan execute AT MOST ONCE") {
                runBlocking {
                    val ready = ObsidianAiToolPlan.buildPlan(
                        ObsidianAiToolPlan.Request(ObsidianAiToolPlan.Tool.APPEND_INBOX_TODO, vault, "TrimeInbox.md", "race item"),
                        vault,
                        "",
                        false,
                        ts,
                        tz,
                    ).shouldBeInstanceOf<ObsidianAiToolPlan.PlanResult.Ready>()
                    val ledger = ObsidianAiConfirmationLedger()
                    val execCount = AtomicInteger(0)
                    val results = (1..16).map {
                        async(Dispatchers.Default) {
                            ledger.confirmAndExecuteSuspend(ready.plan, ready.userToken, vault, ts + 100L, "sess1", "sess1") {
                                execCount.incrementAndGet()
                            }
                        }
                    }.awaitAll()
                    execCount.get() shouldBe 1
                    results.count { it is ObsidianAiToolPlan.ExecutionResult.Executed } shouldBe 1
                    results.count { it is ObsidianAiToolPlan.ExecutionResult.Rejected } shouldBe 15
                }
            }

            then("cross-vault write, tampered plan, expired token, clock-before-creation and rapid duplicate save are all rejected") {
                val crossVault = ObsidianAiToolPlan.buildPlan(
                    ObsidianAiToolPlan.Request(ObsidianAiToolPlan.Tool.APPEND_INBOX_TODO, otherVault, "TrimeInbox.md", "x"),
                    vault,
                    "",
                    false,
                    ts,
                    tz,
                )
                crossVault.shouldBeInstanceOf<ObsidianAiToolPlan.PlanResult.Refused>()

                val ready = ObsidianAiToolPlan.buildPlan(
                    ObsidianAiToolPlan.Request(ObsidianAiToolPlan.Tool.APPEND_INBOX_TODO, vault, "TrimeInbox.md", "legit"),
                    vault,
                    "",
                    false,
                    ts,
                    tz,
                    ttlMs = 10_000L,
                ).shouldBeInstanceOf<ObsidianAiToolPlan.PlanResult.Ready>()
                val ledger = ObsidianAiConfirmationLedger()

                // Tampered afterText with original userToken
                val tampered = ready.plan.copy(afterText = "pwned\n")
                ledger.confirmAndExecute(tampered, ready.userToken, vault, ts + 1L) {}
                    .shouldBeInstanceOf<ObsidianAiToolPlan.ExecutionResult.Rejected>()

                // Vault switched between preview and confirm
                ledger.confirmAndExecute(ready.plan, ready.userToken, otherVault, ts + 1L) {}
                    .shouldBeInstanceOf<ObsidianAiToolPlan.ExecutionResult.Rejected>()

                // Expired or before createdAt
                ledger.confirmAndExecute(ready.plan, ready.userToken, vault, ts + 10_001L) {}
                    .shouldBeInstanceOf<ObsidianAiToolPlan.ExecutionResult.Rejected>()
                ledger.confirmAndExecute(ready.plan, ready.userToken, vault, ts - 1L) {}
                    .shouldBeInstanceOf<ObsidianAiToolPlan.ExecutionResult.Rejected>()

                // Duplicate rapid save debounce
                ObsidianRules.shouldIgnoreRepeat(1000L, 1200L) shouldBe true
                ObsidianRules.shouldIgnoreRepeat(1000L, 1600L) shouldBe false
            }
        }
    })
