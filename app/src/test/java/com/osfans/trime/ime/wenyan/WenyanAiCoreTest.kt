/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.wenyan

import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class WenyanAiCoreTest :
    BehaviorSpec({
        val dictText = File("src/main/assets/shared/wenyan_poem.dict.yaml").readText()
        val localCorpus = WenyanAiResponseParser.parseLocalCorpusLines(dictText)

        given("Structured JSON parser and anti-fabrication tags") {
            then("local corpus loads 144 canonical lines") {
                localCorpus.size shouldBe 144
                localCorpus.contains("举头望明月") shouldBe true
            }

            then("clean, fenced and prose-wrapped JSON parse; broken JSON returns null for local fallback") {
                val raw1 = """{"items":[{"text":"举头望明月","source":"李白《静夜思》","meaning":"望月思乡","type":"quote"}]}"""
                val p1 = WenyanAiResponseParser.parse(raw1, 5, localCorpus)!!
                p1.size shouldBe 1
                p1[0].uiTag shouldBe "AI引文"
                p1[0].verifiedLocal shouldBe true
                // Owner policy #3: verified local match uses trusted local marker, ignoring model-supplied source
                p1[0].sourceLabel shouldBe "本地典籍已收录"

                val p2 = WenyanAiResponseParser.parse("```json\n$raw1\n```", 5, localCorpus)!!
                p2 shouldBe p1
                val p3 = WenyanAiResponseParser.parse("给你结果：$raw1 完毕", 5, localCorpus)!!
                p3 shouldBe p1

                WenyanAiResponseParser.parse("这不是 JSON", 5, localCorpus) shouldBe null
                WenyanAiResponseParser.parse("{broken", 5, localCorpus) shouldBe null
                WenyanAiResponseParser.parse("""{"wrong":1}""", 5, localCorpus) shouldBe null
            }

            then("unverified AI quote is marked 待核 and never displays unverified source as fact") {
                val raw = """{"items":[{"text":"不知何处吹芦管","source":"编造出处XYZ","meaning":"思乡","type":"quote"}]}"""
                val item = WenyanAiResponseParser.parse(raw, 5, localCorpus)!!.single()
                item.uiTag shouldBe "AI引文·待核"
                item.verifiedLocal shouldBe false
                item.sourceLabel shouldBe "出处待核"
                item.sourceLabel.contains("编造出处") shouldBe false
            }

            then("style items map to AI仿古/生成; dedup and maxItems cap enforced") {
                val raw = """{"items":[
                    {"text":"山间明月入户来","source":"原创仿古","meaning":"夜景","type":"style"},
                    {"text":"山间明月入户来","source":"原创仿古","meaning":"重复","type":"style"},
                    {"text":"独坐幽篁里","source":"王维","meaning":"a","type":"quote"},
                    {"text":"行到水穷处","source":"王维","meaning":"b","type":"quote"},
                    {"text":"坐看云起时","source":"王维","meaning":"c","type":"quote"},
                    {"text":"清泉石上流","source":"王维","meaning":"d","type":"quote"}
                ]}"""
                val list = WenyanAiResponseParser.parse(raw, 3, localCorpus)!!
                list.size shouldBe 3
                list[0].uiTag shouldBe "AI仿古/生成"
                list[0].sourceLabel shouldBe "仿古/生成"
                list.distinctBy { it.text }.size shouldBe list.size
            }
        }

        given("WenyanAiEngine debounce, cancel, stale response, cache, rate limit and offline fallback") {
            then("debounce coalesces duplicate submits into one fetch") {
                runBlocking {
                    val calls = AtomicInteger(0)
                    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                    val engine = WenyanAiEngine(
                        scope = scope,
                        fetcher = {
                            calls.incrementAndGet()
                            """{"items":[{"text":"独坐幽篁里","source":"王维","meaning":"a","type":"quote"}]}"""
                        },
                        localCorpus = localCorpus,
                        enabled = { true },
                        debounceMs = 40,
                        minNetworkIntervalMs = 0,
                    )
                    repeat(5) { engine.submit("dushouyouhuangli") }
                    delay(300)
                    calls.get() shouldBe 1
                    engine.ui.value.shouldBeInstanceOf<WenyanAiUiState.Ready>()
                    scope.cancel()
                }
            }

            then("newer query cancels old job and discards stale late response") {
                runBlocking {
                    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                    val engine = WenyanAiEngine(
                        scope = scope,
                        fetcher = { q ->
                            if (q == "slowq") {
                                delay(350)
                                """{"items":[{"text":"慢慢","meaning":"","source":"","type":"style"}]}"""
                            } else {
                                delay(30)
                                """{"items":[{"text":"快答","meaning":"","source":"","type":"style"}]}"""
                            }
                        },
                        localCorpus = localCorpus,
                        enabled = { true },
                        debounceMs = 20,
                        minNetworkIntervalMs = 0,
                    )
                    engine.submit("slowq")
                    delay(50)
                    engine.submit("fastq")
                    delay(500)
                    val st = engine.ui.value
                    st.shouldBeInstanceOf<WenyanAiUiState.Ready>()
                    st.query shouldBe "fastq"
                    st.items.single().text shouldBe "快答"
                    scope.cancel()
                }
            }

            then("same query second time hits cache without new network call and expiry refreshes") {
                runBlocking {
                    val calls = AtomicInteger(0)
                    val now = AtomicInteger(10_000)
                    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                    val engine = WenyanAiEngine(
                        scope = scope,
                        fetcher = {
                            calls.incrementAndGet()
                            """{"items":[{"text":"缓存测试句","meaning":"","source":"","type":"style"}]}"""
                        },
                        localCorpus = localCorpus,
                        enabled = { true },
                        debounceMs = 10,
                        minNetworkIntervalMs = 0,
                        cacheTtlMs = 1000,
                        clock = { now.get().toLong() },
                    )
                    engine.submit("mengxiang")
                    delay(150)
                    engine.cancelAll()
                    engine.submit("mengxiang")
                    delay(150)
                    calls.get() shouldBe 1
                    val s = engine.ui.value as WenyanAiUiState.Ready
                    s.fromCache shouldBe true

                    now.addAndGet(2000)
                    engine.cancelAll()
                    engine.submit("mengxiang")
                    delay(150)
                    calls.get() shouldBe 2
                    scope.cancel()
                }
            }

            then("network error and parse failure fall back to local without corrupting corpus; disabled never fetches") {
                runBlocking {
                    val calls = AtomicInteger(0)
                    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                    var networkMode = "io"
                    val engine = WenyanAiEngine(
                        scope = scope,
                        fetcher = {
                            calls.incrementAndGet()
                            if (networkMode == "io") throw java.io.IOException("no network connection")
                            "模型闲聊文本，没有 JSON"
                        },
                        localCorpus = localCorpus,
                        enabled = { networkMode != "off" },
                        debounceMs = 10,
                        minNetworkIntervalMs = 0,
                    )
                    engine.submit("aiziji")
                    delay(120)
                    val f1 = engine.ui.value as WenyanAiUiState.Failed
                    f1.parseFailure shouldBe false

                    networkMode = "badjson"
                    engine.submit("anotherq")
                    delay(120)
                    val f2 = engine.ui.value as WenyanAiUiState.Failed
                    f2.parseFailure shouldBe true
                    f2.reason.contains("本地典籍") shouldBe true
                    localCorpus.size shouldBe 144

                    networkMode = "off"
                    val before = calls.get()
                    engine.submit("thirdq")
                    delay(80)
                    engine.ui.value shouldBe WenyanAiUiState.Idle
                    calls.get() shouldBe before
                    scope.cancel()
                }
            }

            then("rate limit spaces network requests by minNetworkIntervalMs") {
                runBlocking {
                    val times = mutableListOf<Long>()
                    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                    val engine = WenyanAiEngine(
                        scope = scope,
                        fetcher = {
                            times.add(System.currentTimeMillis())
                            """{"items":[{"text":"测试","meaning":"","source":"","type":"style"}]}"""
                        },
                        localCorpus = localCorpus,
                        enabled = { true },
                        debounceMs = 5,
                        minNetworkIntervalMs = 100,
                    )
                    engine.submit("queryone")
                    delay(30)
                    engine.submit("querytwo")
                    delay(350)
                    times.size shouldBe 2
                    (times[1] - times[0] >= 90) shouldBe true
                    scope.cancel()
                }
            }
        }
    })
