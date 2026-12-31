/*
 * SPDX-FileCopyrightText: 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.jarvis.voice

/** Generic typed engine holder: reuses same-kind instance across sessions and releases only on kind switch or explicit release. */
class ReusableEngineSlot<K, E> {
    private var kind: K? = null
    private var instance: E? = null

    val current: E?
        get() = synchronized(this) { instance }

    fun hasCurrentFor(expectedKind: K): Boolean = synchronized(this) {
        instance != null && kind == expectedKind
    }

    fun obtain(
        wantedKind: K,
        resetForReuse: (E) -> Unit,
        releaseOld: (E) -> Unit,
        create: (K) -> E,
    ): E = synchronized(this) {
        val existing = instance
        if (existing != null && kind == wantedKind) {
            resetForReuse(existing)
            return@synchronized existing
        }
        if (existing != null) releaseOld(existing)
        val created = create(wantedKind)
        kind = wantedKind
        instance = created
        created
    }

    fun release(releaseAction: (E) -> Unit) {
        synchronized(this) {
            instance?.let { releaseAction(it) }
            instance = null
            kind = null
        }
    }
}
