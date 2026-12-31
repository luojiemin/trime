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
import java.util.UUID

interface CaptureRecorder {
    val session: StateFlow<RecordingSession?>

    suspend fun start(noteId: CaptureId): CaptureResult<RecordingSession>

    suspend fun stop(recordingId: RecordingId): CaptureResult<AudioArtifact>

    suspend fun cancel(recordingId: RecordingId): CaptureResult<Unit>

    suspend fun close()
}

data class RecordingSession(
    val id: RecordingId,
    val noteId: CaptureId,
    val state: RecordingState,
)

sealed interface RecordingState {
    data object Starting : RecordingState
    data object Recording : RecordingState
    data object Finalizing : RecordingState
    data class Ready(val artifact: AudioArtifact) : RecordingState
    data object Failed : RecordingState
}

interface RecordingBackend {
    suspend fun start(pcmFile: File): Handle

    interface Handle {
        suspend fun close()
    }
}

data class FeatureDisabled(val flag: CaptureFeatureFlag) : CaptureError
data object RecordingAlreadyActive : CaptureError
data object RecordingNotFound : CaptureError
data object RecordingFailed : CaptureError

internal class CaptureRecorderRuntime(
    filesDir: File,
    private val features: CaptureFeatureRegistry,
    private val backend: RecordingBackend,
) : CaptureRecorder {
    private data class Active(
        val session: RecordingSession,
        val handle: RecordingBackend.Handle?,
    )

    private val writer = Mutex()
    private val mutableSession = MutableStateFlow<RecordingSession?>(null)
    private val audioRoot = File(filesDir, "capture/v1/audio")
    private val wavFinalizer = WavFinalizer(filesDir)
    private var active: Active? = null

    override val session: StateFlow<RecordingSession?> = mutableSession

    override suspend fun start(noteId: CaptureId): CaptureResult<RecordingSession> = writer.withLock {
        if (!features.isEffectivelyEnabled(CaptureFeatureFlag.AUDIO_RECORDING)) {
            return@withLock CaptureResult.Failure(FeatureDisabled(CaptureFeatureFlag.AUDIO_RECORDING))
        }
        active?.session?.let { existing ->
            if (existing.noteId == noteId && existing.state !is RecordingState.Failed) {
                return@withLock CaptureResult.Success(existing)
            }
            when (existing.state) {
                RecordingState.Starting,
                RecordingState.Recording,
                RecordingState.Finalizing,
                -> return@withLock CaptureResult.Failure(RecordingAlreadyActive)

                else -> Unit
            }
        }

        val starting = RecordingSession(
            id = RecordingId(UUID.randomUUID().toString()),
            noteId = noteId,
            state = RecordingState.Starting,
        )
        var current = Active(starting, null)
        publish(current)
        try {
            val audioDir = File(audioRoot, noteId.value)
            check(audioDir.isDirectory || audioDir.mkdirs()) { "Cannot create audio directory" }
            val pcm = File(audioDir, "${starting.id.value}.pcm.tmp")
            check(pcm.createNewFile()) { "Recording PCM already exists" }
            val handle = backend.start(pcm)
            current = current.copy(
                session = starting.copy(state = RecordingState.Recording),
                handle = handle,
            )
            publish(current)
            CaptureResult.Success(current.session)
        } catch (error: Exception) {
            fail(current)
            if (error is CancellationException) throw error
            CaptureResult.Failure(RecordingFailed)
        }
    }

    override suspend fun stop(recordingId: RecordingId): CaptureResult<AudioArtifact> = writer.withLock {
        val current = active
        if (current == null || current.session.id != recordingId) {
            return@withLock CaptureResult.Failure(RecordingNotFound)
        }
        when (val state = current.session.state) {
            is RecordingState.Ready -> return@withLock CaptureResult.Success(state.artifact)
            RecordingState.Failed -> return@withLock CaptureResult.Failure(RecordingFailed)
            else -> Unit
        }

        val finalizing = current.copy(
            session = current.session.copy(state = RecordingState.Finalizing),
        )
        publish(finalizing)
        try {
            checkNotNull(current.handle).close()
            val artifact = wavFinalizer.finalize(current.session.noteId, recordingId)
            val ready = finalizing.copy(
                session = finalizing.session.copy(state = RecordingState.Ready(artifact)),
            )
            publish(ready)
            CaptureResult.Success(artifact)
        } catch (error: Exception) {
            fail(finalizing)
            if (error is CancellationException) throw error
            CaptureResult.Failure(RecordingFailed)
        }
    }

    override suspend fun cancel(recordingId: RecordingId): CaptureResult<Unit> = writer.withLock {
        val current = active
        if (current == null) return@withLock CaptureResult.Success(Unit)
        if (current.session.id != recordingId) {
            return@withLock CaptureResult.Failure(RecordingNotFound)
        }
        cancel(current)
    }

    override suspend fun close() {
        writer.withLock {
            active?.let { cancel(it) }
        }
    }

    private suspend fun cancel(current: Active): CaptureResult<Unit> {
        if (current.session.state is RecordingState.Ready) {
            clear()
            return CaptureResult.Success(Unit)
        }
        val finalizing = current.copy(
            session = current.session.copy(state = RecordingState.Finalizing),
        )
        publish(finalizing)
        return try {
            current.handle?.close()
            clear()
            CaptureResult.Success(Unit)
        } catch (error: Exception) {
            fail(finalizing)
            if (error is CancellationException) throw error
            CaptureResult.Failure(RecordingFailed)
        }
    }

    private fun fail(current: Active) {
        publish(current.copy(session = current.session.copy(state = RecordingState.Failed)))
    }

    private fun publish(current: Active) {
        active = current
        mutableSession.value = current.session
    }

    private fun clear() {
        active = null
        mutableSession.value = null
    }
}
