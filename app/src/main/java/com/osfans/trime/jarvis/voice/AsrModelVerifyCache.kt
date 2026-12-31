/*
 * SPDX-FileCopyrightText: 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.jarvis.voice

/** Pure JVM TTL + file-signature cache for full-hash model verification results (avoids main-thread SHA-256 jank). */
class AsrModelVerifyCache(private val ttlMs: Long = DEFAULT_TTL_MS) {
    private data class Entry(val signature: Long, val verifiedAtMs: Long)

    private val lock = Any()
    private val entries = HashMap<String, Entry>()

    fun isVerifiedFresh(kindKey: String, currentSignature: Long, nowMs: Long): Boolean = synchronized(lock) {
        val e = entries[kindKey] ?: return false
        val age = nowMs - e.verifiedAtMs
        e.signature == currentSignature && age >= 0L && age <= ttlMs
    }

    fun markVerified(kindKey: String, signature: Long, nowMs: Long) {
        synchronized(lock) {
            entries[kindKey] = Entry(signature, nowMs)
        }
    }

    fun invalidate(kindKey: String) {
        synchronized(lock) {
            entries.remove(kindKey)
        }
    }

    companion object {
        const val DEFAULT_TTL_MS = 10L * 60L * 1_000L

        fun signatureOf(filesSizeAndMtime: List<Pair<Long, Long>>): Long {
            var h = 0x3C6EF372FE94F82BL
            for ((size, mtime) in filesSizeAndMtime) {
                h = (h xor (size * 31L + mtime)) * 0x100000001B3L
            }
            return h
        }
    }
}
