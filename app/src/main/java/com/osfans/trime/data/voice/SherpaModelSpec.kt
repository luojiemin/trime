/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.data.voice

data class AsrModelFileSpec(
    val fileName: String,
    val sizeBytes: Long,
    val sha256: String,
    val downloadUrl: String,
)

object SherpaModelSpec {
    const val MODEL_ID = "sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20"
    const val MODEL_LABEL = "流式中英 Zipformer int8（2023-02-20）"
    const val LICENSE_NOTE = "sherpa-onnx 运行库 Apache-2.0；模型卡 csukuangfj/sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20 标 apache-2.0（上游说明训练语料为社区内部数据集）"
    const val MODEL_CARD_URL = "https://huggingface.co/csukuangfj/sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20"
    const val OFFICIAL_TARBALL_URL = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20.tar.bz2"
    private const val HF_BASE = "https://huggingface.co/csukuangfj/sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20/resolve/main"

    const val ENCODER_NAME = "encoder-epoch-99-avg-1.int8.onnx"
    const val DECODER_NAME = "decoder-epoch-99-avg-1.onnx"
    const val JOINER_NAME = "joiner-epoch-99-avg-1.int8.onnx"
    const val TOKENS_NAME = "tokens.txt"

    val FILES: List<AsrModelFileSpec> = listOf(
        AsrModelFileSpec(
            ENCODER_NAME,
            181_895_032L,
            "8fa764187a261844f859d7143ebaa563af5d10adfece4c18a8f414c88cba2a9b",
            "$HF_BASE/$ENCODER_NAME",
        ),
        AsrModelFileSpec(
            DECODER_NAME,
            13_876_452L,
            "2e3b5ec371f8899ee6acd829fd753ba45772df57a91bdf37cde3136354e7db7d",
            "$HF_BASE/$DECODER_NAME",
        ),
        AsrModelFileSpec(
            JOINER_NAME,
            3_228_404L,
            "1ed689c5ed19dbaa725d9d191bb4822b5f4855a39e1ffd28cbc1f340d25b2ee0",
            "$HF_BASE/$JOINER_NAME",
        ),
        AsrModelFileSpec(
            TOKENS_NAME,
            56_317L,
            "a8e0e4ec53810e433789b54a5c0134a7eaa2ffca595a6334d54c00da858841d3",
            "$HF_BASE/$TOKENS_NAME",
        ),
    )

    val TOTAL_BYTES: Long = FILES.sumOf { it.sizeBytes }

    fun isSafeModelFileName(name: String): Boolean = FILES.any { it.fileName == name }
}

sealed class AsrModelStatus {
    data object Ready : AsrModelStatus()

    data class Missing(val missingNames: List<String>) : AsrModelStatus()

    data class Corrupt(val reason: String) : AsrModelStatus()
}
