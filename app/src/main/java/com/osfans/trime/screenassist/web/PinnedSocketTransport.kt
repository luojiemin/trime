/*
 * SPDX-FileCopyrightText: 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.screenassist.web

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.PushbackInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.util.Locale
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

interface PinnedWebHttpTransport : WebHttpTransport {
    fun getPinned(
        url: String,
        headers: Map<String, String>,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        pinnedAddress: InetAddress,
    ): WebHttpResponse
}

/**
 * Direct TCP connection pinned to an already-validated InetAddress.
 * TLS SNI and certificate hostname verification still use the original URL host, defeating DNS rebinding.
 */
class PinnedSocketTransport : PinnedWebHttpTransport {
    override fun get(
        url: String,
        headers: Map<String, String>,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
    ): WebHttpResponse {
        val host = URI(url).host ?: throw IOException("Missing host")
        val addresses = java.net.InetAddress.getAllByName(host).toList()
        val chosen = addresses.firstOrNull { !WebUrlSafety.isBlockedAddress(it) }
            ?: throw IOException("No safe address resolved")
        return getPinned(url, headers, connectTimeoutMs, readTimeoutMs, chosen)
    }

    override fun getPinned(
        url: String,
        headers: Map<String, String>,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        pinnedAddress: InetAddress,
    ): WebHttpResponse {
        if (WebUrlSafety.isBlockedAddress(pinnedAddress)) throw IOException("Pinned address is private or loopback")
        val uri = URI(url)
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        if (scheme != "http" && scheme != "https") throw IOException("Unsupported scheme")
        val host = uri.host?.removePrefix("[")?.removeSuffix("]") ?: throw IOException("Missing host")
        val port = if (uri.port > 0) {
            uri.port
        } else if (scheme == "https") {
            443
        } else {
            80
        }

        val plain = Socket()
        try {
            plain.connect(InetSocketAddress(pinnedAddress, port), connectTimeoutMs)
            plain.soTimeout = readTimeoutMs
            plain.tcpNoDelay = true

            val activeSocket: Socket
            if (scheme == "https") {
                val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
                val ssl = factory.createSocket(plain, host, port, true) as SSLSocket
                if (!isLiteralIp(host)) {
                    val params = ssl.sslParameters
                    params.serverNames = listOf(SNIHostName(host))
                    ssl.sslParameters = params
                }
                ssl.startHandshake()
                val hv = HttpsURLConnection.getDefaultHostnameVerifier()
                if (!hv.verify(host, ssl.session)) {
                    runCatching { ssl.close() }
                    throw IOException("TLS hostname verification failed")
                }
                activeSocket = ssl
            } else {
                activeSocket = plain
            }

            try {
                val target = run {
                    val p = uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/"
                    if (!uri.rawQuery.isNullOrEmpty()) "$p?${uri.rawQuery}" else p
                }
                val hostHeader = buildHostHeader(host, port, scheme)
                val sb = StringBuilder()
                sb.append("GET ").append(target).append(" HTTP/1.1\r\n")
                sb.append("Host: ").append(hostHeader).append("\r\n")
                for ((k, v) in headers) {
                    val lk = k.lowercase(Locale.ROOT)
                    if (lk == "host" || lk == "accept-encoding" || lk == "connection" || lk.contains('\r') || lk.contains('\n')) continue
                    if (v.contains('\r') || v.contains('\n')) continue
                    sb.append(k).append(": ").append(v).append("\r\n")
                }
                sb.append("Accept-Encoding: identity\r\n")
                sb.append("Connection: close\r\n\r\n")
                activeSocket.getOutputStream().write(sb.toString().toByteArray(Charsets.ISO_8859_1))
                activeSocket.getOutputStream().flush()

                val input = PushbackInputStream(activeSocket.getInputStream(), 2)
                val statusLine = readHttpLine(input, 8 * 1024) ?: throw IOException("Empty HTTP response")
                val statusParts = statusLine.split(' ')
                val code = statusParts.getOrNull(1)?.toIntOrNull() ?: throw IOException("Malformed HTTP status line")
                val respHeaders = linkedMapOf<String, String>()
                var lineCount = 0
                while (true) {
                    val line = readHttpLine(input, 16 * 1024) ?: break
                    if (line.isEmpty()) break
                    lineCount++
                    if (lineCount > 100) throw IOException("Too many HTTP response headers")
                    val colon = line.indexOf(':')
                    if (colon > 0) {
                        val key = line.substring(0, colon).trim().lowercase(Locale.ROOT)
                        val value = line.substring(colon + 1).trim()
                        if (!respHeaders.containsKey(key)) respHeaders[key] = value
                    }
                }
                val rawBody = when {
                    (respHeaders["transfer-encoding"] ?: "").lowercase(Locale.ROOT).contains("chunked") -> ChunkedInputStream(input)

                    else -> respHeaders["content-length"]?.trim()?.toLongOrNull()?.let { len ->
                        if (len < 0) input else BoundedInputStream(input, len)
                    } ?: input
                }
                return WebHttpResponse(
                    code = code,
                    headers = respHeaders,
                    contentType = respHeaders["content-type"],
                    stream = rawBody,
                    closeAction = {
                        runCatching { rawBody.close() }
                        runCatching { input.close() }
                        runCatching { activeSocket.close() }
                        runCatching { plain.close() }
                    },
                )
            } catch (t: Throwable) {
                runCatching { activeSocket.close() }
                throw t
            }
        } catch (t: Throwable) {
            runCatching { plain.close() }
            throw t
        }
    }

    companion object {
        fun isLiteralIp(host: String): Boolean {
            val h = host.trim().removePrefix("[").removeSuffix("]")
            if (h.isEmpty()) return false
            if (h.contains(':')) return runCatching { java.net.InetAddress.getByName(h).address.size == 16 }.getOrDefault(false)
            return h.matches(Regex("""^(?:0[xX][0-9a-fA-F]+|[0-9]+)(?:\.(?:0[xX][0-9a-fA-F]+|[0-9]+)){0,3}$"""))
        }

        fun buildHostHeader(host: String, port: Int, scheme: String): String {
            val cleanHost = host.trim().removePrefix("[").removeSuffix("]")
            val h = if (cleanHost.contains(':')) "[$cleanHost]" else cleanHost
            val defaultPort = (scheme == "http" && port == 80) || (scheme == "https" && port == 443)
            return if (defaultPort) h else "$h:$port"
        }
    }

    private fun readHttpLine(input: InputStream, maxBytes: Int): String? {
        val buf = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) {
                if (buf.size() == 0) return null
                break
            }
            if (b == '\n'.code) break
            if (b != '\r'.code) buf.write(b)
            if (buf.size() > maxBytes) throw IOException("HTTP header line too long")
        }
        return buf.toString(Charsets.ISO_8859_1)
    }

    private class BoundedInputStream(private val delegate: InputStream, private var remaining: Long) : InputStream() {
        override fun read(): Int = if (remaining <= 0L) -1 else delegate.read().also { if (it >= 0) remaining-- }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0L) return -1
            val n = delegate.read(b, off, minOf(len.toLong(), remaining).toInt())
            if (n > 0) remaining -= n
            return n
        }

        override fun close() = delegate.close()
    }

    private class ChunkedInputStream(input: InputStream) : InputStream() {
        private val delegate = input
        private var remainingInChunk = 0L
        private var finished = false

        override fun read(): Int {
            val one = ByteArray(1)
            val n = read(one, 0, 1)
            return if (n < 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (finished) return -1
            if (remainingInChunk == 0L) {
                val line = readAsciiLine(delegate, 8 * 1024) ?: run {
                    finished = true
                    return -1
                }
                val hex = line.substringBefore(';').trim()
                val size = hex.toLongOrNull(16) ?: throw IOException("Malformed chunk size")
                if (size <= 0L) {
                    // Consume trailing trailers until blank line.
                    while (true) {
                        val trailer = readAsciiLine(delegate, 8 * 1024) ?: break
                        if (trailer.isEmpty()) break
                    }
                    finished = true
                    return -1
                }
                remainingInChunk = size
            }
            val n = delegate.read(b, off, minOf(len.toLong(), remainingInChunk).toInt())
            if (n < 0) throw IOException("Unexpected EOF inside HTTP chunk")
            remainingInChunk -= n
            if (remainingInChunk == 0L) {
                readAsciiLine(delegate, 8 * 1024) // trailing CRLF after chunk data
            }
            return n
        }

        override fun close() = delegate.close()

        private fun readAsciiLine(input: InputStream, maxBytes: Int): String? {
            val buf = ByteArrayOutputStream()
            while (true) {
                val c = input.read()
                if (c < 0) return if (buf.size() == 0) null else buf.toString(Charsets.ISO_8859_1)
                if (c == '\n'.code) return buf.toString(Charsets.ISO_8859_1)
                if (c != '\r'.code) buf.write(c)
                if (buf.size() > maxBytes) throw IOException("Chunk header too long")
            }
        }
    }
}
