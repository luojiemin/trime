/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.ai.session

import android.content.Context
import com.osfans.trime.data.prefs.AppPrefs
import java.io.File
import java.util.UUID

object AiHistoryRuntime {
    @Volatile
    private var sharedRepo: AiHistoryRepository? = null

    fun repository(context: Context): AiHistoryRepository {
        val existing = sharedRepo
        if (existing != null) return existing
        return synchronized(this) {
            sharedRepo ?: FileAiHistoryRepository(
                dir = File(context.applicationContext.filesDir, "ai_history"),
                retentionSetting = { AppPrefs.defaultInstance().kimi.historyRetention.getValue() },
            ).also { sharedRepo = it }
        }
    }

    fun newSessionId(): String = UUID.randomUUID().toString()

    fun debugMaxTokensOverride(context: Context): Int? {
        val appInfo = context.applicationInfo ?: return null
        if (appInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE == 0) return null
        val prefs = context.getSharedPreferences(context.packageName + "_preferences", Context.MODE_PRIVATE)
        val v = prefs.getInt("debug_ai_max_tokens_override", -1)
        return if (v > 0) v else null
    }
}
