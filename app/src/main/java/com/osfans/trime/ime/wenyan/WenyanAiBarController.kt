/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.wenyan

import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceManager
import com.osfans.trime.data.prefs.AppPrefs
import com.osfans.trime.data.theme.ThemeScope
import com.osfans.trime.ime.ai.provider.AiCallResult
import com.osfans.trime.ime.ai.provider.AiChatRequest
import com.osfans.trime.ime.ai.provider.AiProviderId
import com.osfans.trime.ime.ai.provider.AiProviders
import com.osfans.trime.ime.ai.provider.ProviderEndpointResolver
import com.osfans.trime.ime.ai.provider.completeText
import com.osfans.trime.ime.core.TrimeInputMethodService
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.kodein.di.DI
import org.kodein.di.DIAware
import org.kodein.di.instance
import splitties.dimensions.dp

class WenyanAiBarController(
    override val di: DI,
    private val service: TrimeInputMethodService,
    private val themeScope: ThemeScope,
    private val onBarHeightChanged: (Int) -> Unit,
) : DIAware {
    private val rime: com.osfans.trime.daemon.RimeSession by instance()
    private val prefs: SharedPreferences = PreferenceManager.getDefaultSharedPreferences(service)

    private val container = LinearLayout(service).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(service.dp(6), service.dp(2), service.dp(6), service.dp(2))
    }
    private val scrollView = HorizontalScrollView(service).apply {
        isHorizontalScrollBarEnabled = false
        addView(container)
        setBackgroundColor(themeScope.colors.candidateBackground)
        visibility = View.GONE
    }
    val root: View get() = scrollView

    private var refreshJob: Job? = null
    private var collectJob: Job? = null
    private val barHeightPx = service.dp(34)
    private var localThemeRecs: List<String> = emptyList()
    private var lastAiState: WenyanAiUiState = WenyanAiUiState.Idle
    private var lastRenderedSignature: String = ""
    private var lastResolvedQuery: String = ""

    private val dictText: String by lazy {
        runCatching {
            service.assets.open("shared/wenyan_poem.dict.yaml").bufferedReader(Charsets.UTF_8).use { it.readText() }
        }.getOrDefault("")
    }
    private val localCorpus: Set<String> by lazy { WenyanAiResponseParser.parseLocalCorpusLines(dictText) }
    private val allPoemLines: List<String> by lazy {
        dictText.lines().filter { l ->
            val p = l.split("\t")
            p.size >= 3 && (p[2].trim() == "100" || p[2].trim() == "85")
        }.map { it.split("\t")[0].trim() }.distinct()
    }
    private val themeMap: Map<String, List<String>> by lazy { WenyanLocalThemeIndex.parseThemeMap(dictText) }

    private val engine: WenyanAiEngine = WenyanAiEngine(
        scope = service.lifecycleScope,
        fetcher = { query -> fetchFromModel(query) },
        localCorpus = localCorpus,
        enabled = { AppPrefs.defaultInstance().kimi.wenyanAiEnabled.getValue() },
        debounceMs = 650L,
        minNetworkIntervalMs = 2000L,
        maxCandidates = 5,
    )

    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == AppPrefs.Kimi.WENYAN_AI_ENABLED || key == AppPrefs.Kimi.WENYAN_AI_PROVIDER) {
            if (key == AppPrefs.Kimi.WENYAN_AI_PROVIDER) {
                engine.clearCache()
            }
            if (!AppPrefs.defaultInstance().kimi.wenyanAiEnabled.getValue()) {
                engine.cancelAll()
            }
            onRimeUpdate()
        }
    }

    init {
        prefs.registerOnSharedPreferenceChangeListener(prefListener)
        collectJob = service.lifecycleScope.launch {
            engine.ui.collect { state ->
                lastAiState = state
                renderCombined()
            }
        }
    }

    private data class RimeSnapshot(
        val schema: String,
        val raw: String,
        val cands: List<String>,
        val preeditCjk: String?,
    )

    fun onRimeUpdate() {
        refreshJob?.cancel()
        refreshJob = service.lifecycleScope.launch {
            val snapshot = runCatching {
                rime.runOnReady {
                    val schema = statusCached.schemaId
                    val raw = if (schema == "wenyan_poem") getRawInput() else ""
                    val cands: List<String> = if (schema == "wenyan_poem") runCatching { getCandidates(0, 5).map { it.text } }.getOrDefault(emptyList()) else emptyList()
                    val preeditCjk: String? = if (schema == "wenyan_poem") {
                        listOfNotNull(compositionCached.commitTextPreview, compositionCached.preedit).firstOrNull { WenyanLocalThemeIndex.hasCjk(it) }
                    } else {
                        null
                    }
                    RimeSnapshot(schema, raw, cands, preeditCjk)
                }
            }.getOrNull()

            if (snapshot == null || snapshot.schema != "wenyan_poem") {
                localThemeRecs = emptyList()
                lastResolvedQuery = ""
                engine.cancelAll()
                renderCombined()
                return@launch
            }
            val raw = snapshot.raw
            val cands = snapshot.cands
            val preeditCjk = snapshot.preeditCjk
            val firstChineseCandidate = cands.firstOrNull { WenyanLocalThemeIndex.isCleanChineseQuery(it) }
            val resolved = WenyanLocalThemeIndex.resolveQuery(raw, preeditCjk, firstChineseCandidate, WenyanCommittedTopics.lastTopic)

            val aiEnabled = AppPrefs.defaultInstance().kimi.wenyanAiEnabled.getValue()
            if (resolved != null) {
                lastResolvedQuery = resolved.first
                localThemeRecs = WenyanLocalThemeIndex.recommendByQuery(themeMap, allPoemLines, resolved.first, maxItems = 3)
                    .filter { it != resolved.first }
                    .take(2)
                if (aiEnabled) {
                    engine.submit(resolved.first)
                } else {
                    if (lastAiState !is WenyanAiUiState.Idle) {
                        engine.cancelAll()
                        lastAiState = WenyanAiUiState.Idle
                    }
                }
            } else {
                localThemeRecs = emptyList()
                lastResolvedQuery = ""
                engine.cancelAll()
                lastAiState = WenyanAiUiState.Idle
            }
            renderCombined()
        }
    }

    fun onInputSessionEnded() {
        refreshJob?.cancel()
        localThemeRecs = emptyList()
        lastResolvedQuery = ""
        WenyanCommittedTopics.clear()
        engine.cancelAll()
        lastAiState = WenyanAiUiState.Idle
        renderCombined()
    }

    fun destroy() {
        collectJob?.cancel()
        collectJob = null
        onInputSessionEnded()
        prefs.unregisterOnSharedPreferenceChangeListener(prefListener)
    }

    private suspend fun fetchFromModel(query: String): String {
        val pId = AiProviderId.fromWire(AppPrefs.defaultInstance().kimi.wenyanAiProvider.getValue())
        val ep = ProviderEndpointResolver.resolve(service, pId, vision = false)
        val key = ep.apiKey
        if (key.isNullOrBlank()) throw IllegalStateException("未配置 ${pId.displayName} API Key")
        val provider = AiProviders.create(pId)
        val request = AiChatRequest(
            model = ep.model,
            systemPrompt = WenyanAiPrompt.SYSTEM_PROMPT,
            userText = WenyanAiPrompt.userPrompt(query, 5),
            jsonMode = true,
            reasoningEffort = "low",
        )
        return when (val res = provider.completeText(ep.baseUrl, key, request)) {
            is AiCallResult.Success -> res.text
            is AiCallResult.Failure -> throw IllegalStateException(res.message.take(100))
        }
    }

    private fun renderCombined() {
        val aiItems = (lastAiState as? WenyanAiUiState.Ready)?.items.orEmpty()
        val aiFailed = lastAiState is WenyanAiUiState.Failed
        val sig = "$localThemeRecs|$aiItems|$aiFailed|$lastResolvedQuery"
        if (sig == lastRenderedSignature) return
        lastRenderedSignature = sig

        container.removeAllViews()
        if (localThemeRecs.isEmpty() && aiItems.isEmpty() && !aiFailed) {
            scrollView.visibility = View.GONE
            onBarHeightChanged(0)
            return
        }

        for (poem in localThemeRecs) {
            addChip(
                tag = "本地推荐",
                text = poem,
                backgroundTint = themeScope.colors.candidateBackground,
                textTint = themeScope.colors.keyTextColor,
                border = true,
                desc = "本地主题推荐诗句：$poem",
            ) { commitItem(poem) }
        }
        for (item in aiItems) {
            val bg = if (item.verifiedLocal && item.kind == WenyanAiKind.QUOTE) themeScope.colors.candidateBackground else themeScope.colors.hilitedCandidateBackColor
            addChip(
                tag = item.uiTag,
                text = item.text,
                backgroundTint = bg,
                textTint = if (item.kind == WenyanAiKind.STYLE) Color.rgb(0x1B, 0x5E, 0x20) else themeScope.colors.keyTextColor,
                border = item.kind == WenyanAiKind.STYLE || !item.verifiedLocal,
                desc = "${item.uiTag}，出处：${item.sourceLabel}，正文：${item.text}",
            ) { commitItem(item.text) }
        }
        if (aiFailed && aiItems.isEmpty()) {
            val tv = TextView(service).apply {
                text = "AI暂不可用·本地推荐可用"
                textSize = 11f
                setTextColor(themeScope.colors.commentTextColor)
                gravity = android.view.Gravity.CENTER
                setPadding(service.dp(4), 0, 0, 0)
                isClickable = true
                isFocusable = false
                setOnClickListener {
                    engine.cancelAll()
                    lastAiState = WenyanAiUiState.Idle
                    renderCombined()
                }
            }
            container.addView(tv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, service.dp(28)))
        }
        scrollView.visibility = View.VISIBLE
        onBarHeightChanged(barHeightPx)
    }

    private fun addChip(
        tag: String,
        text: String,
        backgroundTint: Int,
        textTint: Int,
        border: Boolean,
        desc: String,
        onClick: () -> Unit,
    ) {
        val chip = TextView(service).apply {
            this.text = "$tag｜$text"
            textSize = 11f
            maxLines = 1
            gravity = android.view.Gravity.CENTER
            setPadding(service.dp(8), 0, service.dp(8), 0)
            setTextColor(textTint)
            background = GradientDrawable().apply {
                cornerRadius = service.dp(6).toFloat()
                setColor(backgroundTint)
                if (border) setStroke(service.dp(1), themeScope.colors.commentTextColor)
            }
            contentDescription = desc
            isClickable = true
            isFocusable = false
            setOnClickListener { onClick() }
        }
        container.addView(chip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, service.dp(28)).apply { marginEnd = service.dp(6) })
    }

    private fun commitItem(text: String) {
        try {
            service.currentInputConnection?.setComposingText("", 1)
        } catch (_: Exception) {
        }
        service.postRimeJob { clearComposition() }
        service.commitText(text)
        engine.cancelAll()
        lastAiState = WenyanAiUiState.Idle
        localThemeRecs = emptyList()
        lastResolvedQuery = ""
        renderCombined()
    }
}
