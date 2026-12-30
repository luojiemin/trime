/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.bar

object ToolbarVisibility {
    const val POLISH_ACTION = "Kimi_polish"
    const val CLIPBOARD_ACTION = "Toolbar_clipboard"
    const val UNDO_ACTION = "Toolbar_undo"

    fun isButtonVisible(action: String, showPolish: Boolean, showClipboard: Boolean, showUndo: Boolean = true): Boolean = when (action) {
        POLISH_ACTION -> showPolish
        CLIPBOARD_ACTION -> showClipboard
        UNDO_ACTION -> showUndo
        else -> true
    }

    fun visibleActions(actions: List<String>, showPolish: Boolean, showClipboard: Boolean, showUndo: Boolean = true): List<String> = actions.filter { isButtonVisible(it, showPolish, showClipboard, showUndo) }
}
