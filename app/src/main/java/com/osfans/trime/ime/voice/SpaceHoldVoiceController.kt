/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.voice

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.inputmethod.InputConnection
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.osfans.trime.data.obsidian.TodoRuntime
import com.osfans.trime.data.prefs.AppPrefs
import com.osfans.trime.data.voice.HoldAction
import com.osfans.trime.data.voice.HoldPhase
import com.osfans.trime.data.voice.LocalModelKind
import com.osfans.trime.data.voice.SpaceHoldState
import com.osfans.trime.data.voice.SpaceHoldVoiceLogic
import com.osfans.trime.data.voice.VoiceLanguageMode
import com.osfans.trime.data.voice.VoiceRecognitionSpec
import com.osfans.trime.data.voice.VoiceSessionLogic
import com.osfans.trime.data.voice.VoiceTextCleanup
import com.osfans.trime.ime.ai.provider.AiProviderId
import com.osfans.trime.ime.ai.provider.AiProviders
import com.osfans.trime.ime.ai.provider.ProviderEndpointResolver
import com.osfans.trime.ime.core.TrimeInputMethodService
import com.osfans.trime.ime.input.InputPrivacyGuard
import com.osfans.trime.ime.keyboard.KeyView
import com.osfans.trime.ui.voice.VoicePermissionActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Push-to-talk directly on the space key: never attaches a separate voice page or switches keyboard mode.
 * Short tap = space; hold past threshold = start mic in place; release = stop and commit final once;
 * slide off space or Back = cancel without committing; session end / keyboard hide stops mic immediately.
 */
class SpaceHoldVoiceController(
    private val service: TrimeInputMethodService,
) {
    init {
        debugActive = this
    }

    companion object {
        @Volatile var debugActive: SpaceHoldVoiceController? = null
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val prefs by lazy { AppPrefs.defaultInstance().voice }

    private var state: SpaceHoldState = SpaceHoldState()
    private var tokenCounter: Long = 0L
    private var recognizer: SpeechRecognizer? = null
    private var localEngine: LocalMultiAsrEngine? = null
    private var localEngineKind: LocalModelKind? = null
    private var spaceView: KeyView? = null
    private var lastFinalText: String = ""
    private var cleanupJob: Job? = null
    private var permissionInFlight = false
    private var sysCandidates: List<ComponentName> = emptyList()
    private var sysCandidateIndex: Int = 0

    private var capturedIc: InputConnection? = null
    private var capturedFieldId: Int? = null

    fun currentState(): SpaceHoldState = state

    fun testDriveSyntheticFinalForDebug(rawText: String) {
        tokenCounter++
        val token = tokenCounter
        cleanupJob?.cancel()
        capturedIc = service.currentInputConnection
        capturedFieldId = service.currentInputEditorInfo?.fieldId
        lastFinalText = rawText
        state = SpaceHoldState(phase = HoldPhase.FINALIZING, token = token, finalArrived = true, delivered = true)
        deliverFinalOnce(rawText, token)
    }

    private fun languageLabel(mode: VoiceLanguageMode): String = when (mode) {
        VoiceLanguageMode.ZH_EN -> "中文+英文"
        VoiceLanguageMode.ZH -> "仅中文"
        VoiceLanguageMode.EN -> "仅英文"
    }

    private fun currentSpec(): VoiceRecognitionSpec {
        val mode = VoiceLanguageMode.fromWire(prefs.language.getValue())
        return VoiceRecognitionSpec.forMode(mode)
    }

    private fun buildIntent(spec: VoiceRecognitionSpec): Intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, spec.primaryLanguage)
        putStringArrayListExtra(VoiceRecognitionSpec.EXTRA_LANGUAGE_PREFERENCES, ArrayList(spec.preferredLanguages))
        if (spec.preferredLanguages.size > 1) {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                putStringArrayListExtra(RecognizerIntent.EXTRA_LANGUAGE_SWITCH_ALLOWED_LANGUAGES, ArrayList(spec.preferredLanguages))
                putExtra(RecognizerIntent.EXTRA_ENABLE_LANGUAGE_SWITCH, true)
            }
        }
        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
        putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, service.packageName)
    }

    private fun setOverlay(text: String?) {
        mainHandler.post {
            spaceView?.setSpaceHoldOverlay(text)
        }
    }

    private fun keyboardStatus(text: String, isError: Boolean = false) {
        TodoRuntime.setStatus(text, isError)
    }

    fun onSpaceDown(view: KeyView) {
        if (spaceView !== view) spaceView = view
        tokenCounter++
        cleanupJob?.cancel()
        cleanupJob = null
        state = SpaceHoldVoiceLogic.onSpaceDown(tokenCounter).state
        capturedIc = service.currentInputConnection
        capturedFieldId = service.currentInputEditorInfo?.fieldId
        lastFinalText = ""
    }

    fun onSpaceMove(outside: Boolean) {
        val tr = SpaceHoldVoiceLogic.onSlide(state, outside)
        if (tr.state == state) return
        state = tr.state
        when (tr.action) {
            HoldAction.CANCEL_CAPTURE -> {
                cancelCaptureEngines()
                setOverlay("已取消")
                keyboardStatus("已滑出空格取消本次语音输入（未上屏）")
            }

            else -> {
                setOverlay("已取消")
                keyboardStatus("已取消按住语音（未开始收音、未上屏）")
            }
        }
    }

    fun onLongPressThresholdReached() {
        val tr = SpaceHoldVoiceLogic.onThresholdReached(state)
        state = tr.state
        if (tr.action == HoldAction.START_CAPTURE) startCapture(state.token)
    }

    fun onSpaceReleaseFromLongPress(): Boolean = onSpaceUpInternal()

    fun onSpaceReleaseBeforeThreshold(): Boolean = onSpaceUpInternal()

    private fun onSpaceUpInternal(): Boolean {
        val prevPhase = state.phase
        val tr = SpaceHoldVoiceLogic.onSpaceUp(state)
        state = tr.state
        when (tr.action) {
            HoldAction.STOP_CAPTURE -> {
                stopCaptureAndWaitFinal(state.token)
                setOverlay("处理中…")
            }

            HoldAction.DELIVER_FINAL_NOW -> {
                stopCaptureQuietlyAfterCached()
                deliverFinalOnce(lastFinalText, state.token)
            }

            else -> {
                if (prevPhase == HoldPhase.CANCELLED) {
                    // Slide-cancelled: keep brief 已取消 indicator then restore label
                    mainHandler.postDelayed({ if (state.phase == HoldPhase.IDLE || state.phase == HoldPhase.CANCELLED) setOverlay(null) }, 900L)
                } else if (tr.allowSpaceClick || tr.state.phase == HoldPhase.IDLE) {
                    setOverlay(null)
                }
            }
        }
        return tr.allowSpaceClick
    }

    fun onBackPressed(): Boolean {
        if (state.phase == HoldPhase.FINALIZING) {
            tokenCounter++
            cleanupJob?.cancel()
            cleanupJob = null
            state = SpaceHoldState(phase = HoldPhase.IDLE, token = tokenCounter)
            setOverlay(null)
            keyboardStatus("已取消待上屏的语音结果（未上屏）")
            return true
        }
        val tr = SpaceHoldVoiceLogic.onBackCancel(state)
        if (!tr.consumeBack) return false
        state = tr.state
        if (tr.action == HoldAction.CANCEL_CAPTURE) cancelCaptureEngines()
        setOverlay("已取消")
        keyboardStatus("已按 Back 取消本次语音输入（未上屏）")
        return true
    }

    fun onInputSessionEnded() {
        tokenCounter++
        cleanupJob?.cancel()
        cleanupJob = null
        state = SpaceHoldVoiceLogic.onSessionEnded(state, tokenCounter).state
        cancelCaptureEngines()
        permissionInFlight = false
        VoicePermissionActivity.pendingCallback = null
        val view = spaceView
        mainHandler.post { view?.setSpaceHoldOverlay(null) }
        spaceView = null
    }

    fun releaseLocalAsrModelsOnMemoryPressure() {
        localEngine?.releaseModelsForMemoryPressure()
    }

    fun onDestroy() {
        if (debugActive === this) debugActive = null
        onInputSessionEnded()
        try {
            recognizer?.destroy()
        } catch (_: Exception) {
        }
        recognizer = null
        localEngine?.release()
        localEngine = null
    }

    private fun cancelCaptureEngines() {
        try {
            recognizer?.cancel()
        } catch (_: Exception) {
        }
        localEngine?.cancel()
    }

    private fun stopCaptureAndWaitFinal(token: Long) {
        if (!isLocalEngine() && InputPrivacyGuard.isSensitiveEditor(service.currentInputEditorInfo)) {
            state = state.copy(phase = HoldPhase.CANCELLED, blockNextSpaceClick = true)
            setOverlay(null)
            keyboardStatus("密码/隐私框禁止系统云端语音识别（可切本地离线引擎且不走 AI 整理）", isError = true)
            return
        }

        if (isLocalEngine()) {
            runCatching { localEngine?.stop() }
        } else {
            runCatching { recognizer?.stopListening() }
        }
        keyboardStatus("已停止收音，正在获取最终结果…")
        mainHandler.postDelayed({
            if (state.token == token && state.phase == HoldPhase.FINALIZING && !state.delivered) {
                state = SpaceHoldState(phase = HoldPhase.IDLE, token = tokenCounter)
                setOverlay(null)
                keyboardStatus("未收到语音识别结果，未上屏", isError = true)
            }
        }, 8_000L)
    }

    private fun stopCaptureQuietlyAfterCached() {
        // System recognizer already ended speech on its own; make sure no mic is left open.
        runCatching { recognizer?.stopListening() }
    }

    private fun startCapture(token: Long) {
        if (state.token != token || state.phase != HoldPhase.RECORDING) return
        if (ContextCompat.checkSelfPermission(service, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            state = state.copy(phase = HoldPhase.CANCELLED, blockNextSpaceClick = true)
            setOverlay(null)
            if (!permissionInFlight) {
                permissionInFlight = true
                keyboardStatus("正在申请麦克风权限（本次按住已结束，授权后请重新按住空格）")
                VoicePermissionActivity.pendingCallback = { granted ->
                    permissionInFlight = false
                    if (granted) {
                        keyboardStatus("麦克风权限已授予，请重新按住空格说话")
                    } else {
                        keyboardStatus("未授予麦克风权限，无法语音识别（未上屏）", isError = true)
                    }
                }
                try {
                    service.startActivity(Intent(service, VoicePermissionActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (e: Exception) {
                    permissionInFlight = false
                    VoicePermissionActivity.pendingCallback = null
                    keyboardStatus("权限申请界面无法打开：${e.message ?: e.javaClass.simpleName}", isError = true)
                }
            }
            return
        }

        if (!isLocalEngine() && InputPrivacyGuard.isSensitiveEditor(service.currentInputEditorInfo)) {
            state = state.copy(phase = HoldPhase.CANCELLED, blockNextSpaceClick = true)
            setOverlay(null)
            keyboardStatus("密码/隐私框禁止系统云端语音识别（可切本地离线引擎且不走 AI 整理）", isError = true)
            return
        }

        if (isLocalEngine()) {
            keyboardStatus("本地模型启动中，请继续按住…")
            setOverlay("松开上屏")
            val e = ensureLocalEngine()
            e.start()
            return
        }

        if (!SpeechRecognizer.isRecognitionAvailable(service)) {
            state = state.copy(phase = HoldPhase.CANCELLED, blockNextSpaceClick = true)
            setOverlay(null)
            keyboardStatus("设备未提供可用的系统语音识别服务，未上屏", isError = true)
            return
        }

        keyboardStatus("正在聆听（${languageLabel(currentSpec().mode)}）· 松开空格上屏，滑出或 Back 取消")
        setOverlay("松开上屏")
        sysCandidates = resolveSystemCandidates()
        sysCandidateIndex = 0
        startSystemRecognizer(token, currentSpec())
    }

    private fun resolveSystemCandidates(): List<ComponentName> {
        val list = service.packageManager.queryIntentServices(Intent(RecognitionService.SERVICE_INTERFACE), 0)
        return list.mapNotNull { ri ->
            val si = ri.serviceInfo ?: return@mapNotNull null
            if (!si.enabled || !si.applicationInfo.enabled) return@mapNotNull null
            ComponentName(si.packageName, si.name)
        }
            .filter { it.packageName.isNotBlank() && it.className.isNotBlank() }
            .distinct()
            .sortedWith(compareBy({ it.packageName }, { it.className }))
    }

    private fun isLocalEngine(): Boolean = prefs.engine.getValue() == AppPrefs.Voice.ENGINE_SHERPA

    private fun ensureLocalEngine(): LocalMultiAsrEngine {
        val wantKind = LocalModelKind.fromWire(prefs.localModel.getValue())
        val cached = localEngine
        if (cached != null && localEngineKind == wantKind) return cached
        runCatching { cached?.release() }
        localEngine = null
        val e = LocalMultiAsrEngine(
            service,
            kind = wantKind,
            object : LocalMultiAsrEngine.Listener {
                override fun onMicReady() {
                    if (state.phase == HoldPhase.RECORDING) {
                        keyboardStatus("正在本地识别 · 松开空格上屏（离线不上传音频）")
                    }
                }

                override fun onPartial(text: String) {}

                override fun onFinal(text: String) {
                    handleFinalFromEngine(text)
                }

                override fun onError(reason: String) {
                    handleEngineFailure("本地语音识别未成功：${reason.take(60)}")
                }

                override fun onModelStateChanged(note: String) {
                    if (state.phase == HoldPhase.RECORDING && state.micOrLoadingLabelActive()) {
                        keyboardStatus(note)
                    }
                }
            },
        )
        localEngine = e
        localEngineKind = wantKind
        return e
    }

    private fun SpaceHoldState.micOrLoadingLabelActive(): Boolean = phase == HoldPhase.RECORDING

    private fun startSystemRecognizer(myToken: Long, spec: VoiceRecognitionSpec) {
        val idx = sysCandidateIndex
        val comp = sysCandidates.getOrNull(idx)
        try {
            recognizer?.cancel()
            recognizer?.destroy()
        } catch (_: Exception) {
        }
        if (comp != null) {
            Timber.tag("SpaceHoldVoice").d("Trying system recognizer candidate index=%d pkg=%s", idx, comp.packageName)
        }
        val r = if (comp != null) SpeechRecognizer.createSpeechRecognizer(service, comp) else SpeechRecognizer.createSpeechRecognizer(service)
        recognizer = r
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}

            override fun onBeginningOfSpeech() {}

            override fun onRmsChanged(rmsdB: Float) {}

            override fun onBufferReceived(buffer: ByteArray?) {}

            override fun onEndOfSpeech() {
                if (myToken == tokenCounter && state.phase == HoldPhase.RECORDING) {
                    keyboardStatus("语音结束，松开空格上屏识别结果…")
                }
            }

            override fun onError(error: Int) {
                if (myToken != tokenCounter) return
                val next = SpaceHoldVoiceLogic.nextSystemCandidateIndex(idx, sysCandidates.size, state.phase, myToken == tokenCounter)
                if (next != null) {
                    sysCandidateIndex = next
                    keyboardStatus("正在切换可用的系统语音识别服务…")
                    mainHandler.post {
                        if (myToken == tokenCounter && state.phase == HoldPhase.RECORDING) {
                            startSystemRecognizer(myToken, spec)
                        }
                    }
                } else {
                    handleEngineFailure("语音识别失败：${VoiceSessionLogic.errorReason(error)}")
                }
            }

            override fun onResults(results: Bundle?) {
                if (myToken != tokenCounter) return
                val list = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) ?: emptyList()
                handleFinalFromEngine(list.firstOrNull { it.isNotBlank() }.orEmpty())
            }

            override fun onPartialResults(partialResults: Bundle?) {}

            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        try {
            r.startListening(buildIntent(spec))
        } catch (_: Exception) {
            val next = SpaceHoldVoiceLogic.nextSystemCandidateIndex(idx, sysCandidates.size, state.phase, myToken == tokenCounter)
            if (next != null) {
                sysCandidateIndex = next
                mainHandler.post { startSystemRecognizer(myToken, spec) }
            } else {
                handleEngineFailure("语音识别服务启动异常（未上屏）")
            }
        }
    }

    private fun handleFinalFromEngine(text: String) {
        lastFinalText = text
        val tr = SpaceHoldVoiceLogic.onFinalArrived(state)
        state = tr.state
        when (tr.action) {
            HoldAction.DELIVER_FINAL_NOW -> deliverFinalOnce(text, state.token)

            else -> {
                if (state.phase == HoldPhase.RECORDING) {
                    keyboardStatus("已收到识别结果，松开空格一次上屏")
                }
            }
        }
    }

    private fun handleEngineFailure(reason: String) {
        val prevPhase = state.phase
        cancelCaptureEngines()
        if (prevPhase == HoldPhase.RECORDING || prevPhase == HoldPhase.FINALIZING) {
            state = if (prevPhase == HoldPhase.RECORDING) {
                state.copy(phase = HoldPhase.CANCELLED, blockNextSpaceClick = true)
            } else {
                SpaceHoldState(phase = HoldPhase.IDLE, token = tokenCounter)
            }
            setOverlay(if (prevPhase == HoldPhase.RECORDING) "未成功" else null)
            keyboardStatus("$reason（未上屏）", isError = true)
            if (prevPhase == HoldPhase.RECORDING) {
                mainHandler.postDelayed({ if (state.phase == HoldPhase.CANCELLED) setOverlay(null) }, 1200L)
            }
        }
    }

    private fun deliverFinalOnce(rawText: String, token: Long) {
        if (rawText.isBlank()) {
            state = SpaceHoldState(phase = HoldPhase.IDLE, token = tokenCounter)
            setOverlay(null)
            keyboardStatus("识别结果为空，未上屏")
            return
        }

        val sensitiveField = InputPrivacyGuard.isSensitiveEditor(service.currentInputEditorInfo)
        val mode = if (sensitiveField) VoiceTextCleanup.OFF else prefs.aiFormat.getValue()
        if (mode != VoiceTextCleanup.LIGHT) {
            if (SpaceHoldVoiceLogic.canCommitFinal(state, token, tokenCounter) && fieldUnchanged()) {
                service.commitText(rawText)
                state = SpaceHoldState(phase = HoldPhase.IDLE, token = tokenCounter)
                setOverlay(null)
                keyboardStatus(if (sensitiveField) "隐私框离线语音已直出（未上传、未 AI 整理）" else "语音结果已上屏")
            } else {
                state = SpaceHoldState(phase = HoldPhase.IDLE, token = tokenCounter)
                setOverlay(null)
            }
            return
        }

        val providerId = AiProviderId.fromWire(AppPrefs.defaultInstance().kimi.chatProvider.getValue())
        val ep = ProviderEndpointResolver.resolve(service, providerId, vision = false)
        val apiKey = ep.apiKey
        val hasKey = !apiKey.isNullOrBlank()
        setOverlay("整理中…")
        if (hasKey) keyboardStatus("语音轻度整理中（仅发送识别文字）…")

        val provider = AiProviders.create(providerId)
        val call = VoiceTextCleanup.providerCaller(provider, ep.baseUrl, apiKey.orEmpty(), ep.model)

        cleanupJob?.cancel()
        cleanupJob = service.lifecycleScope.launch {
            val outcome = try {
                VoiceTextCleanup.apply(rawText, mode, hasKey, VoiceTextCleanup.DEFAULT_TIMEOUT_MS, call)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                VoiceTextCleanup.CleanupOutcome(rawText, false, "语音整理异常，已上屏原始结果")
            }

            mainHandler.post {
                val fieldOk = fieldUnchanged()
                if (SpaceHoldVoiceLogic.canCommitFinal(state, token, tokenCounter) && fieldOk) {
                    service.commitText(outcome.text)
                    state = SpaceHoldState(phase = HoldPhase.IDLE, token = tokenCounter)
                    setOverlay(null)
                    keyboardStatus(outcome.statusNote.ifBlank { "语音结果已上屏" })
                } else {
                    // Never write into a new/changed input session or field
                    state = SpaceHoldState(phase = HoldPhase.IDLE, token = tokenCounter)
                    val view = spaceView
                    view?.setSpaceHoldOverlay(null)
                    if (service.isInputViewShown) {
                        keyboardStatus("语音结果会话已变化，已安全丢弃（未写入新输入框）")
                    }
                }
            }
        }
    }

    private fun fieldUnchanged(): Boolean {
        val icNow = service.currentInputConnection ?: return false
        if (capturedIc != null && icNow !== capturedIc) return false
        if (!service.isInputViewShown) return false
        val fidNow = service.currentInputEditorInfo?.fieldId
        if (capturedFieldId != null && fidNow != null && fidNow != capturedFieldId) return false
        return true
    }
}
