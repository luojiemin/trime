/*
 * SPDX-FileCopyrightText: 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.jarvis.voice

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import com.osfans.trime.BuildConfig
import com.osfans.trime.data.prefs.AppPrefs
import com.osfans.trime.ime.ai.provider.AiProviderId
import com.osfans.trime.ime.ai.provider.ProviderEndpointResolver
import com.osfans.trime.ime.ai.session.AiAnswerLength
import com.osfans.trime.ime.ai.session.AiChatSession
import com.osfans.trime.ime.ai.session.AiHistorySanitizer
import com.osfans.trime.ime.ai.session.AiSessionResult
import com.osfans.trime.ime.ai.session.AiSessionRunner
import com.osfans.trime.ime.ai.session.AiSessionSource
import com.osfans.trime.ime.ai.session.AiTurnKind
import com.osfans.trime.ime.ai.session.RunTurnParams
import com.osfans.trime.ime.ai.session.RunnerEndpoint
import com.osfans.trime.screenassist.ScreenSafetyGate
import com.osfans.trime.ui.voice.VoicePermissionActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Half-duplex voice dialog UI controller: ASR -> unified AiSessionRunner -> text stream + offline TTS. */
class JarvisVoiceDialogController(
    private val context: Context,
    private val callbacks: Callbacks,
) {
    interface Callbacks {
        fun sessionScope(): CoroutineScope

        fun runner(): AiSessionRunner

        fun currentVoiceSession(): AiChatSession?

        fun onSessionUpdated(session: AiChatSession?)

        fun checkVoiceGate(): ScreenSafetyGate.Decision

        fun showAnswerText(text: String, isPartial: Boolean)

        fun onVoiceDebugEvent(state: String, reason: String, extraChars: Int)
    }

    companion object {
        const val VOICE_SYSTEM_PROMPT =
            "你是手机语音对话助手。用户输入来自语音转写，按自然口语理解；回答简洁清楚、控制在 3–5 句以内，适合直接朗读，" +
                "不要输出大段表格或复杂 Markdown，除非用户明确要求。"
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val asr = JarvisVoiceAsrEngine(context)
    private val tts = OfflineTtsPlayer(context).apply {
        onNoisyAudio = { dispatch(VoiceDialogStateMachine.Event.NoisyAudioInterrupted) }
    }

    private var state: VoiceDialogStateMachine.State = VoiceDialogStateMachine.State(ttsEnabled = true)
    private var langSetting: String = OfflineTtsPolicy.LANG_AUTO
    private var speechRate: Float = 1.0f
    private var aiJob: Job? = null
    private var voiceSessionId: String? = null
    private var released = false

    private var rootBox: LinearLayout? = null
    private var statusView: TextView? = null
    private var transcriptView: TextView? = null
    private var micBtn: TextView? = null
    private var ttsToggleChip: TextView? = null
    private var rateChip: TextView? = null
    private var langChip: TextView? = null
    private val buttonRefs = linkedMapOf<String, View>()

    private val silenceRunnable = Runnable {
        if (state.phase == VoiceDialogStateMachine.Phase.LISTENING) {
            dispatch(VoiceDialogStateMachine.Event.SilenceTimeout(state.generation))
        }
    }

    private var dispatching = false

    private val asrFinalizeTimeoutRunnable = Runnable {
        if (!released && state.awaitingAsrFinal) {
            dispatch(VoiceDialogStateMachine.Event.AsrFinalizeTimeout(state.generation))
        }
    }

    private val asrIdleReleaseRunnable = Runnable {
        if (state.phase != VoiceDialogStateMachine.Phase.LISTENING && !released) {
            asr.release()
        }
    }

    fun buildPanelView(ctx: Context): View {
        releaseViewsOnly()
        val dp = { v: Int -> (v * ctx.resources.displayMetrics.density).toInt() }
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(8), dp(7), dp(8), dp(7))
            background = GradientDrawable().apply {
                setColor(Color.rgb(32, 36, 48))
                cornerRadius = dp(10).toFloat()
            }
            contentDescription = "jarvis_voice_panel"
        }

        fun chip(key: String, label: String, primary: Boolean = false, onClick: () -> Unit): TextView = TextView(ctx).apply {
            text = label
            contentDescription = "jarvis_$key"
            textSize = 11f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            filterTouchesWhenObscured = true
            setPadding(dp(8), dp(5), dp(8), dp(5))
            background = GradientDrawable().apply {
                setColor(if (primary) Color.rgb(76, 94, 255) else Color.rgb(52, 58, 76))
                cornerRadius = dp(7).toFloat()
            }
            setOnClickListener { onClick() }
        }

        val row1 = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val mb = chip("voice_mic", "开始说话", true) { onMicButtonTapped() }
        micBtn = mb
        buttonRefs["jv_mic"] = mb
        row1.addView(mb, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(6) })
        val sttBtn = chip("voice_stop_tts", "停止播报") { dispatch(VoiceDialogStateMachine.Event.StopSpeakingTapped) }
        buttonRefs["jv_stop_tts"] = sttBtn
        row1.addView(sttBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(6) })
        val cancelBtn = chip("voice_cancel", "取消会话") { cancelSession() }
        buttonRefs["jv_cancel"] = cancelBtn
        row1.addView(cancelBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        box.addView(row1)

        val row2 = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val tt = chip("voice_tts_toggle", "播报:开") {
            val next = !state.ttsEnabled
            dispatch(VoiceDialogStateMachine.Event.TtsToggled(next))
        }
        ttsToggleChip = tt
        buttonRefs["jv_toggle_tts"] = tt
        row2.addView(tt, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(6) })
        val rc = chip("voice_rate", "1.0x") {
            speechRate = OfflineTtsPolicy.nextRate(speechRate)
            render()
        }
        rateChip = rc
        row2.addView(rc, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(6) })
        val lc = chip("voice_lang", OfflineTtsPolicy.langLabel(langSetting)) {
            langSetting = OfflineTtsPolicy.nextLangSetting(langSetting)
            render()
        }
        langChip = lc
        row2.addView(lc, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        box.addView(row2, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(5) })

        val surfaceTapListener = View.OnTouchListener { _, ev ->
            if (ev.actionMasked == MotionEvent.ACTION_DOWN) onPanelSurfaceTapped()
            false
        }
        box.setOnTouchListener(surfaceTapListener)

        val st = TextView(ctx).apply {
            textSize = 11f
            setTextColor(Color.rgb(176, 196, 255))
            maxLines = 2
            setOnTouchListener(surfaceTapListener)
        }
        statusView = st
        box.addView(st, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(5) })

        val trView = TextView(ctx).apply {
            textSize = 12f
            setTextColor(Color.rgb(232, 236, 248))
            maxLines = 3
        }
        trView.setOnTouchListener(surfaceTapListener)
        transcriptView = trView
        box.addView(trView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(2) })

        rootBox = box
        render()
        return box
    }

    fun showSection(visible: Boolean) {
        rootBox?.visibility = if (visible) View.VISIBLE else View.GONE
        if (!visible && !released) releaseSession()
    }

    fun onMicButtonTapped() {
        if (released) return
        if (state.phase == VoiceDialogStateMachine.Phase.IDLE) {
            val gate = callbacks.checkVoiceGate()
            if (!gate.allowed) {
                statusView?.text = "语音对话被隐私闸拦截（${gate.code}），未开麦未联网"
                callbacks.onVoiceDebugEvent("voice_blocked", gate.code, 0)
                return
            }
        }
        dispatch(VoiceDialogStateMachine.Event.MicButtonTapped)
    }

    fun cancelSession() {
        if (released) return
        dispatch(VoiceDialogStateMachine.Event.CancelSession)
        voiceSessionId = null
    }

    private fun dispatch(event: VoiceDialogStateMachine.Event) {
        if (released) return
        if (dispatching) {
            // Queue reentrant dispatches onto the main handler instead of recursing mid-state-transition.
            mainHandler.post { if (!released) dispatch(event) }
            return
        }
        dispatching = true
        try {
            when (event) {
                is VoiceDialogStateMachine.Event.AsrFailed ->
                    callbacks.onVoiceDebugEvent("voice_asr_error", event.reason.take(30), 0)

                is VoiceDialogStateMachine.Event.AsrFinalizeTimeout ->
                    callbacks.onVoiceDebugEvent("voice_asr_finalize_timeout", "cancel_and_release_mic", 0)

                is VoiceDialogStateMachine.Event.NoisyAudioInterrupted ->
                    callbacks.onVoiceDebugEvent("voice_noisy_stopped", "stop_tts_keep_mic_off", 0)

                else -> Unit
            }
            val tr = VoiceDialogStateMachine.reduce(state, event)
            state = tr.state

            mainHandler.removeCallbacks(silenceRunnable)
            if (state.phase == VoiceDialogStateMachine.Phase.LISTENING) {
                mainHandler.postDelayed(silenceRunnable, VoiceDialogStateMachine.SILENCE_TIMEOUT_MS)
            }
            mainHandler.removeCallbacks(asrFinalizeTimeoutRunnable)
            if (state.awaitingAsrFinal) {
                mainHandler.postDelayed(asrFinalizeTimeoutRunnable, VoiceDialogStateMachine.ASR_FINALIZE_TIMEOUT_MS)
            }
            mainHandler.removeCallbacks(asrIdleReleaseRunnable)
            if (state.phase == VoiceDialogStateMachine.Phase.IDLE && state.sessionActive) {
                mainHandler.postDelayed(asrIdleReleaseRunnable, VoiceDialogStateMachine.ASR_IDLE_RELEASE_MS)
            }

            for (cmd in tr.commands) executeCommand(cmd, tr.state)
            render()
        } finally {
            dispatching = false
        }
    }

    private fun executeCommand(cmd: VoiceDialogStateMachine.Command, snapshot: VoiceDialogStateMachine.State) {
        when (cmd) {
            VoiceDialogStateMachine.Command.StartAsr -> {
                val gate = callbacks.checkVoiceGate()
                if (!gate.allowed) {
                    statusView?.text = "隐私闸拦截，未开启麦克风"
                    dispatch(VoiceDialogStateMachine.Event.AsrFailed("当前敏感环境已拦截（${gate.code}）", snapshot.generation))
                    return
                }
                if (!asr.hasRecordAudioPermission()) {
                    requestRecordPermissionOnly()
                    dispatch(VoiceDialogStateMachine.Event.AsrFailed("需先授予麦克风权限，授权后请再次点击说话", snapshot.generation))
                    return
                }
                val langTag = if (langSetting == OfflineTtsPolicy.LANG_AUTO) "zh-CN" else langSetting
                asr.startListening(
                    snapshot.generation,
                    langTag,
                    object : JarvisVoiceAsrEngine.Callback {
                        override fun onReady(gen: Long) {
                            callbacks.onVoiceDebugEvent("voice_mic_ready", "mic_started", 0)
                        }

                        override fun onPartial(gen: Long, text: String) {
                            dispatch(VoiceDialogStateMachine.Event.AsrPartial(text, gen))
                        }

                        override fun onFinal(gen: Long, text: String) {
                            callbacks.onVoiceDebugEvent("voice_asr_final", "ok", text.length)
                            dispatch(VoiceDialogStateMachine.Event.AsrFinal(text, gen))
                        }

                        override fun onError(gen: Long, reason: String) {
                            dispatch(VoiceDialogStateMachine.Event.AsrFailed(reason, gen))
                        }
                    },
                )
            }

            VoiceDialogStateMachine.Command.StopAsr -> asr.stopListening()

            VoiceDialogStateMachine.Command.CancelAsr -> asr.cancelListening()

            VoiceDialogStateMachine.Command.StopTts -> tts.stopSpeaking()

            is VoiceDialogStateMachine.Command.SpeakTts -> {
                // Hard half-duplex guard: ensure ASR/mic fully stopped before TTS playback.
                asr.cancelListening()
                callbacks.onVoiceDebugEvent("voice_tts_start", "offline", cmd.text.length)
                val gen = snapshot.generation
                tts.speak(
                    text = cmd.text,
                    localeTag = OfflineTtsPolicy.resolveSpeechLocaleTag(cmd.text, langSetting),
                    speechRate = speechRate,
                    callback = object : OfflineTtsPlayer.Callback {
                        override fun onDone() {
                            callbacks.onVoiceDebugEvent("voice_tts_done", "ok", 0)
                            dispatch(VoiceDialogStateMachine.Event.TtsDone(gen))
                        }

                        override fun onUnavailable(reason: String) {
                            callbacks.onVoiceDebugEvent("voice_tts_unavailable", reason.take(20), 0)
                            dispatch(VoiceDialogStateMachine.Event.TtsUnavailable(reason, gen))
                        }
                    },
                )
            }

            is VoiceDialogStateMachine.Command.SendQuestion -> runVoiceQuestion(cmd.text, snapshot.generation)

            VoiceDialogStateMachine.Command.CancelNetwork -> {
                aiJob?.cancel()
                aiJob = null
            }

            VoiceDialogStateMachine.Command.ReleaseAsr -> asr.release()
        }
    }

    private fun runVoiceQuestion(text: String, gen: Long) {
        aiJob?.cancel()
        val gate = callbacks.checkVoiceGate()
        if (!gate.allowed) {
            callbacks.onVoiceDebugEvent("voice_ai_blocked", gate.code, 0)
            dispatch(VoiceDialogStateMachine.Event.AiFailed("安全闸拦截（${gate.code}），未发送未入库", gen))
            return
        }
        val prefs = AppPrefs.defaultInstance()
        val providerId = AiProviderId.fromWire(prefs.kimi.chatProvider.getValue())
        val ep = ProviderEndpointResolver.resolve(context, providerId, vision = false)
        if (ep.apiKey.isNullOrBlank()) {
            dispatch(VoiceDialogStateMachine.Event.AiFailed("未配置 ${providerId.displayName} API Key（可仅用本地识别文本）", gen))
            return
        }
        val sid = voiceSessionId ?: ("jarvis-voice-" + java.util.UUID.randomUUID().toString()).also { voiceSessionId = it }
        val existing = callbacks.currentVoiceSession()?.takeIf { it.sessionId == sid }
        callbacks.showAnswerText("", true)
        aiJob = callbacks.sessionScope().launch {
            val result = callbacks.runner().runTurn(
                RunTurnParams(
                    sessionId = sid,
                    source = AiSessionSource.SCREEN_TEXT,
                    existingSession = existing,
                    userText = text,
                    storeUserText = AiHistorySanitizer.sanitizeText("[语音对话] $text", 2_000),
                    kind = if (existing != null) AiTurnKind.FOLLOW_UP else AiTurnKind.NEW_TOPIC,
                    provider = providerId,
                    endpoint = RunnerEndpoint(ep.baseUrl, ep.apiKey, ep.model),
                    baseSystemPrompt = VOICE_SYSTEM_PROMPT,
                    length = AiAnswerLength.BRIEF,
                    deepMode = false,
                    image = null,
                    allowNetwork = true,
                    allowPersist = true,
                    isStale = { released || state.generation != gen },
                    onPartial = { partial ->
                        callbacks.showAnswerText(partial, true)
                        dispatch(VoiceDialogStateMachine.Event.AiPartial(partial, gen))
                    },
                ),
            )
            when (result) {
                is AiSessionResult.Ok -> {
                    callbacks.onSessionUpdated(result.session)
                    callbacks.showAnswerText(result.answerText, false)
                    callbacks.onVoiceDebugEvent("voice_ai_done", "${result.finishReason ?: "ok"};persisted=${result.persisted}", result.answerText.length)
                    dispatch(VoiceDialogStateMachine.Event.AiCompleted(result.answerText, gen))
                }

                is AiSessionResult.Failed -> {
                    callbacks.showAnswerText(result.message, false)
                    dispatch(VoiceDialogStateMachine.Event.AiFailed(result.errorType, gen))
                }

                is AiSessionResult.Blocked -> {
                    callbacks.showAnswerText(result.message, false)
                    dispatch(VoiceDialogStateMachine.Event.AiFailed(result.code, gen))
                }

                is AiSessionResult.Stale -> Unit
            }
        }
    }

    private fun requestRecordPermissionOnly() {
        try {
            VoicePermissionActivity.pendingCallback = { granted ->
                mainHandler.post {
                    if (!released) {
                        statusView?.text = if (granted) "麦克风权限已授予，请再次点击「开始说话」" else "未授予麦克风权限，无法语音收音"
                    }
                }
            }
            context.startActivity(Intent(context, VoicePermissionActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (t: Throwable) {
            VoicePermissionActivity.pendingCallback = null
            statusView?.text = "无法打开权限申请页：${t.javaClass.simpleName}"
        }
    }

    private fun releaseSession() {
        aiJob?.cancel()
        aiJob = null
        mainHandler.removeCallbacks(silenceRunnable)
        mainHandler.removeCallbacks(asrIdleReleaseRunnable)
        mainHandler.removeCallbacks(asrFinalizeTimeoutRunnable)
        asr.release()
        tts.stopSpeaking()
        if (state.sessionActive || state.phase != VoiceDialogStateMachine.Phase.IDLE) {
            state = VoiceDialogStateMachine.reduce(state, VoiceDialogStateMachine.Event.CancelSession).state
        }
        voiceSessionId = null
        render()
    }

    fun releaseIdleAsrOnMemoryTrim() {
        if (!released && state.phase == VoiceDialogStateMachine.Phase.IDLE && !state.micActive) {
            mainHandler.removeCallbacks(asrIdleReleaseRunnable)
            asr.release()
        }
    }

    fun releaseAll() {
        released = true
        releaseSession()
        asr.release()
        tts.shutdown()
        releaseViewsOnly()
    }

    private fun releaseViewsOnly() {
        rootBox?.let { v -> (v.parent as? ViewGroup)?.let { runCatching { it.removeView(v) } } }
        rootBox = null
        statusView = null
        transcriptView = null
        micBtn = null
        ttsToggleChip = null
        rateChip = null
        langChip = null
        buttonRefs.clear()
    }

    private fun render() {
        val s = state
        micBtn?.text = when (s.phase) {
            VoiceDialogStateMachine.Phase.LISTENING -> "停止收音"
            VoiceDialogStateMachine.Phase.SPEAKING -> "打断并待机"
            VoiceDialogStateMachine.Phase.THINKING -> "打断重说"
            VoiceDialogStateMachine.Phase.IDLE -> "开始说话"
        }
        ttsToggleChip?.text = if (s.ttsEnabled) "播报:开" else "播报:关"
        rateChip?.text = OfflineTtsPolicy.rateLabel(speechRate)
        langChip?.text = OfflineTtsPolicy.langLabel(langSetting)
        statusView?.text = s.statusNote
        transcriptView?.text = when {
            s.partialTranscript.isNotBlank() -> "识别中：${s.partialTranscript}"
            s.transcript.isNotBlank() -> "你：${s.transcript}"
            else -> "按住说话由工具栏语音键承担；此处点一次开始/停止说话，播报不自动开麦"
        }
    }

    fun debugButtons(): Map<String, View> = buttonRefs.toMap()

    fun debugIsSectionVisible(): Boolean = rootBox?.visibility == View.VISIBLE

    fun debugPhaseName(): String = state.phase.name

    fun debugMicActive(): Boolean = state.micActive

    fun debugTtsActive(): Boolean = state.ttsActive

    fun debugSessionActive(): Boolean = state.sessionActive

    fun debugStatusNote(): String = state.statusNote

    fun onPanelSurfaceTapped() {
        if (released) return
        if (state.phase == VoiceDialogStateMachine.Phase.SPEAKING || state.phase == VoiceDialogStateMachine.Phase.LISTENING) {
            dispatch(VoiceDialogStateMachine.Event.ScreenTapped)
        }
    }

    fun debugAwaitingAsrFinal(): Boolean = state.awaitingAsrFinal

    fun debugSimulateHungFinalizeForTest() {
        if (!BuildConfig.DEBUG || released) return
        asr.debugSuppressNextFinalOnceForTest()
        if (state.phase == VoiceDialogStateMachine.Phase.LISTENING) {
            dispatch(VoiceDialogStateMachine.Event.MicButtonTapped)
        }
    }

    fun debugTriggerNoisyForTest() {
        if (!BuildConfig.DEBUG) return
        tts.debugTriggerNoisyHandlerForTest()
    }

    fun debugInjectSyntheticTranscript(text: String) {
        if (!BuildConfig.DEBUG || released || text.isBlank()) return
        mainHandler.post {
            if (released) return@post
            if (state.phase == VoiceDialogStateMachine.Phase.IDLE) {
                state = state.copy(phase = VoiceDialogStateMachine.Phase.LISTENING, sessionActive = true, generation = state.generation + 1)
            }
            callbacks.onVoiceDebugEvent("voice_synthetic_inject", "debug_only_not_human_voice", text.length)
            dispatch(VoiceDialogStateMachine.Event.AsrFinal(text, state.generation))
        }
    }
}
