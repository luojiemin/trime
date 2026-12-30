/*
 * SPDX-FileCopyrightText: 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.gates

import com.osfans.trime.jarvis.security.TempCacheCleaner
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.io.File

class MediaLifecycleGateTest :
    BehaviorSpec({
        given("GATE-SEC-09 截图、PCM 与临时媒体生命周期") {
            then("孤儿临时文件按 10 分钟阈值清理，清理后 jarvis_tmp 文件数为 0 且不越界删除目录外文件") {
                val root = gateTempDir("sec09-cache")
                try {
                    val now = System.currentTimeMillis()
                    val jarvisTmp = File(root, "jarvis_tmp").apply { mkdirs() }
                    val camTmp = File(root, "jarvis_camera_tmp").apply { mkdirs() }
                    val outside = File(root, "keep_me.txt").apply { writeText("outside") }
                    val outsideSub = File(jarvisTmp, "subdir_keep").apply { mkdirs() }

                    val old1 = File(jarvisTmp, "old_a.jpg").apply {
                        writeText("old")
                        setLastModified(now - 20 * 60_000L)
                    }
                    val old2 = File(camTmp, "old_b.pdf").apply {
                        writeText("old")
                        setLastModified(now - 15 * 60_000L)
                    }
                    val fresh = File(jarvisTmp, "fresh_c.jpg").apply {
                        writeText("new")
                        setLastModified(now - 30_000L)
                    }

                    TempCacheCleaner.cleanJarvisTempDirs(root, nowMs = now) shouldBe 2
                    old1.exists() shouldBe false
                    old2.exists() shouldBe false
                    fresh.exists() shouldBe true
                    outside.exists() shouldBe true
                    outsideSub.isDirectory shouldBe true

                    File(jarvisTmp, "a.tmp").writeText("x")
                    TempCacheCleaner.cleanOlderThan(jarvisTmp, maxAgeMs = 0L, nowMs = now + 60_000L) shouldBe 2
                    jarvisTmp.listFiles().orEmpty().count { it.isFile } shouldBe 0
                    outside.exists() shouldBe true
                } finally {
                    root.deleteRecursively()
                }
            }

            then("屏助截图字节清零 + Bitmap recycle + 无公共 MediaStore 写入，ASR PCM 清零不落盘") {
                val sa = readMainSource("java/com/osfans/trime/screenassist/ScreenAssistAccessibilityService.kt")
                sa shouldContain "clearScreenshotBitmapCache"
                sa shouldContain "it.fill(0)"
                sa shouldContain ".recycle()"
                sa shouldContain "cachedJpegBytes = null"
                sa shouldContain "cachedThumb = null"
                sa.contains("MediaStore.Images") shouldBe false
                sa.contains("MediaStore.") shouldBe false

                val asr = readMainSource("java/com/osfans/trime/ime/voice/LocalMultiAsrEngine.kt")
                asr shouldContain "pcm.fill(0.0f)"
                asr shouldContain "for (p in parts) p.fill(0.0f)"
                asr shouldContain "chunk.fill(0)"
                asr.contains("FileOutputStream") shouldBe false

                val cleaner = readMainSource("java/com/osfans/trime/jarvis/security/TempCacheCleaner.kt")
                cleaner shouldContain "ORPHAN_MAX_AGE_MS = 10 * 60 * 1_000L"

                val appSrc = readMainSource("java/com/osfans/trime/TrimeApplication.kt")
                appSrc shouldContain "TempCacheCleaner.cleanJarvisTempDirs"
            }
        }
    })
