/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.debugtools

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.preference.PreferenceManager
import com.osfans.trime.ime.voice.SpaceHoldVoiceController

/** Debug-build-only hooks for synthetic voice cleanup drive and reversible test SharedPreferences edits. */
class VoiceCleanupTestReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_DRIVE -> {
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

            ACTION_SET_PREF -> {
                val key = intent.getStringExtra("key").orEmpty()
                val value = intent.getStringExtra("value") ?: "__REMOVE__"
                val type = intent.getStringExtra("type") ?: "string"
                val editor = PreferenceManager.getDefaultSharedPreferences(context).edit()
                when {
                    key == "__CLEAR_KEYLOG__" -> ScreenAssistTestActivity.clearKeyLog()

                    key == "__IMPORT_KIMI_KEY_FILE__" -> {
                        val f = java.io.File(context.filesDir, ".k_test_tmp")
                        val k = if (f.isFile) f.readText().trim() else ""
                        if (k.isNotEmpty()) {
                            com.osfans.trime.ime.ai.provider.ProviderKeyStore(context, com.osfans.trime.ime.ai.provider.AiProviderId.KIMI).save(k)
                        }
                        f.delete()
                    }

                    key == "__CLEAR_KIMI_KEY__" -> {
                        com.osfans.trime.ime.ai.provider.ProviderKeyStore(context, com.osfans.trime.ime.ai.provider.AiProviderId.KIMI).clear()
                    }

                    key.isBlank() -> Unit

                    value == "__REMOVE__" -> editor.remove(key)

                    type == "bool" -> editor.putBoolean(key, value.toBooleanStrictOrNull() ?: false)

                    type == "int" -> editor.putInt(key, value.toIntOrNull() ?: 0)

                    else -> editor.putString(key, value)
                }
                editor.apply()
            }

            ACTION_SET_FIELD -> {
                ScreenAssistTestActivity.setFieldText(
                    intent.getStringExtra("which") ?: "normal",
                    intent.getStringExtra("text") ?: "",
                )
            }

            ACTION_DEBUG_STATE -> {
                val saObj = runCatching {
                    com.osfans.trime.screenassist.ScreenAssistAccessibilityService.instance?.debugStateJson()?.let { org.json.JSONObject(it) }
                }.getOrNull()
                val imeObj = runCatching {
                    com.osfans.trime.ime.core.TrimeInputMethodService.debugActiveInstance?.get()?.debugFloatingStateJson()?.let { org.json.JSONObject(it) }
                }.getOrNull()
                val bridge = org.json.JSONObject()
                    .put("keyboardVisible", com.osfans.trime.ime.floating.FloatingImeState.keyboardVisible)
                    .put("keyboardFloating", com.osfans.trime.ime.floating.FloatingImeState.keyboardFloating)
                    .put("panelOpen", com.osfans.trime.ime.floating.FloatingImeState.screenAssistPanelOpen)
                    .put("editing", com.osfans.trime.ime.floating.FloatingImeState.screenAssistEditing)
                    .put("immersiveHint", com.osfans.trime.ime.floating.FloatingImeState.hostImmersiveHint?.let { it } ?: org.json.JSONObject.NULL)
                val root = org.json.JSONObject()
                    .put("atMs", System.currentTimeMillis())
                    .put("sa", saObj ?: org.json.JSONObject.NULL)
                    .put("ime", imeObj ?: org.json.JSONObject.NULL)
                    .put("bridge", bridge)
                java.io.File(context.filesDir, DEBUG_STATE_FILE).writeText(root.toString(), Charsets.UTF_8)
            }
        }
    }

    companion object {
        const val ACTION_DRIVE = "com.osfans.trime.debugtools.DRIVE_VOICE_CLEANUP"
        const val ACTION_SET_PREF = "com.osfans.trime.debugtools.SET_TEST_PREF"
        const val ACTION_SET_FIELD = "com.osfans.trime.debugtools.SET_TEST_FIELD"
        const val ACTION_DEBUG_STATE = "com.osfans.trime.debugtools.DEBUG_STATE_385"
        const val DEBUG_STATE_FILE = "debug_385_state.json"
    }
}
