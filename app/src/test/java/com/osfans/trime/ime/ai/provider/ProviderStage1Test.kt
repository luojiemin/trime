/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.ai.provider

import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

class ProviderStage1Test :
    BehaviorSpec({
        given("Provider abstraction scope and model safety") {
            then("only Kimi DeepSeek Gemini are providers; Antigravity is never a provider") {
                AiProviderId.entries.map { it.wire } shouldBe listOf("kimi", "deepseek", "gemini")
                AiProviderId.fromWire("antigravity") shouldBe AiProviderId.KIMI
            }

            then("model ids with path or injection characters fall back to safe default") {
                AiProviderDefaults.resolveModel(AiProviderId.GEMINI, "gemini-2.5-flash") shouldBe "gemini-2.5-flash"
                AiProviderDefaults.resolveModel(AiProviderId.GEMINI, "../evil:generateContent") shouldBe AiProviderDefaults.GEMINI_TEXT_MODEL
                AiProviderDefaults.resolveModel(AiProviderId.DEEPSEEK, "deepseek-flash") shouldBe "deepseek-flash"
                AiProviderDefaults.isSafeModelId("deepseek-flash") shouldBe true
            }
        }

        given("OpenAI-compatible request builder for Kimi and DeepSeek") {
            val json = Json { ignoreUnknownKeys = true }

            then("Kimi uses reasoning_effort and string content for pure text") {
                val body = OpenAiChatBodyBuilder.buildBody(
                    AiProviderId.KIMI,
                    AiChatRequest(model = "k3.2-flash", systemPrompt = "sys", userText = "你好"),
                    stream = true,
                )
                val obj = json.parseToJsonElement(body) as JsonObject
                obj["reasoning_effort"]?.jsonPrimitive?.content shouldBe "low"
                obj.containsKey("thinking") shouldBe false
                obj.containsKey("temperature") shouldBe false
                val user = (obj["messages"] as JsonArray)[1] as JsonObject
                user["content"]?.jsonPrimitive?.content shouldBe "你好"
                obj["stream"]?.jsonPrimitive?.content shouldBe "true"
            }

            then("DeepSeek disables thinking and omits temperature and penalties; endpoint uses /chat/completions") {
                val body = OpenAiChatBodyBuilder.buildBody(
                    AiProviderId.DEEPSEEK,
                    AiChatRequest(model = "deepseek-flash", systemPrompt = "sys", userText = "hi"),
                    stream = true,
                )
                val obj = json.parseToJsonElement(body) as JsonObject
                obj["model"]?.jsonPrimitive?.content shouldBe "deepseek-flash"
                val thinking = obj["thinking"] as JsonObject
                thinking["type"]?.jsonPrimitive?.content shouldBe "disabled"
                obj.containsKey("temperature") shouldBe false
                obj.containsKey("presence_penalty") shouldBe false

                val provider = OpenAiCompatProvider(AiProviderId.DEEPSEEK)
                provider.endpointFor("https://api.deepseek.com") shouldBe "https://api.deepseek.com/chat/completions"
                provider.endpointFor("https://api.deepseek.com/") shouldBe "https://api.deepseek.com/chat/completions"
            }

            then("multimodal content uses OpenAI image_url data URL format") {
                val body = OpenAiChatBodyBuilder.buildBody(
                    AiProviderId.DEEPSEEK,
                    AiChatRequest(
                        model = "deepseek-flash",
                        systemPrompt = "sys",
                        userText = "描述图片",
                        images = listOf(AiImagePart("image/jpeg", "QUJD")),
                    ),
                    stream = true,
                )
                val obj = json.parseToJsonElement(body) as JsonObject
                val user = (obj["messages"] as JsonArray)[1] as JsonObject
                val parts = user["content"] as JsonArray
                parts.size shouldBe 2
                (parts[1] as JsonObject)["type"]?.jsonPrimitive?.content shouldBe "image_url"
                val iu = (parts[1] as JsonObject)["image_url"] as JsonObject
                iu["url"]?.jsonPrimitive?.content shouldBe "data:image/jpeg;base64,QUJD"
            }
        }

        given("Gemini native body builder and response parser") {
            then("native generate/stream endpoint and header key not placed in body; json mode mime type and inline_data") {
                val ep = GeminiBodyBuilder.endpoint("https://generativelanguage.googleapis.com/v1beta/", "gemini-2.5-flash")
                ep shouldBe "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:streamGenerateContent?alt=sse"
                val body = GeminiBodyBuilder.buildBody(
                    AiChatRequest(
                        model = "gemini-2.5-flash",
                        systemPrompt = "s",
                        userText = "u",
                        images = listOf(AiImagePart("image/jpeg", "QUJD")),
                        jsonMode = true,
                    ),
                )
                body.contains("x-goog-api-key") shouldBe false
                body.contains("inline_data") shouldBe true
                body.contains("responseMimeType") shouldBe true
            }

            then("SSE parses text deltas skipping thought parts, arrays, blocks and errors") {
                val one = GeminiResponseParser.parseDataPayload(
                    """{"candidates":[{"content":{"parts":[{"text":"你好"},{"thought":true,"text":"思考不应显示"},{"text":"世界"}]},"finishReason":"STOP"}],"modelVersion":"gemini-2.5-flash"}""",
                )!!
                one.contentDelta shouldBe "你好世界"
                one.model shouldBe "gemini-2.5-flash"
                one.finishReason shouldBe "STOP"

                val arr = GeminiResponseParser.parseDataPayload(
                    """[{"candidates":[{"content":{"parts":[{"text":"A"}]}}]},{"candidates":[{"content":{"parts":[{"text":"B"}]}}]}]""",
                )!!
                arr.contentDelta shouldBe "AB"

                val blocked = GeminiResponseParser.parseDataPayload("""{"promptFeedback":{"blockReason":"SAFETY"}}""")!!
                blocked.errorType shouldBe "prompt_blocked"

                val err = GeminiResponseParser.parseDataPayload("""{"error":{"code":400,"status":"INVALID_ARGUMENT","message":"bad model"}}""")!!
                err.errorType shouldBe "INVALID_ARGUMENT"

                GeminiResponseParser.parseDataPayload("not json")!!.errorType shouldBe "sse_parse_error"
            }
        }

        given("Transport with fake HttpURLConnection (offline fake client, no real network)") {
            then("OpenAI provider sends Bearer header and parses SSE; HTTP errors mask key") {
                runBlocking {
                    val fakeKey = "sk-fakeKeyForTransportTest123456"
                    val sse = "data: {\"model\":\"deepseek-flash\",\"choices\":[{\"delta\":{\"content\":\"引用\"}}]}\n" +
                        "data: {\"model\":\"deepseek-flash\",\"choices\":[{\"delta\":{\"content\":\"文本\"},\"finish_reason\":\"stop\"}]}\n"
                    val fake = FakeConn(URL("https://api.deepseek.com/chat/completions"), 200, sse.byteInputStream(StandardCharsets.UTF_8))
                    val events = mutableListOf<String>()
                    OpenAiCompatProvider(AiProviderId.DEEPSEEK, connectionFactory = { fake })
                        .streamChat("https://api.deepseek.com", fakeKey, AiChatRequest("deepseek-flash", "s", "u")).collect { ev ->
                            when (ev) {
                                is com.osfans.trime.ime.ai.KimiStreamEvent.Delta -> events.add(ev.content)
                                is com.osfans.trime.ime.ai.KimiStreamEvent.Done -> events.add("DONE")
                                else -> {}
                            }
                        }
                    events shouldBe listOf("引用", "文本", "DONE")
                    fake.headerMap["Authorization"] shouldBe "Bearer $fakeKey"

                    val errBody = "{\"error\":{\"message\":\"invalid key $fakeKey\"}}"
                    val fakeErr = FakeConn(URL("https://api.deepseek.com/chat/completions"), 401, ByteArrayInputStream(ByteArray(0)), errBody)
                    var errMsg = ""
                    OpenAiCompatProvider(AiProviderId.DEEPSEEK, connectionFactory = { fakeErr })
                        .streamChat("https://api.deepseek.com", fakeKey, AiChatRequest("deepseek-flash", "s", "u")).collect { ev ->
                            if (ev is com.osfans.trime.ime.ai.KimiStreamEvent.Failure) errMsg = ev.message
                        }
                    errMsg.contains(fakeKey) shouldBe false
                    errMsg shouldContain "***"
                }
            }

            then("Gemini transport uses x-goog-api-key header and URL has no key; cancel disconnects") {
                runBlocking {
                    val fakeKey = "gemini-secret-key-abcdef123456"
                    val infiniteStream = RepeatingSseInputStream("data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"a\"}]}}]}\n\n")
                    val fake = FakeConn(URL("https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:streamGenerateContent?alt=sse"), 200, infiniteStream)
                    val job = async {
                        GeminiChatProvider(connectionFactory = { fake })
                            .streamChat("https://generativelanguage.googleapis.com/v1beta", fakeKey, AiChatRequest("gemini-2.5-flash", "s", "u")).collect {
                            }
                    }
                    delay(150)
                    withTimeout(2000) {
                        job.cancelAndJoin()
                    }
                    fake.disconnectedFlag shouldBe true
                    fake.headerMap["x-goog-api-key"] shouldBe fakeKey
                    fake.url.toString().contains(fakeKey) shouldBe false
                }
            }
        }
    })

private class FakeConn(
    private val u: URL,
    private val code: Int,
    private val bodyStream: InputStream,
    private val errBody: String = "",
) : HttpURLConnection(u) {
    val headerMap = mutableMapOf<String, String>()
    var disconnectedFlag = false
    private var written = 0

    override fun getResponseCode(): Int = code
    override fun getInputStream(): InputStream = bodyStream
    override fun getErrorStream(): InputStream = ByteArrayInputStream(errBody.toByteArray(Charsets.UTF_8))
    override fun setRequestProperty(key: String?, value: String?) {
        if (key != null && value != null) headerMap[key] = value
    }

    override fun getURL(): URL = u
    override fun connect() {}
    override fun disconnect() {
        disconnectedFlag = true
        runCatching { bodyStream.close() }
    }

    override fun usingProxy(): Boolean = false
    override fun getOutputStream(): OutputStream = ByteArrayOutputStreamNull()
}

private class ByteArrayOutputStreamNull : java.io.ByteArrayOutputStream()

private class RepeatingSseInputStream(private val line: String) : InputStream() {
    private val closed = AtomicBoolean(false)
    private var offset = 0

    override fun read(): Int = throw UnsupportedOperationException("bulk read only")

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        while (true) {
            if (closed.get()) return -1
            Thread.sleep(15)
            val bytes = line.toByteArray(Charsets.UTF_8)
            val n = minOf(bytes.size, len)
            System.arraycopy(bytes, 0, b, off, n)
            offset = n
            return n
        }
    }

    override fun close() {
        closed.set(true)
    }
}
