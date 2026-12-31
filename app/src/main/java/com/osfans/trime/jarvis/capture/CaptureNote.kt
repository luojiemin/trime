/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.jarvis.capture

import java.time.Instant
import java.util.UUID

@JvmInline
value class CaptureId(val value: String) {
    init {
        require(ID_PATTERN.matches(value)) { "Invalid capture ID" }
    }

    companion object {
        private val ID_PATTERN = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,127}")

        fun new(): CaptureId = CaptureId(UUID.randomUUID().toString())
    }
}

@JvmInline
value class RawText(val value: String) {
    init {
        require(value.isNotBlank()) { "Text must not be blank" }
    }
}

@JvmInline
value class CleanedText(val value: String) {
    init {
        require(value.isNotBlank()) { "Text must not be blank" }
    }
}

data class CleanableText(
    val raw: RawText,
    val cleanup: StepState<CleanedText>,
)

sealed interface CaptureContent {
    data class Text(val text: CleanableText) : CaptureContent
}

@ConsistentCopyVisibility
data class CaptureNote internal constructor(
    val id: CaptureId,
    val createdAt: Instant,
    val content: CaptureContent.Text,
    val export: StepState<ExportReceipt>,
) {
    fun rawText(): RawText = content.text.raw
}

data class ExportReceipt(
    val marker: String,
    val exportedAt: Instant,
)

sealed interface StepState<out T> {
    data object NotRequested : StepState<Nothing>
}

sealed interface CaptureResult<out T> {
    data class Success<T>(val value: T) : CaptureResult<T>
    data class Failure(val error: CaptureError) : CaptureResult<Nothing>
}

sealed interface CaptureError {
    data object BlankText : CaptureError
    data object IdConflict : CaptureError
}
