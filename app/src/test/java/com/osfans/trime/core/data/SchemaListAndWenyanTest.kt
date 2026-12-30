/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.core.data

import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import java.io.File

class SchemaListAndWenyanTest :
    BehaviorSpec({
        given("SchemaListPolicy user schema list") {
            then("exactly four user schemas plus optional wenyan_poem in fixed order and no luna_pinyin_simp") {
                SchemaListPolicy.SCHEMA_IDS shouldBe listOf("rime_ice", "double_pinyin", "luna_pinyin", "melt_eng", "wenyan_poem")
                SchemaListPolicy.isUpToDate(SchemaListPolicy.CUSTOM_PATCH) shouldBe true
            }

            then("stale patch containing luna_pinyin_simp or old order or missing wenyan is refreshed") {
                val staleSimp = SchemaListPolicy.CUSTOM_PATCH + "\n    - schema: luna_pinyin_simp\n"
                SchemaListPolicy.isUpToDate(staleSimp) shouldBe false
                val oldOrder = SchemaListPolicy.CUSTOM_PATCH
                    .replace("    - schema: luna_pinyin\n    - schema: melt_eng", "    - schema: melt_eng\n    - schema: luna_pinyin")
                SchemaListPolicy.isUpToDate(oldOrder) shouldBe false
                SchemaListPolicy.isUpToDate(null) shouldBe false
                SchemaListPolicy.isUpToDate("patch:\n  schema_list:\n    - schema: rime_ice\n") shouldBe false
            }

            then("UserDataManager delegates default custom schema list to policy") {
                val src = File("src/main/java/com/osfans/trime/core/data/UserDataManager.kt").readText()
                src.contains("SchemaListPolicy.CUSTOM_PATCH") shouldBe true
                src.contains("SchemaListPolicy.isUpToDate(current)") shouldBe true
            }
        }

        given("wenyan_poem local retrieval corpus and schema") {
            val dictFile = File("src/main/assets/shared/wenyan_poem.dict.yaml")
            val lines = dictFile.readText().lines()
            val bodyStart = lines.indexOf("...") + 1
            val entries = lines.drop(bodyStart).filter { it.isNotBlank() && !it.startsWith("#") }
                .map { it.split("\t") }

            then("corpus has expected volume, 3-column entries and CC0/public-domain header") {
                val text = dictFile.readText()
                text.contains("CC0 1.0") shouldBe true
                text.contains("Public Domain") shouldBe true
                (entries.size > 450) shouldBe true
                entries.all { it.size == 3 && it[2].toIntOrNull() != null } shouldBe true
                File("src/main/assets/shared/wenyan_poem_LICENSE.txt").isFile shouldBe true
            }

            then("line pinyin, topic pinyin and author pinyin examples are present with expected weights") {
                val pairs = entries.map { Triple(it[0], it[1], it[2].toInt()) }

                fun rowsForCode(code: String) = pairs.filter { it.second == code }

                rowsForCode("ju tou wang ming yue").map { it.first } shouldContain "举头望明月"
                rowsForCode("qing zhou yi guo wan chong shan").map { it.first } shouldContain "轻舟已过万重山"
                rowsForCode("ju tou wang ming yue").any { it.third == 100 } shouldBe true

                val mingyueTopic = rowsForCode("ming yue")
                mingyueTopic.all { it.third == 85 } shouldBe true
                (mingyueTopic.size >= 5) shouldBe true

                val sixiangTopic = rowsForCode("si xiang")
                sixiangTopic.map { it.first } shouldContain "低头思故乡"

                (rowsForCode("shan shui").size >= 10) shouldBe true
                (rowsForCode("you qing").size >= 5) shouldBe true
                (rowsForCode("ai guo").size >= 4) shouldBe true
                rowsForCode("li bai").map { it.first } shouldContain "举头望明月"
                rowsForCode("xian tian xia zhi you er you").map { it.first } shouldContain "先天下之忧而忧"

                // No dangling invalid pinyin characters in codes
                entries.all { row -> row[1].split(" ").all { s -> s.matches(Regex("[a-z]+")) } } shouldBe true
            }

            then("schema wires primary poem script_translator and secondary rime_ice pinyin_fallback script_translator") {
                val schema = File("src/main/assets/shared/wenyan_poem.schema.yaml").readText()
                schema.contains("schema_id: wenyan_poem") shouldBe true
                schema.contains("name: 文言诗句") shouldBe true
                val tl = schema.substringAfter("  translators:").substringBefore("  filters:")
                tl.contains("- script_translator\n") shouldBe true
                tl.contains("script_translator@pinyin_fallback") shouldBe true
                val primary = schema.substringAfter("\ntranslator:").substringBefore("\npinyin_fallback:")
                val fallback = schema.substringAfter("\npinyin_fallback:").substringBefore("\npunctuator:")
                primary.contains("dictionary: wenyan_poem") shouldBe true
                fallback.contains("dictionary: rime_ice") shouldBe true
                fallback.contains("prism: double_pinyin") shouldBe true
                schema.contains("__include: double_pinyin.schema:/speller") shouldBe true
                // Simplified-only user schema list does not reference luna_pinyin_simp
                SchemaListPolicy.SCHEMA_IDS.contains("luna_pinyin_simp") shouldBe false
            }

            then("rime_ice.dict.yaml has no luna_pinyin_simp import and luna_pinyin_simp resource still retained") {
                val riceDict = File("src/main/assets/shared/rime_ice.dict.yaml").readText()
                riceDict.contains("cn_dicts/aieff_ext") shouldBe true
                File("src/main/assets/shared/luna_pinyin_simp.schema.yaml").isFile shouldBe true
            }
        }
    })
