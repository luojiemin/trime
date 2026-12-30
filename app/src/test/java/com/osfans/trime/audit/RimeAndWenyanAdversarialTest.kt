/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.audit

import com.osfans.trime.ime.wenyan.WenyanAiEngine
import com.osfans.trime.ime.wenyan.WenyanAiResponseParser
import com.osfans.trime.ime.wenyan.WenyanAiTags
import com.osfans.trime.ime.wenyan.WenyanAiUiState
import com.osfans.trime.ime.wenyan.WenyanLocalThemeIndex
import com.osfans.trime.ime.wenyan.WenyanThemeData
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/**
 * Area 3 adversarial suite: Rime & Wenyan double-pinyin fallback, illegal/overlong pinyin,
 * theme vs full-sentence conflict, fabricated attribution/superstring spoofing,
 * malformed JSON, late AI results, and query cache collision.
 */
class RimeAndWenyanAdversarialTest :
    BehaviorSpec({
        val dictText = File("src/main/assets/shared/wenyan_poem.dict.yaml").readText()
        val localCorpus = WenyanAiResponseParser.parseLocalCorpusLines(dictText)
        val themeMap = WenyanLocalThemeIndex.parseThemeMap(dictText)
        val allPoems = localCorpus.toList()

        given("Anti-hallucination & source verification in WenyanAiResponseParser") {
            then("REAL-BUG-REPRO: fabricated superstring containing a real corpus line must NOT pass local verification or show forged source") {
                val spoofed = """{"items":[{"text":"举头望明月，我爱吃火锅","source":"李白《火锅赋》","meaning":"胡编","type":"quote"}]}"""
                val item = WenyanAiResponseParser.parse(spoofed, 5, localCorpus)!!.single()
                // A fabricated sentence that merely embeds "举头望明月" must be flagged unverified (待核).
                item.verifiedLocal shouldBe false
                item.uiTag shouldBe WenyanAiTags.AI_QUOTE_UNVERIFIED
                item.sourceLabel shouldBe "出处待核"
                item.sourceLabel shouldNotContain "火锅赋"
            }

            then("REAL-BUG-REPRO: wenyan_poem.dict.yaml must encode 北风卷地白草折 with di, not de") {
                val line = dictText.lines().first { it.startsWith("北风卷地白草折\t") && it.trimEnd().endsWith("\t100") }
                line shouldBe "北风卷地白草折\tbei feng juan di bai cao zhe\t100"
            }

            then("malformed, nested, truncated, oversized and injection JSON payloads never crash or exceed cap") {
                val rng = Random(0x5EED_0003L)
                val malformed = listOf(
                    "",
                    "   ",
                    "{",
                    "{}",
                    """{"items":null}""",
                    """{"items":"not-an-array"}""",
                    """{"items":[1,2,true,null,{}]}""",
                    """{"items":[{"text":"a","type":"quote"}]}""", // too short (<2)
                    """{"items":[{"text":"${"月".repeat(80)}","type":"quote"}]}""", // too long (>40)
                    "prefix {\"a\":1} middle {\"items\":[{\"text\":\"明月松间照\",\"type\":\"quote\"}]} suffix",
                    """{"items":[{"text":"「」","type":"quote"}]}""",
                )
                for (raw in malformed) {
                    val parsed = WenyanAiResponseParser.parse(raw, 5, localCorpus)
                    if (parsed != null) {
                        (parsed.size <= 5) shouldBe true
                        parsed.all { it.text.length in 2..40 } shouldBe true
                    }
                }
                // Fuzz random garbage strings around braces
                val fuzzChars = "{}[]\"':,\n中abc123\u0000"
                repeat(100) {
                    val garbage = buildString {
                        repeat(rng.nextInt(1, 60)) {
                            append(fuzzChars[rng.nextInt(fuzzChars.length)])
                        }
                    }
                    WenyanAiResponseParser.parse(garbage, 5, localCorpus) // must never throw
                }
            }
        }

        given("WenyanAiEngine query sanitization, cache isolation, late-result races and debounce") {
            then("REAL-BUG-REPRO: distinct Chinese queries differing by digits must not collide in cache") {
                runBlocking {
                    // WenyanLocalThemeIndex.isCleanChineseQuery accepts Chinese strings containing digits (e.g. "三国2", "三国3")
                    WenyanLocalThemeIndex.isCleanChineseQuery("三国2") shouldBe true
                    WenyanLocalThemeIndex.isCleanChineseQuery("三国3") shouldBe true
                    // Yet sanitizeQuery strips digits, causing "三国3" to hit "三国2"'s cache entry!
                    WenyanAiEngine.sanitizeQuery("三国2") shouldBe "三国2"
                    WenyanAiEngine.sanitizeQuery("三国3") shouldBe "三国3"
                }
            }

            then("REAL-BUG-REPRO: re-submitting an already-Ready identical query must not wipe Ready state back to Loading") {
                runBlocking {
                    val calls = AtomicInteger(0)
                    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                    try {
                        val engine = WenyanAiEngine(
                            scope = scope,
                            fetcher = {
                                calls.incrementAndGet()
                                """{"items":[{"text":"明月松间照","source":"王维","meaning":"月夜","type":"quote"}]}"""
                            },
                            localCorpus = localCorpus,
                            enabled = { true },
                            debounceMs = 80,
                            minNetworkIntervalMs = 0,
                        )
                        engine.submit("明月")
                        delay(200)
                        engine.ui.value.shouldBeInstanceOf<WenyanAiUiState.Ready>()

                        // Simulates another Rime StatusMessage/CompositionMessage for the same active query
                        engine.submit("明月")
                        // Immediately after re-submit, UI must NOT flash back to Loading (causing bar to disappear for 650ms)
                        engine.ui.value.shouldBeInstanceOf<WenyanAiUiState.Ready>()
                    } finally {
                        scope.cancel()
                    }
                }
            }

            then("out-of-order late AI response from cancelled generation is strictly dropped and never poisons cache for newer query") {
                runBlocking {
                    val gateSlow = CompletableDeferred<Unit>()
                    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                    try {
                        val engine = WenyanAiEngine(
                            scope = scope,
                            fetcher = { q ->
                                if (q == "明月") {
                                    gateSlow.await()
                                    """{"items":[{"text":"陈旧慢结果","source":"","meaning":"","type":"style"}]}"""
                                } else {
                                    """{"items":[{"text":"最新快结果","source":"","meaning":"","type":"style"}]}"""
                                }
                            },
                            localCorpus = localCorpus,
                            enabled = { true },
                            debounceMs = 15,
                            minNetworkIntervalMs = 0,
                        )
                        engine.submit("明月")
                        delay(40)
                        engine.submit("思乡")
                        delay(80)
                        gateSlow.complete(Unit)
                        delay(80)
                        val st = engine.ui.value.shouldBeInstanceOf<WenyanAiUiState.Ready>()
                        st.query shouldBe "思乡"
                        st.items.single().text shouldBe "最新快结果"
                    } finally {
                        scope.cancel()
                    }
                }
            }

            then("illegal/overlong pinyin (1000 chars, symbols, apostrophes) is bounded and never leaks raw pinyin into semantic query") {
                val overlong = "ni'hao'".repeat(200) + "!!!@@@###\u0000\n"
                val sanitized = WenyanAiEngine.sanitizeQuery(overlong)
                (sanitized.length <= 48) shouldBe true
                WenyanLocalThemeIndex.resolveQuery(overlong, null, null, null) shouldBe null
                WenyanLocalThemeIndex.resolveQuery("zzzzzzzzzz", "abc123", "xyz", "ascii") shouldBe null
            }
        }

        given("Double-pinyin theme resolution and theme vs full-sentence conflict") {
            then("every WenyanThemeData entry resolves both full-pinyin and natural double-pinyin to the same theme label and yields local poems") {
                for (entry in WenyanThemeData.THEMES) {
                    WenyanLocalThemeIndex.themeLabelForCode(entry.fullPinyinCode) shouldBe entry.label
                    WenyanLocalThemeIndex.themeLabelForCode(entry.naturalCode) shouldBe entry.label
                    val recs = WenyanLocalThemeIndex.recommendByQuery(themeMap, allPoems, entry.label, maxItems = 4)
                    recs.isNotEmpty() shouldBe true
                }
            }

            then("theme code beats overly long (>8 char) first candidate while short exact candidate wins") {
                val longCand = "举头望明月低头思故乡九"
                WenyanLocalThemeIndex.resolveQuery("myyt", null, longCand, null) shouldBe ("明月" to "theme")
                WenyanLocalThemeIndex.resolveQuery("myyt", null, "举头望明月", null) shouldBe ("举头望明月" to "candidate")
            }

            then("wenyan_poem.schema.yaml mounts double_pinyin fallback prism with lower initial_quality than local poems") {
                val schema = File("src/main/assets/shared/wenyan_poem.schema.yaml").readText()
                schema.contains("prism: double_pinyin") shouldBe true
                schema.contains("initial_quality: 2.0") shouldBe true
                schema.contains("initial_quality: 0.8") shouldBe true
                (schema.indexOf("- script_translator\n") < schema.indexOf("- script_translator@pinyin_fallback")) shouldBe true
            }
        }
    })
