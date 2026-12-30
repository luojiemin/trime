/*
 * SPDX-FileCopyrightText: 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.gates

import com.osfans.trime.ime.ai.KimiStreamEvent
import com.osfans.trime.ime.ai.provider.AiChatRequest
import com.osfans.trime.ime.ai.provider.AiProviderId
import com.osfans.trime.ime.ai.provider.GeminiChatProvider
import com.osfans.trime.ime.ai.provider.OpenAiCompatProvider
import com.osfans.trime.ime.ai.provider.ProviderUrlGuard
import com.osfans.trime.screenassist.web.PinnedSocketTransport
import com.osfans.trime.screenassist.web.PinnedWebHttpTransport
import com.osfans.trime.screenassist.web.WebHttpResponse
import com.osfans.trime.screenassist.web.WebHttpTransport
import com.osfans.trime.screenassist.web.WebPageFetcher
import com.osfans.trime.screenassist.web.WebUrlSafety
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.InetAddress

private class MapWebTransport(private val respond: (String) -> WebHttpResponse) : WebHttpTransport {
    val calls = mutableListOf<String>()

    override fun get(url: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int): WebHttpResponse {
        calls.add(url)
        return respond(url)
    }
}

private class RecordingPinnedTransport(private val pub: InetAddress) : PinnedWebHttpTransport {
    val getCalls = mutableListOf<String>()
    val pinnedIps = mutableListOf<InetAddress>()
    var sawAcceptEncodingIdentity = false

    override fun get(url: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int): WebHttpResponse {
        getCalls.add(url)
        throw AssertionError("Non-pinned get() must not be called for default fetcher")
    }

    override fun getPinned(url: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int, pinnedAddress: InetAddress): WebHttpResponse {
        pinnedIps.add(pinnedAddress)
        sawAcceptEncodingIdentity = headers["Accept-Encoding"] == "identity"
        val html = "<html><head><title>Pinned测试</title></head><body><p>这是足够长的测试正文内容，用于验证 DNS Pinning 传输与正文提取链路正常工作。</p></body></html>"
        return WebHttpResponse(200, mapOf("content-type" to "text/html; charset=utf-8"), "text/html; charset=utf-8", ByteArrayInputStream(html.toByteArray()), {})
    }
}

class SsrfAndProviderUrlGateTest :
    BehaviorSpec({
        given("GATE-SEC-07 SSRF 全链路与 AI Provider URL 防护") {
            then("25+ SSRF 绕过向量全部被拦截且合法公网 URL 通过") {
                val pubDns: (String) -> List<InetAddress> = { listOf(InetAddress.getByName("93.184.216.34")) }
                val blockedUrls = listOf(
                    "http://0x7f000001/",
                    "http://0X7F000001/",
                    "http://0x7f.0.0.1/",
                    "http://2130706433/",
                    "http://0177.0.0.1/",
                    "http://127.1/",
                    "http://127.0.0.1/",
                    "http://[::ffff:127.0.0.1]/",
                    "http://[::ffff:10.0.0.1]/",
                    "http://[::1]/",
                    "http://[::]/",
                    "http://[fe80::1]/",
                    "http://[fc00::1]/",
                    "http://[fd12:3456::1]/",
                    "http://[ff02::1]/",
                    "http://100.64.0.1/",
                    "http://169.254.169.254/",
                    "http://10.0.0.5/",
                    "http://172.16.1.1/",
                    "http://172.31.255.255/",
                    "http://192.168.0.1/",
                    "http://0.0.0.0/",
                    "http://224.0.0.1/",
                    "http://localhost/",
                    "http://foo.localhost/",
                    "http://router.local/",
                    "http://nas.internal/",
                    "http://x.home.arpa/",
                    "file:///etc/hosts",
                    "data:text/plain,hello",
                    "javascript:alert(1)",
                    "content://com.example.provider/a",
                    "ftp://example.com/a",
                    "http://user:pass@public.test/",
                    "http://127.0.0.1:99999/",
                )
                (blockedUrls.size >= 20) shouldBe true
                for (u in blockedUrls) {
                    WebUrlSafety.checkAndResolve(u, pubDns).allowed shouldBe false
                }

                val ok = WebUrlSafety.checkAndResolve("https://public.test/path", pubDns)
                ok.allowed shouldBe true
                ok.resolvedAddresses shouldHaveSize 1

                val mixedDns: (String) -> List<InetAddress> = { listOf(InetAddress.getByName("93.184.216.34"), InetAddress.getByName("192.168.1.10")) }
                WebUrlSafety.checkAndResolve("https://rebind.test/", mixedDns).allowed shouldBe false
            }

            then("手动重定向 <=3 跳逐跳重验、302 逃逸内网拦截、DNS 首次公网二次内网拦截与预算/超时/gzip 限制") {
                WebUrlSafety.MAX_DOWNLOAD_BYTES shouldBe 2_000_000L
                WebUrlSafety.MAX_BODY_CHARS shouldBe 12_000
                WebUrlSafety.MAX_REDIRECTS shouldBe 3
                WebUrlSafety.CONNECT_TIMEOUT_MS shouldBe 10_000
                WebUrlSafety.READ_TIMEOUT_MS shouldBe 15_000
                val pubDns: (String) -> List<InetAddress> = { listOf(InetAddress.getByName("93.184.216.34")) }

                val escapeTransport = MapWebTransport { url ->
                    if (url.endsWith("/start")) {
                        WebHttpResponse(302, mapOf("location" to "http://169.254.169.254/latest/meta-data"), null, null, {})
                    } else {
                        throw AssertionError("must never connect to private target")
                    }
                }
                val escapeRes = WebPageFetcher(escapeTransport, pubDns).fetch("https://public.test/start", checkRobots = false)
                    .shouldBeInstanceOf<WebPageFetcher.FetchResult.Failure>()
                escapeRes.code shouldBe "redirect_blocked"
                escapeTransport.calls shouldHaveSize 1

                val hopTransport = MapWebTransport { url ->
                    val n = url.substringAfterLast('/').toIntOrNull() ?: 0
                    WebHttpResponse(302, mapOf("location" to "https://public.test/${n + 1}"), null, null, {})
                }
                val hopRes = WebPageFetcher(hopTransport, pubDns).fetch("https://public.test/0", checkRobots = false)
                    .shouldBeInstanceOf<WebPageFetcher.FetchResult.Failure>()
                hopRes.code shouldBe "too_many_redirects"
                hopTransport.calls.size shouldBe WebUrlSafety.MAX_REDIRECTS + 1

                var dnsCalls = 0
                val flipDns: (String) -> List<InetAddress> = {
                    dnsCalls++
                    if (dnsCalls == 1) listOf(InetAddress.getByName("93.184.216.34")) else listOf(InetAddress.getByName("10.0.0.8"))
                }
                val flipTransport = MapWebTransport {
                    WebHttpResponse(302, mapOf("location" to "https://public.test/second"), null, null, {})
                }
                val flipRes = WebPageFetcher(flipTransport, flipDns).fetch("https://public.test/first", checkRobots = false)
                    .shouldBeInstanceOf<WebPageFetcher.FetchResult.Failure>()
                flipRes.code shouldBe "private_or_loopback_ip"
                flipTransport.calls shouldHaveSize 1

                val bigBytes = ByteArray(30_000) { 'a'.code.toByte() }
                val bigTransport = MapWebTransport { WebHttpResponse(200, mapOf("content-type" to "text/plain"), "text/plain", ByteArrayInputStream(bigBytes), {}) }
                WebPageFetcher(bigTransport, pubDns, maxBytes = 20_000).fetch("https://public.test/big", checkRobots = false)
                    .shouldBeInstanceOf<WebPageFetcher.FetchResult.Failure>().code shouldBe "too_large"

                val gzipTransport = MapWebTransport { WebHttpResponse(200, mapOf("content-type" to "text/html", "content-encoding" to "gzip"), "text/html", ByteArrayInputStream(byteArrayOf(1, 2, 3)), {}) }
                WebPageFetcher(gzipTransport, pubDns).fetch("https://public.test/gz", checkRobots = false)
                    .shouldBeInstanceOf<WebPageFetcher.FetchResult.Failure>().code shouldBe "unsupported_encoding"
            }

            then("默认抓取器强制走 Pin 已验证 IP 的传输且拒绝向私网 pin IP 直连") {
                val pub = InetAddress.getByName("93.184.216.34")
                val recording = RecordingPinnedTransport(pub)
                val res = WebPageFetcher(transport = recording, dnsResolver = { listOf(pub) }).fetch("https://pinned.example.com/page", checkRobots = false)
                    .shouldBeInstanceOf<WebPageFetcher.FetchResult.Success>()
                recording.getCalls shouldHaveSize 0
                recording.pinnedIps shouldHaveSize 1
                recording.pinnedIps.first() shouldBe pub
                recording.sawAcceptEncodingIdentity shouldBe true
                res.page.title shouldBe "Pinned测试"

                shouldThrow<IOException> {
                    PinnedSocketTransport().getPinned("http://example.com/", emptyMap(), 1_000, 1_000, InetAddress.getByName("127.0.0.1"))
                }
                val src = readMainSource("java/com/osfans/trime/screenassist/web/PinnedSocketTransport.kt")
                src shouldContain "InetSocketAddress(pinnedAddress, port)"
                src shouldContain "SNIHostName(host)"
                src shouldContain "getDefaultHostnameVerifier()"
            }

            then("Provider 强制 https、instanceFollowRedirects=false、连接失败与错误响应脱敏且取消时 disconnect") {
                runBlocking {
                    ProviderUrlGuard.isHttpsEndpoint("https://api.kimi.com/coding/v1") shouldBe true
                    for (bad in listOf("http://api.kimi.com/v1", "ws://api.kimi.com/v1", "https://user:pass@api.kimi.com/v1", "https:///v1", "")) {
                        ProviderUrlGuard.isHttpsEndpoint(bad) shouldBe false
                    }

                    var factoryCalls = 0
                    val insecureP = OpenAiCompatProvider(AiProviderId.KIMI, connectionFactory = {
                        factoryCalls++
                        FakeGateHttpConnection(it)
                    })
                    val httpFail = insecureP.streamChat("http://insecure.test/v1", "sk-secretKey0001", AiChatRequest("k3.2-flash", "s", "u")).toList().single()
                        .shouldBeInstanceOf<KimiStreamEvent.Failure>()
                    httpFail.errorType shouldBe "insecure_base_url"
                    factoryCalls shouldBe 0

                    val gemFactory = mutableListOf<String>()
                    val insecureG = GeminiChatProvider(connectionFactory = {
                        gemFactory.add(it.toString())
                        FakeGateHttpConnection(it)
                    })
                    val httpFailG = insecureG.streamChat("http://insecure-gem.test/v1", "AIzaTestKey00000001", AiChatRequest("gemini-2.5-flash", "s", "u")).toList().single()
                        .shouldBeInstanceOf<KimiStreamEvent.Failure>()
                    httpFailG.errorType shouldBe "insecure_base_url"
                    gemFactory shouldHaveSize 0

                    val secretApiKey = "sk-liveKey998877665544"
                    val conn = FakeGateHttpConnection(
                        java.net.URL("https://api.kimi.com/coding/v1/chat/completions"),
                        code = 401,
                        errBody = """{"error":{"message":"invalid key $secretApiKey Bearer eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.signaturePart"}}""",
                    )
                    val okHttpsP = OpenAiCompatProvider(AiProviderId.KIMI, connectionFactory = { conn })
                    val fails = okHttpsP.streamChat("https://api.kimi.com/coding/v1", secretApiKey, AiChatRequest("k3.2-flash", "s", "u")).toList()
                    val failure = fails.last().shouldBeInstanceOf<KimiStreamEvent.Failure>()
                    failure.message shouldNotContain secretApiKey
                    failure.message shouldNotContain "eyJhbGciOiJIUzI1NiJ9"
                    conn.instanceFollowRedirects shouldBe false
                    conn.disconnected.get() shouldBeGreaterThanOrEqual 1
                    conn.headersSeen["Accept-Encoding"] shouldBe "identity"

                    val kimiSrc = readMainSource("java/com/osfans/trime/ime/ai/KimiClient.kt")
                    val oaiSrc = readMainSource("java/com/osfans/trime/ime/ai/provider/OpenAiCompatProvider.kt")
                    val gemSrc = readMainSource("java/com/osfans/trime/ime/ai/provider/GeminiChatProvider.kt")
                    kimiSrc shouldContain "instanceFollowRedirects = false"
                    oaiSrc shouldContain "instanceFollowRedirects = false"
                    gemSrc shouldContain "instanceFollowRedirects = false"
                    for (src in listOf(kimiSrc, oaiSrc, gemSrc)) src shouldNotContain "instanceFollowRedirects = true"
                    for (f in listMainSourceFiles()) {
                        val txt = f.readText(Charsets.UTF_8)
                        txt shouldNotContain "instanceFollowRedirects = true"
                    }
                }
            }
        }
    })
