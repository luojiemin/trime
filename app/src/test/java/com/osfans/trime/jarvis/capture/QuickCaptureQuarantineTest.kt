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

class QuickCaptureQuarantineTest :
    BehaviorSpec({
        given("a malformed note beside valid notes") {
            then("valid notes load, malformed bytes are quarantined, and new text still saves and reloads") {
                val dir = Files.createTempDirectory("quick-capture-quarantine").toFile()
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
                    val first = save(runtime, CaptureId.new(), "first valid note")
                    val malformedId = CaptureId.new()
                    save(runtime, malformedId, "this note will be malformed")
                    val second = save(runtime, CaptureId.new(), "second valid note")

                    val notesDir = File(dir, "capture/v1/notes")
                    val validBytes = listOf(first, second).associate { note ->
                        note.id to File(notesDir, "${note.id.value}.json").readBytes().toList()
                    }
                    val malformedFile = File(notesDir, "${malformedId.value}.json")
                    val malformedBytes = byteArrayOf(0x7b, 0x22, 0x62, 0x61, 0x64, 0x22, 0x3a, 0xc3.toByte(), 0x28, 0x7d)
                    malformedFile.writeBytes(malformedBytes)

                    val recovered: QuickCapture = QuickCaptureRuntime(dir, clock)

                    recovered.notes.value shouldBe listOf(second, first)
                    malformedFile.exists() shouldBe false
                    val quarantinedFiles = File(dir, "capture/v1/quarantine").listFiles().orEmpty().filter { it.isFile }
                    quarantinedFiles.size shouldBe 1
                    quarantinedFiles.single().readBytes().toList() shouldBe malformedBytes.toList()
                    validBytes.forEach { (id, expectedBytes) ->
                        File(notesDir, "${id.value}.json").readBytes().toList() shouldBe expectedBytes
                    }

                    val added = save(recovered, CaptureId.new(), "new note after recovery")
                    QuickCaptureRuntime(dir, clock).notes.value shouldBe listOf(added, second, first)
                    validBytes.forEach { (id, expectedBytes) ->
                        File(notesDir, "${id.value}.json").readBytes().toList() shouldBe expectedBytes
                    }
                } finally {
                    dir.deleteRecursively()
                }
            }
        }
    })
