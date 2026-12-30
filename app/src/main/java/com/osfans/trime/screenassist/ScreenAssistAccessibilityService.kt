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
import com.osfans.trime.ime.ai.session.AiAnswerLength
import com.osfans.trime.ime.ai.session.AiChatSession
import com.osfans.trime.ime.ai.session.AiHistoryPolicy
import com.osfans.trime.ime.ai.session.AiHistoryPrivacy
import com.osfans.trime.ime.ai.session.AiHistoryRuntime
import com.osfans.trime.ime.ai.session.AiSessionResult
import com.osfans.trime.ime.ai.session.AiSessionRunner
import com.osfans.trime.ime.ai.session.AiSessionSource
import com.osfans.trime.ime.ai.session.AiTurnKind
import com.osfans.trime.ime.ai.session.RunTurnParams
import com.osfans.trime.ime.ai.session.RunnerEndpoint
import com.osfans.trime.ime.floating.FloatingImeState
import com.osfans.trime.ime.floating.PolicyRect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
    private var tabHistoryView: TextView? = null
    private var chatContainer: LinearLayout? = null
    private var historyContainer: LinearLayout? = null
    private var historySearchEdit: EditText? = null
    private var historyRowsBox: LinearLayout? = null
    private var historyClearBtn: TextView? = null
    private var expandSessionBtn: TextView? = null
    private var continueTruncBtn: TextView? = null
    private var snapshotUpdateBtn: TextView? = null

    private val historyRepository by lazy { AiHistoryRuntime.repository(this) }
    private val sessionRunner by lazy {
        AiSessionRunner(historyRepository) { id -> providers.getOrPut(id) { AiProviders.create(id) } }
    }
    private var activeChatSession: AiChatSession? = null
    private var lastAnswerTruncated = false
    private var pendingSnapshotRefresh = false
    private var historySearchQuery = ""
    private var historyClearConfirmUntilMs = 0L
    private var screenTurnSeq = 0L

    private var inFlightJob: Job? = null
    private var captureSeq: Long = 0L
    private var lastCaptureAtMs = 0L
    private var lastNetworkSendAtMs = 0L
    private var cooldownUntilMs = 0L

    private var panelMode: ScreenPanelMode = ScreenPanelMode.ASK_SCREEN
    private var currentPlan: ScreenSendPlan? = null
    private var forceTextFromScreenFlag = false
    private var cachedSummary = ""
    private var cachedSelectedText = ""
    private var cachedFocusedTexts: List<String> = emptyList()
    private var contextChipView: TextView? = null
    private var contextPreviewView: TextView? = null
    private var contextPreviewBox: ScrollView? = null
    private var contextPreviewExpanded: Boolean = false
    private var currentContextDecision: ScreenTextContextPolicy.TextContextDecision? = null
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
        tabHistoryView = null
        chatContainer = null
        historyContainer = null
        historySearchEdit = null
        historySearchQuery = ""
        historyRowsBox = null
        historyClearBtn = null
        expandSessionBtn = null
        continueTruncBtn = null
        snapshotUpdateBtn = null
        contextChipView = null
        contextPreviewView = null
        contextPreviewBox = null
        contextPreviewExpanded = false
        currentContextDecision = null
    }

    private fun clearCachedData() {
        cachedJpegBytes = null
        cachedThumb = null
        cachedSummary = ""
        cachedSelectedText = ""
        cachedFocusedTexts = emptyList()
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
        screenTurnSeq++
        activeChatSession = null
        lastAnswerTruncated = false
        pendingSnapshotRefresh = false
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
        val selectedText: String = "",
        val focusedTexts: List<String> = emptyList(),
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
        val nodeInfos = mutableListOf<ScreenTextContextPolicy.NodeTextInfo>()
        while (q.isNotEmpty() && count < 360) {
            val node = q.removeFirst()
            try {
                count++
                val isPwd = node.isPassword
                if (node.isFocused) {
                    inputType = node.inputType
                    focusedPwd = isPwd || ScreenSafetyGate.isPasswordInputType(inputType)
                }
                val rawText = if (isPwd) null else node.text?.toString()
                if (!isPwd) {
                    val sPos = runCatching { node.textSelectionStart }.getOrDefault(-1)
                    val ePos = runCatching { node.textSelectionEnd }.getOrDefault(-1)
                    nodeInfos.add(
                        ScreenTextContextPolicy.NodeTextInfo(
                            text = rawText,
                            isPassword = false,
                            isFocused = node.isFocused,
                            selectionStart = sPos,
                            selectionEnd = ePos,
                            isSelected = runCatching { node.isSelected }.getOrDefault(false),
                        ),
                    )
                }
                val text = rawText?.trim()
                if (ScreenSafetyGate.shouldCollectNodeText(isPwd, text) && out.length < 9_000) {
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
        return NodeSnapshot(
            summary = out.toString().take(9_000),
            pkg = rootPkg,
            inputType = inputType,
            focusedPassword = focusedPwd,
            selectedText = ScreenTextContextPolicy.extractSelection(nodeInfos),
            focusedTexts = ScreenTextContextPolicy.focusedTextsFromNodes(nodeInfos),
        )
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
        if (panelMode == ScreenPanelMode.ASK_HISTORY) {
            showPanelUI()
            return
        }
        captureScreenForPanel(forceNewCapture = true)
    }

    private fun bringPanelUp() {
        panelLp?.let { lp -> panelView?.let { v -> runCatching { windowManager.updateViewLayout(v, lp) } } }
        updatePanelPositionForKeyboard()
        if (panelMode == ScreenPanelMode.ASK_HISTORY) {
            focusHistorySearch()
        } else {
            enterPromptEditing(showKeyboard = true)
        }
    }

    private fun captureScreenForPanel(forceNewCapture: Boolean) {
        if (panelMode == ScreenPanelMode.ASK_HISTORY) return
        val now = SystemClock.elapsedRealtime()
        val snap = readActiveAppWindow()
        cachedPkg = snap.pkg
        cachedInputType = snap.inputType
        cachedFocusedPassword = snap.focusedPassword
        cachedSummary = snap.summary
        cachedSelectedText = snap.selectedText
        cachedFocusedTexts = snap.focusedTexts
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
        if (panelView == null || panelMode == ScreenPanelMode.ASK_HISTORY) return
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
        tabHistoryView = TextView(this).apply {
            text = "问历史"
            textSize = 12f
            gravity = Gravity.CENTER
            contentDescription = "screen_assist_tab_history"
            setOnClickListener { switchMode(ScreenPanelMode.ASK_HISTORY) }
        }
        tabsBox.addView(tabScreenView, LinearLayout.LayoutParams(dp(52), dp(28)))
        tabsBox.addView(tabTextView, LinearLayout.LayoutParams(dp(52), dp(28)))
        tabsBox.addView(tabHistoryView, LinearLayout.LayoutParams(dp(54), dp(28)))
        header.addView(tabsBox, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        root.addView(header)

        val st = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.rgb(186, 193, 205))
            maxLines = 2
        }
        statusView = st
        root.addView(st, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(3) })

        val chatBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        chatContainer = chatBox

        val thumbRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.START
        }
        val iv = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        thumbView = iv
        thumbRow.addView(iv, LinearLayout.LayoutParams(dp(58), dp(78)).apply { topMargin = dp(4) })
        chatBox.addView(thumbRow)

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
        chatBox.addView(qe, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })

        val chip = TextView(this).apply {
            textSize = 11f
            setTextColor(Color.rgb(170, 204, 255))
            contentDescription = "screen_assist_context_chip"
            isFocusable = false
            setPadding(dp(8), dp(4), dp(8), dp(4))
            background = GradientDrawable().apply {
                setColor(Color.rgb(36, 52, 82))
                cornerRadius = dp(8).toFloat()
            }
            setOnClickListener { refreshTextContextPreview(refreshNodes = true) }
        }
        contextChipView = chip
        chatBox.addView(chip, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })

        val previewTv = TextView(this).apply {
            textSize = 11f
            setTextColor(Color.rgb(206, 214, 228))
            setLineSpacing(0f, 1.1f)
            contentDescription = "screen_assist_context_preview"
            isFocusable = false
            setPadding(dp(8), dp(5), dp(8), dp(5))
            background = GradientDrawable().apply {
                setColor(Color.rgb(32, 36, 46))
                cornerRadius = dp(8).toFloat()
            }
            setOnClickListener {
                contextPreviewExpanded = !contextPreviewExpanded
                renderCurrentContextPreview()
            }
        }
        contextPreviewView = previewTv
        val previewBox = ScrollView(this).apply {
            isFocusable = false
            addView(previewTv)
        }
        contextPreviewBox = previewBox
        chatBox.addView(previewBox, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(56)).apply { topMargin = dp(4) })

        qe.addTextChangedListener(
            object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    if (panelMode == ScreenPanelMode.ASK_TEXT) renderCurrentContextPreview()
                }

                override fun afterTextChanged(s: android.text.Editable?) = Unit
            },
        )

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
        chatBox.addView(utilRow)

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
        chatBox.addView(btns, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) })

        val followRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        fun mkSmallChip(label: String, desc: String, onClick: () -> Unit): TextView = TextView(this).apply {
            text = label
            contentDescription = desc
            textSize = 11f
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(196, 208, 245))
            setPadding(dp(6), dp(5), dp(6), dp(5))
            background = GradientDrawable().apply {
                setColor(Color.rgb(38, 44, 62))
                cornerRadius = dp(7).toFloat()
            }
            setOnClickListener { onClick() }
        }
        val expandB = mkSmallChip("继续展开", "screen_assist_expand") { startScreenShortcutTurn(AiTurnKind.EXPAND) }
        val contB = mkSmallChip("继续", "screen_assist_continue_truncated") { startScreenShortcutTurn(AiTurnKind.CONTINUE_TRUNCATED) }
        val snapB = mkSmallChip("更新屏幕快照", "screen_assist_update_snapshot") { requestExplicitSnapshotUpdate() }
        expandSessionBtn = expandB
        continueTruncBtn = contB.apply { visibility = View.GONE }
        snapshotUpdateBtn = snapB
        followRow.addView(expandB, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(6) })
        followRow.addView(contB, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(6) })
        followRow.addView(snapB, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        chatBox.addView(followRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })

        val rv = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.rgb(238, 240, 245))
            setLineSpacing(0f, 1.15f)
            visibility = View.GONE
        }
        resultView = rv
        chatBox.addView(rv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
        root.addView(chatBox, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        buildHistoryContainerInto(root)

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
            updateChatHistoryVisibility()
            updatePanelPositionForKeyboard()
            if (panelMode == ScreenPanelMode.ASK_TEXT) refreshTextContextPreview(refreshNodes = true)
            if (panelMode == ScreenPanelMode.ASK_HISTORY) {
                exitPromptEditing(hideKeyboard = true, reason = "open_history")
                renderHistoryRows()
            } else {
                mainHandler.post { enterPromptEditing(showKeyboard = true) }
                mainHandler.postDelayed(Runnable { if (panelView != null) updatePanelPositionForKeyboard() }, 500L)
                mainHandler.postDelayed(Runnable { if (panelView != null) updatePanelPositionForKeyboard() }, 1200L)
            }
        }
    }

    private fun buildHistoryContainerInto(root: LinearLayout) {
        val hc = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        historyContainer = hc
        val search = EditText(this).apply {
            hint = "搜索历史（标题/内容）"
            contentDescription = "screen_assist_history_search"
            textSize = 12f
            isSingleLine = true
            inputType = android.text.InputType.TYPE_CLASS_TEXT
            imeOptions = ScreenAssistWindowPolicy.promptImeOptions()
            setTextColor(Color.rgb(20, 24, 33))
            setHintTextColor(Color.rgb(90, 98, 112))
            background = GradientDrawable().apply {
                setColor(Color.rgb(244, 246, 250))
                cornerRadius = dp(8).toFloat()
            }
            setPadding(dp(9), dp(6), dp(9), dp(6))
            setOnTouchListener { _, ev ->
                if (ev.actionMasked == MotionEvent.ACTION_DOWN) focusHistorySearch()
                false
            }
            addTextChangedListener(
                object : android.text.TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                        historySearchQuery = s?.toString().orEmpty()
                        if (panelMode == ScreenPanelMode.ASK_HISTORY) renderHistoryRows()
                    }

                    override fun afterTextChanged(s: android.text.Editable?) = Unit
                },
            )
        }
        historySearchEdit = search
        hc.addView(search, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        fun smallAction(label: String, desc: String, onClick: () -> Unit): TextView = TextView(this).apply {
            text = label
            contentDescription = desc
            textSize = 11f
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(196, 208, 245))
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.rgb(38, 44, 62))
                cornerRadius = dp(7).toFloat()
            }
            setOnClickListener { onClick() }
        }
        val clearB = smallAction("清空历史", "screen_assist_history_clear") { onScreenHistoryClearClicked() }
        val refreshB = smallAction("刷新", "screen_assist_history_refresh") { renderHistoryRows() }
        val backB = smallAction("返回对话", "screen_assist_history_back") { leaveHistoryTab(true) }
        historyClearBtn = clearB
        bar.addView(clearB, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(6) })
        bar.addView(refreshB, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(6) })
        bar.addView(backB, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        hc.addView(bar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })

        val rowsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        historyRowsBox = rowsBox
        hc.addView(rowsBox, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
        root.addView(hc, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    }

    private fun updateChatHistoryVisibility() {
        val isHistory = panelMode == ScreenPanelMode.ASK_HISTORY
        chatContainer?.visibility = if (isHistory) View.GONE else View.VISIBLE
        historyContainer?.visibility = if (isHistory) View.VISIBLE else View.GONE
        updateSnapshotButtonVisibility()
    }

    private fun updateSnapshotButtonVisibility() {
        val allowed = ScreenTextContextPolicy.isSnapshotRefreshAllowed(panelMode)
        snapshotUpdateBtn?.visibility = if (allowed) View.VISIBLE else View.GONE
        if (!allowed) pendingSnapshotRefresh = false
    }

    private fun focusHistorySearch() {
        val v = panelView ?: return
        val lp = panelLp ?: (v.layoutParams as? WindowManager.LayoutParams) ?: return
        lp.flags = ScreenAssistWindowPolicy.editingFlags(panelBaseFlags)
        runCatching { windowManager.updateViewLayout(v, lp) }
        val se = historySearchEdit ?: return
        se.requestFocus()
        inputMethodManager.showSoftInput(se, InputMethodManager.SHOW_IMPLICIT)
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
            .put(
                "historyRows",
                org.json.JSONArray().apply {
                    val box = historyRowsBox
                    if (box != null && panelMode == ScreenPanelMode.ASK_HISTORY) {
                        for (i in 0 until box.childCount) {
                            val row = box.getChildAt(i) as? LinearLayout ?: continue
                            val mainV = row.getChildAt(0) ?: continue
                            val delV = row.getChildAt(1) ?: continue
                            val tag = mainV.tag as? String ?: continue
                            val l1 = IntArray(2).also { mainV.getLocationOnScreen(it) }
                            val l2 = IntArray(2).also { delV.getLocationOnScreen(it) }
                            put(
                                org.json.JSONObject()
                                    .put("sessionId", tag)
                                    .put("cx", l1[0] + mainV.width / 2)
                                    .put("cy", l1[1] + mainV.height / 2)
                                    .put("delCx", l2[0] + delV.width / 2)
                                    .put("delCy", l2[1] + delV.height / 2),
                            )
                        }
                    }
                },
            )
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
            .put("contextChipVisible", contextChipView?.visibility == View.VISIBLE)
            .put("contextChipText", contextChipView?.text?.toString() ?: "")
            .put("contextPreviewText", contextPreviewView?.text?.toString() ?: "")
            .put("contextPreviewExpanded", contextPreviewExpanded)
            .put("activeSessionId", activeChatSession?.sessionId ?: "")
            .put("activeSessionMode", activeChatSession?.mode ?: "")
            .put("activeSessionMessageCount", activeChatSession?.messages?.size ?: 0)
            .put("lastAnswerTruncated", lastAnswerTruncated)
            .put("resultTextLength", resultView?.text?.length ?: 0)
            .put("resultText", if (debuggable) resultView?.text?.toString() ?: "" else "")
            .put("historyMode", panelMode == ScreenPanelMode.ASK_HISTORY)
            .put("panelModeName", panelMode.name)
            .put("historyClearText", historyClearBtn?.text?.toString() ?: "")
            .put("contextPreviewBoxShown", contextPreviewBox?.isShown == true)
            .put("pendingSnapshotRefresh", pendingSnapshotRefresh)
            .put("resultVisible", resultView?.visibility == View.VISIBLE)
            .put(
                "controls",
                org.json.JSONArray().apply {
                    put(panelBtnObj("send", sendButton))
                    put(panelBtnObj("cancel", cancelButton))
                    put(panelBtnObj("copy", copyButton))
                    put(panelBtnObj("tab_text", tabTextView))
                    put(panelBtnObj("tab_screen", tabScreenView))
                    put(panelBtnObj("tab_history", tabHistoryView))
                    put(panelBtnObj("expand", expandSessionBtn))
                    put(panelBtnObj("continue_trunc", continueTruncBtn))
                    put(panelBtnObj("snapshot_update", snapshotUpdateBtn))
                    put(panelBtnObj("history_clear", historyClearBtn))
                    put(panelBtnObj("context_preview", contextPreviewView))
                    put(panelBtnObj("history_search", historySearchEdit))
                },
            )
            .toString()
    }

    private fun panelBtnObj(name: String, v: View?): org.json.JSONObject {
        if (v == null) return org.json.JSONObject().put("name", name).put("shown", false).put("enabled", false)
        val loc = IntArray(2).also { v.getLocationOnScreen(it) }
        return org.json.JSONObject()
            .put("name", name)
            .put("cx", loc[0] + v.width / 2)
            .put("cy", loc[1] + v.height / 2)
            .put("enabled", v.isEnabled)
            .put("shown", v.isShown && v.width > 0)
    }

    fun debugSetPromptText(text: String) {
        questionEdit?.let { qe ->
            qe.setText(text)
            qe.setSelection(qe.text.length)
        }
    }

    fun debugSetHistorySearch(text: String) {
        historySearchEdit?.setText(text)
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
        styleTab(tabHistoryView, panelMode == ScreenPanelMode.ASK_HISTORY)
    }

    private fun switchMode(newMode: ScreenPanelMode) {
        if (panelMode == newMode) return
        panelMode = newMode
        forceTextFromScreenFlag = false
        inFlightJob?.cancel()
        inFlightJob = null
        screenTurnSeq++
        promptSession = promptSession.copy(requestInFlight = false)
        updateTabStyles()
        updateChatHistoryVisibility()
        if (newMode == ScreenPanelMode.ASK_HISTORY) {
            exitPromptEditing(hideKeyboard = true, reason = "open_history_tab")
            renderHistoryRows()
            return
        }
        activeChatSession = null
        lastAnswerTruncated = false
        pendingSnapshotRefresh = false
        continueTruncBtn?.visibility = View.GONE
        if (newMode == ScreenPanelMode.ASK_SCREEN && cachedJpegBytes == null && cachedScreenshotError == null && !cachedHasSecureFlag) {
            captureScreenForPanel(forceNewCapture = false)
        } else {
            refreshPreviewState()
            if (newMode == ScreenPanelMode.ASK_TEXT) refreshTextContextPreview(refreshNodes = true) else renderCurrentContextPreview()
        }
    }

    private fun leaveHistoryTab(keepSession: Boolean) {
        panelMode = ScreenPanelMode.ASK_TEXT
        forceTextFromScreenFlag = false
        updateTabStyles()
        updateChatHistoryVisibility()
        if (!keepSession) activeChatSession = null
        refreshPreviewState()
        refreshTextContextPreview(refreshNodes = false)
    }

    private fun refreshTextContextPreview(refreshNodes: Boolean = false) {
        updateSnapshotButtonVisibility()
        if (panelMode != ScreenPanelMode.ASK_TEXT) {
            contextChipView?.visibility = View.GONE
            contextPreviewView?.visibility = View.GONE
            contextPreviewBox?.visibility = View.GONE
            return
        }
        if (refreshNodes) {
            val snap = readActiveAppWindow()
            cachedSelectedText = snap.selectedText
            cachedFocusedTexts = snap.focusedTexts
            cachedSummary = snap.summary
            cachedInputType = snap.inputType
            cachedFocusedPassword = snap.focusedPassword
            if (snap.pkg.isNotBlank()) cachedPkg = snap.pkg
            currentContextDecision = null
        }
        if (activeChatSession == null) {
            currentContextDecision = ScreenTextContextPolicy.buildDecision(
                cachedSelectedText,
                cachedFocusedTexts,
                cachedSummary,
                questionEdit?.text?.toString().orEmpty(),
            )
        }
        renderCurrentContextPreview()
    }

    private fun renderCurrentContextPreview() {
        val chip = contextChipView ?: return
        val pv = contextPreviewView ?: return
        val box = contextPreviewBox
        if (panelMode != ScreenPanelMode.ASK_TEXT) {
            chip.visibility = View.GONE
            pv.visibility = View.GONE
            box?.visibility = View.GONE
            return
        }
        chip.visibility = View.VISIBLE
        pv.visibility = View.VISIBLE
        box?.visibility = View.VISIBLE
        box?.updateLayoutParams<LinearLayout.LayoutParams> { height = if (contextPreviewExpanded) dp(140) else dp(56) }
        val session = activeChatSession?.takeIf { it.messages.isNotEmpty() }
        if (session != null) {
            val src = ScreenTextContextPolicy.sourceForSessionFirstMessage(session)
            chip.text = ScreenTextContextPolicy.sessionFollowupChipText(src)
            val (shortP, fullP) = ScreenTextContextPolicy.sessionContextPreviews(session)
            pv.text = if (contextPreviewExpanded) "$fullP\n（点此处折叠预览）" else "$shortP\n（会话已存文字上下文，点展开查看）"
        } else {
            val d = currentContextDecision ?: ScreenTextContextPolicy.buildDecision(
                cachedSelectedText,
                cachedFocusedTexts,
                cachedSummary,
                questionEdit?.text?.toString().orEmpty(),
            )
            currentContextDecision = d
            chip.text = d.chipText
            pv.text = ScreenTextContextPolicy.previewText(d, contextPreviewExpanded)
        }
    }

    private fun applyPlanToPanel(plan: ScreenSendPlan, overrideMsg: String? = null) {
        if (panelMode == ScreenPanelMode.ASK_HISTORY) return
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
            if (isTextMode) qe.hint = "输入问题（默认“解释一下”直接作用于选区/当前页文字）" else qe.hint = "输入问题（支持中文、多行）"
        }
        renderCurrentContextPreview()
        val msg = overrideMsg ?: ScreenTextContextPolicy.panelStatusMessage(
            isAskText = panelMode == ScreenPanelMode.ASK_TEXT,
            source = currentContextDecision?.source ?: TextContextSource.MANUAL_ONLY,
            planAllowed = plan.allowed,
            planMessage = plan.message,
            defaultOkMessage = conciseMessageFor("ok", plan.message),
        )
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
        executeScreenSessionTurn(
            question = questionEdit?.text?.toString().orEmpty(),
            forcedKind = null,
            forceTextFromScreen = forceTextFromScreen,
        )
    }

    private fun startScreenShortcutTurn(kind: AiTurnKind) {
        executeScreenSessionTurn(
            question = "",
            forcedKind = kind,
            forceTextFromScreen = false,
        )
    }

    private fun requestExplicitSnapshotUpdate() {
        if (!ScreenTextContextPolicy.isSnapshotRefreshAllowed(panelMode)) return
        pendingSnapshotRefresh = true
        val savedResult = lastResultText
        statusView?.text = "正在本地采集新屏幕快照预览…（点「发送」后才上传新图）"
        captureScreenForPanel(forceNewCapture = true)
        lastResultText = savedResult
        mainHandler.postDelayed(
            Runnable {
                if (panelView != null && pendingSnapshotRefresh) {
                    statusView?.text = "新屏幕快照本地预览就绪，输入问题后点「发送」将携带新快照"
                    statusView?.setTextColor(Color.rgb(186, 193, 205))
                }
            },
            1_000L,
        )
    }

    private fun executeScreenSessionTurn(
        question: String,
        forcedKind: AiTurnKind?,
        forceTextFromScreen: Boolean,
    ) {
        if (inFlightJob?.isActive == true) return
        if (panelMode == ScreenPanelMode.ASK_HISTORY) return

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

        val textGate = ScreenSafetyGate.decide(
            ctx = gateCtx.copy(screenshotErrorCode = null),
            nowMs = now,
            lastCaptureAtMs = 0L,
            cooldownUntilMs = 0L,
            minIntervalMs = 1_000L,
        )
        val baseSession = activeChatSession?.takeIf { it.messages.isNotEmpty() }
        val kind = forcedKind ?: when {
            pendingSnapshotRefresh && panelMode == ScreenPanelMode.ASK_SCREEN && baseSession != null -> AiTurnKind.UPDATE_SNAPSHOT
            baseSession != null && !forceTextFromScreen -> AiTurnKind.FOLLOW_UP
            else -> AiTurnKind.NEW_TOPIC
        }
        val isTextOnlyTurn = kind in setOf(AiTurnKind.FOLLOW_UP, AiTurnKind.EXPAND, AiTurnKind.CONTINUE_TRUNCATED) ||
            (kind == AiTurnKind.NEW_TOPIC && (panelMode == ScreenPanelMode.ASK_TEXT || forceTextFromScreen))

        val plan = ScreenSendPlanner.plan(
            mode = if (panelMode == ScreenPanelMode.ASK_HISTORY) ScreenPanelMode.ASK_TEXT else panelMode,
            hasImage = hasImage,
            hasSafeSummary = cachedSummary.isNotBlank(),
            imageContext = gateCtx,
            nowMs = now,
            lastNetworkSendAtMs = lastNetworkSendAtMs,
            cooldownUntilMs = cooldownUntilMs,
            forceTextFromScreen = forceTextFromScreen,
        )
        val networkAllowed: Boolean
        val planKind: ScreenSendKind
        if (isTextOnlyTurn) {
            if (!textGate.allowed) {
                val msg = conciseMessageFor(textGate.code, textGate.message)
                statusView?.text = msg
                statusView?.setTextColor(Color.rgb(255, 145, 135))
                writeDiag("network_blocked", textGate.code, 0, 0, null, 0L, ScreenSendKind.TEXT_ONLY_USER)
                return
            }
            networkAllowed = true
            planKind = ScreenSendKind.TEXT_ONLY_USER
        } else {
            if (!plan.allowed) {
                val msg = conciseMessageFor(plan.code, plan.message)
                statusView?.text = msg
                statusView?.setTextColor(Color.rgb(255, 145, 135))
                writeDiag("network_blocked", plan.code, 0, 0, null, 0L, plan.kind)
                return
            }
            networkAllowed = plan.allowed
            planKind = plan.kind
        }

        if (kind == AiTurnKind.NEW_TOPIC && question.trim().isBlank()) {
            statusView?.text = "请先输入问题内容"
            return
        }

        val prefs = AppPrefs.defaultInstance().screenAssist
        val providerId = baseSession?.let { AiProviderId.fromWire(it.provider) } ?: AiProviderId.fromWire(prefs.provider.getValue())
        val planAttachImage = when (kind) {
            AiTurnKind.NEW_TOPIC -> !isTextOnlyTurn && plan.attachImage && hasImage
            AiTurnKind.UPDATE_SNAPSHOT -> plan.attachImage && hasImage
            else -> false
        }
        val ep = ProviderEndpointResolver.resolve(this, providerId, vision = planAttachImage)
        val apiKey = ep.apiKey
        if (apiKey.isNullOrBlank()) {
            statusView?.text = "未配置 ${providerId.displayName} API Key"
            statusView?.setTextColor(Color.rgb(255, 195, 100))
            writeDiag("network_blocked", "missing_api_key", 0, 0, null, 0L, planKind)
            return
        }

        val q = question.trim().ifBlank { ScreenSendPlanner.DEFAULT_PROMPT }.take(500)
        val source = baseSession?.source ?: (if (planAttachImage) AiSessionSource.SCREEN_IMAGE else AiSessionSource.SCREEN_TEXT)
        val attachImg: AiImagePart? = if (planAttachImage && cachedJpegBytes != null) {
            AiImagePart("image/jpeg", Base64.encodeToString(cachedJpegBytes, Base64.NO_WRAP))
        } else {
            null
        }
        val hasSummaryContext = source == AiSessionSource.SCREEN_IMAGE || plan.includeSummaryInPrompt || kind == AiTurnKind.UPDATE_SNAPSHOT
        val initialTextDecision = if (kind == AiTurnKind.NEW_TOPIC && panelMode == ScreenPanelMode.ASK_TEXT) {
            val summaryForDecision = liveSnap.summary.ifBlank { cachedSummary }
            ScreenTextContextPolicy.buildDecision(liveSnap.selectedText, liveSnap.focusedTexts, summaryForDecision, q)
        } else {
            null
        }
        val modelUserText = when (kind) {
            AiTurnKind.FOLLOW_UP -> q

            AiTurnKind.EXPAND, AiTurnKind.CONTINUE_TRUNCATED -> q

            else -> when {
                initialTextDecision != null && initialTextDecision.source != TextContextSource.MANUAL_ONLY -> ScreenTextContextPolicy.modelPromptFor(initialTextDecision, q)
                hasSummaryContext -> ScreenPromptBuilder.buildUserPayload(cachedSummary, q)
                else -> ScreenSendPlanner.userPromptFor(ScreenSendKind.TEXT_ONLY_USER, "", q)
            }
        }
        val storeUserText = when (kind) {
            AiTurnKind.FOLLOW_UP -> q

            else -> when {
                initialTextDecision != null -> modelUserText
                hasSummaryContext -> ScreenPromptBuilder.buildUserPayload(cachedSummary, q)
                else -> q
            }
        }
        val basePromptKind = if (hasSummaryContext || source == AiSessionSource.SCREEN_IMAGE || modelUserText.contains(ScreenPromptBuilder.START_MARK)) {
            ScreenSendKind.TEXT_ONLY_SCREEN_SUMMARY
        } else {
            ScreenSendKind.TEXT_ONLY_USER
        }
        val persistAllowed = networkAllowed && AiHistoryPrivacy.canStoreScreenSession(gateCtx, networkAllowed, textGate.allowed)
        val sentImageBytes = if (attachImg != null) cachedJpegBytes?.size ?: 0 else 0
        val charCount = if (hasSummaryContext) cachedSummary.length else q.length
        val newSessionId = if (kind == AiTurnKind.NEW_TOPIC || baseSession == null) {
            AiHistoryRuntime.newSessionId()
        } else {
            baseSession.sessionId
        }
        val length = AiAnswerLength.fromWire(AppPrefs.defaultInstance().kimi.answerLength.getValue())
        val deep = AppPrefs.defaultInstance().kimi.deepMode.getValue()

        lastNetworkSendAtMs = now
        pendingSnapshotRefresh = false
        sendButton?.isEnabled = false
        sendButton?.alpha = 0.4f
        fallbackView?.isEnabled = false
        statusView?.text = "发送中…" + (if (deep) "（${com.osfans.trime.ime.ai.session.AiOutputPolicy.DEEP_MODE_STATUS_NOTE}）" else "")
        statusView?.setTextColor(Color.rgb(255, 220, 130))
        writeDiag("sending", "in_flight", charCount, sentImageBytes, null, 0L, planKind)
        exitPromptEditing(hideKeyboard = true, reason = "send_start")
        promptSession = PromptSessionReducer.requestStarted(promptSession)
        scheduleBubbleIdleCollapse()

        val turnTag = ++screenTurnSeq
        inFlightJob = serviceScope.launch {
            try {
                val result = sessionRunner.runTurn(
                    RunTurnParams(
                        sessionId = newSessionId,
                        source = source,
                        existingSession = baseSession,
                        userText = modelUserText,
                        storeUserText = storeUserText,
                        kind = kind,
                        provider = providerId,
                        endpoint = RunnerEndpoint(ep.baseUrl, apiKey, ep.model),
                        baseSystemPrompt = ScreenSendPlanner.systemPromptFor(basePromptKind),
                        length = length,
                        deepMode = deep,
                        image = attachImg,
                        allowNetwork = networkAllowed,
                        allowPersist = persistAllowed,
                        maxTokensOverride = com.osfans.trime.ime.ai.session.AiHistoryRuntime.debugMaxTokensOverride(this@ScreenAssistAccessibilityService),
                        isStale = { turnTag != screenTurnSeq || panelView == null },
                        onPartial = { partial ->
                            withContext(Dispatchers.Main.immediate) {
                                if (turnTag == screenTurnSeq && panelView != null) {
                                    resultView?.text = if (kind == AiTurnKind.CONTINUE_TRUNCATED) lastResultText + partial else partial
                                    resultView?.visibility = View.VISIBLE
                                    statusView?.text = "流式接收中 · 已收 ${partial.length} 字"
                                    updatePanelPositionForKeyboard()
                                }
                            }
                        },
                    ),
                )
                if (turnTag != screenTurnSeq || panelView == null) return@launch
                fallbackView?.isEnabled = true
                when (result) {
                    is AiSessionResult.Ok -> {
                        activeChatSession = result.session
                        lastAnswerTruncated = result.isTruncated
                        lastResultText = result.answerText
                        statusView?.text = if (result.isTruncated) {
                            "回答被长度截断（${result.finishReason}），请点下方「继续」接着生成"
                        } else {
                            "已完成"
                        }
                        statusView?.setTextColor(if (result.isTruncated) Color.rgb(255, 200, 110) else Color.rgb(123, 227, 168))
                        resultView?.text = result.answerText
                        resultView?.visibility = View.VISIBLE
                        copyButton?.isEnabled = true
                        copyButton?.alpha = 1f
                        writeDiag(if (result.isTruncated) "success_truncated" else "success", result.finishReason ?: "ok", charCount, sentImageBytes, result.httpStatus, result.elapsedMs, planKind)
                        onPromptRequestSettled()
                    }

                    is AiSessionResult.Failed -> {
                        if (result.session != null) activeChatSession = result.session
                        lastAnswerTruncated = false
                        val friendly = if (result.errorType == "length_empty") {
                            "回答被长度截断（本轮正文为空，可能被思考预算耗尽），可点「发送」重试或换更详细档"
                        } else {
                            NetworkErrorSupport.userFacingMessage(result.errorType, result.message, isVpnActive())
                        }
                        val isNet = NetworkErrorSupport.isNetworkOrDnsError(result.errorType, result.message)
                        statusView?.text = if (result.errorType == "length_empty") {
                            friendly
                        } else if (isNet) {
                            "网络/DNS连接失败，请重试（点「发送」重试）"
                        } else {
                            "调用失败：${friendly.take(40)}（可点发送重试）"
                        }
                        statusView?.setTextColor(Color.rgb(255, 145, 135))
                        lastResultText = friendly
                        resultView?.text = friendly
                        resultView?.visibility = View.VISIBLE
                        writeDiag("error", result.errorType, charCount, sentImageBytes, result.httpStatus, 0L, planKind)
                        onPromptRequestSettled()
                    }

                    is AiSessionResult.Blocked -> {
                        statusView?.text = result.message
                        statusView?.setTextColor(Color.rgb(255, 145, 135))
                        onPromptRequestSettled()
                    }

                    is AiSessionResult.Stale -> Unit
                }
            } catch (e: CancellationException) {
                writeDiag("cancelled_discarded", "job_cancelled", 0, 0, null, 0L, planKind)
                throw e
            } catch (e: Exception) {
                fallbackView?.isEnabled = true
                sendButton?.isEnabled = true
                sendButton?.alpha = 1f
                statusView?.text = "网络异常，请重试（可点发送重试）"
                statusView?.setTextColor(Color.rgb(255, 145, 135))
                writeDiag("error", e.javaClass.simpleName, charCount, sentImageBytes, null, 0L, planKind)
                onPromptRequestSettled()
            }
        }
    }

    private fun renderHistoryRows() {
        val rows = historyRowsBox ?: return
        serviceScope.launch {
            val items = withContext(Dispatchers.IO) {
                val repo = historyRepository
                (if (historySearchQuery.isBlank()) repo.list() else repo.search(historySearchQuery, limit = 60)).take(25)
            }
            if (panelView == null || panelMode != ScreenPanelMode.ASK_HISTORY) return@launch
            rows.removeAllViews()
            val df = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault())
            statusView?.text = if (items.isEmpty()) {
                "暂无匹配的历史会话（仅本地留存非敏感文字，默认保留30天）"
            } else {
                "共显示 ${items.size} 条本地会话 · 点条目打开继续追问，右侧「删除」删单条"
            }
            statusView?.setTextColor(Color.rgb(186, 193, 205))
            if (items.isEmpty()) return@launch
            items.forEach { s ->
                val row = LinearLayout(this@ScreenAssistAccessibilityService).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(3), 0, dp(3))
                }
                val flag = when {
                    s.lastTruncated -> " · 截断"
                    s.lastError != null -> " · 有错误"
                    else -> ""
                }
                val main = TextView(this@ScreenAssistAccessibilityService).apply {
                    tag = s.sessionId
                    text = "${s.title}\n${s.source.label} · ${s.provider}/${s.model} · ${df.format(java.util.Date(s.updatedAtMs))}$flag\n${AiHistoryPolicy.previewOf(s, 60)}"
                    textSize = 12f
                    setTextColor(Color.rgb(238, 240, 245))
                    setLineSpacing(0f, 1.1f)
                    setPadding(dp(8), dp(5), dp(8), dp(5))
                    isClickable = true
                    background = GradientDrawable().apply {
                        setColor(Color.rgb(38, 42, 52))
                        cornerRadius = dp(8).toFloat()
                    }
                    setOnClickListener { openHistorySession(s.sessionId) }
                }
                val del = TextView(this@ScreenAssistAccessibilityService).apply {
                    text = "删除"
                    textSize = 12f
                    gravity = Gravity.CENTER
                    setTextColor(Color.rgb(255, 165, 155))
                    isClickable = true
                    setOnClickListener {
                        serviceScope.launch {
                            withContext(Dispatchers.IO) { historyRepository.delete(s.sessionId) }
                            if (activeChatSession?.sessionId == s.sessionId) {
                                activeChatSession = null
                                lastAnswerTruncated = false
                            }
                            if (panelMode == ScreenPanelMode.ASK_HISTORY) renderHistoryRows()
                        }
                    }
                }
                row.addView(main, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                row.addView(del, LinearLayout.LayoutParams(dp(48), dp(40)))
                rows.addView(row)
            }
        }
    }

    private fun onScreenHistoryClearClicked() {
        val now = SystemClock.elapsedRealtime()
        val btn = historyClearBtn ?: return
        if (now > historyClearConfirmUntilMs) {
            historyClearConfirmUntilMs = now + 4_000L
            btn.text = "确认清空？再点一次"
            btn.setTextColor(Color.rgb(255, 145, 135))
            statusView?.text = "4 秒内再次点击确认清空全部本地 AI 历史（不影响其他数据）"
            return
        }
        historyClearConfirmUntilMs = 0L
        btn.text = "清空历史"
        btn.setTextColor(Color.rgb(196, 208, 245))
        serviceScope.launch {
            withContext(Dispatchers.IO) { historyRepository.clearAll() }
            activeChatSession = null
            lastAnswerTruncated = false
            if (panelMode == ScreenPanelMode.ASK_HISTORY) renderHistoryRows()
        }
    }

    private fun openHistorySession(sessionId: String) {
        serviceScope.launch {
            val session = withContext(Dispatchers.IO) { historyRepository.get(sessionId) } ?: return@launch
            inFlightJob?.cancel()
            inFlightJob = null
            promptSession = promptSession.copy(requestInFlight = false)
            activeChatSession = session
            panelMode = ScreenPanelMode.ASK_TEXT
            forceTextFromScreenFlag = false
            updateTabStyles()
            updateChatHistoryVisibility()
            questionEdit?.setText("")
            questionEdit?.hint = "输入对该会话的追问（默认仅发文字）"
            val lastA = session.messages.lastOrNull { it.role == "assistant" && it.error == null && it.content.isNotBlank() }
            val textToShow = lastA?.content ?: session.lastError.orEmpty()
            lastResultText = textToShow
            resultView?.text = textToShow
            resultView?.visibility = if (textToShow.isBlank()) View.GONE else View.VISIBLE
            lastAnswerTruncated = session.lastTruncated || lastA?.truncated == true
            continueTruncBtn?.visibility = if (lastAnswerTruncated) View.VISIBLE else View.GONE
            statusView?.text = "已打开「${session.title}」（${session.source.label} · ${session.provider}/${session.model} · ${session.messages.size}条）· 点提示词输入追问或点「继续展开」"
            statusView?.setTextColor(Color.rgb(186, 193, 205))
            renderCurrentContextPreview()
            copyButton?.isEnabled = lastResultText.isNotBlank()
            copyButton?.alpha = if (copyButton?.isEnabled == true) 1f else 0.4f
            exitPromptEditing(hideKeyboard = true, reason = "history_session_open")
            updatePanelPositionForKeyboard()
        }
    }

    private fun onPromptRequestSettled() {
        promptSession = PromptSessionReducer.requestFinished(promptSession)
        val allowSend = currentPlan?.allowed != false
        continueTruncBtn?.visibility = if (lastAnswerTruncated) View.VISIBLE else View.GONE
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
