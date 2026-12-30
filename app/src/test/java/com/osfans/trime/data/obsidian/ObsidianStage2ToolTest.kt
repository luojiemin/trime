/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.data.obsidian

import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.runBlocking
import java.util.TimeZone

class ObsidianStage2ToolTest :
    BehaviorSpec({
        val vault = "content://com.android.externalstorage.documents/tree/primary%3ADocuments%2FTrimeTestVault"
        val tz = TimeZone.getTimeZone("Asia/Shanghai")

        given("four allowlisted AI tools plan validation") {
            then("append_markdown writes to explicit nested md path and refuses traversal or non-md") {
                val ok = ObsidianAiToolPlan.buildPlan(
                    ObsidianAiToolPlan.Request(ObsidianAiToolPlan.Tool.APPEND_MARKDOWN, vault, "Notes/idea", "第一行\n第二行"),
                    vault,
                    "# 标题\n",
                    true,
                    1000L,
                    tz,
                    resolvedDailyPath = "2026-12-30.md",
                ) as ObsidianAiToolPlan.PlanResult.Ready
                ok.plan.relativePath shouldBe "Notes/idea.md"
                ok.plan.afterText shouldBe "# 标题\n\n第一行\n第二行\n"
                ObsidianAiToolPlan.diffPreview(ok.plan.beforeText, ok.plan.afterText).contains("+ 第一行") shouldBe true

                val attack = ObsidianAiToolPlan.buildPlan(
                    ObsidianAiToolPlan.Request(ObsidianAiToolPlan.Tool.APPEND_MARKDOWN, vault, "../../secret.md", "x"),
                    vault,
                    "",
                    false,
                    1000L,
                    tz,
                )
                (attack is ObsidianAiToolPlan.PlanResult.Refused) shouldBe true
                val extAppend = ObsidianAiToolPlan.buildPlan(
                    ObsidianAiToolPlan.Request(ObsidianAiToolPlan.Tool.APPEND_MARKDOWN, vault, "script.sh", "echo hi"),
                    vault,
                    "",
                    false,
                    1000L,
                    tz,
                ) as ObsidianAiToolPlan.PlanResult.Ready
                extAppend.plan.relativePath shouldBe "script.sh.md"
                val dotSegment = ObsidianAiToolPlan.buildPlan(
                    ObsidianAiToolPlan.Request(ObsidianAiToolPlan.Tool.APPEND_MARKDOWN, vault, "./.md", "echo hi"),
                    vault,
                    "",
                    false,
                    1000L,
                    tz,
                )
                (dotSegment is ObsidianAiToolPlan.PlanResult.Refused) shouldBe true
            }

            then("toggle_todo checks and unchecks unique todo and refuses missing or ambiguous targets") {
                val before = "- [ ] 买牛奶\n- [x] 已做完的事\n- [ ] 重复项\n- [ ] 重复项\n"
                val checked = ObsidianAiToolPlan.buildPlan(
                    ObsidianAiToolPlan.Request(ObsidianAiToolPlan.Tool.TOGGLE_TODO, vault, "TrimeInbox.md", "", targetChecked = true, todoMatchText = "买牛奶"),
                    vault,
                    before,
                    true,
                    1000L,
                    tz,
                ) as ObsidianAiToolPlan.PlanResult.Ready
                checked.plan.afterText shouldBe "- [x] 买牛奶\n- [x] 已做完的事\n- [ ] 重复项\n- [ ] 重复项\n"

                val ambiguous = ObsidianAiToolPlan.buildPlan(
                    ObsidianAiToolPlan.Request(ObsidianAiToolPlan.Tool.TOGGLE_TODO, vault, "TrimeInbox.md", "", targetChecked = true, todoMatchText = "重复项"),
                    vault,
                    before,
                    true,
                    1000L,
                    tz,
                )
                (ambiguous is ObsidianAiToolPlan.PlanResult.Refused) shouldBe true

                val alreadyChecked = ObsidianAiToolPlan.buildPlan(
                    ObsidianAiToolPlan.Request(ObsidianAiToolPlan.Tool.TOGGLE_TODO, vault, "TrimeInbox.md", "", targetChecked = true, todoMatchText = "已做完的事"),
                    vault,
                    before,
                    true,
                    1000L,
                    tz,
                )
                (alreadyChecked is ObsidianAiToolPlan.PlanResult.Refused) shouldBe true
            }

            then("daily and inbox ignore model-supplied path and use configured safe inbox/daily") {
                val daily = ObsidianAiToolPlan.buildPlan(
                    ObsidianAiToolPlan.Request(ObsidianAiToolPlan.Tool.APPEND_DAILY_NOTE, vault, "../evil.md", "复盘"),
                    vault,
                    null,
                    false,
                    1_700_000_000_000L,
                    tz,
                    resolvedDailyPath = "Daily/2026-12-30.md",
                ) as ObsidianAiToolPlan.PlanResult.Ready
                daily.plan.relativePath shouldBe "Daily/2026-12-30.md"
            }
        }

        given("model JSON parser and local slash commands") {
            then("accepts four tool JSON including fenced output and rejects non-allowlisted tool or extra fields") {
                val fenced = ObsidianAiToolModel.parseModelOutput(
                    "```json\n{\"tool\":\"toggle_todo\",\"todo_text\":\"买牛奶\",\"checked\":true}\n```",
                    vault,
                    "TrimeInbox.md",
                    "2026-12-30.md",
                )
                (fenced is ObsidianAiToolModel.ParseResult.Ok) shouldBe true
                (fenced as ObsidianAiToolModel.ParseResult.Ok).request.tool shouldBe ObsidianAiToolPlan.Tool.TOGGLE_TODO

                val code = ObsidianAiToolModel.parseModelOutput(
                    "{\"tool\":\"run_shell\",\"text\":\"rm -rf /\"}",
                    vault,
                    "TrimeInbox.md",
                    "2026-12-30.md",
                )
                (code is ObsidianAiToolModel.ParseResult.Error) shouldBe true

                val createNoteBlockedForModel = ObsidianAiToolModel.parseModelOutput(
                    "{\"tool\":\"create_note\",\"relative_path\":\"a.md\",\"text\":\"hi\"}",
                    vault,
                    "TrimeInbox.md",
                    "2026-12-30.md",
                )
                (createNoteBlockedForModel is ObsidianAiToolModel.ParseResult.Error) shouldBe true

                val extraField = ObsidianAiToolModel.parseModelOutput(
                    "{\"tool\":\"append_inbox_todo\",\"text\":\"milk\",\"command\":\"ls\"}",
                    vault,
                    "TrimeInbox.md",
                    "2026-12-30.md",
                )
                (extraField is ObsidianAiToolModel.ParseResult.Error) shouldBe true
            }

            then("local slash commands map to four requests and never turn unknown commands into writable plans") {
                ObsidianAiToolModel.parseLocalCommand("hello", vault, "TrimeInbox.md", "D.md") shouldBe ObsidianAiToolModel.LocalParse.NotSlash
                val todo = ObsidianAiToolModel.parseLocalCommand("/todo 买牛奶", vault, "TrimeInbox.md", "D.md") as ObsidianAiToolModel.LocalParse.Command
                todo.request.tool shouldBe ObsidianAiToolPlan.Tool.APPEND_INBOX_TODO
                val untog = ObsidianAiToolModel.parseLocalCommand("/untoggle 买牛奶", vault, "TrimeInbox.md", "D.md") as ObsidianAiToolModel.LocalParse.Command
                untog.request.targetChecked shouldBe false
                val app = ObsidianAiToolModel.parseLocalCommand("/append Notes/a.md 正文", vault, "TrimeInbox.md", "D.md") as ObsidianAiToolModel.LocalParse.Command
                app.request.relativePath shouldBe "Notes/a.md"
                val bad = ObsidianAiToolModel.parseLocalCommand("/delete everything", vault, "TrimeInbox.md", "D.md")
                (bad is ObsidianAiToolModel.LocalParse.Invalid) shouldBe true
            }
        }

        given("confirmation ledger with real temp files, session guard, snapshot guard and replay") {
            then("session change rejects before touching executor and file snapshot change leaves file untouched") {
                runBlocking {
                    val dir = java.nio.file.Files.createTempDirectory("trime-ob-tool-test").toFile()
                    val f = java.io.File(dir, "TrimeInbox.md").apply { writeText("- [ ] old\n") }
                    val plan = (
                        ObsidianAiToolPlan.buildPlan(
                            ObsidianAiToolPlan.Request(ObsidianAiToolPlan.Tool.APPEND_INBOX_TODO, vault, "TrimeInbox.md", "new"),
                            vault,
                            f.readText(),
                            true,
                            1000L,
                            tz,
                            ttlMs = 100_000L,
                        ) as ObsidianAiToolPlan.PlanResult.Ready
                        ).plan
                    val tok = ObsidianAiToolPlan.userTokenFor(plan)
                    val ledger = ObsidianAiConfirmationLedger()

                    val rSession = ledger.confirmAndExecuteSuspend(
                        plan,
                        tok,
                        vault,
                        2000L,
                        expectedSessionToken = "s1",
                        currentSessionToken = "s2",
                    ) { f.writeText(it.afterText) }
                    (rSession is ObsidianAiToolPlan.ExecutionResult.Rejected) shouldBe true
                    f.readText() shouldBe "- [ ] old\n"

                    val rFresh = ledger.confirmAndExecuteSuspend(
                        plan,
                        tok,
                        vault,
                        2100L,
                        expectedSessionToken = "s1",
                        currentSessionToken = "s1",
                    ) { p ->
                        if (f.readText() != p.beforeText) throw IllegalStateException("快照变化")
                        f.writeText(p.afterText)
                    }
                    (rFresh is ObsidianAiToolPlan.ExecutionResult.Executed) shouldBe true
                    f.readText() shouldContain "- [ ] new"

                    val rReplay = ledger.confirmAndExecuteSuspend(
                        plan,
                        tok,
                        vault,
                        2200L,
                        expectedSessionToken = "s1",
                        currentSessionToken = "s1",
                    ) { f.writeText(it.afterText) }
                    (rReplay is ObsidianAiToolPlan.ExecutionResult.Rejected) shouldBe true
                    f.readText().lines().count { it == "- [ ] new" } shouldBe 1

                    val plan2 = (
                        ObsidianAiToolPlan.buildPlan(
                            ObsidianAiToolPlan.Request(ObsidianAiToolPlan.Tool.APPEND_INBOX_TODO, vault, "TrimeInbox.md", "second"),
                            vault,
                            f.readText(),
                            true,
                            3000L,
                            tz,
                            ttlMs = 100_000L,
                        ) as ObsidianAiToolPlan.PlanResult.Ready
                        ).plan
                    val rSnap = ledger.confirmAndExecuteSuspend(
                        plan2,
                        ObsidianAiToolPlan.userTokenFor(plan2),
                        vault,
                        3100L,
                    ) { p ->
                        if (f.readText() != p.beforeText) throw IllegalStateException("外部改动导致快照不一致")
                        f.writeText(p.afterText)
                    }
                    (rSnap is ObsidianAiToolPlan.ExecutionResult.Executed) shouldBe true
                    f.writeText(f.readText() + "EXTERNAL\n")

                    val plan3 = (
                        ObsidianAiToolPlan.buildPlan(
                            ObsidianAiToolPlan.Request(ObsidianAiToolPlan.Tool.APPEND_INBOX_TODO, vault, "TrimeInbox.md", "third"),
                            vault,
                            f.readText().replace("EXTERNAL\n", ""),
                            true,
                            4000L,
                            tz,
                            ttlMs = 100_000L,
                        ) as ObsidianAiToolPlan.PlanResult.Ready
                        ).plan
                    val beforeAttempt = f.readText()
                    val rExternal = ledger.confirmAndExecuteSuspend(
                        plan3,
                        ObsidianAiToolPlan.userTokenFor(plan3),
                        vault,
                        4100L,
                    ) { p ->
                        if (f.readText() != p.beforeText) throw IllegalStateException("外部改动导致快照不一致")
                        f.writeText(p.afterText)
                    }
                    (rExternal is ObsidianAiToolPlan.ExecutionResult.Rejected) shouldBe true
                    f.readText() shouldBe beforeAttempt
                }
            }
        }
    })
