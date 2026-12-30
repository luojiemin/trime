/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.keyboard

import android.os.SystemClock
import android.view.KeyEvent
import com.osfans.trime.data.obsidian.TodoRuntime
import com.osfans.trime.ime.core.TrimeInputMethodService

class CtrlKeyController(
    private val service: TrimeInputMethodService,
) {
    private var state: CtrlTabState = CtrlTabState()
    private val views = mutableSetOf<KeyView>()

    val ctrlLatched: Boolean
        get() = state.latched

    fun registerView(view: KeyView) {
        views.add(view)
        view.setCtrlLatchVisual(state.latched)
    }

    fun unregisterView(view: KeyView) {
        views.remove(view)
    }

    private fun syncVisuals() {
        views.forEach { it.setCtrlLatchVisual(state.latched) }
    }

    fun onCtrlTap() {
        state = CtrlTabLogic.onCtrlTap(state)
        syncVisuals()
        TodoRuntime.setStatus(if (state.latched) "Ctrl 已锁定：下一次按键将组合发送（Back 可取消）" else "已取消 Ctrl 锁定")
    }

    private fun shiftActiveNow(): Boolean = KeyboardWindow.currentKeyboard.modifier and KeyEvent.META_SHIFT_ON != 0

    private fun dispatchSteps(steps: List<KeyStep>) {
        val ic = service.currentInputConnection ?: return
        val now = SystemClock.uptimeMillis()
        steps.forEachIndexed { i, st ->
            val downTime = now + i * 8L
            val ev = KeyEvent(downTime, downTime, if (st.isDown) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP, st.keyCode, 0, st.metaState)
            ic.sendKeyEvent(ev)
        }
    }

    fun onTabLongPress() {
        val res = CtrlTabLogic.onTabLongPress(state, shiftActiveNow())
        state = res.nextState
        dispatchSteps(res.steps)
        syncVisuals()
        TodoRuntime.setStatus("已发送 Tab 组合键（Ctrl 锁存已清除）")
    }

    fun tryInterceptCombo(action: KeyAction): Boolean {
        val shift = shiftActiveNow()
        if (!CtrlTabLogic.canInterceptCombo(state, action.command, action.code, action.isModifierKey)) return false
        val res = CtrlTabLogic.onCtrlCombo(state, action.code, shift)
        state = res.nextState
        dispatchSteps(res.steps)
        syncVisuals()
        TodoRuntime.setStatus("已发送 Ctrl 组合键（单次组合后已解锁 Ctrl）")
        return true
    }

    fun onBackPressed(): Boolean {
        val (next, consumed) = CtrlTabLogic.onBack(state)
        state = next
        if (consumed) {
            syncVisuals()
            TodoRuntime.setStatus("已取消 Ctrl 锁定")
        }
        return consumed
    }

    fun reset() {
        state = CtrlTabState()
        syncVisuals()
    }
}
