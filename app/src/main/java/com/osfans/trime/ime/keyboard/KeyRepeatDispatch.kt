/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.keyboard

object KeyRepeatDispatch {
    fun repeatActionBehavior(repeatLongClick: Boolean): KeyBehavior = if (repeatLongClick) KeyBehavior.LONG_CLICK else KeyBehavior.CLICK

    /** GestureFrame repeat ticks emit KeyBehavior.CLICK with longPress=true; finger UP emits LONG_CLICK and must not fire another action. */
    fun shouldDispatchOnRepeatRelease(behavior: KeyBehavior): Boolean = behavior == KeyBehavior.CLICK
}
