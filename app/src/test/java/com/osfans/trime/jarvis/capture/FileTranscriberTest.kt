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
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest

class FileTranscriberTest :
    BehaviorSpec({
        val captureId = CaptureId("transcription-capture")
        val recordingId = RecordingId("transcription-recording")

        fun sampleAt(index: Int): Short = (index % 32_767).toShort()

        fun publishWav(filesDir: File, sampleCount: Int): Pair<File, AudioArtifact> {
            val pcm = File(
                filesDir,
                "capture/v1/audio/${captureId.value}/${recordingId.value}.pcm.tmp",
            )
            val audioDir = checkNotNull(pcm.parentFile)
            check(audioDir.isDirectory || audioDir.mkdirs())
            FileOutputStream(pcm).use { output ->
                val buffer = ByteArray(32_000)
                var nextSample = 0
                while (nextSample < sampleCount) {
                    val count = minOf(16_000, sampleCount - nextSample)
                    for (index in 0 until count) {
                        val sample = sampleAt(nextSample + index).toInt()
                        buffer[index * 2] = (sample and 0xff).toByte()
                        buffer[index * 2 + 1] = ((sample shr 8) and 0xff).toByte()
                    }
                    output.write(buffer, 0, count * 2)
                    nextSample += count
                }
            }
            val artifact = WavFinalizer(filesDir).finalize(captureId, recordingId)
            return File(audioDir, "${recordingId.value}.wav") to artifact
        }

        fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().buffered().use { input ->
                val buffer = ByteArray(8192)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        suspend fun enabledRegistry(): CaptureFeatureRegistry = CaptureFeatureRegistryRuntime().also {
            it.set(CaptureFeatureFlag.QUICK_CAPTURE, true)
            it.set(CaptureFeatureFlag.LOCAL_TRANSCRIPTION, true)
        }

        suspend fun withTempDir(prefix: String, test: suspend (File) -> Unit) {
            val dir = Files.createTempDirectory(prefix).toFile()
            try {
                test(dir)
            } finally {
                dir.deleteRecursively()
            }
        }

        fun transcript(result: CaptureResult<Transcript>): Transcript = when (result) {
            is CaptureResult.Success -> result.value
            is CaptureResult.Failure -> error("Expected transcription success, got ${result.error}")
        }

        given("local transcription is effectively disabled") {
            then("transcription rejects a published WAV before the engine or scheduler is called") {
                withTempDir("quick-capture-transcription-disabled") { dir ->
                    val (wav, artifact) = publishWav(dir, 16_000)
                    val before = sha256(wav)
                    val engine = FakeAsrEngine()
                    val scheduler = FakeTranscriptionScheduler()
                    val registry = CaptureFeatureRegistryRuntime().also {
                        it.set(CaptureFeatureFlag.LOCAL_TRANSCRIPTION, true)
                    }
                    val transcriber: FileTranscriber = FileTranscriberRuntime(dir, registry, engine, scheduler)

                    val result = transcriber.transcribe(captureId, artifact)

                    result shouldBe CaptureResult.Failure(
                        FeatureDisabled(CaptureFeatureFlag.LOCAL_TRANSCRIPTION),
                    )
                    engine.transcribeCalls shouldBe 0
                    scheduler.tasks shouldBe emptyList()
                    transcriber.states.value shouldBe emptyMap()
                    sha256(wav) shouldBe before
                }
            }
        }

        given("the published WAV digest does not match its artifact") {
            then("transcription rejects it before decoding and leaves every WAV byte unchanged") {
                withTempDir("quick-capture-transcription-checksum") { dir ->
                    val (wav, artifact) = publishWav(dir, 16_000)
                    val before = wav.readBytes().toList()
                    val engine = FakeAsrEngine()
                    val scheduler = FakeTranscriptionScheduler()
                    val transcriber: FileTranscriber = FileTranscriberRuntime(
                        dir,
                        enabledRegistry(),
                        engine,
                        scheduler,
                    )

                    val result = transcriber.transcribe(
                        captureId,
                        artifact.copy(sha256 = "00".repeat(32)),
                    )

                    result shouldBe CaptureResult.Failure(TranscriptionAudioIntegrityFailed)
                    transcriber.states.value[recordingId] shouldBe
                        TranscriptionState.Failed(TranscriptionAudioIntegrityFailed)
                    engine.transcribeCalls shouldBe 0
                    wav.readBytes().toList() shouldBe before
                    checkNotNull(wav.parentFile).listFiles().orEmpty().count { it.extension == "wav" } shouldBe 1
                }
            }
        }

        given("a published 55 second PCM16 mono WAV") {
            then("the engine receives ordered 25, 25, and 5 second chunks and completion is idempotent") {
                withTempDir("quick-capture-transcription-segments") { dir ->
                    val (wav, artifact) = publishWav(dir, 55 * 16_000)
                    val before = sha256(wav)
                    val engine = FakeAsrEngine()
                    val scheduler = FakeTranscriptionScheduler()
                    val transcriber: FileTranscriber = FileTranscriberRuntime(
                        dir,
                        enabledRegistry(),
                        engine,
                        scheduler,
                    )

                    val first = transcript(transcriber.transcribe(captureId, artifact))

                    first shouldBe Transcript(
                        recordingId,
                        "segment-0\nsegment-1\nsegment-2",
                    )
                    engine.chunks.map { it.size } shouldBe listOf(400_000, 400_000, 80_000)
                    engine.chunks[0][0] shouldBe sampleAt(0)
                    engine.chunks[0][1] shouldBe sampleAt(1)
                    engine.chunks[1][0] shouldBe sampleAt(400_000)
                    engine.chunks[2][0] shouldBe sampleAt(800_000)
                    engine.chunks[2][79_999] shouldBe sampleAt(879_999)
                    transcriber.states.value[recordingId] shouldBe TranscriptionState.Ready(first)
                    scheduler.tasks.map { it.delayMillis } shouldBe listOf(120_000L)
                    sha256(wav) shouldBe before

                    val second = transcriber.transcribe(captureId, artifact)

                    second shouldBe CaptureResult.Success(first)
                    engine.transcribeCalls shouldBe 3
                    transcriber.states.value[recordingId] shouldBe TranscriptionState.Ready(first)
                    sha256(wav) shouldBe before
                    checkNotNull(wav.parentFile).listFiles().orEmpty().count { it.extension == "wav" } shouldBe 1
                }
            }
        }

        given("a segment engine failure") {
            then("Failed is visible and a later retry succeeds without rewriting or duplicating the WAV") {
                withTempDir("quick-capture-transcription-retry") { dir ->
                    val (wav, artifact) = publishWav(dir, 26 * 16_000)
                    val before = wav.readBytes().toList()
                    val engine = FakeAsrEngine().apply { failuresRemaining = 1 }
                    val transcriber: FileTranscriber = FileTranscriberRuntime(
                        dir,
                        enabledRegistry(),
                        engine,
                        FakeTranscriptionScheduler(),
                    )

                    val failed = transcriber.transcribe(captureId, artifact)

                    failed shouldBe CaptureResult.Failure(TranscriptionEngineFailed)
                    transcriber.states.value[recordingId] shouldBe
                        TranscriptionState.Failed(TranscriptionEngineFailed)
                    engine.transcribeCalls shouldBe 1
                    wav.readBytes().toList() shouldBe before

                    val recovered = transcript(transcriber.transcribe(captureId, artifact))

                    recovered shouldBe Transcript(recordingId, "segment-1\nsegment-2")
                    transcriber.states.value[recordingId] shouldBe TranscriptionState.Ready(recovered)
                    engine.transcribeCalls shouldBe 3
                    wav.readBytes().toList() shouldBe before
                    checkNotNull(wav.parentFile).listFiles().orEmpty().count { it.extension == "wav" } shouldBe 1
                }
            }
        }

        given("a transcription failure beside an existing QuickCapture text note") {
            then("the in-memory and durable text remain byte-identical") {
                withTempDir("quick-capture-transcription-isolation") { dir ->
                    val quickCapture: QuickCapture = QuickCaptureRuntime(dir)
                    val note = when (val result = quickCapture.saveText(captureId, "keep this text")) {
                        is CaptureResult.Success -> result.value
                        is CaptureResult.Failure -> error("Expected text save success, got ${result.error}")
                    }
                    val noteFile = File(dir, "capture/v1/notes/${captureId.value}.json")
                    val noteBytes = noteFile.readBytes().toList()
                    val (wav, artifact) = publishWav(dir, 16_000)
                    val wavBytes = wav.readBytes().toList()
                    val engine = FakeAsrEngine().apply { failuresRemaining = Int.MAX_VALUE }
                    val transcriber: FileTranscriber = FileTranscriberRuntime(
                        dir,
                        enabledRegistry(),
                        engine,
                        FakeTranscriptionScheduler(),
                    )

                    transcriber.transcribe(captureId, artifact) shouldBe
                        CaptureResult.Failure(TranscriptionEngineFailed)

                    quickCapture.notes.value shouldBe listOf(note)
                    QuickCaptureRuntime(dir).notes.value shouldBe listOf(note)
                    noteFile.readBytes().toList() shouldBe noteBytes
                    wav.readBytes().toList() shouldBe wavBytes
                }
            }
        }

        given("a completed transcription with no later activity") {
            then("one one-shot callback releases the local engine at exactly 120 seconds") {
                withTempDir("quick-capture-transcription-idle") { dir ->
                    val (_, artifact) = publishWav(dir, 16_000)
                    val engine = FakeAsrEngine()
                    val scheduler = FakeTranscriptionScheduler()
                    val transcriber: FileTranscriber = FileTranscriberRuntime(
                        dir,
                        enabledRegistry(),
                        engine,
                        scheduler,
                    )

                    transcript(transcriber.transcribe(captureId, artifact))

                    engine.releaseCalls shouldBe 0
                    scheduler.tasks.size shouldBe 1
                    scheduler.tasks.single().delayMillis shouldBe 120_000L
                    scheduler.fire(0)
                    engine.releaseCalls shouldBe 1
                    scheduler.fire(0)
                    engine.releaseCalls shouldBe 1
                }
            }
        }

        given("a scheduled idle callback after close") {
            then("close cancels and invalidates the callback so the engine is released only once") {
                withTempDir("quick-capture-transcription-close") { dir ->
                    val (_, artifact) = publishWav(dir, 16_000)
                    val engine = FakeAsrEngine()
                    val scheduler = FakeTranscriptionScheduler()
                    val transcriber: FileTranscriber = FileTranscriberRuntime(
                        dir,
                        enabledRegistry(),
                        engine,
                        scheduler,
                    )
                    transcript(transcriber.transcribe(captureId, artifact))

                    transcriber.close()
                    scheduler.fire(0, evenIfCancelled = true)

                    scheduler.tasks.single().cancelled shouldBe true
                    engine.releaseCalls shouldBe 1
                    transcriber.transcribe(captureId, artifact) shouldBe
                        CaptureResult.Failure(TranscriptionClosed)
                    engine.transcribeCalls shouldBe 1
                }
            }
        }

        given("an engine callback that completes after local transcription is disabled") {
            then("its stale token rejects Ready and does not schedule more local work") {
                withTempDir("quick-capture-transcription-late-disable") { dir ->
                    val (wav, artifact) = publishWav(dir, 16_000)
                    val before = sha256(wav)
                    val engine = FakeAsrEngine().apply { gateNextCall() }
                    val scheduler = FakeTranscriptionScheduler()
                    val registry = enabledRegistry()
                    val transcriber: FileTranscriber = FileTranscriberRuntime(dir, registry, engine, scheduler)

                    val pending = async(start = CoroutineStart.UNDISPATCHED) {
                        transcriber.transcribe(captureId, artifact)
                    }
                    engine.entered?.await()
                    registry.set(CaptureFeatureFlag.LOCAL_TRANSCRIPTION, false)
                    engine.proceed?.complete(Unit)

                    pending.await() shouldBe CaptureResult.Failure(
                        FeatureDisabled(CaptureFeatureFlag.LOCAL_TRANSCRIPTION),
                    )
                    transcriber.states.value[recordingId] shouldBe TranscriptionState.Failed(
                        FeatureDisabled(CaptureFeatureFlag.LOCAL_TRANSCRIPTION),
                    )
                    scheduler.tasks shouldBe emptyList()
                    sha256(wav) shouldBe before
                }
            }
        }
    })

private class FakeAsrEngine : LocalAsrSegmentEngine {
    val chunks = mutableListOf<ShortArray>()
    var transcribeCalls = 0
        private set
    var releaseCalls = 0
        private set
    var failuresRemaining = 0
    var entered: CompletableDeferred<Unit>? = null
        private set
    var proceed: CompletableDeferred<Unit>? = null
        private set

    fun gateNextCall() {
        entered = CompletableDeferred()
        proceed = CompletableDeferred()
    }

    override suspend fun transcribe(samples: ShortArray): String {
        transcribeCalls++
        chunks += samples.copyOf()
        entered?.complete(Unit)
        proceed?.await()
        if (failuresRemaining > 0) {
            failuresRemaining--
            throw IOException("Injected local ASR failure")
        }
        return "segment-${transcribeCalls - 1}"
    }

    override fun release() {
        releaseCalls++
    }
}

private class FakeTranscriptionScheduler : TranscriptionScheduler {
    data class Task(
        val delayMillis: Long,
        val callback: () -> Unit,
        var cancelled: Boolean = false,
        var fired: Boolean = false,
    )

    val tasks = mutableListOf<Task>()

    override fun schedule(delayMillis: Long, callback: () -> Unit): TranscriptionScheduler.Handle {
        val task = Task(delayMillis, callback)
        tasks += task
        return object : TranscriptionScheduler.Handle {
            override fun cancel() {
                task.cancelled = true
            }
        }
    }

    fun fire(index: Int, evenIfCancelled: Boolean = false) {
        val task = tasks[index]
        if (task.fired || (task.cancelled && !evenIfCancelled)) return
        task.fired = true
        task.callback()
    }
}
