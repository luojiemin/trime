/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.data.voice

import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import java.io.File

class AsrModelCatalogAndPolicyTest :
    BehaviorSpec({
        given("AsrModelCatalog local model bundles") {
            then("all three kinds carry exact file sizes, sha256 hex and commit-pinned official URLs and licenses") {
                LocalModelKind.entries.size shouldBe 3
                for (kind in LocalModelKind.entries) {
                    val b = AsrModelCatalog.bundle(kind)
                    b.files.isNotEmpty() shouldBe true
                    b.files.forEach { f ->
                        (f.sizeBytes > 0) shouldBe true
                        f.sha256.matches(Regex("^[0-9a-f]{64}$")) shouldBe true
                        f.downloadUrl.contains("/resolve/") shouldBe true
                        f.downloadUrl.startsWith("https://huggingface.co/csukuangfj/") shouldBe true
                    }
                    b.licenseNote.isNotBlank() shouldBe true
                }
                // Zipformer reuses existing SherpaModelSpec dir so existing installation works in place
                AsrModelCatalog.bundle(LocalModelKind.ZIPFORMER).modelId shouldBe SherpaModelSpec.MODEL_ID
                AsrModelCatalog.bundle(LocalModelKind.ZIPFORMER).files.size shouldBe 4
                // SenseVoiceSmall attribution name retained in label and license note
                AsrModelCatalog.bundle(LocalModelKind.SENSE_VOICE_SMALL).licenseNote.contains("SenseVoiceSmall") shouldBe true
                AsrModelCatalog.bundle(LocalModelKind.SENSE_VOICE_SMALL).kind.isStreaming shouldBe false
                AsrModelCatalog.bundle(LocalModelKind.PARAFORMER_ONLINE).kind.isStreaming shouldBe true
            }

            then("inspectDir verifies size and sha256 on temp files and detects missing or corrupted files") {
                val dir = java.nio.file.Files.createTempDirectory("asr_spec_test_").toFile()
                try {
                    val content = "hello model bytes".toByteArray()
                    val f = File(dir, "a.bin")
                    f.writeBytes(content)
                    val sha = AsrModelCatalog.sha256Hex(f)
                    val spec = AsrModelFileSpec("a.bin", content.size.toLong(), sha, "https://example.invalid/a")
                    (AsrModelCatalog.inspectDir(dir, listOf(spec), verifySha = true) is AsrModelStatus.Ready) shouldBe true

                    f.writeBytes("bad".toByteArray())
                    val corrupt = AsrModelCatalog.inspectDir(dir, listOf(spec), verifySha = false)
                    (corrupt is AsrModelStatus.Corrupt) shouldBe true

                    f.delete()
                    val miss = AsrModelCatalog.inspectDir(dir, listOf(spec), verifySha = false)
                    (miss is AsrModelStatus.Missing) shouldBe true
                } finally {
                    dir.deleteRecursively()
                }
            }

            then("localModel default is sensevoice_small and SpaceHoldVoiceController uses LocalMultiAsrEngine") {
                val prefsSrc = File("src/main/java/com/osfans/trime/data/prefs/AppPrefs.kt").readText()
                prefsSrc.contains("const val DEFAULT_LOCAL_MODEL = \"sensevoice_small\"") shouldBe true
                val ctrl = File("src/main/java/com/osfans/trime/ime/voice/SpaceHoldVoiceController.kt").readText()
                ctrl.contains("LocalMultiAsrEngine") shouldBe true
            }
        }

        given("VoiceDefaultModelPolicy benchmark-driven default choice") {
            val zip = VoiceDefaultModelPolicy.ModelBenchSummary("zipformer", meanMixedErr = 0.12, meanCer = 0.06, meanWer = 0.18, meanReleaseMs = 250.0, meanRtf = 0.15, pssDeltaMb = 260.0, loadMs = 1500)

            then("keeps zipformer when candidate accuracy gain small or latency/memory over budget") {
                val sameish = VoiceDefaultModelPolicy.ModelBenchSummary("sensevoice_small", 0.11, 0.05, 0.15, 400.0, 0.2, 280.0, 2000)
                VoiceDefaultModelPolicy.choose(mapOf("zipformer" to zip, "sensevoice_small" to sameish)).wire shouldBe "zipformer"

                val slowBetter = VoiceDefaultModelPolicy.ModelBenchSummary("sensevoice_small", 0.03, 0.01, 0.05, 1800.0, 0.25, 280.0, 2500)
                VoiceDefaultModelPolicy.choose(mapOf("zipformer" to zip, "sensevoice_small" to slowBetter)).wire shouldBe "zipformer"

                val memHeavy = VoiceDefaultModelPolicy.ModelBenchSummary("paraformer_online", 0.02, 0.02, 0.03, 300.0, 0.3, 900.0, 2000)
                VoiceDefaultModelPolicy.choose(mapOf("zipformer" to zip, "paraformer_online" to memHeavy)).wire shouldBe "zipformer"
            }

            then("switches to clearly more accurate and fast candidate when gates pass") {
                val svBetter = VoiceDefaultModelPolicy.ModelBenchSummary("sensevoice_small", meanMixedErr = 0.04, meanCer = 0.03, meanWer = 0.05, meanReleaseMs = 420.0, meanRtf = 0.12, pssDeltaMb = 290.0, loadMs = 1800)
                val c = VoiceDefaultModelPolicy.choose(mapOf("zipformer" to zip, "sensevoice_small" to svBetter))
                c.wire shouldBe "sensevoice_small"
                c.reason.isNotBlank() shouldBe true
            }

            then("vivo measured 9-sample summaries select sensevoice_small over zipformer and paraformer") {
                val vivoZip = VoiceDefaultModelPolicy.ModelBenchSummary("zipformer", meanMixedErr = 0.0702, meanCer = 0.1244, meanWer = 0.3278, meanReleaseMs = 27.0, meanRtf = 0.0806, pssDeltaMb = 233.0, loadMs = 1833L)
                val vivoSv = VoiceDefaultModelPolicy.ModelBenchSummary("sensevoice_small", meanMixedErr = 0.0434, meanCer = 0.0704, meanWer = 1.0148, meanReleaseMs = 275.0, meanRtf = 0.0518, pssDeltaMb = 274.8, loadMs = 1660L)
                val vivoPf = VoiceDefaultModelPolicy.ModelBenchSummary("paraformer_online", meanMixedErr = 0.1392, meanCer = 0.1090, meanWer = 0.35, meanReleaseMs = 17.0, meanRtf = 0.0815, pssDeltaMb = 220.0, loadMs = 1700L)
                VoiceDefaultModelPolicy.choose(mapOf("zipformer" to vivoZip, "sensevoice_small" to vivoSv, "paraformer_online" to vivoPf)).wire shouldBe "sensevoice_small"
            }
        }
    })
