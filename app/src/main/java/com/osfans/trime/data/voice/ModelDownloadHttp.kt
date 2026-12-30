/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.data.voice

import java.net.HttpURLConnection
import java.net.URL

/** Bounded manual HTTPS-only redirects with instanceFollowRedirects=false on every HttpURLConnection. */
object ModelDownloadHttp {
    private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)

    fun openHttpsWithSafeRedirects(
        startUrl: String,
        connectTimeoutMs: Int = 20_000,
        readTimeoutMs: Int = 60_000,
        maxHops: Int = 5,
    ): HttpURLConnection {
        var current = URL(startUrl)
        require(current.protocol.equals("https", ignoreCase = true)) { "模型下载仅允许 https 地址" }
        for (hop in 0..maxHops) {
            val conn = current.openConnection() as HttpURLConnection
            conn.connectTimeout = connectTimeoutMs
            conn.readTimeout = readTimeoutMs
            conn.instanceFollowRedirects = false
            val code = try {
                conn.responseCode
            } catch (t: Throwable) {
                runCatching { conn.disconnect() }
                throw t
            }
            if (code in REDIRECT_CODES) {
                val loc = conn.getHeaderField("Location")
                runCatching { conn.disconnect() }
                if (loc.isNullOrBlank() || hop == maxHops) throw IllegalStateException("模型下载重定向超过上限或缺少目标")
                val next = URL(current, loc)
                require(next.protocol.equals("https", ignoreCase = true)) { "模型下载重定向拒绝非 https 目标" }
                current = next
                continue
            }
            return conn
        }
        throw IllegalStateException("模型下载重定向超过上限")
    }
}
