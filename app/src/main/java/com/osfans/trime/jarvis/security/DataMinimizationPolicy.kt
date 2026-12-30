/*
 * SPDX-FileCopyrightText: 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.jarvis.security

import java.io.ByteArrayOutputStream

object DataMinimizationPolicy {
    const val SELECTION_PAGE_MAX = 6_000
    const val BASKET_MAX_ITEMS = 4
    const val BASKET_TOTAL_MAX_CHARS = 12_000
    const val WEB_BODY_MAX = 12_000
    const val MEMORY_ITEM_MAX = 200
    const val MEMORY_INJECT_MAX = 1_500
    const val MEMORY_INJECT_MAX_ITEMS = 50
    const val NOTIFY_ITEM_MAX = 200
    const val NOTIFY_BUFFER_MAX = 30
    const val IMAGE_MAX_EDGE = 1280

    data class BasketResult(
        val items: List<String>,
        val totalChars: Int,
        val droppedCount: Int,
        val truncated: Boolean,
    )

    fun capSelection(raw: String?): String = raw.orEmpty().take(SELECTION_PAGE_MAX)

    fun capBasket(
        rawItems: List<String>,
        maxItems: Int = BASKET_MAX_ITEMS,
        maxTotalChars: Int = BASKET_TOTAL_MAX_CHARS,
    ): BasketResult {
        val clean = rawItems.map { it.trim() }.filter { it.isNotEmpty() }
        val itemLimit = maxItems.coerceIn(0, BASKET_MAX_ITEMS)
        val charBudget = maxTotalChars.coerceIn(0, BASKET_TOTAL_MAX_CHARS)
        val out = mutableListOf<String>()
        var used = 0
        var dropped = 0
        var truncated = false
        clean.forEachIndexed { idx, item ->
            if (idx >= itemLimit || used >= charBudget) {
                dropped++
            } else {
                val remain = charBudget - used
                val take = if (item.length <= remain) {
                    item
                } else {
                    truncated = true
                    item.take(remain)
                }
                if (take.isNotEmpty()) {
                    out.add(take)
                    used += take.length
                } else {
                    dropped++
                }
            }
        }
        return BasketResult(out, out.sumOf { it.length }, dropped, truncated)
    }

    fun capMemoryItem(raw: String?): String = raw.orEmpty().trim().take(MEMORY_ITEM_MAX)

    fun capMemoryInjection(items: List<String>, maxChars: Int = MEMORY_INJECT_MAX): String {
        val sb = StringBuilder()
        for (item in items.take(MEMORY_INJECT_MAX_ITEMS)) {
            val line = capMemoryItem(item)
            if (line.isEmpty()) continue
            val prefix = if (sb.isEmpty()) "" else "\n"
            val remain = maxChars.coerceAtMost(MEMORY_INJECT_MAX) - sb.length
            if (remain <= prefix.length) break
            val piece = (prefix + line).take(remain)
            sb.append(piece)
        }
        return sb.toString()
    }

    /** Pure JPEG segment walker removing APP1(EXIF/XMP), APP13 and COM metadata segments without decoding pixels. */
    fun stripJpegExifSegments(jpeg: ByteArray): ByteArray {
        require(jpeg.size >= 4 && (jpeg[0].toInt() and 0xFF) == 0xFF && (jpeg[1].toInt() and 0xFF) == 0xD8) {
            "Not a valid JPEG SOI header"
        }
        val out = ByteArrayOutputStream(jpeg.size)
        out.write(0xFF)
        out.write(0xD8)
        var i = 2
        while (i < jpeg.size) {
            if ((jpeg[i].toInt() and 0xFF) != 0xFF) {
                out.write(jpeg, i, jpeg.size - i)
                return out.toByteArray()
            }
            var j = i
            while (j < jpeg.size && (jpeg[j].toInt() and 0xFF) == 0xFF) j++
            if (j >= jpeg.size) break
            val marker = jpeg[j].toInt() and 0xFF
            if (marker == 0xDA || marker == 0xD9) {
                out.write(jpeg, i, jpeg.size - i)
                return out.toByteArray()
            }
            if (marker == 0x01 || marker in 0xD0..0xD7) {
                out.write(jpeg, i, j + 1 - i)
                i = j + 1
                continue
            }
            if (j + 2 >= jpeg.size) break
            val segLen = ((jpeg[j + 1].toInt() and 0xFF) shl 8) or (jpeg[j + 2].toInt() and 0xFF)
            if (segLen < 2) {
                out.write(jpeg, i, jpeg.size - i)
                return out.toByteArray()
            }
            val next = j + 1 + segLen
            if (next > jpeg.size) {
                out.write(jpeg, i, jpeg.size - i)
                return out.toByteArray()
            }
            if (marker != 0xE1 && marker != 0xED && marker != 0xFE) {
                out.write(jpeg, i, next - i)
            }
            i = next
        }
        return out.toByteArray()
    }
}
