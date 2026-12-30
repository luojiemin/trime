/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.data.voice

import android.content.Context
import android.os.Debug
import android.os.SystemClock
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.osfans.trime.ime.voice.LocalSherpaConfigFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import kotlin.math.round

object MultiModelBenchmarkRunner {
    fun benchDir(context: Context, benchSubdir: String = "asr_bench_multi"): File = File(context.applicationContext.filesDir, benchSubdir)

    private fun round4(v: Double): String = "%.4f".format(v)

    suspend fun run(
        context: Context,
        kind: LocalModelKind,
        benchSubdir: String = "asr_bench_multi",
        progress: suspend (Float, String) -> Unit = { _, _ -> },
    ): File = withContext(Dispatchers.Default) {
        val app = context.applicationContext
        val dir = benchDir(app, benchSubdir).apply { mkdirs() }
        val status = LocalModelBundleStore.inspect(app, kind, verifyHash = true)
        if (status !is AsrModelStatus.Ready) {
            throw IllegalStateException("模型未就绪：${LocalModelBundleStore.statusSummary(kind, status)}")
        }
        val casesFile = File(dir, "cases.txt")
        if (!casesFile.isFile) throw IllegalStateException("缺少 cases.txt: ${casesFile.absolutePath}")
        val cases = casesFile.readLines(Charsets.UTF_8)
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .map { line ->
                val idx = line.indexOf('|')
                require(idx > 0) { "cases.txt 行格式错误: $line" }
                line.substring(0, idx).trim() to line.substring(idx + 1).trim()
            }
        require(cases.isNotEmpty())

        val modelDir = LocalModelBundleStore.modelDir(app, kind)
        val pssBeforeLoad = Debug.getPss()
        val loadStart = System.currentTimeMillis()
        val online: OnlineRecognizer? = if (kind.isStreaming) OnlineRecognizer(null, LocalSherpaConfigFactory.onlineConfig(kind, modelDir)) else null
        val offline: OfflineRecognizer? = if (!kind.isStreaming) OfflineRecognizer(null, LocalSherpaConfigFactory.offlineConfig(kind, modelDir)) else null
        val loadMs = System.currentTimeMillis() - loadStart
        val pssAfterLoad = Debug.getPss()

        val items = mutableListOf<JsonObject>()
        var pssPeak = pssAfterLoad
        var sumCer = 0.0
        var sumWer = 0.0
        var sumMix = 0.0
        var sumRtf = 0.0
        var sumRel = 0.0
        var exactCount = 0
        val relList = mutableListOf<Double>()

        try {
            cases.forEachIndexed { i, (name, ref) ->
                val wavFile = File(dir, name)
                if (!wavFile.isFile) throw IllegalStateException("缺少 WAV: ${wavFile.name}")
                val w = VoiceBenchmarkMath.parseWavPcm16(wavFile.readBytes())
                val pcm = VoiceBenchmarkMath.resampleLinear(w.samples, w.sampleRate, 16000)
                val audioSec = pcm.size.toDouble() / 16000.0

                val caseStart = SystemClock.elapsedRealtime()
                var hyp = ""
                var releaseMs = 0L
                if (kind.isStreaming && online != null) {
                    val stream = online.createStream("")
                    val tail = minOf(pcm.size / 4, 4800)
                    val holdEnd = (pcm.size - tail).coerceAtLeast(0)
                    var pos = 0
                    while (pos < holdEnd) {
                        val end = minOf(holdEnd, pos + 1600)
                        stream.acceptWaveform(pcm.copyOfRange(pos, end), 16000)
                        while (online.isReady(stream)) online.decode(stream)
                        pos = end
                    }
                    val relStart = SystemClock.elapsedRealtime()
                    while (pos < pcm.size) {
                        val end = minOf(pcm.size, pos + 1600)
                        stream.acceptWaveform(pcm.copyOfRange(pos, end), 16000)
                        while (online.isReady(stream)) online.decode(stream)
                        pos = end
                    }
                    stream.inputFinished()
                    while (online.isReady(stream)) online.decode(stream)
                    hyp = online.getResult(stream).text.trim()
                    val now = SystemClock.elapsedRealtime()
                    releaseMs = now - relStart
                    runCatching { stream.release() }
                    val totalMs = now - caseStart
                    val rtf = if (audioSec > 0) totalMs / (audioSec * 1000.0) else 0.0
                    recordCase(name, ref, hyp, audioSec, totalMs, rtf, releaseMs, items)
                } else if (offline != null) {
                    val stream = offline.createStream()
                    stream.acceptWaveform(pcm, 16000)
                    val relStart = SystemClock.elapsedRealtime()
                    offline.decode(stream)
                    hyp = offline.getResult(stream).text.trim()
                    val now = SystemClock.elapsedRealtime()
                    releaseMs = now - relStart
                    runCatching { stream.release() }
                    val rtf = if (audioSec > 0) releaseMs / (audioSec * 1000.0) else 0.0
                    recordCase(name, ref, hyp, audioSec, releaseMs, rtf, releaseMs, items)
                }

                val lastItem = items.last()
                val cer = lastItem["cer"]!!.toString().trim('"').toDouble()
                val wer = lastItem["wer"]!!.toString().trim('"').toDouble()
                val mix = lastItem["mixed_token_error_rate"]!!.toString().trim('"').toDouble()
                val rtfVal = lastItem["rtf"]!!.toString().trim('"').toDouble()
                sumCer += cer
                sumWer += wer
                sumMix += mix
                sumRtf += rtfVal
                sumRel += releaseMs
                relList.add(releaseMs.toDouble())
                if (lastItem["exact_match_after_norm"] == JsonPrimitive(true)) exactCount++
                val pNow = Debug.getPss()
                if (pNow > pssPeak) pssPeak = pNow
                progress((i + 1).toFloat() / cases.size, "${kind.wire} 完成 ${i + 1}/${cases.size} RTF=$rtfVal")
            }
        } finally {
            runCatching { online?.release() }
            runCatching { offline?.release() }
        }

        val pssAfterRelease = Debug.getPss()
        val n = cases.size
        val p50 = relList.sorted().getOrElse(n / 2) { 0.0 }

        val report = JsonObject(
            mapOf(
                "kind" to JsonPrimitive(kind.wire),
                "model_id" to JsonPrimitive(AsrModelCatalog.bundle(kind).modelId),
                "label" to JsonPrimitive(kind.label),
                "streaming" to JsonPrimitive(kind.isStreaming),
                "license" to JsonPrimitive(AsrModelCatalog.bundle(kind).licenseNote),
                "benchmark_definition" to JsonPrimitive("同一台设备同一批16kHz单声道WAV；流式模型前段边喂边解，release_to_result_ms为尾部约0.3s喂入+flush+drain耗时，total_ms为整段wall耗时并据此算rtf；非流式SenseVoiceSmall收音期不解码，release_to_result_ms为整段acceptWaveform后decode+getResult耗时，rtf=release_ms/(audio_sec*1000)。仅样例结果不代表普遍准确率。"),
                "model_load_ms" to JsonPrimitive(loadMs),
                "pss_before_load_kb" to JsonPrimitive(pssBeforeLoad),
                "pss_after_load_kb" to JsonPrimitive(pssAfterLoad),
                "pss_delta_after_load_kb" to JsonPrimitive(pssAfterLoad - pssBeforeLoad),
                "pss_peak_kb" to JsonPrimitive(pssPeak),
                "pss_after_release_kb" to JsonPrimitive(pssAfterRelease),
                "case_count" to JsonPrimitive(n),
                "exact_matches_after_norm" to JsonPrimitive(exactCount),
                "mean_cer" to JsonPrimitive(round4(sumCer / n)),
                "mean_wer" to JsonPrimitive(round4(sumWer / n)),
                "mean_mixed_token_error_rate" to JsonPrimitive(round4(sumMix / n)),
                "mean_rtf" to JsonPrimitive(round4(sumRtf / n)),
                "release_to_result_mean_ms" to JsonPrimitive(round(sumRel / n)),
                "release_to_result_p50_ms" to JsonPrimitive(round(p50)),
                "cases" to JsonArray(items),
            ),
        )
        val out = File(dir, "report_${kind.wire}.json")
        out.writeText(report.toString(), Charsets.UTF_8)
        out
    }

    private fun recordCase(
        name: String,
        ref: String,
        hyp: String,
        audioSec: Double,
        totalMs: Long,
        rtf: Double,
        releaseMs: Long,
        items: MutableList<JsonObject>,
    ) {
        val cer = VoiceBenchmarkMath.cer(ref, hyp)
        val wer = VoiceBenchmarkMath.wer(ref, hyp)
        val mix = VoiceBenchmarkMath.mixedTokenErrorRate(ref, hyp)
        items.add(
            JsonObject(
                mapOf(
                    "file" to JsonPrimitive(name),
                    "reference" to JsonPrimitive(ref),
                    "hypothesis" to JsonPrimitive(hyp),
                    "cer" to JsonPrimitive(round4(cer)),
                    "wer" to JsonPrimitive(round4(wer)),
                    "mixed_token_error_rate" to JsonPrimitive(round4(mix)),
                    "exact_match_after_norm" to JsonPrimitive(
                        VoiceBenchmarkMath.normalizeForCjk(ref).joinToString("").equals(VoiceBenchmarkMath.normalizeForCjk(hyp).joinToString(""), ignoreCase = true),
                    ),
                    "audio_sec" to JsonPrimitive(round4(audioSec)),
                    "total_ms" to JsonPrimitive(totalMs),
                    "rtf" to JsonPrimitive(round4(rtf)),
                    "release_to_result_ms" to JsonPrimitive(releaseMs),
                    "pss_now_kb" to JsonPrimitive(Debug.getPss()),
                ),
            ),
        )
    }
}
