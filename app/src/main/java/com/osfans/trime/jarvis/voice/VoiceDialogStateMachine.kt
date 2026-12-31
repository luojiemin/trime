/*
 * SPDX-FileCopyrightText: 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.jarvis.voice

/** Pure half-duplex voice dialog reducer: IDLE -> LISTENING -> THINKING -> SPEAKING -> IDLE. */
object VoiceDialogStateMachine {
    const val SILENCE_TIMEOUT_MS = 15_000L
    const val ASR_FINALIZE_TIMEOUT_MS = 8_000L
    const val ASR_IDLE_RELEASE_MS = 90_000L
    const val MAX_TTS_SPOKEN_CHARS = 600
    const val MAX_TRANSCRIPT_CHARS = 4_000

    enum class Phase { IDLE, LISTENING, THINKING, SPEAKING }

    data class State(
        val phase: Phase = Phase.IDLE,
        val generation: Long = 0L,
        val sessionActive: Boolean = false,
        val ttsEnabled: Boolean = true,
        val awaitingAsrFinal: Boolean = false,
        val partialTranscript: String = "",
        val transcript: String = "",
        val answerText: String = "",
        val statusNote: String = "点击开始说话",
    ) {
        init {
            require(!(micActive && ttsActive)) { "half-duplex violation: mic and TTS cannot both be active" }
            require(!awaitingAsrFinal || phase == Phase.THINKING) { "awaitingAsrFinal only valid during THINKING" }
        }

        val micActive: Boolean get() = phase == Phase.LISTENING
        val ttsActive: Boolean get() = phase == Phase.SPEAKING
    }

    sealed interface Event {
        data object MicButtonTapped : Event

        data object StopSpeakingTapped : Event

        data object ScreenTapped : Event

        data class NewQuestionSubmitted(val text: String) : Event

        data class TtsToggled(val enabled: Boolean) : Event

        data object CancelSession : Event

        data object KeyguardOrExit : Event

        data object NoisyAudioInterrupted : Event

        data class SilenceTimeout(val gen: Long) : Event

        data class AsrFinalizeTimeout(val gen: Long) : Event

        data class AsrPartial(val text: String, val gen: Long) : Event

        data class AsrFinal(val text: String, val gen: Long) : Event

        data class AsrFailed(val reason: String, val gen: Long) : Event

        data class AiPartial(val text: String, val gen: Long) : Event

        data class AiCompleted(val text: String, val gen: Long) : Event

        data class AiFailed(val reason: String, val gen: Long) : Event

        data class TtsDone(val gen: Long) : Event

        data class TtsUnavailable(val reason: String, val gen: Long) : Event
    }

    sealed interface Command {
        data object StartAsr : Command

        data object StopAsr : Command

        data object CancelAsr : Command

        data object StopTts : Command

        data class SpeakTts(val text: String) : Command

        data class SendQuestion(val text: String) : Command

        data object CancelNetwork : Command

        data object ReleaseAsr : Command
    }

    data class Transition(val state: State, val commands: List<Command> = emptyList())

    fun reduce(s: State, e: Event): Transition = when (e) {
        Event.MicButtonTapped -> when (s.phase) {
            Phase.IDLE -> Transition(
                s.copy(
                    phase = Phase.LISTENING,
                    sessionActive = true,
                    generation = s.generation + 1,
                    awaitingAsrFinal = false,
                    partialTranscript = "",
                    transcript = "",
                    statusNote = "正在聆听，再次点击可结束收音…",
                ),
                listOf(Command.StartAsr),
            )

            Phase.LISTENING -> Transition(
                s.copy(phase = Phase.THINKING, awaitingAsrFinal = true, statusNote = "语音结束，正在获取最终识别…"),
                listOf(Command.StopAsr),
            )

            Phase.SPEAKING -> Transition(
                // Interrupt TTS only: never reopen mic on the same tap.
                s.copy(phase = Phase.IDLE, awaitingAsrFinal = false, statusNote = "已停止播报，再次点击「开始说话」继续"),
                listOf(Command.StopTts),
            )

            Phase.THINKING -> Transition(
                s.copy(
                    phase = Phase.LISTENING,
                    generation = s.generation + 1,
                    awaitingAsrFinal = false,
                    partialTranscript = "",
                    statusNote = "已打断当前思考，重新聆听…",
                ),
                listOf(Command.CancelNetwork, Command.CancelAsr, Command.StartAsr),
            )
        }

        Event.StopSpeakingTapped -> if (s.phase == Phase.SPEAKING) {
            Transition(s.copy(phase = Phase.IDLE, awaitingAsrFinal = false, statusNote = "已停止播报"), listOf(Command.StopTts))
        } else {
            Transition(s)
        }

        Event.NoisyAudioInterrupted -> if (s.phase == Phase.SPEAKING) {
            Transition(
                s.copy(phase = Phase.IDLE, awaitingAsrFinal = false, statusNote = "音频输出变化（如拔耳机），已停止播报且未开麦"),
                listOf(Command.StopTts),
            )
        } else {
            Transition(s)
        }

        Event.ScreenTapped -> when (s.phase) {
            Phase.SPEAKING -> Transition(s.copy(phase = Phase.IDLE, awaitingAsrFinal = false, statusNote = "点屏已打断播报"), listOf(Command.StopTts))

            Phase.LISTENING -> Transition(
                s.copy(phase = Phase.IDLE, awaitingAsrFinal = false, statusNote = "点屏已停止本次收音（未发送）"),
                listOf(Command.CancelAsr),
            )

            else -> Transition(s)
        }

        is Event.NewQuestionSubmitted -> {
            val q = e.text.trim().take(MAX_TRANSCRIPT_CHARS)
            if (q.isEmpty()) {
                Transition(s)
            } else {
                Transition(
                    s.copy(
                        phase = Phase.THINKING,
                        sessionActive = true,
                        generation = s.generation + 1,
                        awaitingAsrFinal = false,
                        partialTranscript = "",
                        transcript = q,
                        answerText = "",
                        statusNote = "已提交新问题，正在思考…",
                    ),
                    listOf(Command.CancelAsr, Command.StopTts, Command.CancelNetwork, Command.SendQuestion(q)),
                )
            }
        }

        is Event.TtsToggled -> {
            if (!e.enabled && s.phase == Phase.SPEAKING) {
                Transition(s.copy(ttsEnabled = false, phase = Phase.IDLE, awaitingAsrFinal = false, statusNote = "已关闭播报并停止朗读"), listOf(Command.StopTts))
            } else {
                Transition(s.copy(ttsEnabled = e.enabled))
            }
        }

        Event.CancelSession -> Transition(
            s.copy(
                phase = Phase.IDLE,
                sessionActive = false,
                generation = s.generation + 1,
                awaitingAsrFinal = false,
                partialTranscript = "",
                transcript = "",
                answerText = "",
                statusNote = "语音会话已取消并释放",
            ),
            listOf(Command.CancelAsr, Command.StopTts, Command.CancelNetwork, Command.ReleaseAsr),
        )

        Event.KeyguardOrExit -> Transition(
            s.copy(
                phase = Phase.IDLE,
                sessionActive = false,
                generation = s.generation + 1,
                awaitingAsrFinal = false,
                partialTranscript = "",
                transcript = "",
                answerText = "",
                statusNote = "已退出语音会话",
            ),
            listOf(Command.CancelAsr, Command.StopTts, Command.CancelNetwork, Command.ReleaseAsr),
        )

        is Event.SilenceTimeout -> if (s.phase == Phase.LISTENING && e.gen == s.generation) {
            Transition(s.copy(phase = Phase.IDLE, awaitingAsrFinal = false, statusNote = "15 秒未检测到语音，已自动停止收音"), listOf(Command.CancelAsr))
        } else {
            Transition(s)
        }

        is Event.AsrFinalizeTimeout -> if (s.phase == Phase.THINKING && s.awaitingAsrFinal && e.gen == s.generation) {
            Transition(
                s.copy(
                    phase = Phase.IDLE,
                    sessionActive = false,
                    generation = s.generation + 1,
                    awaitingAsrFinal = false,
                    partialTranscript = "",
                    transcript = "",
                    statusNote = "语音识别收尾超时，已取消并释放麦克风",
                ),
                listOf(Command.CancelAsr, Command.ReleaseAsr),
            )
        } else {
            Transition(s)
        }

        is Event.AsrPartial -> if (s.phase == Phase.LISTENING && e.gen == s.generation) {
            Transition(s.copy(partialTranscript = e.text.take(500), statusNote = "正在聆听…"))
        } else {
            Transition(s)
        }

        is Event.AsrFinal -> if ((s.phase == Phase.LISTENING || (s.phase == Phase.THINKING && s.awaitingAsrFinal)) && e.gen == s.generation) {
            val text = e.text.trim().take(MAX_TRANSCRIPT_CHARS)
            if (text.isEmpty()) {
                Transition(
                    s.copy(phase = Phase.IDLE, awaitingAsrFinal = false, partialTranscript = "", statusNote = "未识别到清晰语音，未发送网络请求"),
                    listOf(Command.CancelAsr),
                )
            } else {
                Transition(
                    s.copy(
                        phase = Phase.THINKING,
                        awaitingAsrFinal = false,
                        partialTranscript = "",
                        transcript = text,
                        answerText = "",
                        statusNote = "识别完成，正在思考…",
                    ),
                    listOf(Command.CancelAsr, Command.SendQuestion(text)),
                )
            }
        } else {
            Transition(s)
        }

        is Event.AsrFailed -> if ((s.phase == Phase.LISTENING || (s.phase == Phase.THINKING && s.awaitingAsrFinal)) && e.gen == s.generation) {
            Transition(
                s.copy(phase = Phase.IDLE, awaitingAsrFinal = false, partialTranscript = "", statusNote = "语音识别未成功：${e.reason.take(60)}"),
                listOf(Command.CancelAsr),
            )
        } else {
            Transition(s)
        }

        is Event.AiPartial -> if (s.phase == Phase.THINKING && !s.awaitingAsrFinal && e.gen == s.generation) {
            Transition(s.copy(answerText = e.text.take(MAX_TRANSCRIPT_CHARS)))
        } else {
            Transition(s)
        }

        is Event.AiCompleted -> if (s.phase == Phase.THINKING && !s.awaitingAsrFinal && e.gen == s.generation) {
            val answer = e.text.trim()
            if (s.ttsEnabled && answer.isNotBlank()) {
                Transition(
                    s.copy(
                        phase = Phase.SPEAKING,
                        awaitingAsrFinal = false,
                        answerText = answer,
                        statusNote = "正在本地离线播报（麦克风已关闭，点屏或按钮可打断）",
                    ),
                    listOf(Command.SpeakTts(answer.take(MAX_TTS_SPOKEN_CHARS))),
                )
            } else {
                Transition(s.copy(phase = Phase.IDLE, awaitingAsrFinal = false, answerText = answer, statusNote = "文字回答已就绪（未开启播报）"))
            }
        } else {
            Transition(s)
        }

        is Event.AiFailed -> if (s.phase == Phase.THINKING && !s.awaitingAsrFinal && e.gen == s.generation) {
            Transition(
                s.copy(phase = Phase.IDLE, awaitingAsrFinal = false, statusNote = "回答未完成：${e.reason.take(80)}"),
                listOf(Command.StopAsr),
            )
        } else {
            Transition(s)
        }

        is Event.TtsDone -> if (s.phase == Phase.SPEAKING && e.gen == s.generation) {
            // Strict half-duplex: after TTS finishes we return to IDLE and NEVER auto-open mic.
            Transition(s.copy(phase = Phase.IDLE, statusNote = "播报完成；点「开始说话」继续下一轮"))
        } else {
            Transition(s)
        }

        is Event.TtsUnavailable -> if (s.phase == Phase.SPEAKING && e.gen == s.generation) {
            Transition(s.copy(phase = Phase.IDLE, statusNote = e.reason.take(80)))
        } else {
            Transition(s)
        }
    }
}
