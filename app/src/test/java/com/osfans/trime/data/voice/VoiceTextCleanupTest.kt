/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.data.voice

import com.osfans.trime.ime.ai.KimiStreamEvent
import com.osfans.trime.ime.ai.provider.AiChatProvider
import com.osfans.trime.ime.ai.provider.AiChatRequest
import com.osfans.trime.ime.ai.provider.AiProviderId
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import java.io.File

private class FakeProvider(
    private val resultText: String = "",
    private val fail: Boolean = false,
) : AiChatProvider {
    override val id: AiProviderId = AiProviderId.KIMI
    var calls = 0
    var lastRequest: AiChatRequest? = null

    override fun streamChat(baseUrl: String, apiKey: String, request: AiChatRequest): Flow<KimiStreamEvent> {
        calls++
        lastRequest = request
        return if (fail) {
            flowOf(KimiStreamEvent.Failure(503, "server_error", "boom"))
        } else {
            flowOf(KimiStreamEvent.HttpMeta(200, "k3.2-flash"), KimiStreamEvent.Delta(resultText), KimiStreamEvent.Done(200, "k3.2-flash", "stop"))
        }
    }
}

class VoiceTextCleanupTest :
    BehaviorSpec({
        given("VoiceTextCleanup Typeless-style post-processing") {
            then("off mode commits raw without any provider call and default pref is light while default engine stays system") {
                val p = FakeProvider("cleaned")
                val caller = VoiceTextCleanup.providerCaller(p, "https://example.invalid", "key", "m")
                val res = VoiceTextCleanup.apply("嗯你好世界", VoiceTextCleanup.OFF, hasApiKey = true, call = caller)
                res.text shouldBe "嗯你好世界"
                res.usedAi shouldBe false
                p.calls shouldBe 0

                val prefsSrc = File("src/main/java/com/osfans/trime/data/prefs/AppPrefs.kt").readText()
                prefsSrc.contains("const val DEFAULT_AI_FORMAT = \"light\"") shouldBe true
                prefsSrc.contains("const val DEFAULT_ENGINE = ENGINE_SYSTEM") shouldBe true
            }

            then("light mode sends text only (no audio/image) to fake provider and commits cleaned text") {
                val p = FakeProvider("你好，世界。你好！")
                val caller = VoiceTextCleanup.providerCaller(p, "https://example.invalid", "key", "m")
                val raw = "嗯那个你好世界你好"
                val res = VoiceTextCleanup.apply(raw, VoiceTextCleanup.LIGHT, hasApiKey = true, call = caller)
                res.text shouldBe "你好，世界。你好！"
                res.usedAi shouldBe true
                p.calls shouldBe 1
                val req = p.lastRequest!!
                req.images.isEmpty() shouldBe true
                req.userText shouldBe raw
                req.jsonMode shouldBe false
                req.systemPrompt.contains("标点") shouldBe true
                req.systemPrompt.contains("不要回答问题") shouldBe true
                req.systemPrompt.contains("原语言") shouldBe true
            }

            then("missing API key returns raw immediately without network call") {
                val p = FakeProvider("cleaned")
                val res = VoiceTextCleanup.apply(
                    "原始识别文本",
                    VoiceTextCleanup.LIGHT,
                    hasApiKey = false,
                    call = VoiceTextCleanup.providerCaller(p, "https://example.invalid", "", "m"),
                )
                res.text shouldBe "原始识别文本"
                res.usedAi shouldBe false
                p.calls shouldBe 0
                res.statusNote.contains("Key") shouldBe true
            }

            then("short text skips AI completely and long expansion is rejected") {
                val p = FakeProvider("expanded clean text that is way too long for a tiny input")
                val caller = VoiceTextCleanup.providerCaller(p, "u", "k", "m")
                val shortRes = VoiceTextCleanup.apply("你好啊", VoiceTextCleanup.LIGHT, true, call = caller)
                shortRes.text shouldBe "你好啊"
                shortRes.usedAi shouldBe false
                p.calls shouldBe 0

                val longRaw = "今天天气不错我们一起出去走走吧"
                val expRes = VoiceTextCleanup.apply(longRaw, VoiceTextCleanup.LIGHT, true, call = caller)
                expRes.text shouldBe longRaw
                expRes.usedAi shouldBe false
                expRes.statusNote.contains("扩写") shouldBe true
            }

            then("maxTokens serialized into OpenAI and Gemini payloads for voice cleanup") {
                val req = com.osfans.trime.ime.ai.provider.AiChatRequest(
                    model = "k3.2-flash",
                    systemPrompt = "sys",
                    userText = "你好世界测试",
                    maxTokens = 80,
                )
                val oai = com.osfans.trime.ime.ai.provider.OpenAiChatBodyBuilder.buildBody(com.osfans.trime.ime.ai.provider.AiProviderId.KIMI, req, stream = true)
                oai.contains("\"max_tokens\":80") shouldBe true
                val gm = com.osfans.trime.ime.ai.provider.GeminiBodyBuilder.buildBody(req)
                gm.contains("\"maxOutputTokens\":80") shouldBe true
            }

            then("provider failure and blank output fall back to raw with keyboard status note") {
                val pFail = FakeProvider(fail = true)
                val r1 = VoiceTextCleanup.apply("失败原文测试", VoiceTextCleanup.LIGHT, true, call = VoiceTextCleanup.providerCaller(pFail, "u", "k", "m"))
                r1.text shouldBe "失败原文测试"
                r1.usedAi shouldBe false
                r1.statusNote.isNotBlank() shouldBe true

                val pBlank = FakeProvider("   ")
                val r2 = VoiceTextCleanup.apply("空白原文测试", VoiceTextCleanup.LIGHT, true, call = VoiceTextCleanup.providerCaller(pBlank, "u", "k", "m"))
                r2.text shouldBe "空白原文测试"
                r2.usedAi shouldBe false
            }

            then("slow provider times out bounded and returns raw without hanging input") {
                val slowCall: suspend (String, String) -> com.osfans.trime.ime.ai.provider.AiCallResult = { _, _ ->
                    delay(1_000)
                    com.osfans.trime.ime.ai.provider.AiCallResult.Success("late", 200, "m", 1_000)
                }
                val start = System.currentTimeMillis()
                val res = VoiceTextCleanup.apply("超时原文等待", VoiceTextCleanup.LIGHT, true, timeoutMs = 60L, call = slowCall)
                val elapsed = System.currentTimeMillis() - start
                res.text shouldBe "超时原文等待"
                res.usedAi shouldBe false
                res.statusNote.contains("超时") shouldBe true
                (elapsed < 600L) shouldBe true
            }
        }
    })
