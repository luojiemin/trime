/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.mode

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.osfans.trime.data.prefs.AppPrefs
import com.osfans.trime.data.theme.ThemeScope
import com.osfans.trime.data.voice.LocalAsrModelStore
import com.osfans.trime.data.voice.SherpaModelSpec
import com.osfans.trime.data.voice.VoiceLanguageMode
import com.osfans.trime.data.voice.VoiceRecognitionSpec
import com.osfans.trime.data.voice.VoiceSessionLogic
import com.osfans.trime.data.voice.VoiceState
import com.osfans.trime.ime.core.TrimeInputMethodService
import com.osfans.trime.ime.keyboard.KeyboardWindow
import com.osfans.trime.ime.voice.SherpaOnnxVoiceEngine
import com.osfans.trime.ime.window.BoardWindow
import com.osfans.trime.ime.window.BoardWindowManager
import com.osfans.trime.ime.window.ResidentWindow
import com.osfans.trime.ui.voice.VoicePermissionActivity
import org.kodein.di.DI
import org.kodein.di.instance
import splitties.dimensions.dp

class VoiceWindow(di: DI) :
    BoardWindow.NoBarBoardWindow(di),
    ResidentWindow {
    private val scope: ThemeScope by instance()
    private val windowManager: BoardWindowManager by instance()
    private val keyboardWindow: KeyboardWindow by instance()
    private val service: TrimeInputMethodService by instance()

    private var uiState: VoiceState = VoiceSessionLogic.initial()
    private var recognizer: SpeechRecognizer? = null
    private var permissionRequestInFlight = false
    private var cachedServiceLabel: String? = null
    private var pendingAfterPermission: PendingAfterPermission? = null
    private var suppressAutoStartOnce = false
    private var permissionFlowGeneration = 0
    private val mainHandler = Handler(Looper.getMainLooper())
    private val keyboardModeManager: KeyboardModeManager by instance()

    private enum class PendingAfterPermission { RESUME_USER_START, SHOW_ERROR }

    private var titleView: TextView? = null
    private var localEngine: SherpaOnnxVoiceEngine? = null
    private var localModelStatusText: String = ""
    private var statusView: TextView? = null
    private var metaView: TextView? = null
    private var previewView: TextView? = null
    private var startBtn: Button? = null
    private var stopBtn: Button? = null
    private var cancelBtn: Button? = null

    companion object : ResidentWindow.Key

    override val key: ResidentWindow.Key
        get() = VoiceWindow

    override fun onCreateView(): View {
        val textColor = scope.colors.keyTextColor

        fun label(text: String, sizeSp: Float, color: Int, bold: Boolean = false) = TextView(context).apply {
            this.text = text
            textSize = sizeSp
            setTextColor(color)
            gravity = Gravity.CENTER
            if (bold) setTypeface(typeface, Typeface.BOLD)
        }

        fun actionButton(text: String, onClick: () -> Unit) = Button(context).apply {
            this.text = text
            isAllCaps = false
            backgroundTintList = ColorStateList.valueOf(scope.colors.keyBackColor)
            setTextColor(scope.colors.keyTextColor)
            textSize = 13f
            setOnClickListener { onClick() }
        }

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(context.dp(14), context.dp(6), context.dp(14), context.dp(8))
        }

        val headerView = label("语音模式（系统识别服务）", 19f, textColor, bold = true)
        titleView = headerView
        root.addView(headerView)

        val status = label(uiState.statusText, 13f, textColor)
        statusView = status
        root.addView(status, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = context.dp(6) })

        val meta = label("", 11f, scope.colors.commentTextColor)
        metaView = meta
        root.addView(meta, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = context.dp(2) })

        val preview = label("", 14f, textColor, bold = true)
        previewView = preview
        root.addView(preview, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = context.dp(4) })

        val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val sBtn = actionButton("开始识别") { onStartClicked() }
        val stBtn = actionButton("停止") { onStopClicked() }
        val cBtn = actionButton("取消") { onCancelClicked() }
        startBtn = sBtn
        stopBtn = stBtn
        cancelBtn = cBtn
        listOf(sBtn, stBtn, cBtn).forEach { btn ->
            row.addView(
                btn,
                LinearLayout.LayoutParams(0, context.dp(38), 1f).apply { setMargins(context.dp(3), context.dp(4), context.dp(3), context.dp(4)) },
            )
        }
        root.addView(row)

        val backButton = actionButton("返回打字键盘") { leaveVoiceMode() }.apply {
            backgroundTintList = ColorStateList.valueOf(scope.colors.hilitedCandidateBackColor)
            setTextColor(scope.colors.hilitedCandidateTextColor)
        }
        root.addView(backButton, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = context.dp(4) })

        renderState()
        return root
    }

    private fun applyUi(newState: VoiceState, commitEffect: String? = null) {
        uiState = newState
        if (commitEffect != null) {
            service.commitText(commitEffect)
        }
        renderState()
    }

    private fun languageLabel(mode: VoiceLanguageMode): String = when (mode) {
        VoiceLanguageMode.ZH_EN -> "中文+英文"
        VoiceLanguageMode.ZH -> "仅中文"
        VoiceLanguageMode.EN -> "仅英文"
    }

    private fun currentSpec(): VoiceRecognitionSpec {
        val mode = VoiceLanguageMode.fromWire(AppPrefs.defaultInstance().voice.language.getValue())
        return VoiceRecognitionSpec.forMode(mode)
    }

    private fun renderState() {
        statusView?.let {
            it.text = uiState.statusText
            it.setTextColor(if (uiState.error) Color.rgb(0xB5, 0x2B, 0x1F) else scope.colors.keyTextColor)
        }
        titleView?.text = if (isLocalEngine()) "语音模式（本地 sherpa-onnx 离线）" else "语音模式（系统识别服务）"
        metaView?.let {
            val spec = currentSpec()
            val langs = spec.preferredLanguages.joinToString(" → ")
            if (isLocalEngine()) {
                val st = localModelStatusText.ifBlank { LocalAsrModelStore.statusSummary(LocalAsrModelStore.inspect(service)) }
                it.text = "语言偏好：${languageLabel(spec.mode)}（本地模型中英双语） · 引擎：本地离线（空格长按进入即开始）\n模型：$st"
            } else {
                val svc = (cachedServiceLabel ?: uiState.serviceLabel).ifBlank { "未发现可用的系统识别服务" }
                it.text = "请求语言：${languageLabel(spec.mode)}（$langs） · 服务：$svc"
            }
        }
        previewView?.text = if (uiState.previewText.isBlank()) "" else "识别内容：${uiState.previewText}"
        startBtn?.isEnabled = !uiState.sessionActive
        startBtn?.alpha = if (uiState.sessionActive) 0.5f else 1f
        stopBtn?.isEnabled = uiState.micActive
        stopBtn?.alpha = if (uiState.micActive) 1f else 0.5f
        cancelBtn?.isEnabled = uiState.sessionActive
        cancelBtn?.alpha = if (uiState.sessionActive) 1f else 0.5f
    }

    private fun hasRecordPermission(): Boolean = ContextCompat.checkSelfPermission(service, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun detectServiceLabel(): String = try {
        val pm = service.packageManager
        val services = pm.queryIntentServices(Intent("android.speech.RecognitionService"), 0)
        val first = services.firstOrNull()?.serviceInfo
        if (first == null) {
            ""
        } else {
            val appLabel = try {
                pm.getApplicationLabel(pm.getApplicationInfo(first.packageName, 0)).toString()
            } catch (_: Exception) {
                first.packageName
            }
            "$appLabel（${first.packageName}）"
        }
    } catch (_: Exception) {
        ""
    }

    private fun buildRecognizerIntent(spec: VoiceRecognitionSpec): Intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, spec.primaryLanguage)
        putStringArrayListExtra(VoiceRecognitionSpec.EXTRA_LANGUAGE_PREFERENCES, ArrayList(spec.preferredLanguages))
        if (spec.preferredLanguages.size > 1 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            putStringArrayListExtra(RecognizerIntent.EXTRA_LANGUAGE_SWITCH_ALLOWED_LANGUAGES, ArrayList(spec.preferredLanguages))
            putExtra(RecognizerIntent.EXTRA_ENABLE_LANGUAGE_SWITCH, true)
        }
        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
        putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, service.packageName)
    }

    private fun onStartClicked() {
        requestOrStartRecognition()
    }

    private fun isLocalEngine(): Boolean = AppPrefs.defaultInstance().voice.engine.getValue() == AppPrefs.Voice.ENGINE_SHERPA

    private fun ensureLocalEngine(): SherpaOnnxVoiceEngine {
        localEngine?.let { return it }
        val e = SherpaOnnxVoiceEngine(
            service,
            object : SherpaOnnxVoiceEngine.Listener {
                override fun onMicReady() {
                    applyUi(VoiceSessionLogic.onReadyForSpeech(uiState))
                }

                override fun onPartial(text: String) {
                    applyUi(VoiceSessionLogic.onPartial(uiState, text))
                }

                override fun onFinal(text: String) {
                    val t = VoiceSessionLogic.onResults(uiState, text)
                    applyUi(t.state, t.commitEffect)
                }

                override fun onError(reason: String) {
                    applyUi(VoiceSessionLogic.onCustomError(uiState, "本地语音识别未成功：$reason"))
                    localModelStatusText = "上次错误：${reason.take(40)}"
                    renderState()
                }

                override fun onModelStateChanged(note: String) {
                    localModelStatusText = note
                    renderState()
                }
            },
        )
        localEngine = e
        return e
    }

    private fun refreshServiceMeta() {
        if (isLocalEngine()) {
            uiState = uiState.copy(serviceLabel = "本地 sherpa-onnx（CPU 离线）", languageLabel = languageLabel(currentSpec().mode))
            localModelStatusText = LocalAsrModelStore.statusSummary(LocalAsrModelStore.inspect(service))
            renderState()
            return
        }
        if (cachedServiceLabel == null) cachedServiceLabel = detectServiceLabel()
        uiState = uiState.copy(serviceLabel = cachedServiceLabel.orEmpty(), languageLabel = languageLabel(currentSpec().mode))
        if (!SpeechRecognizer.isRecognitionAvailable(service) && !uiState.sessionActive) {
            uiState = VoiceSessionLogic.onServiceUnavailable(uiState, "设备未提供可用的系统 SpeechRecognizer 识别服务（android.speech.RecognitionService）")
        }
        renderState()
    }

    private fun requestOrStartRecognition() {
        if (uiState.sessionActive || permissionRequestInFlight) return
        if (!hasRecordPermission()) {
            val gen = ++permissionFlowGeneration
            permissionRequestInFlight = true
            pendingAfterPermission = PendingAfterPermission.RESUME_USER_START
            applyUi(VoiceSessionLogic.onPermissionRequested(uiState))
            VoicePermissionActivity.pendingCallback = { granted ->
                permissionRequestInFlight = false
                if (gen == permissionFlowGeneration) {
                    pendingAfterPermission = if (granted) PendingAfterPermission.RESUME_USER_START else PendingAfterPermission.SHOW_ERROR
                    uiState = VoiceSessionLogic.onPermissionResult(uiState, granted, autoStart = false)
                    if (windowManager.isAttached(this)) renderState()
                    scheduleAfterPermissionDialog(gen)
                }
            }
            try {
                val intent = Intent(service, VoicePermissionActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                service.startActivity(intent)
            } catch (e: Exception) {
                permissionRequestInFlight = false
                pendingAfterPermission = null
                VoicePermissionActivity.pendingCallback = null
                applyUi(VoiceSessionLogic.onServiceUnavailable(uiState, "权限申请界面无法打开：${e.message}"))
            }
            return
        }
        if (isLocalEngine()) {
            val spec = currentSpec()
            localModelStatusText = "正在准备本地模型…"
            applyUi(
                VoiceSessionLogic.onStartRequested(uiState).copy(
                    statusText = "本地模型启动中（首次加载约数秒）…",
                    languageLabel = languageLabel(spec.mode),
                    preferredLanguages = spec.preferredLanguages,
                    serviceLabel = "本地 sherpa-onnx",
                ),
            )
            ensureLocalEngine().start()
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(service)) {
            applyUi(VoiceSessionLogic.onServiceUnavailable(uiState, "设备未提供可用的系统 SpeechRecognizer 识别服务（android.speech.RecognitionService）"))
            return
        }
        val spec = currentSpec()
        applyUi(
            VoiceSessionLogic.onStartRequested(uiState).copy(
                languageLabel = languageLabel(spec.mode),
                preferredLanguages = spec.preferredLanguages,
                serviceLabel = uiState.serviceLabel.ifBlank { cachedServiceLabel.orEmpty() },
            ),
        )
        startRecognizerListening()
    }

    private fun startRecognizerListening() {
        val spec = currentSpec()
        try {
            ensureRecognizer()
            recognizer?.startListening(buildRecognizerIntent(spec)) ?: applyUi(VoiceSessionLogic.onServiceUnavailable(uiState, "无法创建 SpeechRecognizer 实例"))
        } catch (e: Exception) {
            applyUi(VoiceSessionLogic.onServiceUnavailable(uiState, e.message ?: e.javaClass.simpleName))
        }
    }

    private fun onStopClicked() {
        if (uiState.micActive) {
            if (isLocalEngine()) {
                localEngine?.stop()
                applyUi(VoiceSessionLogic.onStopRequested(uiState))
                return
            }
            try {
                recognizer?.stopListening()
            } catch (e: Exception) {
                applyUi(VoiceSessionLogic.onError(uiState, 5))
                return
            }
            applyUi(VoiceSessionLogic.onStopRequested(uiState))
        }
    }

    private fun onCancelClicked() {
        permissionFlowGeneration++
        pendingAfterPermission = null
        localEngine?.cancel()
        try {
            recognizer?.cancel()
        } catch (_: Exception) {
        }
        applyUi(VoiceSessionLogic.onCancelRequested(uiState))
    }

    private fun leaveVoiceMode() {
        permissionFlowGeneration++
        pendingAfterPermission = null
        localEngine?.cancel()
        try {
            recognizer?.cancel()
        } catch (_: Exception) {
        }
        applyUi(VoiceSessionLogic.onCancelRequested(uiState, silent = true))
        windowManager.attachWindow(keyboardWindow)
    }

    private fun ensureRecognizer() {
        if (recognizer == null) {
            val r = SpeechRecognizer.createSpeechRecognizer(service)
            r.setRecognitionListener(listener)
            recognizer = r
        }
    }

    private fun destroyRecognizer() {
        try {
            recognizer?.cancel()
            recognizer?.destroy()
        } catch (_: Exception) {
        }
        recognizer = null
    }

    private fun extractBestResult(results: Bundle?): String {
        val list = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) ?: return ""
        return list.firstOrNull { it.isNotBlank() } ?: ""
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            applyUi(VoiceSessionLogic.onReadyForSpeech(uiState))
        }

        override fun onBeginningOfSpeech() {}

        override fun onRmsChanged(rmsdB: Float) {}

        override fun onBufferReceived(buffer: ByteArray?) {}

        override fun onEndOfSpeech() {
            applyUi(VoiceSessionLogic.onEndOfSpeech(uiState))
        }

        override fun onError(error: Int) {
            applyUi(VoiceSessionLogic.onError(uiState, error))
        }

        override fun onResults(results: Bundle?) {
            val text = extractBestResult(results)
            val transition = VoiceSessionLogic.onResults(uiState, text)
            applyUi(transition.state, transition.commitEffect)
        }

        override fun onPartialResults(partialResults: Bundle?) {
            applyUi(VoiceSessionLogic.onPartial(uiState, extractBestResult(partialResults)))
        }

        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    override fun onAttached() {
        refreshServiceMeta()
        if (suppressAutoStartOnce) {
            suppressAutoStartOnce = false
            return
        }
        requestOrStartRecognition()
    }

    /** Re-shows the voice panel after the permission dialog closes and only resumes a Start click the user already made. */
    private fun scheduleAfterPermissionDialog(gen: Int, attempt: Int = 0) {
        val delayMs = if (attempt == 0) 700L else 450L
        mainHandler.postDelayed(
            {
                if (gen != permissionFlowGeneration) return@postDelayed
                val outcome = pendingAfterPermission ?: return@postDelayed
                if (keyboardModeManager.currentMode.value != KeyboardMode.VOICE) {
                    pendingAfterPermission = null
                    return@postDelayed
                }
                val inputReady = service.currentInputConnection != null && service.isInputViewShown
                if (!inputReady) {
                    if (attempt < 6) {
                        scheduleAfterPermissionDialog(gen, attempt + 1)
                    } else {
                        pendingAfterPermission = null
                    }
                    return@postDelayed
                }
                pendingAfterPermission = null
                if (!windowManager.isAttached(this)) {
                    suppressAutoStartOnce = (outcome == PendingAfterPermission.SHOW_ERROR)
                    windowManager.attachWindow(this)
                }
                if (outcome == PendingAfterPermission.RESUME_USER_START && hasRecordPermission() && !uiState.sessionActive && service.isInputViewShown) {
                    requestOrStartRecognition()
                }
            },
            delayMs,
        )
    }

    fun handleStartInputResume(): Boolean {
        if (pendingAfterPermission == null) return false
        if (keyboardModeManager.currentMode.value != KeyboardMode.VOICE) {
            pendingAfterPermission = null
            return false
        }
        if (!windowManager.isAttached(this)) {
            suppressAutoStartOnce = (pendingAfterPermission == PendingAfterPermission.SHOW_ERROR)
            windowManager.attachWindow(this)
        }
        return true
    }

    /** Called when the IME view is hidden / input session ends: stop recording, never keep mic in background. */
    fun onInputSessionEnded() {
        if (uiState.sessionActive || uiState.micActive) {
            localEngine?.cancel()
            try {
                recognizer?.cancel()
            } catch (_: Exception) {
            }
            applyUi(VoiceSessionLogic.onInputSessionEnded(uiState))
        }
    }

    override fun onDetached() {
        localEngine?.release()
        localEngine = null
        destroyRecognizer()
        uiState = VoiceSessionLogic.onCancelRequested(uiState, silent = true)
    }

    override fun refreshColors() {}
}
