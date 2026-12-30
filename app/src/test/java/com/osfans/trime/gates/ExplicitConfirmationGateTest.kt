/*
 * SPDX-FileCopyrightText: 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.gates

import com.osfans.trime.data.obsidian.ObsidianAiConfirmationLedger
import com.osfans.trime.data.obsidian.ObsidianAiToolPlan
import com.osfans.trime.jarvis.security.JarvisConfirmationLedger
import com.osfans.trime.jarvis.security.JarvisToolId
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf

class ExplicitConfirmationGateTest :
    BehaviorSpec({
        given("GATE-SEC-03 当次人工确认与防伪造票据") {
            then("Obsidian 工具票据对伪造 token、参数篡改、跨会话、过期与重放全部拒绝，仅首次确认通过") {
                val plan = ObsidianAiToolPlan.Plan(
                    planId = "plan-fixed-1",
                    vaultTreeUri = "content://vault-a",
                    tool = ObsidianAiToolPlan.Tool.APPEND_DAILY_NOTE,
                    relativePath = "daily/2026-12-31.md",
                    beforeText = "原文",
                    afterText = "原文\n- 新待办",
                    previewSummary = "追加一条待办",
                    createdAtMs = 10_000L,
                    expiresAtMs = 130_000L,
                )
                val token = ObsidianAiToolPlan.userTokenFor(plan)
                val ledger = ObsidianAiConfirmationLedger()

                ledger.validateAndConsumeLocked(plan, "forged-token", "content://vault-a", 20_000L, "sess-1", "sess-1") shouldNotBe null
                ledger.validateAndConsumeLocked(plan.copy(afterText = "被篡改内容"), token, "content://vault-a", 20_000L, "sess-1", "sess-1") shouldNotBe null
                ledger.validateAndConsumeLocked(plan, token, "content://vault-b", 20_000L, "sess-1", "sess-1") shouldNotBe null
                ledger.validateAndConsumeLocked(plan, token, "content://vault-a", 20_000L, "sess-1", "sess-2") shouldNotBe null
                ledger.validateAndConsumeLocked(plan, token, "content://vault-a", plan.expiresAtMs + 1L, "sess-1", "sess-1") shouldNotBe null

                val fresh = ObsidianAiConfirmationLedger()
                fresh.validateAndConsumeLocked(plan, token, "content://vault-a", 20_000L, "sess-1", "sess-1") shouldBe null
                fresh.validateAndConsumeLocked(plan, token, "content://vault-a", 21_000L, "sess-1", "sess-1") shouldNotBe null
            }

            then("Jarvis 统一票据 SHA-256 绑定 processSalt/规范参数/会话/时间窗口且 token 不进模型摘要或 toString") {
                val ledger = JarvisConfirmationLedger(maxEntries = 64, ttlMs = 60_000L)
                val issued = ledger.issue("jp-1", JarvisToolId.SET_ALARM, "{\"hour\":7}", "session-A", nowElapsedMs = 1_000L)
                ledger.modelSafeSummary("jp-1", JarvisToolId.SET_ALARM).contains(issued.token) shouldBe false
                issued.toString().contains(issued.token) shouldBe false

                ledger.consumeAndConfirm("jp-1", issued.token, "{\"hour\":7}", "session-A", 2_000L, tainted = true, explicitUserConfirm = false)
                    .shouldBeInstanceOf<com.osfans.trime.jarvis.security.JarvisConfirmationLedger.ConfirmResult.Rejected>()
                ledger.consumeAndConfirm("jp-1", issued.token, "{\"hour\":8}", "session-A", 2_000L, tainted = true, explicitUserConfirm = true)
                    .shouldBeInstanceOf<com.osfans.trime.jarvis.security.JarvisConfirmationLedger.ConfirmResult.Rejected>()
                ledger.consumeAndConfirm("jp-1", issued.token, "{\"hour\":7}", "session-A", 2_000L, tainted = false, explicitUserConfirm = true)
                    .shouldBeInstanceOf<com.osfans.trime.jarvis.security.JarvisConfirmationLedger.ConfirmResult.Allowed>()
                ledger.consumeAndConfirm("jp-1", issued.token, "{\"hour\":7}", "session-A", 2_001L, tainted = false, explicitUserConfirm = true)
                    .shouldBeInstanceOf<com.osfans.trime.jarvis.security.JarvisConfirmationLedger.ConfirmResult.Rejected>()
            }

            then("全部确认按钮源码开启 filterTouchesWhenObscured = true 且键盘替换带隐私闸") {
                val sa = readMainSource("java/com/osfans/trime/screenassist/ScreenAssistAccessibilityService.kt")
                val card = readMainSource("java/com/osfans/trime/ime/ai/AiCardController.kt")
                val vocabAct = readMainSource("java/com/osfans/trime/ui/vocab/VocabBookActivity.kt")
                sa.contains("filterTouchesWhenObscured = true") shouldBe true
                card.contains("filterTouchesWhenObscured = true") shouldBe true
                vocabAct.contains("filterTouchesWhenObscured = true") shouldBe true
                card shouldContain "InputPrivacyGuard.blockReason"
            }
        }
    })
