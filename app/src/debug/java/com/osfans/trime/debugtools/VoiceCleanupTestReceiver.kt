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

                    key == "__CLEAR_AI_HISTORY__" -> {
                        com.osfans.trime.ime.ai.session.AiHistoryRuntime.repository(context).clearAll()
                    }

                    key == "__CLEAR_VOCAB_BOOK__" -> {
                        com.osfans.trime.ime.ai.vocab.VocabBookRuntime.repository(context).clearAll()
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

            ACTION_DEBUG_387 -> {
                val cmd = intent.getStringExtra("cmd").orEmpty()
                when (cmd) {
                    "select_range" -> ScreenAssistTestActivity.selectRange(
                        intent.getStringExtra("which") ?: "normal",
                        intent.getIntExtra("start", 0),
                        intent.getIntExtra("end", 0),
                    )

                    "marker_text" -> ScreenAssistTestActivity.setMarkerText(intent.getStringExtra("text") ?: "NEBULA7391")

                    "set_web_url" -> android.os.Handler(android.os.Looper.getMainLooper()).post {
                        com.osfans.trime.screenassist.ScreenAssistAccessibilityService.instance?.debugSetWebUrl(intent.getStringExtra("text") ?: "")
                    }

                    "open_vocab_activity" -> {
                        context.startActivity(
                            android.content.Intent(context, com.osfans.trime.ui.vocab.VocabBookActivity::class.java)
                                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    }

                    "vocab_fill" -> android.os.Handler(android.os.Looper.getMainLooper()).post {
                        val act = com.osfans.trime.ui.vocab.VocabBookActivity.debugActive
                        act?.debugFillByDesc(
                            intent.getStringExtra("desc") ?: "",
                            intent.getStringExtra("value") ?: "",
                        )
                    }

                    "toolbar_translate" -> {
                        com.osfans.trime.ime.core.TrimeInputMethodService.debugActiveInstance?.get()?.openToolbarTranslateCard()
                    }

                    "toolbar_toggle_sa" -> {
                        com.osfans.trime.ime.core.TrimeInputMethodService.debugActiveInstance?.get()?.toggleScreenAssistFromToolbar()
                    }

                    "jarvis_voice_inject" -> android.os.Handler(android.os.Looper.getMainLooper()).post {
                        com.osfans.trime.screenassist.ScreenAssistAccessibilityService.instance?.debugInjectJarvisVoiceTranscript(intent.getStringExtra("text").orEmpty())
                    }

                    "jarvis_voice_hung_stop" -> android.os.Handler(android.os.Looper.getMainLooper()).post {
                        com.osfans.trime.screenassist.ScreenAssistAccessibilityService.instance?.debugSimulateHungVoiceFinalize()
                    }

                    "jarvis_voice_noisy" -> android.os.Handler(android.os.Looper.getMainLooper()).post {
                        com.osfans.trime.screenassist.ScreenAssistAccessibilityService.instance?.debugTriggerVoiceNoisy()
                    }

                    "jarvis_vision_synthetic" -> android.os.Handler(android.os.Looper.getMainLooper()).post {
                        com.osfans.trime.screenassist.ScreenAssistAccessibilityService.instance?.debugLoadJarvisSyntheticImage()
                    }

                    "set_prompt" -> android.os.Handler(android.os.Looper.getMainLooper()).post {
                        com.osfans.trime.screenassist.ScreenAssistAccessibilityService.instance?.debugSetPromptText(intent.getStringExtra("text") ?: "")
                    }

                    "set_history_search" -> android.os.Handler(android.os.Looper.getMainLooper()).post {
                        com.osfans.trime.screenassist.ScreenAssistAccessibilityService.instance?.debugSetHistorySearch(intent.getStringExtra("text") ?: "")
                    }

                    "card_start" -> {
                        com.osfans.trime.ime.core.TrimeInputMethodService.debugActiveInstance?.get()?.debugStartAiCard(intent.getStringExtra("option") ?: "ask")
                    }

                    "retention_probe" -> {
                        val f = java.io.File(context.filesDir, "retention_probe_387.json")
                        if (f.exists()) f.delete()
                        Thread {
                            val repo = com.osfans.trime.ime.ai.session.AiHistoryRuntime.repository(context)
                            val now = System.currentTimeMillis()
                            val ret = com.osfans.trime.ime.ai.session.AiHistoryPolicy.RETENTION_7D
                            val oldId = "probe-old-31d"
                            repo.upsert(
                                com.osfans.trime.ime.ai.session.AiChatSession(
                                    oldId,
                                    "screen_text",
                                    "probe-old",
                                    now - 31 * 86_400_000L,
                                    now - 31 * 86_400_000L,
                                    "kimi",
                                    "probe",
                                    emptyList(),
                                ),
                                nowMs = now - 31 * 86_400_000L,
                            )
                            val afterOld = repo.list(nowMs = now).map { it.sessionId }
                            val capProbe = com.osfans.trime.ime.ai.session.InMemoryAiHistoryRepository(maxSessions = 5)
                            for (i in 1..12) {
                                capProbe.upsert(
                                    com.osfans.trime.ime.ai.session.AiChatSession("c$i", "keyboard_ask", "c$i", now + i, now + i, "kimi", "m", emptyList()),
                                    nowMs = now,
                                )
                            }
                            val capIds = capProbe.list(nowMs = now).map { it.sessionId }
                            f.writeText(
                                org.json.JSONObject()
                                    .put("oldPresentAfter31d", oldId in afterOld)
                                    .put("capSize", capIds.size)
                                    .put("capIds", org.json.JSONArray(capIds))
                                    .put("retentionWindow7d", com.osfans.trime.ime.ai.session.AiHistoryPolicy.retentionWindowMs(ret))
                                    .put("retentionWindowDefault30", com.osfans.trime.ime.ai.session.AiHistoryPolicy.retentionWindowMs("30"))
                                    .put("atMs", now)
                                    .toString(),
                            )
                        }.start()
                    }
                }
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
        const val ACTION_DEBUG_387 = "com.osfans.trime.debugtools.DEBUG_AI387"
        const val DEBUG_STATE_FILE = "debug_385_state.json"
    }
}
