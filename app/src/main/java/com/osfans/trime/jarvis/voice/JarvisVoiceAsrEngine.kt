/*
 * SPDX-FileCopyrightText: 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.jarvis.voice

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.content.ContextCompat
import com.osfans.trime.BuildConfig
import com.osfans.trime.data.prefs.AppPrefs
import com.osfans.trime.data.voice.AsrModelStatus
import com.osfans.trime.data.voice.LocalModelBundleStore
import com.osfans.trime.data.voice.LocalModelKind
import com.osfans.trime.data.voice.VoiceSessionLogic
import com.osfans.trime.ime.voice.LocalMultiAsrEngine
import java.io.File

/**
 * Half-duplex ASR bridge: background-only model hash verification with signature+TTL cache, and reuse of local ASR engine
 * across consecutive utterances (native models released on cancel/idle/onTrimMemory instead of every round).
 */
class JarvisVoiceAsrEngine(context: Context) {
    interface Callback {
        fun onReady(gen: Long)

        fun onPartial(gen: Long, text: String)

        fun onFinal(gen: Long, text: String)

        fun onError(gen: Long, reason: String)
    }

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val verifyCache = AsrModelVerifyCache()

    private var sysRecognizer: SpeechRecognizer? = null
    private var localEngine: LocalMultiAsrEngine? = null
    private var localEngineKind: LocalModelKind? = null
    private var activeGen: Long = 0L
    private var activeCallback: Callback? = null
    private var sysCandidates: List<ComponentName> = emptyList()

    @Volatile
    private var debugSuppressNextFinalOnce = false

    fun debugSuppressNextFinalOnceForTest() {
        if (BuildConfig.DEBUG) debugSuppressNextFinalOnce = true
    }

    private val localListener = object : LocalMultiAsrEngine.Listener {
        override fun onMicReady() {
            val gen = activeGen
            val cb = activeCallback ?: return
            mainHandler.post { if (gen == activeGen) cb.onReady(gen) }
        }

        override fun onPartial(text: String) {
            val gen = activeGen
            val cb = activeCallback ?: return
            mainHandler.post { if (gen == activeGen) cb.onPartial(gen, text) }
        }

        override fun onFinal(text: String) {
            if (BuildConfig.DEBUG && debugSuppressNextFinalOnce) {
                debugSuppressNextFinalOnce = false
                return
            }
            val gen = activeGen
            val cb = activeCallback ?: return
            mainHandler.post { if (gen == activeGen) cb.onFinal(gen, text) }
        }

        override fun onError(reason: String) {
            val gen = activeGen
            val cb = activeCallback ?: return
            mainHandler.post { if (gen == activeGen) cb.onError(gen, reason) }
        }

        override fun onModelStateChanged(note: String) = Unit
    }

    fun hasRecordAudioPermission(): Boolean = ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    fun isLocalPreferred(): Boolean = AppPrefs.defaultInstance().voice.engine.getValue() == AppPrefs.Voice.ENGINE_SHERPA

    fun startListening(gen: Long, languageTag: String, callback: Callback) {
        activeGen = gen
        activeCallback = callback
        // Cancel only active capture sessions here; never tear down warm native models on every new utterance.
        cancelActiveCaptureOnly()
        if (!hasRecordAudioPermission()) {
            callback.onError(gen, "麦克风权限未授予")
            return
        }
        if (isLocalPreferred()) {
            releaseSystemRecognizer()
            startLocalInBackground(gen, callback)
        } else {
            releaseLocalIfSwitchingAway()
            startSystem(gen, languageTag, callback)
        }
    }

    private fun cancelActiveCaptureOnly() {
        runCatching { sysRecognizer?.cancel() }
        runCatching { localEngine?.cancel() }
    }

    private fun startLocalInBackground(gen: Long, callback: Callback) {
        val kind = LocalModelKind.fromWire(AppPrefs.defaultInstance().voice.localModel.getValue())
        Thread({
            val dir = LocalModelBundleStore.modelDir(appContext, kind)
            val files = dir.listFiles { f -> f.isFile && (f.name.endsWith(".onnx") || f.name == "tokens.txt") }
                .orEmpty()
                .sortedBy { it.name }
            val sig = AsrModelVerifyCache.signatureOf(files.map { it.length() to it.lastModified() })
            val nowMs = System.currentTimeMillis()
            val fresh = verifyCache.isVerifiedFresh(kind.wire, sig, nowMs)
            // Full SHA-256 only runs on background thread and only when cache is stale; never on UI thread.
            val status = runCatching { LocalModelBundleStore.inspect(appContext, kind, verifyHash = !fresh) }.getOrNull()
            mainHandler.post {
                if (gen != activeGen) return@post
                if (status !is AsrModelStatus.Ready) {
                    verifyCache.invalidate(kind.wire)
                    callback.onError(gen, "本地识别模型未就绪（可在设置下载或切回系统识别）")
                    return@post
                }
                verifyCache.markVerified(kind.wire, sig, System.currentTimeMillis())

                val existing = localEngine
                val engine = if (existing != null && localEngineKind == kind) {
                    existing.cancel()
                    existing
                } else {
                    runCatching { existing?.release() }
                    val created = LocalMultiAsrEngine(appContext, kind, localListener)
                    localEngine = created
                    localEngineKind = kind
                    created
                }
                engine.start()
            }
        }, "jarvis-asr-model-check-$gen").apply { isDaemon = true }.start()
    }

    private fun startSystem(gen: Long, languageTag: String, callback: Callback) {
        if (!SpeechRecognizer.isRecognitionAvailable(appContext)) {
            callback.onError(gen, "本机无可用系统语音识别服务")
            return
        }
        sysCandidates = appContext.packageManager.queryIntentServices(Intent(RecognitionService.SERVICE_INTERFACE), 0)
            .mapNotNull { ri -> ri.serviceInfo?.takeIf { it.enabled && it.applicationInfo.enabled }?.let { ComponentName(it.packageName, it.name) } }
            .distinct()
            .sortedWith(compareBy({ it.packageName }, { it.className }))
        startSystemCandidate(gen, languageTag, 0, callback)
    }

    private fun startSystemCandidate(gen: Long, languageTag: String, index: Int, callback: Callback) {
        if (gen != activeGen) return
        releaseSystemRecognizer()
        val comp = sysCandidates.getOrNull(index)
        val r = try {
            if (comp != null) SpeechRecognizer.createSpeechRecognizer(appContext, comp) else SpeechRecognizer.createSpeechRecognizer(appContext)
        } catch (_: Exception) {
            callback.onError(gen, "无法创建语音识别器")
            return
        }
        sysRecognizer = r
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                if (gen == activeGen) callback.onReady(gen)
            }

            override fun onBeginningOfSpeech() = Unit

            override fun onRmsChanged(rmsdB: Float) = Unit

            override fun onBufferReceived(buffer: ByteArray?) = Unit

            override fun onEndOfSpeech() = Unit

            override fun onError(error: Int) {
                if (gen != activeGen) return
                val permissionDenied = error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS
                val next = index + 1
                if (!permissionDenied && next < sysCandidates.size) {
                    mainHandler.post { startSystemCandidate(gen, languageTag, next, callback) }
                } else {
                    callback.onError(gen, VoiceSessionLogic.errorReason(error))
                }
            }

            override fun onResults(results: Bundle?) {
                if (gen != activeGen) return
                val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty().firstOrNull { it.isNotBlank() }.orEmpty()
                callback.onFinal(gen, text)
            }

            override fun onPartialResults(partialResults: Bundle?) {
                if (gen != activeGen) return
                val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty().firstOrNull().orEmpty()
                if (text.isNotBlank()) callback.onPartial(gen, text)
            }

            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, appContext.packageName)
        }
        try {
            r.startListening(intent)
        } catch (_: SecurityException) {
            callback.onError(gen, "麦克风权限被撤销，无法收音")
        } catch (_: Exception) {
            callback.onError(gen, "启动系统语音识别失败")
        }
    }

    private fun releaseSystemRecognizer() {
        sysRecognizer?.let {
            runCatching { it.cancel() }
            runCatching { it.stopListening() }
            runCatching { it.destroy() }
        }
        sysRecognizer = null
    }

    private fun releaseLocalIfSwitchingAway() {
        runCatching { localEngine?.cancel() }
        runCatching { localEngine?.release() }
        localEngine = null
        localEngineKind = null
    }

    fun stopListening() {
        runCatching { sysRecognizer?.stopListening() }
        runCatching { localEngine?.stop() }
    }

    fun cancelListening() {
        activeGen = 0L
        activeCallback = null
        cancelActiveCaptureOnly()
    }

    fun release() {
        activeGen = 0L
        activeCallback = null
        releaseSystemRecognizer()
        releaseLocalIfSwitchingAway()
    }
}
