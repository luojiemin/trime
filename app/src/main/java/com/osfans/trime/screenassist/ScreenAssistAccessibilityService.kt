/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.screenassist

import android.accessibilityservice.AccessibilityService
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.preference.PreferenceManager
import com.osfans.trime.R
import com.osfans.trime.data.prefs.AppPrefs
import com.osfans.trime.ime.ai.provider.AiCallResult
import com.osfans.trime.ime.ai.provider.AiChatProvider
import com.osfans.trime.ime.ai.provider.AiChatRequest
import com.osfans.trime.ime.ai.provider.AiImagePart
import com.osfans.trime.ime.ai.provider.AiProviderId
import com.osfans.trime.ime.ai.provider.AiProviders
import com.osfans.trime.ime.ai.provider.NetworkErrorSupport
import com.osfans.trime.ime.ai.provider.ProviderEndpointResolver
import com.osfans.trime.ime.ai.provider.completeText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.ArrayDeque
import java.util.concurrent.Executor
import kotlin.math.abs

class ScreenAssistAccessibilityService : AccessibilityService() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val windowManager: WindowManager by lazy { getSystemService(Context.WINDOW_SERVICE) as WindowManager }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val mainExecutor = Executor { r -> mainHandler.post(r) }

    private var bubbleView: View? = null
    private var bubbleLp: WindowManager.LayoutParams? = null
    private var panelView: View? = null
    private var statusView: TextView? = null
    private var resultView: TextView? = null
    private var questionEdit: EditText? = null
    private var thumbView: ImageView? = null
    private var sendButton: Button? = null
    private var copyButton: Button? = null
    private var fallbackView: TextView? = null
    private var tabScreenView: TextView? = null
    private var tabTextView: TextView? = null

    private var inFlightJob: Job? = null
    private var captureSeq: Long = 0L
    private var lastCaptureAtMs = 0L
    private var lastNetworkSendAtMs = 0L
    private var cooldownUntilMs = 0L

    private var panelMode: ScreenPanelMode = ScreenPanelMode.ASK_SCREEN
    private var currentPlan: ScreenSendPlan? = null
    private var forceTextFromScreenFlag = false
    private var cachedSummary = ""
    private var cachedJpegBytes: ByteArray? = null
    private var cachedThumb: Bitmap? = null
    private var cachedPkg = ""
    private var cachedInputType = 0
    private var cachedFocusedPassword = false
    private var cachedHasSecureFlag = false
    private var cachedScreenshotError: Int? = null
    private var lastResultText = ""

    private val providers = mutableMapOf<AiProviderId, AiChatProvider>()
    private val prefChangeListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == AppPrefs.ScreenAssist.ENABLED) mainHandler.post { updateBubbleVisibility() }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        preferenceManagerShared().registerOnSharedPreferenceChangeListener(prefChangeListener)
        updateBubbleVisibility()
        writeDiag("service_connected", "ok", 0, 0, null, 0L)
    }

    private fun preferenceManagerShared() = PreferenceManager.getDefaultSharedPreferences(this)

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val pkg = event.packageName?.toString()
            if (panelView != null && !pkg.isNullOrBlank() && pkg != cachedPkg && pkg != packageName) {
                closePanel(discard = true, reason = "window_changed_cancel")
            }
        }
    }

    override fun onInterrupt() = closePanel(discard = true, reason = "interrupted")

    override fun onUnbind(intent: Intent?): Boolean {
        cleanupViewsAndState()
        preferenceManagerShared().unregisterOnSharedPreferenceChangeListener(prefChangeListener)
        if (instance === this) instance = null
        writeDiag("service_unbound", "accessibility_unavailable", 0, 0, null, 0L)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        cleanupViewsAndState()
        serviceScope.cancel()
        if (instance === this) instance = null
        super.onDestroy()
    }

    private fun cleanupViewsAndState() {
        captureSeq++
        inFlightJob?.cancel()
        inFlightJob = null
        removePanelView()
        removeBubbleView()
        clearCachedData()
    }

    private fun updateBubbleVisibility() {
        if (!AppPrefs.defaultInstance().screenAssist.enabled.getValue()) {
            removeBubbleView()
            return
        }
        if (bubbleView != null) return
        val size = dp(44)
        val circleBg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.rgb(28, 30, 38))
            setStroke(dp(1), Color.rgb(70, 76, 96))
        }
        val iv = ImageView(this).apply {
            setImageResource(R.drawable.ic_ai_sparkle)
            background = circleBg
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(8), dp(8), dp(8), dp(8))
            contentDescription = "屏幕助手悬浮球"
            elevation = dp(4).toFloat()
        }
        val screenW = resources.displayMetrics.widthPixels
        val lp = WindowManager.LayoutParams(
            size,
            size,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            android.graphics.PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (screenW - size - dp(10)).coerceAtLeast(0)
            y = dp(230)
        }

        var downRawX = 0f
        var downRawY = 0f
        var startLpX = 0
        var startLpY = 0
        var moved = false
        val touchSlop = dp(8)
        iv.setOnTouchListener { v, ev ->
            val params = bubbleLp ?: return@setOnTouchListener false
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    startLpX = params.x
                    startLpY = params.y
                    moved = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downRawX
                    val dy = ev.rawY - downRawY
                    if (abs(dx) > touchSlop || abs(dy) > touchSlop) moved = true
                    if (moved) {
                        params.x = (startLpX + dx).toInt().coerceIn(0, resources.displayMetrics.widthPixels - size)
                        params.y = (startLpY + dy).toInt().coerceIn(dp(90), resources.displayMetrics.heightPixels - size - dp(80))
                        runCatching { windowManager.updateViewLayout(v, params) }
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    if (!moved) v.performClick() else writeDiag("bubble_moved", "drag", params.x, params.y, null, 0L)
                    true
                }

                MotionEvent.ACTION_CANCEL -> true

                else -> false
            }
        }
        iv.setOnClickListener { onBubbleTapped() }
        runCatching {
            windowManager.addView(iv, lp)
            bubbleView = iv
            bubbleLp = lp
        }
    }

    private fun removeBubbleView() {
        bubbleView?.let { runCatching { windowManager.removeViewImmediate(it) } }
        bubbleView = null
        bubbleLp = null
    }

    private fun removePanelView() {
        panelView?.let { runCatching { windowManager.removeViewImmediate(it) } }
        panelView = null
        statusView = null
        resultView = null
        questionEdit = null
        thumbView = null
        sendButton = null
        copyButton = null
        fallbackView = null
        tabScreenView = null
        tabTextView = null
    }

    private fun clearCachedData() {
        cachedJpegBytes = null
        cachedThumb = null
        cachedSummary = ""
        thumbView?.setImageDrawable(null)
    }

    private fun closePanel(discard: Boolean, reason: String) {
        captureSeq++
        inFlightJob?.cancel()
        inFlightJob = null
        clearCachedData()
        removePanelView()
        if (discard) writeDiag("cancelled_discarded", reason, 0, 0, null, 0L)
    }

    private data class NodeSnapshot(
        val summary: String,
        val pkg: String,
        val inputType: Int,
        val focusedPassword: Boolean,
    )

    private fun readActiveAppWindow(): NodeSnapshot {
        val appWin: AccessibilityWindowInfo? = windows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isActive }
            ?: windows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
        val root = appWin?.root ?: rootInActiveWindow
        if (root == null) return NodeSnapshot("", "", 0, false)
        val rootPkg = root.packageName?.toString().orEmpty()

        val out = StringBuilder()
        val seen = mutableSetOf<String>()
        var count = 0
        var inputType = 0
        var focusedPwd = false
        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.add(root)
        while (q.isNotEmpty() && count < 360 && out.length < 9000) {
            val node = q.removeFirst()
            try {
                count++
                val isPwd = node.isPassword
                if (node.isFocused) {
                    inputType = node.inputType
                    focusedPwd = isPwd || ScreenSafetyGate.isPasswordInputType(inputType)
                }
                val text = if (isPwd) null else node.text?.toString()?.trim()
                if (ScreenSafetyGate.shouldCollectNodeText(isPwd, text)) {
                    val clean = text!!.replace(Regex("\\s+"), " ").take(160)
                    if (clean.length >= 2 && seen.add(clean)) out.append(clean).append('\n')
                }
                for (i in 0 until minOf(node.childCount, 40)) {
                    val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
                    q.add(child)
                }
            } finally {
                runCatching { node.recycle() }
            }
        }
        return NodeSnapshot(out.toString().take(9000), rootPkg, inputType, focusedPwd)
    }

    private fun buildGateContext(
        pkg: String,
        inputType: Int,
        focusedPwd: Boolean,
        secureFlag: Boolean,
        screenshotErr: Int?,
    ): ScreenSafetyGate.ContextSnapshot {
        val prefs = AppPrefs.defaultInstance().screenAssist
        return ScreenSafetyGate.ContextSnapshot(
            enabled = prefs.enabled.getValue(),
            accessibilityGranted = true,
            packageName = pkg,
            inputType = inputType,
            focusedNodeIsPassword = focusedPwd,
            imeNoPersonalizedLearning = ScreenAssistImePrivacy.imeNoPersonalizedLearning,
            hasSecureFlag = secureFlag,
            screenshotErrorCode = screenshotErr,
            extraBlacklist = prefs.blacklistExtra.getValue(),
        )
    }

    private fun conciseMessageFor(code: String, fallback: String): String = when {
        code == "ok" -> "仅本地预览，确认后发送"
        code == "password_input" -> "当前为密码输入，已拦截"
        code == "sensitive_package" -> "当前应用属于敏感名单，已拦截"
        code == "no_personalized_learning" -> "当前输入已开启隐私保护，已拦截"
        code == "flag_secure" -> "当前页面受系统安全保护，无法发送"
        code.startsWith("rate_limited") -> "操作太频繁，请稍后再试"
        code == "disabled" -> "屏幕助手开关未开启"
        code == "missing_api_key" -> "未配置模型 API Key"
        code.startsWith("network_") -> "网络连接异常，请重试"
        else -> fallback.take(40)
    }

    private fun onBubbleTapped() {
        if (panelMode == ScreenPanelMode.ASK_TEXT && panelView != null) {
            bringPanelUp()
            return
        }
        captureScreenForPanel(forceNewCapture = true)
    }

    private fun bringPanelUp() {
        panelView?.let { runCatching { windowManager.updateViewLayout(it, it.layoutParams) } }
    }

    private fun captureScreenForPanel(forceNewCapture: Boolean) {
        val now = System.currentTimeMillis()
        val snap = readActiveAppWindow()
        cachedPkg = snap.pkg
        cachedInputType = snap.inputType
        cachedFocusedPassword = snap.focusedPassword
        cachedSummary = snap.summary
        cachedJpegBytes = null
        cachedThumb = null
        cachedScreenshotError = null
        cachedHasSecureFlag = false
        lastResultText = ""
        forceTextFromScreenFlag = false

        if (panelMode == ScreenPanelMode.ASK_TEXT) {
            showPanelUI()
            refreshPreviewState()
            return
        }

        val preDecision = ScreenSafetyGate.decide(
            ctx = buildGateContext(snap.pkg, snap.inputType, snap.focusedPassword, false, null),
            nowMs = now,
            lastCaptureAtMs = if (forceNewCapture) lastCaptureAtMs else 0L,
            cooldownUntilMs = cooldownUntilMs,
            minIntervalMs = 1_200L,
        )
        if (!preDecision.allowed) {
            val plan = ScreenSendPlanner.plan(
                mode = panelMode,
                hasImage = false,
                hasSafeSummary = cachedSummary.isNotBlank(),
                imageContext = buildGateContext(snap.pkg, snap.inputType, snap.focusedPassword, false, null),
                nowMs = now,
                lastNetworkSendAtMs = lastNetworkSendAtMs,
            )
            currentPlan = plan.copy(
                message = conciseMessageFor(preDecision.code, preDecision.message),
                showTextFallback = plan.showTextFallback,
            )
            showPanelUI()
            applyPlanToPanel(currentPlan!!, overrideMsg = conciseMessageFor(preDecision.code, preDecision.message))
            writeDiag("preview_blocked", preDecision.code, 0, 0, null, 0L, plan.kind)
            return
        }
        lastCaptureAtMs = now

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            cachedScreenshotError = ScreenSafetyGate.SCREENSHOT_ERR_NO_ACCESS
            showPanelUI()
            refreshPreviewState()
            return
        }

        val seq = ++captureSeq
        showPanelUI()
        applyPlanToPanel(currentPlan ?: ScreenSendPlanner.plan(panelMode, false, cachedSummary.isNotBlank(), currentGateContext(), now, lastNetworkSendAtMs), overrideMsg = "正在生成预览…")
        takeScreenshot(
            android.view.Display.DEFAULT_DISPLAY,
            mainExecutor,
            object : TakeScreenshotCallback {
                override fun onSuccess(result: ScreenshotResult) {
                    try {
                        val hwBitmap = Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)
                        result.hardwareBuffer.close()
                        if (hwBitmap == null) {
                            onScreenshotResult(null, ScreenSafetyGate.SCREENSHOT_ERR_INTERNAL, 0L, seq)
                            return
                        }
                        val argb = hwBitmap.copy(Bitmap.Config.ARGB_8888, false)
                        hwBitmap.recycle()
                        val scaled = scaleDown(argb, 1280)
                        if (scaled !== argb) argb.recycle()
                        val gridW = (scaled.width / 4).coerceAtLeast(8)
                        val gridH = (scaled.height / 4).coerceAtLeast(8)
                        val lums = IntArray(gridW * gridH)
                        for (gy in 0 until gridH) {
                            val py = (gy * 4).coerceIn(0, scaled.height - 1)
                            for (gx in 0 until gridW) {
                                val px = (gx * 4).coerceIn(0, scaled.width - 1)
                                val c = scaled.getPixel(px, py)
                                lums[gy * gridW + gx] = (Color.red(c) + Color.green(c) + Color.blue(c)) / 3
                            }
                        }
                        val stats = ScreenSafetyGate.computeFrameStats(lums, gridW, gridH)
                        if (ScreenSafetyGate.isBlackOrRedactedFrame(stats)) {
                            scaled.recycle()
                            onBlackOrRedactedFrame(seq, System.currentTimeMillis() - lastCaptureAtMs)
                        } else {
                            val thumb = Bitmap.createScaledBitmap(scaled, (scaled.width * 180 / scaled.height).coerceAtLeast(40), 180, true)
                            val bos = ByteArrayOutputStream()
                            scaled.compress(Bitmap.CompressFormat.JPEG, 80, bos)
                            val bytes = bos.toByteArray()
                            scaled.recycle()
                            onScreenshotResult(bytes, null, System.currentTimeMillis() - lastCaptureAtMs, seq, thumb)
                        }
                    } catch (e: Exception) {
                        onScreenshotResult(null, ScreenSafetyGate.SCREENSHOT_ERR_INTERNAL, 0L, seq)
                    }
                }

                override fun onFailure(errorCode: Int) {
                    if (seq != captureSeq) return
                    if (errorCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
                        cooldownUntilMs = System.currentTimeMillis() + ScreenSafetyGate.INTERVAL_SHORT_COOLDOWN_MS
                    }
                    onScreenshotResult(null, errorCode, 0L, seq)
                }
            },
        )
    }

    private fun onBlackOrRedactedFrame(seq: Long, durationMs: Long) {
        if (seq != captureSeq) return
        cachedJpegBytes = null
        cachedThumb = null
        cachedHasSecureFlag = true
        cachedScreenshotError = null
        refreshPreviewState()
        writeDiag("preview_blocked", "flag_secure", cachedSummary.length, 0, null, durationMs, ScreenSendKind.IMAGE_WITH_CONTEXT)
    }

    private fun onScreenshotResult(jpeg: ByteArray?, errorCode: Int?, durationMs: Long, seq: Long, thumb: Bitmap? = null) {
        if (seq != captureSeq) return
        cachedJpegBytes = jpeg
        cachedThumb = thumb
        cachedScreenshotError = errorCode
        cachedHasSecureFlag = errorCode == ERROR_TAKE_SCREENSHOT_SECURE_WINDOW
        refreshPreviewState()
        writeDiag(
            if (cachedJpegBytes != null) "local_preview_ready" else "preview_blocked",
            if (cachedJpegBytes != null) "ok" else (cachedScreenshotError?.let { "shot_err_$it" } ?: "no_shot"),
            cachedSummary.length,
            jpeg?.size ?: 0,
            null,
            durationMs,
            currentPlan?.kind ?: ScreenSendKind.IMAGE_WITH_CONTEXT,
        )
    }

    private fun currentGateContext(): ScreenSafetyGate.ContextSnapshot = buildGateContext(
        pkg = cachedPkg,
        inputType = cachedInputType,
        focusedPwd = cachedFocusedPassword,
        secureFlag = cachedHasSecureFlag,
        screenshotErr = cachedScreenshotError,
    )

    private fun refreshPreviewState() {
        if (panelView == null) return
        val now = System.currentTimeMillis()
        val plan = ScreenSendPlanner.plan(
            mode = panelMode,
            hasImage = hasCachedImage(),
            hasSafeSummary = cachedSummary.isNotBlank(),
            imageContext = currentGateContext(),
            nowMs = now,
            lastNetworkSendAtMs = lastNetworkSendAtMs,
            cooldownUntilMs = cooldownUntilMs,
            forceTextFromScreen = forceTextFromScreenFlag,
        )
        currentPlan = plan
        applyPlanToPanel(plan)
    }

    private fun showPanelUI() {
        inFlightJob?.cancel()
        inFlightJob = null
        removePanelView()
        val screenW = resources.displayMetrics.widthPixels
        val screenH = resources.displayMetrics.heightPixels

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.rgb(26, 28, 34))
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), Color.rgb(52, 56, 68))
            }
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(this).apply {
            text = "屏幕助手"
            textSize = 14f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(Color.WHITE)
        }
        header.addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val tabsBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = GradientDrawable().apply {
                setColor(Color.rgb(44, 47, 56))
                cornerRadius = dp(9).toFloat()
            }
            setPadding(dp(2), dp(2), dp(2), dp(2))
        }
        tabScreenView = TextView(this).apply {
            text = "问屏幕"
            textSize = 12f
            gravity = Gravity.CENTER
            setOnClickListener { switchMode(ScreenPanelMode.ASK_SCREEN) }
        }
        tabTextView = TextView(this).apply {
            text = "问文字"
            textSize = 12f
            gravity = Gravity.CENTER
            setOnClickListener { switchMode(ScreenPanelMode.ASK_TEXT) }
        }
        tabsBox.addView(tabScreenView, LinearLayout.LayoutParams(dp(64), dp(28)))
        tabsBox.addView(tabTextView, LinearLayout.LayoutParams(dp(64), dp(28)))
        header.addView(tabsBox, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        root.addView(header)

        val st = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.rgb(186, 193, 205))
            maxLines = 2
        }
        statusView = st
        root.addView(st, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(3) })

        val thumbRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.START
        }
        val iv = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        thumbView = iv
        thumbRow.addView(iv, LinearLayout.LayoutParams(dp(58), dp(78)).apply { topMargin = dp(4) })
        root.addView(thumbRow)

        val qe = EditText(this).apply {
            setText(ScreenSendPlanner.sanitizeDefaultPrompt(AppPrefs.defaultInstance().screenAssist.defaultPrompt.getValue()))
            hint = "输入问题（支持中文、多行）"
            textSize = 13f
            minLines = 2
            maxLines = 3
            gravity = Gravity.TOP or Gravity.START
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
            setTextColor(Color.rgb(20, 24, 33))
            setHintTextColor(Color.rgb(90, 98, 112))
            background = GradientDrawable().apply {
                setColor(Color.rgb(244, 246, 250))
                cornerRadius = dp(8).toFloat()
            }
            setPadding(dp(9), dp(6), dp(9), dp(6))
        }
        questionEdit = qe
        root.addView(qe, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })

        val utilRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val fb = TextView(this).apply {
            text = "仅用屏幕文字"
            textSize = 11f
            setTextColor(Color.rgb(146, 165, 255))
            setPadding(dp(4), dp(4), dp(10), dp(4))
            contentDescription = "use_screen_text_only"
            setOnClickListener { confirmSendToAi(forceTextFromScreen = true) }
        }
        fallbackView = fb
        utilRow.addView(fb, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        utilRow.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        val saveDef = TextView(this).apply {
            text = "存为默认提示词"
            textSize = 11f
            setTextColor(Color.rgb(182, 189, 204))
            setPadding(dp(8), dp(4), dp(4), dp(4))
            contentDescription = "save_default_prompt"
            setOnClickListener {
                val cur = ScreenSendPlanner.sanitizeDefaultPrompt(questionEdit?.text?.toString())
                AppPrefs.defaultInstance().screenAssist.defaultPrompt.setValue(cur)
                st.text = "已保存默认提示词"
                st.setTextColor(Color.rgb(123, 227, 168))
            }
        }
        utilRow.addView(saveDef)
        root.addView(utilRow)

        val btns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun mkBtn(label: String, primary: Boolean, onClick: () -> Unit): Button = Button(this).apply {
            text = label
            textSize = 13f
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(if (primary) Color.rgb(76, 94, 255) else Color.rgb(50, 54, 66))
                cornerRadius = dp(8).toFloat()
            }
            setOnClickListener { onClick() }
        }
        val sendB = mkBtn("发送", true) { confirmSendToAi(forceTextFromScreen = forceTextFromScreenFlag) }
        val cancelB = mkBtn("取消", false) { closePanel(discard = true, reason = "user_cancel") }
        val copyB = mkBtn("复制", false) { copyResult() }
        sendButton = sendB
        copyButton = copyB
        btns.addView(sendB, LinearLayout.LayoutParams(0, dp(38), 1.2f).apply { rightMargin = dp(6) })
        btns.addView(cancelB, LinearLayout.LayoutParams(0, dp(38), 1f).apply { rightMargin = dp(6) })
        btns.addView(copyB, LinearLayout.LayoutParams(0, dp(38), 1f))
        root.addView(btns, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) })

        val rv = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.rgb(238, 240, 245))
            setLineSpacing(0f, 1.15f)
            visibility = View.GONE
        }
        resultView = rv
        root.addView(rv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })

        val scroller = ScrollView(this).apply { addView(root) }
        val panelW = (screenW - dp(20)).coerceAtMost(dp(420))
        val panelH = minOf((screenH * 0.46f).toInt(), dp(370))
        val lp = WindowManager.LayoutParams(
            panelW,
            panelH,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            android.graphics.PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(78)
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
        }
        runCatching {
            windowManager.addView(scroller, lp)
            panelView = scroller
        }
        updateTabStyles()
    }

    private fun updateTabStyles() {
        val selectedBg = Color.rgb(76, 94, 255)
        fun styleTab(tv: TextView?, selected: Boolean) {
            tv ?: return
            tv.setTextColor(if (selected) Color.WHITE else Color.rgb(200, 205, 216))
            tv.background = if (selected) {
                GradientDrawable().apply {
                    setColor(selectedBg)
                    cornerRadius = dp(7).toFloat()
                }
            } else {
                null
            }
        }
        styleTab(tabScreenView, panelMode == ScreenPanelMode.ASK_SCREEN)
        styleTab(tabTextView, panelMode == ScreenPanelMode.ASK_TEXT)
    }

    private fun switchMode(newMode: ScreenPanelMode) {
        if (panelMode == newMode) return
        panelMode = newMode
        forceTextFromScreenFlag = false
        inFlightJob?.cancel()
        updateTabStyles()
        if (newMode == ScreenPanelMode.ASK_SCREEN && cachedJpegBytes == null && cachedScreenshotError == null && !cachedHasSecureFlag) {
            captureScreenForPanel(forceNewCapture = false)
        } else {
            refreshPreviewState()
        }
    }

    private fun applyPlanToPanel(plan: ScreenSendPlan, overrideMsg: String? = null) {
        val isTextMode = panelMode == ScreenPanelMode.ASK_TEXT
        thumbView?.let { tv ->
            if (!isTextMode && cachedThumb != null && plan.kind == ScreenSendKind.IMAGE_WITH_CONTEXT) {
                tv.setImageBitmap(cachedThumb)
                tv.visibility = View.VISIBLE
            } else {
                tv.setImageDrawable(null)
                tv.visibility = View.GONE
            }
        }
        questionEdit?.let { qe ->
            if (isTextMode) qe.hint = "输入要问的问题（只发文字）" else qe.hint = "输入问题（支持中文、多行）"
        }
        val msg = overrideMsg ?: when {
            panelMode == ScreenPanelMode.ASK_TEXT -> "仅发送你输入的问题"
            plan.allowed -> conciseMessageFor("ok", plan.message)
            else -> plan.message
        }
        statusView?.text = msg
        statusView?.setTextColor(if (plan.allowed) Color.rgb(186, 193, 205) else Color.rgb(255, 145, 135))

        sendButton?.isEnabled = plan.allowed
        sendButton?.alpha = if (plan.allowed) 1f else 0.4f
        copyButton?.isEnabled = lastResultText.isNotBlank()
        copyButton?.alpha = if (lastResultText.isNotBlank()) 1f else 0.4f
        fallbackView?.visibility = if (plan.showTextFallback) View.VISIBLE else View.GONE
        resultView?.let { rv ->
            if (lastResultText.isBlank()) {
                rv.text = ""
                rv.visibility = View.GONE
            } else {
                rv.text = lastResultText
                rv.visibility = View.VISIBLE
            }
        }
    }

    private fun confirmSendToAi(forceTextFromScreen: Boolean) {
        if (inFlightJob?.isActive == true) return
        val liveSnap = readActiveAppWindow()
        val hasImage = hasCachedImage()
        val now = System.currentTimeMillis()
        val gateCtx = buildGateContext(
            pkg = if (cachedPkg.isNotBlank()) cachedPkg else liveSnap.pkg,
            inputType = if (liveSnap.inputType != 0) liveSnap.inputType else cachedInputType,
            focusedPwd = liveSnap.focusedPassword || cachedFocusedPassword,
            secureFlag = cachedHasSecureFlag || cachedScreenshotError == ERROR_TAKE_SCREENSHOT_SECURE_WINDOW,
            screenshotErr = cachedScreenshotError,
        )
        val plan = ScreenSendPlanner.plan(
            mode = panelMode,
            hasImage = hasImage,
            hasSafeSummary = cachedSummary.isNotBlank(),
            imageContext = gateCtx,
            nowMs = now,
            lastNetworkSendAtMs = lastNetworkSendAtMs,
            cooldownUntilMs = cooldownUntilMs,
            forceTextFromScreen = forceTextFromScreen,
        )
        if (!plan.allowed) {
            val msg = conciseMessageFor(plan.code, plan.message)
            statusView?.text = msg
            statusView?.setTextColor(Color.rgb(255, 145, 135))
            writeDiag("network_blocked", plan.code, 0, 0, null, 0L, plan.kind)
            return
        }

        val prefs = AppPrefs.defaultInstance().screenAssist
        val providerId = AiProviderId.fromWire(prefs.provider.getValue())
        val ep = ProviderEndpointResolver.resolve(this, providerId, vision = plan.kind == ScreenSendKind.IMAGE_WITH_CONTEXT)
        val apiKey = ep.apiKey
        if (apiKey.isNullOrBlank()) {
            statusView?.text = "未配置 ${providerId.displayName} API Key"
            statusView?.setTextColor(Color.rgb(255, 195, 100))
            writeDiag("network_blocked", "missing_api_key", 0, 0, null, 0L, plan.kind)
            return
        }

        val imageBytes = if (plan.attachImage) cachedJpegBytes else null
        val charCount = if (plan.includeSummaryInPrompt) cachedSummary.length else questionEdit?.text?.length ?: 0
        val userText = ScreenSendPlanner.userPromptFor(
            plan.kind,
            if (plan.includeSummaryInPrompt) cachedSummary else "",
            questionEdit?.text?.toString().orEmpty(),
        )
        val images = if (imageBytes != null) {
            listOf(AiImagePart("image/jpeg", Base64.encodeToString(imageBytes, Base64.NO_WRAP)))
        } else {
            emptyList()
        }

        lastNetworkSendAtMs = now
        sendButton?.isEnabled = false
        sendButton?.alpha = 0.4f
        fallbackView?.isEnabled = false
        statusView?.text = "发送中…"
        statusView?.setTextColor(Color.rgb(255, 220, 130))
        writeDiag("sending", "in_flight", charCount, imageBytes?.size ?: 0, null, 0L, plan.kind)

        val provider: AiChatProvider = providers.getOrPut(providerId) { AiProviders.create(providerId) }
        inFlightJob = serviceScope.launch {
            val startedAt = System.currentTimeMillis()
            try {
                val res = provider.completeText(
                    baseUrl = ep.baseUrl,
                    apiKey = apiKey,
                    request = AiChatRequest(
                        model = ep.model,
                        systemPrompt = ScreenSendPlanner.systemPromptFor(plan.kind),
                        userText = userText,
                        images = images,
                        reasoningEffort = "low",
                    ),
                )
                fallbackView?.isEnabled = true
                when (res) {
                    is AiCallResult.Success -> {
                        lastResultText = res.text
                        statusView?.text = "已完成"
                        statusView?.setTextColor(Color.rgb(123, 227, 168))
                        resultView?.text = res.text
                        resultView?.visibility = View.VISIBLE
                        copyButton?.isEnabled = true
                        copyButton?.alpha = 1f
                        writeDiag("success", "ok", charCount, imageBytes?.size ?: 0, res.httpStatus, res.elapsedMs, plan.kind)
                    }

                    is AiCallResult.Failure -> {
                        val friendly = NetworkErrorSupport.userFacingMessage(res.errorType, res.message, isVpnActive())
                        val isNet = NetworkErrorSupport.isNetworkOrDnsError(res.errorType, res.message)
                        statusView?.text = if (isNet) "网络/DNS连接失败，请重试" else "调用失败"
                        statusView?.setTextColor(Color.rgb(255, 145, 135))
                        lastResultText = friendly
                        resultView?.text = friendly
                        resultView?.visibility = View.VISIBLE
                        sendButton?.isEnabled = true
                        sendButton?.alpha = 1f
                        writeDiag("error", res.errorType, charCount, imageBytes?.size ?: 0, res.httpStatus, System.currentTimeMillis() - startedAt, plan.kind)
                    }
                }
            } catch (e: CancellationException) {
                writeDiag("cancelled_discarded", "job_cancelled", 0, 0, null, 0L, plan.kind)
                throw e
            } catch (e: Exception) {
                fallbackView?.isEnabled = true
                sendButton?.isEnabled = true
                sendButton?.alpha = 1f
                statusView?.text = "网络异常，请重试"
                statusView?.setTextColor(Color.rgb(255, 145, 135))
                writeDiag("error", e.javaClass.simpleName, charCount, imageBytes?.size ?: 0, null, System.currentTimeMillis() - startedAt, plan.kind)
            }
        }
    }

    private fun isVpnActive(): Boolean = runCatching {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) == true
    }.getOrDefault(false)

    private fun copyResult() {
        if (lastResultText.isBlank()) return
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(android.content.ClipData.newPlainText("screen_assist_result", lastResultText))
        statusView?.text = "已复制"
        statusView?.setTextColor(Color.rgb(123, 227, 168))
        writeDiag("result_copied", "copied_only", lastResultText.length, 0, null, 0L, currentPlan?.kind ?: ScreenSendKind.TEXT_ONLY_USER)
    }

    private fun hasCachedImage(): Boolean = (cachedJpegBytes?.size ?: 0) > 0

    private fun scaleDown(src: Bitmap, maxEdge: Int): Bitmap {
        val w = src.width
        val h = src.height
        val longEdge = maxOf(w, h)
        if (longEdge <= maxEdge) return src
        val ratio = maxEdge.toFloat() / longEdge
        return Bitmap.createScaledBitmap(src, (w * ratio).toInt(), (h * ratio).toInt(), true)
    }

    private fun writeDiag(state: String, reasonCode: String, charCount: Int, imageBytes: Int, httpStatus: Int?, elapsedMs: Long, kind: ScreenSendKind = ScreenSendKind.IMAGE_WITH_CONTEXT) {
        runCatching {
            val obj = JsonObject(
                mapOf(
                    "state" to JsonPrimitive(state),
                    "reason_code" to JsonPrimitive(reasonCode),
                    "char_count" to JsonPrimitive(charCount),
                    "image_bytes" to JsonPrimitive(imageBytes),
                    "http_status" to (httpStatus?.let { JsonPrimitive(it) } ?: JsonNull),
                    "elapsed_ms" to JsonPrimitive(elapsedMs),
                    "send_kind" to JsonPrimitive(kind.name),
                    "mode" to JsonPrimitive(panelMode.name),
                    "updated_at_ms" to JsonPrimitive(System.currentTimeMillis()),
                ),
            )
            File(filesDir, DIAG_FILE).writeText(obj.toString(), Charsets.UTF_8)
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    companion object {
        const val DIAG_FILE = "screen_assist_diag.json"

        @Volatile
        var instance: ScreenAssistAccessibilityService? = null
            private set
    }
}
