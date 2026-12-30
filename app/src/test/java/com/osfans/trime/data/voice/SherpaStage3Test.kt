/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.data.voice

import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.doubles.shouldBeGreaterThan
import io.kotest.matchers.doubles.shouldBeLessThan
import io.kotest.matchers.shouldBe
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class SherpaStage3Test :
    BehaviorSpec({
        fun makeWav(sampleRate: Int, pcm: ShortArray, channels: Int = 1): ByteArray {
            val dataLen = pcm.size * 2
            val out = ByteArrayOutputStream()
            fun writeAscii(s: String) = out.write(s.toByteArray(Charsets.US_ASCII))
            fun writeIntLE(v: Int) = out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array())
            fun writeShortLE(v: Short) = out.write(ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(v).array())
            writeAscii("RIFF")
            writeIntLE(36 + dataLen)
            writeAscii("WAVEfmt ")
            writeIntLE(16)
            writeShortLE(1)
            writeShortLE(channels.toShort())
            writeIntLE(sampleRate)
            writeIntLE(sampleRate * channels * 2)
            writeShortLE((channels * 2).toShort())
            writeShortLE(16)
            writeAscii("data")
            writeIntLE(dataLen)
            for (s in pcm) writeShortLE(s)
            return out.toByteArray()
        }

        given("model specification metadata") {
            then("pins official HF URLs, exact byte sizes and 64-char hex SHA-256 for all 4 files") {
                SherpaModelSpec.FILES.size shouldBe 4
                SherpaModelSpec.FILES.forEach { f ->
                    f.downloadUrl.startsWith("https://huggingface.co/csukuangfj/sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20/resolve/main/") shouldBe true
                    (f.sizeBytes > 0L) shouldBe true
                    f.sha256.length shouldBe 64
                    f.sha256.all { it.isDigit() || it in 'a'..'f' } shouldBe true
                    SherpaModelSpec.isSafeModelFileName(f.fileName) shouldBe true
                }
                SherpaModelSpec.isSafeModelFileName("../../evil.onnx") shouldBe false
                SherpaModelSpec.TOTAL_BYTES shouldBe 181895032L + 13876452L + 3228404L + 56317L
            }
        }

        given("WAV parser and linear resampler") {
            then("parses mono PCM16 samples and resamples 8k to 16k") {
                val pcm = ShortArray(800) { (it % 100 * 200 - 10000).toShort() }
                val wav = makeWav(8000, pcm)
                val parsed = VoiceBenchmarkMath.parseWavPcm16(wav)
                parsed.sampleRate shouldBe 8000
                parsed.samples.size shouldBe pcm.size
                (parsed.samples[10] * 32768).toInt() shouldBe pcm[10].toInt()

                val up = VoiceBenchmarkMath.resampleLinear(parsed.samples, 8000, 16000)
                up.size shouldBe 1600
            }

            then("averages stereo PCM16 down to mono") {
                val stereo = shortArrayOf(1000, 3000, 2000, 4000)
                val parsed = VoiceBenchmarkMath.parseWavPcm16(makeWav(16000, stereo, channels = 2))
                parsed.samples.size shouldBe 2
                (parsed.samples[0] * 32768).toInt() shouldBe 2000
            }

            then("rejects non-PCM or malformed wav bytes") {
                var threw = false
                try {
                    VoiceBenchmarkMath.parseWavPcm16(ByteArray(20))
                } catch (_: IllegalArgumentException) {
                    threw = true
                }
                threw shouldBe true
            }
        }

        given("CER / WER / mixed token error metrics") {
            then("exact normalized match yields zero error") {
                VoiceBenchmarkMath.cer("今天天气很好，我们一起去公园散步。", "今天天气很好我们一起去公园散步") shouldBe 0.0
                VoiceBenchmarkMath.wer("Please open the settings and check the keyboard", "please open the settings and check the keyboard") shouldBe 0.0
            }

            then("counts substitutions and insertions and differs on wrong text") {
                VoiceBenchmarkMath.cer("今天天气很好", "今天天气很好我们") shouldBeGreaterThan 0.3
                VoiceBenchmarkMath.wer("open the settings", "close the settings") shouldBeLessThan 1.0
                VoiceBenchmarkMath.mixedTokenErrorRate("帮我回一下 WeChat 群里的消息", "帮我回一下 WeChat 群里的消息") shouldBe 0.0
            }
        }

        given("engine-agnostic error transition respects cancel guard") {
            then("late local engine error after cancel never overwrites cancelled state") {
                val active = VoiceSessionLogic.onStartRequested(VoiceSessionLogic.initial())
                val err = VoiceSessionLogic.onCustomError(active, "本地识别：模型损坏")
                err.error shouldBe true
                err.sessionActive shouldBe false
                err.statusText shouldBe "本地识别：模型损坏"

                val cancelled = VoiceSessionLogic.onCancelRequested(active)
                val lateErr = VoiceSessionLogic.onCustomError(cancelled, "迟到的本地识别错误")
                lateErr.stage shouldBe VoiceStage.CANCELLED
                lateErr.error shouldBe false
                lateErr.sessionActive shouldBe false
            }
        }
    })
