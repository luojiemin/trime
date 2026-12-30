/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.ai.vocab

import android.content.Context
import java.io.File

object VocabBookRuntime {
    @Volatile
    private var sharedRepo: VocabBookRepository? = null

    fun repository(context: Context): VocabBookRepository {
        val existing = sharedRepo
        if (existing != null) return existing
        return synchronized(this) {
            sharedRepo ?: FileVocabBookRepository(
                dir = File(context.applicationContext.filesDir, DIR_NAME),
            ).also { sharedRepo = it }
        }
    }

    fun vocabDir(context: Context): File = File(context.applicationContext.filesDir, DIR_NAME)

    const val DIR_NAME = "vocab_book"
}
