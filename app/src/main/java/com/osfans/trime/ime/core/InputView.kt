/*
 * SPDX-FileCopyrightText: 2015 - 2025 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.core

import android.annotation.SuppressLint
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InlineSuggestionsResponse
import android.widget.ImageView
import android.widget.TextView
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.isInvisible
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.lifecycle.lifecycleScope
import com.osfans.trime.core.CompositionProto
import com.osfans.trime.core.RimeMessage
import com.osfans.trime.daemon.RimeSession
import com.osfans.trime.data.obsidian.TodoRuntime
import com.osfans.trime.data.prefs.AppPrefs
import com.osfans.trime.data.theme.Theme
import com.osfans.trime.data.theme.ThemeScope
import com.osfans.trime.ime.ai.AiCardController
import com.osfans.trime.ime.bar.InputBarDelegate
import com.osfans.trime.ime.broadcast.EnterKeyDisplayDelegate
import com.osfans.trime.ime.broadcast.InputBroadcastReceiver
import com.osfans.trime.ime.broadcast.InputBroadcaster
import com.osfans.trime.ime.candidates.compact.CompactCandidateDelegate
import com.osfans.trime.ime.candidates.popup.PopupCandidatesMode
import com.osfans.trime.ime.composition.PreeditDelegate
import com.osfans.trime.ime.keyboard.CommonKeyboardActionListener
import com.osfans.trime.ime.keyboard.KeyboardPrefs.isLandscapeMode
import com.osfans.trime.ime.keyboard.KeyboardWindow
import com.osfans.trime.ime.keyboard.TextSelectionMode
import com.osfans.trime.ime.mode.CodeWindow
import com.osfans.trime.ime.mode.KeyboardMode
import com.osfans.trime.ime.mode.KeyboardModeManager
import com.osfans.trime.ime.mode.TodoWindow
import com.osfans.trime.ime.mode.VoiceWindow
import com.osfans.trime.ime.p4.P4BottomBar
import com.osfans.trime.ime.p4.P4DispatchController
import com.osfans.trime.ime.popup.PopupDelegate
import com.osfans.trime.ime.symbol.LiquidWindow
import com.osfans.trime.ime.window.BoardWindowManager
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.kodein.di.DI
import org.kodein.di.DIAware
import org.kodein.di.allInstances
import org.kodein.di.bindInstance
import org.kodein.di.bindSingleton
import org.kodein.di.instance
import splitties.dimensions.dp
import splitties.views.dsl.constraintlayout.above
import splitties.views.dsl.constraintlayout.below
import splitties.views.dsl.constraintlayout.bottomOfParent
import splitties.views.dsl.constraintlayout.centerHorizontally
import splitties.views.dsl.constraintlayout.centerInParent
import splitties.views.dsl.constraintlayout.constraintLayout
import splitties.views.dsl.constraintlayout.endOfParent
import splitties.views.dsl.constraintlayout.endToStartOf
import splitties.views.dsl.constraintlayout.lParams
import splitties.views.dsl.constraintlayout.startOfParent
import splitties.views.dsl.constraintlayout.startToEndOf
import splitties.views.dsl.constraintlayout.topOfParent
import splitties.views.dsl.core.add
import splitties.views.dsl.core.imageView
import splitties.views.dsl.core.matchParent
import splitties.views.dsl.core.view
import splitties.views.dsl.core.wrapContent
import splitties.views.imageDrawable

/**
 * Successor of the old InputRoot
 */
@SuppressLint("ViewConstructor")
class InputView(
    service: TrimeInputMethodService,
    rime: RimeSession,
    scope: ThemeScope,
) : BaseInputView(service, rime, scope),
    DIAware {
    private val keyboardBackground =
        imageView {
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
    private val placeholderListener = OnClickListener { }

    private val leftPaddingSpace =
        view(::View) {
            isFocusable = false
            setOnClickListener(placeholderListener)
        }

    private val rightPaddingSpace =
        view(::View) {
            isFocusable = false
            setOnClickListener(placeholderListener)
        }

    private val bottomPaddingSpace =
        view(::View) {
            isFocusable = false
            setBackgroundColor(scope.colors.candidateBackground)
            setOnClickListener(placeholderListener)
        }

    private var navBottomInsetPx = 0

    private val updateWindowViewHeightJob: Job
    private val todoStateCollectJob: Job

    override val di = DI {
        bindInstance<InputView> { this@InputView }
        bindInstance<ContextThemeWrapper> { themedContext }
        bindInstance<ThemeScope> { scope }
        bindInstance<Theme> { scope.theme }
        bindInstance<TrimeInputMethodService> { service }
        bindInstance<RimeSession> { rime }
        bindSingleton { InputBroadcaster() }
        bindSingleton { PopupDelegate(di) }
        bindSingleton { EnterKeyDisplayDelegate(di) }
        bindSingleton { PreeditDelegate(di) }
        bindSingleton { CommonKeyboardActionListener(di) }
        bindSingleton { BoardWindowManager(di) }
        bindSingleton { InputBarDelegate(di) }
        bindSingleton { CompactCandidateDelegate(di) }
        bindSingleton { KeyboardWindow(di) }
        bindSingleton { LiquidWindow(di) }
        bindSingleton { CodeWindow(di) }
        bindSingleton { VoiceWindow(di) }
        bindSingleton { TodoWindow(di) }
        bindSingleton { KeyboardModeManager(di) }
        bindSingleton { AiCardController(di, this@InputView) }
        bindSingleton { P4DispatchController(di) }
    }

    private val broadcaster: InputBroadcaster by instance()
    private val popup: PopupDelegate by instance()
    private val enterKeyDisplay: EnterKeyDisplayDelegate by instance()
    private val preedit: PreeditDelegate by instance()
    private val windowManager: BoardWindowManager by instance()
    private val inputBar: InputBarDelegate by instance()
    private val keyboardWindow: KeyboardWindow by instance()
    private val liquidWindow: LiquidWindow by instance()
    private val codeWindow: CodeWindow by instance()
    private val voiceWindow: VoiceWindow by instance()
    private val todoWindow: TodoWindow by instance()
    private val aiCardController: AiCardController by instance()
    private val p4DispatchController: P4DispatchController by instance()
    private val keyboardModeManager: KeyboardModeManager by instance()

    private val candidatesMode by AppPrefs.defaultInstance().candidates.mode

    private val keyboardSidePadding = theme.style.keyboardPadding
    private val keyboardSidePaddingLandscape = theme.style.keyboardPaddingLand
    private val keyboardBottomPadding = theme.style.keyboardPaddingBottom
    private val keyboardBottomPaddingLandscape = theme.style.keyboardPaddingLandBottom

    private val keyboardSidePaddingPx: Int
        get() {
            val value =
                if (context.isLandscapeMode()) keyboardSidePaddingLandscape else keyboardSidePadding
            return dp(value)
        }

    private var lastAppearanceState = Triple(false, false, false)

    private fun broadcastKeyAppearanceUpdate() {
        val composing = rime.run { statusCached.isComposing }
        val hasMenu = rime.run { hasMenu }
        val paging = rime.run { paging }
        val current = Triple(composing, hasMenu, paging)
        if (current != lastAppearanceState) {
            lastAppearanceState = current
            broadcaster.onKeyAppearanceUpdate(current.first, current.second, current.third)
        }
    }

    private val keyboardBottomPaddingPx: Int
        get() {
            val value =
                if (context.isLandscapeMode()) keyboardBottomPaddingLandscape else keyboardBottomPadding
            return dp(value)
        }

    val keyboardView: View
    private lateinit var selectionBanner: TextView
    private var lastKeyboardHeightPx = 0
    private var wenyanAiExtraTopPx = 0
    private val wenyanAiBar by lazy {
        com.osfans.trime.ime.wenyan.WenyanAiBarController(di, service, scope, onBarHeightChanged = { extra ->
            applyWenyanAiBarLayout(extra)
        })
    }

    /** Restyles colors after a scheme switch without rebuilding the view tree. */
    fun refreshColors() {
        keyboardBackground.imageDrawable = scope.drawable("keyboard_background")
        popup.refreshColors()
        keyboardWindow.refreshColors()
        inputBar.refreshColors()
        preedit.refreshColors()
        windowManager.refreshColors()
    }

    init {
        // MUST call before any operation
        val receivers: List<InputBroadcastReceiver> by allInstances()
        receivers.forEach { broadcaster.addReceiver(it) }

        windowManager.cacheResidentWindow(keyboardWindow, createView = true)
        windowManager.cacheResidentWindow(liquidWindow)
        windowManager.cacheResidentWindow(codeWindow)
        windowManager.cacheResidentWindow(voiceWindow)
        windowManager.cacheResidentWindow(todoWindow)
        // show KeyboardWindow by default
        windowManager.attachWindow(KeyboardWindow)

        val p4BottomBar = P4BottomBar(
            context = context,
            scope = scope,
            onOpenTodo = { keyboardModeManager.switchTo(KeyboardMode.TODO) },
        )

        keyboardBackground.imageDrawable = scope.drawable("keyboard_background")

        keyboardView =
            constraintLayout {
                isMotionEventSplittingEnabled = true
                add(
                    keyboardBackground,
                    lParams(matchParent, matchParent) {
                        centerInParent()
                    },
                )
                add(
                    inputBar.view,
                    lParams(matchParent, dp(inputBar.themedHeight)) {
                        topOfParent()
                        centerHorizontally()
                    },
                )
                add(
                    TextView(context).apply {
                        text = "选择模式：H左 J下 K上 L右 扩展选区 · Esc / 再长按 Shift / 点此退出"
                        textSize = 12f
                        gravity = Gravity.CENTER
                        setTypeface(typeface, android.graphics.Typeface.BOLD)
                        setTextColor(scope.colors.hilitedCandidateTextColor)
                        background = GradientDrawable().apply {
                            setColor(scope.colors.hilitedCandidateBackColor)
                            cornerRadius = dp(4).toFloat()
                        }
                        isFocusable = false
                        isClickable = true
                        visibility = View.INVISIBLE
                        setOnClickListener { TextSelectionMode.exit() }
                    }.also { selectionBanner = it },
                    lParams(matchParent, dp(inputBar.themedHeight)) {
                        topOfParent()
                        centerHorizontally()
                    },
                )
                add(
                    leftPaddingSpace,
                    lParams {
                        below(inputBar.view)
                        startOfParent()
                        bottomOfParent()
                    },
                )
                add(
                    rightPaddingSpace,
                    lParams {
                        below(inputBar.view)
                        endOfParent()
                        bottomOfParent()
                    },
                )
                add(
                    windowManager.view,
                    lParams {
                        below(inputBar.view)
                        above(p4BottomBar.marqueeView)
                    },
                )
                add(
                    wenyanAiBar.root,
                    lParams(matchParent, dp(34)) {
                        below(inputBar.view)
                        startOfParent()
                        endOfParent()
                    },
                )
                add(
                    p4BottomBar.marqueeView,
                    lParams(matchParent, dp(28)) {
                        above(bottomPaddingSpace)
                        startOfParent()
                        endOfParent()
                    },
                )
                add(
                    bottomPaddingSpace,
                    lParams {
                        startToEndOf(leftPaddingSpace)
                        endToStartOf(rightPaddingSpace)
                        bottomOfParent()
                    },
                )
                add(
                    aiCardController.root,
                    lParams(0, 0) {
                        below(inputBar.view)
                        above(p4BottomBar.marqueeView)
                        startOfParent()
                        endOfParent()
                        marginStart = dp(4)
                        marginEnd = dp(4)
                        topMargin = dp(4)
                        bottomMargin = dp(4)
                    },
                )
            }

        TextSelectionMode.onChanged = { active ->
            inputBar.view.isInvisible = active
            selectionBanner.isVisible = active
        }

        updateWindowViewHeightJob =
            service.lifecycleScope.launch {
                keyboardWindow.currentKeyboardHeight.collect {
                    lastKeyboardHeightPx = it
                    windowManager.view.updateLayoutParams<LayoutParams> {
                        topMargin = wenyanAiExtraTopPx
                        height = (it - wenyanAiExtraTopPx).coerceAtLeast(dp(120))
                    }
                }
            }

        todoStateCollectJob =
            service.lifecycleScope.launch {
                TodoRuntime.state.collect { snapshot -> p4BottomBar.render(snapshot) }
            }
        if (AppPrefs.defaultInstance().obsidian.treeUri.getValue().isNotBlank()) {
            service.lifecycleScope.launch { TodoRuntime.refresh(updateStatus = false) }
        }

        updateKeyboardSize()

        add(
            preedit.ui.root,
            lParams(wrapContent, wrapContent) {
                above(keyboardView)
                startOfParent()
            },
        )

        add(
            keyboardView,
            lParams(matchParent, wrapContent) {
                centerHorizontally()
                bottomOfParent()
            },
        )

        add(
            popup.root,
            lParams(matchParent, matchParent) {
                centerInParent()
            },
        )
    }

    private fun updateBottomSpace() {
        bottomPaddingSpace.updateLayoutParams<LayoutParams> {
            height = keyboardBottomPaddingPx + navBottomInsetPx
            bottomMargin = 0
        }
    }

    private fun updateKeyboardSize() {
        updateBottomSpace()
        val sidePadding = keyboardSidePaddingPx
        val unset = LayoutParams.UNSET
        if (sidePadding == 0) {
            // hide side padding space views when unnecessary
            leftPaddingSpace.visibility = View.GONE
            rightPaddingSpace.visibility = View.GONE
            windowManager.view.updateLayoutParams<LayoutParams> {
                startToEnd = unset
                endToStart = unset
                startOfParent()
                endOfParent()
            }
        } else {
            leftPaddingSpace.visibility = View.VISIBLE
            rightPaddingSpace.visibility = View.VISIBLE
            leftPaddingSpace.updateLayoutParams {
                width = sidePadding
            }
            rightPaddingSpace.updateLayoutParams {
                width = sidePadding
            }
            windowManager.view.updateLayoutParams<LayoutParams> {
                startToStart = unset
                endToEnd = unset
                startToEndOf(leftPaddingSpace)
                endToStartOf(rightPaddingSpace)
            }
        }
        preedit.ui.root.setPadding(sidePadding, 0, sidePadding, 0)
        inputBar.view.setPadding(sidePadding, 0, sidePadding, 0)
    }

    override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
        navBottomInsetPx = getNavBarBottomInset(insets)
        updateBottomSpace()
        return insets
    }

    fun startInput(
        info: EditorInfo,
        restarting: Boolean = false,
    ) {
        com.osfans.trime.screenassist.ScreenAssistImePrivacy.updateFromEditor(info.imeOptions, EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING)
        updateEnterKeyLabel(info)
        runCatching { service.spaceHoldVoice.onInputSessionEnded() }
        runCatching { service.ctrlKeyController.reset() }
        broadcaster.onStartInput(info)
        if (!restarting) {
            TextSelectionMode.exit()
            aiCardController.onInputContextChanged()
            if (!voiceWindow.handleStartInputResume()) {
                windowManager.attachWindow(KeyboardWindow)
            }
        }
    }

    fun updateEnterKeyLabel(info: EditorInfo) {
        enterKeyDisplay.updateLabelOnEditorInfo(info)
    }

    fun onInputSessionEnded() {
        com.osfans.trime.screenassist.ScreenAssistImePrivacy.clear()
        TextSelectionMode.exit()
        voiceWindow.onInputSessionEnded()
        runCatching { service.spaceHoldVoice.onInputSessionEnded() }
        runCatching { service.ctrlKeyController.reset() }
        runCatching { wenyanAiBar.onInputSessionEnded() }
    }

    private fun applyWenyanAiBarLayout(extraPx: Int) {
        wenyanAiExtraTopPx = extraPx
        windowManager.view.updateLayoutParams<LayoutParams> {
            topMargin = extraPx
            if (lastKeyboardHeightPx > 0) {
                height = (lastKeyboardHeightPx - extraPx).coerceAtLeast(dp(120))
            }
        }
    }

    override fun handleRimeMessage(it: RimeMessage<*>) {
        if (it is RimeMessage.CompositionMessage || it is RimeMessage.SchemaMessage || it is RimeMessage.StatusMessage) {
            runCatching { wenyanAiBar.onRimeUpdate() }
        }
        when (it) {
            is RimeMessage.SchemaMessage -> {
                broadcaster.onRimeSchemaUpdated(it.data)

                windowManager.attachWindow(KeyboardWindow)
            }

            is RimeMessage.OptionMessage -> {
                broadcaster.onRimeOptionUpdated(it.data)

                if (it.data.option == "_liquid_keyboard") {
                    ContextCompat.getMainExecutor(service).execute {
                        windowManager.attachWindow(LiquidWindow)
                        liquidWindow.setDataByIndex(0)
                    }
                }
            }

            is RimeMessage.CompositionMessage -> {
                val data = if (candidatesMode == PopupCandidatesMode.ALWAYS_SHOW) {
                    CompositionProto()
                } else {
                    it.data
                }
                broadcaster.onCompositionUpdate(data)
            }

            is RimeMessage.BulkCandidatesMessage -> {
                broadcaster.onCandidateListUpdate(it.data)
            }

            else -> {}
        }
        broadcastKeyAppearanceUpdate()
    }

    fun updateSelection(
        start: Int,
        end: Int,
    ) {
        broadcaster.onSelectionUpdate(start, end)
    }

    @RequiresApi(Build.VERSION_CODES.R)
    fun handleInlineSuggestions(response: InlineSuggestionsResponse): Boolean = inputBar.handleInlineSuggestions(response)

    override fun onDetachedFromWindow() {
        runCatching { wenyanAiBar.destroy() }
        TextSelectionMode.onChanged = null
        aiCardController.onViewDestroyed()
        ViewCompat.setOnApplyWindowInsetsListener(this, null)
        // cancel the notification job and clear all broadcast receivers,
        // implies that InputView should not be attached again after detached.
        updateWindowViewHeightJob.cancel()
        todoStateCollectJob.cancel()
        popup.root.removeAllViews()
        broadcaster.clear()
        super.onDetachedFromWindow()
    }
}
