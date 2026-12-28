/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.mode

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class KeyboardMode(
    val wireName: String,
    val actionToken: String,
) {
    TYPING("typing", "Ime_mode_typing"),
    CODE("code", "Ime_mode_code"),
    VOICE("voice", "Ime_mode_voice"),
    TODO("todo", "Ime_mode_todo"),
    ;

    companion object {
        fun fromWireName(value: String): KeyboardMode? = entries.firstOrNull {
            it.wireName.equals(value, ignoreCase = true) || it.name.equals(value, ignoreCase = true)
        }
    }
}

class KeyboardModeStateMachine(initialMode: KeyboardMode = KeyboardMode.TYPING) {
    private val _currentMode = MutableStateFlow(initialMode)
    val currentMode: StateFlow<KeyboardMode> = _currentMode.asStateFlow()

    fun switchTo(mode: KeyboardMode): Boolean {
        if (_currentMode.value == mode) return false
        _currentMode.value = mode
        return true
    }
}
