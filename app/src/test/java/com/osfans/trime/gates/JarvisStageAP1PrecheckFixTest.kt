/*
 * SPDX-FileCopyrightText: 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.gates

import com.osfans.trime.jarvis.voice.AsrModelVerifyCache
import com.osfans.trime.jarvis.voice.OfflineTtsPolicy
import com.osfans.trime.jarvis.voice.VoiceDialogStateMachine
import com.osfans.trime.jarvis.voice.VoiceDialogStateMachine.Command
import com.osfans.trime.jarvis.voice.VoiceDialogStateMachine.Event
import com.osfans.trime.jarvis.voice.VoiceDialogStateMachine.Phase
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain

class JarvisStageAP1PrecheckFixTest :
    BehaviorSpec({
        given("Gemini 静态预检 4 项疑似 P1 的确定性回归门禁") {
            then("P1-1 TTS setLanguage 先于 setVoice，播放前核验 engine.voice 确为所选离线包，不回退云语音") {
                OfflineTtsPolicy.isSelectedVoiceOfflineAndMatching("zh-offline-v1", "zh-offline-v1", false) shouldBe true
                OfflineTtsPolicy.isSelectedVoiceOfflineAndMatching("zh-offline-v1", "zh-offline-v1", true) shouldBe false
                // Simulates setLanguage having overwritten engine.voice to another voice name:
                OfflineTtsPolicy.isSelectedVoiceOfflineAndMatching("zh-offline-v1", "default-network-v", false) shouldBe false
                OfflineTtsPolicy.isSelectedVoiceOfflineAndMatching("zh-offline-v1", null, null) shouldBe false
                OfflineTtsPolicy.isSameBaseLanguage("zh-CN", "zh") shouldBe true
                OfflineTtsPolicy.isSameBaseLanguage("en-US", "zh-CN") shouldBe false

                val src = readMainSource("java/com/osfans/trime/jarvis/voice/OfflineTtsPlayer.kt")
                src shouldContain "engine.setLanguage(targetLocale)"
                src shouldContain "engine.setVoice(chosenVoice)"
                src shouldContain "isSelectedVoiceOfflineAndMatching"
                (src.indexOf("engine.setLanguage(targetLocale)") < src.indexOf("engine.setVoice(chosenVoice)")) shouldBe true
                (src.indexOf("engine.setVoice(chosenVoice)") < src.indexOf("engine.speak(")) shouldBe true
                (src.indexOf("isSelectedVoiceOfflineAndMatching") < src.indexOf("engine.speak(")) shouldBe true
            }

            then("P1-2 AUDIO_BECOMING_NOISY 广播/状态转换无死锁：广播投递后状态机立即出 SPEAKING 且不开麦，stop 前先清句柄防重入") {
                val s = VoiceDialogStateMachine.State(phase = Phase.SPEAKING, generation = 9L, sessionActive = true, ttsEnabled = true)
                val tr = VoiceDialogStateMachine.reduce(s, Event.NoisyAudioInterrupted)
                tr.state.phase shouldBe Phase.IDLE
                tr.state.ttsActive shouldBe false
                tr.state.micActive shouldBe false
                tr.commands shouldBe listOf(Command.StopTts)
                // Idempotent from non-SPEAKING states
                VoiceDialogStateMachine.reduce(tr.state, Event.NoisyAudioInterrupted).commands shouldBe emptyList()

                val player = readMainSource("java/com/osfans/trime/jarvis/voice/OfflineTtsPlayer.kt")
                player shouldContain "onNoisyAudio"
                player shouldContain "mainHandler.post { handleNoisyAudioOnMain() }"
                // activeUtteranceId cleared before tts?.stop() inside handleNoisyAudioOnMain
                val noisyBody = player.substringAfter("private fun handleNoisyAudioOnMain()").substringBefore("fun speak(")
                (noisyBody.indexOf("activeUtteranceId = null") < noisyBody.indexOf("tts?.stop()")) shouldBe true
                (noisyBody.indexOf("tts?.stop()") < noisyBody.indexOf("onNoisyAudio?.invoke()")) shouldBe true

                val ctrl = readMainSource("java/com/osfans/trime/jarvis/voice/JarvisVoiceDialogController.kt")
                ctrl shouldContain "onNoisyAudio = { dispatch(VoiceDialogStateMachine.Event.NoisyAudioInterrupted) }"
                ctrl shouldContain "if (dispatching)"
                ctrl shouldContain "finally {"
            }

            then("P1-3 StopAsr 后等待最终结果有界（8s）：进入 awaitingAsrFinal，超时取消并释放麦克风，迟到结果不上屏") {
                VoiceDialogStateMachine.ASR_FINALIZE_TIMEOUT_MS shouldBe 8_000L
                var s = VoiceDialogStateMachine.reduce(VoiceDialogStateMachine.State(), Event.MicButtonTapped).state
                val listenGen = s.generation
                val stopTr = VoiceDialogStateMachine.reduce(s, Event.MicButtonTapped)
                s = stopTr.state
                s.phase shouldBe Phase.THINKING
                s.awaitingAsrFinal shouldBe true
                stopTr.commands shouldBe listOf(Command.StopAsr)

                // Non-matching timeout gen ignored
                VoiceDialogStateMachine.reduce(s, Event.AsrFinalizeTimeout(listenGen - 1)).commands shouldBe emptyList()

                val timeoutTr = VoiceDialogStateMachine.reduce(s, Event.AsrFinalizeTimeout(listenGen))
                s = timeoutTr.state
                s.phase shouldBe Phase.IDLE
                s.sessionActive shouldBe false
                s.awaitingAsrFinal shouldBe false
                s.micActive shouldBe false
                timeoutTr.commands shouldContain Command.CancelAsr
                timeoutTr.commands shouldContain Command.ReleaseAsr

                // Late ASR final after timeout must NOT appear or trigger AI network question
                val lateFinal = VoiceDialogStateMachine.reduce(s, Event.AsrFinal("迟到识别文本", listenGen))
                lateFinal.state shouldBe s
                lateFinal.commands shouldBe emptyList()
                lateFinal.state.transcript shouldBe ""

                // Once final arrives normally before timeout, second duplicate late AsrFinal does NOT double-send
                val s2Listening = VoiceDialogStateMachine.reduce(VoiceDialogStateMachine.State(), Event.MicButtonTapped).state
                val gen2 = s2Listening.generation
                val s2Wait = VoiceDialogStateMachine.reduce(s2Listening, Event.MicButtonTapped).state
                val okFinal = VoiceDialogStateMachine.reduce(s2Wait, Event.AsrFinal("正常问题", gen2))
                okFinal.commands.count { it is Command.SendQuestion } shouldBe 1
                okFinal.state.awaitingAsrFinal shouldBe false
                val dupFinal = VoiceDialogStateMachine.reduce(okFinal.state, Event.AsrFinal("重复迟到问题", gen2))
                dupFinal.commands shouldBe emptyList()

                val ctrl = readMainSource("java/com/osfans/trime/jarvis/voice/JarvisVoiceDialogController.kt")
                ctrl shouldContain "mainHandler.postDelayed(asrFinalizeTimeoutRunnable, VoiceDialogStateMachine.ASR_FINALIZE_TIMEOUT_MS)"
                ctrl shouldContain "mainHandler.removeCallbacks(asrFinalizeTimeoutRunnable)"
            }

            then("P1-4 模型哈希校验签名+TTL 缓存策略：签名变化或超期即失效，未标记不命中，invalidate 生效") {
                val cache = AsrModelVerifyCache(ttlMs = 60_000L)
                val sig1 = AsrModelVerifyCache.signatureOf(listOf(Pair(100L, 1000L), Pair(200L, 2000L)))
                val sig1Dup = AsrModelVerifyCache.signatureOf(listOf(Pair(100L, 1000L), Pair(200L, 2000L)))
                val sig2ChangedSize = AsrModelVerifyCache.signatureOf(listOf(Pair(101L, 1000L), Pair(200L, 2000L)))
                sig1 shouldBe sig1Dup
                sig1 shouldNotBe sig2ChangedSize

                cache.isVerifiedFresh("zipformer", sig1, 10_000L) shouldBe false
                cache.markVerified("zipformer", sig1, 10_000L)
                cache.isVerifiedFresh("zipformer", sig1, 69_999L) shouldBe true
                cache.isVerifiedFresh("zipformer", sig1, 70_001L) shouldBe false
                cache.isVerifiedFresh("zipformer", sig2ChangedSize, 20_000L) shouldBe false
                cache.markVerified("zipformer", sig1, 10_000L)
                cache.invalidate("zipformer")
                cache.isVerifiedFresh("zipformer", sig1, 11_000L) shouldBe false
            }

            then("P1-4 源码：inspect 校验只在后台 Thread 执行且缓存 TTL 跳过重复全哈希，新句复用 localEngine 而非每轮 release") {
                val asrSrc = readMainSource("java/com/osfans/trime/jarvis/voice/JarvisVoiceAsrEngine.kt")
                asrSrc shouldContain "Thread({"
                asrSrc shouldContain "AsrModelVerifyCache"
                asrSrc shouldContain "isVerifiedFresh(kind.wire, sig, nowMs)"
                asrSrc shouldContain "verifyHash = !fresh"
                asrSrc shouldContain "if (existing != null && localEngineKind == kind)"
                asrSrc shouldContain "existing.cancel()"
                asrSrc shouldContain "isDaemon = true"
                asrSrc shouldContain "if (gen != activeGen) return@post"

                val localBlock = asrSrc.substringAfter("private fun startLocalInBackground(").substringBefore("private fun startSystem(")
                // Main-thread entry delegates to Thread block; no direct unguarded release of warm localEngine inside Thread block per round
                localBlock shouldNotBe ""
                asrSrc.substringAfter("fun startListening(").substringBefore("private fun cancelActiveCaptureOnly()")
                    .contains("release()") shouldBe false
            }
        }
    })
