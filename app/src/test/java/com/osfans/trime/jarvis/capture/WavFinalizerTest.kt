/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.jarvis.capture

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files

class WavFinalizerTest :
    BehaviorSpec({
        fun pcmFile(filesDir: File, captureId: CaptureId, recordingId: RecordingId): File = File(filesDir, "capture/v1/audio/${captureId.value}/${recordingId.value}.pcm.tmp")

        fun wavFile(filesDir: File, captureId: CaptureId, recordingId: RecordingId): File = File(filesDir, "capture/v1/audio/${captureId.value}/${recordingId.value}.wav")

        fun temporaryWavFile(filesDir: File, captureId: CaptureId, recordingId: RecordingId): File = File(filesDir, "capture/v1/audio/${captureId.value}/${recordingId.value}.wav.tmp")

        fun hexBytes(hex: String): ByteArray = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

        val captureId = CaptureId("capture-wav")
        val recordingId = RecordingId("recording-wav")
        val pcm = hexBytes("0000ffff01000080")
        val header = hexBytes(
            "524946462c00000057415645666d74201000000001000100803e0000" +
                "007d0000020010006461746108000000",
        )
        val expectedWav = header + pcm
        val expectedDigest = "ada627897dc9042ea8414ae6be3af8b54f8ce3e1a766d2342f748ce80122290b"

        fun writePcm(filesDir: File, bytes: ByteArray = pcm): File = pcmFile(filesDir, captureId, recordingId).apply {
            parentFile?.mkdirs()
            writeBytes(bytes)
        }

        given("known PCM16 mono bytes") {
            then("finalization writes the canonical header, exact payload, digest, and fsync before atomic publication") {
                val dir = Files.createTempDirectory("quick-capture-wav-canonical").toFile()
                try {
                    writePcm(dir)
                    val events = mutableListOf<String>()
                    val fileSystem = object : WavFileSystem by JavaWavFileSystem {
                        override fun sync(file: File) {
                            events += "sync"
                            JavaWavFileSystem.sync(file)
                        }

                        override fun move(source: File, target: File) {
                            events += "move"
                            JavaWavFileSystem.move(source, target)
                        }
                    }

                    val artifact = WavFinalizer(dir, fileSystem).finalize(captureId, recordingId)
                    val wav = wavFile(dir, captureId, recordingId)

                    wav.readBytes().toList() shouldBe expectedWav.toList()
                    wav.readBytes().copyOfRange(44, wav.length().toInt()).toList() shouldBe pcm.toList()
                    artifact shouldBe AudioArtifact(
                        recordingId = recordingId,
                        sizeBytes = 52L,
                        sha256 = expectedDigest,
                        format = AudioFormat.WAV_16KHZ_MONO_PCM16,
                    )
                    events shouldBe listOf("sync", "move")
                    temporaryWavFile(dir, captureId, recordingId).exists() shouldBe false
                } finally {
                    dir.deleteRecursively()
                }
            }
        }

        given("an already published recording") {
            then("repeated finalization returns the same artifact without rewriting or duplicating the WAV") {
                val dir = Files.createTempDirectory("quick-capture-wav-idempotent").toFile()
                try {
                    writePcm(dir)
                    val first = WavFinalizer(dir).finalize(captureId, recordingId)
                    val wav = wavFile(dir, captureId, recordingId)
                    val publishedBytes = wav.readBytes().toList()
                    val rejectingWrites = object : WavFileSystem by JavaWavFileSystem {
                        override fun newOutputStream(file: File): OutputStream = throw AssertionError("Repeated finalization opened a WAV writer")

                        override fun sync(file: File): Unit = throw AssertionError("Repeated finalization synced a WAV")

                        override fun move(source: File, target: File): Unit = throw AssertionError("Repeated finalization moved a WAV")
                    }

                    val second = WavFinalizer(dir, rejectingWrites).finalize(captureId, recordingId)

                    second shouldBe first
                    wav.readBytes().toList() shouldBe publishedBytes
                    wav.parentFile?.listFiles().orEmpty().count { it.isFile && it.extension == "wav" } shouldBe 1
                } finally {
                    dir.deleteRecursively()
                }
            }
        }

        given("odd-length PCM input") {
            then("finalization rejects it and publishes no WAV") {
                val dir = Files.createTempDirectory("quick-capture-wav-odd-pcm").toFile()
                try {
                    val invalidPcm = byteArrayOf(0, 1, 2)
                    val input = writePcm(dir, invalidPcm)

                    shouldThrow<IllegalArgumentException> {
                        WavFinalizer(dir).finalize(captureId, recordingId)
                    }

                    wavFile(dir, captureId, recordingId).exists() shouldBe false
                    temporaryWavFile(dir, captureId, recordingId).exists() shouldBe false
                    input.readBytes().toList() shouldBe invalidPcm.toList()
                } finally {
                    dir.deleteRecursively()
                }
            }
        }

        given("an injected WAV write failure") {
            then("no complete WAV is visible and the original PCM remains available for retry") {
                val dir = Files.createTempDirectory("quick-capture-wav-write-failure").toFile()
                try {
                    val input = writePcm(dir)
                    val failingWrites = object : WavFileSystem by JavaWavFileSystem {
                        override fun newOutputStream(file: File): OutputStream {
                            val output = JavaWavFileSystem.newOutputStream(file)
                            return object : OutputStream() {
                                private var remaining = 12

                                override fun write(value: Int) {
                                    if (remaining == 0) throw IOException("Injected WAV write failure")
                                    output.write(value)
                                    remaining--
                                }

                                override fun write(bytes: ByteArray, offset: Int, length: Int) {
                                    val accepted = minOf(length, remaining)
                                    if (accepted > 0) {
                                        output.write(bytes, offset, accepted)
                                        remaining -= accepted
                                    }
                                    if (accepted < length) throw IOException("Injected WAV write failure")
                                }

                                override fun close() = output.close()
                            }
                        }
                    }

                    shouldThrow<IOException> {
                        WavFinalizer(dir, failingWrites).finalize(captureId, recordingId)
                    }

                    val temporary = temporaryWavFile(dir, captureId, recordingId)
                    wavFile(dir, captureId, recordingId).exists() shouldBe false
                    temporary.isFile shouldBe true
                    (temporary.length() in 1 until expectedWav.size.toLong()) shouldBe true
                    input.readBytes().toList() shouldBe pcm.toList()

                    val recovered = WavFinalizer(dir).finalize(captureId, recordingId)
                    recovered.sizeBytes shouldBe expectedWav.size.toLong()
                    wavFile(dir, captureId, recordingId).readBytes().toList() shouldBe expectedWav.toList()
                } finally {
                    dir.deleteRecursively()
                }
            }
        }

        given("an injected atomic move failure") {
            then("no complete WAV is visible and the synced temporary WAV remains available for retry") {
                val dir = Files.createTempDirectory("quick-capture-wav-move-failure").toFile()
                try {
                    val input = writePcm(dir)
                    val events = mutableListOf<String>()
                    val failingMoves = object : WavFileSystem by JavaWavFileSystem {
                        override fun sync(file: File) {
                            events += "sync"
                            JavaWavFileSystem.sync(file)
                        }

                        override fun move(source: File, target: File) {
                            events += "move"
                            throw IOException("Injected WAV move failure")
                        }
                    }

                    shouldThrow<IOException> {
                        WavFinalizer(dir, failingMoves).finalize(captureId, recordingId)
                    }

                    val temporary = temporaryWavFile(dir, captureId, recordingId)
                    wavFile(dir, captureId, recordingId).exists() shouldBe false
                    temporary.readBytes().toList() shouldBe expectedWav.toList()
                    input.readBytes().toList() shouldBe pcm.toList()
                    events shouldBe listOf("sync", "move")

                    val recovered = WavFinalizer(dir).finalize(captureId, recordingId)
                    recovered.sha256 shouldBe expectedDigest
                    wavFile(dir, captureId, recordingId).readBytes().toList() shouldBe expectedWav.toList()
                } finally {
                    dir.deleteRecursively()
                }
            }
        }

        given("untrusted recording IDs") {
            then("path separators, traversal, blank values, and oversized values are rejected") {
                listOf("", "../escape", "a/b", "a\\b", ".hidden", "has space", "a".repeat(129)).forEach { value ->
                    shouldThrow<IllegalArgumentException> { RecordingId(value) }
                }
                RecordingId("recording_1-ok").value shouldBe "recording_1-ok"
            }
        }
    })
