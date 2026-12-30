/*
 * SPDX-FileCopyrightText: 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.jarvis.security

import android.graphics.Bitmap
import java.io.ByteArrayOutputStream

/** In-memory only JPEG re-encoding: scales longest edge to <= IMAGE_MAX_EDGE and strips all metadata segments. */
object AndroidImageReencode {
    fun reencodeStrippedJpeg(src: Bitmap, maxEdge: Int = DataMinimizationPolicy.IMAGE_MAX_EDGE): ByteArray {
        val limit = maxEdge.coerceIn(64, DataMinimizationPolicy.IMAGE_MAX_EDGE)
        val longEdge = maxOf(src.width, src.height).coerceAtLeast(1)
        val scaled = if (longEdge <= limit) {
            src
        } else {
            val ratio = limit.toFloat() / longEdge
            Bitmap.createScaledBitmap(src, (src.width * ratio).toInt().coerceAtLeast(1), (src.height * ratio).toInt().coerceAtLeast(1), true)
        }
        try {
            val bos = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, 85, bos)
            return DataMinimizationPolicy.stripJpegExifSegments(bos.toByteArray())
        } finally {
            if (scaled !== src && !scaled.isRecycled) scaled.recycle()
        }
    }
}
