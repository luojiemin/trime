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

class AiCleanupTest :
    BehaviorSpec({
        suspend fun enabledRegistry(): CaptureFeatureRegistry = CaptureFeatureRegistryRuntime().also {
            it.set(CaptureFeatureFlag.QUICK_CAPTURE, true)
            it.set(CaptureFeatureFlag.AI_CLEANUP, true)
        }

        suspend fun withFixture(
            prefix: String,
            rawText: String = "  keep the raw note exactly  ",
            test: suspend (CaptureFixture) -> Unit,
        ) {
            val dir = Files.createTempDirectory(prefix).toFile()
            try {
                val quickCapture: QuickCapture = QuickCaptureRuntime(dir)
                val note = when (val result = quickCapture.saveText(CaptureId.new(), rawText)) {
                    is CaptureResult.Success -> result.value
                    is CaptureResult.Failure -> error("Expected text save success, got ${result.error}")
                }
                val noteFile = File(dir, "capture/v1/notes/${note.id.value}.json")
                val recordingId = RecordingId("cleanup-recording")
                val pcm = File(dir, "capture/v1/audio/${note.id.value}/${recordingId.value}.pcm.tmp")
                checkNotNull(pcm.parentFile).mkdirs()
                pcm.writeBytes(byteArrayOf(0, 0, -1, -1, 1, 0, 0, -128))
                WavFinalizer(dir).finalize(note.id, recordingId)
                val audioFile = File(pcm.parentFile, "${recordingId.value}.wav")
                test(
                    CaptureFixture(
                        dir = dir,
                        note = note,
                        noteFile = noteFile,
                        audioFile = audioFile,
                        noteBytes = noteFile.readBytes(),
                        audioBytes = audioFile.readBytes(),
                    ),
                )
            } finally {
                dir.deleteRecursively()
            }
        }

        fun CaptureFixture.assertRawCaptureUnchanged() {
            note.rawText() shouldBe RawText("  keep the raw note exactly  ")
            note.content.text.cleanup shouldBe StepState.NotRequested
            noteFile.readBytes().toList() shouldBe noteBytes.toList()
            audioFile.readBytes().toList() shouldBe audioBytes.toList()
            QuickCaptureRuntime(dir).notes.value shouldBe listOf(note)
        }

        given("AI cleanup is effectively disabled") {
            then("an explicit call rejects before the safety gate or provider and preserves raw files") {
                withFixture("quick-capture-cleanup-disabled") { fixture ->
                    val registry = CaptureFeatureRegistryRuntime().also {
                        it.set(CaptureFeatureFlag.AI_CLEANUP, true)
                    }
                    val provider = FakeCleanupProvider()
                    val gate = RecordingSafetyGate()
                    val cleanup: AiCleanup = AiCleanupRuntime(registry, provider, gate)

                    cleanup.clean(fixture.note) shouldBe CaptureResult.Failure(
                        FeatureDisabled(CaptureFeatureFlag.AI_CLEANUP),
                    )

                    provider.requests shouldBe emptyList()
                    gate.calls shouldBe 0
                    cleanup.states.value shouldBe emptyMap()
                    fixture.assertRawCaptureUnchanged()
                }
            }
        }

        given("the privacy gate denies a locked or sensitive context") {
            then("cleanup exposes the matching failure with zero provider calls and unchanged raw files") {
                listOf(
                    CleanupSafetyDecision.DeviceLocked to DeviceLockedOrDirectBoot,
                    CleanupSafetyDecision.SensitiveContext to SensitiveContextBlocked,
                ).forEach { (decision, expectedError) ->
                    withFixture("quick-capture-cleanup-privacy-$decision") { fixture ->
                        val provider = FakeCleanupProvider()
                        val cleanup: AiCleanup = AiCleanupRuntime(
                            enabledRegistry(),
                            provider,
                            RecordingSafetyGate(decision),
                        )

                        cleanup.clean(fixture.note) shouldBe CaptureResult.Failure(expectedError)

                        cleanup.states.value[fixture.note.id] shouldBe AiCleanupState.Failed(expectedError)
                        provider.requests shouldBe emptyList()
                        fixture.assertRawCaptureUnchanged()
                    }
                }
            }
        }

        given("an explicit cleanup call with an enabled feature and allowed context") {
            then("Running then Ready exposes the provider and cleaned text while the provider receives only raw text") {
                withFixture("quick-capture-cleanup-ready") { fixture ->
                    val provider = FakeCleanupProvider(cleanedText = "cleaned note").apply { gateNextCall() }
                    val cleanup: AiCleanup = AiCleanupRuntime(
                        enabledRegistry(),
                        provider,
                        RecordingSafetyGate(),
                    )

                    val pending = async(start = CoroutineStart.UNDISPATCHED) { cleanup.clean(fixture.note) }
                    provider.entered?.await()

                    cleanup.states.value[fixture.note.id] shouldBe AiCleanupState.Running(provider.identity)
                    provider.requests shouldBe listOf(fixture.note.rawText())

                    provider.proceed?.complete(Unit)
                    val ready = AiCleanupState.Ready(provider.identity, CleanedText("cleaned note"))
                    pending.await() shouldBe CaptureResult.Success(ready)
                    cleanup.states.value[fixture.note.id] shouldBe ready
                    fixture.assertRawCaptureUnchanged()
                }
            }
        }

        given("a provider returns blank text") {
            then("Failed preserves byte-identical raw text, durable JSON, audio, and raw export") {
                withFixture("quick-capture-cleanup-blank") { fixture ->
                    val provider = FakeCleanupProvider(cleanedText = " \n\t")
                    val cleanup: AiCleanup = AiCleanupRuntime(
                        enabledRegistry(),
                        provider,
                        RecordingSafetyGate(),
                    )

                    cleanup.clean(fixture.note) shouldBe CaptureResult.Failure(AiCleanupBlankResult)

                    cleanup.states.value[fixture.note.id] shouldBe AiCleanupState.Failed(AiCleanupBlankResult)
                    fixture.note.rawText().value shouldBe "  keep the raw note exactly  "
                    fixture.assertRawCaptureUnchanged()
                }
            }
        }

        given("a provider throws") {
            then("Failed isolates the exception and leaves raw capture exportable and byte-identical") {
                withFixture("quick-capture-cleanup-exception") { fixture ->
                    val provider = FakeCleanupProvider().apply {
                        failure = IOException("Injected provider failure")
                    }
                    val cleanup: AiCleanup = AiCleanupRuntime(
                        enabledRegistry(),
                        provider,
                        RecordingSafetyGate(),
                    )

                    cleanup.clean(fixture.note) shouldBe CaptureResult.Failure(AiCleanupFailed)

                    cleanup.states.value[fixture.note.id] shouldBe AiCleanupState.Failed(AiCleanupFailed)
                    fixture.note.rawText().value shouldBe "  keep the raw note exactly  "
                    fixture.assertRawCaptureUnchanged()
                }
            }
        }

        given("a completed cleanup is requested again") {
            then("the cached Ready value is returned without another provider call") {
                withFixture("quick-capture-cleanup-idempotent") { fixture ->
                    val provider = FakeCleanupProvider(cleanedText = "first cleaned text")
                    val cleanup: AiCleanup = AiCleanupRuntime(
                        enabledRegistry(),
                        provider,
                        RecordingSafetyGate(),
                    )
                    val first = cleanup.clean(fixture.note)
                    provider.cleanedText = "second cleaned text"

                    val second = cleanup.clean(fixture.note)

                    second shouldBe first
                    provider.requests shouldBe listOf(fixture.note.rawText())
                    cleanup.states.value[fixture.note.id] shouldBe AiCleanupState.Ready(
                        provider.identity,
                        CleanedText("first cleaned text"),
                    )
                    fixture.assertRawCaptureUnchanged()
                }
            }
        }

        given("a note ID is reused with different raw text after deletion") {
            then("cleanup calls the provider for the new raw text instead of returning the old Ready value") {
                val dir = Files.createTempDirectory("quick-capture-cleanup-reused-id").toFile()
                try {
                    val quickCapture: QuickCapture = QuickCaptureRuntime(dir)
                    val provider = FakeCleanupProvider(cleanedText = "cleaned note A")
                    val cleanup: AiCleanup = AiCleanupRuntime(
                        enabledRegistry(),
                        provider,
                        RecordingSafetyGate(),
                    )
                    val noteId = CaptureId.new()
                    val noteA = quickCapture.saveText(noteId, "raw note A")
                    check(noteA is CaptureResult.Success)

                    cleanup.clean(noteA.value) shouldBe CaptureResult.Success(
                        AiCleanupState.Ready(provider.identity, CleanedText("cleaned note A")),
                    )
                    quickCapture.deleteNote(noteId) shouldBe CaptureResult.Success(Unit)
                    val noteB = quickCapture.saveText(noteId, "raw note B")
                    check(noteB is CaptureResult.Success)
                    provider.cleanedText = "cleaned note B"

                    cleanup.clean(noteB.value) shouldBe CaptureResult.Success(
                        AiCleanupState.Ready(provider.identity, CleanedText("cleaned note B")),
                    )

                    provider.requests shouldBe listOf(RawText("raw note A"), RawText("raw note B"))
                    cleanup.states.value[noteId] shouldBe AiCleanupState.Ready(
                        provider.identity,
                        CleanedText("cleaned note B"),
                    )
                } finally {
                    dir.deleteRecursively()
                }
            }
        }

        given("AI cleanup is disabled while its provider call is in flight") {
            then("the stale feature token rejects the late result and preserves every raw byte") {
                withFixture("quick-capture-cleanup-late-disable") { fixture ->
                    val registry = enabledRegistry()
                    val provider = FakeCleanupProvider(cleanedText = "late cleaned text").apply { gateNextCall() }
                    val cleanup: AiCleanup = AiCleanupRuntime(registry, provider, RecordingSafetyGate())

                    val pending = async(start = CoroutineStart.UNDISPATCHED) { cleanup.clean(fixture.note) }
                    provider.entered?.await()
                    registry.set(CaptureFeatureFlag.AI_CLEANUP, false)
                    provider.proceed?.complete(Unit)

                    pending.await() shouldBe CaptureResult.Failure(
                        FeatureDisabled(CaptureFeatureFlag.AI_CLEANUP),
                    )
                    cleanup.states.value[fixture.note.id] shouldBe AiCleanupState.Failed(
                        FeatureDisabled(CaptureFeatureFlag.AI_CLEANUP),
                    )
                    fixture.assertRawCaptureUnchanged()
                }
            }
        }

        given("a cleanup runtime exists before a local text save") {
            then("construction and saveText do not schedule or invoke cleanup") {
                val dir = Files.createTempDirectory("quick-capture-cleanup-explicit-only").toFile()
                try {
                    val provider = FakeCleanupProvider()
                    val cleanup: AiCleanup = AiCleanupRuntime(
                        enabledRegistry(),
                        provider,
                        RecordingSafetyGate(),
                    )
                    val quickCapture: QuickCapture = QuickCaptureRuntime(dir)

                    val saved = quickCapture.saveText(CaptureId.new(), "local only")

                    check(saved is CaptureResult.Success)
                    provider.requests shouldBe emptyList()
                    cleanup.states.value shouldBe emptyMap()
                } finally {
                    dir.deleteRecursively()
                }
            }
        }
    })

private data class CaptureFixture(
    val dir: File,
    val note: CaptureNote,
    val noteFile: File,
    val audioFile: File,
    val noteBytes: ByteArray,
    val audioBytes: ByteArray,
)

private class FakeCleanupProvider(
    var cleanedText: String = "cleaned text",
) : CleanupProvider {
    override val identity = CleanupProviderIdentity("fake-provider")
    val requests = mutableListOf<RawText>()
    var failure: Exception? = null
    var entered: CompletableDeferred<Unit>? = null
        private set
    var proceed: CompletableDeferred<Unit>? = null
        private set

    fun gateNextCall() {
        entered = CompletableDeferred()
        proceed = CompletableDeferred()
    }

    override suspend fun clean(text: RawText): String {
        requests += text
        entered?.complete(Unit)
        proceed?.await()
        failure?.let { throw it }
        return cleanedText
    }
}

private class RecordingSafetyGate(
    private val decision: CleanupSafetyDecision = CleanupSafetyDecision.Allowed,
) : CleanupSafetyGate {
    var calls = 0
        private set

    override fun check(): CleanupSafetyDecision {
        calls++
        return decision
    }
}
