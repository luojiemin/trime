/*
 * SPDX-FileCopyrightText: 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.gates

import com.osfans.trime.ime.ai.vocab.VocabBookPolicy
import com.osfans.trime.jarvis.security.DataMinimizationPolicy
import com.osfans.trime.screenassist.ScreenTextContextPolicy
import com.osfans.trime.screenassist.web.WebUrlSafety
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import java.io.ByteArrayOutputStream

class DataMinimizationGateTest :
    BehaviorSpec({
        given("GATE-SEC-02 数据最小化预算与 EXIF 剥离") {
            then("选区/页面/来源篮子/网页/记忆/生词硬上限常量全部满足预算") {
                ScreenTextContextPolicy.MAX_CONTEXT_CHARS shouldBeLessThanOrEqual 6_000
                ScreenTextContextPolicy.SELECTION_MAX_CHARS shouldBeLessThanOrEqual 6_000
                DataMinimizationPolicy.SELECTION_PAGE_MAX shouldBe 6_000
                DataMinimizationPolicy.BASKET_MAX_ITEMS shouldBe 4
                DataMinimizationPolicy.BASKET_TOTAL_MAX_CHARS shouldBe 12_000
                DataMinimizationPolicy.WEB_BODY_MAX shouldBe 12_000
                WebUrlSafety.MAX_BODY_CHARS shouldBeLessThanOrEqual 12_000
                DataMinimizationPolicy.MEMORY_ITEM_MAX shouldBe 200
                DataMinimizationPolicy.MEMORY_INJECT_MAX shouldBe 1_500
                DataMinimizationPolicy.NOTIFY_ITEM_MAX shouldBe 200
                DataMinimizationPolicy.NOTIFY_BUFFER_MAX shouldBe 30
                DataMinimizationPolicy.IMAGE_MAX_EDGE shouldBe 1_280
                VocabBookPolicy.MAX_TERM_CHARS shouldBe 80
                VocabBookPolicy.MAX_CONTEXT_CHARS shouldBeLessThanOrEqual 600
                VocabBookPolicy.MAX_MEANING_CHARS shouldBeLessThanOrEqual 4_000
            }

            then("超长选区与超多来源篮子输出严格在字符与条数预算内") {
                val sel = DataMinimizationPolicy.capSelection("选".repeat(20_000))
                sel.length shouldBe 6_000

                val sources = (1..12).map { i -> "来源$i：" + "正文".repeat(3_000) }
                val b = DataMinimizationPolicy.capBasket(sources)
                b.items.size shouldBeLessThanOrEqual 4
                b.totalChars shouldBeLessThanOrEqual 12_000
                b.items.sumOf { it.length } shouldBe b.totalChars
                b.droppedCount shouldBe (sources.size - b.items.size)
                (b.droppedCount > 0 || b.truncated) shouldBe true

                val exactSmall = DataMinimizationPolicy.capBasket(listOf("短句一", "短句二"))
                exactSmall.items.size shouldBe 2
                exactSmall.droppedCount shouldBe 0
                exactSmall.truncated shouldBe false

                DataMinimizationPolicy.capMemoryItem("m".repeat(800)).length shouldBe 200
                DataMinimizationPolicy.capMemoryInjection(List(100) { "m".repeat(120) }).length shouldBeLessThanOrEqual 1_500
            }

            then("带 GPS EXIF / APP13 / 注释的 JPEG 剥离后字节不含 Exif/GPS 标记且保留压缩图像数据") {
                fun seg(marker: Int, payload: ByteArray): ByteArray {
                    val len = payload.size + 2
                    return byteArrayOf(0xFF.toByte(), marker.toByte(), ((len shr 8) and 0xFF).toByte(), (len and 0xFF).toByte()) + payload
                }
                val exifPayload = "Exif\u0000\u0000GPS_SECRET_LATITUDE_31_2304".toByteArray(Charsets.ISO_8859_1)
                val xmpPayload = "XMP_GPS_LONGITUDE_121_47".toByteArray(Charsets.ISO_8859_1)
                val app13Payload = "PhotoshopGPSMeta".toByteArray(Charsets.ISO_8859_1)
                val comPayload = "CommentGPS".toByteArray(Charsets.ISO_8859_1)
                val dqtPayload = byteArrayOf(0, 1, 2, 3, 4, 5, 6, 7)
                val sosAndScan = seg(0xDA, byteArrayOf(1, 2)) + "SCANNED_IMAGE_DATA_BYTES_9988".toByteArray(Charsets.ISO_8859_1) + byteArrayOf(0xFF.toByte(), 0xD9.toByte())

                val raw = ByteArrayOutputStream().apply {
                    write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
                    write(seg(0xE1, exifPayload))
                    write(seg(0xE1, xmpPayload))
                    write(seg(0xED, app13Payload))
                    write(seg(0xFE, comPayload))
                    write(seg(0xDB, dqtPayload))
                    write(sosAndScan)
                }.toByteArray()

                val cleaned = DataMinimizationPolicy.stripJpegExifSegments(raw)
                val cleanedLatin1 = String(cleaned, Charsets.ISO_8859_1)
                cleanedLatin1 shouldNotContain "Exif"
                cleanedLatin1 shouldNotContain "GPS"
                cleanedLatin1 shouldNotContain "XMP_"
                cleanedLatin1 shouldNotContain "Photoshop"
                cleanedLatin1 shouldNotContain "Comment"
                cleanedLatin1.contains("SCANNED_IMAGE_DATA_BYTES_9988") shouldBe true
                (cleaned[0].toInt() and 0xFF) shouldBe 0xFF
                (cleaned[1].toInt() and 0xFF) shouldBe 0xD8
            }

            then("图片重编码源码限定内存重编码且最长边不超过 1280 不插公共相册") {
                val src = readMainSource("java/com/osfans/trime/jarvis/security/AndroidImageReencode.kt")
                src.contains("Bitmap.createScaledBitmap") shouldBe true
                src.contains("DataMinimizationPolicy.stripJpegExifSegments") shouldBe true
                src.contains("MediaStore") shouldBe false
            }
        }
    })
