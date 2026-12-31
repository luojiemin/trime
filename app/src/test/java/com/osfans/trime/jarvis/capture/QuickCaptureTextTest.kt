/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.jarvis.capture

import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.time.Instant

class QuickCaptureTextTest :
    BehaviorSpec({
        given("text capture with no AI, ASR, or Vault adapter") {
            then("save returns after durable local commit and a new runtime reloads the note") {
                val dir = Files.createTempDirectory("quick-capture-text-restart").toFile()
                try {
                    val id = CaptureId.new()
                    val text = "把临时想法放到每日笔记"
                    val runtime: QuickCapture = QuickCaptureRuntime(dir)

                    val saved = runBlocking { runtime.saveText(id, text) }
                    val note = when (val result = saved) {
                        is CaptureResult.Success -> result.value
                        is CaptureResult.Failure -> error("Expected local save success, got ${result.error}")
                    }

                    note.id shouldBe id
                    note.rawText() shouldBe RawText(text)
                    note.content shouldBe CaptureContent.Text(
                        CleanableText(RawText(text), StepState.NotRequested),
                    )
                    note.export shouldBe StepState.NotRequested
                    runtime.notes.value shouldBe listOf(note)

                    val reloaded: QuickCapture = QuickCaptureRuntime(dir)
                    reloaded.notes.value shouldBe listOf(note)
                } finally {
                    dir.deleteRecursively()
                }
            }

            then("same ID and same text returns the existing note without a duplicate") {
                val dir = Files.createTempDirectory("quick-capture-text-idempotent").toFile()
                try {
                    var currentTime = Instant.parse("2026-12-31T00:00:00Z")
                    val id = CaptureId.new()
                    val firstRuntime: QuickCapture = QuickCaptureRuntime(dir) { currentTime }
                    val first = when (val result = runBlocking { firstRuntime.saveText(id, "same text") }) {
                        is CaptureResult.Success -> result.value
                        is CaptureResult.Failure -> error("Expected local save success, got ${result.error}")
                    }

                    currentTime = currentTime.plusSeconds(1)
                    val reloaded: QuickCapture = QuickCaptureRuntime(dir) { currentTime }
                    val second = runBlocking { reloaded.saveText(id, "same text") }

                    second shouldBe CaptureResult.Success(first)
                    reloaded.notes.value shouldBe listOf(first)
                    QuickCaptureRuntime(dir).notes.value shouldBe listOf(first)
                } finally {
                    dir.deleteRecursively()
                }
            }

            then("same ID and different text returns IdConflict and preserves the original") {
                val dir = Files.createTempDirectory("quick-capture-text-conflict").toFile()
                try {
                    val id = CaptureId.new()
                    val runtime: QuickCapture = QuickCaptureRuntime(dir)
                    val original = when (val result = runBlocking { runtime.saveText(id, "original text") }) {
                        is CaptureResult.Success -> result.value
                        is CaptureResult.Failure -> error("Expected local save success, got ${result.error}")
                    }

                    val conflict = runBlocking { runtime.saveText(id, "different text") }

                    conflict shouldBe CaptureResult.Failure(CaptureError.IdConflict)
                    runtime.notes.value shouldBe listOf(original)
                    QuickCaptureRuntime(dir).notes.value shouldBe listOf(original)
                } finally {
                    dir.deleteRecursively()
                }
            }

            then("blank input returns BlankText and preserves existing content") {
                val dir = Files.createTempDirectory("quick-capture-text-blank").toFile()
                try {
                    val id = CaptureId.new()
                    val runtime: QuickCapture = QuickCaptureRuntime(dir)
                    val original = when (val result = runBlocking { runtime.saveText(id, "keep this text") }) {
                        is CaptureResult.Success -> result.value
                        is CaptureResult.Failure -> error("Expected local save success, got ${result.error}")
                    }

                    val blank = runBlocking { runtime.saveText(id, " \n\t") }

                    blank shouldBe CaptureResult.Failure(CaptureError.BlankText)
                    runtime.notes.value shouldBe listOf(original)
                    QuickCaptureRuntime(dir).notes.value shouldBe listOf(original)
                } finally {
                    dir.deleteRecursively()
                }
            }
        }
    })
