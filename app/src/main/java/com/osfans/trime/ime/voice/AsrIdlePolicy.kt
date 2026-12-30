/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.voice

/** Pure timing/trim policy for local ASR native model memory lifecycle. */
object AsrIdlePolicy {
    const val IDLE_RELEASE_TIMEOUT_MS = 120_000L

    // ComponentCallbacks2 values: RUNNING_MODERATE=5, RUNNING_LOW=10, RUNNING_CRITICAL=15, UI_HIDDEN=20, BACKGROUND=40, MODERATE=60, COMPLETE=80.
    private val RELEASE_TRIM_LEVELS = setOf(5, 10, 15, 20, 40, 60, 80)

    fun shouldUnloadOnTrimMemory(level: Int): Boolean = level in RELEASE_TRIM_LEVELS

    fun shouldUnloadWhenIdle(sessionActive: Boolean, idleElapsedMs: Long): Boolean = !sessionActive && idleElapsedMs >= IDLE_RELEASE_TIMEOUT_MS
}
