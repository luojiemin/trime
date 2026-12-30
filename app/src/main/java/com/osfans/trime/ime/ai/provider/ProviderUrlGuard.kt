/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.ai.provider

import java.net.URI

/** Pure HTTPS endpoint guard for AI providers (no cleartext, no userinfo credentials, no non-http schemes). */
object ProviderUrlGuard {
    fun isHttpsEndpoint(endpoint: String): Boolean {
        val t = endpoint.trim()
        if (t.isEmpty() || t.any { it.isWhitespace() }) return false
        val uri = try {
            URI(t)
        } catch (_: Exception) {
            return false
        }
        val scheme = uri.scheme?.lowercase()
        return scheme == "https" && !uri.host.isNullOrBlank() && uri.rawUserInfo == null
    }
}
