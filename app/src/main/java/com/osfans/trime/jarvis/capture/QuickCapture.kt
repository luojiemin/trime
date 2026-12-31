/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.jarvis.capture

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.time.Instant

interface QuickCapture {
    val notes: StateFlow<List<CaptureNote>>

    suspend fun saveText(noteId: CaptureId, text: String): CaptureResult<CaptureNote>

    suspend fun deleteNote(noteId: CaptureId): CaptureResult<Unit>

    suspend fun clearAll(): CaptureResult<Unit>
}

internal class QuickCaptureRuntime(
    filesDir: File,
    private val now: () -> Instant = Instant::now,
) : QuickCapture {
    private val store: CaptureStore = FileCaptureStore(filesDir)
    private val writer = Mutex()
    private val mutableNotes = MutableStateFlow(store.loadNotes())

    override val notes: StateFlow<List<CaptureNote>> = mutableNotes

    override suspend fun saveText(noteId: CaptureId, text: String): CaptureResult<CaptureNote> = writer.withLock {
        if (text.isBlank()) {
            return@withLock CaptureResult.Failure(CaptureError.BlankText)
        }
        mutableNotes.value.firstOrNull { it.id == noteId }?.let { existing ->
            return@withLock if (existing.rawText().value == text) {
                CaptureResult.Success(existing)
            } else {
                CaptureResult.Failure(CaptureError.IdConflict)
            }
        }
        val note = CaptureNote(
            id = noteId,
            createdAt = now(),
            content = CaptureContent.Text(
                CleanableText(RawText(text), StepState.NotRequested),
            ),
            export = StepState.NotRequested,
        )
        store.save(note)
        mutableNotes.value = mutableNotes.value + note
        CaptureResult.Success(note)
    }

    override suspend fun deleteNote(noteId: CaptureId): CaptureResult<Unit> = writer.withLock {
        store.delete(noteId)
        mutableNotes.value = mutableNotes.value.filterNot { it.id == noteId }
        CaptureResult.Success(Unit)
    }

    override suspend fun clearAll(): CaptureResult<Unit> = writer.withLock {
        store.clearAll()
        mutableNotes.value = emptyList()
        CaptureResult.Success(Unit)
    }
}
