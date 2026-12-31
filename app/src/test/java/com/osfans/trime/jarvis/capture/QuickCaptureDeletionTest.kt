/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.jarvis.capture

import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import java.time.Instant

class QuickCaptureDeletionTest :
    BehaviorSpec({
        given("two durable notes") {
            then("deleting one note preserves the other note and repeated deletion converges") {
                val dir = Files.createTempDirectory("quick-capture-delete-one").toFile()
                try {
                    var currentTime = Instant.parse("2026-12-31T00:00:00Z")
                    val clock = {
                        currentTime.also { currentTime = currentTime.plusSeconds(1) }
                    }

                    fun save(runtime: QuickCapture, id: CaptureId, text: String): CaptureNote = when (val result = runBlocking { runtime.saveText(id, text) }) {
                        is CaptureResult.Success -> result.value
                        is CaptureResult.Failure -> error("Expected local save success, got ${result.error}")
                    }

                    val runtime: QuickCapture = QuickCaptureRuntime(dir, clock)
                    val deleted = save(runtime, CaptureId.new(), "delete this note")
                    val retained = save(runtime, CaptureId.new(), "retain this note")
                    val notesDir = File(dir, "capture/v1/notes")
                    val deletedFile = File(notesDir, "${deleted.id.value}.json")
                    val retainedFile = File(notesDir, "${retained.id.value}.json")
                    val retainedBytes = retainedFile.readBytes().toList()

                    runtime.notes.value shouldBe listOf(deleted, retained)
                    QuickCaptureRuntime(dir, clock).notes.value shouldBe listOf(retained, deleted)

                    runBlocking { runtime.deleteNote(deleted.id) } shouldBe CaptureResult.Success(Unit)

                    runtime.notes.value shouldBe listOf(retained)
                    deletedFile.exists() shouldBe false
                    retainedFile.readBytes().toList() shouldBe retainedBytes

                    val reloaded: QuickCapture = QuickCaptureRuntime(dir, clock)
                    reloaded.notes.value shouldBe listOf(retained)
                    retainedFile.readBytes().toList() shouldBe retainedBytes

                    runBlocking { reloaded.deleteNote(deleted.id) } shouldBe CaptureResult.Success(Unit)

                    reloaded.notes.value shouldBe listOf(retained)
                    QuickCaptureRuntime(dir, clock).notes.value shouldBe listOf(retained)
                    retainedFile.readBytes().toList() shouldBe retainedBytes
                } finally {
                    dir.deleteRecursively()
                }
            }
        }

        given("capture notes, quarantine, and unrelated application files") {
            then("clearAll deletes only the capture root") {
                val dir = Files.createTempDirectory("quick-capture-clear-all").toFile()
                try {
                    var currentTime = Instant.parse("2026-12-31T00:00:00Z")
                    val clock = {
                        currentTime.also { currentTime = currentTime.plusSeconds(1) }
                    }

                    fun save(runtime: QuickCapture, id: CaptureId, text: String): CaptureNote = when (val result = runBlocking { runtime.saveText(id, text) }) {
                        is CaptureResult.Success -> result.value
                        is CaptureResult.Failure -> error("Expected local save success, got ${result.error}")
                    }

                    val runtime: QuickCapture = QuickCaptureRuntime(dir, clock)
                    val valid = save(runtime, CaptureId.new(), "valid capture")
                    val malformed = save(runtime, CaptureId.new(), "capture to quarantine")
                    val malformedFile = File(dir, "capture/v1/notes/${malformed.id.value}.json")
                    malformedFile.writeBytes(byteArrayOf(0x7b, 0x22, 0x62, 0x61, 0x64, 0x22, 0x7d))

                    val recovered: QuickCapture = QuickCaptureRuntime(dir, clock)
                    recovered.notes.value shouldBe listOf(valid)
                    File(dir, "capture/v1/quarantine").listFiles().orEmpty().count { it.isFile } shouldBe 1

                    val historyBytes = "private AI history".toByteArray()
                    val vocabBytes = "private vocabulary".toByteArray()
                    val historyFile = File(dir, "ai_history/history.json").apply {
                        parentFile?.mkdirs()
                        writeBytes(historyBytes)
                    }
                    val vocabFile = File(dir, "vocab/words.json").apply {
                        parentFile?.mkdirs()
                        writeBytes(vocabBytes)
                    }
                    val captureRoot = File(dir, "capture/v1")

                    runBlocking { recovered.clearAll() } shouldBe CaptureResult.Success(Unit)

                    recovered.notes.value shouldBe emptyList()
                    captureRoot.exists() shouldBe false
                    historyFile.readBytes().toList() shouldBe historyBytes.toList()
                    vocabFile.readBytes().toList() shouldBe vocabBytes.toList()

                    val reloaded: QuickCapture = QuickCaptureRuntime(dir, clock)
                    reloaded.notes.value shouldBe emptyList()
                    runBlocking { reloaded.clearAll() } shouldBe CaptureResult.Success(Unit)
                    historyFile.readBytes().toList() shouldBe historyBytes.toList()
                    vocabFile.readBytes().toList() shouldBe vocabBytes.toList()
                } finally {
                    dir.deleteRecursively()
                }
            }
        }
    })
