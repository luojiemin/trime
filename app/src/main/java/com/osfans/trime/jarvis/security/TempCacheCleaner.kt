/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.jarvis.security

import java.io.File

/** Pure file cleanup for private cache subdirectories (camera/PDF/jarvis_tmp orphans). Never escapes target dir. */
object TempCacheCleaner {
    const val ORPHAN_MAX_AGE_MS = 10 * 60 * 1_000L

    fun cleanOlderThan(dir: File, maxAgeMs: Long = ORPHAN_MAX_AGE_MS, nowMs: Long = System.currentTimeMillis()): Int {
        if (!dir.isDirectory) return 0
        val baseCanon = runCatching { dir.canonicalFile }.getOrNull() ?: return 0
        var removed = 0
        for (f in dir.listFiles().orEmpty()) {
            val canon = runCatching { f.canonicalFile }.getOrNull() ?: continue
            if (canon.parentFile != baseCanon) continue
            if (f.isFile && nowMs - f.lastModified() >= maxAgeMs) {
                if (runCatching { f.delete() }.getOrDefault(false)) removed++
            }
        }
        return removed
    }

    fun cleanJarvisTempDirs(cacheDir: File, nowMs: Long = System.currentTimeMillis()): Int {
        var count = 0
        for (sub in listOf("jarvis_tmp", "jarvis_camera_tmp", "jarvis_pdf_tmp")) {
            count += cleanOlderThan(File(cacheDir, sub), ORPHAN_MAX_AGE_MS, nowMs)
        }
        return count
    }
}
