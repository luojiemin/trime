/*
 * SPDX-FileCopyrightText: 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.gates

import com.osfans.trime.jarvis.voice.OfflineTtsPolicy
import com.osfans.trime.jarvis.voice.VoiceDialogStateMachine
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain

class OfflineTtsGateStageATest :
    BehaviorSpec({
        given("阶段 A 强制离线 TTS 与防云端回退门禁") {
            then("只选 isNetworkConnectionRequired == false 的本地语音包，纯网络语音包时返回 null 拒绝合成") {
                val netOnly = listOf(
                    OfflineTtsPolicy.VoiceCandidate("net-zh", "zh-CN", isNetworkConnectionRequired = true, quality = 999),
                    OfflineTtsPolicy.VoiceCandidate("net-en", "en-US", isNetworkConnectionRequired = true, quality = 999),
                )
                OfflineTtsPolicy.chooseOfflineVoice(netOnly, "zh-CN") shouldBe null
                OfflineTtsPolicy.chooseOfflineVoice(emptyList(), "zh-CN") shouldBe null

                val mixed = listOf(
                    OfflineTtsPolicy.VoiceCandidate("net-zh-hq", "zh-CN", isNetworkConnectionRequired = true, quality = 999),
                    OfflineTtsPolicy.VoiceCandidate("local-zh-low", "zh-CN", isNetworkConnectionRequired = false, quality = 10),
                    OfflineTtsPolicy.VoiceCandidate("local-en", "en-US", isNetworkConnectionRequired = false, quality = 500),
                )
                OfflineTtsPolicy.chooseOfflineVoice(mixed, "zh-CN")?.id shouldBe "local-zh-low"
                OfflineTtsPolicy.chooseOfflineVoice(mixed, "zh")?.id shouldBe "local-zh-low"
                OfflineTtsPolicy.chooseOfflineVoice(mixed, "en-US")?.id shouldBe "local-en"
                OfflineTtsPolicy.isOfflineCandidate(mixed[0]) shouldBe false
                OfflineTtsPolicy.isOfflineCandidate(mixed[1]) shouldBe true
            }

            then("无目标语言离线语音包时返回 null（不拿其他语种乱读或切云），语速与闲置释放窗口符合 60–120s") {
                val onlyEnOffline = listOf(
                    OfflineTtsPolicy.VoiceCandidate("local-en", "en-US", isNetworkConnectionRequired = false),
                )
                OfflineTtsPolicy.chooseOfflineVoice(onlyEnOffline, "zh-CN") shouldBe null
                (OfflineTtsPolicy.IDLE_RELEASE_TIMEOUT_MS in 60_000L..120_000L) shouldBe true
                (VoiceDialogStateMachine.ASR_IDLE_RELEASE_MS in 60_000L..120_000L) shouldBe true

                var r = 1.0f
                r = OfflineTtsPolicy.nextRate(r)
                r shouldBe 1.2f
                r = OfflineTtsPolicy.nextRate(r)
                r shouldBe 0.8f
                r = OfflineTtsPolicy.nextRate(r)
                r shouldBe 1.0f
            }

            then("播报语言跟随回答文本自动识别或用户显式设置") {
                OfflineTtsPolicy.resolveSpeechLocaleTag("今天天气很好，我们一起去散步。", OfflineTtsPolicy.LANG_AUTO) shouldBe "zh-CN"
                OfflineTtsPolicy.resolveSpeechLocaleTag("The weather is nice today.", OfflineTtsPolicy.LANG_AUTO) shouldBe "en-US"
                OfflineTtsPolicy.resolveSpeechLocaleTag("The weather is nice today.", OfflineTtsPolicy.LANG_ZH) shouldBe "zh-CN"
                OfflineTtsPolicy.resolveSpeechLocaleTag("中文句子", OfflineTtsPolicy.LANG_EN) shouldBe "en-US"
            }

            then("TTS 播放器源码懒初始化、离线包显式过滤、禁网络合成 Bundle、闲置 shutdown 与 AUDIO_BECOMING_NOISY 非导出监听") {
                val src = readMainSource("java/com/osfans/trime/jarvis/voice/OfflineTtsPlayer.kt")
                src shouldContain "private var tts: TextToSpeech? = null"
                src shouldContain "isNetworkConnectionRequired == false"
                src shouldContain "OfflineTtsPolicy.chooseOfflineVoice"
                src shouldContain "TextToSpeech.Engine.KEY_FEATURE_NETWORK_SYNTHESIS"
                src shouldContain "\"false\""
                src shouldContain "shutdown()"
                src shouldContain "IDLE_RELEASE_TIMEOUT_MS"
                src shouldContain "AudioManager.ACTION_AUDIO_BECOMING_NOISY"
                src shouldContain "ContextCompat.RECEIVER_NOT_EXPORTED"
                src shouldNotContain "init {"
                (src.indexOf("isNetworkConnectionRequired == false") < src.indexOf("engine.speak(")) shouldBe true
            }

            then("服务关闭/切页 removePanelView 单点释放 Stage A，无 WakeLock 无 KWS 无前台麦克风服务") {
                val sa = readMainSource("java/com/osfans/trime/screenassist/ScreenAssistAccessibilityService.kt")
                sa.substringAfter("private fun removePanelView()").substringBefore("panelView = null") shouldContain "releaseJarvisStageA()"

                val jarvisFiles = java.io.File("src/main/java/com/osfans/trime/jarvis").walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
                for (f in jarvisFiles) {
                    val t = f.readText(Charsets.UTF_8)
                    t shouldNotContain "KeywordSpotter"
                    t shouldNotContain "WakeLock"
                    t shouldNotContain "acquire("
                    t shouldNotContain "WebView"
                    t shouldNotContain "MediaStore.Images"
                    t shouldNotContain "Timber."
                }
                readMainSource("AndroidManifest.xml") shouldNotContain "foregroundServiceType=\"microphone\""
            }

            then("偏好关闭路径 shutdownAssistantViews 也必须调用 setServiceInfo 休眠（防 prefChangeListener 漏清零 eventTypes）") {
                val sa = readMainSource("java/com/osfans/trime/screenassist/ScreenAssistAccessibilityService.kt")
                val shutBody = sa.substringAfter("private fun shutdownAssistantViews(").substringBefore("fun exitScreenAssistantCompletely")
                shutBody shouldContain "applyAccessibilityEventDormancy(true)"
                val listenerBody = sa.substringAfter("private val prefChangeListener =").substringBefore("override fun onServiceConnected()")
                listenerBody shouldContain "shutdownAssistantViews"
                val dormBody = sa.substringAfter("private fun applyAccessibilityEventDormancy(").substringBefore("private fun updateBubbleVisibility()")
                dormBody shouldContain "info.eventTypes = 0"
                dormBody shouldContain "info.flags = 0"
            }

            then("FileAiHistoryRepository 落盘语音文字标签 UTF-8 可读且不存音频") {
                val dir = gateTempDir("voice-file-persist")
                try {
                    val repo = com.osfans.trime.ime.ai.session.FileAiHistoryRepository(java.io.File(dir, "ai_history"))
                    repo.upsert(
                        com.osfans.trime.ime.ai.session.AiChatSession(
                            sessionId = "vtest-1",
                            mode = "screen_text",
                            title = "[语音对话] 春天是什么季节",
                            createdAtMs = System.currentTimeMillis(),
                            updatedAtMs = System.currentTimeMillis(),
                            provider = "kimi",
                            model = "k3.2-flash",
                            messages = listOf(
                                com.osfans.trime.ime.ai.provider.AiChatMessage(role = "user", content = "[语音对话] 春天是什么季节"),
                                com.osfans.trime.ime.ai.provider.AiChatMessage(role = "assistant", content = "春天是万物复苏的季节。"),
                            ),
                        ),
                    ) shouldNotBe null
                    val raw = java.io.File(dir, "ai_history/ai_chat_history.json").readText(Charsets.UTF_8)
                    raw shouldContain "语音对话"
                    raw shouldNotContain "data:image"
                } finally {
                    dir.deleteRecursively()
                }
            }
        }
    })
