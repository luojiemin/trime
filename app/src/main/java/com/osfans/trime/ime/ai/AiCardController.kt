/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.ai

import android.graphics.drawable.GradientDrawable
import android.view.LayoutInflater
import android.view.View
import android.widget.ScrollView
import android.widget.TextView
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.lifecycle.lifecycleScope
import com.osfans.trime.R
import com.osfans.trime.data.prefs.AppPrefs
import com.osfans.trime.data.theme.ThemeScope
import com.osfans.trime.ime.ai.provider.AiChatProvider
import com.osfans.trime.ime.ai.provider.AiChatRequest
import com.osfans.trime.ime.ai.provider.AiProviderId
import com.osfans.trime.ime.ai.provider.AiProviders
import com.osfans.trime.ime.ai.provider.ProviderEndpointResolver
import com.osfans.trime.ime.core.TrimeInputMethodService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.kodein.di.DI
import org.kodein.di.DIAware
import org.kodein.di.instance
import splitties.dimensions.dp

private enum class AiActionMode(val label: String) {
    POLISH("极速润色"),
    ASK("问 AI"),
}

class AiCardController(
    override val di: DI,
    host: ConstraintLayout,
) : DIAware {
    private val service: TrimeInputMethodService by instance()
    private val scope: ThemeScope by instance()

    private val providers = mutableMapOf<AiProviderId, AiChatProvider>()
    private var activeProviderLabel = "Kimi"
    private val inputTextController by lazy { InputTextController(service) }

    private val titleView: TextView
    private val statusView: TextView
    private val outputView: TextView
    private val closeButton: TextView
    private val cancelButton: TextView
    private val replaceButton: TextView
    private val appendButton: TextView
    private val scrollView: ScrollView

    val root: View

    private var activeJob: Job? = null
    private var requestSeq: Long = 0L
    private var actionMode: AiActionMode = AiActionMode.POLISH
    private var snapshot: TextSnapshot? = null
    private var reducer = KimiStreamReducer()
    private val applyGuard = TextApplyOnceGuard()

    init {
        val view = LayoutInflater.from(service).inflate(R.layout.kimi_ai_card, host, false)
        root = view
        titleView = view.findViewById(R.id.ai_title)
        statusView = view.findViewById(R.id.ai_status)
        outputView = view.findViewById(R.id.ai_output)
        closeButton = view.findViewById(R.id.ai_close)
        cancelButton = view.findViewById(R.id.ai_cancel)
        replaceButton = view.findViewById(R.id.ai_replace)
        appendButton = view.findViewById(R.id.ai_append)
        scrollView = view.findViewById(R.id.ai_scroll)

        styleViews()
        closeButton.setOnClickListener { dismissCard() }
        cancelButton.setOnClickListener { onCancelOrCloseClicked() }
        replaceButton.setOnClickListener { onManualReplace() }
        appendButton.setOnClickListener { onManualAppend() }
        view.visibility = View.GONE
    }

    private fun styleViews() {
        val bgColor = scope.colors.candidateBackground
        root.background = GradientDrawable().apply {
            setColor(bgColor)
            cornerRadius = service.dp(12).toFloat()
        }
        val textColor = scope.colors.keyTextColor
        val subColor = scope.colors.commentTextColor
        titleView.setTextColor(textColor)
        statusView.setTextColor(subColor)
        outputView.setTextColor(textColor)
        closeButton.setTextColor(textColor)
        listOf(cancelButton, replaceButton, appendButton).forEach { btn ->
            btn.background = GradientDrawable().apply {
                setColor(scope.colors.hilitedCandidateBackColor)
                cornerRadius = service.dp(8).toFloat()
            }
            btn.setTextColor(scope.colors.hilitedCandidateTextColor)
        }
    }

    fun start(option: String) {
        val mode = if (option.equals("ask", ignoreCase = true)) AiActionMode.ASK else AiActionMode.POLISH
        actionMode = mode
        activeJob?.cancel()
        val seq = ++requestSeq

        root.visibility = View.VISIBLE
        applyGuard.reset()
        replaceButton.isEnabled = false
        appendButton.isEnabled = false
        updateButtonsAlpha()

        val currentSnapshot = inputTextController.captureSnapshot()
        snapshot = currentSnapshot
        if (currentSnapshot == null || currentSnapshot.promptText().isBlank()) {
            reducer = KimiStreamReducer()
            titleView.text = mode.label
            outputView.text = "请先在输入框输入或选中一段文字后再使用${mode.label}"
            statusView.text = "未发起网络请求"
            cancelButton.text = "关闭"
            cancelButton.isEnabled = true
            updateButtonsAlpha()
            return
        }

        val prefs = AppPrefs.defaultInstance().kimi
        val providerId = AiProviderId.fromWire(prefs.chatProvider.getValue())
        activeProviderLabel = providerId.displayName
        val ep = ProviderEndpointResolver.resolve(service, providerId, vision = false)
        val apiKey = ep.apiKey
        if (apiKey.isNullOrBlank()) {
            titleView.text = mode.label
            outputView.text = "尚未配置 ${providerId.displayName} API Key，请先打开主界面「Kimi AI settings」填写对应 Key"
            statusView.text = "未发起网络请求（provider=${providerId.displayName}，密钥不写入 APK 或日志）"
            cancelButton.text = "关闭"
            cancelButton.isEnabled = true
            updateButtonsAlpha()
            return
        }

        val baseUrl = ep.baseUrl
        val model = ep.model
        val provider = providers.getOrPut(providerId) { AiProviders.create(providerId) }
        val (systemPrompt, userText) = if (mode == AiActionMode.POLISH) {
            "你是中文文本润色助手。直接给出润色后的正文，不要解释、不要加引号或前后缀，保持原意与事实不变。" to currentSnapshot.promptText()
        } else {
            "你是简洁准确的中文助手。直接回答用户问题，篇幅精炼，不输出无关寒暄。" to currentSnapshot.promptText()
        }

        reducer = KimiStreamReducer().apply { start(System.currentTimeMillis()) }
        renderState(reducer.state, appliedNote = null)

        activeJob = service.lifecycleScope.launch {
            try {
                provider.streamChat(
                    baseUrl = baseUrl,
                    apiKey = apiKey,
                    request = AiChatRequest(
                        model = model,
                        systemPrompt = systemPrompt,
                        userText = userText,
                        reasoningEffort = "low",
                    ),
                ).collect { event ->
                    if (seq != requestSeq) return@collect
                    val next = reducer.onEvent(event, System.currentTimeMillis())
                    onStateUpdated(seq, mode, currentSnapshot, next)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (seq == requestSeq) {
                    val next = reducer.onEvent(
                        KimiStreamEvent.Failure(null, e.javaClass.simpleName, e.message ?: "调用异常"),
                        System.currentTimeMillis(),
                    )
                    onStateUpdated(seq, mode, currentSnapshot, next)
                }
            }
        }
    }

    private fun onStateUpdated(
        seq: Long,
        mode: AiActionMode,
        snap: TextSnapshot,
        state: AiStreamState,
    ) {
        if (seq != requestSeq) return
        renderState(state, appliedNote = null)
        if (state is AiStreamState.Succeeded && mode == AiActionMode.POLISH) {
            applyReplaceInternal(state.text)
        }
    }

    private fun renderState(state: AiStreamState, appliedNote: String?) {
        when (state) {
            is AiStreamState.Idle -> {
                titleView.text = actionMode.label
                outputView.text = ""
                statusView.text = "准备就绪"
                setApplyButtonsEnabled(false, false)
            }

            is AiStreamState.Streaming -> {
                titleView.text = "${actionMode.label} · 流式生成中"
                outputView.text = state.text.ifEmpty { "正在连接模型…（思考过程不上屏）" }
                val firstTokenSec = state.firstTokenAtMs?.let { (it - state.startedAtMs) / 1000f }
                statusView.text = buildString {
                    append("流式接收中 · 已收 ${state.text.length} 字")
                    firstTokenSec?.let { append(String.format(" · 首字 %.2fs", it)) }
                }
                setApplyButtonsEnabled(false, false)
                cancelButton.text = "停止"
                cancelButton.isEnabled = true
            }

            is AiStreamState.Succeeded -> {
                titleView.text = "${actionMode.label} · 已完成"
                outputView.text = state.text
                statusView.text = "HTTP ${state.httpStatus} · provider=$activeProviderLabel · model=${state.model ?: "-"} · 耗时 ${"%.2f".format(state.elapsedMs / 1000f)}s" +
                    (appliedNote?.let { " · $it" } ?: "")
                setApplyButtonsEnabled(!applyGuard.applied, !applyGuard.applied)
                cancelButton.text = "关闭"
            }

            is AiStreamState.EmptyResult -> {
                titleView.text = "${actionMode.label} · 无正文"
                outputView.text = "模型本轮未输出正文（可能仅包含思考内容），原文保持不变"
                statusView.text = "HTTP ${state.httpStatus} · model=${state.model ?: "-"} · 耗时 ${"%.2f".format(state.elapsedMs / 1000f)}s · 未改动原文"
                setApplyButtonsEnabled(false, false)
                cancelButton.text = "关闭"
            }

            is AiStreamState.Cancelled -> {
                titleView.text = "${actionMode.label} · 已取消"
                outputView.text = state.partialText.ifEmpty { "已停止生成，未向输入框写入内容" }
                statusView.text = "已取消 · 耗时 ${"%.2f".format(state.elapsedMs / 1000f)}s · 未改动原文"
                setApplyButtonsEnabled(false, false)
                cancelButton.text = "关闭"
            }

            is AiStreamState.Failed -> {
                titleView.text = "${actionMode.label} · 调用失败"
                val partialNote = if (state.partialText.isNotBlank()) "（另有未完成的中间文本 ${state.partialText.length} 字，未写入）" else ""
                outputView.text = "错误类型：${state.errorType}\n${state.message}\n$partialNote"
                statusView.text = (state.httpStatus?.let { "HTTP $it · " } ?: "") +
                    "耗时 ${"%.2f".format(state.elapsedMs / 1000f)}s · 未改动原文"
                setApplyButtonsEnabled(false, false)
                cancelButton.text = "关闭"
            }
        }
        updateButtonsAlpha()
        scrollToBottom()
    }

    private fun onStateRefreshWithNote(note: String) {
        renderState(reducer.state, note)
    }

    private fun setApplyButtonsEnabled(replaceEnabled: Boolean, appendEnabled: Boolean) {
        replaceButton.isEnabled = replaceEnabled
        appendButton.isEnabled = appendEnabled
    }

    private fun updateButtonsAlpha() {
        listOf(cancelButton, replaceButton, appendButton).forEach { btn ->
            btn.alpha = if (btn.isEnabled) 1f else 0.4f
        }
    }

    private fun scrollToBottom() {
        scrollView.post { scrollView.fullScroll(View.FOCUS_DOWN) }
    }

    private fun onCancelOrCloseClicked() {
        if (reducer.state is AiStreamState.Streaming) {
            activeJob?.cancel()
            val next = reducer.cancel(System.currentTimeMillis())
            renderState(next, null)
        } else {
            dismissCard()
        }
    }

    private fun onManualReplace() {
        val state = reducer.state as? AiStreamState.Succeeded ?: return
        applyReplaceInternal(state.text)
    }

    private fun applyReplaceInternal(text: String) {
        if (applyGuard.applied) return
        val snap = snapshot ?: return
        val (ok, message) = inputTextController.applyReplace(snap, text)
        if (ok) {
            applyGuard.tryMarkApplied()
            onStateRefreshWithNote("$message（单次提交）")
        } else {
            replaceButton.isEnabled = false
            appendButton.isEnabled = (reducer.state as? AiStreamState.Succeeded) != null && !applyGuard.applied
            statusView.text = message
            updateButtonsAlpha()
        }
    }

    private fun onManualAppend() {
        val state = reducer.state as? AiStreamState.Succeeded ?: return
        if (applyGuard.applied) return
        val (ok, message) = inputTextController.applyAppend(state.text)
        if (ok) {
            applyGuard.tryMarkApplied()
            onStateRefreshWithNote("$message（单次提交）")
        } else {
            statusView.text = message
            updateButtonsAlpha()
        }
    }

    fun dismissCard() {
        requestSeq++
        activeJob?.cancel()
        activeJob = null
        root.visibility = View.GONE
    }

    fun onInputContextChanged() {
        if (root.visibility == View.VISIBLE) {
            dismissCard()
        }
    }

    fun onViewDestroyed() {
        dismissCard()
    }
}
