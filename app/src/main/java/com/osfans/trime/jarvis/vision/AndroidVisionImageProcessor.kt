/*
 * SPDX-FileCopyrightText: 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.jarvis.vision

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.os.Build
import com.osfans.trime.jarvis.security.DataMinimizationPolicy
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/** In-memory decode, EXIF orientation fix, <=1280px scaling and metadata-free JPEG encoding. */
object AndroidVisionImageProcessor {
    data class ProcessedImage(
        val jpegBytes: ByteArray,
        val width: Int,
        val height: Int,
        val sourceWidth: Int,
        val sourceHeight: Int,
        val exifStripped: Boolean = true,
    ) {
        override fun toString(): String = "ProcessedImage(${width}x$height, src=${sourceWidth}x$sourceHeight, bytes=${jpegBytes.size}, exifStripped=$exifStripped)"
    }

    sealed class Outcome {
        data class Success(val image: ProcessedImage) : Outcome()

        data class Failure(val code: String, val message: String) : Outcome()
    }

    fun processBytes(rawInput: ByteArray): Outcome {
        val raw = rawInput
        val sizeDecision = VisionImagePolicy.validateSourceSize(raw.size.toLong())
        if (!sizeDecision.allowed) return Outcome.Failure(sizeDecision.code, sizeDecision.message)
        val head = raw.copyOfRange(0, minOf(16, raw.size))
        if (!VisionImagePolicy.isSupportedMagic(head)) return Outcome.Failure("unsupported_magic", "文件不是支持的 JPEG/PNG/WebP/HEIC 图片（或文件已损坏）")

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        try {
            BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
        } catch (_: Throwable) {
            return Outcome.Failure("corrupt_header", "无法解析图片头，文件可能损坏")
        }
        val pixelDecision = VisionImagePolicy.validatePixelCount(bounds.outWidth, bounds.outHeight)
        if (!pixelDecision.allowed) return Outcome.Failure(pixelDecision.code, pixelDecision.message)

        val rotation = readExifRotationDegrees(raw)
        val (targetW, targetH) = VisionImagePolicy.computeTargetSize(bounds.outWidth, bounds.outHeight, rotation)
        val sampleSize = VisionImagePolicy.computeInSampleSize(bounds.outWidth, bounds.outHeight, targetW, targetH)

        var decoded: Bitmap? = null
        var rotatedBmp: Bitmap? = null
        var scaledBmp: Bitmap? = null
        try {
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            decoded = BitmapFactory.decodeByteArray(raw, 0, raw.size, opts)
            val baseBmp = decoded ?: return Outcome.Failure("corrupt_pixels", "图片像素解码失败（文件损坏或不完整）")

            rotatedBmp = if (rotation != 0) {
                val m = Matrix().apply { postRotate(rotation.toFloat()) }
                Bitmap.createBitmap(baseBmp, 0, 0, baseBmp.width, baseBmp.height, m, true)
            } else {
                baseBmp
            }

            val rotBmp = rotatedBmp!!
            scaledBmp = if (rotBmp.width != targetW || rotBmp.height != targetH) {
                Bitmap.createScaledBitmap(rotBmp, targetW, targetH, true)
            } else {
                rotBmp
            }

            val finalBmp = scaledBmp!!
            var jpegOut: ByteArray? = null
            for (quality in intArrayOf(85, 72, 58)) {
                val bos = ByteArrayOutputStream()
                val ok = finalBmp.compress(Bitmap.CompressFormat.JPEG, quality, bos)
                val candidate = bos.toByteArray()
                bos.reset()
                if (ok && candidate.size.toLong() <= VisionImagePolicy.MAX_OUTPUT_JPEG_BYTES) {
                    jpegOut = candidate
                    break
                }
            }
            val encoded = jpegOut ?: return Outcome.Failure("encode_budget", "压缩后图片仍超出大小预算")
            val stripped = DataMinimizationPolicy.stripJpegExifSegments(encoded)
            encoded.fill(0)
            return Outcome.Success(
                ProcessedImage(
                    jpegBytes = stripped,
                    width = finalBmp.width,
                    height = finalBmp.height,
                    sourceWidth = bounds.outWidth,
                    sourceHeight = bounds.outHeight,
                    exifStripped = true,
                ),
            )
        } catch (_: OutOfMemoryError) {
            return Outcome.Failure("decode_oom", "图片过大导致内存不足，已安全取消处理")
        } catch (t: Throwable) {
            return Outcome.Failure("decode_failed", "图片处理失败（${t.javaClass.simpleName}）")
        } finally {
            runCatching { raw.fill(0) }
            if (decoded != null && !decoded!!.isRecycled) runCatching { decoded!!.recycle() }
            if (rotatedBmp != null && rotatedBmp !== decoded && !rotatedBmp!!.isRecycled) runCatching { rotatedBmp!!.recycle() }
            if (scaledBmp != null && scaledBmp !== decoded && scaledBmp !== rotatedBmp && !scaledBmp!!.isRecycled) {
                runCatching { scaledBmp!!.recycle() }
            }
        }
    }

    private fun readExifRotationDegrees(raw: ByteArray): Int {
        if (Build.VERSION.SDK_INT < 24) return 0
        return runCatching {
            val exif = ExifInterface(ByteArrayInputStream(raw))
            val tag = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            VisionImagePolicy.exifOrientationDegrees(tag)
        }.getOrDefault(0)
    }
}
