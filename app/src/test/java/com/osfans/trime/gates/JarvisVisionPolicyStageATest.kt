/*
 * SPDX-FileCopyrightText: 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.gates

import com.osfans.trime.jarvis.security.DataMinimizationPolicy
import com.osfans.trime.jarvis.vision.VisionImagePolicy
import com.osfans.trime.jarvis.vision.VisionPromptPolicy
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import java.io.ByteArrayOutputStream
import java.io.InputStream

class JarvisVisionPolicyStageATest :
    BehaviorSpec({
        given("阶段 A 相机/相册图像策略（EXIF/旋转/尺寸/魔数/流字节上限/URI 自指拦截）") {
            then("EXIF 方向角映射与 90/270 旋转后目标尺寸计算正确且不超过 1280px 不放大") {
                VisionImagePolicy.exifOrientationDegrees(1) shouldBe 0
                VisionImagePolicy.exifOrientationDegrees(3) shouldBe 180
                VisionImagePolicy.exifOrientationDegrees(6) shouldBe 90
                VisionImagePolicy.exifOrientationDegrees(8) shouldBe 270

                VisionImagePolicy.computeTargetSize(4000, 3000, 0, 1280) shouldBe Pair(1280, 960)
                VisionImagePolicy.computeTargetSize(4000, 3000, 90, 1280) shouldBe Pair(960, 1280)
                VisionImagePolicy.computeTargetSize(3000, 4000, 270, 1280) shouldBe Pair(1280, 960)
                VisionImagePolicy.computeTargetSize(640, 360, 0, 1280) shouldBe Pair(640, 360)
                VisionImagePolicy.computeTargetSize(0, 100, 0) shouldBe Pair(0, 0)
                VisionImagePolicy.MAX_IMAGE_EDGE shouldBe 1280
            }

            then("魔数校验接受 JPEG/PNG/WEBP/HEIC，拒绝文本/随机/损坏头") {
                val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
                val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
                val webp = "RIFFxxxxWEBP".toByteArray(Charsets.US_ASCII)
                val heic = ByteArray(12).apply { "ftypheic".toByteArray(Charsets.US_ASCII).copyInto(this, 4) }
                for (h in listOf(jpeg, png, webp, heic)) VisionImagePolicy.isSupportedMagic(h) shouldBe true
                VisionImagePolicy.isSupportedMagic("hello world!".toByteArray()) shouldBe false
                VisionImagePolicy.isSupportedMagic(byteArrayOf(0xFF.toByte(), 0x00, 0x00)) shouldBe false
                VisionImagePolicy.isSupportedMagic(ByteArray(0)) shouldBe false
            }

            then("输入字节与像素预算拦截超大图/空图/像素炸弹") {
                VisionImagePolicy.validateSourceSize(0).code shouldBe "empty_source"
                VisionImagePolicy.validateSourceSize(-1).allowed shouldBe false
                VisionImagePolicy.validateSourceSize(VisionImagePolicy.MAX_SOURCE_BYTES).allowed shouldBe true
                VisionImagePolicy.validateSourceSize(VisionImagePolicy.MAX_SOURCE_BYTES + 1).code shouldBe "too_large"
                VisionImagePolicy.MAX_SOURCE_BYTES shouldBe (10L * 1024L * 1024L)
                VisionImagePolicy.validatePixelCount(100_000, 100_000).code shouldBe "too_many_pixels"
                VisionImagePolicy.validatePixelCount(1920, 1080).allowed shouldBe true
            }

            then("readCapped 超过上限立即停止读取而不排空整个超大流，小图完整读出") {
                val totalBytes = 30 * 1024 * 1024
                var bytesServed = 0
                val stream = object : InputStream() {
                    override fun read(): Int = if (bytesServed < totalBytes) {
                        bytesServed++
                        'x'.code
                    } else {
                        -1
                    }

                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        if (bytesServed >= totalBytes) return -1
                        val n = minOf(len, totalBytes - bytesServed)
                        for (i in 0 until n) b[off + i] = 'x'.code.toByte()
                        bytesServed += n
                        return n
                    }
                }
                val capped = VisionImagePolicy.readCapped(stream, VisionImagePolicy.MAX_SOURCE_BYTES)
                capped shouldBe null
                (bytesServed.toLong() <= VisionImagePolicy.MAX_SOURCE_BYTES + 16_384L) shouldBe true

                val small = "normal-image-payload".toByteArray()
                VisionImagePolicy.readCapped(small.inputStream(), 1024)!!.contentEquals(small) shouldBe true
            }

            then("自指 URI / 非 content 方案拒绝，外部相册 content URI 放行") {
                VisionImagePolicy.isAllowedExternalContentUri("file", "x", "com.osfans.trime.debug") shouldBe false
                VisionImagePolicy.isAllowedExternalContentUri("content", "com.osfans.trime.debug.fileprovider", "com.osfans.trime.debug") shouldBe false
                VisionImagePolicy.isAllowedExternalContentUri("content", "", "com.osfans.trime.debug") shouldBe false
                VisionImagePolicy.isAllowedExternalContentUri("content", "com.android.providers.media.documents", "com.osfans.trime.debug") shouldBe true
            }

            then("视觉提示词五动作区分、不可信防注入声明与 0 图片入库存储格式") {
                val outputs = VisionPromptPolicy.Action.entries.map { VisionPromptPolicy.modelUserText(it, "自定义问题", "中文") }
                outputs.toSet().size shouldBe VisionPromptPolicy.Action.entries.size
                VisionPromptPolicy.SYSTEM_PROMPT shouldNotBe ""
                VisionPromptPolicy.SYSTEM_PROMPT.contains("不可信") shouldBe true
                val st = VisionPromptPolicy.storeUserText(VisionPromptPolicy.Action.OCR, "提取文字", 1280, 720, true)
                st.contains("OCR") shouldBe true
                st.contains("原图与图片数据不入库") shouldBe true
                VisionPromptPolicy.isImageFreeHistoryText(st) shouldBe true
                val injectedQ = VisionPromptPolicy.storeUserText(VisionPromptPolicy.Action.ASK, "data:image/jpeg;base64,ABCDEF", 800, 600, true)
                VisionPromptPolicy.isImageFreeHistoryText(injectedQ) shouldBe true
            }

            then("JPEG 字节剥 EXIF 后无 GPS 串且保留图像压缩流（与 Stage A 处理器同规则）") {
                val exifPayload = "Exif\u0000\u0000GPS_LATITUDE_SECRET_999".toByteArray(Charsets.ISO_8859_1)
                val len = exifPayload.size + 2
                val raw = ByteArrayOutputStream().apply {
                    write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
                    write(byteArrayOf(0xFF.toByte(), 0xE1.toByte(), ((len shr 8) and 0xFF).toByte(), (len and 0xFF).toByte()))
                    write(exifPayload)
                    write(byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0x00, 0x02))
                    write("JPEG_SCAN_BYTES_1234".toByteArray(Charsets.ISO_8859_1))
                }.toByteArray()
                val cleaned = DataMinimizationPolicy.stripJpegExifSegments(raw)
                String(cleaned, Charsets.ISO_8859_1).contains("GPS_LATITUDE_SECRET_999") shouldBe false
                String(cleaned, Charsets.ISO_8859_1).contains("JPEG_SCAN_BYTES_1234") shouldBe true
            }
        }
    })
