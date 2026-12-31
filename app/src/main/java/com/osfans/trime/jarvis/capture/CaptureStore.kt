/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.jarvis.capture

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant

internal interface CaptureStore {
    fun loadNotes(): List<CaptureNote>
    fun save(note: CaptureNote)
    fun delete(noteId: CaptureId)
    fun clearAll()
}

internal class FileCaptureStore(filesDir: File) : CaptureStore {
    @Serializable
    private data class StoredNote(
        val schemaVersion: Int = 1,
        val id: String,
        val createdAt: String,
        val rawText: String,
    )

    private val captureRoot = File(filesDir, "capture/v1")
    private val notesDir = File(captureRoot, "notes")
    private val quarantineDir = File(captureRoot, "quarantine")
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    override fun loadNotes(): List<CaptureNote> = notesDir.listFiles()
        ?.filter { it.isFile && it.extension == "json" }
        ?.mapNotNull { file ->
            try {
                json.decodeFromString(StoredNote.serializer(), file.readText(Charsets.UTF_8)).toNote()
            } catch (_: Exception) {
                quarantine(file)
                null
            }
        }
        ?.sortedByDescending(CaptureNote::createdAt)
        .orEmpty()

    override fun save(note: CaptureNote) {
        check(notesDir.isDirectory || notesDir.mkdirs()) { "Cannot create capture store" }
        val target = File(notesDir, "${note.id.value}.json")
        val temporary = File(notesDir, "${note.id.value}.json.tmp")
        val bytes = json.encodeToString(
            StoredNote.serializer(),
            StoredNote(
                id = note.id.value,
                createdAt = note.createdAt.toString(),
                rawText = note.rawText().value,
            ),
        ).toByteArray(Charsets.UTF_8)
        FileOutputStream(temporary).use { output ->
            output.write(bytes)
            output.fd.sync()
        }
        Files.move(
            temporary.toPath(),
            target.toPath(),
            StandardCopyOption.ATOMIC_MOVE,
            StandardCopyOption.REPLACE_EXISTING,
        )
    }

    override fun delete(noteId: CaptureId) {
        Files.deleteIfExists(File(notesDir, "${noteId.value}.json").toPath())
    }

    override fun clearAll() {
        if (captureRoot.exists()) {
            check(captureRoot.deleteRecursively()) { "Cannot clear capture store" }
        }
    }

    private fun quarantine(file: File) {
        check(quarantineDir.isDirectory || quarantineDir.mkdirs()) { "Cannot create capture quarantine" }
        Files.move(
            file.toPath(),
            File(quarantineDir, file.name).toPath(),
            StandardCopyOption.ATOMIC_MOVE,
        )
    }

    private fun StoredNote.toNote(): CaptureNote = CaptureNote(
        id = CaptureId(id),
        createdAt = Instant.parse(createdAt),
        content = CaptureContent.Text(
            CleanableText(RawText(rawText), StepState.NotRequested),
        ),
        export = StepState.NotRequested,
    )
}
