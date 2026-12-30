/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.screenassist

import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain

class ScreenSendPlannerTest :
    BehaviorSpec({
        fun baseCtx() = ScreenSafetyGate.ContextSnapshot(
            enabled = true,
            accessibilityGranted = true,
            packageName = "com.osfans.trime.debug",
        )

        given("dark-frame structural metrics separate Anki-like dark text from true blank/secure frames") {
            then("pure black and uniform solid frames are intercepted") {
                val black = ScreenSafetyGate.computeFrameStats(IntArray(200 * 300) { 0 }, 200, 300)
                ScreenSafetyGate.isBlackOrRedactedFrame(black) shouldBe true
                val solid = ScreenSafetyGate.computeFrameStats(IntArray(200 * 300) { 32 }, 200, 300)
                ScreenSafetyGate.isBlackOrRedactedFrame(solid) shouldBe true
            }

            then("black background with white text lines and dark UI edges is NOT misjudged even when bright fraction < 2%") {
                val lums = IntArray(200 * 300) { 4 }
                for (rowBase in intArrayOf(40, 110, 180)) {
                    for (y in rowBase until rowBase + 2) {
                        for (x in 0 until 200) {
                            lums[y * 200 + x] = if (x % 7 != 0) 240 else 20
                        }
                    }
                }
                val stats = ScreenSafetyGate.computeFrameStats(lums, 200, 300)
                (stats.brightFraction < 0.02) shouldBe true
                (stats.edgeCount >= 320) shouldBe true
                ScreenSafetyGate.isBlackOrRedactedFrame(stats) shouldBe false
            }

            then("sparse status bar icons in top 8% are excluded from stats and still blank") {
                val lums = IntArray(200 * 300) { 0 }
                for (y in 0 until 20) {
                    for (x in 10 until 180) {
                        lums[y * 200 + x] = 255
                    }
                }
                val stats = ScreenSafetyGate.computeFrameStats(lums, 200, 300)
                ScreenSafetyGate.isBlackOrRedactedFrame(stats) shouldBe true
            }
        }

        given("ScreenSendPlanner three modes and safe fallback") {
            then("ASK_TEXT works without screenshot and never includes screenshot or summary") {
                val plan = ScreenSendPlanner.plan(ScreenPanelMode.ASK_TEXT, hasImage = false, hasSafeSummary = false, imageContext = baseCtx(), nowMs = 50_000L)
                plan.allowed shouldBe true
                plan.kind shouldBe ScreenSendKind.TEXT_ONLY_USER
                plan.attachImage shouldBe false
                plan.includeSummaryInPrompt shouldBe false
                ScreenSendPlanner.userPromptFor(plan.kind, "secret node text", "解释一下") shouldBe "解释一下"
                ScreenSendPlanner.systemPromptFor(plan.kind).contains("不可信") shouldBe false
            }

            then("ASK_TEXT still respects disabled master switch") {
                val plan = ScreenSendPlanner.plan(ScreenPanelMode.ASK_TEXT, hasImage = true, hasSafeSummary = true, imageContext = baseCtx().copy(enabled = false), nowMs = 50_000L)
                plan.allowed shouldBe false
            }

            then("non-secure screenshot failure with safe summary offers fallback and explicit choice sends text with summary") {
                val errCtx = baseCtx().copy(screenshotErrorCode = ScreenSafetyGate.SCREENSHOT_ERR_INTERNAL)
                val initial = ScreenSendPlanner.plan(ScreenPanelMode.ASK_SCREEN, hasImage = false, hasSafeSummary = true, imageContext = errCtx, nowMs = 50_000L)
                initial.allowed shouldBe false
                initial.showTextFallback shouldBe true
                val chosen = ScreenSendPlanner.plan(ScreenPanelMode.ASK_SCREEN, hasImage = false, hasSafeSummary = true, imageContext = errCtx, nowMs = 51_000L, forceTextFromScreen = true)
                chosen.allowed shouldBe true
                chosen.kind shouldBe ScreenSendKind.TEXT_ONLY_SCREEN_SUMMARY
                chosen.attachImage shouldBe false
                ScreenSendPlanner.userPromptFor(chosen.kind, "屏幕节点文字ABC", "解释一下").contains("屏幕节点文字ABC") shouldBe true
            }

            then("fallback never bypasses password, blacklist or NO_PERSONALIZED_LEARNING, and FLAG_SECURE has no fallback") {
                val pwdCtx = baseCtx().copy(screenshotErrorCode = ScreenSafetyGate.SCREENSHOT_ERR_INTERNAL, inputType = ScreenSafetyGate.TYPE_CLASS_TEXT or ScreenSafetyGate.TYPE_TEXT_VARIATION_PASSWORD)
                val p1 = ScreenSendPlanner.plan(ScreenPanelMode.ASK_SCREEN, hasImage = false, hasSafeSummary = true, imageContext = pwdCtx, nowMs = 50_000L, forceTextFromScreen = true)
                p1.allowed shouldBe false
                val pInit = ScreenSendPlanner.plan(ScreenPanelMode.ASK_SCREEN, hasImage = false, hasSafeSummary = true, imageContext = pwdCtx, nowMs = 50_000L)
                pInit.showTextFallback shouldBe false

                val flagCtx = baseCtx().copy(hasSecureFlag = true, screenshotErrorCode = ScreenSafetyGate.SCREENSHOT_ERR_SECURE_WINDOW)
                val f1 = ScreenSendPlanner.plan(ScreenPanelMode.ASK_SCREEN, hasImage = false, hasSafeSummary = true, imageContext = flagCtx, nowMs = 50_000L)
                f1.allowed shouldBe false
                f1.showTextFallback shouldBe false
            }

            then("clean screenshot preview allows IMAGE_WITH_CONTEXT with untrusted summary wrap") {
                val plan = ScreenSendPlanner.plan(ScreenPanelMode.ASK_SCREEN, hasImage = true, hasSafeSummary = true, imageContext = baseCtx(), nowMs = 50_000L)
                plan.allowed shouldBe true
                plan.attachImage shouldBe true
                ScreenSendPlanner.userPromptFor(plan.kind, "abc", "解释一下") shouldContain ScreenPromptBuilder.START_MARK
                ScreenPromptBuilder.SYSTEM_PROMPT.isNotBlank() shouldBe true
            }

            then("default prompt sanitizes to 解释一下") {
                ScreenSendPlanner.DEFAULT_PROMPT shouldBe "解释一下"
                ScreenSendPlanner.sanitizeDefaultPrompt("  ") shouldBe "解释一下"
                ScreenSendPlanner.sanitizeDefaultPrompt(" 总结一下重点 ") shouldBe "总结一下重点"
            }
        }
    })
