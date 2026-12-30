/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.data.obsidian

import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import java.util.TimeZone

class ObsidianAiToolPlanTest :
    BehaviorSpec({
        val vault = "content://com.android.externalstorage.documents/tree/primary%3ADocuments%2FTrimeTestVault"
        val tz = TimeZone.getTimeZone("Asia/Shanghai")

        given("ObsidianAiToolPlan structured allowlist and path boundary") {
            then("allowlist only exposes three safe note tools and never arbitrary write or code execution") {
                ObsidianAiToolPlan.Tool.entries.map { it.wire } shouldBe listOf(
                    "append_inbox_todo",
                    "append_daily_note",
                    "toggle_todo",
                    "append_markdown",
                    "create_note",
                )
            }

            then("valid append_inbox_todo builds preview with normalized text and trailing newline") {
                val r = ObsidianAiToolPlan.buildPlan(
                    ObsidianAiToolPlan.Request(ObsidianAiToolPlan.Tool.APPEND_INBOX_TODO, vault, "TrimeInbox.md", "  买\n牛奶  "),
                    vault,
                    "- [ ] 旧任务\n",
                    true,
                    1000L,
                    tz,
                ) as ObsidianAiToolPlan.PlanResult.Ready
                r.plan.afterText shouldBe "- [ ] 旧任务\n- [ ] 买 牛奶\n"
                r.plan.previewSummary.contains("买 牛奶") shouldBe true
                r.userToken.length shouldBe 64
            }

            then("rejects wrong Vault, personal/traversal/absolute paths, empty text and unsafe create overwrite") {
                val badPaths = listOf("../out.md", "/abs.md", "a/../../b.md", "C:/Windows/x", "a\\b.md", "")
                for (p in badPaths) {
                    val res = ObsidianAiToolPlan.buildPlan(
                        ObsidianAiToolPlan.Request(ObsidianAiToolPlan.Tool.CREATE_NOTE, vault, p, "hello"),
                        vault,
                        null,
                        false,
                        1000L,
                        tz,
                    )
                    (res is ObsidianAiToolPlan.PlanResult.Refused) shouldBe true
                }

                val otherVault = ObsidianAiToolPlan.buildPlan(
                    ObsidianAiToolPlan.Request(ObsidianAiToolPlan.Tool.APPEND_INBOX_TODO, "content://other/tree/x", "TrimeInbox.md", "hi"),
                    vault,
                    "",
                    true,
                    1000L,
                    tz,
                )
                (otherVault is ObsidianAiToolPlan.PlanResult.Refused) shouldBe true

                val blankTodo = ObsidianAiToolPlan.buildPlan(
                    ObsidianAiToolPlan.Request(ObsidianAiToolPlan.Tool.APPEND_INBOX_TODO, vault, "Inbox.md", "   \n "),
                    vault,
                    "",
                    true,
                    1000L,
                    tz,
                )
                (blankTodo is ObsidianAiToolPlan.PlanResult.Refused) shouldBe true

                val overwrite = ObsidianAiToolPlan.buildPlan(
                    ObsidianAiToolPlan.Request(ObsidianAiToolPlan.Tool.CREATE_NOTE, vault, "existing.md", "new"),
                    vault,
                    "old important content",
                    true,
                    1000L,
                    tz,
                )
                (overwrite is ObsidianAiToolPlan.PlanResult.Refused) shouldBe true
            }
        }

        given("ObsidianAiConfirmationLedger confirmation, expiry, tamper and replay checks") {
            val plan = (
                ObsidianAiToolPlan.buildPlan(
                    ObsidianAiToolPlan.Request(ObsidianAiToolPlan.Tool.APPEND_DAILY_NOTE, vault, "Journal/YYYY-MM-DD.md", "今日复盘"),
                    vault,
                    null,
                    false,
                    10_000L,
                    tz,
                    ttlMs = 5000L,
                ) as ObsidianAiToolPlan.PlanResult.Ready
                ).plan

            then("wrong token, tampered payload, switched vault and expired plan never execute") {
                var calls = 0
                val ledger = ObsidianAiConfirmationLedger()
                val p1 = ledger.confirmAndExecute(plan, "wrong", vault, 11_000L) { calls++ }
                (p1 is ObsidianAiToolPlan.ExecutionResult.Rejected) shouldBe true
                val tampered = plan.copy(afterText = plan.afterText + "EVIL")
                val p2 = ledger.confirmAndExecute(tampered, ObsidianAiToolPlan.userTokenFor(plan), vault, 11_000L) { calls++ }
                (p2 is ObsidianAiToolPlan.ExecutionResult.Rejected) shouldBe true
                val p3 = ledger.confirmAndExecute(plan, ObsidianAiToolPlan.userTokenFor(plan), "content://other", 11_000L) { calls++ }
                (p3 is ObsidianAiToolPlan.ExecutionResult.Rejected) shouldBe true
                val p4 = ledger.confirmAndExecute(plan, ObsidianAiToolPlan.userTokenFor(plan), vault, 16_000L) { calls++ }
                (p4 is ObsidianAiToolPlan.ExecutionResult.Rejected) shouldBe true
                calls shouldBe 0
            }

            then("valid user token executes once and second replay is rejected") {
                val ledger = ObsidianAiConfirmationLedger()
                var executedAfter: String? = null
                val tok = ObsidianAiToolPlan.userTokenFor(plan)
                val r1 = ledger.confirmAndExecute(plan, tok, vault, 12_000L) { executedAfter = it.afterText }
                (r1 is ObsidianAiToolPlan.ExecutionResult.Executed) shouldBe true
                (executedAfter ?: "").contains("- 今日复盘") shouldBe true
                val r2 = ledger.confirmAndExecute(plan, tok, vault, 12_500L) { }
                (r2 is ObsidianAiToolPlan.ExecutionResult.Rejected) shouldBe true
            }
        }
    })
