/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.data.voice

import android.content.Context
import java.io.File
import java.security.MessageDigest

enum class LocalModelKind(val wire: String, val label: String, val isStreaming: Boolean) {
    ZIPFORMER("zipformer", "流式中英 Zipformer int8（2023-02-20）", true),
    SENSE_VOICE_SMALL("sensevoice_small", "SenseVoiceSmall int8（多语带标点，松手出字）", false),
    PARAFORMER_ONLINE("paraformer_online", "流式双语 Paraformer int8（2023 官方在线包）", true),
    ;

    companion object {
        fun fromWire(raw: String?): LocalModelKind = entries.firstOrNull { it.wire == raw } ?: ZIPFORMER
    }
}

data class LocalModelBundleSpec(
    val kind: LocalModelKind,
    val modelId: String,
    val label: String,
    val licenseNote: String,
    val modelCardUrl: String,
    val files: List<AsrModelFileSpec>,
) {
    val totalBytes: Long get() = files.sumOf { it.sizeBytes }
    val totalMiB: Double get() = totalBytes / (1024.0 * 1024.0)
}

object AsrModelCatalog {
    fun bundle(kind: LocalModelKind): LocalModelBundleSpec = when (kind) {
        LocalModelKind.ZIPFORMER -> LocalModelBundleSpec(
            kind = kind,
            modelId = SherpaModelSpec.MODEL_ID,
            label = kind.label,
            licenseNote = SherpaModelSpec.LICENSE_NOTE,
            modelCardUrl = SherpaModelSpec.MODEL_CARD_URL,
            files = SherpaModelSpec.FILES,
        )

        LocalModelKind.SENSE_VOICE_SMALL -> LocalModelBundleSpec(
            kind = kind,
            modelId = "sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17",
            label = kind.label,
            licenseNote = "sherpa-onnx 运行库 Apache-2.0；SenseVoice 代码 MIT；模型权重 SenseVoiceSmall 采用 FunASR Model License v1.1（funasr-model-license-v1.1，含官方商用与量化分发澄清），按义务注明出处作者并保留 SenseVoiceSmall 名称",
            modelCardUrl = "https://huggingface.co/FunAudioLLM/SenseVoiceSmall",
            files = listOf(
                AsrModelFileSpec(
                    "model.int8.onnx",
                    239_233_841L,
                    "c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51",
                    "https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/2365baeacb507f821a0c8120fcee3d484dba7a07/model.int8.onnx",
                ),
                AsrModelFileSpec(
                    "tokens.txt",
                    315_894L,
                    "f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc",
                    "https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/2365baeacb507f821a0c8120fcee3d484dba7a07/tokens.txt",
                ),
            ),
        )

        LocalModelKind.PARAFORMER_ONLINE -> LocalModelBundleSpec(
            kind = kind,
            modelId = "sherpa-onnx-streaming-paraformer-bilingual-zh-en",
            label = kind.label,
            licenseNote = "sherpa-onnx 运行库 Apache-2.0；HF 模型卡 csukuangfj/sherpa-onnx-streaming-paraformer-bilingual-zh-en 标 apache-2.0（源 ModelScope paraformer-online 亦标 Apache-2.0）",
            modelCardUrl = "https://huggingface.co/csukuangfj/sherpa-onnx-streaming-paraformer-bilingual-zh-en",
            files = listOf(
                AsrModelFileSpec(
                    "encoder.int8.onnx",
                    165_462_184L,
                    "81a70226a8934e6ed92aa1d4fc486b428b5398e2f2619ed4897b7294cab90e9a",
                    "https://huggingface.co/csukuangfj/sherpa-onnx-streaming-paraformer-bilingual-zh-en/resolve/8e40c43232a1c5c66c82111efc5820d3accca11b/encoder.int8.onnx",
                ),
                AsrModelFileSpec(
                    "decoder.int8.onnx",
                    71_664_561L,
                    "f3cca9f77bb9d93c8fcbfb63ae617b6b1ee96818df3aa3b151c40658fe38594f",
                    "https://huggingface.co/csukuangfj/sherpa-onnx-streaming-paraformer-bilingual-zh-en/resolve/8e40c43232a1c5c66c82111efc5820d3accca11b/decoder.int8.onnx",
                ),
                AsrModelFileSpec(
                    "tokens.txt",
                    75_756L,
                    "59aba8873a2ed1e122c25fee421e25f283b63290efbde85c1f01a853d83cb6e6",
                    "https://huggingface.co/csukuangfj/sherpa-onnx-streaming-paraformer-bilingual-zh-en/resolve/8e40c43232a1c5c66c82111efc5820d3accca11b/tokens.txt",
                ),
            ),
        )
    }

    fun modelDir(context: Context, kind: LocalModelKind): File = File(File(context.applicationContext.filesDir, "asr-models"), bundle(kind).modelId)

    fun sha256Hex(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { inp ->
            val buf = ByteArray(1024 * 256)
            while (true) {
                val n = inp.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /** Pure file size + optional SHA-256 verification (JVM unit-testable). */
    fun inspectDir(
        dir: File,
        files: List<AsrModelFileSpec>,
        verifySha: Boolean,
        shaFn: (File) -> String = ::sha256Hex,
    ): AsrModelStatus {
        val missing = mutableListOf<String>()
        for (spec in files) {
            val f = File(dir, spec.fileName)
            if (!f.isFile) {
                missing.add(spec.fileName)
            } else if (f.length() != spec.sizeBytes) {
                return AsrModelStatus.Corrupt("${spec.fileName} 大小不符（${f.length()} != ${spec.sizeBytes}）")
            }
        }
        if (missing.isNotEmpty()) return AsrModelStatus.Missing(missing)
        if (verifySha) {
            for (spec in files) {
                val actual = shaFn(File(dir, spec.fileName))
                if (!actual.equals(spec.sha256, ignoreCase = true)) {
                    return AsrModelStatus.Corrupt("${spec.fileName} SHA-256 校验失败")
                }
            }
        }
        return AsrModelStatus.Ready
    }
}
