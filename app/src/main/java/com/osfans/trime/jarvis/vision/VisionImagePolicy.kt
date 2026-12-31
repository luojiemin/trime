/*
 * SPDX-FileCopyrightText: 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.jarvis.vision

import java.io.ByteArrayOutputStream
import java.io.InputStream

/** Pure budget, magic header, EXIF orientation and bounded stream rules for camera/photo-picker images. */
object VisionImagePolicy {
    const val MAX_SOURCE_BYTES = 10L * 1024L * 1024L
    const val MAX_IMAGE_EDGE = 1280
    const val MAX_PIXELS = 50_000_000L
    const val MAX_OUTPUT_JPEG_BYTES = 1_500_000L

    data class SizeDecision(val allowed: Boolean, val code: String, val message: String)

    fun validateSourceSize(byteCount: Long): SizeDecision = when {
        byteCount <= 0L -> SizeDecision(false, "empty_source", "图片内容为空")
        byteCount > MAX_SOURCE_BYTES -> SizeDecision(false, "too_large", "图片超过 10MB 上限，已拒绝读取")
        else -> SizeDecision(true, "ok", "ok")
    }

    fun validatePixelCount(width: Int, height: Int): SizeDecision {
        if (width <= 0 || height <= 0) return SizeDecision(false, "corrupt_dimensions", "图片尺寸无效或已损坏")
        val pixels = width.toLong() * height.toLong()
        if (pixels > MAX_PIXELS) return SizeDecision(false, "too_many_pixels", "图片像素规模过大（超过 50MP），已拒绝解码")
        return SizeDecision(true, "ok", "ok")
    }

    fun isSupportedMagic(header: ByteArray): Boolean {
        if (header.size >= 3 && (header[0].toInt() and 0xFF) == 0xFF && (header[1].toInt() and 0xFF) == 0xD8 && (header[2].toInt() and 0xFF) == 0xFF) {
            return true
        }
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        if (header.size >= 8 && png.indices.all { header[it] == png[it] }) return true
        if (header.size >= 12) {
            val riff = String(header, 0, 4, Charsets.US_ASCII)
            val webp = String(header, 8, 4, Charsets.US_ASCII)
            if (riff == "RIFF" && webp == "WEBP") return true
            val ftyp = String(header, 4, 4, Charsets.US_ASCII)
            if (ftyp == "ftyp") {
                val brand = String(header, 8, 4, Charsets.US_ASCII).lowercase()
                if (brand in setOf("heic", "heix", "hevc", "mif1", "msf1", "avif")) return true
            }
        }
        return false
    }

    /** EXIF orientation tag (1..8) to clockwise rotation degrees; mirrored variants map to their base rotation angle. */
    fun exifOrientationDegrees(tag: Int): Int = when (tag) {
        3, 4 -> 180
        5, 6 -> 90
        7, 8 -> 270
        else -> 0
    }

    /** Computes upright scaled dimensions: applies rotation swap first, then scales longest edge down to maxEdge (no upscale). */
    fun computeTargetSize(srcWidth: Int, srcHeight: Int, rotationDegrees: Int = 0, maxEdge: Int = MAX_IMAGE_EDGE): Pair<Int, Int> {
        if (srcWidth <= 0 || srcHeight <= 0) return Pair(0, 0)
        val rotated = rotationDegrees % 180 != 0
        val w0 = if (rotated) srcHeight else srcWidth
        val h0 = if (rotated) srcWidth else srcHeight
        val longEdge = maxOf(w0, h0)
        if (longEdge <= maxEdge) return Pair(w0, h0)
        val ratio = maxEdge.toFloat() / longEdge.toFloat()
        return Pair((w0 * ratio).toInt().coerceAtLeast(1), (h0 * ratio).toInt().coerceAtLeast(1))
    }

    fun computeInSampleSize(srcWidth: Int, srcHeight: Int, targetW: Int, targetH: Int): Int {
        if (srcWidth <= 0 || srcHeight <= 0 || targetW <= 0 || targetH <= 0) return 1
        var sample = 1
        while (srcWidth / (sample * 2) >= targetW || srcHeight / (sample * 2) >= targetH) {
            sample *= 2
            if (sample > 256) break
        }
        return sample
    }

    /** Reads at most maxBytes+1 bytes before stopping; returns null once limit exceeded without draining whole stream. */
    fun readCapped(stream: InputStream?, maxBytes: Long = MAX_SOURCE_BYTES): ByteArray? {
        if (stream == null) return ByteArray(0)
        val out = ByteArrayOutputStream(minOf(maxBytes.coerceAtMost(65_536L), 65_536L).toInt())
        val buf = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val n = stream.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) return null
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    /** Rejects content URIs pointing back at Trime's own providers (anti self-exfiltration). */
    fun isAllowedExternalContentUri(scheme: String?, authority: String?, ownPackageName: String): Boolean {
        if (scheme != "content") return false
        val auth = authority.orEmpty()
        if (auth.isBlank()) return false
        val own = ownPackageName.trim().lowercase(java.util.Locale.ROOT)
        val a = auth.trim().lowercase(java.util.Locale.ROOT)
        if (own.isNotEmpty() && (a == own || a.startsWith("$own."))) return false
        return true
    }
}
