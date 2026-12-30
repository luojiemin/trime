/*
 * SPDX-FileCopyrightText: 2015 - 2025 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.core

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.Context
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.RectF
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.CursorAnchorInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InlineSuggestionsRequest
import android.view.inputmethod.InlineSuggestionsResponse
import android.widget.FrameLayout
import android.widget.Toast
import androidx.annotation.Keep
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.lifecycle.lifecycleScope
import com.osfans.trime.core.KeyModifiers
import com.osfans.trime.core.KeyValue
import com.osfans.trime.core.RimeApi
import com.osfans.trime.core.RimeKeyMapping
import com.osfans.trime.core.RimeMessage
import com.osfans.trime.daemon.RimeDaemon
import com.osfans.trime.daemon.RimeSession
import com.osfans.trime.data.prefs.AppPrefs
import com.osfans.trime.data.prefs.PreferenceDelegate
import com.osfans.trime.data.prefs.PreferenceDelegateProvider
import com.osfans.trime.data.theme.ColorManager
import com.osfans.trime.data.theme.ThemeManager
import com.osfans.trime.data.theme.ThemeScope
import com.osfans.trime.ime.composition.CandidatesView
import com.osfans.trime.ime.floating.FloatingImeState
import com.osfans.trime.ime.floating.FloatingKeyboardPolicy
import com.osfans.trime.ime.floating.PolicyRect
import com.osfans.trime.ime.keyboard.InputFeedbackManager
import com.osfans.trime.ime.keyboard.SelectionModeLogic
import com.osfans.trime.ime.keyboard.TextSelectionMode
import com.osfans.trime.receiver.RimeIntentReceiver
import com.osfans.trime.util.any
import com.osfans.trime.util.findSectionFrom
import com.osfans.trime.util.forceShowSelf
import com.osfans.trime.util.monitorCursorAnchor
import com.osfans.trime.util.styledFloat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.consumeEach
import kotlinx.coroutines.launch
import splitties.systemservices.clipboardManager
import splitties.systemservices.inputMethodManager
import timber.log.Timber

/** [輸入法][InputMethodService]主程序  */

open class TrimeInputMethodService : LifecycleInputMethodService() {
    private lateinit var rime: RimeSession
    private val jobs = Channel<Job>(capacity = Channel.UNLIMITED)

    private val prefs = AppPrefs.defaultInstance()
    private lateinit var decorView: View
    private lateinit var contentView: FrameLayout
    private lateinit var lastKnownConfig: Configuration
    private var inputView: InputView? = null
    private var candidatesView: CandidatesView? = null
    private val navBarManager = NavigationBarManager()
    private val inputDeviceManager = InputDeviceManager { useVirtualKeyboard, useCandidatesView ->
        postRimeJob {
            setCandidatePagingMode(useCandidatesView)
        }
        currentInputConnection?.monitorCursorAnchor(useCandidatesView)
        val scope = themeScope ?: return@InputDeviceManager
        window.window?.let {
            navBarManager.evaluate(it, useVirtualKeyboard, scope.colors)
        }
    }
    private val rimeIntentReceiver = RimeIntentReceiver()

    private var lastCommittedText: String = ""

    private val floatingMainHandler = Handler(Looper.getMainLooper())
    private val systemWindowManager: WindowManager by lazy { getSystemService(Context.WINDOW_SERVICE) as WindowManager }
    private var floatingModeActive = false
    private var floatingSessionOverride: Boolean? = null
    private var floatPosX = 0
    private var floatPosY = 0
    private var floatPosConfigKey: String? = null
    private var floatDefaultYUnresolved = false
    private var floatDefaultResolveAttempts = 0
    private var savedImeFlags = 0
    private var savedImeGravity = Gravity.BOTTOM
    private var savedImeSoftInputMode = 0
    private var savedImeFitInsetsTypes: Int? = null
    private var lastBridgePanelOpen = false
    private var lastBridgeEditing = false
    private var lastBridgeImmersiveHint: Boolean? = null
    private var lastFloatingImmersiveState: Boolean? = null

    private val floatingApplyRunnable = Runnable { applyFloatingWindowMode(force = true) }
    private val floatingGeometryRunnable = Runnable {
        reclampFloatingWindowAfterMeasure()
        publishKeyboardGeometry()
    }
    private val floatingBridgeListener: () -> Unit = {
        if (FloatingImeState.screenAssistPanelOpen != lastBridgePanelOpen ||
            FloatingImeState.screenAssistEditing != lastBridgeEditing ||
            FloatingImeState.hostImmersiveHint != lastBridgeImmersiveHint
        ) {
            lastBridgePanelOpen = FloatingImeState.screenAssistPanelOpen
            lastBridgeEditing = FloatingImeState.screenAssistEditing
            lastBridgeImmersiveHint = FloatingImeState.hostImmersiveHint
            floatingMainHandler.removeCallbacks(floatingApplyRunnable)
            floatingMainHandler.post(floatingApplyRunnable)
        }
    }

    @Keep
    private val floatingModePrefListener = PreferenceDelegate.OnChangeListener<String> { _, _ ->
        floatingMainHandler.post { applyFloatingWindowMode(force = true) }
    }

    private var composingText: String = ""

    private var cursorUpdateIndex = 0

    private val recreateInputViewPrefs: Array<PreferenceDelegate<*>> = arrayOf(
        prefs.keyboard.expandKeypressArea,
        prefs.keyboard.hideKeySymbol,
        prefs.keyboard.hideKeyHint,
        prefs.keyboard.hideInputBar,
        prefs.advanced.ignoreSystemGestureInsets,
        prefs.keyboard.heightLevel,
        prefs.keyboard.visualStyle,
    )

    private val themeScope: ThemeScope?
        get() = ColorManager.currentScope()

    @Keep
    private val recreateInputViewListener =
        PreferenceDelegate.OnChangeListener<Any> { _, _ ->
            themeScope?.let { replaceInputView(it) }
        }

    @Keep
    private val recreateCandidatesViewListener =
        PreferenceDelegateProvider.OnChangeListener {
            themeScope?.let { replaceCandidateView(it) }
        }

    @Keep
    private val onThemeChangeListener =
        ThemeManager.OnThemeChangeListener {
            themeScope?.let { replaceInputViews(it) }
        }

    @Keep
    private val onColorChangeListener =
        ColorManager.OnColorChangeListener {
            ContextCompat.getMainExecutor(this).execute {
                // A scheme-only change restyles the tree in place; theme
                // switches rebuild it through onThemeChangeListener.
                val scope = themeScope ?: return@execute
                inputView?.refreshColors()
                candidatesView?.refreshColors()
                window.window?.let {
                    navBarManager.evaluate(it, inputDeviceManager.useVirtualKeyboard, scope.colors)
                }
            }
        }

    private fun postJob(
        scope: CoroutineScope,
        block: suspend () -> Unit,
    ): Job {
        val job = scope.launch(start = CoroutineStart.LAZY) { block() }
        jobs.trySend(job)
        return job
    }

    /**
     * Post a rime operation to [jobs] to be executed
     *
     * Unlike `rime.runOnReady` or `rime.launchOnReady` where
     * subsequent operations can start if the prior operation is not finished (suspended),
     * [postRimeJob] ensures that operations are executed sequentially.
     */
    fun postRimeJob(block: suspend RimeApi.() -> Unit) = postJob(rime.lifecycleScope) { rime.runOnReady(block) }

    private suspend fun updateRimeOption(api: RimeApi) {
        try {
            api.setRuntimeOption("soft_cursor", prefs.keyboard.useSoftCursor.getValue()) // 軟光標
        } catch (e: Exception) {
            Timber.e(e)
        }
    }

    private fun registerReceiver() {
        val intentFilter =
            IntentFilter().apply {
                addAction(RimeIntentReceiver.ACTION_DEPLOY)
                addAction(RimeIntentReceiver.ACTION_SYNC_USER_DATA)
            }
        ContextCompat.registerReceiver(
            this,
            rimeIntentReceiver,
            intentFilter,
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    override fun onCreate() {
        rime = RimeDaemon.createSession(javaClass.name)
        lifecycleScope.launch {
            jobs.consumeEach { it.join() }
        }
        lifecycleScope.launch {
            rime.run { messageFlow }.collect {
                handleRimeMessage(it)
            }
        }
        recreateInputViewPrefs.forEach {
            it.registerOnChangeListener(recreateInputViewListener)
        }
        prefs.candidates.registerOnChangeListener(recreateCandidatesViewListener)
        // ensure theme and color managers are initialized after rime is ready
        lifecycleScope.launch {
            rime.runOnReady {
                ThemeManager.init(resources.configuration)
                ThemeManager.addOnChangedListener(onThemeChangeListener)
                ColorManager.addOnChangedListener(onColorChangeListener)
            }
        }
        InputFeedbackManager.init(this)
        registerReceiver()
        super.onCreate()
        Timber.d("onCreate")
        decorView = window.window!!.decorView
        contentView = decorView.findViewById(android.R.id.content)
        lastKnownConfig = Configuration(resources.configuration)
        window.window?.let { w ->
            val attrs = w.attributes
            savedImeFlags = attrs.flags
            savedImeGravity = attrs.gravity
            savedImeSoftInputMode = attrs.softInputMode
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) savedImeFitInsetsTypes = attrs.fitInsetsTypes
        }
        FloatingImeState.addListener(floatingBridgeListener)
        prefs.keyboard.floatingMode.registerOnChangeListener(floatingModePrefListener)
        debugActiveInstance = java.lang.ref.WeakReference(this)
    }

    private fun handleRimeMessage(it: RimeMessage<*>) {
        when (it) {
            is RimeMessage.CommitTextMessage -> {
                if (!it.data.text.isNullOrEmpty()) {
                    commitText(it.data.text)
                }
            }

            is RimeMessage.InlinePreeditMessage -> {
                updateComposingText(it.data)
            }

            is RimeMessage.KeyMessage ->
                it.data.let msg@{
                    if (it.isVirtual) {
                        when (it.value.value) {
                            RimeKeyMapping.RimeKey_Return ->
                                if (it.modifiers.isReturnChord()) {
                                    sendDownUpKeyEvent(
                                        it.value.keyCode,
                                        it.modifiers.metaState or meta(
                                            alt = it.modifiers.alt,
                                            shift = it.modifiers.shift,
                                            ctrl = it.modifiers.ctrl,
                                            meta = it.modifiers.meta,
                                        ),
                                    )
                                } else {
                                    handleReturnKey()
                                }

                            else -> {
                                val keyCode = it.value.keyCode
                                if (keyCode != KeyEvent.KEYCODE_UNKNOWN) {
                                    // recognized keyCode
                                    sendDownUpKeyEvent(
                                        keyCode,
                                        it.modifiers.metaState or meta(
                                            alt = it.modifiers.alt,
                                            shift = it.modifiers.shift,
                                            ctrl = it.modifiers.ctrl,
                                            meta = it.modifiers.meta,
                                        ),
                                    )
                                    if (it.modifiers.ctrl && keyCode == KeyEvent.KEYCODE_C) clearTextSelection()
                                } else {
                                    if (it.value.value > 0) {
                                        runCatching {
                                            commitText(Character.toString(it.value.value))
                                        }.getOrElse { t -> Timber.w(t, "Unhandled Virtual KeyEvent: $it") }
                                    } else {
                                        Timber.w("Unhandled Virtual KeyEvent: $it")
                                    }
                                }
                            }
                        }
                    } else {
                        val keyCode = it.value.keyCode
                        if (keyCode != KeyEvent.KEYCODE_UNKNOWN) {
                            // recognized keyCode
                            val eventTime = SystemClock.uptimeMillis()
                            if (it.modifiers.release) {
                                sendUpKeyEvent(eventTime, keyCode, it.modifiers.metaState)
                            } else {
                                sendDownKeyEvent(eventTime, keyCode, it.modifiers.metaState)
                            }
                        } else {
                            if (!it.modifiers.release && it.value.value > 0) {
                                runCatching {
                                    commitText(Character.toString(it.value.value))
                                }.getOrElse { t -> Timber.w(t, "Unhandled Rime KeyEvent: $it") }
                            } else {
                                Timber.w("Unhandled Rime KeyEvent: $it")
                            }
                        }
                    }
                }

            is RimeMessage.DeployMessage -> {
                if (it.data == RimeMessage.DeployMessage.State.Success) {
                    // The deployment may have refreshed the current theme's artifact.
                    val themeId = ThemeManager.prefs.selectedTheme.getValue()
                    lifecycleScope.launch { ThemeManager.selectTheme(themeId) }
                }
            }

            else -> {}
        }
    }

    private fun replaceInputView(scope: ThemeScope): InputView {
        val newInputView = InputView(this, rime, scope)
        setInputView(newInputView)
        inputDeviceManager.setInputView(newInputView)
        inputView = newInputView
        newInputView.applyFloatingModeVisuals(floatingModeActive)
        return newInputView
    }

    private fun replaceCandidateView(scope: ThemeScope): CandidatesView {
        val newCandidatesView = CandidatesView(this, rime, scope)
        contentView.removeView(candidatesView)
        contentView.addView(newCandidatesView)
        inputDeviceManager.setCandidatesView(newCandidatesView)
        candidatesView = newCandidatesView
        if (decorLocationUpdated) {
            candidatesView?.updateCursorAnchor(anchorPosition, contentSize)
        } else {
            candidatesView?.updateCursorAnchor(contentSize)
        }
        return newCandidatesView
    }

    private fun replaceInputViews(scope: ThemeScope) {
        navBarManager.evaluate(window.window!!, inputDeviceManager.useVirtualKeyboard, scope.colors)
        replaceInputView(scope)
        replaceCandidateView(scope)
        inputView?.updateEnterKeyLabel(currentInputEditorInfo)
    }

    override fun onDestroy() {
        if (debugActiveInstance?.get() === this) debugActiveInstance = null
        FloatingImeState.removeListener(floatingBridgeListener)
        prefs.keyboard.floatingMode.unregisterOnChangeListener(floatingModePrefListener)
        floatingMainHandler.removeCallbacksAndMessages(null)
        FloatingImeState.clearKeyboardGeometry()
        runCatching { spaceHoldVoice.onDestroy() }
        InputFeedbackManager.destroy()
        inputView = null
        recreateInputViewPrefs.forEach {
            it.unregisterOnChangeListener(recreateInputViewListener)
        }
        prefs.candidates.unregisterOnChangeListener(recreateCandidatesViewListener)
        ThemeManager.removeOnChangedListener(onThemeChangeListener)
        ColorManager.removeOnChangedListener(onColorChangeListener)
        super.onDestroy()
        unregisterReceiver(rimeIntentReceiver)
        RimeDaemon.destroySession(javaClass.name)
    }

    private fun handleReturnKey() {
        val info = currentInputEditorInfo
        val action = EditorEnterAction.resolve(info.inputType, info.imeOptions, info.actionId, info.actionLabel)
        if (action == null) {
            sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER)
        } else {
            currentInputConnection.performEditorAction(action)
        }
    }

    /**
     * https://github.com/fcitx5-android/fcitx5-android/blob/fe3a618c8fd18842305d2f8ec2880fcc67ec1679/app/src/main/java/org/fcitx/fcitx5/android/input/FcitxInputMethodService.kt#L523-#L547
     */
    override fun onConfigurationChanged(newConfig: Configuration) {
        postRimeJob { clearComposition() }
        val keyboardUiModeMask = ActivityInfo.CONFIG_KEYBOARD or
            ActivityInfo.CONFIG_KEYBOARD_HIDDEN or
            ActivityInfo.CONFIG_UI_MODE
        val diff = lastKnownConfig.diff(newConfig)
        Timber.d("onConfigurationChanged diff=$diff")
        if (diff and keyboardUiModeMask != diff) {
            super.onConfigurationChanged(newConfig)
        }
        if (lastKnownConfig.orientation != newConfig.orientation) {
            floatingSessionOverride = null
            floatPosConfigKey = null
        }
        lastKnownConfig.setTo(newConfig)
        floatingMainHandler.removeCallbacks(floatingApplyRunnable)
        floatingMainHandler.post(floatingApplyRunnable)
    }

    private val contentSize = floatArrayOf(0f, 0f)
    private val decorLocation = floatArrayOf(0f, 0f)
    private val decorLocationInt = intArrayOf(0, 0)
    private var decorLocationUpdated = false

    private fun updateDecorLocation() {
        contentSize[0] = contentView.width.toFloat()
        contentSize[1] =
            if (inputDeviceManager.useVirtualKeyboard) {
                inputViewLocation[1].toFloat()
            } else {
                contentView.height.toFloat()
            }
        decorView.getLocationOnScreen(decorLocationInt)
        decorLocation[0] = decorLocationInt[0].toFloat()
        decorLocation[1] = decorLocationInt[1].toFloat()
        // contentSize and decorLocation can be completely wrong,
        // when measuring right after the very first onStartInputView() of an IMS' lifecycle
        if (contentSize[0] > 0 && contentSize[1] > 0) {
            decorLocationUpdated = true
        }
    }

    private val anchorPosition = RectF()

    override fun onUpdateCursorAnchorInfo(info: CursorAnchorInfo) {
        val bounds = info.getCharacterBounds(0)
        // update anchorPosition
        if (bounds == null) {
            // composing is disabled in target app or trime settings
            // use the position of the insertion marker instead
            anchorPosition.top = info.insertionMarkerTop
            anchorPosition.left = info.insertionMarkerHorizontal
            anchorPosition.bottom = info.insertionMarkerBottom
            anchorPosition.right = info.insertionMarkerHorizontal
        } else {
            // for different writing system (e.g. right to left languages),
            // we have to calculate the correct RectF
            val horizontal = if (candidatesView?.layoutDirection == View.LAYOUT_DIRECTION_RTL) bounds.right else bounds.left
            anchorPosition.top = bounds.top
            anchorPosition.left = horizontal
            anchorPosition.bottom = bounds.bottom
            anchorPosition.right = horizontal
        }
        if (!decorLocationUpdated) {
            updateDecorLocation()
        }
        if (anchorPosition.any(Float::isNaN)) {
            candidatesView?.updateCursorAnchor(contentSize)
            return
        }
        info.matrix.mapRect(anchorPosition)
        val (dX, dY) = decorLocation
        anchorPosition.offset(-dX, -dY)
        candidatesView?.updateCursorAnchor(anchorPosition, contentSize)
    }

    override fun onUpdateSelection(
        oldSelStart: Int,
        oldSelEnd: Int,
        newSelStart: Int,
        newSelEnd: Int,
        candidatesStart: Int,
        candidatesEnd: Int,
    ) {
        super.onUpdateSelection(
            oldSelStart,
            oldSelEnd,
            newSelStart,
            newSelEnd,
            candidatesStart,
            candidatesEnd,
        )
        cursorUpdateIndex += 1
        handleCursorUpdate(newSelStart, newSelEnd, candidatesStart, candidatesEnd, cursorUpdateIndex)
        inputView?.updateSelection(newSelStart, newSelEnd)
    }

    private fun handleCursorUpdate(
        newSelStart: Int,
        newSelEnd: Int,
        candidatesStart: Int,
        candidatesEnd: Int,
        updateIndex: Int,
    ) {
        if (newSelStart != newSelEnd) return
        if (candidatesStart == candidatesEnd) return
        if (newSelStart in candidatesStart..candidatesEnd) {
            val position = newSelStart - candidatesStart
            if (position != composingText.length) {
                postRimeJob {
                    if (updateIndex != cursorUpdateIndex) return@postRimeJob
                    Timber.d("handleCursorUpdate: move rime cursor to $position")
                    moveCursorPos(position)
                }
            }
        } else {
            Timber.d("handleCursorUpdate: clear composition")
            postRimeJob {
                clearComposition()
            }
        }
    }

    private val inputViewLocation = intArrayOf(0, 0)

    override fun onComputeInsets(outInsets: Insets) {
        if (floatingModeActive) {
            val iv = inputView
            val decorLoc = IntArray(2).also { decorView.getLocationOnScreen(it) }
            val locInWin = IntArray(2).also { iv?.getLocationInWindow(it) }
            val w = (iv?.width ?: 0).takeIf { it > 0 } ?: decorView.width
            val h = (iv?.height ?: 0).takeIf { it > 0 } ?: decorView.height
            val (screenW, screenH) = currentScreenSize()
            val nonOccludingTop = (screenH - decorLoc[1]).coerceAtLeast(0)
            outInsets.contentTopInsets = nonOccludingTop
            outInsets.visibleTopInsets = nonOccludingTop
            outInsets.touchableInsets = Insets.TOUCHABLE_INSETS_REGION
            outInsets.touchableRegion.set(locInWin[0], locInWin[1], locInWin[0] + w.coerceAtLeast(1), locInWin[1] + h.coerceAtLeast(1))
            if (isInputViewShown && w > 0 && h > 0) {
                val screenLeft = decorLoc[0] + locInWin[0]
                val screenTop = decorLoc[1] + locInWin[1]
                publishKeyboardRect(true, true, PolicyRect(screenLeft, screenTop, screenLeft + w, screenTop + h))
            } else {
                FloatingImeState.clearKeyboardGeometry()
            }
            return
        }
        if (inputDeviceManager.useVirtualKeyboard) {
            inputView?.keyboardView?.getLocationInWindow(inputViewLocation)
            outInsets.apply {
                contentTopInsets = inputViewLocation[1]
                visibleTopInsets = inputViewLocation[1]
                touchableInsets = Insets.TOUCHABLE_INSETS_VISIBLE
            }
        } else {
            val n = decorView.findViewById<View>(android.R.id.navigationBarBackground)?.height ?: 0
            val h = decorView.height - n
            outInsets.apply {
                contentTopInsets = h
                visibleTopInsets = h
                touchableInsets = Insets.TOUCHABLE_INSETS_VISIBLE
            }
        }
        publishKeyboardGeometry()
    }

    // always show InputView since we delegate CandidatesView's visibility to it
    @SuppressLint("MissingSuperCall")
    override fun onEvaluateInputViewShown() = true

    fun superEvaluateInputViewShown() = super.onEvaluateInputViewShown()

    override fun onCreateInputView(): View? {
        Timber.d("onCreateInputView")
        val scope = themeScope
        if (scope == null) {
            Timber.w("ThemeScope is not ready yet; deferring input view creation")
            return null
        }
        replaceInputViews(scope)
        // We will call `setInputView` by ourselves. This is fine.
        return null
    }

    override fun setInputView(view: View) {
        super.setInputView(view)
        val h = if (floatingModeActive) ViewGroup.LayoutParams.WRAP_CONTENT else ViewGroup.LayoutParams.MATCH_PARENT
        val inputArea = contentView.findViewById<FrameLayout>(android.R.id.inputArea)
        inputArea.updateLayoutParams<ViewGroup.LayoutParams> {
            height = h
        }
        view.updateLayoutParams<ViewGroup.LayoutParams> {
            height = h
        }
    }

    override fun onConfigureWindow(
        win: Window,
        isFullscreen: Boolean,
        isCandidatesOnly: Boolean,
    ) {
        if (floatingModeActive) {
            val (screenW, screenH) = currentScreenSize()
            win.setLayout(FloatingKeyboardPolicy.floatingWidth(screenW, screenH), ViewGroup.LayoutParams.WRAP_CONTENT)
        } else {
            win.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
    }

    override fun onStartInput(
        attribute: EditorInfo,
        restarting: Boolean,
    ) {
        composingText = ""
        Timber.d("onStartInput: restarting=$restarting")
        val isNullType = attribute.inputType and InputType.TYPE_MASK_CLASS == InputType.TYPE_NULL
        postRimeJob {
            if (restarting) {
                // when input restarts in the same editor, clear previous composition
                clearComposition()
            }
            setNullInputType(isNullType)
        }
    }

    private val inlineSuggestions by prefs.general.inlineSuggestions

    @RequiresApi(Build.VERSION_CODES.R)
    override fun onCreateInlineSuggestionsRequest(uiExtras: Bundle): InlineSuggestionsRequest? {
        if (!inlineSuggestions || !inputDeviceManager.useVirtualKeyboard) return null
        val colors = themeScope?.colors ?: return null
        return InlineSuggestions.createRequest(this, colors)
    }

    @SuppressLint("NewApi")
    override fun onInlineSuggestionsResponse(response: InlineSuggestionsResponse): Boolean {
        if (!inputDeviceManager.useVirtualKeyboard) return false
        return inputView?.handleInlineSuggestions(response) == true
    }

    override fun onStartInputView(
        attribute: EditorInfo,
        restarting: Boolean,
    ) {
        Timber.d("onStartInputView: restarting=$restarting")
        InputFeedbackManager.startInput()
        postRimeJob {
            updateRimeOption(this)
        }
        val (useVirtualKeyboard, useCandidatesView) =
            inputDeviceManager.evaluateOnStartInputView(attribute, this)
        if (useVirtualKeyboard) {
            inputView?.startInput(attribute, restarting)
        }
        if (useCandidatesView) {
            if (currentInputConnection?.monitorCursorAnchor() != true) {
                if (!decorLocationUpdated) {
                    updateDecorLocation()
                }
                // anchor CandidatesView to bottom-left corner in case InputConnection does not
                // support monitoring CursorAnchorInfo
                candidatesView?.updateCursorAnchor(contentSize)
            }
        }
        applyFloatingWindowMode(force = true)
        floatingMainHandler.post(floatingGeometryRunnable)
    }

    override fun onWindowShown() {
        super.onWindowShown()
        applyFloatingWindowMode(force = true)
        floatingMainHandler.post(floatingGeometryRunnable)
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        Timber.d("onFinishInputView: finishingInput=$finishingInput")
        decorLocationUpdated = false
        inputView?.dismissCandidateActionMenu()
        candidatesView?.dismissCandidateActionMenu()
        inputDeviceManager.onFinishInputView()
        currentInputConnection?.apply {
            finishComposingText()
            monitorCursorAnchor(false)
        }
        composingText = ""
        postRimeJob {
            clearComposition()
        }
        InputFeedbackManager.finishInput()
        inputView?.onInputSessionEnded()
        FloatingImeState.clearKeyboardGeometry()
    }

    override fun onWindowHidden() {
        super.onWindowHidden()
        inputView?.onInputSessionEnded()
        FloatingImeState.clearKeyboardGeometry()
    }

    fun finishCompositionForTextEdit() {
        currentInputConnection?.finishComposingText()
        composingText = ""
        postRimeJob {
            clearComposition()
        }
    }

    fun commitText(text: String) {
        val ic = currentInputConnection ?: return

        // when composing text equals commit content, finish composing text as-is
        if (composingText.isNotEmpty() && composingText == text) {
            ic.finishComposingText()
        } else {
            ic.commitText(text, 1)
        }
        lastCommittedText = text
        if (!com.osfans.trime.ime.input.InputPrivacyGuard.isSensitiveEditor(currentInputEditorInfo)) {
            com.osfans.trime.ime.wenyan.WenyanCommittedTopics.recordCommitted(text)
        }
        composingText = ""
        InputFeedbackManager.textCommitSpeak(text)
    }

    val inputUndoRunner: com.osfans.trime.ime.input.InputUndoRunner by lazy {
        com.osfans.trime.ime.input.InputUndoRunner(com.osfans.trime.ime.input.AndroidUndoHost(this))
    }

    val spaceHoldVoice: com.osfans.trime.ime.voice.SpaceHoldVoiceController by lazy {
        com.osfans.trime.ime.voice.SpaceHoldVoiceController(this)
    }

    val ctrlKeyController: com.osfans.trime.ime.keyboard.CtrlKeyController by lazy {
        com.osfans.trime.ime.keyboard.CtrlKeyController(this)
    }

    fun performEditorSendAction() {
        handleReturnKey()
    }

    fun commitTrackedUndoable(text: String, label: String) {
        val ic = currentInputConnection ?: return commitText(text)
        val before = runCatching {
            val et = ic.getExtractedText(android.view.inputmethod.ExtractedTextRequest(), 0)
            if (et != null) {
                val t = et.text?.toString() ?: ""
                Triple(t, et.selectionStart, et.selectionEnd)
            } else {
                val b = ic.getTextBeforeCursor(com.osfans.trime.ime.input.InputUndoLogic.MAX_UNDO_TEXT_CHARS, 0)?.toString() ?: ""
                Triple(b + ic.getTextAfterCursor(com.osfans.trime.ime.input.InputUndoLogic.MAX_UNDO_TEXT_CHARS, 0)?.toString().orEmpty(), b.length, b.length)
            }
        }.getOrNull()
        commitText(text)
        if (before != null) {
            inputUndoRunner.recordSnapshot(before.first, before.second, before.third, text, label)
        }
    }

    /**
     * Constructs a meta state integer flag which can be used for setting the `metaState` field when sending a KeyEvent
     * to the input connection. If this method is called without a meta modifier set to true, the default value `0` is
     * returned.
     *
     * @param ctrl Set to true to enable the CTRL meta modifier. Defaults to false.
     * @param alt Set to true to enable the ALT meta modifier. Defaults to false.
     * @param shift Set to true to enable the SHIFT meta modifier. Defaults to false.
     *
     * @return An integer containing all meta flags passed and formatted for use in a [KeyEvent].
     */
    fun meta(
        alt: Boolean = false,
        ctrl: Boolean = false,
        shift: Boolean = false,
        meta: Boolean = false,
        sym: Boolean = false,
    ): Int {
        var metaState = 0
        if (alt) metaState = KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
        if (ctrl) metaState = metaState or KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        if (shift) metaState = metaState or KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
        if (meta) metaState = metaState or KeyEvent.META_META_ON or KeyEvent.META_META_LEFT_ON
        if (sym) metaState = metaState or KeyEvent.META_SYM_ON
        return metaState
    }

    private fun sendDownKeyEvent(
        eventTime: Long,
        keyEventCode: Int,
        metaState: Int = 0,
    ): Boolean {
        val ic = currentInputConnection ?: return false
        return ic.sendKeyEvent(
            KeyEvent(
                eventTime,
                eventTime,
                KeyEvent.ACTION_DOWN,
                keyEventCode,
                0,
                metaState,
                KeyCharacterMap.VIRTUAL_KEYBOARD,
                0,
                KeyEvent.FLAG_SOFT_KEYBOARD or KeyEvent.FLAG_KEEP_TOUCH_MODE,
                InputDevice.SOURCE_KEYBOARD,
            ),
        )
    }

    private fun sendUpKeyEvent(
        eventTime: Long,
        keyEventCode: Int,
        metaState: Int = 0,
    ): Boolean {
        val ic = currentInputConnection ?: return false
        return ic.sendKeyEvent(
            KeyEvent(
                eventTime,
                SystemClock.uptimeMillis(),
                KeyEvent.ACTION_UP,
                keyEventCode,
                0,
                metaState,
                KeyCharacterMap.VIRTUAL_KEYBOARD,
                0,
                KeyEvent.FLAG_SOFT_KEYBOARD or KeyEvent.FLAG_KEEP_TOUCH_MODE,
                InputDevice.SOURCE_KEYBOARD,
            ),
        )
    }

    /**
     * Same as [InputMethodService.sendDownUpKeyEvents] but also allows to set meta state.
     *
     * @param keyEventCode The key code to send, use a key code defined in Android's [KeyEvent].
     * @param metaState Flags indicating which meta keys are currently pressed.
     *
     * @return True on success, false if an error occurred or the input connection is invalid.
     */
    fun sendDownUpKeyEvent(
        keyEventCode: Int,
        metaState: Int = meta(),
    ): Boolean {
        val eventTime = SystemClock.uptimeMillis()
        if (metaState and KeyEvent.META_ALT_ON != 0) {
            sendDownKeyEvent(eventTime, KeyEvent.KEYCODE_ALT_LEFT)
        }
        if (metaState and KeyEvent.META_CTRL_ON != 0) {
            sendDownKeyEvent(eventTime, KeyEvent.KEYCODE_CTRL_LEFT)
        }
        if (metaState and KeyEvent.META_SHIFT_ON != 0) {
            sendDownKeyEvent(eventTime, KeyEvent.KEYCODE_SHIFT_LEFT)
        }
        if (metaState and KeyEvent.META_META_ON != 0) {
            sendDownKeyEvent(eventTime, KeyEvent.KEYCODE_META_LEFT)
        }
        if (metaState and KeyEvent.META_SYM_ON != 0) {
            sendDownKeyEvent(eventTime, KeyEvent.KEYCODE_SYM)
        }
        sendDownKeyEvent(eventTime, keyEventCode, metaState)
        sendUpKeyEvent(eventTime, keyEventCode, metaState)
        if (metaState and KeyEvent.META_SYM_ON != 0) {
            sendUpKeyEvent(eventTime, KeyEvent.KEYCODE_SYM)
        }
        if (metaState and KeyEvent.META_META_ON != 0) {
            sendUpKeyEvent(eventTime, KeyEvent.KEYCODE_META_LEFT)
        }
        if (metaState and KeyEvent.META_SHIFT_ON != 0) {
            sendUpKeyEvent(eventTime, KeyEvent.KEYCODE_SHIFT_LEFT)
        }
        if (metaState and KeyEvent.META_CTRL_ON != 0) {
            sendUpKeyEvent(eventTime, KeyEvent.KEYCODE_CTRL_LEFT)
        }
        if (metaState and KeyEvent.META_ALT_ON != 0) {
            sendUpKeyEvent(eventTime, KeyEvent.KEYCODE_ALT_LEFT)
        }
        return true
    }

    private fun forwardKeyEvent(event: KeyEvent): Boolean {
        val keyVal = KeyValue.fromKeyEvent(event)
        if (keyVal.value != RimeKeyMapping.RimeKey_VoidSymbol) {
            val modifiers = KeyModifiers.fromKeyEvent(event)
            postRimeJob {
                processKey(keyVal, modifiers, isVirtual = false)
            }
            return true
        }
        Timber.d("Skipped KeyEvent: $event")
        return false
    }

    override fun onKeyDown(
        keyCode: Int,
        event: KeyEvent,
    ): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && spaceHoldVoice.onBackPressed()) {
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_BACK && ctrlKeyController.onBackPressed()) {
            return true
        }
        if (event.action == KeyEvent.ACTION_DOWN && TextSelectionMode.active && TextSelectionMode.handleHardwareDown(this, keyCode)) {
            return true
        }
        if (inputDeviceManager.evaluateOnKeyDown(event, this)) {
            decorLocationUpdated = false
            forceShowSelf()
        }
        return forwardKeyEvent(event) || super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(
        keyCode: Int,
        event: KeyEvent,
    ): Boolean {
        if (TextSelectionMode.active && !SelectionModeLogic.passesHardware(keyCode)) return true
        return forwardKeyEvent(event) || super.onKeyUp(keyCode, event)
    }

    // Added in API level 14, deprecated in 29
    // it's needed because editors still use it even on API 36
    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onViewClicked(focusChanged: Boolean) {
        super.onViewClicked(focusChanged)
        inputDeviceManager.evaluateOnViewClicked(this)
    }

    @RequiresApi(34)
    override fun onUpdateEditorToolType(toolType: Int) {
        super.onUpdateEditorToolType(toolType)
        inputDeviceManager.evaluateOnUpdateEditorToolType(toolType, this)
    }

    fun switchToPrevIme() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                switchToPreviousInputMethod()
            } else {
                @Suppress("DEPRECATION")
                inputMethodManager.switchToLastInputMethod(window.window!!.attributes.token)
            }
        } catch (e: Exception) {
            Timber.e(e, "Unable to switch to the previous IME.")
            inputMethodManager.showInputMethodPicker()
        }
    }

    fun switchToNextIme() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                switchToNextInputMethod(false)
            } else {
                @Suppress("DEPRECATION")
                inputMethodManager.switchToNextInputMethod(window.window!!.attributes.token, false)
            }
        } catch (e: Exception) {
            Timber.e(e, "Unable to switch to the next IME.")
            inputMethodManager.showInputMethodPicker()
        }
    }

    fun shareText(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val ic = currentInputConnection ?: return false
            val cs = ic.getSelectedText(0)
            if (cs == null) ic.performContextMenuAction(android.R.id.selectAll)
            return ic.performContextMenuAction(android.R.id.shareText)
        }
        return false
    }

    /** 編輯操作 */
    fun hookKeyboard(
        code: Int,
        mask: Int,
    ): Boolean {
        val ic = currentInputConnection ?: return false
        // 没按下 Ctrl 键
        if (mask != KeyEvent.META_CTRL_ON) {
            return false
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            if (prefs.keyboard.hookCtrlZY.getValue()) {
                when (code) {
                    KeyEvent.KEYCODE_Y -> return ic.performContextMenuAction(android.R.id.redo)
                    KeyEvent.KEYCODE_Z -> return ic.performContextMenuAction(android.R.id.undo)
                }
            }
        }

        when (code) {
            KeyEvent.KEYCODE_A -> {
                // 全选
                return if (prefs.keyboard.hookCtrlA.getValue()) {
                    ic.performContextMenuAction(android.R.id.selectAll)
                } else {
                    false
                }
            }

            KeyEvent.KEYCODE_X -> {
                // 剪切
                if (prefs.keyboard.hookCtrlCV.getValue()) {
                    val etr = ExtractedTextRequest()
                    etr.token = 0
                    val et = ic.getExtractedText(etr, 0)
                    if (et != null) {
                        if (et.selectionStart != et.selectionEnd) return ic.performContextMenuAction(android.R.id.cut)
                    }
                }
                Timber.w("hookKeyboard cut fail")
                return false
            }

            KeyEvent.KEYCODE_C -> {
                // 复制
                if (prefs.keyboard.hookCtrlCV.getValue()) {
                    val etr = ExtractedTextRequest()
                    etr.token = 0
                    val et = ic.getExtractedText(etr, 0)
                    if (et != null) {
                        if (et.selectionStart != et.selectionEnd) {
                            ic.performContextMenuAction(android.R.id.copy).also { result ->
                                if (result) {
                                    clearTextSelection()
                                }
                                return result
                            }
                        }
                    }
                }
                Timber.w("hookKeyboard copy fail")
                return false
            }

            KeyEvent.KEYCODE_V -> {
                // 粘贴
                if (prefs.keyboard.hookCtrlCV.getValue()) {
                    val etr = ExtractedTextRequest()
                    etr.token = 0
                    val et = ic.getExtractedText(etr, 0)
                    if (et == null) {
                        Timber.d("hookKeyboard paste, et == null, try commitText")
                        val clipboardText = clipboardManager.primaryClip?.getItemAt(0)?.coerceToText(this)
                        if (ic.commitText(clipboardText, 1)) {
                            return true
                        }
                    } else if (ic.performContextMenuAction(android.R.id.paste)) {
                        return true
                    }
                    Timber.w("hookKeyboard paste fail")
                }
                return false
            }

            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (prefs.keyboard.hookCtrlLR.getValue()) {
                    val etr = ExtractedTextRequest()
                    etr.token = 0
                    val et = ic.getExtractedText(etr, 0)
                    if (et != null) {
                        val moveTo = et.text.findSectionFrom(et.startOffset + et.selectionEnd)
                        ic.setSelection(moveTo, moveTo)
                        return true
                    }
                }
            }

            KeyEvent.KEYCODE_DPAD_LEFT ->
                if (prefs.keyboard.hookCtrlLR.getValue()) {
                    val etr = ExtractedTextRequest()
                    etr.token = 0
                    val et = ic.getExtractedText(etr, 0)
                    if (et != null) {
                        val moveTo = et.text.findSectionFrom(et.startOffset + et.selectionStart, true)
                        ic.setSelection(moveTo, moveTo)
                        return true
                    }
                }
        }
        return false
    }

    fun clearTextSelection() {
        val ic = currentInputConnection ?: return
        val etr = ExtractedTextRequest().apply { token = 0 }
        val et = currentInputConnection.getExtractedText(etr, 0)
        et?.let {
            if (it.selectionStart != it.selectionEnd) {
                ic.setSelection(it.selectionEnd, it.selectionEnd)
            }
        }
    }

    internal fun updateComposingText(text: String) {
        val ic = currentInputConnection ?: return
        ic.beginBatchEdit()
        if (composingText.isNotEmpty() || text.isNotEmpty()) {
            if (!ic.getSelectedText(0).isNullOrEmpty()) {
                ic.deleteSurroundingText(1, 0)
            }
            ic.setComposingText(text, 1)
            if (text.isEmpty()) {
                ic.finishComposingText()
            }
        }
        composingText = text
        ic.endBatchEdit()
    }

    fun getActiveText(type: Int): String {
        val rimeComposition = rime.run { compositionCached }
        val selected = currentInputConnection?.getSelectedText(0)?.toString()
        val commitPreview = rimeComposition.commitTextPreview
        val preedit = rimeComposition.preedit ?: ""
        val beforeCursor = getTextAroundCursor(1024, before = true) ?: ""
        val afterCursor = getTextAroundCursor(before = false) ?: ""
        val lastCommitted = lastCommittedText

        return sequenceOf(
            when (type) {
                2 -> preedit
                3 -> selected
                4 -> beforeCursor
                1 -> lastCommitted
                else -> null
            },
            commitPreview,
            selected,
            lastCommitted,
            beforeCursor,
            afterCursor,
        )
            .firstOrNull { it?.isNotEmpty() == true } ?: ""
    }

    private fun getTextAroundCursor(
        initialStep: Int = 1024,
        before: Boolean,
    ): String? {
        val ic = currentInputConnection ?: return null
        var step = initialStep
        while (true) {
            val text = (if (before) ic.getTextBeforeCursor(step, 0) else ic.getTextAfterCursor(step, 0)) ?: return ""
            if (text.length < step) return text.toString()
            step *= 2
        }
    }

    override fun onEvaluateFullscreenMode(): Boolean = false

    val isFloatingKeyboardMode: Boolean get() = floatingModeActive

    private fun dpFloat(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun currentScreenSize(): Pair<Int, Int> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        val b = systemWindowManager.maximumWindowMetrics.bounds
        b.width() to b.height()
    } else {
        resources.displayMetrics.widthPixels to resources.displayMetrics.heightPixels
    }

    private fun isWindowImmersiveSafe(): Boolean {
        FloatingImeState.hostImmersiveHint?.let { return it }
        val raw = window.window?.decorView?.rootWindowInsets ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            !raw.isVisible(WindowInsets.Type.statusBars())
        } else {
            raw.getInsets(WindowInsets.Type.statusBars()).top == 0
        }
    }

    private fun safeTopInsetPx(): Int {
        val raw = window.window?.decorView?.rootWindowInsets
        val fromWindow = if (raw != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !raw.isVisible(WindowInsets.Type.statusBars())) {
            0
        } else {
            raw?.getInsets(WindowInsets.Type.statusBars())?.top ?: 0
        }
        val resId = resources.getIdentifier("status_bar_height", "dimen", "android")
        val dimen = if (resId > 0) resources.getDimensionPixelSize(resId) else 0
        val sbVisible = raw?.let { Build.VERSION.SDK_INT < Build.VERSION_CODES.R || it.isVisible(WindowInsets.Type.statusBars()) } ?: true
        return maxOf(fromWindow, if (sbVisible) dimen else 0).coerceAtLeast(0)
    }

    fun applyFloatingWindowMode(force: Boolean = false) {
        val win = window.window ?: return
        val decor = win.decorView
        val (screenW, screenH) = currentScreenSize()
        val isLandscape = screenW > screenH
        val immersiveNow = isWindowImmersiveSafe()
        if (lastFloatingImmersiveState == true && !immersiveNow) {
            floatingSessionOverride = null
        }
        lastFloatingImmersiveState = immersiveNow
        val targetFloat = FloatingKeyboardPolicy.shouldFloat(
            FloatingKeyboardPolicy.SessionInput(
                modeSetting = prefs.keyboard.floatingMode.getValue(),
                isLandscape = isLandscape,
                isImmersive = immersiveNow,
                screenAssistEditing = FloatingImeState.screenAssistEditing,
                manualOverride = floatingSessionOverride,
            ),
        )
        val changed = floatingModeActive != targetFloat
        floatingModeActive = targetFloat

        val inputArea = contentView.findViewById<FrameLayout>(android.R.id.inputArea)
        val lp = win.attributes ?: return
        if (floatingModeActive) {
            val floatW = FloatingKeyboardPolicy.floatingWidth(screenW, screenH)
            val configKey = if (isLandscape) "land" else "port"
            if (floatPosConfigKey != configKey) {
                val savedX = if (isLandscape) prefs.keyboard.floatLandX.getValue() else prefs.keyboard.floatPortX.getValue()
                val savedY = if (isLandscape) prefs.keyboard.floatLandY.getValue() else prefs.keyboard.floatPortY.getValue()
                val estH = computeEstimatedFloatHeight(screenW, screenH)
                val pos = FloatingKeyboardPolicy.defaultPosition(
                    screenW,
                    screenH,
                    floatW,
                    estH,
                    dpFloat(12),
                    savedX,
                    savedY,
                    safeTopInsetPx(),
                )
                floatPosX = pos.x
                floatPosY = pos.y
                floatDefaultYUnresolved = savedY < 0
                floatDefaultResolveAttempts = 0
                floatPosConfigKey = configKey
            }
            val measuredH = (inputView?.height ?: 0).takeIf { it > 0 && it <= screenH - dpFloat(30) }
            val heightForClamp = measuredH ?: computeEstimatedFloatHeight(screenW, screenH)
            val pos = FloatingKeyboardPolicy.clampPosition(
                floatPosX,
                floatPosY,
                floatW,
                heightForClamp,
                screenW,
                screenH,
                safeTopInsetPx(),
            )
            floatPosX = pos.x
            floatPosY = pos.y

            inputArea.updateLayoutParams<ViewGroup.LayoutParams> { height = ViewGroup.LayoutParams.WRAP_CONTENT }
            inputView?.let { iv ->
                iv.updateLayoutParams<ViewGroup.LayoutParams> { height = ViewGroup.LayoutParams.WRAP_CONTENT }
                iv.applyFloatingModeVisuals(true)
            }
            lp.width = floatW
            lp.height = WindowManager.LayoutParams.WRAP_CONTENT
            lp.gravity = Gravity.TOP or Gravity.START
            lp.x = floatPosX
            lp.y = floatPosY
            lp.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
            lp.flags = (
                lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                ) and
                (WindowManager.LayoutParams.FLAG_DIM_BEHIND or WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM).inv()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) lp.setFitInsetsTypes(0)
            runCatching {
                win.attributes = lp
                if (decor.isAttachedToWindow) systemWindowManager.updateViewLayout(decor, lp)
            }
        } else {
            if (changed || force) {
                inputArea.updateLayoutParams<ViewGroup.LayoutParams> { height = ViewGroup.LayoutParams.MATCH_PARENT }
                inputView?.let { iv ->
                    iv.updateLayoutParams<ViewGroup.LayoutParams> { height = ViewGroup.LayoutParams.MATCH_PARENT }
                    iv.applyFloatingModeVisuals(false)
                }
            }
            lp.width = ViewGroup.LayoutParams.MATCH_PARENT
            lp.height = ViewGroup.LayoutParams.MATCH_PARENT
            lp.gravity = if (savedImeGravity != 0) savedImeGravity else Gravity.BOTTOM
            lp.x = 0
            lp.y = 0
            lp.softInputMode = savedImeSoftInputMode
            lp.flags = if (savedImeFlags != 0) savedImeFlags else (lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL.inv()) or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && savedImeFitInsetsTypes != null) {
                lp.setFitInsetsTypes(savedImeFitInsetsTypes!!)
            }
            runCatching {
                win.attributes = lp
                if (decor.isAttachedToWindow) systemWindowManager.updateViewLayout(decor, lp)
            }
        }
        decor.requestLayout()
        inputView?.requestLayout()
        floatingMainHandler.removeCallbacks(floatingGeometryRunnable)
        floatingMainHandler.postDelayed(floatingGeometryRunnable, 80L)
    }

    private fun computeEstimatedFloatHeight(screenW: Int, screenH: Int): Int = if (screenW > screenH) {
        dpFloat(210).coerceAtMost((screenH * 0.74f).toInt()).coerceAtLeast(dpFloat(150))
    } else {
        dpFloat(330).coerceAtMost((screenH * 0.55f).toInt()).coerceAtLeast(dpFloat(220))
    }

    private fun currentFloatContentSize(floatW: Int): Pair<Int, Int> {
        val iv = inputView
        val w = iv?.width?.takeIf { it > 0 } ?: floatW
        val h = iv?.height?.takeIf { it > 0 } ?: return w to computeEstimatedFloatHeight(currentScreenSize().first, currentScreenSize().second)
        return w to h
    }

    private fun reclampFloatingWindowAfterMeasure() {
        if (!floatingModeActive) return
        val win = window.window ?: return
        val decor = win.decorView
        val (screenW, screenH) = currentScreenSize()
        val floatW = FloatingKeyboardPolicy.floatingWidth(screenW, screenH)
        val (_, contentH) = currentFloatContentSize(floatW)
        var targetX = floatPosX
        var targetY = floatPosY
        val measuredH = inputView?.height ?: 0
        var resolvedNow = false
        if (floatDefaultYUnresolved) {
            floatDefaultResolveAttempts++
            if (measuredH > 0 && measuredH <= screenH - dpFloat(30)) {
                targetY = (screenH - measuredH - dpFloat(10)).coerceAtLeast(safeTopInsetPx())
                floatDefaultYUnresolved = false
                resolvedNow = true
            } else {
                if (floatDefaultResolveAttempts < 15) {
                    floatingMainHandler.postDelayed(floatingGeometryRunnable, 120L)
                } else {
                    floatDefaultYUnresolved = false
                }
            }
        }
        val clamped = FloatingKeyboardPolicy.clampPosition(targetX, targetY, floatW, contentH, screenW, screenH, safeTopInsetPx())
        floatPosX = clamped.x
        floatPosY = clamped.y
        if (resolvedNow) {
            persistFloatingPosition()
        }
        val lp = win.attributes ?: return
        lp.width = floatW
        lp.height = WindowManager.LayoutParams.WRAP_CONTENT
        lp.gravity = Gravity.TOP or Gravity.START
        lp.x = floatPosX
        lp.y = floatPosY
        runCatching {
            win.attributes = lp
            if (decor.isAttachedToWindow) systemWindowManager.updateViewLayout(decor, lp)
        }
        publishKeyboardGeometry()
    }

    fun moveFloatingKeyboardBy(dx: Int, dy: Int) {
        if (!floatingModeActive || (dx == 0 && dy == 0)) return
        val win = window.window ?: return
        val (screenW, screenH) = currentScreenSize()
        val floatW = FloatingKeyboardPolicy.floatingWidth(screenW, screenH)
        val (_, contentH) = currentFloatContentSize(floatW)
        val p = FloatingKeyboardPolicy.clampPosition(floatPosX + dx, floatPosY + dy, floatW, contentH, screenW, screenH, safeTopInsetPx())
        floatPosX = p.x
        floatPosY = p.y
        val lp = win.attributes ?: return
        lp.x = floatPosX
        lp.y = floatPosY
        runCatching {
            win.attributes = lp
            if (decorView.isAttachedToWindow) systemWindowManager.updateViewLayout(decorView, lp)
        }
        decorView.requestLayout()
        publishKeyboardGeometry()
    }

    fun endFloatingKeyboardDrag() {
        if (!floatingModeActive) return
        val win = window.window ?: return
        val (screenW, screenH) = currentScreenSize()
        val floatW = FloatingKeyboardPolicy.floatingWidth(screenW, screenH)
        floatPosX = FloatingKeyboardPolicy.snapX(floatPosX, floatW, screenW, dpFloat(28))
        val lp = win.attributes ?: return
        lp.x = floatPosX
        runCatching {
            win.attributes = lp
            if (decorView.isAttachedToWindow) systemWindowManager.updateViewLayout(decorView, lp)
        }
        persistFloatingPosition()
        publishKeyboardGeometry()
    }

    private fun persistFloatingPosition() {
        val (screenW, screenH) = currentScreenSize()
        if (screenW > screenH) {
            prefs.keyboard.floatLandX.setValue(floatPosX)
            prefs.keyboard.floatLandY.setValue(floatPosY)
        } else {
            prefs.keyboard.floatPortX.setValue(floatPosX)
            prefs.keyboard.floatPortY.setValue(floatPosY)
        }
    }

    fun snapFloatingKeyboardToEdge() {
        if (!floatingModeActive) return
        val (screenW, screenH) = currentScreenSize()
        val floatW = FloatingKeyboardPolicy.floatingWidth(screenW, screenH)
        val leftDist = floatPosX
        val rightDist = screenW - (floatPosX + floatW)
        val side = if (leftDist <= rightDist) FloatingKeyboardPolicy.SIDE_LEFT else FloatingKeyboardPolicy.SIDE_RIGHT
        floatPosX = FloatingKeyboardPolicy.dockX(side, floatW, screenW)
        val win = window.window ?: return
        val lp = win.attributes ?: return
        lp.x = floatPosX
        runCatching {
            win.attributes = lp
            if (decorView.isAttachedToWindow) systemWindowManager.updateViewLayout(decorView, lp)
        }
        persistFloatingPosition()
        publishKeyboardGeometry()
    }

    fun exitFloatingKeyboardToBottom() {
        floatingSessionOverride = false
        applyFloatingWindowMode(force = true)
        Toast.makeText(this, "已切回底部键盘（本次手动选择）", Toast.LENGTH_SHORT).show()
    }

    fun toggleFloatingKeyboardFromUser() {
        floatingSessionOverride = !floatingModeActive
        applyFloatingWindowMode(force = true)
        Toast.makeText(this, if (floatingModeActive) "已切到浮动键盘" else "已切回底部键盘", Toast.LENGTH_SHORT).show()
    }

    fun debugStartAiCard(option: String) {
        floatingMainHandler.post { inputView?.debugStartAiCard(option) }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (com.osfans.trime.ime.voice.AsrIdlePolicy.shouldUnloadOnTrimMemory(level)) {
            runCatching { spaceHoldVoice.releaseLocalAsrModelsOnMemoryPressure() }
        }
    }

    fun isScreenAssistAccessibilityGranted(): Boolean = com.osfans.trime.screenassist.ScreenAssistLifecyclePolicy.isAccessibilityGrantedBySettings(
        android.provider.Settings.Secure.getString(contentResolver, android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES),
        android.provider.Settings.Secure.getString(contentResolver, android.provider.Settings.Secure.ACCESSIBILITY_ENABLED),
        packageName,
        com.osfans.trime.screenassist.ScreenAssistAccessibilityService::class.java.name,
    )

    fun toggleScreenAssistFromToolbar() {
        val prefs = com.osfans.trime.data.prefs.AppPrefs.defaultInstance().screenAssist
        if (!isScreenAssistAccessibilityGranted()) {
            Toast.makeText(this, "无障碍尚未授权，请先在系统设置中开启屏幕助手服务（不会自动修改权限）", Toast.LENGTH_LONG).show()
            runCatching {
                startActivity(
                    android.content.Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
            return
        }
        if (prefs.enabled.getValue()) {
            val svc = com.osfans.trime.screenassist.ScreenAssistAccessibilityService.instance
            if (svc != null) {
                svc.exitScreenAssistantCompletely("toolbar_toggle")
            } else {
                prefs.enabled.setValue(false)
                Toast.makeText(this, "已退出屏幕助手（系统无障碍权限保持不变）", Toast.LENGTH_SHORT).show()
            }
        } else {
            prefs.enabled.setValue(true)
            Toast.makeText(this, "已启用屏幕助手悬浮球（无障碍已授权，无需进主设置）", Toast.LENGTH_SHORT).show()
        }
    }

    fun openToolbarTranslateCard() {
        floatingMainHandler.post { inputView?.startToolbarTranslateCard() }
    }

    fun openVocabBookFromToolbar() {
        runCatching {
            startActivity(
                android.content.Intent(this, com.osfans.trime.ui.vocab.VocabBookActivity::class.java)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }

    fun collapseFloatingKeyboard() {
        FloatingImeState.updateKeyboardGeometry(false, floatingModeActive, null)
        requestHideSelf(0)
    }

    private fun publishKeyboardRect(visible: Boolean, floating: Boolean, r: PolicyRect) {
        FloatingImeState.updateKeyboardGeometry(
            visible,
            floating,
            android.graphics.Rect(r.left, r.top, r.right, r.bottom),
        )
    }

    private fun publishKeyboardGeometry() {
        val iv = inputView
        val kv = iv?.keyboardView
        if (!isInputViewShown || iv == null || kv == null || iv.height <= 0) {
            FloatingImeState.clearKeyboardGeometry()
            return
        }
        if (floatingModeActive) {
            val loc = IntArray(2).also { iv.getLocationOnScreen(it) }
            publishKeyboardRect(true, true, PolicyRect(loc[0], loc[1], loc[0] + iv.width, loc[1] + iv.height))
        } else {
            val loc = IntArray(2).also { kv.getLocationOnScreen(it) }
            publishKeyboardRect(true, false, PolicyRect(loc[0], loc[1], loc[0] + kv.width, loc[1] + kv.height))
        }
    }

    internal fun debugFloatingStateJson(): String {
        val win = window.window
        val lp = win?.attributes
        val loc = IntArray(2).also { win?.decorView?.getLocationOnScreen(it) }
        val iv = inputView
        return org.json.JSONObject()
            .put("serviceAlive", true)
            .put("floatingActive", floatingModeActive)
            .put("isInputViewShown", isInputViewShown)
            .put("inputAreaHeight", contentView.findViewById<FrameLayout>(android.R.id.inputArea)?.height ?: -1)
            .put("inputViewHeight", iv?.height ?: -1)
            .put("keyboardViewHeight", iv?.keyboardView?.height ?: -1)
            .put("windowAttrWidth", lp?.width ?: -1)
            .put("windowAttrHeight", lp?.height ?: -1)
            .put("windowGravity", lp?.gravity ?: -1)
            .put("windowAttrX", lp?.x ?: -1)
            .put("windowAttrY", lp?.y ?: -1)
            .put("windowFlags", lp?.flags ?: -1)
            .put("decorScreenX", loc[0])
            .put("decorScreenY", loc[1])
            .put("decorWidth", win?.decorView?.width ?: -1)
            .put("decorHeight", win?.decorView?.height ?: -1)
            .put("floatPosX", floatPosX)
            .put("floatPosY", floatPosY)
            .put("manualOverride", floatingSessionOverride?.toString() ?: "null")
            .put("savedLandX", prefs.keyboard.floatLandX.getValue())
            .put("savedLandY", prefs.keyboard.floatLandY.getValue())
            .put("savedPortX", prefs.keyboard.floatPortX.getValue())
            .put("savedPortY", prefs.keyboard.floatPortY.getValue())
            .put("keys", runCatching { org.json.JSONArray(inputView?.debugVisibleKeysJson() ?: "[]") }.getOrElse { org.json.JSONArray() })
            .put("controls", runCatching { org.json.JSONArray(inputView?.debugFloatingControlsJson() ?: "[]") }.getOrElse { org.json.JSONArray() })
            .put("ui", runCatching { org.json.JSONObject(inputView?.debugUiTargetsJson() ?: "{}") }.getOrElse { org.json.JSONObject() })
            .put("card", runCatching { org.json.JSONObject(inputView?.debugCardStateJson() ?: "{}") }.getOrElse { org.json.JSONObject() })
            .toString()
    }

    companion object {
        internal var debugActiveInstance: java.lang.ref.WeakReference<TrimeInputMethodService>? = null
    }

    private var showingDialog: Dialog? = null

    fun showDialog(dialog: Dialog) {
        showingDialog?.dismiss()
        dialog.window?.also {
            it.attributes.apply {
                token = decorView.windowToken
                type = WindowManager.LayoutParams.TYPE_APPLICATION_ATTACHED_DIALOG
            }
            it.addFlags(
                WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM or WindowManager.LayoutParams.FLAG_DIM_BEHIND,
            )
            it.setDimAmount(styledFloat(android.R.attr.backgroundDimAmount))
        }
        dialog.setOnDismissListener {
            showingDialog = null
        }
        dialog.show()
        showingDialog = dialog
    }
}

/**
 * A virtual Return carrying shift, control, alt, or meta is a key chord and is
 * forwarded with the modifier keys. Caps Lock or Num Lock alone is not.
 */
internal fun KeyModifiers.isReturnChord(): Boolean = shift || ctrl || alt || meta
