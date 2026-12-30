/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.keyboard

import java.text.BreakIterator
import java.util.Locale

object TextBoundarySelector {
    enum class SpanKind { WORD, SENTENCE, PARAGRAPH }

    fun kindForOption(option: String): SpanKind? = when (option) {
        "word" -> SpanKind.WORD
        "sentence" -> SpanKind.SENTENCE
        "paragraph" -> SpanKind.PARAGRAPH
        else -> null
    }

    fun rangeFor(
        text: CharSequence,
        selectionStart: Int,
        selectionEnd: Int,
        kind: SpanKind,
    ): Pair<Int, Int>? {
        if (text.isEmpty()) return null
        val lo = selectionStart.coerceIn(0, text.length).coerceAtMost(selectionEnd.coerceIn(0, text.length))
        val hi = selectionStart.coerceIn(0, text.length).coerceAtLeast(selectionEnd.coerceIn(0, text.length))
        val caret = lo
        val len = text.length

        when (kind) {
            SpanKind.PARAGRAPH -> {
                val prevBreak = if (caret <= 0) -1 else text.lastIndexOf('\n', caret - 1)
                val start = if (prevBreak < 0) 0 else prevBreak + 1
                var end = text.indexOf('\n', caret)
                if (end < 0) end = len
                if (end > start && text[end - 1] == '\r') end--
                return start to end.coerceAtLeast(start)
            }

            SpanKind.WORD, SpanKind.SENTENCE -> {
                val bi = if (kind == SpanKind.WORD) {
                    BreakIterator.getWordInstance(Locale.getDefault())
                } else {
                    BreakIterator.getSentenceInstance(Locale.getDefault())
                }
                bi.setText(text.toString())
                val bounds = mutableListOf<Int>()
                var b = bi.first()
                while (b != BreakIterator.DONE) {
                    bounds.add(b)
                    b = bi.next()
                }
                if (bounds.size < 2) return null
                var idx = (0 until bounds.size - 1).firstOrNull { i -> caret >= bounds[i] && caret < bounds[i + 1] }
                    ?: (bounds.size - 2)
                if (kind == SpanKind.WORD && text.subSequence(bounds[idx], bounds[idx + 1]).isBlank()) {
                    val left = idx - 1
                    val right = idx + 1
                    if (left >= 0 && !text.subSequence(bounds[left], bounds[left + 1]).isBlank()) {
                        idx = left
                    } else if (right <= bounds.size - 2 && !text.subSequence(bounds[right], bounds[right + 1]).isBlank()) {
                        idx = right
                    }
                }
                var start = bounds[idx]
                var end = bounds[idx + 1]
                if (kind == SpanKind.SENTENCE) {
                    while (end > start && (text[end - 1] == '\n' || text[end - 1] == '\r' || text[end - 1] == ' ' || text[end - 1] == '\t')) end--
                }
                return start to end.coerceAtLeast(start)
            }
        }
    }
}
