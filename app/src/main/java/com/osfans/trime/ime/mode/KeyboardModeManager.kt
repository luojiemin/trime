/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.mode

import androidx.core.content.ContextCompat
import com.osfans.trime.daemon.RimeSession
import com.osfans.trime.ime.broadcast.InputBroadcastReceiver
import com.osfans.trime.ime.core.TrimeInputMethodService
import com.osfans.trime.ime.keyboard.KeyboardWindow
import com.osfans.trime.ime.keyboard.TextSelectionMode
import com.osfans.trime.ime.window.BoardWindow
import com.osfans.trime.ime.window.BoardWindowManager
import kotlinx.coroutines.flow.StateFlow
import org.kodein.di.DI
import org.kodein.di.DIAware
import org.kodein.di.instance

class KeyboardModeManager(override val di: DI) :
    DIAware,
    InputBroadcastReceiver {
    private val service: TrimeInputMethodService by instance()
    private val rime: RimeSession by instance()
    private val windowManager: BoardWindowManager by instance()
    private val keyboardWindow: KeyboardWindow by instance()
    private val codeWindow: CodeWindow by instance()
    private val todoWindow: TodoWindow by instance()

    private val stateMachine = KeyboardModeStateMachine()

    val currentMode: StateFlow<KeyboardMode> = stateMachine.currentMode

    private var asciiModeBeforeCode: Boolean? = null

    fun switchTo(mode: KeyboardMode) {
        if (mode != KeyboardMode.TYPING) {
            TextSelectionMode.exit()
            service.ctrlKeyController.reset()
        }
        val effectiveMode = if (mode == KeyboardMode.VOICE) KeyboardMode.TYPING else mode
        val previous = stateMachine.currentMode.value
        val window = windowFor(effectiveMode)
        if (!stateMachine.switchTo(effectiveMode) && windowManager.isAttached(window)) {
            return
        }
        if (previous != effectiveMode) {
            onModeChanged(previous, effectiveMode)
        }
        ContextCompat.getMainExecutor(service).execute {
            if (!windowManager.isAttached(window)) {
                windowManager.attachWindow(window)
            }
        }
    }

    private fun windowFor(mode: KeyboardMode): BoardWindow = when (mode) {
        KeyboardMode.TYPING, KeyboardMode.VOICE -> keyboardWindow
        KeyboardMode.CODE -> codeWindow
        KeyboardMode.TODO -> todoWindow
    }

    private fun modeOfWindow(window: BoardWindow): KeyboardMode? = when (window) {
        is KeyboardWindow -> KeyboardMode.TYPING
        is CodeWindow -> KeyboardMode.CODE
        is TodoWindow -> KeyboardMode.TODO
        else -> null
    }

    private fun onModeChanged(previous: KeyboardMode, next: KeyboardMode) {
        if (next != KeyboardMode.TYPING) {
            service.postRimeJob { clearComposition() }
        }
        if (next == KeyboardMode.CODE && previous != KeyboardMode.CODE) {
            val savedAscii = rime.run { statusCached }.isAsciiMode
            asciiModeBeforeCode = savedAscii
            service.postRimeJob { setRuntimeOption("ascii_mode", true) }
        } else if (previous == KeyboardMode.CODE && next != KeyboardMode.CODE) {
            val restoreAscii = asciiModeBeforeCode
            asciiModeBeforeCode = null
            service.postRimeJob {
                clearComposition()
                if (restoreAscii != null) {
                    setRuntimeOption("ascii_mode", restoreAscii)
                }
            }
        }
    }

    override fun onWindowAttached(window: BoardWindow) {
        val mode = modeOfWindow(window) ?: return
        val previous = stateMachine.currentMode.value
        if (stateMachine.switchTo(mode)) {
            onModeChanged(previous, mode)
        }
    }
}
