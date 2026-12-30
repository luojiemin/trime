/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.jarvis.security

/** Pure redactor for secrets, tokens, Bearer/JWT credentials and sensitive URL query parameters in logs/errors/storage. */
object SecretRedactor {
    private val BEARER_RE = Regex("\\bBearer\\s+[A-Za-z0-9._~+/=-]{4,}", RegexOption.IGNORE_CASE)
    private val JWT_RE = Regex("\\beyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{6,}\\.[A-Za-z0-9_-]{4,}")
    private val SK_RE = Regex("\\b(?:sk|pk)-[A-Za-z0-9_-]{6,}")
    private val AIza_RE = Regex("\\bAIza[A-Za-z0-9_-]{10,}")
    private val QUERY_SECRET_RE = Regex("([?&\\s]|^)((?:token|api_key|apikey|key|access_token|auth|password|secret)=)[^&\\s#]+", RegexOption.IGNORE_CASE)
    private val DATA_IMAGE_RE = Regex("data:image/[A-Za-z0-9.+-]+;base64,[A-Za-z0-9+/=\\s]+", RegexOption.IGNORE_CASE)
    private val B64_BLOB_RE = Regex("[A-Za-z0-9+/]{240,}={0,2}")

    fun redact(raw: String?, secretValues: List<String> = emptyList(), maxChars: Int = 500): String {
        var out = raw?.takeIf { it.isNotBlank() } ?: ""
        for (secret in secretValues) {
            if (secret.length >= 4) out = out.replace(secret, "***")
        }
        return out
            .replace(DATA_IMAGE_RE, "[图片数据已脱敏]")
            .replace(BEARER_RE, "Bearer [REDACTED]")
            .replace(JWT_RE, "[JWT已脱敏]")
            .replace(SK_RE, "[REDACTED_KEY]")
            .replace(AIza_RE, "[REDACTED_KEY]")
            .replace(QUERY_SECRET_RE, "$1$2[REDACTED]")
            .replace(B64_BLOB_RE, "[长编码块已省略]")
            .take(maxChars.coerceAtLeast(1))
    }
}
