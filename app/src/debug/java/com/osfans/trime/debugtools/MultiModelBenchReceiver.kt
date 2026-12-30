/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.debugtools

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.osfans.trime.data.voice.LocalModelKind
import com.osfans.trime.data.voice.MultiModelBenchmarkRunner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File

/** Debug-only background runner for per-model local ASR benchmark; writes status.json for adb polling. */
class MultiModelBenchReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val app = context.applicationContext
        val modelsRaw = intent.getStringExtra("models") ?: "zipformer,sensevoice_small,paraformer_online"
        val subdir = intent.getStringExtra("subdir") ?: "asr_bench_multi"
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                writeStatus(app, subdir, "running", "", 0)
                val kinds = modelsRaw.split(",").map { LocalModelKind.fromWire(it.trim()) }.distinct()
                for ((idx, k) in kinds.withIndex()) {
                    writeStatus(app, subdir, "running", k.wire, idx)
                    MultiModelBenchmarkRunner.run(app, k, subdir) { _, _ -> }
                    writeStatus(app, subdir, "model_done", k.wire, idx + 1)
                }
                writeStatus(app, subdir, "done", "", kinds.size)
            } catch (t: Throwable) {
                writeStatus(app, subdir, "error", "", 0, "${t.javaClass.simpleName}: ${t.message}")
            } finally {
                pending.finish()
            }
        }
    }

    private fun writeStatus(context: Context, subdir: String, state: String, model: String, doneCount: Int, error: String = "") {
        val dir = MultiModelBenchmarkRunner.benchDir(context, subdir).apply { mkdirs() }
        val obj = JSONObject()
            .put("state", state)
            .put("model", model)
            .put("done_count", doneCount)
            .put("error", error)
            .put("updated_at_ms", System.currentTimeMillis())
        File(dir, "status.json").writeText(obj.toString(), Charsets.UTF_8)
    }

    companion object {
        const val ACTION = "com.osfans.trime.debugtools.RUN_ASR_BENCH"
    }
}
