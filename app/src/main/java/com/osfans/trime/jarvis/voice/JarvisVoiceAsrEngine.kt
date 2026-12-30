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
import com.osfans.trime.data.prefs.AppPrefs
import com.osfans.trime.data.voice.AsrModelStatus
import com.osfans.trime.data.voice.LocalModelBundleStore
import com.osfans.trime.data.voice.LocalModelKind
import com.osfans.trime.data.voice.VoiceSessionLogic
import com.osfans.trime.ime.voice.LocalMultiAsrEngine

/** Half-duplex ASR bridge reusing system SpeechRecognizer (with candidate fallback) and local sherpa engine. */
class JarvisVoiceAsrEngine(context: Context) {
    interface Callback {
        fun onReady(gen: Long)

        fun onPartial(gen: Long, text: String)

        fun onFinal(gen: Long, text: String)

        fun onError(gen: Long, reason: String)
    }

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private var sysRecognizer: SpeechRecognizer? = null
    private var localEngine: LocalMultiAsrEngine? = null
    private var activeGen: Long = 0L
    private var sysCandidates: List<ComponentName> = emptyList()

    fun hasRecordAudioPermission(): Boolean = ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    fun isLocalPreferred(): Boolean = AppPrefs.defaultInstance().voice.engine.getValue() == AppPrefs.Voice.ENGINE_SHERPA

    fun startListening(gen: Long, languageTag: String, callback: Callback) {
        release()
        activeGen = gen
        if (!hasRecordAudioPermission()) {
            callback.onError(gen, "麦克风权限未授予")
            return
        }
        if (isLocalPreferred()) {
            startLocal(gen, languageTag, callback)
        } else {
            startSystem(gen, languageTag, callback)
        }
    }

    private fun startLocal(gen: Long, languageTag: String, callback: Callback) {
        val kind = LocalModelKind.fromWire(AppPrefs.defaultInstance().voice.localModel.getValue())
        val status = runCatching { LocalModelBundleStore.inspect(appContext, kind, verifyHash = true) }.getOrNull()
        if (status !is AsrModelStatus.Ready) {
            callback.onError(gen, "本地识别模型未就绪（可在设置下载或切回系统识别）")
            return
        }
        val engine = LocalMultiAsrEngine(
            appContext,
            kind,
            object : LocalMultiAsrEngine.Listener {
                override fun onMicReady() {
                    if (gen == activeGen) mainHandler.post { if (gen == activeGen) callback.onReady(gen) }
                }

                override fun onPartial(text: String) {
                    if (gen == activeGen) mainHandler.post { if (gen == activeGen) callback.onPartial(gen, text) }
                }

                override fun onFinal(text: String) {
                    if (gen == activeGen) mainHandler.post { if (gen == activeGen) callback.onFinal(gen, text) }
                }

                override fun onError(reason: String) {
                    if (gen == activeGen) mainHandler.post { if (gen == activeGen) callback.onError(gen, reason) }
                }

                override fun onModelStateChanged(note: String) = Unit
            },
        )
        localEngine = engine
        engine.start()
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
        runCatching { sysRecognizer?.cancel() }
        runCatching { sysRecognizer?.destroy() }
        sysRecognizer = null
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
                    startSystemCandidate(gen, languageTag, next, callback)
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

    fun stopListening() {
        runCatching { sysRecognizer?.stopListening() }
        runCatching { localEngine?.stop() }
    }

    fun cancelListening() {
        activeGen = 0L
        runCatching { sysRecognizer?.cancel() }
        runCatching { sysRecognizer?.stopListening() }
        runCatching { localEngine?.cancel() }
    }

    fun release() {
        activeGen = 0L
        sysRecognizer?.let {
            runCatching { it.cancel() }
            runCatching { it.stopListening() }
            runCatching { it.destroy() }
        }
        sysRecognizer = null
        localEngine?.let {
            runCatching { it.cancel() }
            runCatching { it.release() }
        }
        localEngine = null
    }
}
