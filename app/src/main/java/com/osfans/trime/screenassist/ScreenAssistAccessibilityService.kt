/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.screenassist

import android.accessibilityservice.AccessibilityService
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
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
import com.osfans.trime.ime.floating.FloatingImeState
import com.osfans.trime.ime.floating.PolicyRect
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
import kotlin.math.roundToInt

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
    private var cancelButton: Button? = null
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

    private var promptSession: PromptSessionState = PromptSessionState()
    private var panelLp: WindowManager.LayoutParams? = null
    private var panelBaseFlags: Int = 0
    private var panelBounds: PolicyRect? = null
    private var lastImeVisibleForPanel = false
    private var promptEditEnteredAtMs = 0L
    private var promptKeyboardReadyToHideExit = false
    private var activeEditSessionSeq = -1L
    private var promptHideRunnable: Runnable? = null
    private var showKeyboardRetryCount = 0
    private var bridgeListenerRegistered = false

    private var bubbleCollapsed = false
    private var bubbleSide = BubbleDockPolicy.SIDE_NONE

    private val inputMethodManager: InputMethodManager by lazy { getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager }

    private val showKeyboardRunnable: Runnable by lazy {
        Runnable {
            val qe = questionEdit ?: return@Runnable
            if (panelView == null || !promptSession.editing) return@Runnable
            qe.requestFocus()
            inputMethodManager.showSoftInput(qe, InputMethodManager.SHOW_IMPLICIT)
            if (!FloatingImeState.keyboardVisible && showKeyboardRetryCount < 3) {
                showKeyboardRetryCount++
                mainHandler.postDelayed(showKeyboardRunnable, 260L)
            }
        }
    }

    private val panelRelayoutRunnable = Runnable { updatePanelPositionForKeyboard() }
    private val idleBubbleRunnable = Runnable { runIdleBubbleCollapse() }

    private val imeBridgeListener: () -> Unit = {
        mainHandler.post(Runnable { onImeBridgeChanged() })
    }

    private val providers = mutableMapOf<AiProviderId, AiChatProvider>()
    private val prefChangeListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when (key) {
            AppPrefs.ScreenAssist.ENABLED -> mainHandler.post { updateBubbleVisibility() }
            AppPrefs.ScreenAssist.BUBBLE_EXPOSE -> mainHandler.post { refreshBubbleLayout() }
            AppPrefs.ScreenAssist.BUBBLE_IDLE_COLLAPSE -> mainHandler.post { scheduleBubbleIdleCollapse() }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        val p = AppPrefs.defaultInstance().screenAssist
        bubbleCollapsed = p.bubbleCollapsed.getValue()
        bubbleSide = p.bubbleSide.getValue()
        preferenceManagerShared().registerOnSharedPreferenceChangeListener(prefChangeListener)
        if (!bridgeListenerRegistered) {
            FloatingImeState.addListener(imeBridgeListener)
            bridgeListenerRegistered = true
        }
        updateBubbleVisibility()
        writeDiag("service_connected", "ok", 0, 0, null, 0L)
    }

    private fun preferenceManagerShared() = PreferenceManager.getDefaultSharedPreferences(this)

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val pkg = event.packageName?.toString()
            if (panelView != null && !pkg.isNullOrBlank() && pkg != cachedPkg && pkg != packageName && pkg != "com.android.systemui") {
                val activeApp = activeApplicationPackage()
                if (activeApp != null && activeApp != cachedPkg && activeApp != packageName) {
                    closePanel(discard = true, reason = "window_changed_cancel")
                }
            }
        }
    }

    private fun activeApplicationPackage(): String? {
        val win = windows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isActive } ?: return null
        val root = win.root ?: return null
        return try {
            root.packageName?.toString()
        } finally {
            runCatching { root.recycle() }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        mainHandler.post {
            refreshBubbleLayout(correctRotation = true)
            updatePanelPositionForKeyboard()
            if (panelView != null && promptSession.editing) {
                scheduleShowKeyboardOnPrompt()
            }
        }
    }

    override fun onInterrupt() = closePanel(discard = true, reason = "interrupted")

    override fun onUnbind(intent: Intent?): Boolean {
        cleanupViewsAndState()
        preferenceManagerShared().unregisterOnSharedPreferenceChangeListener(prefChangeListener)
        if (bridgeListenerRegistered) {
            FloatingImeState.removeListener(imeBridgeListener)
            bridgeListenerRegistered = false
        }
        if (instance === this) instance = null
        writeDiag("service_unbound", "accessibility_unavailable", 0, 0, null, 0L)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        cleanupViewsAndState()
        if (bridgeListenerRegistered) {
            FloatingImeState.removeListener(imeBridgeListener)
            bridgeListenerRegistered = false
        }
        serviceScope.cancel()
        if (instance === this) instance = null
        super.onDestroy()
    }

    private fun cleanupViewsAndState() {
        mainHandler.removeCallbacks(idleBubbleRunnable)
        mainHandler.removeCallbacks(showKeyboardRunnable)
        mainHandler.removeCallbacks(panelRelayoutRunnable)
        captureSeq++
        inFlightJob?.cancel()
        inFlightJob = null
        promptSession = PromptSessionReducer.closed(promptSession)
        FloatingImeState.setScreenAssistSession(false, false)
        removePanelView()
        removeBubbleView()
        clearCachedData()
    }

    private fun displaySizePx(): Pair<Int, Int> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        val b = windowManager.maximumWindowMetrics.bounds
        b.width() to b.height()
    } else {
        resources.displayMetrics.widthPixels to resources.displayMetrics.heightPixels
    }

    private fun bubbleSizePx(): Int = dp(48)

    private fun bubbleVisibleW(): Int = BubbleDockPolicy.visibleWidth(bubbleSizePx(), AppPrefs.defaultInstance().screenAssist.bubbleExpose.getValue())

    private fun bubbleMinTop(): Int = dp(36)

    private fun bubbleBottomMargin(): Int = dp(44)

    private fun updateBubbleVisibility() {
        if (!AppPrefs.defaultInstance().screenAssist.enabled.getValue()) {
            removeBubbleView()
            return
        }
        if (bubbleView != null) return
        val size = bubbleSizePx()
        val (screenW, screenH) = displaySizePx()
        val prefs = AppPrefs.defaultInstance().screenAssist
        val savedX = prefs.bubbleX.getValue()
        val initial = if (savedX < 0) {
            BubbleDockPolicy.BubblePlacement(screenW - size - dp(10), dp(230), BubbleDockPolicy.SIDE_NONE, false)
        } else {
            val rawSide = prefs.bubbleSide.getValue()
            val side = if (prefs.bubbleCollapsed.getValue() && rawSide != BubbleDockPolicy.SIDE_LEFT && rawSide != BubbleDockPolicy.SIDE_RIGHT) {
                if (savedX + size / 2 < screenW / 2) BubbleDockPolicy.SIDE_LEFT else BubbleDockPolicy.SIDE_RIGHT
            } else {
                rawSide
            }
            BubbleDockPolicy.BubblePlacement(savedX, prefs.bubbleY.getValue(), side, prefs.bubbleCollapsed.getValue())
        }
        val placement = BubbleDockPolicy.correctForDisplay(initial, size, bubbleVisibleW(), screenW, screenH, bubbleMinTop(), bubbleBottomMargin())
        bubbleCollapsed = placement.collapsed
        bubbleSide = placement.side

        val circleBg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.rgb(28, 30, 38))
            setStroke(dp(1), Color.rgb(110, 128, 255))
        }
        val iv = ImageView(this).apply {
            setImageResource(R.drawable.ic_ai_sparkle)
            background = circleBg
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(9), dp(9), dp(9), dp(9))
            contentDescription = bubbleContentDescription()
            elevation = dp(4).toFloat()
        }
        val lp = WindowManager.LayoutParams(
            size,
            size,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            android.graphics.PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = placement.x
            y = placement.y
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) setFitInsetsTypes(0)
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
                    mainHandler.removeCallbacks(idleBubbleRunnable)
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    startLpX = params.x
                    startLpY = params.y
                    moved = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val (scrW, scrH) = displaySizePx()
                    val dx = ev.rawX - downRawX
                    val dy = ev.rawY - downRawY
                    if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
                        if (!moved && bubbleCollapsed) {
                            expandBubble(updateLayout = false)
                            params.x = BubbleDockPolicy.dockedX(bubbleSide, size, bubbleVisibleW(), scrW, false, params.x)
                            runCatching { windowManager.updateViewLayout(v, params) }
                            startLpX = params.x
                            startLpY = params.y
                            downRawX = ev.rawX
                            downRawY = ev.rawY
                            moved = true
                            return@setOnTouchListener true
                        }
                        moved = true
                    }
                    if (moved) {
                        val nextX = (startLpX + dx).toInt().coerceIn(0, (scrW - size).coerceAtLeast(0))
                        val nextY = BubbleDockPolicy.clampY((startLpY + dy).toInt(), size, scrH, bubbleMinTop(), bubbleBottomMargin())
                        params.x = nextX
                        params.y = nextY
                        runCatching { windowManager.updateViewLayout(v, params) }
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        v.performClick()
                    } else {
                        applyBubbleDragRelease(params)
                    }
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    persistBubblePlacement()
                    scheduleBubbleIdleCollapse()
                    true
                }

                else -> false
            }
        }
        iv.setOnClickListener { onBubblePrimaryClick() }
        runCatching {
            windowManager.addView(iv, lp)
            bubbleView = iv
            bubbleLp = lp
            persistBubblePlacement()
            scheduleBubbleIdleCollapse()
        }
    }

    private fun bubbleContentDescription(): String = if (bubbleCollapsed) "屏幕助手悬浮球（已收缩，点按展开）" else "屏幕助手悬浮球"

    private fun onBubblePrimaryClick() {
        if (BubbleDockPolicy.onExpandedClick(bubbleCollapsed) == "expand") {
            expandBubble(updateLayout = true)
            writeDiag("bubble_expanded", "tap_expand", 0, 0, null, 0L)
        } else {
            onBubbleTapped()
        }
        scheduleBubbleIdleCollapse()
    }

    private fun applyBubbleDragRelease(params: WindowManager.LayoutParams) {
        val (screenW, screenH) = displaySizePx()
        val size = bubbleSizePx()
        val r = BubbleDockPolicy.onDragRelease(
            params.x,
            params.y,
            size,
            bubbleVisibleW(),
            screenW,
            screenH,
            bubbleMinTop(),
            bubbleBottomMargin(),
            dp(28),
        )
        bubbleCollapsed = r.collapsed
        bubbleSide = r.side
        params.x = r.x
        params.y = r.y
        bubbleView?.contentDescription = bubbleContentDescription()
        bubbleView?.let { runCatching { windowManager.updateViewLayout(it, params) } }
        persistBubblePlacement()
        writeDiag(if (r.collapsed) "bubble_docked" else "bubble_moved", "drag", r.x, r.y, null, 0L)
        scheduleBubbleIdleCollapse()
    }

    private fun expandBubble(updateLayout: Boolean = true) {
        val (screenW, screenH) = displaySizePx()
        val size = bubbleSizePx()
        val lp = bubbleLp ?: return
        val corrected = BubbleDockPolicy.correctForDisplay(
            BubbleDockPolicy.BubblePlacement(lp.x, lp.y, bubbleSide, false),
            size,
            bubbleVisibleW(),
            screenW,
            screenH,
            bubbleMinTop(),
            bubbleBottomMargin(),
        )
        bubbleCollapsed = false
        lp.x = corrected.x
        lp.y = corrected.y
        bubbleView?.contentDescription = bubbleContentDescription()
        if (updateLayout) bubbleView?.let { runCatching { windowManager.updateViewLayout(it, lp) } }
        persistBubblePlacement()
    }

    private fun refreshBubbleLayout(correctRotation: Boolean = false) {
        val v = bubbleView ?: return
        val lp = bubbleLp ?: return
        val (screenW, screenH) = displaySizePx()
        val size = bubbleSizePx()
        lp.width = size
        lp.height = size
        val corrected = BubbleDockPolicy.correctForDisplay(
            BubbleDockPolicy.BubblePlacement(lp.x, lp.y, bubbleSide, bubbleCollapsed),
            size,
            bubbleVisibleW(),
            screenW,
            screenH,
            bubbleMinTop(),
            bubbleBottomMargin(),
        )
        lp.x = corrected.x
        lp.y = corrected.y
        bubbleCollapsed = corrected.collapsed
        bubbleSide = corrected.side
        v.contentDescription = bubbleContentDescription()
        runCatching { windowManager.updateViewLayout(v, lp) }
        persistBubblePlacement()
        scheduleBubbleIdleCollapse()
    }

    private fun persistBubblePlacement() {
        val lp = bubbleLp ?: return
        val p = AppPrefs.defaultInstance().screenAssist
        p.bubbleX.setValue(lp.x)
        p.bubbleY.setValue(lp.y)
        p.bubbleSide.setValue(bubbleSide)
        p.bubbleCollapsed.setValue(bubbleCollapsed)
    }

    private fun scheduleBubbleIdleCollapse() {
        mainHandler.removeCallbacks(idleBubbleRunnable)
        val p = AppPrefs.defaultInstance().screenAssist
        if (p.bubbleIdleCollapse.getValue() && !bubbleCollapsed && bubbleView != null) {
            mainHandler.postDelayed(idleBubbleRunnable, 5_000L)
        }
    }

    private fun runIdleBubbleCollapse() {
        val p = AppPrefs.defaultInstance().screenAssist
        val effectiveState = promptSession.copy(
            phase = if (panelView != null) promptSession.phase else PromptPhase.CLOSED,
            requestInFlight = inFlightJob?.isActive == true || promptSession.requestInFlight,
        )
        if (!p.bubbleIdleCollapse.getValue() || bubbleCollapsed || !PromptSessionReducer.shouldAutoCollapseBubble(effectiveState)) return
        val lp = bubbleLp ?: return
        val (screenW, _) = displaySizePx()
        val size = bubbleSizePx()
        bubbleSide = if (lp.x + size / 2 < screenW / 2) BubbleDockPolicy.SIDE_LEFT else BubbleDockPolicy.SIDE_RIGHT
        refreshBubbleCollapsedNow()
        writeDiag("bubble_idle_collapsed", "idle", bubbleLp?.x ?: 0, bubbleLp?.y ?: 0, null, 0L)
    }

    private fun refreshBubbleCollapsedNow() {
        val lp = bubbleLp ?: return
        val (screenW, screenH) = displaySizePx()
        val corrected = BubbleDockPolicy.correctForDisplay(
            BubbleDockPolicy.BubblePlacement(lp.x, lp.y, bubbleSide, true),
            bubbleSizePx(),
            bubbleVisibleW(),
            screenW,
            screenH,
            bubbleMinTop(),
            bubbleBottomMargin(),
        )
        bubbleCollapsed = true
        lp.x = corrected.x
        lp.y = corrected.y
        bubbleView?.contentDescription = bubbleContentDescription()
        bubbleView?.let { runCatching { windowManager.updateViewLayout(it, lp) } }
        persistBubblePlacement()
    }

    private fun removeBubbleView() {
        mainHandler.removeCallbacks(idleBubbleRunnable)
        bubbleView?.let { runCatching { windowManager.removeViewImmediate(it) } }
        bubbleView = null
        bubbleLp = null
    }

    private fun cancelPromptHideCheck() {
        promptHideRunnable?.let { mainHandler.removeCallbacks(it) }
        promptHideRunnable = null
    }

    private fun removePanelView() {
        cancelPromptHideCheck()
        mainHandler.removeCallbacks(showKeyboardRunnable)
        mainHandler.removeCallbacks(panelRelayoutRunnable)
        panelView?.let {
            ViewCompat.setOnApplyWindowInsetsListener(it, null)
            runCatching { windowManager.removeViewImmediate(it) }
        }
        panelView = null
        panelLp = null
        panelBounds = null
        lastImeVisibleForPanel = false
        promptKeyboardReadyToHideExit = false
        activeEditSessionSeq = -1L
        statusView = null
        resultView = null
        questionEdit = null
        thumbView = null
        sendButton = null
        cancelButton = null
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
        val token = questionEdit?.windowToken ?: panelView?.windowToken
        if (promptSession.editing && token != null) {
            runCatching { inputMethodManager.hideSoftInputFromWindow(token, 0) }
        }
        captureSeq++
        inFlightJob?.cancel()
        inFlightJob = null
        promptSession = PromptSessionReducer.closed(promptSession)
        FloatingImeState.setScreenAssistSession(false, false)
        clearCachedData()
        removePanelView()
        if (discard) writeDiag("cancelled_discarded", reason, 0, 0, null, 0L)
        scheduleBubbleIdleCollapse()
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
        if (panelView != null) {
            bringPanelUp()
            return
        }
        captureScreenForPanel(forceNewCapture = true)
    }

    private fun bringPanelUp() {
        panelLp?.let { lp -> panelView?.let { v -> runCatching { windowManager.updateViewLayout(v, lp) } } }
        updatePanelPositionForKeyboard()
        enterPromptEditing(showKeyboard = true)
    }

    private fun captureScreenForPanel(forceNewCapture: Boolean) {
        val now = SystemClock.elapsedRealtime()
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
            if (panelView == null) showPanelUI() else updatePanelPositionForKeyboard()
            refreshPreviewState()
            enterPromptEditing(showKeyboard = true)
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
            val isRateLimited = preDecision.code.startsWith("rate_limited")
            val plan = ScreenSendPlanner.plan(
                mode = panelMode,
                hasImage = false,
                hasSafeSummary = cachedSummary.isNotBlank(),
                imageContext = buildGateContext(snap.pkg, snap.inputType, snap.focusedPassword, false, null),
                nowMs = now,
                lastNetworkSendAtMs = lastNetworkSendAtMs,
                cooldownUntilMs = cooldownUntilMs,
            )
            currentPlan = plan.copy(
                message = conciseMessageFor(preDecision.code, preDecision.message),
                showTextFallback = if (isRateLimited) false else plan.showTextFallback,
            )
            if (panelView == null) showPanelUI() else updatePanelPositionForKeyboard()
            applyPlanToPanel(currentPlan!!, overrideMsg = conciseMessageFor(preDecision.code, preDecision.message))
            writeDiag("preview_blocked", preDecision.code, 0, 0, null, 0L, plan.kind)
            return
        }
        lastCaptureAtMs = now

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            cachedScreenshotError = ScreenSafetyGate.SCREENSHOT_ERR_NO_ACCESS
            if (panelView == null) showPanelUI() else updatePanelPositionForKeyboard()
            refreshPreviewState()
            return
        }

        val seq = ++captureSeq
        if (panelView == null) showPanelUI()
        applyPlanToPanel(currentPlan ?: ScreenSendPlanner.plan(panelMode, false, cachedSummary.isNotBlank(), currentGateContext(), now, lastNetworkSendAtMs), overrideMsg = "正在生成预览…")
        takeScreenshot(
            android.view.Display.DEFAULT_DISPLAY,
            mainExecutor,
            object : TakeScreenshotCallback {
                override fun onSuccess(result: ScreenshotResult) {
                    val argb = try {
                        val hwBitmap = Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)
                        result.hardwareBuffer.close()
                        if (hwBitmap == null) {
                            onScreenshotResult(null, ScreenSafetyGate.SCREENSHOT_ERR_INTERNAL, 0L, seq)
                            return
                        }
                        hwBitmap.copy(Bitmap.Config.ARGB_8888, false).also { hwBitmap.recycle() }
                    } catch (_: Exception) {
                        runCatching { result.hardwareBuffer.close() }
                        onScreenshotResult(null, ScreenSafetyGate.SCREENSHOT_ERR_INTERNAL, 0L, seq)
                        return
                    }
                    if (argb == null) {
                        onScreenshotResult(null, ScreenSafetyGate.SCREENSHOT_ERR_INTERNAL, 0L, seq)
                        return
                    }
                    val capturedAt = lastCaptureAtMs
                    serviceScope.launch(Dispatchers.Default) {
                        try {
                            val scaled = scaleDown(argb, 1280)
                            if (scaled !== argb) argb.recycle()
                            val sw = scaled.width
                            val sh = scaled.height
                            val pixels = IntArray(sw * sh)
                            scaled.getPixels(pixels, 0, sw, 0, 0, sw, sh)
                            val gridW = (sw / 4).coerceAtLeast(8)
                            val gridH = (sh / 4).coerceAtLeast(8)
                            val lums = IntArray(gridW * gridH)
                            for (gy in 0 until gridH) {
                                val py = (gy * 4).coerceIn(0, sh - 1)
                                val rowOff = py * sw
                                for (gx in 0 until gridW) {
                                    val px = (gx * 4).coerceIn(0, sw - 1)
                                    val c = pixels[rowOff + px]
                                    lums[gy * gridW + gx] = (((c ushr 16) and 0xFF) + ((c ushr 8) and 0xFF) + (c and 0xFF)) / 3
                                }
                            }
                            val stats = ScreenSafetyGate.computeFrameStats(lums, gridW, gridH)
                            if (ScreenSafetyGate.isBlackOrRedactedFrame(stats)) {
                                scaled.recycle()
                                mainHandler.post { onBlackOrRedactedFrame(seq, SystemClock.elapsedRealtime() - capturedAt) }
                            } else {
                                val thumb = Bitmap.createScaledBitmap(scaled, (sw * 180 / sh).coerceAtLeast(40), 180, true)
                                val bos = ByteArrayOutputStream()
                                scaled.compress(Bitmap.CompressFormat.JPEG, 80, bos)
                                val bytes = bos.toByteArray()
                                scaled.recycle()
                                mainHandler.post {
                                    if (seq != captureSeq) {
                                        thumb.recycle()
                                    } else {
                                        onScreenshotResult(bytes, null, SystemClock.elapsedRealtime() - capturedAt, seq, thumb)
                                    }
                                }
                            }
                        } catch (_: Exception) {
                            runCatching { if (!argb.isRecycled) argb.recycle() }
                            mainHandler.post { onScreenshotResult(null, ScreenSafetyGate.SCREENSHOT_ERR_INTERNAL, 0L, seq) }
                        }
                    }
                }

                override fun onFailure(errorCode: Int) {
                    if (seq != captureSeq) return
                    if (errorCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
                        cooldownUntilMs = SystemClock.elapsedRealtime() + ScreenSafetyGate.INTERVAL_SHORT_COOLDOWN_MS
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
        val now = SystemClock.elapsedRealtime()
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
            contentDescription = "screen_assist_prompt_input"
            textSize = 13f
            minLines = 1
            maxLines = 2
            gravity = Gravity.TOP or Gravity.START
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
            imeOptions = ScreenAssistWindowPolicy.promptImeOptions()
            setHorizontallyScrolling(false)
            isFocusable = true
            isFocusableInTouchMode = true
            setTextColor(Color.rgb(20, 24, 33))
            setHintTextColor(Color.rgb(90, 98, 112))
            background = GradientDrawable().apply {
                setColor(Color.rgb(244, 246, 250))
                cornerRadius = dp(8).toFloat()
            }
            setPadding(dp(9), dp(6), dp(9), dp(6))
            setOnTouchListener { _, ev ->
                if (ev.actionMasked == MotionEvent.ACTION_DOWN && !promptSession.editing) {
                    enterPromptEditing(showKeyboard = true)
                }
                false
            }
            setOnClickListener { if (!promptSession.editing) enterPromptEditing(showKeyboard = true) }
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
        cancelButton = cancelB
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

        val scroller = ScrollView(this).apply {
            addView(root)
            isFocusable = false
            isFocusableInTouchMode = false
        }
        val initialRect = computePanelPlacementRect()
        val lp = WindowManager.LayoutParams(
            initialRect.width,
            initialRect.height,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            ScreenAssistWindowPolicy.editingFlags(0) or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            android.graphics.PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = initialRect.left
            y = initialRect.top
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) setFitInsetsTypes(0)
        }
        panelBaseFlags = lp.flags and (ScreenAssistWindowPolicy.FLAG_NOT_FOCUSABLE or ScreenAssistWindowPolicy.FLAG_ALT_FOCUSABLE_IM).inv()
        ViewCompat.setOnApplyWindowInsetsListener(scroller) { _, insets ->
            val imeVis = insets.isVisible(WindowInsetsCompat.Type.ime())
            mainHandler.post(
                Runnable {
                    if (panelView == null) return@Runnable
                    if (handlePanelImeVisibility(imeVis, "insets")) return@Runnable
                    updatePanelPositionForKeyboard()
                },
            )
            insets
        }
        runCatching {
            windowManager.addView(scroller, lp)
            panelView = scroller
            panelLp = lp
            panelBounds = initialRect
            promptSession = PromptSessionReducer.open(promptSession)
            FloatingImeState.setScreenAssistSession(true, true)
            updateTabStyles()
            updatePanelPositionForKeyboard()
            mainHandler.post { enterPromptEditing(showKeyboard = true) }
            mainHandler.postDelayed(Runnable { if (panelView != null) updatePanelPositionForKeyboard() }, 500L)
            mainHandler.postDelayed(Runnable { if (panelView != null) updatePanelPositionForKeyboard() }, 1200L)
        }
    }

    private fun panelSafeTopPx(view: View): Int {
        val insetsTop = view.rootWindowInsets?.let { raw ->
            WindowInsetsCompat.toWindowInsetsCompat(raw).getInsets(WindowInsetsCompat.Type.statusBars()).top
        } ?: 0
        return maxOf(0, insetsTop)
    }

    private fun computePanelPlacementRect(): PolicyRect {
        val (screenW, screenH) = displaySizePx()
        val isLandscape = screenW > screenH
        val view = panelView
        val safeTop = view?.let { panelSafeTopPx(it) } ?: 0
        val kbRect = FloatingImeState.keyboardRect
        val kbPolicy = if (FloatingImeState.keyboardVisible && kbRect != null && kbRect.width() > 0 && kbRect.height() > 0 && kbRect.top < screenH) {
            PolicyRect(kbRect.left, kbRect.top, kbRect.right, kbRect.bottom)
        } else {
            null
        }
        return ScreenAssistWindowPolicy.placePanel(
            ScreenAssistWindowPolicy.PlacementRequest(
                screenW = screenW,
                screenH = screenH,
                safeTop = safeTop,
                safeBottom = dp(12),
                margin = dp(10),
                gap = dp(10),
                preferredPortraitW = minOf(dp(420), (screenW - dp(24)).coerceAtLeast(dp(200))),
                preferredLandscapeW = dp(250),
                preferredMaxH = if (isLandscape) (screenH - safeTop - dp(16)).coerceAtLeast(dp(180)) else dp(410),
                minSideW = dp(180),
                minRegionH = dp(140),
                keyboard = kbPolicy,
                isLandscape = isLandscape,
            ),
        )
    }

    private fun updatePanelPositionForKeyboard() {
        val view = panelView ?: return
        val lp = panelLp ?: (view.layoutParams as? WindowManager.LayoutParams) ?: return
        val rect = computePanelPlacementRect()
        lp.width = rect.width
        lp.height = rect.height
        lp.gravity = Gravity.TOP or Gravity.START
        lp.x = rect.left
        lp.y = rect.top
        lp.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
        val wantFlags = if (promptSession.editing) {
            ScreenAssistWindowPolicy.editingFlags(panelBaseFlags)
        } else {
            ScreenAssistWindowPolicy.idleFlags(panelBaseFlags)
        }
        lp.flags = wantFlags
        runCatching { windowManager.updateViewLayout(view, lp) }
        panelBounds = rect

        val (screenW, screenH) = displaySizePx()
        val isLandscape = screenW > screenH
        thumbView?.updateLayoutParams<LinearLayout.LayoutParams> {
            width = if (isLandscape) dp(40) else dp(58)
            height = if (isLandscape) dp(40) else dp(78)
            topMargin = dp(2)
        }
        questionEdit?.apply {
            val targetMin = 1
            val targetMax = if (isLandscape) 2 else 3
            if (minLines != targetMin) minLines = targetMin
            if (maxLines != targetMax) maxLines = targetMax
        }
    }

    private fun enterPromptEditing(showKeyboard: Boolean) {
        val view = panelView ?: return
        val lp = panelLp ?: (view.layoutParams as? WindowManager.LayoutParams) ?: return
        promptSession = PromptSessionReducer.promptTapped(promptSession)
        val seq = promptSession.seq
        if (promptSession.editing && activeEditSessionSeq != seq) {
            cancelPromptHideCheck()
            activeEditSessionSeq = seq
            promptEditEnteredAtMs = SystemClock.elapsedRealtime()
            promptKeyboardReadyToHideExit = false
            lastImeVisibleForPanel = FloatingImeState.keyboardVisible
            mainHandler.postDelayed(
                Runnable {
                    if (promptSession.editing && panelView != null && activeEditSessionSeq == seq) {
                        if (FloatingImeState.keyboardVisible) promptKeyboardReadyToHideExit = true
                    }
                },
                500L,
            )
        }
        val nextFlags = ScreenAssistWindowPolicy.editingFlags(panelBaseFlags)
        if (lp.flags != nextFlags || lp.softInputMode != WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING) {
            lp.flags = nextFlags
            lp.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
            runCatching { windowManager.updateViewLayout(view, lp) }
        }
        FloatingImeState.setScreenAssistSession(true, true)
        mainHandler.removeCallbacks(idleBubbleRunnable)
        questionEdit?.let { qe ->
            qe.requestFocus()
            qe.setSelection(qe.text.length)
            if (showKeyboard) scheduleShowKeyboardOnPrompt()
        }
        updatePanelPositionForKeyboard()
    }

    private fun scheduleShowKeyboardOnPrompt() {
        showKeyboardRetryCount = 0
        mainHandler.removeCallbacks(showKeyboardRunnable)
        mainHandler.postDelayed(showKeyboardRunnable, 60L)
    }

    private fun exitPromptEditing(hideKeyboard: Boolean, reason: String) {
        val view = panelView
        if (view == null) {
            promptSession = PromptSessionReducer.closed(promptSession)
            FloatingImeState.setScreenAssistSession(false, false)
            return
        }
        val wasEditing = promptSession.editing
        cancelPromptHideCheck()
        promptKeyboardReadyToHideExit = false
        val token = questionEdit?.windowToken ?: view.windowToken
        if (hideKeyboard && token != null) {
            runCatching { inputMethodManager.hideSoftInputFromWindow(token, 0) }
        }
        questionEdit?.clearFocus()
        promptSession = PromptSessionReducer.keyboardHidden(promptSession)
        val lp = panelLp ?: (view.layoutParams as? WindowManager.LayoutParams)
        if (lp != null) {
            lp.flags = ScreenAssistWindowPolicy.idleFlags(panelBaseFlags)
            runCatching { windowManager.updateViewLayout(view, lp) }
        }
        FloatingImeState.setScreenAssistSession(true, false)
        if (wasEditing) {
            writeDiag("prompt_edit_exit", reason, questionEdit?.text?.length ?: 0, 0, null, 0L)
        }
        updatePanelPositionForKeyboard()
        scheduleBubbleIdleCollapse()
    }

    private fun handlePanelImeVisibility(vis: Boolean, source: String): Boolean {
        if (panelView == null) return false
        val now = SystemClock.elapsedRealtime()
        if (vis) {
            lastImeVisibleForPanel = true
            cancelPromptHideCheck()
            if (promptSession.editing && activeEditSessionSeq == promptSession.seq && now - promptEditEnteredAtMs >= 450L) {
                promptKeyboardReadyToHideExit = true
            }
            return false
        }
        if (promptSession.editing && promptKeyboardReadyToHideExit && activeEditSessionSeq == promptSession.seq && now - promptEditEnteredAtMs >= 450L) {
            val seq = promptSession.seq
            cancelPromptHideCheck()
            val r = Runnable {
                promptHideRunnable = null
                if (panelView != null && promptSession.editing && promptSession.seq == seq && !FloatingImeState.keyboardVisible) {
                    promptKeyboardReadyToHideExit = false
                    exitPromptEditing(hideKeyboard = false, reason = "${source}_hidden_debounced")
                }
            }
            promptHideRunnable = r
            mainHandler.postDelayed(r, 500L)
        }
        return false
    }

    private fun onImeBridgeChanged() {
        if (panelView == null) return
        val vis = FloatingImeState.keyboardVisible
        if (handlePanelImeVisibility(vis, "bridge")) return
        updatePanelPositionForKeyboard()
        mainHandler.removeCallbacks(panelRelayoutRunnable)
        mainHandler.postDelayed(panelRelayoutRunnable, 90L)
    }

    fun debugStateJson(): String {
        val screenW = displaySizePx().first
        val v = panelView
        val pLp = panelLp
        val pX = pLp?.x ?: 0
        val pY = pLp?.y ?: 0
        val actualPanel = if (v != null && pLp != null && pLp.width > 0 && pLp.height > 0) {
            PolicyRect(pX, pY, pX + pLp.width, pY + pLp.height)
        } else {
            null
        }
        val kb = FloatingImeState.keyboardRect
        val kbPolicy = if (kb != null) PolicyRect(kb.left, kb.top, kb.right, kb.bottom) else null
        val flags = panelLp?.flags ?: -1
        val bLp = bubbleLp
        val bSize = bubbleSizePx()
        val bVisW = bubbleVisibleW()
        val bScreenX = bLp?.x ?: -1
        val bScreenY = bLp?.y ?: -1
        val bVisibleOnScreen = if (bLp != null) (minOf(screenW, bScreenX + bSize) - maxOf(0, bScreenX)).coerceAtLeast(0) else 0
        val qe = questionEdit
        val qInW = IntArray(2).also { qe?.getLocationInWindow(it) }
        val qScreenX = if (qe != null) pX + qInW[0] else -1
        val qScreenY = if (qe != null) pY + qInW[1] else -1
        val debuggable = (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        return org.json.JSONObject()
            .put("serviceConnected", true)
            .put("panelOpen", v != null)
            .put("promptEditing", promptSession.editing)
            .put("phase", promptSession.phase.name)
            .put("requestInFlight", inFlightJob?.isActive == true)
            .put("sessionSeq", promptSession.seq)
            .put("panelFlags", flags)
            .put("flagNotFocusable", (flags and ScreenAssistWindowPolicy.FLAG_NOT_FOCUSABLE) != 0)
            .put("flagAltFocusableIm", (flags and ScreenAssistWindowPolicy.FLAG_ALT_FOCUSABLE_IM) != 0)
            .put("flagNotTouchModal", (flags and ScreenAssistWindowPolicy.FLAG_NOT_TOUCH_MODAL) != 0)
            .put("panelWindowFocus", v?.hasWindowFocus() ?: false)
            .put("panelX", actualPanel?.left ?: -1)
            .put("panelY", actualPanel?.top ?: -1)
            .put("panelW", actualPanel?.width ?: -1)
            .put("panelH", actualPanel?.height ?: -1)
            .put("panelOverlapsKeyboard", actualPanel != null && kbPolicy != null && actualPanel.overlaps(kbPolicy))
            .put("qeFocused", qe?.isFocused ?: false)
            .put("qeLeft", qScreenX)
            .put("qeTop", qScreenY)
            .put("qeRight", qScreenX + (qe?.width ?: 0))
            .put("qeBottom", qScreenY + (qe?.height ?: 0))
            .put("qeTextLength", qe?.text?.length ?: -1)
            .put("debugPromptText", if (debuggable) qe?.text?.toString() ?: "" else "")
            .put("immIsActiveForQe", if (qe != null) runCatching { inputMethodManager.isActive(qe) }.getOrDefault(false) else false)
            .put("immAcceptingText", runCatching { inputMethodManager.isAcceptingText }.getOrDefault(false))
            .put("kbVisible", FloatingImeState.keyboardVisible)
            .put("kbFloating", FloatingImeState.keyboardFloating)
            .put("kbLeft", kb?.left ?: -1)
            .put("kbTop", kb?.top ?: -1)
            .put("kbRight", kb?.right ?: -1)
            .put("kbBottom", kb?.bottom ?: -1)
            .put("bubbleShown", bubbleView != null)
            .put("bubbleX", bScreenX)
            .put("bubbleY", bScreenY)
            .put("bubbleLpX", bLp?.x ?: -1)
            .put("bubbleLpY", bLp?.y ?: -1)
            .put("bubbleSize", bSize)
            .put("bubbleCollapsed", bubbleCollapsed)
            .put("bubbleSide", bubbleSide)
            .put("bubbleExpose", AppPrefs.defaultInstance().screenAssist.bubbleExpose.getValue())
            .put("bubbleVisibleW", bVisW)
            .put("bubbleVisibleOnScreenPx", bVisibleOnScreen)
            .put("displayW", screenW)
            .put("displayH", displaySizePx().second)
            .put("statusText", statusView?.text?.toString() ?: "")
            .put("resultVisible", resultView?.visibility == View.VISIBLE)
            .put("resultTextLength", resultView?.text?.length ?: 0)
            .put(
                "controls",
                org.json.JSONArray().apply {
                    put(panelBtnObj("send", sendButton))
                    put(panelBtnObj("cancel", cancelButton))
                    put(panelBtnObj("copy", copyButton))
                    put(panelBtnObj("tab_text", tabTextView))
                    put(panelBtnObj("tab_screen", tabScreenView))
                },
            )
            .toString()
    }

    private fun panelBtnObj(name: String, v: View?): org.json.JSONObject {
        if (v == null) return org.json.JSONObject().put("name", name).put("shown", false)
        val loc = IntArray(2).also { v.getLocationOnScreen(it) }
        return org.json.JSONObject()
            .put("name", name)
            .put("cx", loc[0] + v.width / 2)
            .put("cy", loc[1] + v.height / 2)
            .put("shown", v.isShown && v.width > 0)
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
        inFlightJob = null
        promptSession = promptSession.copy(requestInFlight = false)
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
        val now = SystemClock.elapsedRealtime()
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
        exitPromptEditing(hideKeyboard = true, reason = "send_start")
        promptSession = PromptSessionReducer.requestStarted(promptSession)
        scheduleBubbleIdleCollapse()

        val provider: AiChatProvider = providers.getOrPut(providerId) { AiProviders.create(providerId) }
        inFlightJob = serviceScope.launch {
            val startedAt = SystemClock.elapsedRealtime()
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
                        statusView?.text = if (res.isTruncated) "已完成（输出达上限被截断：${res.finishReason}）" else "已完成"
                        statusView?.setTextColor(if (res.isTruncated) Color.rgb(255, 200, 110) else Color.rgb(123, 227, 168))
                        resultView?.text = res.text
                        resultView?.visibility = View.VISIBLE
                        copyButton?.isEnabled = true
                        copyButton?.alpha = 1f
                        writeDiag(if (res.isTruncated) "success_truncated" else "success", res.finishReason ?: "ok", charCount, imageBytes?.size ?: 0, res.httpStatus, res.elapsedMs, plan.kind)
                        onPromptRequestSettled()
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
                        writeDiag("error", res.errorType, charCount, imageBytes?.size ?: 0, res.httpStatus, SystemClock.elapsedRealtime() - startedAt, plan.kind)
                        onPromptRequestSettled()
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
                writeDiag("error", e.javaClass.simpleName, charCount, imageBytes?.size ?: 0, null, SystemClock.elapsedRealtime() - startedAt, plan.kind)
                onPromptRequestSettled()
            }
        }
    }

    private fun onPromptRequestSettled() {
        promptSession = PromptSessionReducer.requestFinished(promptSession)
        val allowSend = currentPlan?.allowed != false
        sendButton?.isEnabled = allowSend
        sendButton?.alpha = if (allowSend) 1f else 0.4f
        updatePanelPositionForKeyboard()
        mainHandler.postDelayed({ updatePanelPositionForKeyboard() }, 250L)
        panelView?.post {
            val sc = panelView as? ScrollView ?: return@post
            val rv = resultView ?: return@post
            val parentTop = (rv.parent as? View)?.top ?: 0
            sc.scrollTo(0, (parentTop + rv.top).coerceAtLeast(0))
        }
        scheduleBubbleIdleCollapse()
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
