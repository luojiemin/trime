/*
 * SPDX-FileCopyrightText: 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.gates

import com.osfans.trime.ime.ai.KimiStreamEvent
import com.osfans.trime.ime.ai.provider.AiChatProvider
import com.osfans.trime.ime.ai.provider.AiChatRequest
import com.osfans.trime.ime.ai.provider.AiProviderId
import com.osfans.trime.ime.ai.session.AiAnswerLength
import com.osfans.trime.ime.ai.session.AiSessionResult
import com.osfans.trime.ime.ai.session.AiSessionRunner
import com.osfans.trime.ime.ai.session.AiSessionSource
import com.osfans.trime.ime.ai.session.AiTurnKind
import com.osfans.trime.ime.ai.session.InMemoryAiHistoryRepository
import com.osfans.trime.ime.ai.session.RunTurnParams
import com.osfans.trime.ime.ai.session.RunnerEndpoint
import com.osfans.trime.jarvis.vision.ExternalCapturePolicy
import com.osfans.trime.jarvis.vision.VisionImagePolicy
import com.osfans.trime.jarvis.vision.VisionPromptPolicy
import com.osfans.trime.jarvis.voice.ReusableEngineSlot
import com.osfans.trime.jarvis.voice.VoiceDialogStateMachine
import com.osfans.trime.jarvis.voice.VoiceDialogStateMachine.Command
import com.osfans.trime.jarvis.voice.VoiceDialogStateMachine.Event
import com.osfans.trime.jarvis.voice.VoiceDialogStateMachine.Phase
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicBoolean

private class FlippingStaleProvider(private val onFirstDelta: () -> Unit) : AiChatProvider {
    override val id: AiProviderId = AiProviderId.KIMI

    override fun streamChat(baseUrl: String, apiKey: String, request: AiChatRequest): Flow<KimiStreamEvent> = flow {
        emit(KimiStreamEvent.HttpMeta(200, "m"))
        emit(KimiStreamEvent.Delta("前半段"))
        onFirstDelta()
        emit(KimiStreamEvent.Delta("取消后的迟到片段"))
        emit(KimiStreamEvent.Done(200, "m", "stop"))
    }
}

class JarvisStageA12RisksAuditTest :
    BehaviorSpec({
        given("Gemini 6 P1 + 6 P2 全量风险闭环确定性验证") {
            then("S-P1-4 ReusableEngineSlot：同 kind 连续多轮只创建一次实例零销毁，切 kind 才释放旧实例，release 释放后可重建") {
                var createCount = 0
                var releaseCount = 0
                var resetCount = 0
                val slot = ReusableEngineSlot<String, Any>()

                val a1 = slot.obtain("zipformer", { resetCount++ }, { releaseCount++ }) {
                    createCount++
                    Any()
                }
                val a2 = slot.obtain("zipformer", { resetCount++ }, { releaseCount++ }) {
                    createCount++
                    Any()
                }
                val a3 = slot.obtain("zipformer", { resetCount++ }, { releaseCount++ }) {
                    createCount++
                    Any()
                }
                (a1 === a2 && a2 === a3) shouldBe true
                createCount shouldBe 1
                releaseCount shouldBe 0
                resetCount shouldBe 2
                slot.hasCurrentFor("zipformer") shouldBe true

                val b1 = slot.obtain("sensevoice", { resetCount++ }, { releaseCount++ }) {
                    createCount++
                    Any()
                }
                (b1 !== a1) shouldBe true
                createCount shouldBe 2
                releaseCount shouldBe 1

                slot.release { releaseCount++ }
                releaseCount shouldBe 2
                slot.current shouldBe null
                slot.obtain("sensevoice", { resetCount++ }, { releaseCount++ }) {
                    createCount++
                    Any()
                }
                createCount shouldBe 3
            }

            then("S-P1-5 启动代理异常回滚：清理临时文件、回调 Aborted 恢复面板可见并取消超时；策略超时比较统一 >= 边界") {
                val vc = readMainSource("java/com/osfans/trime/jarvis/vision/JarvisVisionController.kt")
                val catchBody = vc.substringAfter("JarvisVisionProxyActivity.start(context, mode, reqId)").substringAfter("catch (t: Throwable) {").substringBefore("\n        }")
                catchBody shouldContain "discardTempFile(reqId)"
                catchBody shouldContain "onExternalCaptureAborted(reqId)"
                catchBody shouldContain "JarvisVisionProxyActivity.pendingCallback = null"

                val sa = readMainSource("java/com/osfans/trime/screenassist/ScreenAssistAccessibilityService.kt")
                val abortBody = sa.substringAfter("override fun onExternalCaptureAborted(").substringBefore("override fun onExternalCaptureFinished(")
                abortBody shouldContain "removeCallbacks(jarvisExternalTimeoutRunnable)"
                abortBody shouldContain "pv.visibility = View.VISIBLE"
                abortBody shouldContain "ExternalCapturePolicy.onBackOrCancel"

                val s = ExternalCapturePolicy.State(true, "r1", 1_000L, "camera")
                ExternalCapturePolicy.onProxyFinished(s, "r1", 1_000L + ExternalCapturePolicy.TIMEOUT_MS).action shouldBe
                    ExternalCapturePolicy.Action.CLEANUP_CLOSE_SESSION
            }

            then("S-P1-6 非导出 ACTION_SCREEN_OFF 广播监听与注销接线 + ScreenTapped 真实触摸监听接线立即停 TTS 不开麦") {
                val sa = readMainSource("java/com/osfans/trime/screenassist/ScreenAssistAccessibilityService.kt")
                sa shouldContain "android.content.Intent.ACTION_SCREEN_OFF"
                sa shouldContain "screen_off_cancel"
                val onDestroyBody = sa.substringAfter("override fun onDestroy()").substringBefore("private fun cleanupViewsAndState()")
                onDestroyBody shouldContain "unregisterReceiver(screenOffReceiver)"
                val screenOffBlock = sa.substringAfter("private val screenOffReceiver =").substringBefore("private var lastFetchedWeb")
                screenOffBlock shouldContain "android.content.Intent.ACTION_SCREEN_OFF"
                sa shouldContain "android.content.IntentFilter(android.content.Intent.ACTION_SCREEN_OFF)"
                sa shouldContain "androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED"
                sa shouldContain "jarvisVoiceController?.onPanelSurfaceTapped()"

                val vc = readMainSource("java/com/osfans/trime/jarvis/voice/JarvisVoiceDialogController.kt")
                vc shouldContain "setOnTouchListener(surfaceTapListener)"
                vc shouldContain "fun onPanelSurfaceTapped()"

                val speaking = VoiceDialogStateMachine.State(phase = Phase.SPEAKING, generation = 4L, sessionActive = true)
                val tr = VoiceDialogStateMachine.reduce(speaking, Event.ScreenTapped)
                tr.state.phase shouldBe Phase.IDLE
                tr.state.ttsActive shouldBe false
                tr.state.micActive shouldBe false
                tr.commands shouldBe listOf(Command.StopTts)
            }

            then("S-P2-1 isStale 机制真实运行验证：流中途置 stale 返回 Stale 且历史仓库零写入、迟到片段不回调") {
                runBlocking {
                    val cancelled = AtomicBoolean(false)
                    val provider = FlippingStaleProvider(onFirstDelta = { cancelled.set(true) })
                    val repo = InMemoryAiHistoryRepository()
                    val runner = AiSessionRunner(repo) { provider }
                    var partialBeforeStale = 0
                    var partialAfterStale = 0
                    val result = runner.runTurn(
                        RunTurnParams(
                            sessionId = "late-race",
                            source = AiSessionSource.SCREEN_TEXT,
                            existingSession = null,
                            userText = "测试迟到竞态",
                            storeUserText = "测试迟到竞态",
                            kind = AiTurnKind.NEW_TOPIC,
                            provider = AiProviderId.KIMI,
                            endpoint = RunnerEndpoint("https://api.kimi.com/coding/v1", "sk-test", "k3.2-flash"),
                            baseSystemPrompt = "sys",
                            length = AiAnswerLength.STANDARD,
                            deepMode = false,
                            allowNetwork = true,
                            allowPersist = true,
                            isStale = { cancelled.get() },
                            onPartial = {
                                if (cancelled.get()) partialAfterStale++ else partialBeforeStale++
                            },
                        ),
                    )
                    result.shouldBeInstanceOf<AiSessionResult.Stale>()
                    repo.list().isEmpty() shouldBe true
                    (partialBeforeStale >= 1) shouldBe true
                    partialAfterStale shouldBe 0

                    val vSrc = readMainSource("java/com/osfans/trime/jarvis/voice/JarvisVoiceDialogController.kt")
                    val viSrc = readMainSource("java/com/osfans/trime/jarvis/vision/JarvisVisionController.kt")
                    vSrc shouldContain "isStale = { released || state.generation != gen }"
                    viSrc shouldContain "isStale = { released || visionTurnSeq != turnSeq }"
                }
            }

            then("S-P2-2 自动互译目标语言指令语义正确，不再出现「翻译成中英互译自动」病句") {
                for (wire in listOf("auto_zh_en", "zh", "en", null)) {
                    val phrase = VisionPromptPolicy.translateTargetInstruction(wire)
                    val prompt = VisionPromptPolicy.modelUserText(VisionPromptPolicy.Action.TRANSLATE, "", phrase)
                    prompt shouldNotContain "翻译成中英互译自动"
                }
                val autoP = VisionPromptPolicy.modelUserText(VisionPromptPolicy.Action.TRANSLATE, "", VisionPromptPolicy.translateTargetInstruction("auto_zh_en"))
                autoP shouldContain "互译"
                VisionPromptPolicy.translateTargetInstruction("zh") shouldContain "中文"
                VisionPromptPolicy.translateTargetInstruction("en") shouldContain "英文"
                val vc = readMainSource("java/com/osfans/trime/jarvis/vision/JarvisVisionController.kt")
                vc shouldNotContain "AiTranslatePolicy.settingLabel"
            }

            then("S-P2-3 相机授权仅走 Intent ClipData 作用域授权，不做全量相机包遍历 grant；camera 分支只用本请求私有 cameraUri") {
                val px = readMainSource("java/com/osfans/trime/jarvis/vision/JarvisVisionProxyActivity.kt")
                px shouldNotContain "grantUriPermission("
                px shouldContain "clipData = ClipData.newRawUri"
                px shouldContain "FLAG_GRANT_WRITE_URI_PERMISSION"
                px shouldContain "val uriStr = if (mode == MODE_CAMERA) cameraUri?.toString() else data?.data?.toString()"
            }

            then("S-P2-4 main 源集全部 debug 注入/模拟方法均带 BuildConfig.DEBUG 硬守卫") {
                val targets = mapOf(
                    "java/com/osfans/trime/jarvis/voice/JarvisVoiceDialogController.kt" to listOf("debugInjectSyntheticTranscript", "debugSimulateHungFinalizeForTest", "debugTriggerNoisyForTest"),
                    "java/com/osfans/trime/jarvis/vision/JarvisVisionController.kt" to listOf("debugLoadSyntheticImageForTest"),
                    "java/com/osfans/trime/jarvis/voice/OfflineTtsPlayer.kt" to listOf("debugTriggerNoisyHandlerForTest"),
                    "java/com/osfans/trime/jarvis/voice/JarvisVoiceAsrEngine.kt" to listOf("debugSuppressNextFinalOnceForTest"),
                    "java/com/osfans/trime/screenassist/ScreenAssistAccessibilityService.kt" to listOf("debugInjectJarvisVoiceTranscript", "debugLoadJarvisSyntheticImage", "debugSimulateHungVoiceFinalize", "debugTriggerVoiceNoisy"),
                )
                for ((rel, fns) in targets) {
                    val src = readMainSource(rel)
                    for (fn in fns) {
                        val body = src.substringAfter("fun $fn(").substringBefore("\n    fun ").substringBefore("\n    private fun ")
                        body shouldContain "BuildConfig.DEBUG"
                    }
                }
            }

            then("S-P2-5 图像字节释放在 runTurn 的 try/finally 内执行，取消路径也不滞留内存") {
                val vi = readMainSource("java/com/osfans/trime/jarvis/vision/JarvisVisionController.kt")
                val tryBlock = vi.substringAfter("val result = try {").substringBefore("when (result)")
                tryBlock shouldContain "runTurn("
                tryBlock shouldContain "} finally {"
                tryBlock shouldContain "clearPendingImageAfterTurn(keepNote = true)"
            }

            then("S-P2-6 URI authority 包名边界大小写不敏感且带点号分隔防误判") {
                val own = "com.osfans.trime.debug"
                VisionImagePolicy.isAllowedExternalContentUri("content", own, own) shouldBe false
                VisionImagePolicy.isAllowedExternalContentUri("content", own.uppercase(), own) shouldBe false
                VisionImagePolicy.isAllowedExternalContentUri("content", "$own.FILEPROVIDER", own) shouldBe false
                VisionImagePolicy.isAllowedExternalContentUri("content", "Com.OsFans.Trime.Debug.Something", own) shouldBe false
                VisionImagePolicy.isAllowedExternalContentUri("content", "${own}x.fileprovider", own) shouldBe true
                VisionImagePolicy.isAllowedExternalContentUri("content", "com.android.providers.media.documents", own) shouldBe true
            }

            then("S-P1-5b 外部选图返回原宿主包名 cachedPkg 不误判第三方窗口；陌生第三方包仍立即清理且原超时不延长") {
                val launched = ExternalCapturePolicy.launch("req-host", "camera", 10_000L, originHostPackage = "com.vivo.notes").state
                val hostRet = ExternalCapturePolicy.onWindowChanged(launched, "com.vivo.notes", "com.vivo.notes", setOf("com.android.camera"), "com.osfans.trime.debug", 12_000L)
                hostRet.action shouldBe ExternalCapturePolicy.Action.HIDE_PANEL_KEEP_SESSION
                hostRet.state.inFlight shouldBe true
                hostRet.state.originHostPackage shouldBe "com.vivo.notes"

                val cam = ExternalCapturePolicy.onWindowChanged(launched, "com.android.camera", "com.android.camera", setOf("com.android.camera"), "com.osfans.trime.debug", 13_000L)
                cam.action shouldBe ExternalCapturePolicy.Action.HIDE_PANEL_KEEP_SESSION
                val stranger = ExternalCapturePolicy.onWindowChanged(cam.state, "com.other.stranger", "com.other.stranger", setOf("com.android.camera"), "com.osfans.trime.debug", 14_000L)
                stranger.action shouldBe ExternalCapturePolicy.Action.CLEANUP_CLOSE_SESSION
                stranger.state.inFlight shouldBe false

                val blankOrigin = ExternalCapturePolicy.launch("req-b", "pick", 10_000L).state
                val other = ExternalCapturePolicy.onWindowChanged(blankOrigin, "com.vivo.notes", "com.vivo.notes", setOf("com.android.camera"), "com.osfans.trime.debug", 11_000L)
                other.action shouldBe ExternalCapturePolicy.Action.CLEANUP_CLOSE_SESSION

                val sa = readMainSource("java/com/osfans/trime/screenassist/ScreenAssistAccessibilityService.kt")
                sa shouldContain "originHostPackage = cachedPkg"
                sa shouldContain "override fun onTrimMemory(level: Int)"
                sa shouldContain "jarvisVoiceController?.releaseIdleAsrOnMemoryTrim()"
            }

            then("S-P1-4b 模型哈希校验缓存非滑动续期：仅在 !fresh 实算哈希后 markVerified，onTrimMemory 仅闲置态释放 ASR") {
                val asrSrc = readMainSource("java/com/osfans/trime/jarvis/voice/JarvisVoiceAsrEngine.kt")
                asrSrc shouldContain "if (!fresh) verifyCache.markVerified(kind.wire, sig, System.currentTimeMillis())"
                val vcSrc = readMainSource("java/com/osfans/trime/jarvis/voice/JarvisVoiceDialogController.kt")
                val trimBody = vcSrc.substringAfter("fun releaseIdleAsrOnMemoryTrim() {").substringBefore("\n    fun releaseAll()")
                trimBody shouldContain "state.phase == VoiceDialogStateMachine.Phase.IDLE && !state.micActive"
                trimBody shouldContain "asr.release()"
            }

            then("2000 步含新事件的全量随机序列压测：半双工不变量、awaitingAsrFinal 约束与 SpeakTts/SendQuestion 前置麦关闭") {
                val random = kotlin.random.Random(20261231)
                var s = VoiceDialogStateMachine.State()
                for (step in 0 until 2_000) {
                    val g = s.generation
                    val wrongG = g - 1
                    val pool = listOf(
                        Event.MicButtonTapped, Event.StopSpeakingTapped, Event.ScreenTapped,
                        Event.NewQuestionSubmitted("问"), Event.NewQuestionSubmitted("  "),
                        Event.TtsToggled(true), Event.TtsToggled(false), Event.CancelSession, Event.KeyguardOrExit,
                        Event.NoisyAudioInterrupted,
                        Event.SilenceTimeout(g), Event.SilenceTimeout(wrongG),
                        Event.AsrFinalizeTimeout(g), Event.AsrFinalizeTimeout(wrongG),
                        Event.AsrPartial("p", g), Event.AsrFinal("语音$step", g), Event.AsrFinal("旧语音", wrongG),
                        Event.AsrFailed("err", g), Event.AsrFailed("旧err", wrongG),
                        Event.AiPartial("a", g), Event.AiCompleted("回答$step", g), Event.AiCompleted("旧答", wrongG),
                        Event.AiFailed("aierr", g),
                        Event.TtsDone(g), Event.TtsDone(wrongG),
                        Event.TtsUnavailable("无包", g),
                    )
                    val ev = pool[random.nextInt(pool.size)]
                    val tr = VoiceDialogStateMachine.reduce(s, ev)
                    s = tr.state
                    (s.micActive && s.ttsActive) shouldBe false
                    (s.awaitingAsrFinal && s.phase != Phase.THINKING) shouldBe false
                    for (cmd in tr.commands) {
                        when (cmd) {
                            is Command.SpeakTts -> {
                                s.micActive shouldBe false
                                s.ttsActive shouldBe true
                            }

                            is Command.SendQuestion -> s.micActive shouldBe false

                            else -> Unit
                        }
                    }
                    if (ev is Event.AsrFinalizeTimeout) {
                        tr.commands.none { it is Command.SendQuestion } shouldBe true
                    }
                }
            }
        }
    })
