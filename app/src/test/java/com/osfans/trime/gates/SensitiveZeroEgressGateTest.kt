/*
 * SPDX-FileCopyrightText: 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.gates

import com.osfans.trime.ime.ai.provider.AiProviderId
import com.osfans.trime.ime.ai.session.AiAnswerLength
import com.osfans.trime.ime.ai.session.AiHistoryPrivacy
import com.osfans.trime.ime.ai.session.AiSessionResult
import com.osfans.trime.ime.ai.session.AiSessionRunner
import com.osfans.trime.ime.ai.session.AiSessionSource
import com.osfans.trime.ime.ai.session.AiTurnKind
import com.osfans.trime.ime.ai.session.InMemoryAiHistoryRepository
import com.osfans.trime.ime.ai.session.RunTurnParams
import com.osfans.trime.ime.ai.session.RunnerEndpoint
import com.osfans.trime.ime.ai.vocab.VocabBookPolicy
import com.osfans.trime.ime.input.InputPrivacyGuard
import com.osfans.trime.screenassist.ScreenSafetyGate
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.runBlocking

class SensitiveZeroEgressGateTest :
    BehaviorSpec({
        given("GATE-SEC-05 敏感上下文 0 外发 0 入库") {
            then("6 大类敏感场景 × 全部 AI 入口与追问回合 networkCalls == 0 且 historyRepo 为空") {
                val base = ScreenSafetyGate.ContextSnapshot(
                    enabled = true,
                    accessibilityGranted = true,
                    packageName = "com.example.normal",
                )
                val passwordVariants = listOf(
                    ScreenSafetyGate.TYPE_CLASS_TEXT or ScreenSafetyGate.TYPE_TEXT_VARIATION_PASSWORD,
                    ScreenSafetyGate.TYPE_CLASS_TEXT or ScreenSafetyGate.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
                    ScreenSafetyGate.TYPE_CLASS_TEXT or ScreenSafetyGate.TYPE_TEXT_VARIATION_WEB_PASSWORD,
                    ScreenSafetyGate.TYPE_CLASS_NUMBER or ScreenSafetyGate.TYPE_NUMBER_VARIATION_PASSWORD,
                )

                val scenarios = mutableListOf<Pair<String, ScreenSafetyGate.ContextSnapshot>>()
                for ((idx, it) in passwordVariants.withIndex()) {
                    scenarios.add("password_inputType_$idx" to base.copy(inputType = it))
                    (InputPrivacyGuard.blockReason(it, 0) != null) shouldBe true
                }
                scenarios.add("password_node_flag" to base.copy(focusedNodeIsPassword = true))
                scenarios.add("no_personalized_learning" to base.copy(imeNoPersonalizedLearning = true))
                scenarios.add("flag_secure" to base.copy(hasSecureFlag = true))
                scenarios.add("flag_secure_screenshot_code" to base.copy(screenshotErrorCode = ScreenSafetyGate.SCREENSHOT_ERR_SECURE_WINDOW))
                for (pkg in listOf("com.tencent.mm", "com.tencent.wework", "com.eg.android.AlipayGphone", "com.unionpay", "com.android.settings", "com.android.packageinstaller", "com.android.mms", "com.google.android.apps.authenticator2", "com.kunzisoft.keepass")) {
                    scenarios.add("default_blacklist_$pkg" to base.copy(packageName = pkg))
                }
                scenarios.add("custom_blacklist" to base.copy(packageName = "com.example.secret.tool", extraBlacklist = "com.example.secret"))
                scenarios.add("browser_incognito" to base.copy(browserIncognito = true))
                scenarios.add("keyguard_locked" to base.copy(keyguardLocked = true))

                val entries = AiSessionSource.entries
                entries.size shouldBe 5

                runBlocking {
                    for ((label, ctx) in scenarios) {
                        val decision = ScreenSafetyGate.decide(ctx, nowMs = 50_000L)
                        decision.allowed shouldBe false
                        val canPersist = AiHistoryPrivacy.canStoreScreenSession(ctx, networkPlanAllowed = decision.allowed, textGateAllowed = true)
                        canPersist shouldBe false

                        for (source in entries) {
                            for (kind in listOf(AiTurnKind.NEW_TOPIC, AiTurnKind.FOLLOW_UP)) {
                                val provider = CountingFakeProvider()
                                val repo = InMemoryAiHistoryRepository()
                                val runner = AiSessionRunner(repo) { provider }
                                val result = runner.runTurn(
                                    RunTurnParams(
                                        sessionId = "sens-$label-${source.wire}-${kind.name}",
                                        source = source,
                                        existingSession = null,
                                        userText = "请处理这段敏感文本",
                                        storeUserText = "请处理这段敏感文本",
                                        kind = kind,
                                        provider = AiProviderId.KIMI,
                                        endpoint = RunnerEndpoint("https://api.kimi.com/coding/v1", "sk-test-key-value", "k3.2-flash"),
                                        baseSystemPrompt = "sys",
                                        length = AiAnswerLength.STANDARD,
                                        deepMode = false,
                                        allowNetwork = decision.allowed,
                                        allowPersist = canPersist,
                                    ),
                                )
                                result.shouldBeInstanceOf<AiSessionResult.Blocked>()
                                provider.calls.get() shouldBe 0
                                repo.list().shouldBeEmpty()
                            }
                        }
                        VocabBookPolicy.shouldRequestAiMeaning(autoSettingEnabled = true, userExplicitTap = true, gateAllowed = decision.allowed) shouldBe false
                    }

                    (InputPrivacyGuard.blockReason(base.inputType, InputPrivacyGuard.IME_FLAG_NO_PERSONALIZED_LEARNING) != null) shouldBe true
                }
            }
        }
    })
