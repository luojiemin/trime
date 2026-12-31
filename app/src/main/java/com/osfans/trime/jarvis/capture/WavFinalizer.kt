/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.jarvis.capture

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.DigestOutputStream
import java.security.MessageDigest

@JvmInline
value class RecordingId(val value: String) {
    init {
        require(ID_PATTERN.matches(value)) { "Invalid recording ID" }
    }

    companion object {
        private val ID_PATTERN = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,127}")
    }
}

enum class AudioFormat {
    WAV_16KHZ_MONO_PCM16,
}

data class AudioArtifact(
    val recordingId: RecordingId,
    val sizeBytes: Long,
    val sha256: String,
    val format: AudioFormat,
)

class WavFinalizer internal constructor(
    private val filesDir: File,
    private val fileSystem: WavFileSystem,
) {
    constructor(filesDir: File) : this(filesDir, JavaWavFileSystem)

    fun finalize(captureId: CaptureId, recordingId: RecordingId): AudioArtifact {
        val audioDir = File(filesDir, "capture/v1/audio/${captureId.value}")
        val wav = File(audioDir, "${recordingId.value}.wav")
        if (wav.isFile) return wav.toArtifact(recordingId)

        val pcm = File(audioDir, "${recordingId.value}.pcm.tmp")
        val pcmSize = Files.size(pcm.toPath())
        require(pcmSize % 2L == 0L) { "PCM16 input must contain complete frames" }
        require(pcmSize <= MAX_PCM_SIZE) { "PCM input is too large for WAV" }
        check(audioDir.isDirectory || audioDir.mkdirs()) { "Cannot create audio directory" }
        val temporaryWav = File(audioDir, "${recordingId.value}.wav.tmp")
        val digest = MessageDigest.getInstance("SHA-256")
        DigestOutputStream(
            BufferedOutputStream(fileSystem.newOutputStream(temporaryWav)),
            digest,
        ).use { output ->
            output.write(wavHeader(pcmSize))
            pcm.inputStream().use { input -> input.copyTo(output) }
        }
        fileSystem.sync(temporaryWav)
        val sha256 = digest.digest().toHexString()
        fileSystem.move(temporaryWav, wav)
        return AudioArtifact(
            recordingId = recordingId,
            sizeBytes = WAV_HEADER_SIZE + pcmSize,
            sha256 = sha256,
            format = AudioFormat.WAV_16KHZ_MONO_PCM16,
        )
    }

    private fun File.toArtifact(recordingId: RecordingId): AudioArtifact {
        val digest = MessageDigest.getInstance("SHA-256")
        inputStream().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return AudioArtifact(
            recordingId = recordingId,
            sizeBytes = length(),
            sha256 = digest.digest().toHexString(),
            format = AudioFormat.WAV_16KHZ_MONO_PCM16,
        )
    }

    private fun wavHeader(pcmSize: Long): ByteArray = ByteBuffer.allocate(WAV_HEADER_SIZE)
        .order(ByteOrder.LITTLE_ENDIAN)
        .apply {
            put("RIFF".asciiBytes())
            putInt((RIFF_HEADER_SIZE + pcmSize).toInt())
            put("WAVE".asciiBytes())
            put("fmt ".asciiBytes())
            putInt(PCM_FORMAT_CHUNK_SIZE)
            putShort(PCM_ENCODING)
            putShort(MONO_CHANNELS)
            putInt(SAMPLE_RATE)
            putInt(BYTE_RATE)
            putShort(BLOCK_ALIGN)
            putShort(BITS_PER_SAMPLE)
            put("data".asciiBytes())
            putInt(pcmSize.toInt())
        }
        .array()

    private fun String.asciiBytes(): ByteArray = toByteArray(Charsets.US_ASCII)

    private fun ByteArray.toHexString(): String = joinToString("") { "%02x".format(it) }

    companion object {
        private const val WAV_HEADER_SIZE = 44
        private const val RIFF_HEADER_SIZE = 36L
        private const val MAX_PCM_SIZE = 0xffffffffL - RIFF_HEADER_SIZE
        private const val PCM_FORMAT_CHUNK_SIZE = 16
        private const val PCM_ENCODING: Short = 1
        private const val MONO_CHANNELS: Short = 1
        private const val SAMPLE_RATE = 16_000
        private const val BYTE_RATE = 32_000
        private const val BLOCK_ALIGN: Short = 2
        private const val BITS_PER_SAMPLE: Short = 16
    }
}

internal interface WavFileSystem {
    fun newOutputStream(file: File): OutputStream
    fun sync(file: File)
    fun move(source: File, target: File)
}

internal object JavaWavFileSystem : WavFileSystem {
    override fun newOutputStream(file: File): OutputStream = FileOutputStream(file)

    override fun sync(file: File) {
        FileOutputStream(file, true).use { it.fd.sync() }
    }

    override fun move(source: File, target: File) {
        Files.move(source.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
    }
}
