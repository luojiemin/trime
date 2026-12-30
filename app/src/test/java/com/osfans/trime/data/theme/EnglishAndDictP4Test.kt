/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.data.theme

import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import java.io.File

class EnglishAndDictP4Test :
    BehaviorSpec({
        val shared = File("src/main/assets/shared")

        given("P4 English completion schema and extension dictionary mounting") {
            then("melt_eng is in app-owned schema_list patch and refresh condition covers upgrades") {
                val udm = File("src/main/java/com/osfans/trime/core/data/UserDataManager.kt").readText()
                val policy = File("src/main/java/com/osfans/trime/core/data/SchemaListPolicy.kt").readText()
                com.osfans.trime.core.data.SchemaListPolicy.CUSTOM_PATCH.contains("- schema: melt_eng") shouldBe true
                com.osfans.trime.core.data.SchemaListPolicy.CUSTOM_PATCH.contains("luna_pinyin_simp") shouldBe false
                policy.contains("luna_pinyin_simp") shouldBe true
                udm.contains("SchemaListPolicy.CUSTOM_PATCH") shouldBe true
                udm.contains("SchemaListPolicy.isUpToDate(current)") shouldBe true

                val meltSchema = File(shared, "melt_eng.schema.yaml").readText()
                meltSchema.contains("schema_id: melt_eng") shouldBe true
                meltSchema.contains("dictionary: melt_eng") shouldBe true
                File(shared, "melt_eng.dict.yaml").isFile shouldBe true
                File(shared, "en_dicts/en.dict.yaml").isFile shouldBe true
                File(shared, "en_dicts/en_ext.dict.yaml").isFile shouldBe true
            }

            then("independent aieff_ext dictionary is mounted cleanly without touching custom_phrase or local features") {
                val riceDict = File(shared, "rime_ice.dict.yaml").readText()
                riceDict.contains("- cn_dicts/aieff_ext") shouldBe true
                riceDict.contains("- cn_dicts/base") shouldBe true
                riceDict.contains("- cn_dicts/ext") shouldBe true

                val extFile = File(shared, "cn_dicts/aieff_ext.dict.yaml")
                extFile.isFile shouldBe true
                val lines = extFile.readText().lines()
                lines.any { it.trim() == "---" } shouldBe true
                lines.any { it.trim() == "..." } shouldBe true
                val body = lines.dropWhile { it.trim() != "..." }.drop(1).filter { it.isNotBlank() && !it.startsWith("#") }
                (body.size >= 5) shouldBe true
                body.all { it.contains("\t") && it.split("\t").size == 2 && it.split("\t")[1].matches(Regex("[a-z]+( [a-z]+)*")) } shouldBe true

                File(shared, "custom_phrase.txt").isFile shouldBe true
                File(shared, "custom_phrase_double.txt").isFile shouldBe true
                val dp = File(shared, "double_pinyin.schema.yaml").readText()
                dp.contains("zrm_aux_filter") shouldBe true
                dp.contains("zrm_aux_commit") shouldBe true
            }

            then("upstream cn_dicts core tables are byte-identical to rime-ice 1b6b7d8 LF sizes") {
                val expectedLfSizes = mapOf(
                    "41448.dict.yaml" to 387353L,
                    "8105.dict.yaml" to 115728L,
                    "base.dict.yaml" to 16614269L,
                    "ext.dict.yaml" to 11923332L,
                    "others.dict.yaml" to 17454L,
                    "tencent.dict.yaml" to 17333487L,
                )
                for ((name, size) in expectedLfSizes) {
                    val raw = File(shared, "cn_dicts/$name").readBytes()
                    var crlf = 0
                    for (i in 0 until raw.size - 1) {
                        if (raw[i] == '\r'.code.toByte() && raw[i + 1] == '\n'.code.toByte()) crlf++
                    }
                    (raw.size - crlf).toLong() shouldBe size
                }
            }
        }
    })
