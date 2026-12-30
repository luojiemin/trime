/*
 * SPDX-FileCopyrightText: 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.gates

import com.osfans.trime.ime.voice.AsrIdlePolicy
import com.osfans.trime.jarvis.notification.NotificationPrivacyPolicy
import com.osfans.trime.jarvis.notification.NotificationRingBuffer
import com.osfans.trime.screenassist.ScreenAssistLifecyclePolicy
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain

private fun allMainKotlin(): List<java.io.File> = java.io.File("src/main").walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()

class GatePower01WakeLockAndPollingTest :
    BehaviorSpec({
        given("GATE-PWR-01 零后台轮询与零 WakeLock") {
            then("生产源码无 newWakeLock/WakeLock.acquire/scheduleAtFixedRate/Timer 轮询，ASR 卸载为一次性 120s postDelayed") {
                val ktFiles = allMainKotlin()
                for (f in ktFiles) {
                    val t = f.readText(Charsets.UTF_8)
                    t shouldNotContain "newWakeLock"
                    t shouldNotContain "WakeLock.acquire"
                    t shouldNotContain "scheduleAtFixedRate"
                    t shouldNotContain "java.util.Timer"
                    t shouldNotContain "AlarmManager.setRepeating"
                    t shouldNotContain ".setRepeating("
                }
                val asr = readMainSource("java/com/osfans/trime/ime/voice/LocalMultiAsrEngine.kt")
                val runnableBlock = asr.substringAfter("idleUnloadRunnable = Runnable {").substringBefore("}")
                runnableBlock shouldNotContain "postDelayed"
                asr shouldContain "mainHandler.postDelayed(idleUnloadRunnable, IDLE_MODEL_UNLOAD_MS)"
                asr shouldContain "mainHandler.removeCallbacks(idleUnloadRunnable)"
            }
        }
    })

class GatePower02NoPersistentNetworkTest :
    BehaviorSpec({
        given("GATE-PWR-02 零常驻网络连接") {
            then("无 WebSocket 长连接与 ping 心跳，Provider 禁压缩缓冲且取消/结束 finally disconnect") {
                for (f in allMainKotlin()) {
                    val t = f.readText(Charsets.UTF_8)
                    t shouldNotContain "okhttp3.WebSocket"
                    t shouldNotContain "newWebSocket("
                    t shouldNotContain "pingInterval("
                }
                for (rel in listOf("java/com/osfans/trime/ime/ai/KimiClient.kt", "java/com/osfans/trime/ime/ai/provider/OpenAiCompatProvider.kt", "java/com/osfans/trime/ime/ai/provider/GeminiChatProvider.kt")) {
                    val t = readMainSource(rel)
                    t shouldContain "connection.disconnect()"
                    t shouldContain "Accept-Encoding"
                }
            }
        }
    })

class GatePower03A11yDormantZeroWakeTest :
    BehaviorSpec({
        given("GATE-PWR-03 无障碍退出休眠零事件唤醒与写盘去抖") {
            then("退出调用 setServiceInfo(eventTypes=0, flags=0) 并重启用恢复原值，writeDiag 去抖、XML 无手势/触摸探索权限") {
                val sa = readMainSource("java/com/osfans/trime/screenassist/ScreenAssistAccessibilityService.kt")
                sa shouldContain "applyAccessibilityEventDormancy"
                sa shouldContain "setServiceInfo(info)"
                sa shouldContain "info.eventTypes = 0"
                sa shouldContain "info.flags = 0"
                sa shouldContain "TYPE_WINDOW_STATE_CHANGED"
                sa shouldContain "FLAG_RETRIEVE_INTERACTIVE_WINDOWS"
                sa shouldContain "lastDiagSig"
                sa shouldContain "minGapMs"
                sa shouldContain "it.fill(0)"

                ScreenAssistLifecyclePolicy.allowsCaptureReadOrNetwork(enabledPref = false, accessibilityGranted = true) shouldBe false
                ScreenAssistLifecyclePolicy.allowsCaptureReadOrNetwork(enabledPref = true, accessibilityGranted = true) shouldBe true

                val xml = readMainSource("res/xml/screen_assist_accessibility.xml")
                xml shouldNotContain "canPerformGestures"
                xml shouldNotContain "flagRequestTouchExplorationMode"
                xml shouldContain "android:accessibilityEventTypes=\"typeWindowStateChanged|typeWindowsChanged\""
            }
        }
    })

class GatePower04AsrAndTtsLazyReleaseTest :
    BehaviorSpec({
        given("GATE-PWR-04 本地模型懒加载 + 120 秒闲置卸载 + onTrimMemory 释放 + TTS 按需与 shutdown") {
            then("AsrIdlePolicy 120s 边界与 trim level 精确，引擎置空释放与系统回调接线完整，TTS 走 FeedbackResource shutdown") {
                AsrIdlePolicy.IDLE_RELEASE_TIMEOUT_MS shouldBe 120_000L
                AsrIdlePolicy.shouldUnloadWhenIdle(sessionActive = false, idleElapsedMs = 119_999L) shouldBe false
                AsrIdlePolicy.shouldUnloadWhenIdle(sessionActive = false, idleElapsedMs = 120_000L) shouldBe true
                AsrIdlePolicy.shouldUnloadWhenIdle(sessionActive = true, idleElapsedMs = 999_999L) shouldBe false
                for (level in listOf(5, 10, 15, 20, 40, 60, 80)) AsrIdlePolicy.shouldUnloadOnTrimMemory(level) shouldBe true
                AsrIdlePolicy.shouldUnloadOnTrimMemory(0) shouldBe false

                val asr = readMainSource("java/com/osfans/trime/ime/voice/LocalMultiAsrEngine.kt")
                asr shouldContain "onlineRecognizer?.release()"
                asr shouldContain "onlineRecognizer = null"
                asr shouldContain "offlineRecognizer?.release()"
                asr shouldContain "offlineRecognizer = null"
                asr shouldContain "fun releaseModelsForMemoryPressure()"

                val ims = readMainSource("java/com/osfans/trime/ime/core/TrimeInputMethodService.kt")
                ims shouldContain "override fun onTrimMemory(level: Int)"
                ims shouldContain "releaseLocalAsrModelsOnMemoryPressure()"

                val feedback = readMainSource("java/com/osfans/trime/ime/keyboard/InputFeedbackManager.kt")
                feedback shouldContain "FeedbackResource<TextToSpeech> { it.shutdown() }"
                val resource = readMainSource("java/com/osfans/trime/ime/keyboard/FeedbackResource.kt")
                resource shouldContain "if (!canAcquire || !enabled) return null"
            }
        }
    })

class GatePower05FgsStrictSessionTest :
    BehaviorSpec({
        given("GATE-PWR-05 前台语音服务严格会话限定（范围外不声明常驻麦克风 FGS）") {
            then("主清单不声明 microphone 前台服务与权限，源码无后台常驻麦克风启动") {
                val manifest = readMainSource("AndroidManifest.xml")
                manifest shouldNotContain "foregroundServiceType=\"microphone\""
                manifest shouldNotContain "FOREGROUND_SERVICE_MICROPHONE"
            }
        }
    })

class GatePower06WorkManagerNormalizedTest :
    BehaviorSpec({
        given("GATE-PWR-06 WorkManager 统一 Configuration.Provider 初始化且禁周期精确闹钟") {
            then("Application 实现 Configuration.Provider，Manifest 移除 WorkManagerInitializer 走按需初始化，业务零手动 initialize 且 BatteryNotLow") {
                val appSrc = readMainSource("java/com/osfans/trime/TrimeApplication.kt")
                appSrc shouldContain "androidx.work.Configuration.Provider"
                appSrc shouldContain "workManagerConfiguration"

                val manifest = readMainSource("AndroidManifest.xml")
                manifest shouldContain "androidx.work.WorkManagerInitializer"
                manifest shouldContain "tools:node=\"remove\""

                val bg = readMainSource("java/com/osfans/trime/worker/BackgroundSyncWork.kt")
                bg shouldNotContain "WorkManager.initialize("
                bg shouldContain "WorkManager.getInstance(context)"
                bg shouldContain "setRequiresBatteryNotLow(true)"

                for (f in allMainKotlin()) {
                    f.readText(Charsets.UTF_8) shouldNotContain "WorkManager.initialize("
                }
            }
        }
    })

class GatePower07NotificationO1RingBufferTest :
    BehaviorSpec({
        given("GATE-PWR-07 通知零即时推理 O(1) 有界纯内存环形缓冲") {
            then("环形缓冲 <=30 条、单条 <=200 字、纯内存无 I/O/网络/LLM，Manifest 不声明监听服务") {
                val buf = NotificationRingBuffer()
                val wl = setOf("com.example.normal")
                for (i in 1..100) {
                    val raw = "普通日程提醒 $i"
                    if (NotificationPrivacyPolicy.admit(NotificationPrivacyPolicy.NotificationInput("com.example.normal", raw), wl, false)) {
                        buf.addCleanEntry(NotificationPrivacyPolicy.preCleanText(raw)!!)
                    }
                }
                buf.size shouldBe 30
                buf.snapshot().size shouldBe 30
                buf.snapshot().all { it.length <= 200 } shouldBe true
                buf.snapshot().first().contains("71") shouldBe true

                val src = readMainSource("java/com/osfans/trime/jarvis/notification/NotificationPrivacyPolicy.kt")
                src shouldNotContain "HttpURLConnection"
                src shouldNotContain "OkHttp"
                src shouldNotContain "AiSessionRunner"
                src shouldNotContain "File("
                readMainSource("AndroidManifest.xml") shouldNotContain "NotificationListenerService"
            }
        }
    })
