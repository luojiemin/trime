/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.jarvis.capture

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

data class Transcript(
    val recordingId: RecordingId,
    val text: String,
)

sealed interface TranscriptionState {
    data object Running : TranscriptionState

    data class Ready(val transcript: Transcript) : TranscriptionState

    data class Failed(val error: CaptureError) : TranscriptionState
}

data object TranscriptionAudioNotFound : CaptureError
data object TranscriptionAudioIntegrityFailed : CaptureError
data object TranscriptionAudioReadFailed : CaptureError
data object TranscriptionEngineFailed : CaptureError
data object TranscriptionClosed : CaptureError

interface LocalAsrSegmentEngine {
    suspend fun transcribe(samples: ShortArray): String

    fun release()
}

interface FileTranscriber {
    val states: StateFlow<Map<RecordingId, TranscriptionState>>

    suspend fun transcribe(captureId: CaptureId, artifact: AudioArtifact): CaptureResult<Transcript>

    fun close()
}

internal interface TranscriptionScheduler {
    fun schedule(delayMillis: Long, callback: () -> Unit): Handle

    interface Handle {
        fun cancel()
    }
}

internal class FileTranscriberRuntime(
    private val filesDir: File,
    private val features: CaptureFeatureRegistry,
    private val engine: LocalAsrSegmentEngine,
    private val scheduler: TranscriptionScheduler,
) : FileTranscriber {
    private val writer = Mutex()
    private val lifecycleLock = Any()
    private val mutableStates = MutableStateFlow<Map<RecordingId, TranscriptionState>>(emptyMap())
    private var closed = false
    private var running = false
    private var idleGeneration = 0L
    private var idleHandle: TranscriptionScheduler.Handle? = null

    override val states: StateFlow<Map<RecordingId, TranscriptionState>> = mutableStates

    override suspend fun transcribe(captureId: CaptureId, artifact: AudioArtifact): CaptureResult<Transcript> = writer.withLock {
        if (isClosed()) return@withLock CaptureResult.Failure(TranscriptionClosed)
        val recordingId = artifact.recordingId
        (mutableStates.value[recordingId] as? TranscriptionState.Ready)?.let { ready ->
            return@withLock CaptureResult.Success(ready.transcript)
        }
        val token = features.issueToken(CaptureFeatureFlag.LOCAL_TRANSCRIPTION)
            ?: return@withLock CaptureResult.Failure(
                FeatureDisabled(CaptureFeatureFlag.LOCAL_TRANSCRIPTION),
            )
        if (!beginActivity()) return@withLock CaptureResult.Failure(TranscriptionClosed)
        mutableStates.value += recordingId to TranscriptionState.Running

        val wav = File(
            filesDir,
            "capture/v1/audio/${captureId.value}/${recordingId.value}.wav",
        )
        if (!wav.isFile) return@withLock failActive(recordingId, TranscriptionAudioNotFound)
        try {
            if (wav.length() != artifact.sizeBytes || sha256(wav) != artifact.sha256) {
                return@withLock failActive(recordingId, TranscriptionAudioIntegrityFailed)
            }
        } catch (error: Exception) {
            return@withLock failActive(recordingId, TranscriptionAudioReadFailed)
        }

        val segments = mutableListOf<String>()
        try {
            wav.inputStream().buffered().use { input ->
                if (!readCanonicalHeader(input, wav.length())) {
                    return@withLock failActive(recordingId, TranscriptionAudioIntegrityFailed)
                }
                val bytes = ByteArray(CHUNK_BYTES)
                while (true) {
                    val count = readUpTo(input, bytes, bytes.size)
                    if (count == 0) break
                    if (count % BYTES_PER_SAMPLE != 0) {
                        return@withLock failActive(recordingId, TranscriptionAudioIntegrityFailed)
                    }
                    staleError(token)?.let { error ->
                        return@withLock failActive(recordingId, error, scheduleIdleRelease = false)
                    }
                    val samples = ShortArray(count / BYTES_PER_SAMPLE)
                    ByteBuffer.wrap(bytes, 0, count)
                        .order(ByteOrder.LITTLE_ENDIAN)
                        .asShortBuffer()
                        .get(samples)
                    segments += engine.transcribe(samples)
                    staleError(token)?.let { error ->
                        return@withLock failActive(recordingId, error, scheduleIdleRelease = false)
                    }
                }
            }
        } catch (error: CancellationException) {
            mutableStates.value -= recordingId
            finishActivity(scheduleIdleRelease = true)
            throw error
        } catch (error: Exception) {
            staleError(token)?.let { stale ->
                return@withLock failActive(recordingId, stale, scheduleIdleRelease = false)
            }
            return@withLock failActive(recordingId, TranscriptionEngineFailed)
        }

        val transcript = Transcript(recordingId, segments.joinToString("\n"))
        mutableStates.value += recordingId to TranscriptionState.Ready(transcript)
        finishActivity(scheduleIdleRelease = true)
        CaptureResult.Success(transcript)
    }

    override fun close() {
        val release = synchronized(lifecycleLock) {
            if (closed) {
                false
            } else {
                closed = true
                idleGeneration++
                idleHandle?.cancel()
                idleHandle = null
                true
            }
        }
        if (release) engine.release()
    }

    private fun isClosed(): Boolean = synchronized(lifecycleLock) { closed }

    private fun beginActivity(): Boolean = synchronized(lifecycleLock) {
        if (closed) return@synchronized false
        idleGeneration++
        idleHandle?.cancel()
        idleHandle = null
        running = true
        true
    }

    private fun staleError(token: CaptureFeatureToken): CaptureError? = when {
        isClosed() -> TranscriptionClosed
        !features.isTokenValid(token) -> FeatureDisabled(CaptureFeatureFlag.LOCAL_TRANSCRIPTION)
        else -> null
    }

    private fun failActive(
        recordingId: RecordingId,
        error: CaptureError,
        scheduleIdleRelease: Boolean = true,
    ): CaptureResult.Failure {
        mutableStates.value += recordingId to TranscriptionState.Failed(error)
        finishActivity(scheduleIdleRelease)
        return CaptureResult.Failure(error)
    }

    private fun finishActivity(scheduleIdleRelease: Boolean) {
        synchronized(lifecycleLock) {
            running = false
            idleGeneration++
            idleHandle?.cancel()
            idleHandle = null
            if (!scheduleIdleRelease || closed) return@synchronized
            val generation = idleGeneration
            idleHandle = scheduler.schedule(IDLE_RELEASE_MILLIS) {
                releaseIfIdle(generation)
            }
        }
    }

    private fun releaseIfIdle(generation: Long) {
        synchronized(lifecycleLock) {
            if (closed || running || idleGeneration != generation) return
            idleHandle = null
            engine.release()
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun readCanonicalHeader(input: InputStream, fileSize: Long): Boolean {
        val header = ByteArray(WAV_HEADER_BYTES)
        if (readUpTo(input, header, header.size) != header.size) return false
        val buffer = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        return header.ascii(0, 4) == "RIFF" &&
            header.ascii(8, 4) == "WAVE" &&
            header.ascii(12, 4) == "fmt " &&
            header.ascii(36, 4) == "data" &&
            buffer.getInt(4).unsigned() == fileSize - RIFF_HEADER_BYTES &&
            buffer.getInt(16) == PCM_FORMAT_CHUNK_BYTES &&
            buffer.getShort(20) == PCM_ENCODING &&
            buffer.getShort(22) == MONO_CHANNELS &&
            buffer.getInt(24) == SAMPLE_RATE &&
            buffer.getInt(28) == BYTE_RATE &&
            buffer.getShort(32) == BLOCK_ALIGN &&
            buffer.getShort(34) == BITS_PER_SAMPLE &&
            buffer.getInt(40).unsigned() == fileSize - WAV_HEADER_BYTES
    }

    private fun readUpTo(input: InputStream, buffer: ByteArray, size: Int): Int {
        var offset = 0
        while (offset < size) {
            val count = input.read(buffer, offset, size - offset)
            if (count < 0) break
            if (count == 0) continue
            offset += count
        }
        return offset
    }

    private fun ByteArray.ascii(offset: Int, length: Int): String = String(this, offset, length, Charsets.US_ASCII)

    private fun Int.unsigned(): Long = toLong() and 0xffffffffL

    companion object {
        private const val SAMPLE_RATE = 16_000
        private const val BYTES_PER_SAMPLE = 2
        private const val CHUNK_SECONDS = 25
        private const val CHUNK_BYTES = SAMPLE_RATE * BYTES_PER_SAMPLE * CHUNK_SECONDS
        private const val IDLE_RELEASE_MILLIS = 120_000L
        private const val WAV_HEADER_BYTES = 44
        private const val RIFF_HEADER_BYTES = 8
        private const val PCM_FORMAT_CHUNK_BYTES = 16
        private const val PCM_ENCODING: Short = 1
        private const val MONO_CHANNELS: Short = 1
        private const val BYTE_RATE = SAMPLE_RATE * BYTES_PER_SAMPLE
        private const val BLOCK_ALIGN: Short = BYTES_PER_SAMPLE.toShort()
        private const val BITS_PER_SAMPLE: Short = 16
    }
}
