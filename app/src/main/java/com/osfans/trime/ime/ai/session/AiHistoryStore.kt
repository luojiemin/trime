/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.ai.session

import com.osfans.trime.ime.ai.provider.AiChatMessage
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.StandardCopyOption

object AiHistorySanitizer {
    private val DATA_IMAGE_RE = Regex("data:image/[A-Za-z0-9.+-]+;base64,[A-Za-z0-9+/=\\s]+", RegexOption.IGNORE_CASE)
    private val BASE64_BLOB_RE = Regex("[A-Za-z0-9+/]{240,}={0,2}")
    private val SK_KEY_RE = Regex("\\b(sk|pk)-[A-Za-z0-9_-]{8,}")
    private val GOOGLE_KEY_RE = Regex("\\bAIza[A-Za-z0-9_-]{10,}")
    private val BEARER_RE = Regex("\\bBearer\\s+[A-Za-z0-9._~+/=-]{4,}", RegexOption.IGNORE_CASE)
    private val JWT_RE = Regex("\\beyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{6,}\\.[A-Za-z0-9_-]{4,}")
    private val QUERY_SECRET_RE = Regex("([?&\\s]|^)((?:token|api_key|apikey|access_token|password|secret)=)[^&\\s#]+", RegexOption.IGNORE_CASE)

    const val MAX_STORED_MESSAGE_CHARS = 12_000

    fun sanitizeText(raw: String, maxChars: Int = MAX_STORED_MESSAGE_CHARS): String = raw
        .replace(DATA_IMAGE_RE, "[图片数据不保存]")
        .replace(BASE64_BLOB_RE, "[长编码块已省略]")
        .replace(BEARER_RE, "Bearer [REDACTED]")
        .replace(JWT_RE, "[JWT已脱敏]")
        .replace(QUERY_SECRET_RE, "$1$2[REDACTED]")
        .replace(SK_KEY_RE, "[REDACTED_KEY]")
        .replace(GOOGLE_KEY_RE, "[REDACTED_KEY]")
        .take(maxChars.coerceAtLeast(1))

    fun sanitizeMessage(m: AiChatMessage): AiChatMessage = m.copy(
        content = sanitizeText(m.content),
        error = m.error?.let { sanitizeText(it, 300) },
    )

    fun sanitizeSession(s: AiChatSession): AiChatSession = s.copy(
        title = sanitizeText(s.title, 60),
        lastError = s.lastError?.let { sanitizeText(it, 300) },
        messages = s.messages.map { sanitizeMessage(it) },
    )
}

object AiHistoryPolicy {
    const val RETENTION_7D = "7"
    const val RETENTION_30D = "30"
    const val RETENTION_FOREVER = "forever"
    const val DEFAULT_RETENTION = RETENTION_30D
    const val DAY_MS = 86_400_000L
    const val DEFAULT_MAX_SESSIONS = 100
    const val DEFAULT_MAX_TOTAL_CHARS = 500_000

    fun retentionWindowMs(setting: String?): Long? = when (setting) {
        RETENTION_7D -> 7 * DAY_MS
        RETENTION_FOREVER -> null
        else -> 30 * DAY_MS
    }

    fun sessionChars(s: AiChatSession): Int = s.title.length + s.messages.sumOf { it.content.length + (it.error?.length ?: 0) }

    private val ORDER_DESC = compareByDescending<AiChatSession> { it.updatedAtMs }.thenBy { it.sessionId }

    fun prune(
        sessions: List<AiChatSession>,
        nowMs: Long,
        retentionSetting: String?,
        maxSessions: Int = DEFAULT_MAX_SESSIONS,
        maxTotalChars: Int = DEFAULT_MAX_TOTAL_CHARS,
    ): List<AiChatSession> {
        val window = retentionWindowMs(retentionSetting)
        val nonExpired = sessions.filter { s -> window == null || nowMs - s.updatedAtMs <= window }
        val sorted = nonExpired.sortedWith(ORDER_DESC).toMutableList()
        val capCount = maxSessions.coerceAtLeast(1)
        val capChars = maxTotalChars.coerceAtLeast(64)
        while (sorted.size > capCount) sorted.removeAt(sorted.lastIndex)

        var total = sorted.sumOf { sessionChars(it) }
        while (sorted.size > 1 && total > capChars) {
            val removed = sorted.removeAt(sorted.lastIndex)
            total -= sessionChars(removed)
        }
        if (sorted.size == 1 && sessionChars(sorted[0]) > capChars) {
            var one = sorted[0].copy(title = sorted[0].title.take((capChars / 8).coerceAtLeast(1)))
            var msgs = one.messages
            while (msgs.isNotEmpty() && sessionChars(one.copy(messages = msgs)) > capChars) {
                if (msgs.size > 1) {
                    msgs = msgs.drop(1)
                } else {
                    val room = (capChars - one.title.length - msgs[0].error.orEmpty().length - 8).coerceAtLeast(0)
                    msgs = listOf(msgs[0].copy(content = msgs[0].content.take(room)))
                }
            }
            one = one.copy(messages = msgs)
            sorted[0] = one
        }
        return sorted
    }

    fun search(sessions: List<AiChatSession>, query: String, limit: Int = 50): List<AiChatSession> {
        val q = query.trim()
        return sessions.sortedWith(ORDER_DESC)
            .filter { s -> q.isEmpty() || s.title.contains(q, ignoreCase = true) || s.messages.any { it.content.contains(q, ignoreCase = true) } }
            .take(limit.coerceAtLeast(1))
    }

    fun previewOf(s: AiChatSession, maxChars: Int = 80): String {
        val msg = s.messages.lastOrNull { it.error == null && it.content.isNotBlank() } ?: s.messages.firstOrNull()
        val raw = msg?.content?.replace(Regex("\\s+"), " ")?.trim().orEmpty()
        return if (s.lastTruncated) "（上次截断）" + raw.take(maxChars) else raw.take(maxChars).ifBlank { "（暂无正文）" }
    }

    fun titleFor(raw: String, maxChars: Int = 36): String = raw.replace(Regex("\\s+"), " ").trim().take(maxChars).ifBlank { "新对话" }
}

interface AiHistoryRepository {
    fun list(nowMs: Long = System.currentTimeMillis()): List<AiChatSession>
    fun get(sessionId: String): AiChatSession?
    fun upsert(session: AiChatSession, nowMs: Long = System.currentTimeMillis()): AiChatSession?
    fun delete(sessionId: String): Boolean
    fun clearAll()
    fun search(query: String, nowMs: Long = System.currentTimeMillis(), limit: Int = 50): List<AiChatSession> = AiHistoryPolicy.search(list(nowMs), query, limit)
}

class InMemoryAiHistoryRepository(
    private val retentionSetting: () -> String = { AiHistoryPolicy.DEFAULT_RETENTION },
    private val maxSessions: Int = AiHistoryPolicy.DEFAULT_MAX_SESSIONS,
    private val maxTotalChars: Int = AiHistoryPolicy.DEFAULT_MAX_TOTAL_CHARS,
) : AiHistoryRepository {
    private val lock = Any()
    private var items: List<AiChatSession> = emptyList()

    override fun list(nowMs: Long): List<AiChatSession> = synchronized(lock) {
        items = AiHistoryPolicy.prune(items, nowMs, retentionSetting(), maxSessions, maxTotalChars)
        items
    }

    override fun get(sessionId: String): AiChatSession? = synchronized(lock) {
        items.firstOrNull { it.sessionId == sessionId }
    }

    override fun upsert(session: AiChatSession, nowMs: Long): AiChatSession? = synchronized(lock) {
        val clean = AiHistorySanitizer.sanitizeSession(session)
        items = AiHistoryPolicy.prune(items.filterNot { it.sessionId == clean.sessionId } + clean, nowMs, retentionSetting(), maxSessions, maxTotalChars)
        items.firstOrNull { it.sessionId == clean.sessionId }
    }

    override fun delete(sessionId: String): Boolean = synchronized(lock) {
        val next = items.filterNot { it.sessionId == sessionId }
        val changed = next.size != items.size
        items = next
        changed
    }

    override fun clearAll() {
        synchronized(lock) { items = emptyList() }
    }
}

class FileAiHistoryRepository(
    private val dir: File,
    private val retentionSetting: () -> String = { AiHistoryPolicy.DEFAULT_RETENTION },
    private val maxSessions: Int = AiHistoryPolicy.DEFAULT_MAX_SESSIONS,
    private val maxTotalChars: Int = AiHistoryPolicy.DEFAULT_MAX_TOTAL_CHARS,
) : AiHistoryRepository {
    @Serializable
    private data class Envelope(val sessions: List<AiChatSession> = emptyList())

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }
    private val lock = Any()
    private val targetFile: File get() = File(dir, FILE_NAME)
    private var cached: List<AiChatSession>? = null

    override fun list(nowMs: Long): List<AiChatSession> = synchronized(lock) {
        val current = cached ?: loadFromDisk()
        val pruned = AiHistoryPolicy.prune(current, nowMs, retentionSetting(), maxSessions, maxTotalChars)
        if (pruned != current) {
            cached = pruned
            saveToDisk(pruned)
        } else {
            cached = current
        }
        pruned
    }

    override fun get(sessionId: String): AiChatSession? = list().firstOrNull { it.sessionId == sessionId }

    override fun upsert(session: AiChatSession, nowMs: Long): AiChatSession? = synchronized(lock) {
        val clean = AiHistorySanitizer.sanitizeSession(session)
        val current = cached ?: loadFromDisk()
        val merged = current.filterNot { it.sessionId == clean.sessionId } + clean
        val pruned = AiHistoryPolicy.prune(merged, nowMs, retentionSetting(), maxSessions, maxTotalChars)
        cached = pruned
        saveToDisk(pruned)
        pruned.firstOrNull { it.sessionId == clean.sessionId }
    }

    override fun delete(sessionId: String): Boolean = synchronized(lock) {
        val current = cached ?: loadFromDisk()
        val next = current.filterNot { it.sessionId == sessionId }
        if (next.size != current.size) {
            cached = next
            saveToDisk(next)
            true
        } else {
            false
        }
    }

    override fun clearAll(): Unit = synchronized(lock) {
        cached = emptyList()
        saveToDisk(emptyList())
        File(dir, "$FILE_NAME.tmp").delete()
    }

    fun storageFilePath(): String = targetFile.absolutePath

    private fun loadFromDisk(): List<AiChatSession> = runCatching {
        if (!targetFile.isFile) return@runCatching emptyList()
        json.decodeFromString(Envelope.serializer(), targetFile.readText(Charsets.UTF_8)).sessions
    }.getOrDefault(emptyList())

    private fun saveToDisk(items: List<AiChatSession>) {
        runCatching {
            dir.mkdirs()
            val tmp = File(dir, "$FILE_NAME.tmp")
            tmp.writeText(json.encodeToString(Envelope.serializer(), Envelope(items)), Charsets.UTF_8)
            val moved = runCatching {
                java.nio.file.Files.move(tmp.toPath(), targetFile.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                true
            }.getOrDefault(false)
            if (!moved) {
                java.nio.file.Files.move(tmp.toPath(), targetFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        }
    }

    companion object {
        const val FILE_NAME = "ai_chat_history.json"
    }
}
