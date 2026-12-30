/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.screenassist.web

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.nio.charset.Charset
import java.util.Locale

data class WebHttpResponse(
    val code: Int,
    val headers: Map<String, String>,
    val contentType: String?,
    val stream: InputStream?,
    val closeAction: () -> Unit,
)

interface WebHttpTransport {
    fun get(
        url: String,
        headers: Map<String, String>,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
    ): WebHttpResponse
}

class UrlConnectionWebTransport : WebHttpTransport {
    override fun get(
        url: String,
        headers: Map<String, String>,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
    ): WebHttpResponse {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.instanceFollowRedirects = false
        conn.connectTimeout = connectTimeoutMs
        conn.readTimeout = readTimeoutMs
        conn.requestMethod = "GET"
        conn.useCaches = false
        for ((k, v) in headers) conn.setRequestProperty(k, v)
        return try {
            val code = conn.responseCode
            val hdrs = linkedMapOf<String, String>()
            for ((k, values) in conn.headerFields) {
                if (k != null && !values.isNullOrEmpty()) hdrs[k.lowercase(Locale.ROOT)] = values.first().orEmpty()
            }
            val stream = if (code >= 400) conn.errorStream else conn.inputStream
            WebHttpResponse(
                code = code,
                headers = hdrs,
                contentType = conn.contentType ?: hdrs["content-type"],
                stream = stream,
                closeAction = {
                    runCatching { stream?.close() }
                    runCatching { conn.disconnect() }
                },
            )
        } catch (t: Throwable) {
            runCatching { conn.disconnect() }
            throw t
        }
    }
}

class WebPageFetcher(
    private val transport: WebHttpTransport = UrlConnectionWebTransport(),
    private val dnsResolver: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() },
    private val maxBytes: Long = WebUrlSafety.MAX_DOWNLOAD_BYTES,
    private val maxRedirects: Int = WebUrlSafety.MAX_REDIRECTS,
    private val bodyCharBudget: Int = WebUrlSafety.MAX_BODY_CHARS,
) {
    companion object {
        const val USER_AGENT = "TrimeScreenAssistReader/1.0"
        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
        private val DENIED_CODES = setOf(401, 402, 403, 407, 429)

        fun baseRequestHeaders(): Map<String, String> = mapOf(
            "User-Agent" to USER_AGENT,
            "Accept" to "text/html,application/xhtml+xml,text/plain;q=0.9",
            "Accept-Language" to "zh-CN,zh;q=0.9,en;q=0.8",
        )
    }

    data class FetchedPage(
        val finalUrl: String,
        val httpStatus: Int,
        val title: String,
        val text: String,
        val totalTextChars: Int,
        val truncated: Boolean,
        val previewText: String,
    )

    sealed class FetchResult {
        data class Success(val page: FetchedPage) : FetchResult()

        data class Failure(
            val code: String,
            val message: String,
            val httpStatus: Int? = null,
        ) : FetchResult()
    }

    private class LocalFailure(val result: FetchResult.Failure) : RuntimeException(result.code)

    fun fetch(rawUrl: String, checkRobots: Boolean = true): FetchResult = try {
        fetchInternal(rawUrl, checkRobots)
    } catch (e: LocalFailure) {
        e.result
    } catch (e: SocketTimeoutException) {
        FetchResult.Failure("timeout", "读取网页超时，请检查网络后重试")
    } catch (e: IOException) {
        FetchResult.Failure("network_error", "网络读取失败（${e.javaClass.simpleName}），请检查网络连接")
    } catch (e: Exception) {
        FetchResult.Failure("fetch_error", "网页读取失败（${e.javaClass.simpleName}）")
    }

    private fun fetchInternal(rawUrl: String, checkRobots: Boolean): FetchResult {
        val initialSyntax = WebUrlSafety.validateUrlSyntax(rawUrl)
        if (!initialSyntax.allowed) return fail(initialSyntax.code, initialSyntax.message)

        if (checkRobots) {
            val origin = "${initialSyntax.scheme}://${authorityOf(initialSyntax.normalizedUrl)}"
            val robotsUrl = "$origin/robots.txt"
            checkRobotsRules(robotsUrl, pathAndQueryOf(initialSyntax.normalizedUrl))?.let { return it }
        }

        var currentUrl = initialSyntax.normalizedUrl
        var hop = 0
        while (true) {
            val checked = WebUrlSafety.checkAndResolve(currentUrl, dnsResolver)
            if (!checked.allowed) return fail(checked.code, checked.message)

            val resp = try {
                transport.get(checked.normalizedUrl, baseRequestHeaders(), WebUrlSafety.CONNECT_TIMEOUT_MS, WebUrlSafety.READ_TIMEOUT_MS)
            } catch (e: SocketTimeoutException) {
                return fail("timeout", "读取网页超时（连接或读取超过时间限制）")
            } catch (e: Exception) {
                return fail("network_error", "网络请求失败（${e.javaClass.simpleName}），请检查网络或代理")
            }

            try {
                if (resp.code in REDIRECT_CODES) {
                    if (hop >= maxRedirects) {
                        return fail("too_many_redirects", "网页跳转次数超过上限（$maxRedirects 次），已停止读取")
                    }
                    val loc = resp.headers["location"]
                    val next = WebUrlSafety.resolveRedirectUrl(checked.normalizedUrl, loc)
                    if (!next.allowed) return fail("redirect_blocked", "重定向目标不安全（${next.code}），已拦截")
                    currentUrl = next.normalizedUrl
                    hop++
                    continue
                }

                if (resp.code !in 200..299) {
                    if (resp.code in DENIED_CODES) {
                        return fail(
                            "http_access_denied",
                            "目标返回 HTTP ${resp.code}（需要登录、付费权限、拒绝抓取或限流），已停止且不尝试绕过",
                            resp.code,
                        )
                    }
                    return fail("http_error", "目标服务器返回 HTTP ${resp.code}，无法读取网页", resp.code)
                }

                val ct = (resp.contentType ?: resp.headers["content-type"]).orEmpty().lowercase(Locale.ROOT)
                val isHtml = ct.contains("html") || ct.contains("xml")
                val isPlain = ct.contains("text/plain")
                if (ct.isNotBlank() && !isHtml && !isPlain) {
                    return fail("unsupported_content_type", "该链接不是 HTML 网页或纯文本（${ct.substringBefore(';').take(40)}），不支持读取")
                }

                val contentLength = resp.headers["content-length"]?.trim()?.toLongOrNull()
                if (contentLength != null && contentLength > maxBytes) {
                    return fail("too_large", "网页响应大小超过限制（约 ${maxBytes / 1024} KB），已停止下载")
                }

                val bytes = readCapped(resp.stream, maxBytes)
                    ?: return fail("too_large", "网页正文超过下载大小上限（约 ${maxBytes / 1024} KB），已停止读取")
                if (bytes.isEmpty()) return fail("empty_body", "目标网页返回空内容，未发送给模型")

                val charset = parseCharset(ct, bytes)
                val body = runCatching { String(bytes, charset) }.getOrElse { String(bytes, Charsets.UTF_8) }

                if (isPlain && !ct.contains("html")) {
                    val clean = body.trim()
                    if (clean.isEmpty()) return fail("empty_body", "网页返回内容为空")
                    if (clean.length < 50 && clean.contains("登录")) return fail("login_or_challenge", "目标内容需要登录后查看，已停止且不绕过")
                    val text = clean.take(bodyCharBudget)
                    val hostName = URI(checked.normalizedUrl).host.orEmpty()
                    val preview = text.take(600) + (if (text.length > 600) "…" else "")
                    return FetchResult.Success(
                        FetchedPage(
                            finalUrl = checked.normalizedUrl,
                            httpStatus = resp.code,
                            title = hostName,
                            text = text,
                            totalTextChars = clean.length,
                            truncated = clean.length > text.length,
                            previewText = preview,
                        ),
                    )
                }

                val extracted = WebHtmlExtractor.extract(body, bodyCharBudget)
                if (extracted.loginOrChallenge) {
                    return fail("login_or_challenge", "页面出现登录或人机验证要求，已停止读取，不绕过登录或验证码")
                }
                if (extracted.likelyJsHeavy || extracted.text.isBlank()) {
                    return fail(
                        "js_required",
                        "该页面依赖 JS 渲染，静态读取正文为空或过少（${extracted.totalTextChars} 字）。请改用浏览器打开该网页后，用屏AI「问屏幕」读取当前页面",
                    )
                }
                val preview = extracted.text.take(600) + (if (extracted.text.length > 600) "…" else "")
                return FetchResult.Success(
                    FetchedPage(
                        finalUrl = checked.normalizedUrl,
                        httpStatus = resp.code,
                        title = extracted.title,
                        text = extracted.text,
                        totalTextChars = extracted.totalTextChars,
                        truncated = extracted.truncated,
                        previewText = preview,
                    ),
                )
            } finally {
                runCatching { resp.closeAction() }
            }
        }
    }

    private fun checkRobotsRules(robotsUrl: String, pathAndQuery: String): FetchResult.Failure? {
        val check = WebUrlSafety.checkAndResolve(robotsUrl, dnsResolver)
        if (!check.allowed) return null
        val resp = try {
            transport.get(check.normalizedUrl, baseRequestHeaders(), WebUrlSafety.ROBOTS_TIMEOUT_MS, WebUrlSafety.ROBOTS_TIMEOUT_MS)
        } catch (_: Exception) {
            return null
        }
        try {
            if (resp.code != 200) return null
            val bytes = readCapped(resp.stream, WebUrlSafety.MAX_ROBOTS_BYTES) ?: return null
            val text = String(bytes, Charsets.UTF_8)
            if (!RobotsPolicy.isAllowed(text, USER_AGENT, pathAndQuery)) {
                return FetchResult.Failure("robots_disallowed", "目标站点 robots.txt 不允许抓取该路径，已尊重 robots 规则停止读取")
            }
            return null
        } finally {
            runCatching { resp.closeAction() }
        }
    }

    private fun readCapped(stream: InputStream?, maxBytes: Long): ByteArray? {
        if (stream == null) return ByteArray(0)
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val n = try {
                stream.read(buf)
            } catch (e: SocketTimeoutException) {
                throw e
            } catch (e: IOException) {
                throw e
            }
            if (n < 0) break
            total += n
            if (total > maxBytes) return null
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun parseCharset(contentType: String, firstBytes: ByteArray): Charset {
        val headerCharset = Regex("charset=\\s*[\"']?([A-Za-z0-9_-]+)", RegexOption.IGNORE_CASE)
            .find(contentType)?.groupValues?.get(1)
        if (!headerCharset.isNullOrBlank()) {
            runCatching { return Charset.forName(headerCharset) }
        }
        val headAscii = String(firstBytes.take(4096).toByteArray(), Charsets.ISO_8859_1)
        val metaCharset = Regex("(?i)<meta[^>]*charset=[\"']?([A-Za-z0-9_-]+)").find(headAscii)?.groupValues?.get(1)
        if (!metaCharset.isNullOrBlank()) {
            runCatching { return Charset.forName(metaCharset) }
        }
        return Charsets.UTF_8
    }

    private fun authorityOf(url: String): String = URI(url).let { u ->
        val portPart = if (u.port > 0 && !(u.scheme == "https" && u.port == 443) && !(u.scheme == "http" && u.port == 80)) ":${u.port}" else ""
        "${u.host}$portPart"
    }

    private fun pathAndQueryOf(url: String): String = URI(url).let { u ->
        val p = u.rawPath?.takeIf { it.isNotEmpty() } ?: "/"
        if (!u.rawQuery.isNullOrEmpty()) "$p?${u.rawQuery}" else p
    }

    private fun fail(code: String, message: String, httpStatus: Int? = null): Nothing = throw LocalFailure(FetchResult.Failure(code, message, httpStatus))
}
