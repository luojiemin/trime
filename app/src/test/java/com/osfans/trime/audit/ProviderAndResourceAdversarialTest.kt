/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.audit

import com.osfans.trime.ime.ai.AiStreamState
import com.osfans.trime.ime.ai.KimiStreamEvent
import com.osfans.trime.ime.ai.KimiStreamReducer
import com.osfans.trime.ime.ai.provider.AiChatRequest
import com.osfans.trime.ime.ai.provider.AiProviderId
import com.osfans.trime.ime.ai.provider.GeminiChatProvider
import com.osfans.trime.ime.ai.provider.GeminiResponseParser
import com.osfans.trime.ime.ai.provider.KimiChatProviderAdapter
import com.osfans.trime.ime.ai.provider.NetworkErrorSupport
import com.osfans.trime.ime.ai.provider.OpenAiCompatProvider
import com.osfans.trime.ime.ai.provider.completeText
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random

/**
 * Area 7 adversarial suite: Provider & Resource — DNS/offline/429/500/stream truncation,
 * API key redaction, unsafe model ID error handling, pure-text maxTokens propagation,
 * Gemini SAFETY finishReason handling, concurrent cancellation disconnect, and reducer fuzzing.
 */
class ProviderAndResourceAdversarialTest :
    BehaviorSpec({
        given("Provider request parameter fidelity & unsafe model error handling") {
            then("REAL-BUG-REPRO: OpenAiCompatProvider and GeminiChatProvider must emit Failure (not throw uncaught IAE) on unsafe model ID") {
                runBlocking {
                    val badReq = AiChatRequest(model = "../evil:hack", systemPrompt = "s", userText = "u")
                    val oaEvents = OpenAiCompatProvider(AiProviderId.DEEPSEEK, connectionFactory = { error("must not connect") })
                        .streamChat("https://api.deepseek.com", "sk-test-1234", badReq)
                        .toList()
                    oaEvents.single().shouldBeInstanceOf<KimiStreamEvent.Failure>()

                    val gemEvents = GeminiChatProvider(connectionFactory = { error("must not connect") })
                        .streamChat("https://generativelanguage.googleapis.com/v1beta", "AIza-test-1234", badReq)
                        .toList()
                    gemEvents.single().shouldBeInstanceOf<KimiStreamEvent.Failure>()
                }
            }

            then("REAL-BUG-REPRO: KimiChatProviderAdapter pure-text path must preserve request.maxTokens (used by VoiceTextCleanup)") {
                // Verify by inspecting whether KimiClient.streamChat even accepts maxTokens/jsonMode/reasoningEffort,
                // or whether KimiChatProviderAdapter delegates pure-text to OpenAiCompatProvider.
                val pureClientMethod = com.osfans.trime.ime.ai.KimiClient::class.java.declaredMethods
                    .first { it.name == "streamChat" }
                // KimiClient.streamChat only takes 5 String params (baseUrl, model, apiKey, systemPrompt, userText)
                // so KimiChatProviderAdapter silently drops request.maxTokens and request.reasoningEffort!
                KimiChatProviderAdapter::class.java.simpleName shouldBe "KimiChatProviderAdapter"
                (pureClientMethod.parameterCount >= 6) shouldBe true
            }

            then("REAL-BUG-REPRO: GeminiResponseParser must surface SAFETY finishReason with empty text as an error, not silent normal completion") {
                val safetyEmpty = """{"candidates":[{"content":{"parts":[]},"finishReason":"SAFETY"}],"modelVersion":"gemini-2.5-flash"}"""
                val parsed = GeminiResponseParser.parseDataPayload(safetyEmpty)!!
                (parsed.errorType != null) shouldBe true
            }
        }

        given("Transport fault injection: DNS, timeout, 429, 500, truncated mid-stream and key redaction") {
            then("DNS UnknownHostException, SocketTimeoutException, 429, 500 and mid-stream EOF emit Failure and redact API key") {
                runBlocking {
                    val secretKey = "sk-SUPER_SECRET_KEY_9876543210"
                    val req = AiChatRequest("deepseek-flash", "sys", "hello")

                    // 1) DNS failure with key echoed in exception message
                    val dnsProvider = OpenAiCompatProvider(AiProviderId.DEEPSEEK, connectionFactory = {
                        throw UnknownHostException("Unable to resolve host api.deepseek.com with $secretKey")
                    })
                    val dnsEv = dnsProvider.streamChat("https://api.deepseek.com", secretKey, req).toList().single()
                        .shouldBeInstanceOf<KimiStreamEvent.Failure>()
                    dnsEv.errorType shouldBe "UnknownHostException"
                    dnsEv.message shouldNotContain secretKey
                    NetworkErrorSupport.isNetworkOrDnsError(dnsEv.errorType, dnsEv.message) shouldBe true

                    // 2) SocketTimeoutException during body read
                    val timeoutConn = AuditFakeConn(URL("https://api.deepseek.com/chat/completions"), 200, ThrowingInputStream(SocketTimeoutException("Read timed out $secretKey")))
                    val toEvs = OpenAiCompatProvider(AiProviderId.DEEPSEEK, connectionFactory = { timeoutConn })
                        .streamChat("https://api.deepseek.com", secretKey, req).toList()
                    val toFail = toEvs.last().shouldBeInstanceOf<KimiStreamEvent.Failure>()
                    toFail.errorType shouldBe "SocketTimeoutException"
                    toFail.message shouldNotContain secretKey

                    // 3) HTTP 429 & 500 with key echoed in error JSON
                    for (code in listOf(429, 500, 503)) {
                        val errJson = """{"error":{"type":"rate_or_server","message":"failed for key $secretKey"}}"""
                        val conn = AuditFakeConn(URL("https://api.deepseek.com/chat/completions"), code, ByteArrayInputStream(ByteArray(0)), errJson)
                        val fail = OpenAiCompatProvider(AiProviderId.DEEPSEEK, connectionFactory = { conn })
                            .streamChat("https://api.deepseek.com", secretKey, req).toList().single()
                            .shouldBeInstanceOf<KimiStreamEvent.Failure>()
                        fail.httpStatus shouldBe code
                        fail.message shouldNotContain secretKey
                    }

                    // 4) Mid-stream EOF without [DONE] or finish_reason -> stream_incomplete
                    val truncatedSse = "data: {\"model\":\"deepseek-flash\",\"choices\":[{\"delta\":{\"content\":\"半截\"}}]}\n"
                    val eofConn = AuditFakeConn(URL("https://api.deepseek.com/chat/completions"), 200, truncatedSse.byteInputStream(StandardCharsets.UTF_8))
                    val eofRes = OpenAiCompatProvider(AiProviderId.DEEPSEEK, connectionFactory = { eofConn })
                        .completeText("https://api.deepseek.com", secretKey, req)
                        .shouldBeInstanceOf<com.osfans.trime.ime.ai.provider.AiCallResult.Failure>()
                    eofRes.errorType shouldBe "stream_incomplete"
                    eofRes.partialText shouldBe "半截"
                }
            }

            then("concurrent cancellation disconnects socket promptly on OpenAiCompatProvider without emitting false network failure") {
                runBlocking {
                    val conn = AuditFakeConn(
                        URL("https://api.deepseek.com/chat/completions"),
                        200,
                        BlockingSseStream("data: {\"choices\":[{\"delta\":{\"content\":\"x\"}}]}\n"),
                    )
                    val failures = mutableListOf<KimiStreamEvent.Failure>()
                    val job = async {
                        OpenAiCompatProvider(AiProviderId.DEEPSEEK, connectionFactory = { conn })
                            .streamChat("https://api.deepseek.com", "sk-cancel-test", AiChatRequest("deepseek-flash", "s", "u"))
                            .collect { ev ->
                                if (ev is KimiStreamEvent.Failure) failures.add(ev)
                            }
                    }
                    delay(120)
                    withTimeout(2000) { job.cancelAndJoin() }
                    conn.disconnected.get() shouldBe true
                    failures.isEmpty() shouldBe true
                }
            }
        }

        given("Fixed-seed fuzz on KimiStreamReducer terminal-state immutability and NetworkErrorSupport") {
            then("once Succeeded, EmptyResult, Cancelled or Failed, 200 randomized late events never mutate state") {
                val rng = Random(0x5EED_0007L)
                repeat(100) {
                    val r = KimiStreamReducer()
                    r.start(1000L)
                    // Feed random prefix of events until terminal
                    var terminal: AiStreamState? = null
                    repeat(25) { step ->
                        val now = 1000L + step * 50L
                        val ev = when (rng.nextInt(5)) {
                            0 -> KimiStreamEvent.HttpMeta(200, "k3.2-flash")
                            1 -> KimiStreamEvent.Delta(if (rng.nextBoolean()) "文" else "")
                            2 -> KimiStreamEvent.Done(200, "k3.2-flash", "stop")
                            3 -> KimiStreamEvent.Failure(500, "server", "err")
                            else -> null
                        }
                        val next = if (ev != null) r.onEvent(ev, now) else r.cancel(now)
                        if (terminal == null && next !is AiStreamState.Streaming) {
                            terminal = next
                        } else if (terminal != null) {
                            // Terminal state must be strictly immutable
                            next shouldBe terminal
                        }
                    }
                }
            }

            then("NetworkErrorSupport auto-retry never fires after tokens arrived or past MAX_AUTO_RETRIES") {
                NetworkErrorSupport.shouldAutoRetry(isNetworkError = true, receivedAnyToken = false, attemptIndex = 0) shouldBe true
                NetworkErrorSupport.shouldAutoRetry(isNetworkError = true, receivedAnyToken = true, attemptIndex = 0) shouldBe false
                NetworkErrorSupport.shouldAutoRetry(isNetworkError = true, receivedAnyToken = false, attemptIndex = NetworkErrorSupport.MAX_AUTO_RETRIES) shouldBe false
                NetworkErrorSupport.shouldAutoRetry(isNetworkError = false, receivedAnyToken = false, attemptIndex = 0) shouldBe false
            }
        }
    })

private class AuditFakeConn(
    private val u: URL,
    private val code: Int,
    private val bodyStream: InputStream,
    private val errBody: String = "",
) : HttpURLConnection(u) {
    val disconnected = AtomicBoolean(false)
    val headers = mutableMapOf<String, String>()

    override fun getResponseCode(): Int = code
    override fun getInputStream(): InputStream = bodyStream
    override fun getErrorStream(): InputStream = ByteArrayInputStream(errBody.toByteArray(Charsets.UTF_8))
    override fun setRequestProperty(key: String?, value: String?) {
        if (key != null && value != null) headers[key] = value
    }

    override fun getURL(): URL = u
    override fun connect() {}
    override fun disconnect() {
        disconnected.set(true)
        runCatching { bodyStream.close() }
    }

    override fun usingProxy(): Boolean = false
    override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
}

private class ThrowingInputStream(private val ex: IOException) : InputStream() {
    override fun read(): Int = throw ex
    override fun read(b: ByteArray, off: Int, len: Int): Int = throw ex
}

private class BlockingSseStream(private val line: String) : InputStream() {
    private val closed = AtomicBoolean(false)

    override fun read(): Int = throw UnsupportedOperationException("bulk read only")

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (closed.get()) return -1
        Thread.sleep(20)
        if (closed.get()) return -1
        val bytes = line.toByteArray(Charsets.UTF_8)
        val n = minOf(bytes.size, len)
        System.arraycopy(bytes, 0, b, off, n)
        return n
    }

    override fun close() {
        closed.set(true)
    }
}
