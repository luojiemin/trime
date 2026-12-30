/*
 * SPDX-FileCopyrightText: 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.gates

import com.osfans.trime.jarvis.voice.VoiceDialogStateMachine
import com.osfans.trime.jarvis.voice.VoiceDialogStateMachine.Command
import com.osfans.trime.jarvis.voice.VoiceDialogStateMachine.Event
import com.osfans.trime.jarvis.voice.VoiceDialogStateMachine.Phase
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import kotlin.random.Random

class JarvisVoiceStateMachineTest :
    BehaviorSpec({
        given("阶段 A 半双工语音状态机（获取/释放、打断、防回声、不自动开麦）") {
            then("完整对话环 IDLE->LISTENING->THINKING->SPEAKING->IDLE，播报结束绝不自动开麦") {
                var s = VoiceDialogStateMachine.State()
                val t1 = VoiceDialogStateMachine.reduce(s, Event.MicButtonTapped)
                s = t1.state
                s.phase shouldBe Phase.LISTENING
                s.micActive shouldBe true
                s.ttsActive shouldBe false
                t1.commands shouldContain Command.StartAsr

                val gen = s.generation
                s = VoiceDialogStateMachine.reduce(s, Event.AsrPartial("今天天", gen)).state
                s.partialTranscript shouldBe "今天天"
                val t2 = VoiceDialogStateMachine.reduce(s, Event.AsrFinal("今天天气怎么样", gen))
                s = t2.state
                s.phase shouldBe Phase.THINKING
                s.micActive shouldBe false
                t2.commands.first() shouldBe Command.CancelAsr
                t2.commands shouldContain Command.SendQuestion("今天天气怎么样")

                val t3 = VoiceDialogStateMachine.reduce(s, Event.AiCompleted("今天晴朗温暖。", gen))
                s = t3.state
                s.phase shouldBe Phase.SPEAKING
                s.ttsActive shouldBe true
                s.micActive shouldBe false
                t3.commands shouldContain Command.SpeakTts("今天晴朗温暖。")

                val t4 = VoiceDialogStateMachine.reduce(s, Event.TtsDone(gen))
                s = t4.state
                s.phase shouldBe Phase.IDLE
                s.micActive shouldBe false
                s.ttsActive shouldBe false
                t4.commands shouldBe emptyList()

                val nextTap = VoiceDialogStateMachine.reduce(s, Event.MicButtonTapped)
                nextTap.state.phase shouldBe Phase.LISTENING
                nextTap.commands shouldContain Command.StartAsr
            }

            then("播报期间点击说话按钮是按钮打断而非开麦；停止播报与点屏打断也只停 TTS 不开麦") {
                val speaking = VoiceDialogStateMachine.State(
                    phase = Phase.SPEAKING,
                    generation = 5L,
                    sessionActive = true,
                    ttsEnabled = true,
                    answerText = "朗读中",
                )
                for (ev in listOf(Event.MicButtonTapped, Event.StopSpeakingTapped, Event.ScreenTapped)) {
                    val tr = VoiceDialogStateMachine.reduce(speaking, ev)
                    tr.state.phase shouldBe Phase.IDLE
                    tr.state.micActive shouldBe false
                    tr.state.ttsActive shouldBe false
                    tr.commands shouldContain Command.StopTts
                    tr.commands shouldNotContain Command.StartAsr
                }
            }

            then("新提问打断正在播报的 TTS：先 StopTts 再 SendQuestion 且麦克风保持关闭") {
                val speaking = VoiceDialogStateMachine.State(phase = Phase.SPEAKING, generation = 3L, sessionActive = true)
                val tr = VoiceDialogStateMachine.reduce(speaking, Event.NewQuestionSubmitted("换一个问题"))
                tr.state.phase shouldBe Phase.THINKING
                tr.state.micActive shouldBe false
                tr.state.ttsActive shouldBe false
                (tr.commands.indexOf(Command.StopTts) >= 0) shouldBe true
                (tr.commands.indexOf(Command.SendQuestion("换一个问题")) > tr.commands.indexOf(Command.StopTts)) shouldBe true
                tr.state.transcript shouldBe "换一个问题"
            }

            then("从任意阶段取消会话立即进入 IDLE、关闭麦克风与播报、取消网络并释放 ASR") {
                for (phase in Phase.entries) {
                    val s = VoiceDialogStateMachine.State(phase = phase, generation = 7L, sessionActive = true)
                    val tr = VoiceDialogStateMachine.reduce(s, Event.CancelSession)
                    tr.state.phase shouldBe Phase.IDLE
                    tr.state.sessionActive shouldBe false
                    tr.state.micActive shouldBe false
                    tr.state.ttsActive shouldBe false
                    for (cmd in listOf(Command.CancelAsr, Command.StopTts, Command.CancelNetwork, Command.ReleaseAsr)) {
                        tr.commands shouldContain cmd
                    }
                    // Late callbacks after cancel are ignored (stale gen & sessionActive=false).
                    for (lateEv in listOf(Event.AsrFinal("迟到识别", 7L), Event.AiCompleted("迟到回答", 7L), Event.TtsDone(7L))) {
                        val lateTr = VoiceDialogStateMachine.reduce(tr.state, lateEv)
                        lateTr.state shouldBe tr.state
                        lateTr.commands shouldBe emptyList()
                    }
                }
            }

            then("15 秒静默超时只关闭收音不发送空问题，非聆听态或旧代超时忽略") {
                VoiceDialogStateMachine.SILENCE_TIMEOUT_MS shouldBe 15_000L
                val listening = VoiceDialogStateMachine.State(phase = Phase.LISTENING, generation = 4L, sessionActive = true)
                val tr = VoiceDialogStateMachine.reduce(listening, Event.SilenceTimeout(4L))
                tr.state.phase shouldBe Phase.IDLE
                tr.commands shouldContain Command.CancelAsr
                tr.commands.none { it is Command.SendQuestion } shouldBe true
                VoiceDialogStateMachine.reduce(listening, Event.SilenceTimeout(3L)).commands shouldBe emptyList()
            }

            then("关闭播报开关时停止当前朗读且后续回答只显示文字") {
                val speaking = VoiceDialogStateMachine.State(phase = Phase.SPEAKING, generation = 2L, sessionActive = true, ttsEnabled = true)
                val off = VoiceDialogStateMachine.reduce(speaking, Event.TtsToggled(false))
                off.state.ttsEnabled shouldBe false
                off.state.phase shouldBe Phase.IDLE
                off.commands shouldContain Command.StopTts

                val thinkingOff = off.state.copy(phase = Phase.THINKING)
                val done = VoiceDialogStateMachine.reduce(thinkingOff, Event.AiCompleted("纯文字回答", 2L))
                done.state.phase shouldBe Phase.IDLE
                done.state.answerText shouldBe "纯文字回答"
                done.commands shouldBe emptyList()
            }

            then("200 组随机事件序列对抗：麦克风与 TTS 永不同时激活，SpeakTts/StartAsr 不违反半双工不变量") {
                val random = Random(391)
                val eventPool: List<Event> = listOf(
                    Event.MicButtonTapped, Event.StopSpeakingTapped, Event.ScreenTapped,
                    Event.NewQuestionSubmitted("新问"), Event.NewQuestionSubmitted(""),
                    Event.TtsToggled(true), Event.TtsToggled(false), Event.CancelSession, Event.KeyguardOrExit,
                    Event.SilenceTimeout(0L), Event.AsrPartial("片", 0L), Event.AsrFinal("最终结果", 0L), Event.AsrFailed("err", 0L),
                    Event.AiPartial("流式", 0L), Event.AiCompleted("完成回答", 0L), Event.AiFailed("fail", 0L),
                    Event.TtsDone(0L), Event.TtsUnavailable("无离线包", 0L),
                )
                repeat(200) {
                    var s = VoiceDialogStateMachine.State()
                    repeat(60) {
                        val ev = eventPool[random.nextInt(eventPool.size)]
                        val tr = VoiceDialogStateMachine.reduce(s, ev)
                        s = tr.state
                        (s.micActive && s.ttsActive) shouldBe false
                        for (cmd in tr.commands) {
                            when (cmd) {
                                Command.StartAsr -> s.phase shouldBe Phase.LISTENING

                                is Command.SpeakTts -> {
                                    s.micActive shouldBe false
                                    s.phase shouldBe Phase.SPEAKING
                                }

                                else -> Unit
                            }
                        }
                    }
                }
            }
        }
    })
