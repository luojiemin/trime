/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.ai.provider

object NetworkErrorSupport {
    const val MAX_AUTO_RETRIES = 1
    const val AUTO_RETRY_DELAY_MS = 1_200L

    private val NETWORK_ERROR_TYPES = setOf(
        "UnknownHostException",
        "SocketTimeoutException",
        "ConnectException",
        "NoRouteToHostException",
    )

    fun isNetworkOrDnsError(errorType: String?, message: String?): Boolean {
        if (!errorType.isNullOrBlank() && errorType in NETWORK_ERROR_TYPES) return true
        val m = message.orEmpty()
        return m.contains("Unable to resolve host", ignoreCase = true) ||
            m.contains("Resolving timed out", ignoreCase = true) ||
            m.contains("Failed to connect to", ignoreCase = true) ||
            m.contains("connect timed out", ignoreCase = true) ||
            (m.contains("timeout", ignoreCase = true) && m.contains("resolving", ignoreCase = true))
    }

    fun userFacingMessage(errorType: String?, message: String?, vpnActive: Boolean): String {
        if (!isNetworkOrDnsError(errorType, message)) {
            return message.orEmpty().ifBlank { "请求失败，请稍后重试" }
        }
        val base = "网络/DNS连接失败，请检查网络后重试"
        return if (vpnActive) "$base（检测到 VPN 已开启，可检查 VPN 的 DNS 或连接状态）" else base
    }

    /** Only auto-retry transient network/DNS errors that failed before any text tokens arrived, bounded. */
    fun shouldAutoRetry(isNetworkError: Boolean, receivedAnyToken: Boolean, attemptIndex: Int): Boolean = isNetworkError && !receivedAnyToken && attemptIndex < MAX_AUTO_RETRIES
}
