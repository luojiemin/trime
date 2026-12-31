/*
 * SPDX-FileCopyrightText: 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.jarvis.voice

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import androidx.core.content.ContextCompat
import com.osfans.trime.BuildConfig
import java.util.Locale

/**
 * Lazy system TTS player restricted to offline voices (isNetworkConnectionRequired == false).
 * setLanguage first, setVoice after, and verifies engine.voice identity before speaking.
 */
class OfflineTtsPlayer(context: Context) {
    interface Callback {
        fun onDone()

        fun onUnavailable(reason: String)
    }

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var initializing = false
    private var pendingSpeak: (() -> Unit)? = null
    private var activeUtteranceId: String? = null
    private var activeCallback: Callback? = null
    private var noisyRegistered = false

    @Volatile
    var onNoisyAudio: (() -> Unit)? = null

    private val idleShutdownRunnable = Runnable {
        if (activeUtteranceId == null) shutdownInternal()
    }

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                mainHandler.post { handleNoisyAudioOnMain() }
            }
        }
    }

    private fun handleNoisyAudioOnMain() {
        mainHandler.removeCallbacks(idleShutdownRunnable)
        activeUtteranceId = null
        pendingSpeak = null
        activeCallback = null
        runCatching { tts?.stop() }
        if (tts != null) scheduleIdleShutdown()
        onNoisyAudio?.invoke()
    }

    fun speak(text: String, localeTag: String, speechRate: Float, callback: Callback) {
        val runnable = Runnable { speakOnMain(text, localeTag, speechRate, callback) }
        if (Looper.myLooper() == Looper.getMainLooper()) runnable.run() else mainHandler.post(runnable)
    }

    private fun speakOnMain(text: String, localeTag: String, speechRate: Float, callback: Callback) {
        if (text.isBlank()) {
            callback.onUnavailable("无文本可播报")
            return
        }
        mainHandler.removeCallbacks(idleShutdownRunnable)
        activeUtteranceId = null
        activeCallback = null
        runCatching { tts?.stop() }
        activeCallback = callback

        val engine = tts
        if (engine != null && ttsReady) {
            doSpeakNow(engine, text, localeTag, speechRate)
            return
        }
        pendingSpeak = {
            val e = tts
            if (e != null && ttsReady) doSpeakNow(e, text, localeTag, speechRate) else deliverUnavailable("系统语音引擎尚未就绪")
        }

        if (!initializing) {
            initializing = true
            try {
                val created = TextToSpeech(appContext) { status ->
                    mainHandler.post { onTtsInitialized(status) }
                }
                tts = created
                attachUtteranceListener(created)
            } catch (_: Throwable) {
                initializing = false
                tts = null
                pendingSpeak = null
                deliverUnavailable("系统 TTS 引擎不可用，已保留文字回答")
            }
        }
    }

    private fun attachUtteranceListener(engine: TextToSpeech) {
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit

            override fun onDone(utteranceId: String?) {
                mainHandler.post { finishUtterance(utteranceId, null) }
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                mainHandler.post { finishUtterance(utteranceId, "语音播报中断，已保留文字回答") }
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                mainHandler.post { finishUtterance(utteranceId, "语音播报失败（码 $errorCode），已保留文字回答") }
            }
        })
    }

    private fun onTtsInitialized(status: Int) {
        initializing = false
        if (status != TextToSpeech.SUCCESS) {
            pendingSpeak = null
            runCatching { tts?.shutdown() }
            tts = null
            ttsReady = false
            deliverUnavailable("系统 TTS 初始化失败，已保留文字回答")
            return
        }
        ttsReady = true
        registerNoisyReceiver()
        val task = pendingSpeak
        pendingSpeak = null
        task?.invoke()
    }

    private fun finishUtterance(utteranceId: String?, errorReason: String?) {
        if (utteranceId == null || utteranceId != activeUtteranceId) return
        activeUtteranceId = null
        val cb = activeCallback
        activeCallback = null
        scheduleIdleShutdown()
        if (errorReason != null) cb?.onUnavailable(errorReason) else cb?.onDone()
    }

    private fun doSpeakNow(engine: TextToSpeech, text: String, localeTag: String, speechRate: Float) {
        val rawVoices: Set<Voice> = runCatching { engine.voices }.getOrNull().orEmpty()
        val offlineVoices: List<Voice> = rawVoices.filter { v -> v.isNetworkConnectionRequired == false }
        val candidates = offlineVoices.map { v ->
            OfflineTtsPolicy.VoiceCandidate(
                id = v.name,
                languageTag = runCatching { v.locale?.toLanguageTag() }.getOrNull().orEmpty(),
                isNetworkConnectionRequired = v.isNetworkConnectionRequired,
                quality = v.quality,
            )
        }
        val chosen = OfflineTtsPolicy.chooseOfflineVoice(candidates, localeTag)
        if (chosen == null) {
            deliverUnavailable("无目标语言的本地离线语音包，已保留文字回答（不使用云端语音）")
            return
        }
        val chosenVoice = offlineVoices.firstOrNull { it.name == chosen.id }
        if (chosenVoice == null || chosenVoice.isNetworkConnectionRequired) {
            deliverUnavailable("所选语音需要联网，已拒绝播报并保留文字")
            return
        }
        val targetLocale: Locale = chosenVoice.locale ?: Locale.forLanguageTag(localeTag)
        if (!OfflineTtsPolicy.isSameBaseLanguage(targetLocale.toLanguageTag(), localeTag)) {
            deliverUnavailable("离线语音包语言与目标不匹配，已保留文字回答")
            return
        }
        val langAvail = runCatching { engine.isLanguageAvailable(targetLocale) }.getOrDefault(TextToSpeech.LANG_AVAILABLE)
        if (langAvail < TextToSpeech.LANG_AVAILABLE) {
            deliverUnavailable("本地语音语言数据不可用（码 $langAvail），已保留文字回答")
            return
        }

        // Order matters: setLanguage first (it may reset voice internally), then setVoice(chosenVoice), then verify identity.
        runCatching { engine.setLanguage(targetLocale) }
        val setVoiceResult = runCatching { engine.setVoice(chosenVoice) }.getOrDefault(TextToSpeech.ERROR)
        if (setVoiceResult != TextToSpeech.SUCCESS) {
            deliverUnavailable("离线语音设置失败（码 $setVoiceResult），已保留文字回答")
            return
        }
        val actualVoice = runCatching { engine.voice }.getOrNull()
        if (!OfflineTtsPolicy.isSelectedVoiceOfflineAndMatching(
                chosenVoice.name,
                actualVoice?.name,
                actualVoice?.isNetworkConnectionRequired,
            )
        ) {
            deliverUnavailable("语音引擎未采用指定离线语音包，已拒绝播报以防云端合成")
            return
        }

        runCatching { engine.setSpeechRate(speechRate.coerceIn(0.8f, 1.2f)) }
        val params = Bundle().apply {
            putString(TextToSpeech.Engine.KEY_FEATURE_NETWORK_SYNTHESIS, "false")
        }
        val utteranceId = "jarvis_offline_${System.currentTimeMillis()}"
        activeUtteranceId = utteranceId
        val result = runCatching {
            engine.speak(text.take(VoiceDialogStateMachine.MAX_TTS_SPOKEN_CHARS), TextToSpeech.QUEUE_FLUSH, params, utteranceId)
        }.getOrDefault(TextToSpeech.ERROR)
        if (result != TextToSpeech.SUCCESS) {
            activeUtteranceId = null
            scheduleIdleShutdown()
            deliverUnavailable("离线语音合成启动失败，已保留文字回答")
        }
    }

    private fun deliverUnavailable(reason: String) {
        val cb = activeCallback
        activeCallback = null
        scheduleIdleShutdown()
        cb?.onUnavailable(reason)
    }

    private fun scheduleIdleShutdown() {
        mainHandler.removeCallbacks(idleShutdownRunnable)
        mainHandler.postDelayed(idleShutdownRunnable, OfflineTtsPolicy.IDLE_RELEASE_TIMEOUT_MS)
    }

    fun stopSpeaking() {
        val block = Runnable {
            mainHandler.removeCallbacks(idleShutdownRunnable)
            activeUtteranceId = null
            pendingSpeak = null
            activeCallback = null
            runCatching { tts?.stop() }
            if (tts != null) scheduleIdleShutdown()
        }
        if (Looper.myLooper() == Looper.getMainLooper()) block.run() else mainHandler.post(block)
    }

    fun shutdown() {
        val block = Runnable { shutdownInternal() }
        if (Looper.myLooper() == Looper.getMainLooper()) block.run() else mainHandler.post(block)
    }

    private fun shutdownInternal() {
        mainHandler.removeCallbacks(idleShutdownRunnable)
        pendingSpeak = null
        activeUtteranceId = null
        activeCallback = null
        runCatching { tts?.stop() }
        runCatching { tts?.shutdown() }
        tts = null
        ttsReady = false
        initializing = false
        unregisterNoisyReceiver()
    }

    private fun registerNoisyReceiver() {
        if (noisyRegistered) return
        val ok = runCatching {
            ContextCompat.registerReceiver(
                appContext,
                noisyReceiver,
                IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            true
        }.getOrDefault(false)
        noisyRegistered = ok
    }

    private fun unregisterNoisyReceiver() {
        if (!noisyRegistered) return
        runCatching { appContext.unregisterReceiver(noisyReceiver) }
        noisyRegistered = false
    }

    fun isEngineInitializedForDebug(): Boolean = tts != null

    /** Debug-build verification entry into the exact noisy-audio handler path used by the broadcast receiver. */
    fun debugTriggerNoisyHandlerForTest() {
        if (!BuildConfig.DEBUG) return
        mainHandler.post { handleNoisyAudioOnMain() }
    }
}
