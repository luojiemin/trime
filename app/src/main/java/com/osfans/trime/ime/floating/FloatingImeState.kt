/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.floating

import android.graphics.Rect

object FloatingImeState {
    var screenAssistPanelOpen: Boolean = false
        private set
    var screenAssistEditing: Boolean = false
        private set

    var keyboardVisible: Boolean = false
        private set
    var keyboardFloating: Boolean = false
        private set
    var keyboardRect: Rect? = null
        private set

    var hostImmersiveHint: Boolean? = null
        private set

    private val listeners = linkedSetOf<() -> Unit>()

    fun setHostImmersiveHint(value: Boolean?) {
        if (hostImmersiveHint == value) return
        hostImmersiveHint = value
        notifyListeners()
    }

    fun addListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    fun setScreenAssistSession(panelOpen: Boolean, editing: Boolean) {
        val changed = screenAssistPanelOpen != panelOpen || screenAssistEditing != editing
        screenAssistPanelOpen = panelOpen
        screenAssistEditing = editing
        if (changed) notifyListeners()
    }

    fun updateKeyboardGeometry(visible: Boolean, floating: Boolean, rect: Rect?) {
        val prev = keyboardRect
        val changed = keyboardVisible != visible ||
            keyboardFloating != floating ||
            prev?.left != rect?.left ||
            prev?.top != rect?.top ||
            prev?.right != rect?.right ||
            prev?.bottom != rect?.bottom
        keyboardVisible = visible
        keyboardFloating = floating
        keyboardRect = rect?.let { Rect(it) }
        if (changed) notifyListeners()
    }

    fun clearKeyboardGeometry() {
        updateKeyboardGeometry(false, floating = false, rect = null)
    }

    private fun notifyListeners() {
        listeners.toList().forEach { runCatching { it() } }
    }
}
