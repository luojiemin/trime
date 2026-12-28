/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.mode

import android.graphics.Point
import android.os.Build
import android.view.View
import android.view.WindowInsets
import com.osfans.trime.data.theme.Theme
import com.osfans.trime.ime.broadcast.EnterKeyDisplayDelegate
import com.osfans.trime.ime.core.TrimeInputMethodService
import com.osfans.trime.ime.keyboard.CommonKeyboardActionListener
import com.osfans.trime.ime.keyboard.Keyboard
import com.osfans.trime.ime.keyboard.KeyboardPrefs.isLandscapeMode
import com.osfans.trime.ime.keyboard.KeyboardView
import com.osfans.trime.ime.popup.PopupDelegate
import com.osfans.trime.ime.window.BoardWindow
import com.osfans.trime.ime.window.ResidentWindow
import org.kodein.di.DI
import org.kodein.di.instance
import splitties.dimensions.dp
import splitties.systemservices.windowManager

class CodeWindow(di: DI) :
    BoardWindow.NoBarBoardWindow(di),
    ResidentWindow {
    private val theme: Theme by instance()
    private val service: TrimeInputMethodService by instance()
    private val popup: PopupDelegate by instance()
    private val enterKeyDisplay: EnterKeyDisplayDelegate by instance()
    private val commonKeyboardActionListener: CommonKeyboardActionListener by instance()

    private var codeKeyboardView: KeyboardView? = null

    companion object : ResidentWindow.Key

    override val key: ResidentWindow.Key
        get() = CodeWindow

    override fun onCreateView(): View {
        val config = theme.presetKeyboards["code"] ?: theme.presetKeyboards["default"]
        val keyboard = Keyboard(context, theme, computeAllowedWidth(), config)
        return KeyboardView(
            context,
            theme,
            keyboard,
            popup,
            service,
            commonKeyboardActionListener.listener,
            enterKeyDisplay,
        ).also { codeKeyboardView = it }
    }

    private fun computeAllowedWidth(): Int {
        val padding = theme.style.run {
            if (context.isLandscapeMode()) keyboardPaddingLand else keyboardPadding
        }
        val safeWidth = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val windowMetrics = context.windowManager.maximumWindowMetrics
            val insets = windowMetrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
            )
            val displayWidth = context.resources.displayMetrics.widthPixels
            val windowWidth = windowMetrics.bounds.width() - insets.left - insets.right
            if (windowWidth < displayWidth - context.dp(1)) displayWidth else windowWidth
        } else {
            @Suppress("DEPRECATION")
            val size = Point()
            @Suppress("DEPRECATION")
            context.windowManager.defaultDisplay.getSize(size)
            size.x
        }
        return safeWidth - 2 * context.dp(padding)
    }

    override fun onAttached() {
    }

    override fun onDetached() {
        codeKeyboardView?.onDetach()
    }

    override fun refreshColors() {
        codeKeyboardView?.invalidateAllKeys()
    }
}
