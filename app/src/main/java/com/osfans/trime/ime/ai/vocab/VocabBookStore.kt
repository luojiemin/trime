/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.ai.vocab

import com.osfans.trime.ime.ai.session.AiHistorySanitizer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

@Serializable
data class VocabEntry(
    val id: String,
    val term: String,
    val context: String = "",
    val meaning: String = "",
    val sourceUrl: String = "",
    val pageTitle: String = "",
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val sourcePackage: String = "",
)

object VocabBookPolicy {
    const val MAX_TERM_CHARS = 80
    const val MAX_CONTEXT_CHARS = 600
    const val MAX_MEANING_CHARS = 4_000
    const val DEFAULT_MAX_ENTRIES = 2_000

    fun normalizeTerm(raw: String?): String = raw.orEmpty().replace(Regex("\\s+"), " ").trim()

    fun isWordOrPhrase(termRaw: String?): Boolean {
        val rawTrim = termRaw.orEmpty().trim()
        if (rawTrim.isEmpty() || rawTrim.contains('\n') || rawTrim.contains('\r')) return false
        val t = normalizeTerm(rawTrim)
        if (t.isEmpty() || t.length > MAX_TERM_CHARS) return false
        if (t.any { it in "。！？!?；;" }) return false
        return true
    }

    fun candidateFromBounds(fullText: String?, selectionStart: Int, selectionEnd: Int): String {
        val text = fullText.orEmpty()
        if (text.isEmpty()) return ""
        val s = minOf(selectionStart, selectionEnd)
        val e = maxOf(selectionStart, selectionEnd)
        return if (s >= 0 && e > s && e <= text.length) {
            normalizeTerm(text.substring(s, e))
        } else {
            normalizeTerm(text)
        }
    }

    fun newId(): String = UUID.randomUUID().toString()

    fun cleanEntry(raw: VocabEntry): VocabEntry {
        val term = AiHistorySanitizer.sanitizeText(normalizeTerm(raw.term), MAX_TERM_CHARS).trim()
        require(term.isNotBlank()) { "vocab term must not be blank" }
        return raw.copy(
            term = term,
            context = AiHistorySanitizer.sanitizeText(raw.context.trim(), MAX_CONTEXT_CHARS).trim(),
            meaning = AiHistorySanitizer.sanitizeText(raw.meaning.trim(), MAX_MEANING_CHARS).trim(),
            sourceUrl = AiHistorySanitizer.sanitizeText(raw.sourceUrl.trim(), 300).trim(),
            pageTitle = AiHistorySanitizer.sanitizeText(raw.pageTitle.trim(), 160).trim(),
        )
    }

    private fun sameWordAndContext(a: VocabEntry, b: VocabEntry): Boolean = a.term.equals(b.term, ignoreCase = true) && a.context.trim() == b.context.trim()

    fun upsertMerged(
        current: List<VocabEntry>,
        incoming: VocabEntry,
        nowMs: Long,
        maxEntries: Int = DEFAULT_MAX_ENTRIES,
    ): Pair<List<VocabEntry>, VocabEntry> {
        val clean = cleanEntry(incoming)
        val existing = current.firstOrNull { sameWordAndContext(it, clean) }
        val saved = if (existing != null) {
            existing.copy(
                term = clean.term,
                meaning = clean.meaning.ifBlank { existing.meaning },
                sourceUrl = clean.sourceUrl.ifBlank { existing.sourceUrl },
                pageTitle = clean.pageTitle.ifBlank { existing.pageTitle },
                sourcePackage = clean.sourcePackage.ifBlank { existing.sourcePackage },
                updatedAtMs = nowMs,
            )
        } else {
            clean.copy(
                id = clean.id.ifBlank { newId() },
                createdAtMs = if (clean.createdAtMs > 0L) clean.createdAtMs else nowMs,
                updatedAtMs = nowMs,
            )
        }
        val merged = current.filterNot { it.id == saved.id } + saved
        val pruned = sortAndCap(merged, maxEntries)
        return pruned to saved
    }

    fun sortAndCap(items: List<VocabEntry>, maxEntries: Int = DEFAULT_MAX_ENTRIES): List<VocabEntry> = items.sortedWith(compareByDescending<VocabEntry> { it.updatedAtMs }.thenBy { it.id })
        .take(maxEntries.coerceAtLeast(1))

    fun search(items: List<VocabEntry>, query: String): List<VocabEntry> {
        val q = query.trim().lowercase(Locale.ROOT)
        val sorted = sortAndCap(items, Int.MAX_VALUE)
        if (q.isEmpty()) return sorted
        return sorted.filter { e ->
            e.term.lowercase(Locale.ROOT).contains(q) ||
                e.meaning.lowercase(Locale.ROOT).contains(q) ||
                e.context.lowercase(Locale.ROOT).contains(q) ||
                e.pageTitle.lowercase(Locale.ROOT).contains(q)
        }
    }

    fun shouldRequestAiMeaning(autoSettingEnabled: Boolean, userExplicitTap: Boolean, gateAllowed: Boolean): Boolean = gateAllowed && (autoSettingEnabled || userExplicitTap)

    fun formatTime(ms: Long): String = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(ms))

    fun sourceTextOf(e: VocabEntry): String = listOf(e.pageTitle.trim(), e.sourceUrl.trim()).filter { it.isNotEmpty() }.joinToString(" ").ifBlank { e.sourcePackage.ifBlank { "本机选区" } }

    fun toMarkdown(items: List<VocabEntry>): String {
        val sorted = sortAndCap(items, Int.MAX_VALUE)
        val sb = StringBuilder()
        sb.append("# 本地生词本\n\n共 ").append(sorted.size).append(" 条\n\n")
        for (e in sorted) {
            sb.append("## ").append(e.term.replace("\n", " ")).append("\n\n")
            sb.append("- 释义：").append(if (e.meaning.isBlank()) "（待补充）" else e.meaning.replace("\n", "；")).append('\n')
            if (e.context.isNotBlank()) {
                sb.append("- 语境：").append(e.context.replace("\n", " ")).append('\n')
            }
            sb.append("- 来源：").append(sourceTextOf(e)).append('\n')
            sb.append("- 创建时间：").append(formatTime(e.createdAtMs)).append("\n\n")
        }
        return sb.toString()
    }

    internal fun csvNeutralizeFormula(raw: String): String {
        val firstMeaningful = raw.firstOrNull { !it.isWhitespace() && !it.isISOControl() }
        val hasControlLead = raw.isNotEmpty() && raw[0].isISOControl()
        return if (hasControlLead || firstMeaningful == '=' || firstMeaningful == '+' || firstMeaningful == '-' || firstMeaningful == '@') {
            "'$raw"
        } else {
            raw
        }
    }

    private fun csvCell(raw: String): String {
        val flat = raw.replace("\r\n", " ").replace('\n', ' ').replace('\r', ' ')
        val safe = csvNeutralizeFormula(flat)
        return "\"" + safe.replace("\"", "\"\"") + "\""
    }

    fun toCsv(items: List<VocabEntry>): String {
        val sorted = sortAndCap(items, Int.MAX_VALUE)
        val sb = StringBuilder("term,meaning,context,source,createdAtMs,createdAt\n")
        for (e in sorted) {
            sb.append(
                listOf(
                    csvCell(e.term),
                    csvCell(e.meaning),
                    csvCell(e.context),
                    csvCell(sourceTextOf(e)),
                    e.createdAtMs.toString(),
                    csvCell(formatTime(e.createdAtMs)),
                ).joinToString(","),
            ).append('\n')
        }
        return sb.toString()
    }
}

interface VocabBookRepository {
    fun list(): List<VocabEntry>
    fun get(id: String): VocabEntry?
    fun upsert(entry: VocabEntry, nowMs: Long = System.currentTimeMillis()): VocabEntry
    fun updateMeaning(id: String, meaning: String, nowMs: Long = System.currentTimeMillis()): VocabEntry?
    fun delete(id: String): Boolean
    fun clearAll()
}

class InMemoryVocabBookRepository(
    private val maxEntries: Int = VocabBookPolicy.DEFAULT_MAX_ENTRIES,
) : VocabBookRepository {
    private val lock = Any()
    private var items: List<VocabEntry> = emptyList()

    override fun list(): List<VocabEntry> = synchronized(lock) { items }

    override fun get(id: String): VocabEntry? = synchronized(lock) { items.firstOrNull { it.id == id } }

    override fun upsert(entry: VocabEntry, nowMs: Long): VocabEntry = synchronized(lock) {
        val (next, saved) = VocabBookPolicy.upsertMerged(items, entry, nowMs, maxEntries)
        items = next
        items.firstOrNull { it.id == saved.id } ?: saved
    }

    override fun updateMeaning(id: String, meaning: String, nowMs: Long): VocabEntry? = synchronized(lock) {
        val target = items.firstOrNull { it.id == id } ?: return@synchronized null
        val clean = AiHistorySanitizer.sanitizeText(meaning.trim(), VocabBookPolicy.MAX_MEANING_CHARS).trim()
        val updated = target.copy(meaning = clean, updatedAtMs = nowMs)
        items = VocabBookPolicy.sortAndCap(items.map { if (it.id == id) updated else it }, maxEntries)
        updated
    }

    override fun delete(id: String): Boolean = synchronized(lock) {
        val next = items.filterNot { it.id == id }
        val changed = next.size != items.size
        items = next
        changed
    }

    override fun clearAll() {
        synchronized(lock) { items = emptyList() }
    }
}

class FileVocabBookRepository(
    private val dir: File,
    private val maxEntries: Int = VocabBookPolicy.DEFAULT_MAX_ENTRIES,
) : VocabBookRepository {
    @Serializable
    private data class Envelope(val entries: List<VocabEntry> = emptyList())

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }
    private val lock = Any()
    private val targetFile: File get() = File(dir, FILE_NAME)
    private var cached: List<VocabEntry>? = null

    override fun list(): List<VocabEntry> = synchronized(lock) {
        val current = cached ?: loadFromDisk()
        itemsCurrent(current)
    }

    private fun itemsCurrent(current: List<VocabEntry>): List<VocabEntry> {
        val sorted = VocabBookPolicy.sortAndCap(current, maxEntries)
        if (sorted.size != current.size) {
            cached = sorted
            saveToDisk(sorted)
        }
        return sorted
    }

    override fun get(id: String): VocabEntry? = list().firstOrNull { it.id == id }

    override fun upsert(entry: VocabEntry, nowMs: Long): VocabEntry = synchronized(lock) {
        val (next, saved) = VocabBookPolicy.upsertMerged(cached ?: loadFromDisk(), entry, nowMs, maxEntries)
        cached = next
        saveToDisk(next)
        next.firstOrNull { it.id == saved.id } ?: saved
    }

    override fun updateMeaning(id: String, meaning: String, nowMs: Long): VocabEntry? = synchronized(lock) {
        val current = cached ?: loadFromDisk()
        val target = current.firstOrNull { it.id == id } ?: return@synchronized null
        val clean = AiHistorySanitizer.sanitizeText(meaning.trim(), VocabBookPolicy.MAX_MEANING_CHARS).trim()
        val updated = target.copy(meaning = clean, updatedAtMs = nowMs)
        val next = VocabBookPolicy.sortAndCap(current.map { if (it.id == id) updated else it }, maxEntries)
        cached = next
        saveToDisk(next)
        updated
    }

    override fun delete(id: String): Boolean = synchronized(lock) {
        val current = cached ?: loadFromDisk()
        val next = current.filterNot { it.id == id }
        if (next.size == current.size) return@synchronized false
        cached = next
        saveToDisk(next)
        true
    }

    override fun clearAll() {
        synchronized(lock) {
            cached = emptyList()
            saveToDisk(emptyList())
            File(dir, "$FILE_NAME.tmp").delete()
        }
    }

    private fun loadFromDisk(): List<VocabEntry> = runCatching {
        if (!targetFile.isFile) return@runCatching emptyList()
        val loaded = json.decodeFromString(Envelope.serializer(), targetFile.readText(Charsets.UTF_8)).entries
        VocabBookPolicy.sortAndCap(loaded, maxEntries).also { cached = it }
    }.getOrDefault(emptyList())

    private fun saveToDisk(items: List<VocabEntry>) {
        runCatching {
            dir.mkdirs()
            val tmp = File(dir, "$FILE_NAME.tmp")
            tmp.writeText(json.encodeToString(Envelope.serializer(), Envelope(items)), Charsets.UTF_8)
            val movedAtomically = runCatching {
                java.nio.file.Files.move(
                    tmp.toPath(),
                    targetFile.toPath(),
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                )
                true
            }.getOrDefault(false)
            if (!movedAtomically) {
                val movedFallback = runCatching {
                    java.nio.file.Files.move(
                        tmp.toPath(),
                        targetFile.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    )
                    true
                }.getOrDefault(false)
                if (!movedFallback) {
                    tmp.copyTo(targetFile, overwrite = true)
                    tmp.delete()
                }
            }
        }
    }

    companion object {
        const val FILE_NAME = "vocab_book.json"
    }
}
