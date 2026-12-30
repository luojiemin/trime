/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.screenassist

import android.accessibilityservice.AccessibilityService
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.util.Base64
import android.view.Gravity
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
import androidx.core.content.ContextCompat
import com.osfans.trime.data.prefs.AppPrefs
import com.osfans.trime.ime.ai.KimiStreamEvent
import com.osfans.trime.ime.ai.provider.AiCallResult
import com.osfans.trime.ime.ai.provider.AiChatProvider
import com.osfans.trime.ime.ai.provider.AiChatRequest
import com.osfans.trime.ime.ai.provider.AiImagePart
import com.osfans.trime.ime.ai.provider.AiProviderId
import com.osfans.trime.ime.ai.provider.AiProviders
import com.osfans.trime.ime.ai.provider.ProviderEndpointResolver
import com.osfans.trime.ime.ai.provider.completeText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.ArrayDeque
import java.util.concurrent.Executor

/**
 * Read-only screen assistant accessibility service.
 * - Default off; no gesture/click capability declared or used.
 * - Bubble uses TYPE_ACCESSIBILITY_OVERLAY (no SYSTEM_ALERT_WINDOW needed) and FLAG_NOT_FOCUSABLE.
 * - Captures a single snapshot only on explicit bubble click; local preview shown before any network send.
 * - Hard safety gates run before network; telemetry records ONLY state/reason/char counts/bytes/http/elapsed time.
 */
class ScreenAssistAccessibilityService : AccessibilityService() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val windowManager: WindowManager by lazy { getSystemService(Context.WINDOW_SERVICE) as WindowManager }
    private val mainExecutor = Executor { r -> mainHandler.post(r) }

    private var bubbleView: View? = null
    private var panelView: View? = null
    private var statusView: TextView? = null
    private var infoView: TextView? = null
    private var resultView: TextView? = null
    private var questionEdit: EditText? = null
    private var thumbView: ImageView? = null
    private var confirmBtn: Button? = null
    private var copyBtn: Button? = null

    private var inFlightJob: Job? = null
    private var captureSeq: Long = 0L
    private var lastCaptureAtMs = 0L
    private var lastNetworkSendAtMs = 0L
    private var cooldownUntilMs = 0L

    private var cachedSummary = ""
    private var cachedJpegBytes: ByteArray? = null
    private var cachedPkg = ""
    private var cachedInputType = 0
    private var cachedFocusedPassword = false
    private var cachedHasSecureFlag = false
    private var cachedScreenshotError: Int? = null
    private var lastResultText = ""

    private val prefChangeListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == AppPrefs.ScreenAssist.ENABLED) {
            mainHandler.post { updateBubbleVisibility() }
        }
    }

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        preferenceManagerShared().registerOnSharedPreferenceChangeListener(prefChangeListener)
        updateBubbleVisibility()
        writeDiag("service_connected", "ok", 0, 0, null, 0L)
    }

    private fun preferenceManagerShared(): android.content.SharedPreferences = androidx.preference.PreferenceManager.getDefaultSharedPreferences(this)

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val pkg = event.packageName?.toString()
            if (panelView != null && !pkg.isNullOrBlank() && pkg != cachedPkg && pkg != packageName) {
                closePanel(discard = true, reason = "window_changed_cancel")
            }
        }
    }

    override fun onInterrupt() {
        closePanel(discard = true, reason = "interrupted")
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        cleanupViewsAndScopeState()
        preferenceManagerShared().unregisterOnSharedPreferenceChangeListener(prefChangeListener)
        if (instance === this) instance = null
        writeDiag("service_unbound", "accessibility_unavailable", 0, 0, null, 0L)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        cleanupViewsAndScopeState()
        serviceScope.cancel()
        if (instance === this) instance = null
        super.onDestroy()
    }

    private fun cleanupViewsAndScopeState() {
        captureSeq++
        inFlightJob?.cancel()
        inFlightJob = null
        removePanelView()
        removeBubbleView()
        clearCachedData()
    }

    private fun updateBubbleVisibility() {
        val enabled = AppPrefs.defaultInstance().screenAssist.enabled.getValue()
        if (!enabled) {
            removeBubbleView()
            return
        }
        if (bubbleView != null) return
        val size = dp(46)
        val b = TextView(this).apply {
            text = "屏AI"
            textSize = 12f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.argb(220, 32, 96, 180))
            }
            setOnClickListener { onBubbleClicked() }
        }
        val lp = WindowManager.LayoutParams(
            size,
            size,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            android.graphics.PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = dp(8)
            y = dp(240)
        }
        runCatching {
            windowManager.addView(b, lp)
            bubbleView = b
        }
    }

    private fun removeBubbleView() {
        bubbleView?.let { v -> runCatching { windowManager.removeViewImmediate(v) } }
        bubbleView = null
    }

    private fun removePanelView() {
        panelView?.let { v -> runCatching { windowManager.removeViewImmediate(v) } }
        panelView = null
        statusView = null
        infoView = null
        resultView = null
        questionEdit = null
        thumbView = null
        confirmBtn = null
        copyBtn = null
    }

    private fun clearCachedData() {
        cachedJpegBytes = null
        cachedSummary = ""
        thumbView?.setImageDrawable(null)
    }

    private fun closePanel(discard: Boolean, reason: String) {
        captureSeq++
        inFlightJob?.cancel()
        inFlightJob = null
        val oldCharCount = cachedSummary.length
        val oldImgBytes = cachedJpegBytes?.size ?: 0
        clearCachedData()
        removePanelView()
        writeDiag(if (discard) "cancelled_discarded" else "closed", reason, if (discard) 0 else oldCharCount, if (discard) 0 else oldImgBytes, null, 0L)
    }

    private data class NodeSnapshot(
        val summary: String,
        val pkg: String,
        val inputType: Int,
        val focusedPassword: Boolean,
        val accessible: Boolean,
    )

    private fun readActiveAppWindow(): NodeSnapshot {
        val appWin: AccessibilityWindowInfo? = windows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isActive }
            ?: windows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
        val root = appWin?.root ?: rootInActiveWindow
        if (root == null) return NodeSnapshot("", "", 0, false, false)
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
        return NodeSnapshot(out.toString().take(9000), rootPkg, inputType, focusedPwd, true)
    }

    private fun buildGateContext(pkg: String, inputType: Int, focusedPwd: Boolean, secureFlag: Boolean, screenshotErr: Int?): ScreenSafetyGate.ContextSnapshot {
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

    private fun onBubbleClicked() {
        val seq = ++captureSeq
        val now = System.currentTimeMillis()
        val snap = readActiveAppWindow()
        cachedPkg = snap.pkg
        cachedInputType = snap.inputType
        cachedFocusedPassword = snap.focusedPassword
        cachedSummary = snap.summary
        cachedJpegBytes = null
        cachedScreenshotError = null
        cachedHasSecureFlag = false
        lastResultText = ""

        val preDecision = ScreenSafetyGate.decide(
            ctx = buildGateContext(snap.pkg, snap.inputType, snap.focusedPassword, false, null),
            nowMs = now,
            lastCaptureAtMs = lastCaptureAtMs,
            cooldownUntilMs = cooldownUntilMs,
            minIntervalMs = 1_200L,
        )
        if (!preDecision.allowed) {
            showPreviewPanel(null, preDecision)
            writeDiag("preview_blocked", preDecision.code, 0, 0, null, 0L)
            return
        }
        lastCaptureAtMs = now

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            cachedHasSecureFlag = false
            val d = ScreenSafetyGate.Decision(false, "screenshot_unsupported_sdk", "当前 Android 版本低于 API 30，不支持 takeScreenshot 截图")
            showPreviewPanel(null, d)
            writeDiag("preview_blocked", d.code, cachedSummary.length, 0, null, 0L)
            return
        }

        takeScreenshot(
            android.view.Display.DEFAULT_DISPLAY,
            mainExecutor,
            object : TakeScreenshotCallback {
                override fun onSuccess(result: ScreenshotResult) {
                    try {
                        val hwBitmap = Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)
                        result.hardwareBuffer.close()
                        if (hwBitmap == null) {
                            onScreenshotProcessed(null, ScreenSafetyGate.SCREENSHOT_ERR_INTERNAL, 0L, seq)
                            return
                        }
                        val argb = hwBitmap.copy(Bitmap.Config.ARGB_8888, false)
                        hwBitmap.recycle()
                        val scaled = scaleDown(argb, 1280)
                        if (scaled !== argb) argb.recycle()
                        val lumSamples = IntArray(32 * 32)
                        for (gy in 0 until 32) {
                            val py = (scaled.height.toLong() * (gy + 0.5) / 32).toInt().coerceIn(0, scaled.height - 1)
                            for (gx in 0 until 32) {
                                val px = (scaled.width.toLong() * (gx + 0.5) / 32).toInt().coerceIn(0, scaled.width - 1)
                                val c = scaled.getPixel(px, py)
                                lumSamples[gy * 32 + gx] = (android.graphics.Color.red(c) + android.graphics.Color.green(c) + android.graphics.Color.blue(c)) / 3
                            }
                        }
                        val uniform = ScreenSafetyGate.isNearBlankOrRedactedLums(lumSamples)
                        if (uniform) {
                            scaled.recycle()
                            onBlankOrRedactedFrame(seq, System.currentTimeMillis() - lastCaptureAtMs)
                        } else {
                            val bos = ByteArrayOutputStream()
                            scaled.compress(Bitmap.CompressFormat.JPEG, 80, bos)
                            val bytes = bos.toByteArray()
                            scaled.recycle()
                            onScreenshotProcessed(bytes, null, System.currentTimeMillis() - lastCaptureAtMs, seq)
                        }
                    } catch (e: Exception) {
                        onScreenshotProcessed(null, ScreenSafetyGate.SCREENSHOT_ERR_INTERNAL, 0L, seq)
                    }
                }

                override fun onFailure(errorCode: Int) {
                    if (seq != captureSeq) return
                    if (errorCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
                        cooldownUntilMs = System.currentTimeMillis() + ScreenSafetyGate.INTERVAL_SHORT_COOLDOWN_MS
                    }
                    onScreenshotProcessed(null, errorCode, 0L, seq)
                }
            },
        )
    }

    private fun scaleDown(src: Bitmap, maxEdge: Int): Bitmap {
        val w = src.width
        val h = src.height
        val longEdge = maxOf(w, h)
        if (longEdge <= maxEdge) return src
        val ratio = maxEdge.toFloat() / longEdge
        return Bitmap.createScaledBitmap(src, (w * ratio).toInt(), (h * ratio).toInt(), true)
    }

    private fun onBlankOrRedactedFrame(seq: Long, durationMs: Long) {
        if (seq != captureSeq) return
        cachedJpegBytes = null
        cachedHasSecureFlag = true
        val decision = ScreenSafetyGate.Decision(
            false,
            "flag_secure",
            "截屏返回全黑/纯色空帧（部分 ROM 对 FLAG_SECURE 窗口不报错而直接给黑帧），已按 FLAG_SECURE 安全策略拦截，未保留图片且禁止外发",
        )
        showPreviewPanel(null, decision)
        writeDiag("preview_blocked", "flag_secure", cachedSummary.length, 0, null, durationMs)
    }

    private fun onScreenshotProcessed(jpeg: ByteArray?, errorCode: Int?, durationMs: Long, seq: Long) {
        if (seq != captureSeq) return
        cachedJpegBytes = jpeg
        cachedScreenshotError = errorCode
        val decision = ScreenSafetyGate.decide(
            ctx = buildGateContext(cachedPkg, cachedInputType, cachedFocusedPassword, false, errorCode),
            nowMs = System.currentTimeMillis(),
            lastCaptureAtMs = lastCaptureAtMs,
            cooldownUntilMs = cooldownUntilMs,
            minIntervalMs = 0L,
        )
        showPreviewPanel(jpeg, decision)
        writeDiag(if (decision.allowed) "local_preview_ready" else "preview_blocked", decision.code, cachedSummary.length, jpeg?.size ?: 0, null, durationMs)
    }

    private fun showPreviewPanel(jpeg: ByteArray?, decision: ScreenSafetyGate.Decision) {
        inFlightJob?.cancel()
        inFlightJob = null
        removePanelView()

        val density = resources.displayMetrics.density
        val screenW = resources.displayMetrics.widthPixels
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.argb(248, 28, 30, 34))
                cornerRadius = dp(14).toFloat()
            }
        }
        val title = TextView(this).apply {
            text = "屏幕助手预览（本地预览 · 尚未发送）"
            textSize = 16f
            setTextColor(Color.WHITE)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        root.addView(title, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        val st = TextView(this).apply {
            textSize = 12f
            setTextColor(if (decision.allowed) Color.rgb(140, 230, 160) else Color.rgb(255, 120, 110))
            text = decision.message
        }
        statusView = st
        root.addView(st, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) })

        val info = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.LTGRAY)
            text = "目标包：${cachedPkg.ifBlank { "未知" }} · 摘要字符数：${cachedSummary.length} · 截图字节数：${jpeg?.size ?: 0}\n仅本地预览，确认后才发模型；日志只记状态/字数/字节数/耗时。"
        }
        infoView = info
        root.addView(info)

        val rowThumbAndText = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val iv = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        thumbView = iv
        rowThumbAndText.addView(iv, LinearLayout.LayoutParams(dp(110), dp(150)).apply { rightMargin = dp(8) })
        val textPreview = TextView(this).apply {
            textSize = 11f
            setTextColor(Color.LTGRAY)
            text = "节点摘要预览（密码节点已剔除）：\n${cachedSummary.take(220).ifBlank { "（无可读非密码文本）" }}"
        }
        rowThumbAndText.addView(textPreview, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(rowThumbAndText)

        val qe = EditText(this).apply {
            setText("请读出图中这串大写字母和数字代号，并简要说明")
            textSize = 13f
            setTextColor(Color.BLACK)
            setBackgroundColor(Color.rgb(238, 240, 244))
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }
        questionEdit = qe
        root.addView(qe, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) })

        val btns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun mkBtn(label: String, onClick: () -> Unit): Button = Button(this).apply {
            text = label
            textSize = 12f
            isAllCaps = false
            setOnClickListener { onClick() }
        }
        val confirm = mkBtn("确认发送") { confirmSendToAi() }
        val cancel = mkBtn("取消丢弃") { closePanel(discard = true, reason = "user_cancel") }
        val copy = mkBtn("复制结果") { copyResult() }
        confirm.isEnabled = decision.allowed
        copy.isEnabled = false
        confirmBtn = confirm
        copyBtn = copy
        btns.addView(confirm, LinearLayout.LayoutParams(0, dp(42), 1.2f).apply { rightMargin = dp(4) })
        btns.addView(cancel, LinearLayout.LayoutParams(0, dp(42), 1f).apply { rightMargin = dp(4) })
        btns.addView(copy, LinearLayout.LayoutParams(0, dp(42), 1f))
        root.addView(btns, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) })

        val resultTv = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.WHITE)
            text = "结果区（模型回复仅显示在此，不自动点击或回填其他应用）"
        }
        resultView = resultTv
        root.addView(resultTv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })

        val scroller = ScrollView(this).apply { addView(root) }
        val panelW = (screenW - dp(20)).coerceAtMost(dp(520))
        val panelH = (resources.displayMetrics.heightPixels * 0.62f).toInt().coerceAtLeast(dp(360))
        val lp = WindowManager.LayoutParams(
            panelW,
            panelH,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM,
            android.graphics.PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(24)
        }
        runCatching {
            windowManager.addView(scroller, lp)
            panelView = scroller
        }
        if (jpeg != null) {
            runCatching {
                val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = 2 }
                val b = android.graphics.BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts)
                iv.setImageBitmap(b)
            }
        }
    }

    private fun confirmSendToAi() {
        val bytes = cachedJpegBytes
        val now = System.currentTimeMillis()
        // Re-verify live window focus/password state right before network.
        val liveSnap = readActiveAppWindow()
        val hasSecure = cachedHasSecureFlag || cachedScreenshotError == ERROR_TAKE_SCREENSHOT_SECURE_WINDOW
        val decision = ScreenSafetyGate.decide(
            ctx = buildGateContext(
                pkg = if (cachedPkg.isNotBlank()) cachedPkg else liveSnap.pkg,
                inputType = if (liveSnap.inputType != 0) liveSnap.inputType else cachedInputType,
                focusedPwd = liveSnap.focusedPassword || cachedFocusedPassword,
                secureFlag = hasSecure,
                screenshotErr = cachedScreenshotError,
            ),
            nowMs = now,
            lastCaptureAtMs = lastNetworkSendAtMs,
            cooldownUntilMs = cooldownUntilMs,
            minIntervalMs = ScreenSafetyGate.MIN_CAPTURE_INTERVAL_MS,
        )
        if (!decision.allowed) {
            statusView?.text = "已拦截（未联网）：${decision.message}"
            statusView?.setTextColor(Color.rgb(255, 110, 100))
            confirmBtn?.isEnabled = false
            writeDiag("network_blocked", decision.code, cachedSummary.length, bytes?.size ?: 0, null, 0L)
            return
        }
        if (bytes == null || bytes.isEmpty()) {
            statusView?.text = "无有效截图，未发起网络请求"
            statusView?.setTextColor(Color.rgb(255, 110, 100))
            confirmBtn?.isEnabled = false
            writeDiag("network_blocked", "no_screenshot", cachedSummary.length, 0, null, 0L)
            return
        }
        val prefs = AppPrefs.defaultInstance().screenAssist
        val providerId = AiProviderId.fromWire(prefs.provider.getValue())
        val ep = ProviderEndpointResolver.resolve(this, providerId, vision = true)
        val apiKey = ep.apiKey
        if (apiKey.isNullOrBlank()) {
            statusView?.text = "尚未配置 ${providerId.displayName} API Key，未发起网络请求。请在 Kimi AI settings 填写对应 Key。"
            statusView?.setTextColor(Color.rgb(255, 190, 80))
            writeDiag("network_blocked", "missing_api_key", cachedSummary.length, bytes.size, null, 0L)
            return
        }

        lastNetworkSendAtMs = now
        confirmBtn?.isEnabled = false
        statusView?.text = "正在发送截图（${bytes.size} B）与脱敏摘要到 ${providerId.displayName}…"
        statusView?.setTextColor(Color.YELLOW)
        resultView?.text = ""
        val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
        val userPayload = ScreenPromptBuilder.buildUserPayload(cachedSummary, questionEdit?.text?.toString().orEmpty())
        val charCount = cachedSummary.length
        val provider: AiChatProvider = providers.getOrPut(providerId) { AiProviders.create(providerId) }
        writeDiag("sending", "in_flight", charCount, bytes.size, null, 0L)

        inFlightJob = serviceScope.launch {
            val startedAt = System.currentTimeMillis()
            try {
                val res = provider.completeText(
                    baseUrl = ep.baseUrl,
                    apiKey = apiKey,
                    request = AiChatRequest(
                        model = ep.model,
                        systemPrompt = ScreenPromptBuilder.SYSTEM_PROMPT,
                        userText = userPayload,
                        images = listOf(AiImagePart("image/jpeg", b64)),
                        reasoningEffort = "low",
                    ),
                )
                when (res) {
                    is AiCallResult.Success -> {
                        lastResultText = res.text
                        resultView?.text = "AI 回复（仅人工复制，不自动回填）：\n${res.text}"
                        statusView?.text = "已完成 · HTTP ${res.httpStatus} · model=${res.model ?: ep.model} · 耗时 ${res.elapsedMs}ms"
                        statusView?.setTextColor(Color.rgb(140, 230, 160))
                        copyBtn?.isEnabled = true
                        writeDiag("success", "ok", charCount, bytes.size, res.httpStatus, res.elapsedMs)
                    }

                    is AiCallResult.Failure -> {
                        resultView?.text = "调用失败（${res.errorType}）：${res.message.take(240)}\nHTTP ${res.httpStatus ?: "-"}"
                        statusView?.text = "失败 · 耗时 ${System.currentTimeMillis() - startedAt}ms · 未自动回填"
                        statusView?.setTextColor(Color.rgb(255, 120, 110))
                        writeDiag("error", res.errorType, charCount, bytes.size, res.httpStatus, System.currentTimeMillis() - startedAt)
                    }
                }
            } catch (e: CancellationException) {
                writeDiag("cancelled_discarded", "job_cancelled", 0, 0, null, 0L)
                throw e
            } catch (e: Exception) {
                statusView?.text = "请求异常：${e.javaClass.simpleName}"
                statusView?.setTextColor(Color.rgb(255, 120, 110))
                writeDiag("error", e.javaClass.simpleName, charCount, bytes.size, null, 0L)
            }
        }
    }

    private fun copyResult() {
        if (lastResultText.isBlank()) return
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(android.content.ClipData.newPlainText("screen_assist_result", lastResultText))
        statusView?.text = "已复制结果到剪贴板（未回填任何输入框）"
        writeDiag("result_copied", "copied_only", lastResultText.length, 0, null, 0L)
    }

    private val providers = mutableMapOf<AiProviderId, AiChatProvider>()

    private fun writeDiag(state: String, reasonCode: String, charCount: Int, imageBytes: Int, httpStatus: Int?, elapsedMs: Long) {
        runCatching {
            val obj = JsonObject(
                mapOf(
                    "state" to JsonPrimitive(state),
                    "reason_code" to JsonPrimitive(reasonCode),
                    "char_count" to JsonPrimitive(charCount),
                    "image_bytes" to JsonPrimitive(imageBytes),
                    "http_status" to (httpStatus?.let { JsonPrimitive(it) } ?: kotlinx.serialization.json.JsonNull),
                    "elapsed_ms" to JsonPrimitive(elapsedMs),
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
