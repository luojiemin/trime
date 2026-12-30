/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.data.voice

import android.content.Context
import android.os.Debug
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File

object SherpaFileBenchmark {
    fun benchDir(context: Context): File = File(context.filesDir, "asr_bench")

    suspend fun run(context: Context, progress: suspend (Float, String) -> Unit): String = withContext(Dispatchers.Default) {
        val app = context.applicationContext
        val dir = benchDir(app).apply { mkdirs() }
        when (val status = LocalAsrModelStore.inspect(app, verifyHash = true)) {
            is AsrModelStatus.Ready -> Unit
            else -> throw IllegalStateException("本地模型未就绪：${LocalAsrModelStore.statusSummary(status)}")
        }
        val casesFile = File(dir, "cases.txt")
        if (!casesFile.isFile) throw IllegalStateException("未找到测试清单：${casesFile.absolutePath}（格式：文件名.wav|参考文本）")
        val cases = casesFile.readLines(Charsets.UTF_8)
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .map {
                val idx = it.indexOf('|')
                require(idx > 0) { "cases.txt 行格式错误：$it" }
                it.substring(0, idx).trim() to it.substring(idx + 1).trim()
            }
        require(cases.isNotEmpty()) { "cases.txt 为空" }

        val modelDir = LocalAsrModelStore.modelDir(app)
        val loadStart = System.currentTimeMillis()
        val cfg = OnlineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
            modelConfig = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(
                    encoder = File(modelDir, SherpaModelSpec.ENCODER_NAME).absolutePath,
                    decoder = File(modelDir, SherpaModelSpec.DECODER_NAME).absolutePath,
                    joiner = File(modelDir, SherpaModelSpec.JOINER_NAME).absolutePath,
                ),
                tokens = File(modelDir, SherpaModelSpec.TOKENS_NAME).absolutePath,
                numThreads = 2,
                debug = false,
                provider = "cpu",
            ),
            enableEndpoint = false,
            decodingMethod = "greedy_search",
        )
        val pssBeforeLoadKb = Debug.getPss()
        val recognizer = OnlineRecognizer(null, cfg)
        val loadMs = System.currentTimeMillis() - loadStart
        val pssAfterLoadKb = Debug.getPss()

        val items = mutableListOf<JsonObject>()
        var pssMaxKb = pssAfterLoadKb
        var sumCER = 0.0
        var sumWER = 0.0
        var sumMixErr = 0.0
        var sumRtf = 0.0
        var exactMatches = 0
        try {
            cases.forEachIndexed { i, (name, ref) ->
                val wavFile = File(dir, name)
                if (!wavFile.isFile) throw IllegalStateException("缺少测试音频：${wavFile.name}")
                val wav = VoiceBenchmarkMath.parseWavPcm16(wavFile.readBytes())
                val pcm16k = VoiceBenchmarkMath.resampleLinear(wav.samples, wav.sampleRate, 16000)
                val audioSec = pcm16k.size.toDouble() / 16000.0
                val stream = recognizer.createStream("")
                val t0 = System.currentTimeMillis()
                var firstPartialMs: Long? = null
                val chunk = 1600
                var pos = 0
                while (pos < pcm16k.size) {
                    val end = minOf(pcm16k.size, pos + chunk)
                    stream.acceptWaveform(pcm16k.copyOfRange(pos, end), 16000)
                    pos = end
                    while (recognizer.isReady(stream)) recognizer.decode(stream)
                    if (firstPartialMs == null && recognizer.getResult(stream).text.isNotBlank()) {
                        firstPartialMs = System.currentTimeMillis() - t0
                        val pssNow = Debug.getPss()
                        if (pssNow > pssMaxKb) pssMaxKb = pssNow
                    }
                }
                stream.inputFinished()
                val drainStart = System.currentTimeMillis()
                while (recognizer.isReady(stream)) recognizer.decode(stream)
                val hyp = recognizer.getResult(stream).text.trim()
                val pssEndCase = Debug.getPss()
                if (pssEndCase > pssMaxKb) pssMaxKb = pssEndCase
                stream.release()
                val inferMs = (System.currentTimeMillis() - t0).toDouble()
                val finalWaitMs = System.currentTimeMillis() - drainStart

                val cer = VoiceBenchmarkMath.cer(ref, hyp)
                val wer = VoiceBenchmarkMath.wer(ref, hyp)
                val mixErr = VoiceBenchmarkMath.mixedTokenErrorRate(ref, hyp)
                val rtf = if (audioSec > 0) inferMs / (audioSec * 1000.0) else 0.0
                val normRef = VoiceBenchmarkMath.normalizeForCjk(ref).joinToString("")
                val normHyp = VoiceBenchmarkMath.normalizeForCjk(hyp).joinToString("")
                val exact = normRef.equals(normHyp, ignoreCase = true)
                if (exact) exactMatches++
                sumCER += cer
                sumWER += wer
                sumMixErr += mixErr
                sumRtf += rtf
                progress((i + 1).toFloat() / cases.size, "已完成 ${i + 1}/${cases.size}：RTF=${"%.3f".format(rtf)}")

                items.add(
                    JsonObject(
                        mapOf(
                            "file" to JsonPrimitive(name),
                            "reference" to JsonPrimitive(ref),
                            "hypothesis" to JsonPrimitive(hyp),
                            "cer" to JsonPrimitive("%.4f".format(cer)),
                            "wer" to JsonPrimitive("%.4f".format(wer)),
                            "mixed_token_error_rate" to JsonPrimitive("%.4f".format(mixErr)),
                            "exact_match_after_norm" to JsonPrimitive(exact),
                            "audio_sec" to JsonPrimitive("%.3f".format(audioSec)),
                            "infer_ms" to JsonPrimitive(inferMs.toInt()),
                            "final_drain_ms" to JsonPrimitive(finalWaitMs),
                            "first_partial_ms" to JsonPrimitive(firstPartialMs ?: -1L),
                            "rtf" to JsonPrimitive("%.4f".format(rtf)),
                            "pss_now_kb" to JsonPrimitive(Debug.getPss()),
                        ),
                    ),
                )
            }
        } finally {
            runCatching { recognizer.release() }
        }
        val pssEndKb = Debug.getPss()
        val n = cases.size
        val report = JsonObject(
            mapOf(
                "model_id" to JsonPrimitive(SherpaModelSpec.MODEL_ID),
                "license" to JsonPrimitive(SherpaModelSpec.LICENSE_NOTE),
                "encoder_decoder_joiner" to JsonPrimitive("int8 encoder + fp32 decoder + int8 joiner"),
                "model_load_ms" to JsonPrimitive(loadMs),
                "pss_before_load_kb" to JsonPrimitive(pssBeforeLoadKb),
                "pss_after_load_kb" to JsonPrimitive(pssAfterLoadKb),
                "pss_peak_during_decode_kb" to JsonPrimitive(pssMaxKb),
                "pss_after_release_kb" to JsonPrimitive(pssEndKb),
                "case_count" to JsonPrimitive(n),
                "exact_matches_after_norm" to JsonPrimitive(exactMatches),
                "mean_cer" to JsonPrimitive("%.4f".format(sumCER / n)),
                "mean_wer" to JsonPrimitive("%.4f".format(sumWER / n)),
                "mean_mixed_token_error_rate" to JsonPrimitive("%.4f".format(sumMixErr / n)),
                "mean_rtf" to JsonPrimitive("%.4f".format(sumRtf / n)),
                "cases" to JsonArray(items),
            ),
        )
        val out = File(dir, "asr_bench_report.json")
        out.writeText(report.toString(), Charsets.UTF_8)
        "完成 $n 条：精确匹配 $exactMatches/$n，平均 CER=${"%.2f".format(sumCER / n * 100)}%，WER=${"%.2f".format(sumWER / n * 100)}%，平均 RTF=${"%.3f".format(sumRtf / n)}，报告 ${out.name}"
    }
}
