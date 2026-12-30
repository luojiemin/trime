/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.data.voice

import java.nio.ByteBuffer
import java.nio.ByteOrder

object VoiceBenchmarkMath {
    const val TARGET_SAMPLE_RATE = 16000

    data class WavData(val sampleRate: Int, val samples: FloatArray)

    /** Reads RIFF WAVE PCM16 (mono or multi-channel averaged down to mono). */
    fun parseWavPcm16(bytes: ByteArray): WavData {
        require(bytes.size >= 44) { "WAV 文件过小（<44 字节）" }
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        require(String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF" && String(bytes, 8, 4, Charsets.US_ASCII) == "WAVE") {
            "不是标准 RIFF/WAVE 文件"
        }
        var pos = 12
        var channels = 1
        var sampleRate = TARGET_SAMPLE_RATE
        var audioFormat = 0
        var bitsPerSample = 0
        var dataPos = -1
        var dataLen = 0
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4, Charsets.US_ASCII)
            val size = buf.getInt(pos + 4)
            if (size < 0) throw IllegalArgumentException("WAV chunk 长度非法")
            val bodyStart = pos + 8
            when (id) {
                "fmt " -> {
                    require(size >= 16 && bodyStart + 16 <= bytes.size) { "fmt 块不完整" }
                    audioFormat = buf.getShort(bodyStart).toInt() and 0xFFFF
                    channels = buf.getShort(bodyStart + 2).toInt() and 0xFFFF
                    sampleRate = buf.getInt(bodyStart + 4)
                    bitsPerSample = buf.getShort(bodyStart + 14).toInt() and 0xFFFF
                }

                "data" -> {
                    dataPos = bodyStart
                    dataLen = minOf(size, bytes.size - bodyStart)
                }
            }
            pos = bodyStart + size + (size and 1)
        }
        require(audioFormat == 1 && bitsPerSample == 16) { "仅支持 16-bit PCM WAV（当前 format=$audioFormat bits=$bitsPerSample）" }
        require(channels >= 1 && dataPos >= 0 && dataLen >= 2) { "缺少有效 data 音频块" }
        val frameCount = dataLen / (2 * channels)
        val mono = FloatArray(frameCount)
        for (f in 0 until frameCount) {
            var sum = 0L
            for (c in 0 until channels) {
                val off = dataPos + (f * channels + c) * 2
                sum += (bytes[off].toInt() and 0xFF) or (bytes[off + 1].toInt() shl 8)
            }
            val avg = (sum / channels).toShort()
            mono[f] = avg / 32768.0f
        }
        return WavData(sampleRate, mono)
    }

    fun resampleLinear(samples: FloatArray, inputRate: Int, outputRate: Int = TARGET_SAMPLE_RATE): FloatArray {
        if (inputRate == outputRate || samples.isEmpty()) return samples
        require(inputRate > 0 && outputRate > 0)
        val outLen = maxOf(1, (samples.size.toLong() * outputRate / inputRate).toInt())
        val ratio = inputRate.toDouble() / outputRate
        val out = FloatArray(outLen)
        for (i in 0 until outLen) {
            val pos = i * ratio
            val i0 = pos.toInt().coerceIn(0, samples.lastIndex)
            val i1 = minOf(samples.lastIndex, i0 + 1)
            val frac = (pos - i0).toFloat()
            out[i] = samples[i0] * (1f - frac) + samples[i1] * frac
        }
        return out
    }

    fun normalizeForCjk(text: String, stripPunctuation: Boolean = true): List<String> {
        val cleaned = buildString {
            for (ch in text) {
                when {
                    ch.isWhitespace() -> Unit
                    stripPunctuation && isPunctuation(ch) -> Unit
                    else -> append(ch.lowercaseChar())
                }
            }
        }
        return cleaned.map { it.toString() }
    }

    fun normalizeWords(text: String): List<String> = text.lowercase()
        .replace(Regex("[^\\p{L}\\p{N}'\\s]"), " ")
        .split(Regex("\\s+"))
        .filter { it.isNotBlank() }

    private fun isPunctuation(ch: Char): Boolean = ch.category in setOf(
        CharCategory.CONNECTOR_PUNCTUATION,
        CharCategory.DASH_PUNCTUATION,
        CharCategory.START_PUNCTUATION,
        CharCategory.END_PUNCTUATION,
        CharCategory.INITIAL_QUOTE_PUNCTUATION,
        CharCategory.FINAL_QUOTE_PUNCTUATION,
        CharCategory.OTHER_PUNCTUATION,
        CharCategory.CURRENCY_SYMBOL,
        CharCategory.MATH_SYMBOL,
        CharCategory.MODIFIER_SYMBOL,
        CharCategory.OTHER_SYMBOL,
    )

    fun levenshtein(a: List<String>, b: List<String>): Int {
        if (a.isEmpty()) return b.size
        if (b.isEmpty()) return a.size
        var prev = IntArray(b.size + 1) { it }
        var curr = IntArray(b.size + 1)
        for (i in 1..a.size) {
            curr[0] = i
            for (j in 1..b.size) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                curr[j] = minOf(prev[j] + 1, curr[j - 1] + 1, prev[j - 1] + cost)
            }
            val tmp = prev
            prev = curr
            curr = tmp
        }
        return prev[b.size]
    }

    /** CER on non-space characters with punctuation stripped by default. */
    fun cer(reference: String, hypothesis: String): Double {
        val r = normalizeForCjk(reference)
        val h = normalizeForCjk(hypothesis)
        if (r.isEmpty()) return if (h.isEmpty()) 0.0 else 1.0
        return levenshtein(r, h).toDouble() / r.size
    }

    /** Word error rate on whitespace-separated lowercased word tokens. */
    fun wer(reference: String, hypothesis: String): Double {
        val r = normalizeWords(reference)
        val h = normalizeWords(hypothesis)
        if (r.isEmpty()) return if (h.isEmpty()) 0.0 else 1.0
        return levenshtein(r, h).toDouble() / r.size
    }

    /** Mixed CJK-char + English-word token error rate (each CJK char = 1 token, each Latin run = 1 token). */
    fun mixedTokenErrorRate(reference: String, hypothesis: String): Double {
        fun toks(s: String): List<String> {
            val out = mutableListOf<String>()
            val latin = StringBuilder()
            fun flush() {
                if (latin.isNotEmpty()) {
                    out.add(latin.toString().lowercase())
                    latin.clear()
                }
            }
            for (ch in s) {
                if (ch.isLetterOrDigit() && ch.code < 128) {
                    latin.append(ch)
                } else {
                    flush()
                    if (!ch.isWhitespace() && !isPunctuation(ch)) out.add(ch.lowercaseChar().toString())
                }
            }
            flush()
            return out
        }
        val r = toks(reference)
        val h = toks(hypothesis)
        if (r.isEmpty()) return if (h.isEmpty()) 0.0 else 1.0
        return levenshtein(r, h).toDouble() / r.size
    }
}
