/*
 * SPDX-FileCopyrightText: 2015 - 2025 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.bar.ui

import android.content.Context
import android.content.SharedPreferences
import android.view.View
import androidx.annotation.DrawableRes
import androidx.core.view.children
import androidx.core.view.isVisible
import androidx.preference.PreferenceManager
import com.google.android.flexbox.AlignItems
import com.google.android.flexbox.FlexDirection
import com.google.android.flexbox.FlexboxLayout
import com.google.android.flexbox.JustifyContent
import com.osfans.trime.data.prefs.AppPrefs
import com.osfans.trime.data.theme.Theme
import com.osfans.trime.data.theme.ThemeScope
import com.osfans.trime.data.theme.model.ToolBar
import com.osfans.trime.ime.bar.ToolbarVisibility
import splitties.dimensions.dp
import splitties.views.dsl.core.Ui
import splitties.views.dsl.core.view

class ButtonsBarUi(
    override val ctx: Context,
    private val scope: ThemeScope,
    private val onButtonClick: ((String) -> Unit)? = null,
) : Ui {
    private val theme: Theme get() = scope.theme

    override val root = view(::FlexboxLayout) {
        alignItems = AlignItems.CENTER
        justifyContent = JustifyContent.FLEX_START
        flexDirection = FlexDirection.ROW_REVERSE
    }

    val firstButton: ToolButton?

    private val defaultButtonSize = theme.style.run { candidateViewHeight + commentHeight }

    private val sharedPrefs: SharedPreferences by lazy { PreferenceManager.getDefaultSharedPreferences(ctx) }
    private val trackedButtons = mutableListOf<Pair<String, ToolButton>>()
    private var prefListenerRegistered = false

    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        applyToolbarVisibility()
    }

    private fun isActionVisible(action: String): Boolean = ToolbarVisibility.isButtonVisible(
        action,
        sharedPrefs.getBoolean(AppPrefs.Keyboard.SHOW_TOOLBAR_POLISH, false),
        sharedPrefs.getBoolean(AppPrefs.Keyboard.SHOW_TOOLBAR_CLIPBOARD, true),
        sharedPrefs.getBoolean(AppPrefs.Keyboard.SHOW_TOOLBAR_UNDO, true),
    )

    private fun applyToolbarVisibility() {
        trackedButtons.forEach { (action, btn) ->
            btn.isVisible = isActionVisible(action)
        }
    }

    private fun registerPrefListener() {
        if (!prefListenerRegistered) {
            sharedPrefs.registerOnSharedPreferenceChangeListener(prefListener)
            prefListenerRegistered = true
        }
    }

    private fun unregisterPrefListener() {
        if (prefListenerRegistered) {
            sharedPrefs.unregisterOnSharedPreferenceChangeListener(prefListener)
            prefListenerRegistered = false
        }
    }

    private fun toolButton(
        buttonConfig: ToolBar.Button?,
        @DrawableRes icon: Int = 0,
    ): ToolButton = if (buttonConfig != null) {
        ToolButton(ctx, buttonConfig, scope).apply {
            setOnClickListener { onButtonClick?.invoke(buttonConfig.action) }
            val longPressAction = buttonConfig.longPressAction
            if (longPressAction.isNotEmpty()) {
                setOnLongClickListener {
                    onButtonClick?.invoke(longPressAction)
                    true
                }
            }
            isVisible = isActionVisible(buttonConfig.action)
            trackedButtons.add(buttonConfig.action to this)
        }
    } else {
        ToolButton(ctx, icon, scope).apply {
            setOnClickListener { onButtonClick?.invoke("") }
        }
    }

    init {
        val buttons = theme.toolBar.buttons
        firstButton = buttons.firstOrNull()?.let { toolButton(it) }

        buttons.drop(1).forEach { config ->
            val button = toolButton(config)
            val size = getButtonSize(config)
            val lParams = FlexboxLayout.LayoutParams(size.first, size.second).apply {
                marginEnd = ctx.dp(theme.toolBar.buttonSpacing)
            }
            root.addView(button, lParams)
        }

        registerPrefListener()
        root.addOnAttachStateChangeListener(
            object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    registerPrefListener()
                    applyToolbarVisibility()
                }

                override fun onViewDetachedFromWindow(v: View) {
                    unregisterPrefListener()
                }
            },
        )
    }

    internal fun getButtonSize(config: ToolBar.Button?, customDefaultSize: Int = defaultButtonSize): Pair<Int, Int> {
        val sizeList = config?.size?.takeIf { it.size == 2 } ?: List(2) { customDefaultSize }
        val (width, height) = sizeList

        val finalWidth = if (width >= 0) ctx.dp(width) else width
        val finalHeight = if (height >= 0) ctx.dp(height) else height

        return finalWidth to finalHeight
    }

    fun updateStyle(option: String, enabled: Boolean) {
        root.children.forEach { (it as ToolButton).updateStyle(option, enabled) }
    }

    fun updateActiveAction(action: String) {
        firstButton?.setActive(action.isNotEmpty() && firstButton.actionToken == action)
        root.children.forEach { (it as ToolButton).setActive(action.isNotEmpty() && it.actionToken == action) }
    }

    /** Restyles the toolbar buttons after a scheme switch. */
    fun refreshColors() {
        firstButton?.refreshColors()
        root.children.forEach { (it as ToolButton).refreshColors() }
        applyToolbarVisibility()
    }
}
