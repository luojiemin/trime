/*
 * SPDX-FileCopyrightText: 2015 - 2025 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.core

import android.annotation.SuppressLint
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InlineSuggestionsResponse
import android.widget.ImageView
import android.widget.LinearLayout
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
    private var floatingChromeVisible = false

    private val floatingHeader: LinearLayout = buildFloatingHeader()

    private fun buildFloatingHeader(): LinearLayout {
        fun actionLabel(text: String, desc: String, onClick: () -> Unit) = TextView(context).apply {
            this.text = text
            contentDescription = desc
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(232, 236, 245))
            setPadding(dp(8), 0, dp(8), 0)
            isFocusable = false
            isClickable = true
            background = GradientDrawable().apply {
                setColor(Color.rgb(52, 58, 74))
                cornerRadius = dp(7).toFloat()
            }
            setOnClickListener { onClick() }
        }

        val handle = TextView(context).apply {
            text = "≡  浮动键盘拖动柄"
            contentDescription = "floating_drag_handle"
            textSize = 12f
            gravity = Gravity.CENTER_VERTICAL
            setTextColor(Color.rgb(206, 214, 232))
            setPadding(dp(10), 0, dp(6), 0)
            isFocusable = false
        }
        var lastX = 0f
        var lastY = 0f
        handle.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastX = ev.rawX
                    lastY = ev.rawY
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - lastX
                    val dy = ev.rawY - lastY
                    lastX = ev.rawX
                    lastY = ev.rawY
                    service.moveFloatingKeyboardBy(dx.toInt(), dy.toInt())
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (ev.actionMasked == MotionEvent.ACTION_UP) v.performClick()
                    service.endFloatingKeyboardDrag()
                    true
                }

                else -> false
            }
        }

        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(2), dp(4), dp(2))
            visibility = View.GONE
            background = GradientDrawable().apply {
                setColor(Color.rgb(30, 34, 45))
                cornerRadius = dp(10).toFloat()
            }
            addView(handle, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
            addView(actionLabel("贴边", "floating_snap_edge") { service.snapFloatingKeyboardToEdge() })
            addView(actionLabel("底部", "floating_to_bottom") { service.exitFloatingKeyboardToBottom() }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(26)).apply { marginStart = dp(4) })
            addView(actionLabel("收起", "floating_collapse") { service.collapseFloatingKeyboard() }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(26)).apply { marginStart = dp(4) })
        }
    }

    fun setFloatingChromeVisible(visible: Boolean) {
        if (floatingChromeVisible == visible) return
        floatingChromeVisible = visible
        floatingHeader.visibility = if (visible) View.VISIBLE else View.GONE
        updateBottomSpace()
        requestLayout()
    }

    fun applyFloatingModeVisuals(enabled: Boolean) {
        setFloatingChromeVisible(enabled)
        keyboardWindow.setFloatingCompact(enabled)
    }

    fun debugVisibleKeysJson(): String = keyboardWindow.debugVisibleKeysJson()

    fun debugCardStateJson(): String = runCatching { aiCardController.debugCardStateJson() }.getOrDefault("{}")

    fun debugStartAiCard(option: String) {
        aiCardController.start(option)
    }

    fun startToolbarTranslateCard() {
        aiCardController.start("translate")
    }

    fun debugFloatingControlsJson(): String {
        val arr = org.json.JSONArray()
        for (i in 0 until floatingHeader.childCount) {
            val c = floatingHeader.getChildAt(i) ?: continue
            val desc = c.contentDescription?.toString()?.takeIf { it.isNotBlank() } ?: "floating_drag_handle"
            val loc = IntArray(2).also { c.getLocationOnScreen(it) }
            arr.put(
                org.json.JSONObject()
                    .put("desc", desc)
                    .put("cx", loc[0] + c.width / 2)
                    .put("cy", loc[1] + c.height / 2)
                    .put("w", c.width)
                    .put("h", c.height)
                    .put("shown", floatingChromeVisible && c.isShown && c.width > 0),
            )
        }
        return arr.toString()
    }

    private fun collectClickable(root: View, out: MutableList<View>) {
        if (root.isClickable && root.visibility == View.VISIBLE) out.add(root)
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) collectClickable(root.getChildAt(i) ?: continue, out)
        }
    }

    private fun collectTextView(root: View, text: String, out: MutableList<TextView>) {
        if (root is TextView && root.text?.toString() == text) out.add(root)
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) collectTextView(root.getChildAt(i) ?: continue, text, out)
        }
    }

    private fun collectTextViewPrefix(root: View, prefix: String, out: MutableList<TextView>) {
        if (root is TextView && root.text?.toString()?.startsWith(prefix) == true) out.add(root)
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) collectTextViewPrefix(root.getChildAt(i) ?: continue, prefix, out)
        }
    }

    private fun viewCenterObj(v: View?): org.json.JSONObject {
        if (v == null) return org.json.JSONObject().put("shown", false)
        val loc = IntArray(2).also { v.getLocationOnScreen(it) }
        return org.json.JSONObject()
            .put("cx", loc[0] + v.width / 2)
            .put("cy", loc[1] + v.height / 2)
            .put("w", v.width)
            .put("h", v.height)
            .put("shown", v.isShown && v.width > 0 && v.height > 0)
    }

    fun debugUiTargetsJson(): String {
        val clickables = mutableListOf<View>()
        collectClickable(inputBar.view, clickables)
        val leftBtn = clickables.minByOrNull { v ->
            val l = IntArray(2).also { v.getLocationOnScreen(it) }
            l[0]
        }
        val menuTexts = mutableListOf<TextView>()
        collectTextView(this, "切换浮动键盘", menuTexts)
        val menuView = menuTexts.firstOrNull { it.isShown }
        val saMenuTexts = mutableListOf<TextView>()
        collectTextViewPrefix(this, "屏幕助手：", saMenuTexts)
        val saMenuView = saMenuTexts.firstOrNull { it.isShown }
        val trMenuTexts = mutableListOf<TextView>()
        collectTextView(this, "翻译选区", trMenuTexts)
        val trMenuView = trMenuTexts.firstOrNull { it.isShown }
        return org.json.JSONObject()
            .put("toolbarOverflow", viewCenterObj(leftBtn))
            .put("menuFloatingEntry", viewCenterObj(menuView))
            .put("menuScreenAssistLabel", saMenuView?.text?.toString() ?: "")
            .put("menuScreenAssistEntry", viewCenterObj(saMenuView))
            .put("menuTranslateEntry", viewCenterObj(trMenuView))
            .toString()
    }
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
                    floatingHeader,
                    lParams(matchParent, dp(32)) {
                        topOfParent()
                        centerHorizontally()
                    },
                )
                add(
                    inputBar.view,
                    lParams(matchParent, dp(inputBar.themedHeight)) {
                        below(floatingHeader)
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
                        below(floatingHeader)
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
        bottomPaddingSpace.visibility = if (floatingChromeVisible) View.GONE else View.VISIBLE
        bottomPaddingSpace.updateLayoutParams<LayoutParams> {
            height = if (floatingChromeVisible) 0 else keyboardBottomPaddingPx + navBottomInsetPx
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
            windowManager.attachWindow(KeyboardWindow)
        }
    }

    fun updateEnterKeyLabel(info: EditorInfo) {
        enterKeyDisplay.updateLabelOnEditorInfo(info)
    }

    fun onInputSessionEnded() {
        com.osfans.trime.screenassist.ScreenAssistImePrivacy.clear()
        TextSelectionMode.exit()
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
