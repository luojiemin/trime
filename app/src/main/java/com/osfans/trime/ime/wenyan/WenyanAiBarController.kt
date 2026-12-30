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
import androidx.core.view.isVisible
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

/** Horizontal AI semantic candidate strip below inputBar for wenyan_poem schema. Local candidates stay in Rime bar. */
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
        setOnClickListener {
            engine.cancelAll()
            render(WenyanAiUiState.Idle)
        }
    }
    val root: View get() = scrollView

    private var refreshJob: Job? = null
    private var lastRawQuery = ""
    private val barHeightPx = service.dp(34)

    private val localCorpus: Set<String> by lazy {
        runCatching {
            service.assets.open("shared/wenyan_poem.dict.yaml").bufferedReader(Charsets.UTF_8).use { it.readText() }
        }.map { WenyanAiResponseParser.parseLocalCorpusLines(it) }.getOrDefault(emptySet())
    }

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
            if (!AppPrefs.defaultInstance().kimi.wenyanAiEnabled.getValue()) {
                lastRawQuery = ""
                engine.cancelAll()
            } else {
                onRimeUpdate()
            }
        }
    }

    init {
        prefs.registerOnSharedPreferenceChangeListener(prefListener)
        service.lifecycleScope.launch {
            engine.ui.collect { state -> render(state) }
        }
    }

    fun onRimeUpdate() {
        refreshJob?.cancel()
        refreshJob = service.lifecycleScope.launch {
            val prefsK = AppPrefs.defaultInstance().kimi
            val pair = runCatching { rime.runOnReady { statusCached.schemaId to getRawInput() } }.getOrNull()
            val schemaId = pair?.first.orEmpty()
            if (schemaId != "wenyan_poem" || !prefsK.wenyanAiEnabled.getValue()) {
                lastRawQuery = ""
                engine.cancelAll()
                return@launch
            }
            val raw = (pair?.second ?: "").trim()
            if (raw.isEmpty()) {
                lastRawQuery = ""
                engine.cancelAll()
                return@launch
            }
            lastRawQuery = raw
            engine.submit(raw)
        }
    }

    fun onInputSessionEnded() {
        refreshJob?.cancel()
        lastRawQuery = ""
        engine.cancelAll()
    }

    fun destroy() {
        onInputSessionEnded()
        prefs.unregisterOnSharedPreferenceChangeListener(prefListener)
    }

    private suspend fun fetchFromModel(query: String): String {
        val pId = AiProviderId.fromWire(AppPrefs.defaultInstance().kimi.wenyanAiProvider.getValue())
        val ep = ProviderEndpointResolver.resolve(service, pId, vision = false)
        val key = ep.apiKey
        if (key.isNullOrBlank()) {
            throw IllegalStateException("未配置 ${pId.displayName} API Key")
        }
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

    private fun render(state: WenyanAiUiState) {
        when (state) {
            is WenyanAiUiState.Idle, is WenyanAiUiState.Loading -> {
                container.removeAllViews()
                scrollView.visibility = View.GONE
                onBarHeightChanged(0)
            }

            is WenyanAiUiState.Failed -> {
                container.removeAllViews()
                val hint = TextView(service).apply {
                    text = if (state.parseFailure) "AI返回异常·已回退本地典籍（点击隐藏）" else "AI暂不可用·本地典籍可用（点击隐藏）"
                    textSize = 11f
                    setTextColor(if (state.parseFailure) Color.rgb(0xB5, 0x2B, 0x1F) else themeScope.colors.commentTextColor)
                    gravity = android.view.Gravity.CENTER_VERTICAL
                }
                container.addView(hint, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, barHeightPx))
                scrollView.visibility = View.VISIBLE
                onBarHeightChanged(barHeightPx)
            }

            is WenyanAiUiState.Ready -> {
                container.removeAllViews()
                if (state.items.isEmpty()) {
                    scrollView.visibility = View.GONE
                    onBarHeightChanged(0)
                    return
                }
                val lead = TextView(service).apply {
                    text = "本地典籍见上:"
                    textSize = 11f
                    setTextColor(themeScope.colors.commentTextColor)
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    setPadding(service.dp(4), 0, service.dp(4), 0)
                }
                container.addView(lead, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, barHeightPx))

                state.items.forEach { item ->
                    val chip = TextView(service).apply {
                        text = "${item.uiTag}｜${item.text}"
                        textSize = 11f
                        maxLines = 1
                        gravity = android.view.Gravity.CENTER
                        setPadding(service.dp(8), 0, service.dp(8), 0)
                        setTextColor(if (item.kind == WenyanAiKind.STYLE) Color.rgb(0x1B, 0x5E, 0x20) else themeScope.colors.keyTextColor)
                        background = GradientDrawable().apply {
                            cornerRadius = service.dp(6).toFloat()
                            setColor(if (item.verifiedLocal && item.kind == WenyanAiKind.QUOTE) themeScope.colors.candidateBackground else themeScope.colors.hilitedCandidateBackColor)
                            if (item.kind == WenyanAiKind.STYLE || !item.verifiedLocal) {
                                setStroke(service.dp(1), themeScope.colors.commentTextColor)
                            }
                        }
                        contentDescription = "${item.uiTag}，出处：${item.sourceLabel}，释义：${item.meaning}，正文：${item.text}"
                        isClickable = true
                        isFocusable = false
                        setOnClickListener { commitAiItem(item) }
                    }
                    val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, service.dp(28)).apply {
                        marginEnd = service.dp(6)
                    }
                    container.addView(chip, lp)
                }
                scrollView.visibility = View.VISIBLE
                onBarHeightChanged(barHeightPx)
            }
        }
    }

    private fun commitAiItem(item: WenyanAiCandidate) {
        try {
            service.currentInputConnection?.setComposingText("", 1)
        } catch (_: Exception) {
        }
        service.postRimeJob { clearComposition() }
        service.commitText(item.text)
        engine.cancelAll()
        render(WenyanAiUiState.Idle)
    }
}
