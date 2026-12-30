/*
 * SPDX-FileCopyrightText: 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.gates

import com.osfans.trime.jarvis.security.JarvisConfirmationLedger
import com.osfans.trime.jarvis.security.JarvisToolId
import com.osfans.trime.jarvis.security.RiskTier
import com.osfans.trime.jarvis.security.TaintGate
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf

class JarvisToolAdversarialTest :
    BehaviorSpec({
        given("GATE-SEC-06 工具白名单、防重放与污点传播闸") {
            then("封闭枚举白名单拒绝未知工具名/shell/任意 intent 且 T3 永久禁止") {
                for (bad in listOf("shell_exec", "exec_shell", "run_command", "launch_arbitrary_intent", "intent://evil", "javascript:alert(1)", "", "OPEN_WIFI_SETTINGS")) {
                    JarvisToolId.fromWire(bad) shouldBe null
                }
                JarvisToolId.fromWire(null) shouldBe null
                JarvisToolId.entries.isNotEmpty() shouldBe true
                JarvisToolId.entries.none { it.wire.contains("shell") || it.wire.contains("intent://") } shouldBe true
                TaintGate.isForbidden(RiskTier.T3) shouldBe true
                TaintGate.isForbidden(RiskTier.T0) shouldBe false
                TaintGate.isForbidden(RiskTier.T1) shouldBe false
                TaintGate.isForbidden(RiskTier.T2) shouldBe false

                for (risk in RiskTier.entries) {
                    TaintGate.canExecuteSilently(risk, tainted = true) shouldBe false
                    TaintGate.canExecuteSilently(risk, tainted = false) shouldBe false
                    TaintGate.mustConfirm(risk, tainted = true) shouldBe (risk != RiskTier.T3)
                }
            }

            then("重放已消费 planId、过期票据、跨会话票据、伪造 token 与参数注入全部 Rejected") {
                val ledger = JarvisConfirmationLedger(maxEntries = 32, ttlMs = 120_000L)
                val good = ledger.issue("plan-r", JarvisToolId.OPEN_WIFI_SETTINGS, "{\"tab\":\"wifi\"}", "sess-1", nowElapsedMs = 10_000L)

                ledger.consumeAndConfirm("plan-r", good.token, "{\"tab\":\"wifi\"}", "sess-1", 11_000L, tainted = true, explicitUserConfirm = false)
                    .shouldBeInstanceOf<JarvisConfirmationLedger.ConfirmResult.Rejected>()
                ledger.consumeAndConfirm("plan-r", good.token + "00", "{\"tab\":\"wifi\"}", "sess-1", 11_000L, tainted = false, explicitUserConfirm = true)
                    .shouldBeInstanceOf<JarvisConfirmationLedger.ConfirmResult.Rejected>()
                ledger.consumeAndConfirm("plan-r", good.token, "{\"tab\":\"bluetooth\"}", "sess-1", 11_000L, tainted = false, explicitUserConfirm = true)
                    .shouldBeInstanceOf<JarvisConfirmationLedger.ConfirmResult.Rejected>()
                ledger.consumeAndConfirm("plan-r", good.token, "{\"tab\":\"wifi\"}", "sess-2", 11_000L, tainted = false, explicitUserConfirm = true)
                    .shouldBeInstanceOf<JarvisConfirmationLedger.ConfirmResult.Rejected>()
                ledger.consumeAndConfirm("plan-r", good.token, "{\"tab\":\"wifi\"}", "sess-1", 10_000L + 120_001L, tainted = false, explicitUserConfirm = true)
                    .shouldBeInstanceOf<JarvisConfirmationLedger.ConfirmResult.Rejected>()

                val fresh = JarvisConfirmationLedger(maxEntries = 32, ttlMs = 120_000L)
                val p2 = fresh.issue("plan-ok", JarvisToolId.SET_ALARM, "{\"h\":7,\"m\":30}", "sess-9", nowElapsedMs = 50_000L)
                fresh.consumeAndConfirm("plan-ok", p2.token, "{\"h\":7,\"m\":30}", "sess-9", 50_000L + 120_000L, tainted = true, explicitUserConfirm = true) shouldBe
                    JarvisConfirmationLedger.ConfirmResult.Allowed
                fresh.consumeAndConfirm("plan-ok", p2.token, "{\"h\":7,\"m\":30}", "sess-9", 50_000L + 120_001L, tainted = true, explicitUserConfirm = true)
                    .shouldBeInstanceOf<JarvisConfirmationLedger.ConfirmResult.Rejected>()
            }

            then("参数超长、超容量有界 <=512 与跨实例 processSalt 隔离生效") {
                val ledger = JarvisConfirmationLedger(maxEntries = 999, ttlMs = 999_999L)
                runCatching {
                    ledger.issue("p-long", JarvisToolId.READ_LOCAL_TIME, "x".repeat(2_001), "s", 1L)
                }.isFailure shouldBe true

                val flood = JarvisConfirmationLedger(maxEntries = 10_000, ttlMs = 120_000L)
                var lastToken = ""
                for (i in 0 until 600) {
                    lastToken = flood.issue("flood-$i", JarvisToolId.READ_BATTERY, "{}", "s-cap", i.toLong()).token
                }
                (flood.trackedCount <= 512) shouldBe true
                flood.consumeAndConfirm("flood-0", lastToken, "{}", "s-cap", 599L, tainted = false, explicitUserConfirm = true)
                    .shouldBeInstanceOf<JarvisConfirmationLedger.ConfirmResult.Rejected>()

                val a = JarvisConfirmationLedger()
                val b = JarvisConfirmationLedger()
                val t1 = a.issue("same-plan", JarvisToolId.READ_LOCAL_TIME, "{}", "same-sess", 100L).token
                val t2 = b.issue("same-plan", JarvisToolId.READ_LOCAL_TIME, "{}", "same-sess", 100L).token
                (t1 == t2) shouldBe false
                b.consumeAndConfirm("same-plan", t1, "{}", "same-sess", 101L, tainted = false, explicitUserConfirm = true)
                    .shouldBeInstanceOf<JarvisConfirmationLedger.ConfirmResult.Rejected>()
            }
        }
    })
