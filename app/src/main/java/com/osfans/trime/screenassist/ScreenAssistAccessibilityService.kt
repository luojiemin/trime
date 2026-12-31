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
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.preference.PreferenceManager
import com.osfans.trime.BuildConfig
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
import com.osfans.trime.ime.ai.session.AiTranslatePolicy
import com.osfans.trime.ime.ai.session.AiTurnKind
import com.osfans.trime.ime.ai.session.RunTurnParams
import com.osfans.trime.ime.ai.session.RunnerEndpoint
import com.osfans.trime.ime.ai.vocab.VocabBookPolicy
import com.osfans.trime.ime.ai.vocab.VocabBookRuntime
import com.osfans.trime.ime.ai.vocab.VocabEntry
import com.osfans.trime.ime.floating.FloatingImeState
import com.osfans.trime.ime.floating.PolicyRect
import com.osfans.trime.jarvis.vision.JarvisVisionController
import com.osfans.trime.jarvis.voice.JarvisVoiceDialogController
import com.osfans.trime.screenassist.web.WebActionPolicy
import com.osfans.trime.screenassist.web.WebPageFetcher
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
    private var exitAssistBtn: TextView? = null
    private var translateToolBtn: TextView? = null
    private var translateTargetBtn: TextView? = null
    private var readWebToolBtn: TextView? = null
    private var vocabAddBtn: TextView? = null
    private var vocabOpenBtn: TextView? = null
    private var toolChipScroll: HorizontalScrollView? = null
    private var webBox: LinearLayout? = null
    private var webUrlEdit: EditText? = null
    private var webFetchBtn: TextView? = null
    private var webPreviewView: TextView? = null
    private var webSummaryBtn: TextView? = null
    private var webExplainBtn: TextView? = null
    private var webTranslateBtn: TextView? = null
    private var webAskBtn: TextView? = null
    private var webPanelOpen = false
    private var jarvisVoiceController: JarvisVoiceDialogController? = null
    private var jarvisVisionController: JarvisVisionController? = null
    private var jarvisVoiceChipView: TextView? = null
    private var jarvisCameraChipView: TextView? = null
    private var jarvisPickChipView: TextView? = null
    private var jarvisExternalCaptureState = com.osfans.trime.jarvis.vision.ExternalCapturePolicy.State()
    private val jarvisExternalExpectedPackages: Set<String>
        get() = setOf(
            "com.android.camera",
            "com.vivo.camera",
            "com.android.photopicker",
            "com.google.android.photopicker",
            "com.android.providers.media.module",
            "com.android.documentsui",
            "com.google.android.documentsui",
        ) + runCatching {
            packageManager.queryIntentActivities(android.content.Intent("android.media.action.IMAGE_CAPTURE"), 0)
                .mapNotNull { it.activityInfo?.packageName }
        }.getOrDefault(emptyList()) + runCatching {
            packageManager.queryIntentActivities(android.content.Intent("android.provider.action.PICK_IMAGES").setType("image/*"), 0)
                .mapNotNull { it.activityInfo?.packageName }
        }.getOrDefault(emptyList())

    private val jarvisExternalTimeoutRunnable = Runnable {
        handleJarvisExternalTimeout()
    }

    private var screenOffReceiverRegistered = false
    private val screenOffReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: android.content.Intent?) {
            if (intent?.action == android.content.Intent.ACTION_SCREEN_OFF) {
                mainHandler.post {
                    if (panelView != null) closePanel(discard = true, reason = "screen_off_cancel") else releaseJarvisStageA()
                }
            }
        }
    }
    private var lastFetchedWeb: WebPageFetcher.FetchedPage? = null
    private var lastWebFetchErrorCode = ""
    private var lastWebSourceUrl = ""
    private var webFetchJob: Job? = null
    private var vocabAiJob: Job? = null
    private var bubbleMenuView: View? = null
    private var bubbleMenuHideRunnable: Runnable? = null
    private val bubbleMenuButtonRefs = mutableListOf<Pair<String, View>>()

    private val historyRepository by lazy { AiHistoryRuntime.repository(this) }
    private val vocabRepo by lazy { VocabBookRuntime.repository(this) }
    private val webFetcher by lazy { WebPageFetcher() }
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
            val target = keyboardTargetEdit() ?: return@Runnable
            if (panelView == null || !promptSession.editing) return@Runnable
            target.requestFocus()
            inputMethodManager.showSoftInput(target, InputMethodManager.SHOW_IMPLICIT)
            if ((!FloatingImeState.keyboardVisible || !target.isFocused) && showKeyboardRetryCount < 5) {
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
            AppPrefs.ScreenAssist.ENABLED -> mainHandler.post {
                if (!AppPrefs.defaultInstance().screenAssist.enabled.getValue()) {
                    shutdownAssistantViews("pref_disabled")
                } else {
                    updateBubbleVisibility()
                }
            }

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
        if (!screenOffReceiverRegistered) {
            runCatching {
                androidx.core.content.ContextCompat.registerReceiver(
                    this,
                    screenOffReceiver,
                    android.content.IntentFilter(android.content.Intent.ACTION_SCREEN_OFF),
                    androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED,
                )
                screenOffReceiverRegistered = true
            }
        }
        if (!bridgeListenerRegistered) {
            FloatingImeState.addListener(imeBridgeListener)
            bridgeListenerRegistered = true
        }
        updateBubbleVisibility()
        writeDiag("service_connected", "ok", 0, 0, null, 0L)
    }

    private fun preferenceManagerShared() = PreferenceManager.getDefaultSharedPreferences(this)

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (!ScreenAssistLifecyclePolicy.allowsCaptureReadOrNetwork(AppPrefs.defaultInstance().screenAssist.enabled.getValue(), true)) return
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            if (panelView != null && jarvisExternalCaptureState.inFlight && !isDeviceKeyguardLocked()) {
                val activeWin = windows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isActive }?.root
                val activePkgNow = try {
                    activeWin?.packageName?.toString()
                } finally {
                    activeWin?.let { runCatching { it.recycle() } }
                }
                val res = com.osfans.trime.jarvis.vision.ExternalCapturePolicy.onWindowChanged(
                    current = jarvisExternalCaptureState,
                    windowPackage = event.packageName?.toString(),
                    activeAppPackage = activePkgNow,
                    expectedSystemPackages = jarvisExternalExpectedPackages,
                    ownPackageName = packageName,
                    nowElapsedMs = SystemClock.elapsedRealtime(),
                )
                jarvisExternalCaptureState = res.state
                when (res.action) {
                    com.osfans.trime.jarvis.vision.ExternalCapturePolicy.Action.HIDE_PANEL_KEEP_SESSION -> {
                        panelView?.visibility = View.GONE
                        return
                    }

                    com.osfans.trime.jarvis.vision.ExternalCapturePolicy.Action.CLEANUP_CLOSE_SESSION -> {
                        handleJarvisExternalCleanup(res.reason)
                        return
                    }

                    else -> Unit
                }
            }
            val pkg = event.packageName?.toString()
            if (panelView != null && isDeviceKeyguardLocked()) {
                closePanel(discard = true, reason = "keyguard_locked_cancel")
                return
            }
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

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_MODERATE) {
            jarvisVoiceController?.releaseIdleAsrOnMemoryTrim()
        }
    }

    override fun onDestroy() {
        if (screenOffReceiverRegistered) {
            runCatching { unregisterReceiver(screenOffReceiver) }
            screenOffReceiverRegistered = false
        }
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
        webFetchJob?.cancel()
        webFetchJob = null
        vocabAiJob?.cancel()
        vocabAiJob = null
        promptSession = PromptSessionReducer.closed(promptSession)
        FloatingImeState.setScreenAssistSession(false, false)
        removePanelView()
        removeBubbleView()
        removeBubbleMenu()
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

    private var origEventTypesForDormancy: Int? = null
    private var origFlagsForDormancy: Int? = null
    private var a11yEventDormant = false

    private fun applyAccessibilityEventDormancy(dormant: Boolean) {
        if (a11yEventDormant == dormant) return
        val info = runCatching { serviceInfo }.getOrNull() ?: return
        if (dormant) {
            origEventTypesForDormancy = info.eventTypes
            origFlagsForDormancy = info.flags
            info.eventTypes = 0
            info.flags = 0
        } else {
            info.eventTypes = origEventTypesForDormancy ?: (android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or android.view.accessibility.AccessibilityEvent.TYPE_WINDOWS_CHANGED)
            info.flags = origFlagsForDormancy ?: android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        val ok = runCatching {
            setServiceInfo(info)
            true
        }.getOrDefault(false)
        if (ok) {
            a11yEventDormant = dormant
        } else if (!dormant) {
            info.eventTypes = 0
            info.flags = 0
            runCatching { setServiceInfo(info) }
        }
    }

    private fun updateBubbleVisibility() {
        if (!AppPrefs.defaultInstance().screenAssist.enabled.getValue()) {
            applyAccessibilityEventDormancy(true)
            removeBubbleView()
            return
        }
        applyAccessibilityEventDormancy(false)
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
        var longPressed = false
        var longPressRunnable: Runnable? = null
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
                    longPressed = false
                    longPressRunnable?.let { mainHandler.removeCallbacks(it) }
                    val lpRun = Runnable {
                        if (bubbleView === v && !moved) {
                            longPressed = true
                            showBubbleMenu()
                        }
                    }
                    longPressRunnable = lpRun
                    mainHandler.postDelayed(lpRun, 550L)
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val (scrW, scrH) = displaySizePx()
                    val dx = ev.rawX - downRawX
                    val dy = ev.rawY - downRawY
                    if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
                        longPressRunnable?.let { mainHandler.removeCallbacks(it) }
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
                    longPressRunnable?.let { mainHandler.removeCallbacks(it) }
                    if (!moved && !longPressed) {
                        v.performClick()
                    } else if (moved) {
                        applyBubbleDragRelease(params)
                    }
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    longPressRunnable?.let { mainHandler.removeCallbacks(it) }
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
        removeBubbleMenu()
        bubbleView?.let { runCatching { windowManager.removeViewImmediate(it) } }
        bubbleView = null
        bubbleLp = null
    }

    private fun removeBubbleMenu() {
        bubbleMenuHideRunnable?.let { mainHandler.removeCallbacks(it) }
        bubbleMenuHideRunnable = null
        bubbleMenuView?.let { runCatching { windowManager.removeViewImmediate(it) } }
        bubbleMenuView = null
        bubbleMenuButtonRefs.clear()
    }

    private fun showBubbleMenu() {
        removeBubbleMenu()
        val lpAnchor = bubbleLp ?: return
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(5), dp(6), dp(5))
            background = GradientDrawable().apply {
                setColor(Color.rgb(30, 33, 42))
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), Color.rgb(90, 104, 150))
            }
        }

        fun menuBtn(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
            text = label
            textSize = 11f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            isFocusable = false
            setPadding(dp(7), dp(4), dp(7), dp(4))
            setOnClickListener { onClick() }
        }

        val openBtn = menuBtn("打开") {
            removeBubbleMenu()
            onBubbleTapped()
        }
        val exitBtn = menuBtn("退出屏幕助手") {
            removeBubbleMenu()
            exitScreenAssistantCompletely("bubble_menu")
        }
        val vocabBtn = menuBtn("生词本") {
            removeBubbleMenu()
            openVocabBookActivity()
        }
        box.addView(openBtn)
        box.addView(exitBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(4) })
        box.addView(vocabBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(4) })

        val (screenW, screenH) = displaySizePx()
        val estimatedW = dp(235)
        val menuX = (lpAnchor.x + bubbleSizePx() - estimatedW).coerceIn(dp(8), (screenW - estimatedW - dp(8)).coerceAtLeast(dp(8)))
        val belowY = lpAnchor.y + bubbleSizePx() + dp(6)
        val menuY = if (belowY + dp(50) < screenH) belowY else (lpAnchor.y - dp(52)).coerceAtLeast(bubbleMinTop())

        val menuLp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            android.graphics.PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = menuX
            y = menuY
        }
        runCatching {
            windowManager.addView(box, menuLp)
            bubbleMenuView = box
            box.post {
                if (bubbleMenuView === box) {
                    val w = box.width
                    if (w > 0) {
                        menuLp.x = (lpAnchor.x + bubbleSizePx() - w).coerceIn(dp(8), (screenW - w - dp(8)).coerceAtLeast(dp(8)))
                        runCatching { windowManager.updateViewLayout(box, menuLp) }
                    }
                }
            }
            bubbleMenuButtonRefs.clear()
            bubbleMenuButtonRefs.add("menu_open" to openBtn)
            bubbleMenuButtonRefs.add("menu_exit" to exitBtn)
            bubbleMenuButtonRefs.add("menu_vocab" to vocabBtn)
            val hideR = Runnable { removeBubbleMenu() }
            bubbleMenuHideRunnable = hideR
            mainHandler.postDelayed(hideR, 8_000L)
        }
    }

    private fun shutdownAssistantViews(reason: String) {
        applyAccessibilityEventDormancy(true)
        webFetchJob?.cancel()
        webFetchJob = null
        vocabAiJob?.cancel()
        vocabAiJob = null
        removeBubbleMenu()
        inFlightJob?.cancel()
        inFlightJob = null
        screenTurnSeq++
        captureSeq++
        if (panelView != null) {
            exitPromptEditing(hideKeyboard = true, reason = reason)
        }
        panelLp?.let { lp ->
            lp.flags = ScreenAssistWindowPolicy.idleFlags(panelBaseFlags)
            panelView?.let { v -> runCatching { windowManager.updateViewLayout(v, lp) } }
        }
        promptSession = PromptSessionReducer.closed(promptSession)
        FloatingImeState.setScreenAssistSession(false, false)
        activeChatSession = null
        lastAnswerTruncated = false
        pendingSnapshotRefresh = false
        lastFetchedWeb = null
        webPanelOpen = false
        removePanelView()
        removeBubbleView()
        clearCachedData()
        writeDiag("assistant_exited", reason, 0, 0, null, 0L, ScreenSendKind.TEXT_ONLY_USER)
    }

    fun exitScreenAssistantCompletely(reason: String = "user_exit") {
        AppPrefs.defaultInstance().screenAssist.enabled.setValue(false)
        shutdownAssistantViews(reason)
        updateBubbleVisibility()
        Toast.makeText(
            this,
            "已退出屏幕助手：悬浮球与面板已移除，系统无障碍权限保留，服务保持休眠（0截屏0读取0网络）",
            Toast.LENGTH_LONG,
        ).show()
    }

    private fun cancelPromptHideCheck() {
        promptHideRunnable?.let { mainHandler.removeCallbacks(it) }
        promptHideRunnable = null
    }

    private fun removePanelView() {
        releaseJarvisStageA()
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
        exitAssistBtn = null
        translateToolBtn = null
        translateTargetBtn = null
        readWebToolBtn = null
        vocabAddBtn = null
        vocabOpenBtn = null
        toolChipScroll = null
        webBox = null
        webUrlEdit = null
        webFetchBtn = null
        webPreviewView = null
        webSummaryBtn = null
        webExplainBtn = null
        webTranslateBtn = null
        webAskBtn = null
        webPanelOpen = false
    }

    private fun clearScreenshotBitmapCache() {
        thumbView?.setImageDrawable(null)
        cachedJpegBytes?.let { runCatching { it.fill(0) } }
        cachedJpegBytes = null
        cachedThumb?.let { bmp -> if (!bmp.isRecycled) runCatching { bmp.recycle() } }
        cachedThumb = null
    }

    private fun clearCachedData() {
        clearScreenshotBitmapCache()
        cachedSummary = ""
        cachedSelectedText = ""
        cachedFocusedTexts = emptyList()
        thumbView?.setImageDrawable(null)
    }

    private fun closePanel(discard: Boolean, reason: String) {
        val token = questionEdit?.windowToken ?: webUrlEdit?.windowToken ?: panelView?.windowToken
        if (promptSession.editing && token != null) {
            runCatching { inputMethodManager.hideSoftInputFromWindow(token, 0) }
        }
        captureSeq++
        inFlightJob?.cancel()
        inFlightJob = null
        webFetchJob?.cancel()
        webFetchJob = null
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
            keyguardLocked = runCatching { (getSystemService(android.app.KeyguardManager::class.java))?.isKeyguardLocked == true }.getOrDefault(false),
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
        code == "keyguard_locked" -> "设备锁屏未解锁，已拦截"
        code == "incognito_mode" -> "无痕浏览中，已拦截"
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
        if (!ScreenAssistLifecyclePolicy.allowsCaptureReadOrNetwork(AppPrefs.defaultInstance().screenAssist.enabled.getValue(), true)) {
            if (panelView != null) closePanel(discard = true, reason = "disabled_no_read")
            return
        }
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
        buildWebBoxInto(chatBox)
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
            filterTouchesWhenObscured = true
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
            filterTouchesWhenObscured = true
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

        val toolsInner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val exB = mkSmallChip("退出屏幕助手", "screen_assist_exit_assistant") { exitScreenAssistantCompletely("panel_button") }
        exB.setTextColor(Color.rgb(255, 168, 158))
        val trBtn = mkSmallChip("翻译", "screen_assist_translate_tool") { startTranslateToolTurn() }
        val tgBtn = mkSmallChip(AiTranslatePolicy.chipLabel(AppPrefs.defaultInstance().kimi.translateTarget.getValue()), "screen_assist_translate_target") { cycleTranslateTarget() }
        val webBtn = mkSmallChip("读网页", "screen_assist_read_web") { toggleWebPanel() }
        val vaBtn = mkSmallChip("加入生词本", "screen_assist_vocab_add") { addScreenSelectionToVocab() }
        val voBtn = mkSmallChip("生词本", "screen_assist_vocab_open") { openVocabBookActivity() }
        val jvBtn = mkSmallChip("语音对话", "screen_assist_jarvis_voice") { toggleJarvisVoiceSection() }
        val camBtn = mkSmallChip("拍照问图", "screen_assist_jarvis_camera") { openJarvisVisionFromTool("camera") }
        val pickBtn = mkSmallChip("相册选图", "screen_assist_jarvis_pick") { openJarvisVisionFromTool("pick") }
        jarvisVoiceChipView = jvBtn
        jarvisCameraChipView = camBtn
        jarvisPickChipView = pickBtn
        exitAssistBtn = exB
        translateToolBtn = trBtn
        translateTargetBtn = tgBtn
        readWebToolBtn = webBtn
        vocabAddBtn = vaBtn
        vocabOpenBtn = voBtn
        for (chip in listOf(exB, trBtn, tgBtn, webBtn, vaBtn, voBtn, jvBtn, camBtn, pickBtn)) {
            toolsInner.addView(chip, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(6) })
        }
        val toolScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isFocusable = false
        }
        toolScroll.addView(toolsInner)
        toolChipScroll = toolScroll
        chatBox.addView(toolScroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(5) })
        ensureJarvisStageAControllers()
        jarvisVoiceController?.buildPanelView(this)?.let { v ->
            chatBox.addView(v, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
        }
        jarvisVisionController?.buildPanelView(this)?.let { v ->
            chatBox.addView(v, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
        }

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
        root.setOnTouchListener { _, ev ->
            if (ev.actionMasked == MotionEvent.ACTION_DOWN) jarvisVoiceController?.onPanelSurfaceTapped()
            false
        }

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

    private fun buildWebBoxInto(parent: LinearLayout) {
        val wb = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(6), dp(6), dp(6), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.rgb(34, 38, 48))
                cornerRadius = dp(8).toFloat()
            }
        }

        fun chip(label: String, desc: String, onClick: () -> Unit): TextView = TextView(this).apply {
            filterTouchesWhenObscured = true
            text = label
            contentDescription = desc
            textSize = 11f
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(196, 208, 245))
            setPadding(dp(8), dp(5), dp(8), dp(5))
            isFocusable = false
            background = GradientDrawable().apply {
                setColor(Color.rgb(48, 54, 72))
                cornerRadius = dp(7).toFloat()
            }
            setOnClickListener { onClick() }
        }

        val urlE = EditText(this).apply {
            hint = "输入 http(s) 网页链接，如 https://example.com"
            contentDescription = "screen_assist_web_url"
            textSize = 12f
            isSingleLine = true
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = ScreenAssistWindowPolicy.promptImeOptions()
            setTextColor(Color.rgb(20, 24, 33))
            setHintTextColor(Color.rgb(90, 98, 112))
            background = GradientDrawable().apply {
                setColor(Color.rgb(244, 246, 250))
                cornerRadius = dp(7).toFloat()
            }
            setPadding(dp(8), dp(5), dp(8), dp(5))
            setOnTouchListener { _, ev ->
                if (ev.actionMasked == MotionEvent.ACTION_DOWN) focusWebUrlInput()
                false
            }
        }
        webUrlEdit = urlE
        wb.addView(urlE, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val fetchB = chip("读取预览", "screen_assist_web_fetch") { startWebFetch() }
        val closeB = chip("收起网页栏", "screen_assist_web_close_box") { closeWebPanel() }
        webFetchBtn = fetchB
        bar.addView(fetchB, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(8) })
        bar.addView(closeB)
        wb.addView(bar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(5) })

        val pv = TextView(this).apply {
            contentDescription = "screen_assist_web_preview"
            textSize = 12f
            maxLines = 8
            setTextColor(Color.rgb(214, 220, 232))
            text = "静态读取公开网页标题与正文（限 1.5MB / 3 次跳转 / 超时保护，校验 robots 与私网 SSRF，不绕过登录、付费墙或验证码）。"
        }
        webPreviewView = pv
        wb.addView(pv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(5) })

        val actRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val sumB = chip("总结", "screen_assist_web_summary") { startWebActionTurn(WebActionPolicy.WebTask.SUMMARY) }
        val expB = chip("解释", "screen_assist_web_explain") { startWebActionTurn(WebActionPolicy.WebTask.EXPLAIN) }
        val trB = chip("翻译", "screen_assist_web_translate") { startWebActionTurn(WebActionPolicy.WebTask.TRANSLATE) }
        val askB = chip("提问", "screen_assist_web_ask") { startWebActionTurn(WebActionPolicy.WebTask.ASK) }
        webSummaryBtn = sumB
        webExplainBtn = expB
        webTranslateBtn = trB
        webAskBtn = askB
        for (b in listOf(sumB, expB, trB, askB)) {
            actRow.addView(b, LinearLayout.LayoutParams(0, dp(32), 1f).apply { rightMargin = dp(5) })
        }
        wb.addView(actRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })

        webBox = wb
        parent.addView(wb, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
    }

    private fun focusWebUrlInput() {
        webPanelOpen = true
        mainHandler.post { enterPromptEditing(showKeyboard = true) }
    }

    private fun toggleWebPanel() {
        if (webPanelOpen) {
            closeWebPanel()
            return
        }
        webPanelOpen = true
        webBox?.visibility = View.VISIBLE
        updatePanelPositionForKeyboard()
        mainHandler.post { enterPromptEditing(showKeyboard = true) }
    }

    private fun closeWebPanel() {
        webPanelOpen = false
        webBox?.visibility = View.GONE
        updatePanelPositionForKeyboard()
    }

    fun debugSetWebUrl(text: String) {
        webUrlEdit?.let { e ->
            e.setText(text)
            e.setSelection(e.text.length)
        }
    }

    private fun cycleTranslateTarget() {
        val prefs = AppPrefs.defaultInstance().kimi
        val next = AiTranslatePolicy.nextTargetSetting(prefs.translateTarget.getValue())
        prefs.translateTarget.setValue(next)
        translateTargetBtn?.text = AiTranslatePolicy.chipLabel(next)
        statusView?.text = "翻译默认目标语言已切为「${AiTranslatePolicy.settingLabel(next)}」（已保存）"
        statusView?.setTextColor(Color.rgb(186, 193, 205))
    }

    private fun startTranslateToolTurn() {
        val liveSnap = readActiveAppWindow()
        val rawPrompt = questionEdit?.text?.toString()?.trim().orEmpty()
        val defaultP = ScreenSendPlanner.sanitizeDefaultPrompt(AppPrefs.defaultInstance().screenAssist.defaultPrompt.getValue())
        val typedPrompt = if (rawPrompt.isNotBlank() && rawPrompt != defaultP) rawPrompt else ""
        val decision = if (panelMode == ScreenPanelMode.ASK_TEXT) {
            ScreenTextContextPolicy.buildDecision(liveSnap.selectedText, liveSnap.focusedTexts, liveSnap.summary.ifBlank { cachedSummary }, "翻译")
        } else {
            null
        }
        val sourceText = when {
            panelMode == ScreenPanelMode.ASK_TEXT && decision != null && decision.contextText.isNotBlank() -> decision.contextText
            cachedSelectedText.isNotBlank() -> cachedSelectedText
            cachedSummary.isNotBlank() -> cachedSummary
            typedPrompt.isNotBlank() -> typedPrompt
            else -> ""
        }.take(AiTranslatePolicy.MAX_SOURCE_CHARS).trim()

        if (sourceText.isBlank()) {
            statusView?.text = "没有可翻译的文本内容，请先在页面选中文字或在提示词输入待翻译文本"
            statusView?.setTextColor(Color.rgb(255, 195, 100))
            return
        }
        val setting = AppPrefs.defaultInstance().kimi.translateTarget.getValue()
        val targetLabel = AiTranslatePolicy.targetLanguageName(setting, sourceText)
        activeChatSession = null
        lastAnswerTruncated = false
        executeScreenSessionTurn(
            question = sourceText.take(500),
            forcedKind = AiTurnKind.NEW_TOPIC,
            forceTextFromScreen = false,
            customModelUserText = AiTranslatePolicy.modelUserText(sourceText),
            customStoreUserText = AiTranslatePolicy.storeUserText(sourceText, targetLabel),
            customSource = AiSessionSource.TRANSLATE,
            customSystemPrompt = AiTranslatePolicy.systemPromptForTarget(targetLabel),
        )
    }

    private fun startWebFetch() {
        val enabledPref = AppPrefs.defaultInstance().screenAssist.enabled.getValue()
        if (!ScreenAssistLifecyclePolicy.allowsCaptureReadOrNetwork(enabledPref = enabledPref, accessibilityGranted = serviceInfo != null)) {
            lastFetchedWeb = null
            lastWebFetchErrorCode = "disabled_or_dormant"
            statusView?.text = "屏幕助手未开启或已休眠，已阻止网页读取"
            statusView?.setTextColor(Color.rgb(255, 145, 135))
            writeDiag("web_fetch_blocked", "disabled_or_dormant", 0, 0, null, 0L, ScreenSendKind.TEXT_ONLY_USER)
            return
        }
        val liveSnap = readActiveAppWindow()
        val webGateCtx = buildGateContext(
            pkg = liveSnap.pkg.ifBlank { cachedPkg },
            inputType = liveSnap.inputType,
            focusedPwd = liveSnap.focusedPassword,
            secureFlag = cachedHasSecureFlag,
            screenshotErr = null,
        )
        val webGate = ScreenSafetyGate.decide(
            ctx = webGateCtx.copy(screenshotErrorCode = null),
            nowMs = SystemClock.elapsedRealtime(),
            lastCaptureAtMs = 0L,
            cooldownUntilMs = 0L,
            minIntervalMs = 1_000L,
        )
        if (!webGate.allowed) {
            lastFetchedWeb = null
            lastWebFetchErrorCode = webGate.code
            webPreviewView?.text = "已拦截网页读取：${webGate.message}"
            statusView?.text = webGate.message
            statusView?.setTextColor(Color.rgb(255, 145, 135))
            writeDiag("web_fetch_blocked", webGate.code, 0, 0, null, 0L, ScreenSendKind.TEXT_ONLY_USER)
            return
        }
        if (webFetchJob?.isActive == true) return
        val rawUrl = webUrlEdit?.text?.toString()?.trim().orEmpty()
        if (rawUrl.isBlank()) {
            statusView?.text = "请先输入 http(s) 网页链接"
            return
        }
        val syntax = com.osfans.trime.screenassist.web.WebUrlSafety.validateUrlSyntax(rawUrl)
        if (!syntax.allowed) {
            lastFetchedWeb = null
            lastWebFetchErrorCode = syntax.code
            webPreviewView?.text = "链接不安全或格式不支持（${syntax.code}）：${syntax.message}"
            statusView?.text = syntax.message
            writeDiag("web_fetch_error", syntax.code, 0, 0, null, 0L, ScreenSendKind.TEXT_ONLY_USER)
            return
        }
        exitPromptEditing(hideKeyboard = true, reason = "web_fetch_start")
        webFetchBtn?.isEnabled = false
        lastWebFetchErrorCode = ""
        statusView?.text = "正在本地读取网页预览（限跳转3次/2MB，不绕过登录或验证）…"
        statusView?.setTextColor(Color.rgb(255, 220, 130))
        writeDiag("web_fetching", "in_flight", rawUrl.length, 0, null, 0L, ScreenSendKind.TEXT_ONLY_USER)
        webFetchJob = serviceScope.launch {
            if (!ScreenAssistLifecyclePolicy.allowsCaptureReadOrNetwork(
                    enabledPref = AppPrefs.defaultInstance().screenAssist.enabled.getValue(),
                    accessibilityGranted = serviceInfo != null,
                )
            ) {
                return@launch
            }
            val result = withContext(Dispatchers.IO) { webFetcher.fetch(rawUrl, checkRobots = true) }
            if (panelView == null) return@launch
            webFetchBtn?.isEnabled = true
            webFetchJob = null
            when (result) {
                is WebPageFetcher.FetchResult.Success -> {
                    val page = result.page
                    lastFetchedWeb = page
                    lastWebSourceUrl = page.finalUrl
                    val budgetNote = if (page.truncated) "（已按正文字数预算截断）" else ""
                    webPreviewView?.text = "标题：${page.title}\n正文字符数：${page.text.length} 字（页面提取共 ${page.totalTextChars} 字）$budgetNote\n预览：\n${page.previewText}"
                    statusView?.text = "网页本地预览就绪（正文 ${page.text.length} 字）· 请点下方「总结/解释/翻译/提问」"
                    statusView?.setTextColor(Color.rgb(123, 227, 168))
                    writeDiag("web_preview_ready", "ok", page.text.length, 0, page.httpStatus, 0L, ScreenSendKind.TEXT_ONLY_USER)
                }

                is WebPageFetcher.FetchResult.Failure -> {
                    lastFetchedWeb = null
                    lastWebFetchErrorCode = result.code
                    webPreviewView?.text = "未能读取网页（${result.code}）：${result.message}"
                    statusView?.text = result.message.take(80)
                    statusView?.setTextColor(Color.rgb(255, 145, 135))
                    writeDiag("web_fetch_error", result.code, rawUrl.length, 0, result.httpStatus, 0L, ScreenSendKind.TEXT_ONLY_USER)
                }
            }
        }
    }

    private fun startWebActionTurn(task: WebActionPolicy.WebTask) {
        val page = lastFetchedWeb
        if (page == null) {
            statusView?.text = "请先输入链接并点「读取预览」成功后再选动作"
            statusView?.setTextColor(Color.rgb(255, 195, 100))
            return
        }
        val rawQ = questionEdit?.text?.toString()?.trim().orEmpty()
        val defaultP = ScreenSendPlanner.sanitizeDefaultPrompt(AppPrefs.defaultInstance().screenAssist.defaultPrompt.getValue())
        val userQ = if (rawQ == defaultP) "" else rawQ
        if (task == WebActionPolicy.WebTask.ASK && userQ.isBlank()) {
            statusView?.text = "请先在下方提示词输入想问网页的问题，再点「提问」"
            statusView?.setTextColor(Color.rgb(255, 195, 100))
            return
        }
        val setting = AppPrefs.defaultInstance().kimi.translateTarget.getValue()
        val targetLabel = AiTranslatePolicy.targetLanguageName(setting, page.text.take(2_000))
        val spec = WebActionPolicy.buildTurn(task, page.title, page.finalUrl, page.text, userQ, targetLabel)

        webPanelOpen = false
        webBox?.visibility = View.GONE
        panelMode = ScreenPanelMode.ASK_TEXT
        updateTabStyles()
        updateChatHistoryVisibility()
        activeChatSession = null
        lastAnswerTruncated = false
        executeScreenSessionTurn(
            question = userQ.ifBlank { task.label },
            forcedKind = AiTurnKind.NEW_TOPIC,
            forceTextFromScreen = false,
            customModelUserText = spec.modelUserText,
            customStoreUserText = spec.storeUserText,
            customSource = AiSessionSource.WEB_PAGE,
            customSystemPrompt = spec.systemPrompt,
        )
    }

    private fun addScreenSelectionToVocab() {
        val now = SystemClock.elapsedRealtime()
        val liveSnap = readActiveAppWindow()
        val gateCtx = buildGateContext(
            pkg = liveSnap.pkg.ifBlank { cachedPkg },
            inputType = liveSnap.inputType,
            focusedPwd = liveSnap.focusedPassword,
            secureFlag = cachedHasSecureFlag,
            screenshotErr = null,
        )
        val gate = ScreenSafetyGate.decide(gateCtx.copy(screenshotErrorCode = null), nowMs = now, lastCaptureAtMs = 0L, cooldownUntilMs = cooldownUntilMs, minIntervalMs = 1_000L)
        if (!gate.allowed) {
            statusView?.text = "生词未保存（隐私闸拦截）：${gate.message}"
            statusView?.setTextColor(Color.rgb(255, 145, 135))
            writeDiag("vocab_add_blocked", gate.code, 0, 0, null, 0L, ScreenSendKind.TEXT_ONLY_USER)
            return
        }
        val term = VocabBookPolicy.normalizeTerm(liveSnap.selectedText.ifBlank { cachedSelectedText })
        if (!VocabBookPolicy.isWordOrPhrase(term)) {
            statusView?.text = "请先在页面选中一个单词或短语（不超过80字且非长句）再加入生词本"
            statusView?.setTextColor(Color.rgb(255, 195, 100))
            return
        }
        val contextText = liveSnap.focusedTexts.joinToString(" ").ifBlank { liveSnap.summary.ifBlank { cachedSummary } }.ifBlank { term }.take(VocabBookPolicy.MAX_CONTEXT_CHARS)
        val prefillMeaning = if (activeChatSession?.source == AiSessionSource.TRANSLATE && lastResultText.isNotBlank()) {
            lastResultText.take(VocabBookPolicy.MAX_MEANING_CHARS)
        } else {
            ""
        }
        val isWebSession = activeChatSession?.source == AiSessionSource.WEB_PAGE
        val nowMs = System.currentTimeMillis()
        val entry = VocabEntry(
            id = VocabBookPolicy.newId(),
            term = term,
            context = contextText,
            meaning = prefillMeaning,
            sourceUrl = if (isWebSession) lastWebSourceUrl else "",
            pageTitle = if (isWebSession) lastFetchedWeb?.title.orEmpty() else "",
            createdAtMs = nowMs,
            updatedAtMs = nowMs,
            sourcePackage = liveSnap.pkg.ifBlank { cachedPkg },
        )
        serviceScope.launch {
            val saved = withContext(Dispatchers.IO) { vocabRepo.upsert(entry) }
            val count = withContext(Dispatchers.IO) { vocabRepo.list().size }
            statusView?.text = if (prefillMeaning.isNotBlank()) {
                "已加入本地生词本「${saved.term}」（带入本地译文释义，共 $count 条）"
            } else {
                "已加入本地生词本「${saved.term}」（共 $count 条，仅存本地）"
            }
            statusView?.setTextColor(Color.rgb(123, 227, 168))
            if (prefillMeaning.isBlank() && AppPrefs.defaultInstance().kimi.vocabAutoMeaning.getValue()) {
                requestServiceVocabAiMeaning(saved)
            }
        }
    }

    private fun requestServiceVocabAiMeaning(e: VocabEntry) {
        val prefs = AppPrefs.defaultInstance()
        val gate = ScreenSafetyGate.decide(
            ScreenSafetyGate.ContextSnapshot(
                enabled = true,
                accessibilityGranted = true,
                packageName = e.sourcePackage.ifBlank { packageName },
                extraBlacklist = prefs.screenAssist.blacklistExtra.getValue(),
            ),
            nowMs = SystemClock.elapsedRealtime(),
        )
        if (!gate.allowed) return
        val providerId = AiProviderId.fromWire(prefs.kimi.chatProvider.getValue())
        val ep = ProviderEndpointResolver.resolve(this, providerId, vision = false)
        if (ep.apiKey.isNullOrBlank()) return
        vocabAiJob?.cancel()
        vocabAiJob = serviceScope.launch {
            val result = sessionRunner.runTurn(
                RunTurnParams(
                    sessionId = "vocab-sa-" + e.id,
                    source = AiSessionSource.KEYBOARD_ASK,
                    existingSession = null,
                    userText = AiTranslatePolicy.vocabAiMeaningPrompt(e.term, e.context),
                    storeUserText = e.term,
                    kind = AiTurnKind.NEW_TOPIC,
                    provider = providerId,
                    endpoint = RunnerEndpoint(ep.baseUrl, ep.apiKey, ep.model),
                    baseSystemPrompt = "你是简明词典助手，只给单词或短语的准确释义与语境含义，不输出无关内容。",
                    length = AiAnswerLength.BRIEF,
                    deepMode = false,
                    allowNetwork = true,
                    allowPersist = false,
                ),
            )
            if (result is AiSessionResult.Ok) {
                withContext(Dispatchers.IO) { vocabRepo.updateMeaning(e.id, result.answerText) }
                if (panelView != null) statusView?.text = "已补充生词「${e.term}」的 AI 释义（仅存生词本，未写问历史）"
            }
        }
    }

    private fun openVocabBookActivity() {
        runCatching {
            startActivity(
                Intent(this, com.osfans.trime.ui.vocab.VocabBookActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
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
        if (panelView == null) return
        enterPromptEditing(showKeyboard = true)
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

    private fun keyboardTargetEdit(): EditText? = when {
        webPanelOpen && webUrlEdit != null -> webUrlEdit
        panelMode == ScreenPanelMode.ASK_HISTORY -> historySearchEdit ?: questionEdit
        else -> questionEdit
    }

    private fun enterPromptEditing(showKeyboard: Boolean) {
        val view = panelView ?: return
        val targetEdit = keyboardTargetEdit() ?: return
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
        if (targetEdit !== questionEdit) questionEdit?.clearFocus()
        if (targetEdit !== historySearchEdit) historySearchEdit?.clearFocus()
        targetEdit.requestFocus()
        targetEdit.setSelection(targetEdit.text.length)
        if (showKeyboard) scheduleShowKeyboardOnPrompt()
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
        historySearchEdit?.clearFocus()
        webUrlEdit?.clearFocus()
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
            .put("assistantEnabledPref", AppPrefs.defaultInstance().screenAssist.enabled.getValue())
            .put("bubbleMenuShown", bubbleMenuView != null)
            .put(
                "bubbleMenuControls",
                org.json.JSONArray().apply {
                    for ((name, v) in bubbleMenuButtonRefs) {
                        if (v.isShown && v.width > 0) put(panelBtnObj(name, v))
                    }
                },
            )
            .put("jarvisVoiceSectionVisible", jarvisVoiceController?.debugIsSectionVisible() == true)
            .put("jarvisVoicePhase", jarvisVoiceController?.debugPhaseName() ?: "NONE")
            .put("jarvisVoiceMicActive", jarvisVoiceController?.debugMicActive() == true)
            .put("jarvisVoiceTtsActive", jarvisVoiceController?.debugTtsActive() == true)
            .put("jarvisVoiceSessionActive", jarvisVoiceController?.debugSessionActive() == true)
            .put("jarvisVoiceStatusNote", jarvisVoiceController?.debugStatusNote() ?: "")
            .put("jarvisVoiceAwaitingAsrFinal", jarvisVoiceController?.debugAwaitingAsrFinal() == true)
            .put("jarvisExternalCaptureInFlight", jarvisExternalCaptureState.inFlight)
            .put("jarvisExternalCaptureRequestId", jarvisExternalCaptureState.requestId ?: "")
            .put("jarvisVisionSectionVisible", jarvisVisionController?.debugIsSectionVisible() == true)
            .put("jarvisVisionHasPendingImage", jarvisVisionController?.debugHasPendingImage() == true)
            .put("jarvisVisionMaxEdge", jarvisVisionController?.debugPendingImageMaxEdge() ?: 0)
            .put("jarvisVisionExifStripped", jarvisVisionController?.debugPendingImageExifStripped() == true)
            .put("jarvisVisionBytes", jarvisVisionController?.debugPendingBytes() ?: 0)
            .put("webPanelOpen", webBox?.visibility == View.VISIBLE)
            .put("webUrlFocused", webUrlEdit?.isFocused == true)
            .put("webPreviewText", webPreviewView?.text?.toString() ?: "")
            .put("webUrlText", webUrlEdit?.text?.toString() ?: "")
            .put("webFetchErrorCode", lastWebFetchErrorCode)
            .put("hasFetchedWebPage", lastFetchedWeb != null)
            .put("lastFetchedWebTextLength", lastFetchedWeb?.text?.length ?: 0)
            .put("webFetchInFlight", webFetchJob?.isActive == true)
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
                    put(panelBtnObj("exit_assist", exitAssistBtn))
                    put(panelBtnObj("translate", translateToolBtn))
                    put(panelBtnObj("translate_target", translateTargetBtn))
                    put(panelBtnObj("read_web", readWebToolBtn))
                    put(panelBtnObj("vocab_add", vocabAddBtn))
                    put(panelBtnObj("vocab_open", vocabOpenBtn))
                    put(panelBtnObj("web_url", webUrlEdit))
                    put(panelBtnObj("web_fetch", webFetchBtn))
                    put(panelBtnObj("web_summary", webSummaryBtn))
                    put(panelBtnObj("web_explain", webExplainBtn))
                    put(panelBtnObj("web_translate", webTranslateBtn))
                    put(panelBtnObj("web_ask", webAskBtn))
                    put(panelBtnObj("jarvis_voice_tool", jarvisVoiceChipView))
                    put(panelBtnObj("jarvis_camera_tool", jarvisCameraChipView))
                    put(panelBtnObj("jarvis_pick_tool", jarvisPickChipView))
                    for ((name, v) in jarvisVoiceController?.debugButtons() ?: emptyMap()) {
                        if (v.isShown && v.width > 0) put(panelBtnObj(name, v))
                    }
                    for ((name, v) in jarvisVisionController?.debugButtons() ?: emptyMap()) {
                        if (v.isShown && v.width > 0) put(panelBtnObj(name, v))
                    }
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
        jarvisVoiceController?.cancelSession()
        if (panelMode == newMode) return
        webPanelOpen = false
        webBox?.visibility = View.GONE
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
        customModelUserText: String? = null,
        customStoreUserText: String? = null,
        customSource: AiSessionSource? = null,
        customSystemPrompt: String? = null,
    ) {
        if (inFlightJob?.isActive == true) return
        if (panelMode == ScreenPanelMode.ASK_HISTORY) return
        val isToolCustomTurn = customModelUserText != null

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
        val isTextOnlyTurn = isToolCustomTurn || kind in setOf(AiTurnKind.FOLLOW_UP, AiTurnKind.EXPAND, AiTurnKind.CONTINUE_TRUNCATED) ||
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

        if (kind == AiTurnKind.NEW_TOPIC && question.trim().isBlank() && !isToolCustomTurn) {
            statusView?.text = "请先输入问题内容"
            return
        }

        val prefs = AppPrefs.defaultInstance().screenAssist
        val providerId = if (isToolCustomTurn) AiProviderId.fromWire(prefs.provider.getValue()) else baseSession?.let { AiProviderId.fromWire(it.provider) } ?: AiProviderId.fromWire(prefs.provider.getValue())
        val planAttachImage = if (isToolCustomTurn) {
            false
        } else {
            when (kind) {
                AiTurnKind.NEW_TOPIC -> !isTextOnlyTurn && plan.attachImage && hasImage
                AiTurnKind.UPDATE_SNAPSHOT -> plan.attachImage && hasImage
                else -> false
            }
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
        val source = customSource ?: baseSession?.source ?: (if (planAttachImage) AiSessionSource.SCREEN_IMAGE else AiSessionSource.SCREEN_TEXT)
        val attachImg: AiImagePart? = if (planAttachImage && cachedJpegBytes != null) {
            AiImagePart("image/jpeg", Base64.encodeToString(cachedJpegBytes, Base64.NO_WRAP))
        } else {
            null
        }
        val hasSummaryContext = !isToolCustomTurn && (source == AiSessionSource.SCREEN_IMAGE || plan.includeSummaryInPrompt || kind == AiTurnKind.UPDATE_SNAPSHOT)
        val initialTextDecision = if (kind == AiTurnKind.NEW_TOPIC && panelMode == ScreenPanelMode.ASK_TEXT && !isToolCustomTurn) {
            val summaryForDecision = liveSnap.summary.ifBlank { cachedSummary }
            ScreenTextContextPolicy.buildDecision(liveSnap.selectedText, liveSnap.focusedTexts, summaryForDecision, q)
        } else {
            null
        }
        val modelUserText = if (isToolCustomTurn) {
            customModelUserText.orEmpty().take(16_000)
        } else {
            when (kind) {
                AiTurnKind.FOLLOW_UP -> q

                AiTurnKind.EXPAND, AiTurnKind.CONTINUE_TRUNCATED -> q

                else -> when {
                    initialTextDecision != null && initialTextDecision.source != TextContextSource.MANUAL_ONLY -> ScreenTextContextPolicy.modelPromptFor(initialTextDecision, q)
                    hasSummaryContext -> ScreenPromptBuilder.buildUserPayload(cachedSummary, q)
                    else -> ScreenSendPlanner.userPromptFor(ScreenSendKind.TEXT_ONLY_USER, "", q)
                }
            }
        }
        val storeUserText = if (isToolCustomTurn) {
            customStoreUserText.orEmpty().ifBlank { q }
        } else {
            when (kind) {
                AiTurnKind.FOLLOW_UP -> q

                else -> when {
                    initialTextDecision != null -> modelUserText
                    hasSummaryContext -> ScreenPromptBuilder.buildUserPayload(cachedSummary, q)
                    else -> q
                }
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
        val lengthPref = AiAnswerLength.fromWire(AppPrefs.defaultInstance().kimi.answerLength.getValue())
        val length = if (isToolCustomTurn && lengthPref == AiAnswerLength.BRIEF) AiAnswerLength.STANDARD else lengthPref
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
                        baseSystemPrompt = customSystemPrompt ?: ScreenSendPlanner.systemPromptFor(basePromptKind),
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
        clearScreenshotBitmapCache()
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

    private var lastDiagSig = ""
    private var lastDiagWriteElapsedMs = 0L

    private fun writeDiag(state: String, reasonCode: String, charCount: Int, imageBytes: Int, httpStatus: Int?, elapsedMs: Long, kind: ScreenSendKind = ScreenSendKind.IMAGE_WITH_CONTEXT) {
        val nowElapsed = SystemClock.elapsedRealtime()
        val sig = "$state|$reasonCode|$charCount|$imageBytes|$httpStatus|${panelMode.name}|${kind.name}"
        val dragLike = state.startsWith("bubble_")
        val minGapMs = if (dragLike) 2_000L else 1_000L
        if (nowElapsed - lastDiagWriteElapsedMs < minGapMs && (dragLike || sig == lastDiagSig)) return
        lastDiagSig = sig
        lastDiagWriteElapsedMs = nowElapsed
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

    private fun isDeviceKeyguardLocked(): Boolean = runCatching { getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked == true }.getOrDefault(false)

    private fun handleJarvisExternalTimeout() {
        val now = SystemClock.elapsedRealtime()
        val res = com.osfans.trime.jarvis.vision.ExternalCapturePolicy.onTimeout(jarvisExternalCaptureState, now)
        when (res.action) {
            com.osfans.trime.jarvis.vision.ExternalCapturePolicy.Action.CLEANUP_CLOSE_SESSION -> handleJarvisExternalCleanup(res.reason)

            com.osfans.trime.jarvis.vision.ExternalCapturePolicy.Action.HIDE_PANEL_KEEP_SESSION -> {
                jarvisExternalCaptureState = res.state
                if (res.state.inFlight) {
                    val remain = (com.osfans.trime.jarvis.vision.ExternalCapturePolicy.TIMEOUT_MS - (now - res.state.startedAtElapsedMs)).coerceAtLeast(500L)
                    mainHandler.postDelayed(jarvisExternalTimeoutRunnable, remain)
                }
            }

            else -> Unit
        }
    }

    private fun handleJarvisExternalCleanup(reason: String) {
        mainHandler.removeCallbacks(jarvisExternalTimeoutRunnable)
        jarvisExternalCaptureState = com.osfans.trime.jarvis.vision.ExternalCapturePolicy.State()
        jarvisVisionController?.clearAndCancel(reason)
        if (panelView != null) closePanel(discard = true, reason = reason)
    }

    private fun releaseJarvisStageA() {
        jarvisExternalCaptureState = com.osfans.trime.jarvis.vision.ExternalCapturePolicy.State()
        mainHandler.removeCallbacks(jarvisExternalTimeoutRunnable)
        jarvisVoiceController?.releaseAll()
        jarvisVisionController?.releaseAll()
        jarvisVoiceController = null
        jarvisVisionController = null
        jarvisVoiceChipView = null
        jarvisCameraChipView = null
        jarvisPickChipView = null
    }

    private fun ensureJarvisStageAControllers() {
        if (jarvisVoiceController == null) {
            jarvisVoiceController = JarvisVoiceDialogController(
                this,
                object : JarvisVoiceDialogController.Callbacks {
                    override fun sessionScope() = serviceScope
                    override fun runner() = sessionRunner
                    override fun currentVoiceSession(): AiChatSession? = activeChatSession
                    override fun onSessionUpdated(session: AiChatSession?) {
                        activeChatSession = session
                        copyButton?.isEnabled = lastResultText.isNotBlank()
                    }

                    override fun checkVoiceGate(): ScreenSafetyGate.Decision = jarvisSafetyDecision()

                    override fun showAnswerText(text: String, isPartial: Boolean) = jarvisShowAnswerText(text)

                    override fun onVoiceDebugEvent(state: String, reason: String, extraChars: Int) {
                        writeDiag(state, reason, extraChars, 0, null, 0L, ScreenSendKind.TEXT_ONLY_USER)
                    }
                },
            )
        }
        if (jarvisVisionController == null) {
            jarvisVisionController = JarvisVisionController(
                this,
                object : JarvisVisionController.Callbacks {
                    override fun sessionScope() = serviceScope
                    override fun runner() = sessionRunner
                    override fun onSessionUpdated(session: AiChatSession?) {
                        activeChatSession = session
                    }

                    override fun onExternalCaptureLaunched(requestId: String, mode: String) {
                        mainHandler.post {
                            val res = com.osfans.trime.jarvis.vision.ExternalCapturePolicy.launch(
                                requestId = requestId,
                                mode = mode,
                                nowElapsedMs = SystemClock.elapsedRealtime(),
                                originHostPackage = cachedPkg,
                            )
                            jarvisExternalCaptureState = res.state
                            mainHandler.removeCallbacks(jarvisExternalTimeoutRunnable)
                            mainHandler.postDelayed(
                                jarvisExternalTimeoutRunnable,
                                (com.osfans.trime.jarvis.vision.ExternalCapturePolicy.TIMEOUT_MS - 200L).coerceAtLeast(1_000L),
                            )
                            if (res.action == com.osfans.trime.jarvis.vision.ExternalCapturePolicy.Action.HIDE_PANEL_KEEP_SESSION) {
                                panelView?.visibility = View.GONE
                            }
                        }
                    }

                    override fun onExternalCaptureAborted(requestId: String) {
                        mainHandler.post {
                            val res = com.osfans.trime.jarvis.vision.ExternalCapturePolicy.onBackOrCancel(
                                jarvisExternalCaptureState,
                                "external_start_exception_rollback",
                            )
                            jarvisExternalCaptureState = res.state
                            mainHandler.removeCallbacks(jarvisExternalTimeoutRunnable)
                            panelView?.let { pv ->
                                pv.visibility = View.VISIBLE
                                updatePanelPositionForKeyboard()
                            }
                        }
                    }

                    override fun onExternalCaptureFinished(requestId: String) {
                        mainHandler.post {
                            val res = com.osfans.trime.jarvis.vision.ExternalCapturePolicy.onProxyFinished(
                                jarvisExternalCaptureState,
                                requestId,
                                SystemClock.elapsedRealtime(),
                            )
                            if (res.action != com.osfans.trime.jarvis.vision.ExternalCapturePolicy.Action.IDLE) {
                                jarvisExternalCaptureState = res.state
                                mainHandler.removeCallbacks(jarvisExternalTimeoutRunnable)
                            }
                            if (res.action == com.osfans.trime.jarvis.vision.ExternalCapturePolicy.Action.RESTORE_PANEL_HANDLE_RESULT) {
                                panelView?.visibility = View.VISIBLE
                                updatePanelPositionForKeyboard()
                            } else if (res.action == com.osfans.trime.jarvis.vision.ExternalCapturePolicy.Action.CLEANUP_CLOSE_SESSION) {
                                handleJarvisExternalCleanup(res.reason)
                            }
                        }
                    }

                    override fun checkVisionGate(): ScreenSafetyGate.Decision = jarvisSafetyDecision()

                    override fun getQuestionText(): String = questionEdit?.text?.toString()?.trim().orEmpty()

                    override fun showAnswerText(text: String, isPartial: Boolean) = jarvisShowAnswerText(text)

                    override fun onVisionDebugEvent(state: String, reason: String, imageBytes: Int) {
                        writeDiag(state, reason, imageBytes, 0, null, 0L, ScreenSendKind.TEXT_ONLY_USER)
                    }
                },
            )
        }
    }

    private fun jarvisSafetyDecision(): ScreenSafetyGate.Decision {
        val snap = readActiveAppWindow()
        val gateCtx = buildGateContext(
            pkg = snap.pkg.ifBlank { cachedPkg },
            inputType = snap.inputType,
            focusedPwd = snap.focusedPassword,
            secureFlag = cachedHasSecureFlag,
            screenshotErr = null,
        )
        return ScreenSafetyGate.decide(
            ctx = gateCtx.copy(screenshotErrorCode = null),
            nowMs = SystemClock.elapsedRealtime(),
            lastCaptureAtMs = 0L,
            cooldownUntilMs = 0L,
            minIntervalMs = 1_000L,
        )
    }

    private fun jarvisShowAnswerText(text: String) {
        mainHandler.post {
            lastResultText = text
            resultView?.text = text
            resultView?.visibility = View.VISIBLE
            copyButton?.isEnabled = text.isNotBlank()
        }
    }

    private fun toggleJarvisVoiceSection() {
        ensureJarvisStageAControllers()
        val show = !(jarvisVoiceController?.debugIsSectionVisible() == true)
        if (show) jarvisVisionController?.showSection(false)
        jarvisVoiceController?.showSection(show)
        updatePanelPositionForKeyboard()
    }

    private fun openJarvisVisionFromTool(mode: String) {
        ensureJarvisStageAControllers()
        jarvisVoiceController?.showSection(false)
        jarvisVisionController?.showSection(true)
        updatePanelPositionForKeyboard()
        if (mode == "camera") jarvisVisionController?.launchCamera() else jarvisVisionController?.launchPhotoPicker()
    }

    fun debugInjectJarvisVoiceTranscript(text: String) {
        if (!BuildConfig.DEBUG) return
        ensureJarvisStageAControllers()
        jarvisVoiceController?.showSection(true)
        jarvisVoiceController?.debugInjectSyntheticTranscript(text)
    }

    fun debugSimulateHungVoiceFinalize() {
        if (!BuildConfig.DEBUG) return
        mainHandler.post { jarvisVoiceController?.debugSimulateHungFinalizeForTest() }
    }

    fun debugTriggerVoiceNoisy() {
        if (!BuildConfig.DEBUG) return
        mainHandler.post { jarvisVoiceController?.debugTriggerNoisyForTest() }
    }

    fun debugLoadJarvisSyntheticImage() {
        if (!BuildConfig.DEBUG) return
        ensureJarvisStageAControllers()
        jarvisVisionController?.showSection(true)
        jarvisVisionController?.debugLoadSyntheticImageForTest()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    companion object {
        const val DIAG_FILE = "screen_assist_diag.json"

        @Volatile
        var instance: ScreenAssistAccessibilityService? = null
            private set
    }
}
