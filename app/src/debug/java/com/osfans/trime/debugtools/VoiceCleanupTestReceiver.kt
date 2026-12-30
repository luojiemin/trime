/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.debugtools

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.osfans.trime.ime.voice.SpaceHoldVoiceController

/** Debug-build-only hook to drive synthetic ASR final text through real AI cleanup without injecting audio. */
class VoiceCleanupTestReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val text = intent.getStringExtra("text").orEmpty()
        val ctrl = SpaceHoldVoiceController.debugActive
        val ok = ctrl != null && text.isNotBlank()
        if (ok && ctrl != null) {
            ctrl.testDriveSyntheticFinalForDebug(text)
        }
        context.getSharedPreferences("voice_cleanup_test", Context.MODE_PRIVATE)
            .edit()
            .putBoolean("accepted", ok)
            .putLong("at_ms", System.currentTimeMillis())
            .apply()
    }

    companion object {
        const val ACTION = "com.osfans.trime.debugtools.DRIVE_VOICE_CLEANUP"
    }
}
