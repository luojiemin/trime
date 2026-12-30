/*
 * SPDX-FileCopyrightText: 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.gates

import com.osfans.trime.ime.ai.session.AiHistoryPrivacy
import com.osfans.trime.ime.input.InputPrivacyGuard
import com.osfans.trime.ime.voice.AsrIdlePolicy
import com.osfans.trime.screenassist.ScreenAssistLifecyclePolicy
import com.osfans.trime.screenassist.ScreenSafetyGate
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe

class PermissionRevocationGateTest :
    BehaviorSpec({
        given("GATE-SEC-04 权限撤销后零读取零外发与资源释放") {
            then("无障碍撤销或总开关关闭时安全闸拒绝且生命周期策略禁止截屏读取网络与入库") {
                val base = ScreenSafetyGate.ContextSnapshot(
                    enabled = true,
                    accessibilityGranted = true,
                    packageName = "com.example.normal",
                )
                val noA11y = ScreenSafetyGate.decide(base.copy(accessibilityGranted = false), nowMs = 10_000L)
                noA11y.allowed shouldBe false
                noA11y.code shouldBe "accessibility_unavailable"
                AiHistoryPrivacy.canStoreScreenSession(base.copy(accessibilityGranted = false), networkPlanAllowed = true, textGateAllowed = true) shouldBe false
                ScreenAssistLifecyclePolicy.allowsCaptureReadOrNetwork(enabledPref = true, accessibilityGranted = false) shouldBe false
                ScreenAssistLifecyclePolicy.allowsCaptureReadOrNetwork(enabledPref = false, accessibilityGranted = true) shouldBe false

                val disabled = ScreenSafetyGate.decide(base.copy(enabled = false), nowMs = 10_000L)
                disabled.allowed shouldBe false
                disabled.code shouldBe "disabled"
                ScreenAssistLifecyclePolicy.quickMenuState(screenAssistEnabled = true, accessibilityGranted = false).action shouldBe
                    ScreenAssistLifecyclePolicy.QuickAction.OPEN_ACCESSIBILITY_SETTINGS
                ScreenAssistLifecyclePolicy.exitRestoresIdleFlags(0x1 or 0x8 or 0x10) shouldBe true
            }

            then("键盘敏感输入识别与 ASR 内存回收策略纯逻辑可用") {
                (InputPrivacyGuard.blockReason(ScreenSafetyGate.TYPE_CLASS_TEXT or ScreenSafetyGate.TYPE_TEXT_VARIATION_PASSWORD, 0) != null) shouldBe true
                (InputPrivacyGuard.blockReason(ScreenSafetyGate.TYPE_CLASS_TEXT, InputPrivacyGuard.IME_FLAG_NO_PERSONALIZED_LEARNING) != null) shouldBe true
                InputPrivacyGuard.blockReason(ScreenSafetyGate.TYPE_CLASS_TEXT, 0) shouldBe null

                AsrIdlePolicy.shouldUnloadOnTrimMemory(5) shouldBe true
                AsrIdlePolicy.shouldUnloadOnTrimMemory(20) shouldBe true
                AsrIdlePolicy.shouldUnloadOnTrimMemory(0) shouldBe false
                AsrIdlePolicy.shouldUnloadWhenIdle(sessionActive = true, idleElapsedMs = 600_000L) shouldBe false
                AsrIdlePolicy.shouldUnloadWhenIdle(sessionActive = false, idleElapsedMs = 120_000L) shouldBe true
            }

            then("源码确认撤销/退出时取消在途任务释放音频与模型且服务进入 eventTypes=0 休眠") {
                val sa = readMainSource("java/com/osfans/trime/screenassist/ScreenAssistAccessibilityService.kt")
                sa.contains("shutdownAssistantViews") shouldBe true
                sa.contains("inFlightJob?.cancel()") shouldBe true
                sa.contains("setServiceInfo(info)") shouldBe true

                val asr = readMainSource("java/com/osfans/trime/ime/voice/LocalMultiAsrEngine.kt")
                asr.contains("stopInternal()") shouldBe true
                asr.contains("audioRecord?.stop()") shouldBe true
                asr.contains("releaseModelsForMemoryPressure") shouldBe true
                asr.contains("onlineRecognizer = null") shouldBe true
                asr.contains("offlineRecognizer = null") shouldBe true

                val ims = readMainSource("java/com/osfans/trime/ime/core/TrimeInputMethodService.kt")
                ims.contains("onTrimMemory") shouldBe true
            }
        }
    })
