/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.screenassist.web

import com.osfans.trime.ime.ai.KimiStreamEvent
import com.osfans.trime.ime.ai.provider.AiChatProvider
import com.osfans.trime.ime.ai.provider.AiChatRequest
import com.osfans.trime.ime.ai.provider.AiProviderId
import com.osfans.trime.ime.ai.session.AiAnswerLength
import com.osfans.trime.ime.ai.session.AiSessionResult
import com.osfans.trime.ime.ai.session.AiSessionRunner
import com.osfans.trime.ime.ai.session.AiSessionSource
import com.osfans.trime.ime.ai.session.AiTurnKind
import com.osfans.trime.ime.ai.session.InMemoryAiHistoryRepository
import com.osfans.trime.ime.ai.session.RunTurnParams
import com.osfans.trime.ime.ai.session.RunnerEndpoint
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.SocketTimeoutException

private class FakeWebTransport(
    private val handler: (url: String, headers: Map<String, String>) -> WebHttpResponse,
) : WebHttpTransport {
    data class Call(val url: String, val headers: Map<String, String>)
    val calls = mutableListOf<Call>()

    override fun get(url: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int): WebHttpResponse {
        calls.add(Call(url, headers))
        return handler(url, headers)
    }

    companion object {
        fun html(code: Int = 200, body: String = "<html><body><p>正文内容</p></body></html>", contentType: String = "text/html; charset=utf-8", headers: Map<String, String> = emptyMap(), stream: InputStream? = null): WebHttpResponse {
            val bytes = body.toByteArray(Charsets.UTF_8)
            return WebHttpResponse(code, headers, contentType, stream ?: ByteArrayInputStream(bytes)) {}
        }
    }
}

class WebPageFetcherAndActionTest :
    BehaviorSpec({
        val pubDns: (String) -> List<InetAddress> = { host ->
            if (host.endsWith("internal.test")) {
                listOf(InetAddress.getByName("10.0.0.5"))
            } else {
                listOf(InetAddress.getByName("93.184.216.34"))
            }
        }

        given("WebPageFetcher 基本抓取、请求头与编码") {
            then("200 HTML 返回标题正文与预览且不发送 Cookie、使用诚实 UA") {
                val transport = FakeWebTransport { _, _ ->
                    FakeWebTransport.html(body = "<html><head><title>公开测试页</title></head><body><p>公开正文段落 AlphaBeta</p></body></html>")
                }
                val fetcher = WebPageFetcher(transport, pubDns)
                val r = fetcher.fetch("https://public.test/page", checkRobots = false)
                (r is WebPageFetcher.FetchResult.Success) shouldBe true
                val page = (r as WebPageFetcher.FetchResult.Success).page
                page.title shouldBe "公开测试页"
                page.text shouldContain "公开正文段落 AlphaBeta"
                page.previewText shouldContain "公开正文"
                val headers = transport.calls.first().headers
                headers.keys.none { it.equals("Cookie", ignoreCase = true) } shouldBe true
                headers["User-Agent"] shouldBe WebPageFetcher.USER_AGENT
            }

            then("Content-Type charset 解码非 UTF-8 页面") {
                val htmlStr = "<html><body><p>Café time</p></body></html>"
                val transport = FakeWebTransport { _, _ ->
                    FakeWebTransport.html(body = "", contentType = "text/html; charset=ISO-8859-1", stream = ByteArrayInputStream(htmlStr.toByteArray(Charsets.ISO_8859_1)))
                }
                val fetcher = WebPageFetcher(transport, pubDns)
                val r = fetcher.fetch("https://public.test/latin", checkRobots = false)
                (r as WebPageFetcher.FetchResult.Success).page.text shouldContain "Café time"
            }
        }

        given("重定向安全与跳转上限") {
            then("同源 302 相对跳转跟随成功且每跳都做 DNS 校验") {
                var dnsCalls = 0
                val dnsCounting: (String) -> List<InetAddress> = {
                    dnsCalls++
                    pubDns(it)
                }
                val transport = FakeWebTransport { url, _ ->
                    if (url.endsWith("/start")) {
                        FakeWebTransport.html(code = 302, headers = mapOf("location" to "/step2"))
                    } else {
                        FakeWebTransport.html(body = "<html><body><p>第二步正文内容</p></body></html>")
                    }
                }
                val fetcher = WebPageFetcher(transport, dnsCounting)
                val r = fetcher.fetch("https://public.test/start", checkRobots = false)
                (r is WebPageFetcher.FetchResult.Success) shouldBe true
                (r as WebPageFetcher.FetchResult.Success).page.finalUrl shouldBe "https://public.test/step2"
                dnsCalls shouldBe 2
            }

            then("重定向到环回 IP 或解析为私网的域名在第二跳连接前即被拦截") {
                val t1 = FakeWebTransport { _, _ -> FakeWebTransport.html(code = 302, headers = mapOf("location" to "http://127.0.0.1/secret")) }
                val r1 = WebPageFetcher(t1, pubDns).fetch("https://public.test/a", checkRobots = false)
                (r1 is WebPageFetcher.FetchResult.Failure) shouldBe true
                (r1 as WebPageFetcher.FetchResult.Failure).code shouldBe "redirect_blocked"
                t1.calls.size shouldBe 1

                val t2 = FakeWebTransport { url, _ ->
                    if (url.endsWith("/a")) FakeWebTransport.html(code = 302, headers = mapOf("location" to "https://sub.internal.test/x")) else FakeWebTransport.html()
                }
                val r2 = WebPageFetcher(t2, pubDns).fetch("https://public.test/a", checkRobots = false)
                (r2 is WebPageFetcher.FetchResult.Failure) shouldBe true
                (r2 as WebPageFetcher.FetchResult.Failure).code shouldBe "private_or_loopback_ip"
                t2.calls.size shouldBe 1
            }

            then("超过 3 次跳转停止且不再请求第 5 个地址") {
                val transport = FakeWebTransport { url, _ ->
                    val n = url.substringAfterLast('/').removePrefix("r").toIntOrNull() ?: 0
                    FakeWebTransport.html(code = 302, headers = mapOf("location" to "https://public.test/r${n + 1}"))
                }
                val r = WebPageFetcher(transport, pubDns, maxRedirects = 3).fetch("https://public.test/r0", checkRobots = false)
                (r is WebPageFetcher.FetchResult.Failure) shouldBe true
                (r as WebPageFetcher.FetchResult.Failure).code shouldBe "too_many_redirects"
                transport.calls.size shouldBe 4
            }
        }

        given("大小、类型、HTTP 状态与网络错误处理") {
            then("Content-Length 超限在未读取 body 流前拒绝") {
                val poison = object : InputStream() {
                    override fun read(): Int = throw AssertionError("body must not be read")
                    override fun read(b: ByteArray, off: Int, len: Int): Int = throw AssertionError("body must not be read")
                }
                val transport = FakeWebTransport { _, _ ->
                    FakeWebTransport.html(headers = mapOf("content-length" to "50000000"), stream = poison)
                }
                val r = WebPageFetcher(transport, pubDns, maxBytes = 10_000).fetch("https://public.test/big", checkRobots = false)
                (r as WebPageFetcher.FetchResult.Failure).code shouldBe "too_large"
            }

            then("无 Content-Length 超字节流读取上限即拒绝并关闭连接") {
                var closed = false
                val transport = FakeWebTransport { _, _ ->
                    WebHttpResponse(200, emptyMap(), "text/html", ByteArrayInputStream("a".repeat(2_000).toByteArray())) { closed = true }
                }
                val r = WebPageFetcher(transport, pubDns, maxBytes = 1_000).fetch("https://public.test/stream", checkRobots = false)
                (r as WebPageFetcher.FetchResult.Failure).code shouldBe "too_large"
                closed shouldBe true
            }

            then("401/403/429 等权限/验证拒绝可见且不绕过，404 可见，PDF 类型拒绝") {
                for (code in listOf(401, 403, 429)) {
                    val t = FakeWebTransport { _, _ -> FakeWebTransport.html(code = code) }
                    val r = WebPageFetcher(t, pubDns).fetch("https://public.test/x", checkRobots = false) as WebPageFetcher.FetchResult.Failure
                    r.code shouldBe "http_access_denied"
                    r.message shouldContain "不尝试绕过"
                }
                val t404 = FakeWebTransport { _, _ -> FakeWebTransport.html(code = 404) }
                (WebPageFetcher(t404, pubDns).fetch("https://public.test/x", checkRobots = false) as WebPageFetcher.FetchResult.Failure).code shouldBe "http_error"
                val tPdf = FakeWebTransport { _, _ -> FakeWebTransport.html(contentType = "application/pdf") }
                (WebPageFetcher(tPdf, pubDns).fetch("https://public.test/x", checkRobots = false) as WebPageFetcher.FetchResult.Failure).code shouldBe "unsupported_content_type"
            }

            then("超时与 IO 异常转为可见失败而不抛出崩溃") {
                val t = FakeWebTransport { _, _ -> throw SocketTimeoutException("simulated timeout") }
                val r = WebPageFetcher(t, pubDns).fetch("https://public.test/slow", checkRobots = false) as WebPageFetcher.FetchResult.Failure
                r.code shouldBe "timeout"
            }

            then("SSRF 私网初始 URL 直接拒绝且 0 传输层调用") {
                val t = FakeWebTransport { _, _ -> FakeWebTransport.html() }
                val r = WebPageFetcher(t, pubDns).fetch("http://192.168.1.1/admin", checkRobots = false)
                (r is WebPageFetcher.FetchResult.Failure) shouldBe true
                t.calls.size shouldBe 0
            }

            then("JS 重度壳页明确提示改用浏览器当前页问屏幕且不返回正文") {
                val shell = "<html><body><div id='root'></div>" + "<script src='a.js'></script>".repeat(1_200) + "</body></html>"
                val t = FakeWebTransport { _, _ -> FakeWebTransport.html(body = shell) }
                val r = WebPageFetcher(t, pubDns).fetch("https://public.test/app", checkRobots = false) as WebPageFetcher.FetchResult.Failure
                r.code shouldBe "js_required"
                r.message shouldContain "问屏幕"
            }

            then("robots.txt 明确 Disallow 时 0 页面请求即停止") {
                val t = FakeWebTransport { url, _ ->
                    if (url.endsWith("/robots.txt")) {
                        FakeWebTransport.html(body = "User-agent: *\nDisallow: /private", contentType = "text/plain")
                    } else {
                        FakeWebTransport.html(body = "<html><body><p>秘密正文</p></body></html>")
                    }
                }
                val r = WebPageFetcher(t, pubDns).fetch("https://public.test/private/doc", checkRobots = true)
                (r as WebPageFetcher.FetchResult.Failure).code shouldBe "robots_disallowed"
                t.calls.size shouldBe 1
                t.calls.first().url.endsWith("/robots.txt") shouldBe true
            }
        }

        given("WebActionPolicy 不存原文到历史与 Runner 隐私闸") {
            then("四种动作模型载荷带防注入分隔区，存储载荷只含域名与节选不含查询参数或全文尾部") {
                val body = "前段内容".repeat(200) + "TAIL_SECRET_AT_1000" + "后段内容".repeat(500)
                val url = "https://example.com/article?token=secret123#frag"
                for (task in WebActionPolicy.WebTask.values()) {
                    val spec = WebActionPolicy.buildTurn(task, "测试文章", url, body, "作者观点是什么", "English")
                    spec.modelUserText shouldContain WebActionPolicy.OPEN_MARK
                    spec.modelUserText shouldContain "TAIL_SECRET_AT_1000"
                    spec.storeUserText shouldNotContain "token=secret123"
                    spec.storeUserText shouldNotContain "TAIL_SECRET_AT_1000"
                    spec.storeUserText shouldContain "example.com"
                    (spec.storeUserText.length < 2_600) shouldBe true
                }
            }

            then("网页会话敏感闸拦截时 0 网络 0 历史入库") {
                runBlocking {
                    val repo = InMemoryAiHistoryRepository()
                    var providerCalls = 0
                    val countingProvider = object : AiChatProvider {
                        override val id: AiProviderId = AiProviderId.KIMI
                        override fun streamChat(baseUrl: String, apiKey: String, request: AiChatRequest): Flow<KimiStreamEvent> {
                            providerCalls++
                            return emptyFlow()
                        }
                    }
                    val runner = AiSessionRunner(repo) { countingProvider }
                    val r = runner.runTurn(
                        RunTurnParams(
                            sessionId = "web-block", source = AiSessionSource.WEB_PAGE, existingSession = null,
                            userText = "正文", storeUserText = "摘要", kind = AiTurnKind.NEW_TOPIC,
                            provider = AiProviderId.KIMI, endpoint = RunnerEndpoint("https://fake", "key", "m"),
                            baseSystemPrompt = "sys", length = AiAnswerLength.STANDARD, deepMode = false,
                            allowNetwork = false, allowPersist = false,
                        ),
                    )
                    (r is AiSessionResult.Blocked) shouldBe true
                    providerCalls shouldBe 0
                    repo.list() shouldBe emptyList()
                }
            }
        }
    })
