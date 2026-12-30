/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.wenyan

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

enum class WenyanAiKind { QUOTE, STYLE }

object WenyanAiTags {
    const val LOCAL = "本地典籍"
    const val AI_QUOTE = "AI引文"
    const val AI_QUOTE_UNVERIFIED = "AI引文·待核"
    const val AI_STYLE = "AI仿古/生成"
}

data class WenyanAiCandidate(
    val text: String,
    val kind: WenyanAiKind,
    val source: String,
    val meaning: String,
    val verifiedLocal: Boolean,
) {
    val uiTag: String = when {
        kind == WenyanAiKind.STYLE -> WenyanAiTags.AI_STYLE
        verifiedLocal -> WenyanAiTags.AI_QUOTE
        else -> WenyanAiTags.AI_QUOTE_UNVERIFIED
    }

    val sourceLabel: String = when {
        kind == WenyanAiKind.STYLE -> "仿古/生成"
        verifiedLocal -> source.ifBlank { "本地典籍已收录" }
        else -> "出处待核"
    }
}

sealed interface WenyanAiUiState {
    data object Idle : WenyanAiUiState

    data class Loading(val query: String) : WenyanAiUiState

    data class Ready(
        val query: String,
        val items: List<WenyanAiCandidate>,
        val fromCache: Boolean = false,
    ) : WenyanAiUiState

    data class Failed(
        val query: String,
        val reason: String,
        val parseFailure: Boolean = false,
    ) : WenyanAiUiState
}

object WenyanAiPrompt {
    val SYSTEM_PROMPT: String = """
你是中国古典文学助手。用户输入的是一个中文主题词、意象词或短句（来自输入法当前中文候选、预编辑或用户刚提交的主题词），不是拼音字母。
请围绕该中文主题或短句的含义，给出最相关的中文古诗名句、古文名句、典故表达或仿古短句。
规则：
1. 只输出一个 JSON 对象，不要 markdown 代码块标记，不要多余解释文字。
2. JSON 格式严格为：{"items":[{"text":"正文","source":"出处","meaning":"简短释义","type":"quote|allusion|style"}]}
   - type 为 quote 或 allusion 时代表真实引文/典故，source 必须填你有把握的出处（作者《篇名》）；没有把握出处或属于自拟改写时，type 必须用 style。
   - type 为 style 代表仿古或新生成表达，source 填「原创仿古」。
   - 正文 text 控制在 2 到 28 个汉字以内，不要带句末标点。
   - 最多返回 5 条，按相关度排序，不要重复。
""".trim()

    fun userPrompt(query: String, maxItems: Int): String = "中文主题/短句：$query\n请围绕该中文主题或短句联想相关表达，最多返回 ${maxItems.coerceIn(1, 8)} 条候选 JSON。"
}

object WenyanAiResponseParser {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    fun extractJsonObjectText(raw: String): String? {
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return raw.substring(start, end + 1)
    }

    fun parse(
        raw: String,
        maxItems: Int,
        localCorpus: Set<String>,
    ): List<WenyanAiCandidate>? {
        val block = extractJsonObjectText(raw) ?: return null
        val obj = try {
            json.parseToJsonElement(block) as? JsonObject
        } catch (_: Exception) {
            null
        } ?: return null
        val arr = obj["items"] as? JsonArray ?: return null
        val cap = maxItems.coerceIn(1, 8)
        val seen = mutableSetOf<String>()
        val result = mutableListOf<WenyanAiCandidate>()
        for (el in arr) {
            val item = el as? JsonObject ?: continue
            val textRaw = str(item["text"]) ?: continue
            val text = textRaw.trim().trim('「', '」', '“', '”', '"', '\'').trim()
            if (text.length < 2 || text.length > 40) continue
            val norm = normalize(text)
            if (norm.isEmpty() || !seen.add(norm)) continue
            val typeRaw = (str(item["type"]) ?: "").lowercase()
            val kind = if (typeRaw in setOf("style", "imitation", "imitate", "gen", "write")) {
                WenyanAiKind.STYLE
            } else {
                WenyanAiKind.QUOTE
            }
            val source = (str(item["source"]) ?: "").take(40)
            val meaning = (str(item["meaning"]) ?: "").take(80)
            val verified = kind == WenyanAiKind.QUOTE && isVerifiedInLocalCorpus(text, localCorpus)
            result.add(WenyanAiCandidate(text, kind, source, meaning, verified))
            if (result.size >= cap) break
        }
        return result
    }

    fun normalize(text: String): String = text.filter { it.isLetterOrDigit() }

    fun isVerifiedInLocalCorpus(text: String, localCorpus: Set<String>): Boolean {
        val norm = normalize(text)
        if (norm.isEmpty()) return false
        if (localCorpus.any { normalize(it) == norm }) return true
        if (norm.length >= 4 && localCorpus.any { normalize(it).contains(norm) }) return true
        if (norm.length >= 5 && localCorpus.any { norm.contains(normalize(it)) }) return true
        return false
    }

    fun parseLocalCorpusLines(dictText: String): Set<String> {
        val lines = dictText.lines()
        val start = lines.indexOfFirst { it.trim() == "..." }
        if (start < 0) return emptySet()
        val out = mutableSetOf<String>()
        for (i in start + 1 until lines.size) {
            val line = lines[i]
            if (line.isBlank() || line.startsWith("#")) continue
            val parts = line.split("\t")
            if (parts.size >= 3 && parts[2].trim() == "100" && parts[0].isNotBlank()) {
                out.add(parts[0].trim())
            }
        }
        return out
    }

    private fun str(el: kotlinx.serialization.json.JsonElement?): String? {
        if (el == null || el is JsonNull) return null
        return (el as? JsonPrimitive)?.contentOrNull
    }
}

class WenyanAiEngine(
    private val scope: CoroutineScope,
    private val fetcher: suspend (String) -> String,
    private val localCorpus: Set<String>,
    private val enabled: () -> Boolean,
    private val debounceMs: Long = 650L,
    private val minNetworkIntervalMs: Long = 2000L,
    private val cacheTtlMs: Long = 600_000L,
    private val cacheMaxSize: Int = 50,
    private val maxCandidates: Int = 5,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val _ui = MutableStateFlow<WenyanAiUiState>(WenyanAiUiState.Idle)
    val ui: StateFlow<WenyanAiUiState> = _ui

    private data class CacheEntry(val createdAt: Long, val items: List<WenyanAiCandidate>)

    private val cacheLock = Any()
    private val cache = LinkedHashMap<String, CacheEntry>(16, 0.75f, true)

    private var job: Job? = null
    private var generation = 0L
    private var lastNetworkAt = 0L
    private var activeQuery: String? = null

    fun submit(queryRaw: String) {
        if (!enabled()) {
            cancelAll()
            return
        }
        val query = sanitizeQuery(queryRaw)
        if (query.isEmpty()) {
            cancelAll()
            return
        }
        if (job?.isActive == true && activeQuery == query) return
        val myGen = ++generation
        job?.cancel()
        activeQuery = query
        _ui.value = WenyanAiUiState.Loading(query)

        job = scope.launch {
            delay(debounceMs)
            if (!isStillCurrent(myGen)) return@launch
            val now0 = clock()
            val cached: List<WenyanAiCandidate>? = synchronized(cacheLock) {
                val entry = cache[query]
                if (entry != null && now0 - entry.createdAt <= cacheTtlMs) entry.items else null
            }
            if (cached != null) {
                if (isStillCurrent(myGen)) _ui.value = WenyanAiUiState.Ready(query, cached, fromCache = true)
                return@launch
            }

            val waitMs = (minNetworkIntervalMs - (clock() - lastNetworkAt)).coerceAtLeast(0L)
            if (waitMs > 0) delay(waitMs)
            if (!isStillCurrent(myGen)) return@launch

            lastNetworkAt = clock()
            val raw: String = try {
                fetcher(query)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                if (isStillCurrent(myGen)) {
                    _ui.value = WenyanAiUiState.Failed(query, "AI 请求失败（${e.javaClass.simpleName}），已回退本地典籍")
                }
                return@launch
            }
            if (!isStillCurrent(myGen)) return@launch

            val parsed = WenyanAiResponseParser.parse(raw, maxCandidates, localCorpus)
            if (parsed == null) {
                _ui.value = WenyanAiUiState.Failed(query, "AI 返回格式非 JSON，已回退本地典籍", parseFailure = true)
                return@launch
            }
            if (parsed.isEmpty()) {
                _ui.value = WenyanAiUiState.Ready(query, emptyList(), fromCache = false)
                return@launch
            }
            synchronized(cacheLock) {
                cache[query] = CacheEntry(clock(), parsed)
                while (cache.size > cacheMaxSize) {
                    val eldest = cache.entries.firstOrNull()?.key ?: break
                    cache.remove(eldest)
                }
            }
            if (isStillCurrent(myGen)) _ui.value = WenyanAiUiState.Ready(query, parsed, fromCache = false)
        }
    }

    fun cancelAll() {
        generation++
        job?.cancel()
        job = null
        activeQuery = null
        _ui.value = WenyanAiUiState.Idle
    }

    fun clearCache() {
        synchronized(cacheLock) { cache.clear() }
    }

    fun cacheSize(): Int = synchronized(cacheLock) { cache.size }

    private suspend fun isStillCurrent(myGen: Long): Boolean = currentCoroutineContext().isActive && myGen == generation

    companion object {
        fun sanitizeQuery(raw: String): String = raw.trim().replace("'", "").filter { it.isLetter() }.take(48).lowercase()
    }
}
