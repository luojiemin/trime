/*
 * SPDX-FileCopyrightText: 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.gates

import com.osfans.trime.jarvis.vision.ExternalCapturePolicy
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain

class ExternalCapturePolicyTest :
    BehaviorSpec({
        val expectedPkgs = setOf(
            "com.android.camera",
            "com.android.photopicker",
            "com.google.android.photopicker",
            "com.android.providers.media.module",
            "com.android.documentsui",
        )

        given("externalCapture/pendingRequest 显式状态策略（保留会话、Back/取消/超时/非预期窗口清理）") {
            then("启动外部拍照/选图后 requestId 与超时起点绑定，预期系统相机/选图窗口保持会话且面板隐藏") {
                val launched = ExternalCapturePolicy.launch("req-1", "camera", nowElapsedMs = 10_000L)
                launched.state.inFlight shouldBe true
                launched.state.requestId shouldBe "req-1"
                launched.action shouldBe ExternalCapturePolicy.Action.HIDE_PANEL_KEEP_SESSION

                val targets = listOf("com.android.camera", "com.android.providers.media.module", "com.osfans.trime.debug", "com.android.systemui")
                var s = launched.state
                for ((idx, pkg) in targets.withIndex()) {
                    val r = ExternalCapturePolicy.onWindowChanged(s, pkg, pkg, expectedPkgs, "com.osfans.trime.debug", nowElapsedMs = 11_000L + idx * 500L)
                    r.action shouldBe ExternalCapturePolicy.Action.HIDE_PANEL_KEEP_SESSION
                    r.state.inFlight shouldBe true
                    r.state.requestId shouldBe "req-1"
                    r.state.startedAtElapsedMs shouldBe 10_000L
                    s = r.state
                }
            }

            then("匹配 requestId 的返回恢复面板并交给控制器处理图片/取消；过期迟到或非匹配返回不得劫持") {
                val s = ExternalCapturePolicy.State(true, "req-current", 10_000L, "pick")
                val stale = ExternalCapturePolicy.onProxyFinished(s, "req-old", nowElapsedMs = 20_000L)
                stale.action shouldBe ExternalCapturePolicy.Action.IDLE
                stale.state shouldBe s

                val okRet = ExternalCapturePolicy.onProxyFinished(s, "req-current", nowElapsedMs = 30_000L)
                okRet.action shouldBe ExternalCapturePolicy.Action.RESTORE_PANEL_HANDLE_RESULT
                okRet.state.inFlight shouldBe false
                okRet.state.requestId shouldBe null

                val lateDup = ExternalCapturePolicy.onProxyFinished(okRet.state, "req-current", nowElapsedMs = 31_000L)
                lateDup.action shouldBe ExternalCapturePolicy.Action.IDLE

                val afterDeadline = ExternalCapturePolicy.onProxyFinished(s, "req-current", nowElapsedMs = 10_000L + ExternalCapturePolicy.TIMEOUT_MS + 1L)
                afterDeadline.action shouldBe ExternalCapturePolicy.Action.CLEANUP_CLOSE_SESSION
            }

            then("120s 超时前保持，到期安全清理关闭；超时后幂等不重复清理") {
                ExternalCapturePolicy.TIMEOUT_MS shouldBe 120_000L
                val s = ExternalCapturePolicy.launch("req-t", "pick", 5_000L).state
                val beforeDue = ExternalCapturePolicy.onTimeout(s, 5_000L + ExternalCapturePolicy.TIMEOUT_MS - 1L)
                beforeDue.action shouldBe ExternalCapturePolicy.Action.HIDE_PANEL_KEEP_SESSION
                beforeDue.state.inFlight shouldBe true

                val due = ExternalCapturePolicy.onTimeout(s, 5_000L + ExternalCapturePolicy.TIMEOUT_MS)
                due.action shouldBe ExternalCapturePolicy.Action.CLEANUP_CLOSE_SESSION
                due.state.inFlight shouldBe false
                ExternalCapturePolicy.onTimeout(due.state, 999_000L).action shouldBe ExternalCapturePolicy.Action.IDLE

                val lateWin = ExternalCapturePolicy.onWindowChanged(s, "com.android.camera", "com.android.camera", expectedPkgs, "com.osfans.trime.debug", 5_000L + ExternalCapturePolicy.TIMEOUT_MS + 5L)
                lateWin.action shouldBe ExternalCapturePolicy.Action.CLEANUP_CLOSE_SESSION
            }

            then("Back/取消与切到非预期第三方 App 都走安全清理关闭而非残留隐藏面板") {
                val s = ExternalCapturePolicy.launch("req-x", "pick", 1_000L).state
                for (unexpected in listOf("com.tencent.mm", "com.android.chrome", "com.example.unknown")) {
                    val r = ExternalCapturePolicy.onWindowChanged(s, unexpected, unexpected, expectedPkgs, "com.osfans.trime.debug", 2_000L)
                    r.action shouldBe ExternalCapturePolicy.Action.CLEANUP_CLOSE_SESSION
                    r.state.inFlight shouldBe false
                }
                val cancel = ExternalCapturePolicy.onBackOrCancel(s)
                cancel.action shouldBe ExternalCapturePolicy.Action.CLEANUP_CLOSE_SESSION
                cancel.state.inFlight shouldBe false
            }

            then("新启动覆盖旧 requestId 使旧票据自动失效，服务源码接入策略与超时取消 runnable") {
                val s1 = ExternalCapturePolicy.launch("req-A", "pick", 1_000L).state
                val s2 = ExternalCapturePolicy.launch("req-B", "camera", 2_000L).state
                s2.requestId shouldBe "req-B"
                ExternalCapturePolicy.onProxyFinished(s2, "req-A", 3_000L).action shouldBe ExternalCapturePolicy.Action.IDLE
                ExternalCapturePolicy.onProxyFinished(s2, "req-B", 3_100L).action shouldBe ExternalCapturePolicy.Action.RESTORE_PANEL_HANDLE_RESULT

                val sa = readMainSource("java/com/osfans/trime/screenassist/ScreenAssistAccessibilityService.kt")
                sa shouldContain "ExternalCapturePolicy.onWindowChanged"
                sa shouldContain "ExternalCapturePolicy.onTimeout"
                sa shouldContain "ExternalCapturePolicy.onProxyFinished"
                sa shouldContain "mainHandler.removeCallbacks(jarvisExternalTimeoutRunnable)"
                val vc = readMainSource("java/com/osfans/trime/jarvis/vision/JarvisVisionController.kt")
                vc shouldContain "discardTempFile(returnedId)"
            }
        }
    })
