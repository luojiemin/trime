/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.wenyan

import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import java.io.File

class WenyanTopicIndexTest :
    BehaviorSpec({
        val dictText = File("src/main/assets/shared/wenyan_poem.dict.yaml").readText().replace("\r\n", "\n")
        val schemaText = File("src/main/assets/shared/wenyan_poem.schema.yaml").readText().replace("\r\n", "\n")

        given("natural code double pinyin schema and local theme index") {
            then("wenyan schema includes double_pinyin speller algebra and keeps rime_ice fallback") {
                schemaText.contains("__include: double_pinyin.schema:/speller") shouldBe true
                schemaText.contains("__include: double_pinyin.schema:/translator/preedit_format") shouldBe true
                schemaText.contains("script_translator@pinyin_fallback") shouldBe true
                schemaText.contains("dictionary: rime_ice") shouldBe true
            }

            then("weight-85 theme lines parse into Chinese topic map and give offline recommendations") {
                val themeMap = WenyanLocalThemeIndex.parseThemeMap(dictText)
                themeMap.containsKey("明月") shouldBe true
                themeMap.getValue("明月").contains("举头望明月") shouldBe true
                val recs = WenyanLocalThemeIndex.recommendByQuery(themeMap, listOf("举头望明月"), "明月", 3)
                (recs.size > 0) shouldBe true
                recs.contains("举头望明月") shouldBe true
            }

            then("five double-pinyin examples map to expected Chinese theme labels without sending pinyin to model") {
                WenyanThemeData.THEMES.find { it.label == "明月" }?.naturalCode shouldBe "myyt"
                WenyanThemeData.THEMES.find { it.label == "山水" }?.naturalCode shouldBe "ujuv"
                WenyanThemeData.THEMES.find { it.label == "思乡" }?.naturalCode shouldBe "sixd"
                WenyanLocalThemeIndex.themeLabelForCode("myyt") shouldBe "明月"
                WenyanLocalThemeIndex.themeLabelForCode("ujuv") shouldBe "山水"
                WenyanLocalThemeIndex.themeLabelForCode("sixd") shouldBe "思乡"

                val q1 = WenyanLocalThemeIndex.resolveQuery("myyt", null, "明月", null)
                q1?.first shouldBe "明月"
                val qRawOnly = WenyanLocalThemeIndex.resolveQuery("myyt", null, null, null)
                qRawOnly?.first shouldBe "明月"
            }

            then("query resolution prefers Rime first Chinese candidate and never returns raw pinyin codes") {
                val fromCand = WenyanLocalThemeIndex.resolveQuery("jutbwhmyyt", null, "望明月", "明月")
                fromCand?.first shouldBe "望明月"
                fromCand?.second shouldBe "candidate"

                val fromPreedit = WenyanLocalThemeIndex.resolveQuery("abcdefg", "明月夜", null, "思乡")
                fromPreedit?.first shouldBe "明月夜"

                val fromCommitted = WenyanLocalThemeIndex.resolveQuery("abcdefg", null, null, "山水")
                fromCommitted?.first shouldBe "山水"

                val none = WenyanLocalThemeIndex.resolveQuery("abcdefg", null, null, null)
                none shouldBe null

                WenyanLocalThemeIndex.isCleanChineseQuery("myyt") shouldBe false
            }

            then("committed topic tracker only records short clean Chinese phrases") {
                WenyanCommittedTopics.recordCommitted("buy milk 123")
                WenyanCommittedTopics.recordCommitted("明月")
                WenyanCommittedTopics.lastTopic shouldBe "明月"
            }
        }
    })
