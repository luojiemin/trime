/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.jarvis.capture

import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import java.io.File
import java.io.IOException
import java.nio.file.Files

class CaptureRecorderTest :
    BehaviorSpec({
        val pcm = byteArrayOf(0, 0, -1, -1, 1, 0, 0, -128)
        val expectedWav = byteArrayOf(
            82, 73, 70, 70, 44, 0, 0, 0, 87, 65, 86, 69, 102, 109, 116, 32,
            16, 0, 0, 0, 1, 0, 1, 0, -128, 62, 0, 0, 0, 125, 0, 0, 2, 0, 16, 0,
            100, 97, 116, 97, 8, 0, 0, 0,
        ) + pcm
        val expectedDigest = "ada627897dc9042ea8414ae6be3af8b54f8ce3e1a766d2342f748ce80122290b"

        fun pcmFile(filesDir: File, noteId: CaptureId, recordingId: RecordingId): File = File(filesDir, "capture/v1/audio/${noteId.value}/${recordingId.value}.pcm.tmp")

        fun wavFile(filesDir: File, noteId: CaptureId, recordingId: RecordingId): File = File(filesDir, "capture/v1/audio/${noteId.value}/${recordingId.value}.wav")

        suspend fun enabledRegistry(): CaptureFeatureRegistry = CaptureFeatureRegistryRuntime().also {
            it.set(CaptureFeatureFlag.QUICK_CAPTURE, true)
            it.set(CaptureFeatureFlag.AUDIO_RECORDING, true)
        }

        fun recording(result: CaptureResult<RecordingSession>): RecordingSession = when (result) {
            is CaptureResult.Success -> result.value
            is CaptureResult.Failure -> error("Expected recording success, got ${result.error}")
        }

        fun artifact(result: CaptureResult<AudioArtifact>): AudioArtifact = when (result) {
            is CaptureResult.Success -> result.value
            is CaptureResult.Failure -> error("Expected WAV success, got ${result.error}")
        }

        suspend fun withTempDir(prefix: String, test: suspend (File) -> Unit) {
            val dir = Files.createTempDirectory(prefix).toFile()
            try {
                test(dir)
            } finally {
                dir.deleteRecursively()
            }
        }

        given("an effectively disabled audio recording feature") {
            then("start is rejected without a backend call or capture file") {
                withTempDir("quick-capture-recorder-disabled") { dir ->
                    val backend = FakeRecordingBackend(pcm)
                    val registry = CaptureFeatureRegistryRuntime().also {
                        it.set(CaptureFeatureFlag.AUDIO_RECORDING, true)
                    }
                    val recorder: CaptureRecorder = CaptureRecorderRuntime(dir, registry, backend)

                    val result = recorder.start(CaptureId("disabled-note"))

                    result shouldBe CaptureResult.Failure(FeatureDisabled(CaptureFeatureFlag.AUDIO_RECORDING))
                    recorder.session.value shouldBe null
                    backend.startCalls shouldBe 0
                    File(dir, "capture").exists() shouldBe false
                }
            }
        }

        given("an explicitly enabled recording with a gated backend start") {
            then("Starting is visible and the recording session owns a durable PCM temp") {
                withTempDir("quick-capture-recorder-start") { dir ->
                    val backend = FakeRecordingBackend(pcm, writeDuringStart = true)
                    backend.startRelease = CompletableDeferred()
                    val recorder: CaptureRecorder = CaptureRecorderRuntime(dir, enabledRegistry(), backend)
                    val noteId = CaptureId("starting-note")

                    val pending = async(start = CoroutineStart.UNDISPATCHED) { recorder.start(noteId) }
                    backend.startEntered.await()
                    recorder.session.value?.state shouldBe RecordingState.Starting
                    backend.startRelease?.complete(Unit)
                    val started = recording(pending.await())

                    started.noteId shouldBe noteId
                    started.state shouldBe RecordingState.Recording
                    recorder.session.value shouldBe started
                    pcmFile(dir, noteId, started.id).readBytes().toList() shouldBe pcm.toList()
                    backend.closeCalls shouldBe 0
                    recorder.cancel(started.id) shouldBe CaptureResult.Success(Unit)
                }
            }
        }

        given("known PCM16 bytes supplied while the backend closes") {
            then("stop closes capture before finalization and publishes the exact immutable WAV") {
                withTempDir("quick-capture-recorder-stop") { dir ->
                    val backend = FakeRecordingBackend(pcm)
                    val recorder: CaptureRecorder = CaptureRecorderRuntime(dir, enabledRegistry(), backend)
                    val noteId = CaptureId("ready-note")
                    val started = recording(recorder.start(noteId))

                    val ready = artifact(recorder.stop(started.id))
                    val wav = wavFile(dir, noteId, started.id)

                    backend.closeCalls shouldBe 1
                    wav.readBytes().toList() shouldBe expectedWav.toList()
                    ready shouldBe AudioArtifact(
                        recordingId = started.id,
                        sizeBytes = expectedWav.size.toLong(),
                        sha256 = expectedDigest,
                        format = AudioFormat.WAV_16KHZ_MONO_PCM16,
                    )
                    recorder.session.value shouldBe started.copy(state = RecordingState.Ready(ready))
                }
            }
        }

        given("concurrent and repeated stops for one recording") {
            then("every caller gets the same artifact and no stop rewrites the WAV") {
                withTempDir("quick-capture-recorder-idempotent") { dir ->
                    val backend = FakeRecordingBackend(pcm)
                    backend.closeRelease = CompletableDeferred()
                    val recorder: CaptureRecorder = CaptureRecorderRuntime(dir, enabledRegistry(), backend)
                    val noteId = CaptureId("idempotent-note")
                    val started = recording(recorder.start(noteId))

                    val first = async(start = CoroutineStart.UNDISPATCHED) { recorder.stop(started.id) }
                    backend.closeEntered.await()
                    recorder.session.value?.state shouldBe RecordingState.Finalizing
                    val second = async(start = CoroutineStart.UNDISPATCHED) { recorder.stop(started.id) }
                    backend.closeRelease?.complete(Unit)
                    val firstArtifact = artifact(first.await())
                    val secondArtifact = artifact(second.await())

                    secondArtifact shouldBe firstArtifact
                    backend.closeCalls shouldBe 1
                    val wav = wavFile(dir, noteId, started.id)
                    val publishedBytes = wav.readBytes().toList()
                    wav.setLastModified(1_600_000_000_000L) shouldBe true
                    val publishedTimestamp = wav.lastModified()

                    artifact(recorder.stop(started.id)) shouldBe firstArtifact

                    backend.closeCalls shouldBe 1
                    wav.readBytes().toList() shouldBe publishedBytes
                    wav.lastModified() shouldBe publishedTimestamp
                }
            }
        }

        given("a backend close failure beside an existing text note") {
            then("Failed exposes recoverable PCM and leaves QuickCapture text unchanged") {
                withTempDir("quick-capture-recorder-failure") { dir ->
                    val noteId = CaptureId("failure-note")
                    val quickCapture: QuickCapture = QuickCaptureRuntime(dir)
                    val note = when (val result = quickCapture.saveText(noteId, "keep this text")) {
                        is CaptureResult.Success -> result.value
                        is CaptureResult.Failure -> error("Expected text save success, got ${result.error}")
                    }
                    val noteFile = File(dir, "capture/v1/notes/${noteId.value}.json")
                    val noteBytes = noteFile.readBytes().toList()
                    val registry = enabledRegistry()
                    val backend = FakeRecordingBackend(pcm, closeFailure = IOException("Injected close failure"))
                    val recorder: CaptureRecorder = CaptureRecorderRuntime(dir, registry, backend)
                    val started = recording(recorder.start(noteId))

                    recorder.stop(started.id) shouldBe CaptureResult.Failure(RecordingFailed)

                    recorder.session.value?.state shouldBe RecordingState.Failed
                    pcmFile(dir, noteId, started.id).readBytes().toList() shouldBe pcm.toList()
                    wavFile(dir, noteId, started.id).exists() shouldBe false
                    quickCapture.notes.value shouldBe listOf(note)
                    QuickCaptureRuntime(dir).notes.value shouldBe listOf(note)
                    noteFile.readBytes().toList() shouldBe noteBytes
                    registry.isEffectivelyEnabled(CaptureFeatureFlag.LOCAL_TRANSCRIPTION) shouldBe false
                    registry.isEffectivelyEnabled(CaptureFeatureFlag.AI_CLEANUP) shouldBe false
                }
            }
        }

        given("cancellation and recorder close during backend shutdown") {
            then("both operations finish without a session and preserve recoverable PCM") {
                listOf("cancel", "close").forEach { operation ->
                    withTempDir("quick-capture-recorder-$operation") { dir ->
                        val backend = FakeRecordingBackend(pcm)
                        backend.closeRelease = CompletableDeferred()
                        val recorder: CaptureRecorder = CaptureRecorderRuntime(dir, enabledRegistry(), backend)
                        val noteId = CaptureId("$operation-note")
                        val started = recording(recorder.start(noteId))

                        val pending = async(start = CoroutineStart.UNDISPATCHED) {
                            if (operation == "cancel") recorder.cancel(started.id) else recorder.close()
                        }
                        backend.closeEntered.await()
                        recorder.session.value?.state shouldBe RecordingState.Finalizing
                        backend.closeRelease?.complete(Unit)
                        pending.await()

                        recorder.session.value shouldBe null
                        recorder.session.value?.state shouldBe null
                        pcmFile(dir, noteId, started.id).readBytes().toList() shouldBe pcm.toList()
                        wavFile(dir, noteId, started.id).exists() shouldBe false
                    }
                }
            }
        }
    }) {
    private class FakeRecordingBackend(
        private val pcm: ByteArray,
        private val writeDuringStart: Boolean = false,
        private val closeFailure: IOException? = null,
    ) : RecordingBackend {
        var startCalls = 0
            private set
        var closeCalls = 0
            private set
        var startRelease: CompletableDeferred<Unit>? = null
        var closeRelease: CompletableDeferred<Unit>? = null
        val startEntered = CompletableDeferred<Unit>()
        val closeEntered = CompletableDeferred<Unit>()

        override suspend fun start(pcmFile: File): RecordingBackend.Handle {
            startCalls++
            if (writeDuringStart) pcmFile.writeBytes(pcm)
            startEntered.complete(Unit)
            startRelease?.await()
            return Handle(pcmFile)
        }

        private inner class Handle(private val pcmFile: File) : RecordingBackend.Handle {
            override suspend fun close() {
                closeCalls++
                if (!writeDuringStart) pcmFile.writeBytes(pcm)
                closeEntered.complete(Unit)
                closeRelease?.await()
                closeFailure?.let { throw it }
            }
        }
    }
}
