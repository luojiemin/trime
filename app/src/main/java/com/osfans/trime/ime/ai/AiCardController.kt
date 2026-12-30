/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.ai

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.lifecycle.lifecycleScope
import com.osfans.trime.R
import com.osfans.trime.data.obsidian.ObsidianAiConfirmationLedger
import com.osfans.trime.data.obsidian.ObsidianAiToolModel
import com.osfans.trime.data.obsidian.ObsidianAiToolPlan
import com.osfans.trime.data.obsidian.ObsidianRelativePath
import com.osfans.trime.data.obsidian.TodoRuntime
import com.osfans.trime.data.prefs.AppPrefs
import com.osfans.trime.data.theme.ThemeScope
import com.osfans.trime.ime.ai.provider.AiCallResult
import com.osfans.trime.ime.ai.provider.AiChatProvider
import com.osfans.trime.ime.ai.provider.AiChatRequest
import com.osfans.trime.ime.ai.provider.AiProviderId
import com.osfans.trime.ime.ai.provider.AiProviders
import com.osfans.trime.ime.ai.provider.NetworkErrorSupport
import com.osfans.trime.ime.ai.provider.ProviderEndpointResolver
import com.osfans.trime.ime.ai.provider.completeText
import com.osfans.trime.ime.ai.session.AiAnswerLength
import com.osfans.trime.ime.ai.session.AiChatSession
import com.osfans.trime.ime.ai.session.AiHistoryPolicy
import com.osfans.trime.ime.ai.session.AiHistoryRuntime
import com.osfans.trime.ime.ai.session.AiOutputPolicy
import com.osfans.trime.ime.ai.session.AiSessionResult
import com.osfans.trime.ime.ai.session.AiSessionRunner
import com.osfans.trime.ime.ai.session.AiSessionSource
import com.osfans.trime.ime.ai.session.AiTranslatePolicy
import com.osfans.trime.ime.ai.session.AiTurnKind
import com.osfans.trime.ime.ai.session.RunTurnParams
import com.osfans.trime.ime.ai.session.RunnerEndpoint
import com.osfans.trime.ime.ai.vocab.VocabBookPolicy
import com.osfans.trime.ime.ai.vocab.VocabBookRuntime
import com.osfans.trime.ime.core.TrimeInputMethodService
import com.osfans.trime.ime.input.InputPrivacyGuard
import com.osfans.trime.screenassist.ScreenSafetyGate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.kodein.di.DI
import org.kodein.di.DIAware
import org.kodein.di.instance
import splitties.dimensions.dp

private enum class AiActionMode(val label: String) {
    POLISH("极速润色"),
    ASK("问 AI"),
    TRANSLATE("翻译"),
    OB_TOOL("AI 写 Obsidian"),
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
    private val copyButton: TextView
    private val scrollView: ScrollView
    private val historyScroll: ScrollView
    private val historyItems: LinearLayout
    private val historyBar: LinearLayout
    private val historyBackBtn: TextView
    private val historySearchBtn: TextView
    private val historyClearBtn: TextView
    private val actionScroll: HorizontalScrollView
    private val lengthButton: TextView
    private val deepButton: TextView
    private val expandButton: TextView
    private val continueButton: TextView
    private val fieldFollowupButton: TextView
    private val historyButton: TextView
    private val translateButton: TextView
    private val vocabButton: TextView
    private val vocabOpenButton: TextView

    private val vocabRepository by lazy { VocabBookRuntime.repository(service) }
    private val historyRepository by lazy { AiHistoryRuntime.repository(service) }
    private val sessionRunner by lazy {
        AiSessionRunner(historyRepository) { id -> providers.getOrPut(id) { AiProviders.create(id) } }
    }
    private var activeSession: AiChatSession? = null
    private var lastAssistantText: String = ""
    private var clearConfirmUntilMs = 0L
    private var retryLastTurn: (() -> Unit)? = null
    private val historyRowViewRefs = mutableListOf<Triple<String, TextView, TextView>>()

    val root: View

    private var activeJob: Job? = null
    private var requestSeq: Long = 0L
    private var actionMode: AiActionMode = AiActionMode.POLISH
    private var snapshot: TextSnapshot? = null
    private var reducer = KimiStreamReducer()
    private val applyGuard = TextApplyOnceGuard()

    private val toolLedger = ObsidianAiConfirmationLedger()
    private var pendingToolPlan: ObsidianAiToolPlan.Plan? = null
    private var pendingToolToken: String? = null
    private var pendingToolSessionToken: String? = null
    private var inputSessionEpoch: Long = 0L
    private var toolConfirming: Boolean = false
    private var lastOption: String = "ask"
    private var showTechDetail: Boolean = false
    private var lastFailureTechnical: String = ""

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
        copyButton = view.findViewById(R.id.ai_copy)
        scrollView = view.findViewById(R.id.ai_scroll)
        historyScroll = view.findViewById(R.id.ai_history_scroll)
        historyItems = view.findViewById(R.id.ai_history_items)
        historyBar = view.findViewById(R.id.ai_history_bar)
        historyBackBtn = view.findViewById(R.id.ai_history_back)
        historySearchBtn = view.findViewById(R.id.ai_history_search)
        historyClearBtn = view.findViewById(R.id.ai_history_clear)
        actionScroll = view.findViewById(R.id.ai_action_scroll)
        lengthButton = view.findViewById(R.id.ai_length_btn)
        deepButton = view.findViewById(R.id.ai_deep_btn)
        expandButton = view.findViewById(R.id.ai_expand_btn)
        continueButton = view.findViewById(R.id.ai_continue_btn)
        fieldFollowupButton = view.findViewById(R.id.ai_field_followup_btn)
        historyButton = view.findViewById(R.id.ai_history_btn)
        translateButton = view.findViewById(R.id.ai_translate_btn)
        vocabButton = view.findViewById(R.id.ai_vocab_btn)
        vocabOpenButton = view.findViewById(R.id.ai_vocab_open_btn)

        styleViews()
        refreshOptionButtons()
        closeButton.setOnClickListener { dismissCard() }
        cancelButton.setOnClickListener { onCancelOrCloseClicked() }
        replaceButton.setOnClickListener {
            if (actionMode == AiActionMode.OB_TOOL) onToolConfirmClicked() else onManualReplace()
        }
        appendButton.setOnClickListener {
            if (actionMode == AiActionMode.OB_TOOL) startObToolPreview() else onManualAppend()
        }
        copyButton.setOnClickListener { copyCurrentAnswer() }
        lengthButton.setOnClickListener { cycleLengthPreference() }
        deepButton.setOnClickListener { toggleDeepModePreference() }
        expandButton.setOnClickListener { startSessionTurn("", AiTurnKind.EXPAND, sessionAtCall = activeSession) }
        continueButton.setOnClickListener { startSessionTurn("", AiTurnKind.CONTINUE_TRUNCATED, sessionAtCall = activeSession) }
        fieldFollowupButton.setOnClickListener { onFieldFollowUpClicked() }
        historyButton.setOnClickListener { showHistoryList() }
        translateButton.setOnClickListener { start("translate") }
        vocabButton.setOnClickListener { addCurrentToVocabBook() }
        vocabOpenButton.setOnClickListener { openVocabBook() }
        historyBackBtn.setOnClickListener { hideHistoryList() }
        historySearchBtn.setOnClickListener { onHistoryFilterClicked() }
        historyClearBtn.setOnClickListener { onHistoryClearClicked() }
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
        listOf(cancelButton, replaceButton, appendButton, copyButton, closeButton).forEach { btn ->
            btn.filterTouchesWhenObscured = true
            btn.background = GradientDrawable().apply {
                setColor(scope.colors.hilitedCandidateBackColor)
                cornerRadius = service.dp(8).toFloat()
            }
            btn.setTextColor(scope.colors.hilitedCandidateTextColor)
        }
        listOf(lengthButton, deepButton, expandButton, continueButton, fieldFollowupButton, historyButton, historyBackBtn, historySearchBtn, historyClearBtn, translateButton, vocabButton, vocabOpenButton).forEach { btn ->
            btn.isFocusable = false
            btn.background = GradientDrawable().apply {
                setColor(scope.colors.hilitedCandidateBackColor)
                cornerRadius = service.dp(7).toFloat()
            }
            btn.setTextColor(scope.colors.hilitedCandidateTextColor)
        }
    }

    private fun refreshOptionButtons() {
        val prefs = AppPrefs.defaultInstance().kimi
        val len = AiAnswerLength.fromWire(prefs.answerLength.getValue())
        lengthButton.text = len.label
        val deep = prefs.deepMode.getValue()
        deepButton.text = if (deep) "深入·开" else "深入"
        deepButton.alpha = if (deep) 1f else 0.75f
    }

    private fun cycleLengthPreference() {
        val prefs = AppPrefs.defaultInstance().kimi
        val cur = AiAnswerLength.fromWire(prefs.answerLength.getValue())
        val next = when (cur) {
            AiAnswerLength.STANDARD -> AiAnswerLength.DETAILED
            AiAnswerLength.DETAILED -> AiAnswerLength.BRIEF
            AiAnswerLength.BRIEF -> AiAnswerLength.STANDARD
        }
        prefs.answerLength.setValue(next.wire)
        refreshOptionButtons()
        statusView.text = "回答长度已切为「${next.label}」" + (if (prefs.deepMode.getValue()) " · ${AiOutputPolicy.DEEP_MODE_STATUS_NOTE}" else "")
    }

    private fun toggleDeepModePreference() {
        val prefs = AppPrefs.defaultInstance().kimi
        val next = !prefs.deepMode.getValue()
        prefs.deepMode.setValue(next)
        refreshOptionButtons()
        statusView.text = if (next) AiOutputPolicy.DEEP_MODE_STATUS_NOTE else "深入模式已关闭"
    }

    fun start(option: String) {
        lastOption = option
        showTechDetail = false
        val mode = when {
            option.equals("ask", ignoreCase = true) -> AiActionMode.ASK
            option.equals("translate", ignoreCase = true) -> AiActionMode.TRANSLATE
            option.equals("ob_tool", ignoreCase = true) || option.equals("ob", ignoreCase = true) -> AiActionMode.OB_TOOL
            else -> AiActionMode.POLISH
        }
        actionMode = mode
        activeJob?.cancel()
        val seq = ++requestSeq
        clearPendingToolPlan()

        root.visibility = View.VISIBLE
        applyGuard.reset()
        retryLastTurn = null
        continueButton.visibility = View.GONE
        hideHistoryList()
        replaceButton.isEnabled = false
        appendButton.isEnabled = false
        updateButtonsAlpha()

        val privacyBlock = InputPrivacyGuard.blockReason(service.currentInputEditorInfo)
        if (privacyBlock != null) {
            reducer = KimiStreamReducer()
            snapshot = null
            titleView.text = "${mode.label} · 隐私保护拦截"
            outputView.text = privacyBlock
            statusView.text = "未读取输入框明文 · 未发起网络请求 · 未写入 Vault"
            statusView.setTextColor(Color.rgb(0xB5, 0x2B, 0x1F))
            cancelButton.text = "关闭"
            cancelButton.isEnabled = true
            updateButtonsAlpha()
            return
        }

        if (mode == AiActionMode.OB_TOOL) {
            toolConfirming = false
            replaceButton.text = "确认写入"
            appendButton.text = "重新预览"
            cancelButton.text = "取消"
            appendButton.isEnabled = true
            updateButtonsAlpha()
            startObToolPreview()
            return
        }

        replaceButton.text = "替换"
        appendButton.text = "追加"
        statusView.setTextColor(scope.colors.commentTextColor)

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
            reducer = KimiStreamReducer()
            titleView.text = mode.label
            outputView.text = "尚未配置 ${providerId.displayName} API Key，请先打开主界面「Kimi AI settings」填写对应 Key"
            statusView.text = "未发起网络请求（provider=${providerId.displayName}，密钥不写入 APK 或日志）"
            cancelButton.text = "关闭"
            cancelButton.isEnabled = true
            updateButtonsAlpha()
            return
        }

        if (mode == AiActionMode.ASK) {
            startSessionTurn(currentSnapshot.promptText(), AiTurnKind.NEW_TOPIC, sessionAtCall = null)
            return
        }
        if (mode == AiActionMode.TRANSLATE) {
            startSessionTurn(
                currentSnapshot.promptText(),
                AiTurnKind.NEW_TOPIC,
                sessionAtCall = null,
                translateSetting = AppPrefs.defaultInstance().kimi.translateTarget.getValue(),
            )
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
                var attempt = 0
                while (true) {
                    var shouldRetry = false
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
                        if (event is KimiStreamEvent.Failure) {
                            val isNet = NetworkErrorSupport.isNetworkOrDnsError(event.errorType, event.message)
                            val hasTokens = (reducer.state as? AiStreamState.Streaming)?.text?.isNotEmpty() == true
                            if (NetworkErrorSupport.shouldAutoRetry(isNet, hasTokens, attempt)) {
                                shouldRetry = true
                                return@collect
                            }
                        }
                        val next = reducer.onEvent(event, System.currentTimeMillis())
                        onStateUpdated(seq, mode, currentSnapshot, next)
                    }
                    if (shouldRetry && seq == requestSeq) {
                        attempt++
                        statusView.text = "网络未响应，正在自动重试（$attempt/${NetworkErrorSupport.MAX_AUTO_RETRIES}）…"
                        titleView.text = "${mode.label} · 网络重试中"
                        delay(NetworkErrorSupport.AUTO_RETRY_DELAY_MS)
                        continue
                    }
                    break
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

    private fun currentSessionToken(): String {
        val info = service.currentInputEditorInfo
        val ic = service.currentInputConnection
        return "$inputSessionEpoch:${info?.packageName}:${info?.fieldId}:${info?.inputType}:${if (ic != null) System.identityHashCode(ic) else 0}"
    }

    private fun clearPendingToolPlan() {
        pendingToolPlan = null
        pendingToolToken = null
        pendingToolSessionToken = null
    }

    private fun startObToolPreview() {
        if (actionMode != AiActionMode.OB_TOOL || toolConfirming) return
        activeJob?.cancel()
        val seq = ++requestSeq
        clearPendingToolPlan()
        replaceButton.isEnabled = false
        appendButton.isEnabled = false
        updateButtonsAlpha()

        val privacyBlock = InputPrivacyGuard.blockReason(service.currentInputEditorInfo)
        if (privacyBlock != null) {
            titleView.text = "AI 写 Obsidian · 隐私保护拦截"
            statusView.text = "未读取输入框明文 · 未写文件 · 未请求网络"
            statusView.setTextColor(Color.rgb(0xB5, 0x2B, 0x1F))
            outputView.text = privacyBlock
            cancelButton.text = "关闭"
            cancelButton.isEnabled = true
            updateButtonsAlpha()
            return
        }

        val instruction = inputTextController.captureSnapshot()?.promptText()?.trim().orEmpty()
        val sessionTokenAtPreview = currentSessionToken()
        val source = TodoRuntime.sourceFor(service)

        titleView.text = "AI 写 Obsidian · 准备预览"
        statusView.text = "正在读取已授权 Vault 状态（尚未写文件、尚未请求模型）"
        statusView.setTextColor(scope.colors.commentTextColor)
        outputView.text = "指令来源：目标输入框文本\n指令内容：${instruction.ifBlank { "（空）" }}"
        cancelButton.text = "取消"
        cancelButton.isEnabled = true
        scrollToBottom()

        if (instruction.isBlank()) {
            titleView.text = "AI 写 Obsidian · 缺少指令"
            statusView.text = "未写文件 · 未请求网络"
            outputView.text = "请先在输入框输入操作指令（或选中指令文字），再点「AI 写库」或下方「重新预览」。\n\n支持自然语言（由模型输出工具 JSON），也支持离线斜杠指令（不发网络请求）：\n/todo 买牛奶（新增待办）\n/daily 今日复盘…（追加当天日记）\n/toggle 买牛奶（勾选待办）\n/untoggle 买牛奶（取消勾选）\n/append 笔记.md 内容（向指定 .md 追加）"
            appendButton.isEnabled = true
            updateButtonsAlpha()
            return
        }

        activeJob = service.lifecycleScope.launch {
            try {
                if (!source.isTreeAuthorized()) {
                    if (seq != requestSeq) return@launch
                    titleView.text = "AI 写 Obsidian · Vault 未授权"
                    statusView.text = "未写文件 · 未请求网络"
                    statusView.setTextColor(Color.rgb(0xB5, 0x2B, 0x1F))
                    outputView.text = "尚未选择 Vault 或持久读写权限失效。请先在「待办 → 选 Vault」或主界面 Obsidian 设置中手动选择已授权的目录（测试请选隔离 TrimeTestVault）。"
                    appendButton.isEnabled = true
                    updateButtonsAlpha()
                    return@launch
                }
                val vaultUri = source.selectedTreeUriString()
                val inboxPath = source.resolvedInboxPath()
                val dailyPath = source.resolvedDailyPath()

                var request: ObsidianAiToolPlan.Request? = null
                var sourceLabel = ""
                var modelMeta = ""

                when (val local = ObsidianAiToolModel.parseLocalCommand(instruction, vaultUri, inboxPath, dailyPath)) {
                    is ObsidianAiToolModel.LocalParse.Invalid -> {
                        if (seq != requestSeq) return@launch
                        titleView.text = "AI 写 Obsidian · 本地指令无效"
                        statusView.text = "已拒绝 · 未写文件 · 未请求网络"
                        outputView.text = local.reason
                        appendButton.isEnabled = true
                        updateButtonsAlpha()
                        return@launch
                    }

                    is ObsidianAiToolModel.LocalParse.Command -> {
                        request = local.request
                        sourceLabel = "本地斜杠指令（离线解析，未调用模型）"
                    }

                    ObsidianAiToolModel.LocalParse.NotSlash -> {
                        val prefs = AppPrefs.defaultInstance().kimi
                        val providerId = AiProviderId.fromWire(prefs.chatProvider.getValue())
                        activeProviderLabel = providerId.displayName
                        val ep = ProviderEndpointResolver.resolve(service, providerId, vision = false)
                        val apiKey = ep.apiKey
                        if (apiKey.isNullOrBlank()) {
                            if (seq != requestSeq) return@launch
                            titleView.text = "AI 写 Obsidian · 缺少 API Key"
                            statusView.text = "未写文件 · 未请求网络"
                            outputView.text = "尚未配置 ${providerId.displayName} API Key。可在 Kimi AI settings 配置 Key，或直接使用 /todo、/daily、/toggle、/append 本地离线指令。"
                            appendButton.isEnabled = true
                            updateButtonsAlpha()
                            return@launch
                        }
                        if (seq == requestSeq) {
                            titleView.text = "AI 写 Obsidian · 模型规划工具中"
                            statusView.text = "provider=$activeProviderLabel · 仅生成 JSON 工具计划，不会直接写文件"
                            outputView.text = "用户指令：$instruction\n\n正在请求结构化工具计划…"
                        }
                        val todos = runCatching { source.list() }.getOrDefault(emptyList())
                        val todoContext = if (todos.isEmpty()) {
                            "（当前未读到待办）"
                        } else {
                            todos.take(25).joinToString("\n") { "- [${if (it.checked) "x" else " "}] ${it.text}  （文件：${it.fileName}）" }
                        }
                        val provider = providers.getOrPut(providerId) { AiProviders.create(providerId) }
                        when (
                            val res = provider.completeText(
                                baseUrl = ep.baseUrl,
                                apiKey = apiKey,
                                request = AiChatRequest(
                                    model = ep.model,
                                    systemPrompt = ObsidianAiToolModel.systemPrompt(inboxPath, dailyPath, todoContext),
                                    userText = instruction,
                                    jsonMode = true,
                                    reasoningEffort = "low",
                                ),
                            )
                        ) {
                            is AiCallResult.Failure -> {
                                if (seq != requestSeq) return@launch
                                titleView.text = "AI 写 Obsidian · 模型调用失败"
                                statusView.text = "未写文件 · HTTP ${res.httpStatus ?: "-"} · ${res.errorType}"
                                statusView.setTextColor(Color.rgb(0xB5, 0x2B, 0x1F))
                                outputView.text = "模型请求失败（${res.errorType}）：${res.message}\n未生成写入预览，Vault 未改动。"
                                appendButton.isEnabled = true
                                updateButtonsAlpha()
                                return@launch
                            }

                            is AiCallResult.Success -> {
                                modelMeta = "HTTP ${res.httpStatus} · model=${res.model ?: ep.model} · ${"%.2f".format(res.elapsedMs / 1000f)}s"
                                when (val parsed = ObsidianAiToolModel.parseModelOutput(res.text, vaultUri, inboxPath, dailyPath)) {
                                    is ObsidianAiToolModel.ParseResult.Error -> {
                                        if (seq != requestSeq) return@launch
                                        titleView.text = "AI 写 Obsidian · 工具计划被拒绝"
                                        statusView.text = "本地校验拒绝 · 未写文件 · $modelMeta"
                                        statusView.setTextColor(Color.rgb(0xB5, 0x2B, 0x1F))
                                        outputView.text = "模型返回的工具计划未通过本地安全校验：\n${parsed.reason}\n\nVault 文件未做任何改动。可补充明确路径/待办原文后点「重新预览」。"
                                        appendButton.isEnabled = true
                                        updateButtonsAlpha()
                                        return@launch
                                    }

                                    is ObsidianAiToolModel.ParseResult.Ok -> {
                                        request = parsed.request
                                        sourceLabel = "AI 工具计划（${providerId.displayName} 结构化 JSON）"
                                    }
                                }
                            }
                        }
                    }
                }

                if (seq != requestSeq) return@launch
                val req = request ?: return@launch
                val now = System.currentTimeMillis()
                val relResolved = try {
                    ObsidianAiToolPlan.resolveTargetRelativePath(req, inboxPath, dailyPath, now)
                } catch (e: Exception) {
                    if (seq != requestSeq) return@launch
                    titleView.text = "AI 写 Obsidian · 路径校验拒绝"
                    statusView.text = "本地校验拒绝 · 未写文件"
                    statusView.setTextColor(Color.rgb(0xB5, 0x2B, 0x1F))
                    outputView.text = "相对路径不安全，已拒绝：${e.message}\n路径必须是 Vault 内相对 .md 路径，禁止 ../、绝对路径、盘符、反斜杠。"
                    appendButton.isEnabled = true
                    updateButtonsAlpha()
                    return@launch
                }
                val (fileExists, existingText) = source.readRelativeForPreview(relResolved)
                if (seq != requestSeq) return@launch
                val planResult = ObsidianAiToolPlan.buildPlan(
                    req = req,
                    selectedVaultTreeUri = vaultUri,
                    existingFileText = if (fileExists) existingText else null,
                    fileExists = fileExists,
                    nowMs = now,
                    resolvedInboxPath = inboxPath,
                    resolvedDailyPath = dailyPath,
                )
                if (planResult !is ObsidianAiToolPlan.PlanResult.Ready) {
                    val reason = (planResult as ObsidianAiToolPlan.PlanResult.Refused).reason
                    titleView.text = "AI 写 Obsidian · 预览被拒绝"
                    statusView.text = "本地安全闸拒绝 · 未写文件"
                    statusView.setTextColor(Color.rgb(0xB5, 0x2B, 0x1F))
                    outputView.text = "拒绝原因：$reason\n\n目标相对路径：$relResolved\nVault 文件未做任何改动。"
                    appendButton.isEnabled = true
                    updateButtonsAlpha()
                    TodoRuntime.setStatus("AI 工具预览被拒：$reason", isError = true)
                    return@launch
                }

                val plan = planResult.plan
                pendingToolPlan = plan
                pendingToolToken = planResult.userToken
                pendingToolSessionToken = sessionTokenAtPreview
                titleView.text = "AI 写 Obsidian · 待确认写入"
                statusView.text = "$sourceLabel · 等待用户确认（120 秒内有效）$modelMeta"
                statusView.setTextColor(scope.colors.commentTextColor)
                outputView.text = buildString {
                    append(plan.previewSummary)
                    append("\n\n目标文件：").append(plan.relativePath)
                    append(if (plan.fileExisted) "（已存在，仅按下方差异写入）" else "（新文件）")
                    append("\n字符数：").append(plan.beforeText.length).append(" → ").append(plan.afterText.length)
                    append("\n输入会话凭证：").append(plan.planId.take(8)).append("…（会话变化或文件变化自动拒绝）")
                    append("\n\n差异预览：\n").append(ObsidianAiToolPlan.diffPreview(plan.beforeText, plan.afterText))
                    append("\n\n请核对无误后点「确认写入」；点「取消」不会写入任何文件。")
                }
                replaceButton.isEnabled = true
                appendButton.isEnabled = true
                cancelButton.text = "取消"
                updateButtonsAlpha()
                scrollToBottom()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (seq != requestSeq) return@launch
                clearPendingToolPlan()
                titleView.text = "AI 写 Obsidian · 预览失败"
                statusView.text = "异常中止 · 未写文件"
                statusView.setTextColor(Color.rgb(0xB5, 0x2B, 0x1F))
                outputView.text = "生成预览时发生异常（未写文件）：${e.message ?: e.javaClass.simpleName}"
                appendButton.isEnabled = true
                updateButtonsAlpha()
            }
        }
    }

    private fun onToolConfirmClicked() {
        val plan = pendingToolPlan ?: return
        val token = pendingToolToken ?: return
        if (toolConfirming) return
        toolConfirming = true
        replaceButton.isEnabled = false
        appendButton.isEnabled = false
        cancelButton.isEnabled = false
        updateButtonsAlpha()
        val source = TodoRuntime.sourceFor(service)
        val currentVault = source.selectedTreeUriString()
        val sessionNow = currentSessionToken()

        activeJob = service.lifecycleScope.launch {
            val result = toolLedger.confirmAndExecuteSuspend(
                plan = plan,
                token = token,
                selectedVaultTreeUriNow = currentVault,
                nowMs = System.currentTimeMillis(),
                expectedSessionToken = pendingToolSessionToken,
                currentSessionToken = sessionNow,
            ) { confirmedPlan ->
                source.writePlannedAfterText(confirmedPlan)
            }
            toolConfirming = false
            cancelButton.isEnabled = true
            cancelButton.text = "关闭"
            appendButton.isEnabled = true
            clearPendingToolPlan()
            when (result) {
                is ObsidianAiToolPlan.ExecutionResult.Executed -> {
                    TodoRuntime.refresh(updateStatus = false)
                    TodoRuntime.setStatus("AI 已写入 ${plan.relativePath}（预览确认后单次执行）")
                    titleView.text = "AI 写 Obsidian · 已写入"
                    statusView.text = "写入完成 · 目标 ${plan.relativePath} · 本次确认已消费，禁止重放"
                    statusView.setTextColor(scope.colors.commentTextColor)
                    outputView.text = "${plan.previewSummary}\n\n结果：成功写入 ${plan.relativePath}\n文件字符数：${plan.beforeText.length} → ${plan.afterText.length}\n\n一次性确认凭证已消费，同一确认再次执行会被拒绝。"
                    TodoRuntime.setStatus("AI 写库成功：${plan.relativePath}（${plan.previewSummary.take(30)}）")
                }

                is ObsidianAiToolPlan.ExecutionResult.Rejected -> {
                    TodoRuntime.setStatus("AI 写库被拒：${result.reason}", isError = true)
                    titleView.text = "AI 写 Obsidian · 未写入"
                    statusView.text = "安全闸拒绝写入"
                    statusView.setTextColor(Color.rgb(0xB5, 0x2B, 0x1F))
                    outputView.text = "未写入 Vault。原因：\n${result.reason}\n\n如需执行，请重新生成预览并核对后再确认。"
                }
            }
            updateButtonsAlpha()
            scrollToBottom()
        }
    }

    private fun onStateUpdated(
        seq: Long,
        mode: AiActionMode,
        snap: TextSnapshot,
        state: AiStreamState,
    ) {
        if (seq != requestSeq) return
        if (state is AiStreamState.Succeeded && mode == AiActionMode.POLISH) {
            if (state.isTruncated) {
                renderState(state, appliedNote = "输出达上限被截断（${state.finishReason}），未自动替换原文")
            } else {
                renderState(state, appliedNote = null)
                applyReplaceInternal(state.text)
            }
            return
        }
        renderState(state, appliedNote = null)
    }

    private fun renderState(state: AiStreamState, appliedNote: String?) {
        statusView.setTextColor(scope.colors.commentTextColor)
        statusView.setOnClickListener(null)
        if (state !is AiStreamState.Failed && actionMode != AiActionMode.OB_TOOL) {
            appendButton.text = "追加"
        }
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
                titleView.text = if (state.isTruncated) "${actionMode.label} · 输出被截断" else "${actionMode.label} · 已完成"
                outputView.text = state.text
                val truncNote = if (state.isTruncated && appliedNote == null) " · 达长度上限截断（${state.finishReason}）" else ""
                statusView.text = "HTTP ${state.httpStatus} · provider=$activeProviderLabel · model=${state.model ?: "-"} · 耗时 ${"%.2f".format(state.elapsedMs / 1000f)}s" +
                    truncNote +
                    (appliedNote?.let { " · $it" } ?: "")
                if (state.isTruncated) {
                    statusView.setTextColor(Color.rgb(0xB5, 0x2B, 0x1F))
                }
                setApplyButtonsEnabled(!applyGuard.applied, !applyGuard.applied)
                cancelButton.text = "关闭"
            }

            is AiStreamState.EmptyResult -> {
                titleView.text = if (state.isTruncated) "${actionMode.label} · 长度截断无正文" else "${actionMode.label} · 无正文"
                outputView.text = if (state.isTruncated) {
                    "模型输出达到长度上限（${state.finishReason}）且未产生正文（可能被思考过程耗尽），原文保持不变"
                } else {
                    "模型本轮未输出正文（可能仅包含思考内容），原文保持不变"
                }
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
                val isNet = NetworkErrorSupport.isNetworkOrDnsError(state.errorType, state.message)
                lastFailureTechnical = "${state.errorType}${state.httpStatus?.let { " (HTTP $it)" } ?: ""} · ${state.message}"
                titleView.text = "${actionMode.label} · ${if (isNet) "网络连接失败" else "调用失败"}"
                val partialNote = if (state.partialText.isNotBlank()) "\n（另有未完成中间文本 ${state.partialText.length} 字，未写入）" else ""
                outputView.text = if (isNet) {
                    NetworkErrorSupport.userFacingMessage(state.errorType, state.message, isVpnActive())
                } else {
                    "${state.message}$partialNote"
                }
                if (showTechDetail) {
                    statusView.text = "技术详情：${lastFailureTechnical.take(140)}"
                } else {
                    statusView.text = "未改动原文 · 点下方「重试」重新请求（点此处看技术详情）"
                    statusView.setTextColor(scope.colors.commentTextColor)
                }
                statusView.setOnClickListener {
                    showTechDetail = !showTechDetail
                    renderState(state, appliedNote = null)
                }
                setApplyButtonsEnabled(false, true)
                appendButton.text = "重试"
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
        listOf(cancelButton, replaceButton, appendButton, copyButton).forEach { btn ->
            btn.alpha = if (btn.isEnabled) 1f else 0.4f
        }
    }

    private fun scrollToBottom() {
        scrollView.post { scrollView.fullScroll(View.FOCUS_DOWN) }
    }

    private fun onCancelOrCloseClicked() {
        if (actionMode == AiActionMode.OB_TOOL) {
            if (toolConfirming) return
            val hadPlan = pendingToolPlan != null
            val wasRunning = activeJob?.isActive == true
            activeJob?.cancel()
            clearPendingToolPlan()
            replaceButton.isEnabled = false
            appendButton.isEnabled = true
            if (hadPlan || wasRunning) {
                titleView.text = "AI 写 Obsidian · 已取消"
                statusView.text = "已取消本次预览/生成 · Vault 文件未做任何改动"
                statusView.setTextColor(scope.colors.commentTextColor)
                outputView.text = "本次工具计划已作废（即使持有旧确认凭证也不能执行），未向 Vault 写入任何内容。可在输入框修改指令后点「重新预览」或点「关闭」。"
                cancelButton.text = "关闭"
                updateButtonsAlpha()
                TodoRuntime.setStatus("AI 写库已取消，未修改 Vault")
            } else {
                dismissCard()
            }
            return
        }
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
        if (reducer.state is AiStreamState.Failed) {
            val retry = retryLastTurn
            if (retry != null) retry() else start(lastOption)
            return
        }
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

    private fun isVpnActive(): Boolean = runCatching {
        val cm = service.getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        cm.getNetworkCapabilities(cm.activeNetwork)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) == true
    }.getOrDefault(false)

    private fun onFieldFollowUpClicked() {
        val block = InputPrivacyGuard.blockReason(service.currentInputEditorInfo)
        if (block != null) {
            titleView.text = "追问 · 隐私保护拦截"
            statusView.text = "未读取输入框明文 · 未发起网络请求"
            statusView.setTextColor(Color.rgb(0xB5, 0x2B, 0x1F))
            outputView.text = block
            return
        }
        val snap = inputTextController.captureSnapshot()
        val q = snap?.promptText()?.trim().orEmpty()
        if (q.isBlank()) {
            statusView.text = "请先在输入框输入追问内容，再点「输入框追问」"
            return
        }
        snapshot = snap
        startSessionTurn(q, AiTurnKind.FOLLOW_UP, sessionAtCall = activeSession)
    }

    private fun startSessionTurn(
        question: String,
        kind: AiTurnKind,
        sessionAtCall: AiChatSession?,
        translateSetting: String? = null,
    ) {
        val privacyBlock = InputPrivacyGuard.blockReason(service.currentInputEditorInfo)
        if (privacyBlock != null) {
            titleView.text = "${if (translateSetting != null) "翻译" else "问 AI"} · 隐私保护拦截"
            statusView.text = "未发起网络请求 · 未写入历史"
            statusView.setTextColor(Color.rgb(0xB5, 0x2B, 0x1F))
            outputView.text = privacyBlock
            return
        }
        if (kind != AiTurnKind.NEW_TOPIC && sessionAtCall == null) {
            statusView.text = "当前还没有可追问的会话：请先问AI或在「问历史」中打开一个会话"
            return
        }

        activeJob?.cancel()
        val seq = ++requestSeq
        val epochAtStart = inputSessionEpoch
        actionMode = if (translateSetting != null) AiActionMode.TRANSLATE else AiActionMode.ASK
        hideHistoryList()
        applyGuard.reset()

        val baseSession = if (kind == AiTurnKind.NEW_TOPIC) null else sessionAtCall
        val sessionId = baseSession?.sessionId ?: AiHistoryRuntime.newSessionId()
        val providerId = if (baseSession != null) AiProviderId.fromWire(baseSession.provider) else AiProviderId.fromWire(AppPrefs.defaultInstance().kimi.chatProvider.getValue())
        activeProviderLabel = providerId.displayName
        val ep = ProviderEndpointResolver.resolve(service, providerId, vision = false)
        if (ep.apiKey.isNullOrBlank()) {
            titleView.text = "问 AI · 未配置 API Key"
            outputView.text = "尚未配置 ${providerId.displayName} API Key，请在主界面「Kimi AI settings」配置后点重试"
            statusView.text = "未发起网络请求 · 未写入历史"
            cancelButton.text = "关闭"
            updateButtonsAlpha()
            return
        }

        val prefs = AppPrefs.defaultInstance().kimi
        val length = AiAnswerLength.fromWire(prefs.answerLength.getValue())
        val deep = prefs.deepMode.getValue()
        val targetLanguage = if (translateSetting != null && kind == AiTurnKind.NEW_TOPIC) {
            AiTranslatePolicy.targetLanguageName(translateSetting, question)
        } else {
            ""
        }
        val kindLabel = when {
            targetLanguage.isNotEmpty() -> "翻译"
            kind == AiTurnKind.NEW_TOPIC -> "问 AI"
            kind == AiTurnKind.EXPAND -> "继续展开"
            kind == AiTurnKind.CONTINUE_TRUNCATED -> "截断续答"
            else -> "继续追问"
        }
        titleView.text = "$kindLabel · 生成中"
        statusView.text = "会话 ${sessionId.take(6)}… · ${length.label}档" + (if (deep) " · ${AiOutputPolicy.DEEP_MODE_STATUS_NOTE}" else "")
        statusView.setTextColor(scope.colors.commentTextColor)
        outputView.text = if (kind == AiTurnKind.CONTINUE_TRUNCATED) lastAssistantText.ifEmpty { "正在从上次中断处续写…" } else "正在连接模型…"
        continueButton.visibility = View.GONE
        reducer = KimiStreamReducer().apply { start(System.currentTimeMillis()) }
        setApplyButtonsEnabled(false, false)
        cancelButton.text = "停止"
        cancelButton.isEnabled = true
        updateButtonsAlpha()
        scrollToBottom()

        retryLastTurn = { startSessionTurn(question, kind, sessionAtCall = baseSession) }
        val allowPersistNow = InputPrivacyGuard.blockReason(service.currentInputEditorInfo) == null

        activeJob = service.lifecycleScope.launch {
            try {
                val result = sessionRunner.runTurn(
                    RunTurnParams(
                        sessionId = sessionId,
                        source = if (translateSetting != null) AiSessionSource.TRANSLATE else (baseSession?.source ?: AiSessionSource.KEYBOARD_ASK),
                        existingSession = baseSession,
                        userText = if (targetLanguage.isNotEmpty()) AiTranslatePolicy.modelUserText(question) else question,
                        storeUserText = if (targetLanguage.isNotEmpty()) AiTranslatePolicy.storeUserText(question, targetLanguage) else question,
                        kind = kind,
                        provider = providerId,
                        endpoint = RunnerEndpoint(ep.baseUrl, ep.apiKey, ep.model),
                        baseSystemPrompt = when {
                            targetLanguage.isNotEmpty() -> AiTranslatePolicy.systemPromptForTarget(targetLanguage)
                            baseSession?.source == AiSessionSource.TRANSLATE -> AiTranslatePolicy.followupSystemPrompt()
                            else -> "你是准确的中文助手，直接回答用户问题，不输出无关寒暄。"
                        },
                        length = length,
                        deepMode = deep,
                        image = null,
                        allowPersist = allowPersistNow,
                        maxTokensOverride = com.osfans.trime.ime.ai.session.AiHistoryRuntime.debugMaxTokensOverride(service),
                        isStale = { seq != requestSeq || epochAtStart != inputSessionEpoch || root.visibility != View.VISIBLE },
                        onPartial = { partial ->
                            withContext(Dispatchers.Main.immediate) {
                                if (seq == requestSeq && root.visibility == View.VISIBLE) {
                                    outputView.text = if (kind == AiTurnKind.CONTINUE_TRUNCATED) lastAssistantText + partial else partial
                                    statusView.text = "流式接收中 · 已收 ${partial.length} 字"
                                    scrollToBottom()
                                }
                            }
                        },
                    ),
                )
                if (seq != requestSeq || epochAtStart != inputSessionEpoch) return@launch
                cancelButton.text = "关闭"
                when (result) {
                    is AiSessionResult.Ok -> {
                        activeSession = result.session
                        lastAssistantText = result.answerText
                        reducer = KimiStreamReducer(
                            AiStreamState.Succeeded(result.answerText, result.session.model, result.httpStatus, result.elapsedMs, result.finishReason),
                        )
                        renderState(reducer.state, appliedNote = null)
                        if (result.isTruncated) {
                            titleView.text = "${actionMode.label} · 回答被长度截断"
                            statusView.text = "回答被长度截断（${result.finishReason}），未当作完整答案，请点上方「继续」接着生成"
                            statusView.setTextColor(Color.rgb(0xB5, 0x2B, 0x1F))
                            continueButton.visibility = View.VISIBLE
                        } else {
                            val doneTitle = if (result.session.source == AiSessionSource.TRANSLATE && kind == AiTurnKind.NEW_TOPIC) {
                                "翻译"
                            } else if (kind == AiTurnKind.NEW_TOPIC) {
                                "问 AI"
                            } else {
                                kindLabel
                            }
                            titleView.text = "$doneTitle · 已完成"
                            continueButton.visibility = View.GONE
                            statusView.text = statusView.text.toString() + " · ${result.session.messages.size} 条会话消息"
                        }
                        updateButtonsAlpha()
                        scrollToBottom()
                    }

                    is AiSessionResult.Failed -> {
                        if (result.session != null) activeSession = result.session
                        lastAssistantText = ""
                        reducer = KimiStreamReducer(
                            AiStreamState.Failed(result.errorType, result.message, result.httpStatus, result.partialText, 0L),
                        )
                        renderState(reducer.state, appliedNote = null)
                        if (result.errorType == "length_empty") {
                            titleView.text = "问 AI · 长度截断无正文"
                            statusView.text = result.message
                        }
                        continueButton.visibility = View.GONE
                        cancelButton.text = "关闭"
                        updateButtonsAlpha()
                    }

                    is AiSessionResult.Blocked -> {
                        reducer = KimiStreamReducer()
                        titleView.text = "问 AI · 已拦截"
                        outputView.text = result.message
                        statusView.text = "未发起网络请求 · 未写入历史"
                        setApplyButtonsEnabled(false, false)
                        cancelButton.text = "关闭"
                        continueButton.visibility = View.GONE
                        updateButtonsAlpha()
                    }

                    is AiSessionResult.Stale -> Unit
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (seq == requestSeq) {
                    reducer = KimiStreamReducer(AiStreamState.Failed(e.javaClass.simpleName, e.message ?: "调用异常", null, "", 0L))
                    renderState(reducer.state, null)
                    continueButton.visibility = View.GONE
                    cancelButton.text = "关闭"
                    updateButtonsAlpha()
                }
            }
        }
    }

    private fun copyCurrentAnswer() {
        val text = when (val s = reducer.state) {
            is AiStreamState.Succeeded -> s.text
            else -> lastAssistantText.ifBlank { if (root.visibility == View.VISIBLE) outputView.text.toString() else "" }
        }
        if (text.isBlank()) {
            statusView.text = "当前没有可复制的回答正文"
            return
        }
        runCatching {
            val cm = service.getSystemService(android.content.ClipboardManager::class.java)
            cm?.setPrimaryClip(android.content.ClipData.newPlainText("trime_ai_answer", text))
            statusView.text = "已复制回答到剪贴板（手动复制，未改写输入框）"
        }.onFailure { statusView.text = "复制失败：系统剪贴板暂不可用" }
    }

    private fun showHistoryList() {
        scrollView.visibility = View.GONE
        historyScroll.visibility = View.VISIBLE
        historyBar.visibility = View.VISIBLE
        historyClearBtn.text = "清空历史"
        clearConfirmUntilMs = 0L
        titleView.text = "问历史 · 本地会话"
        statusView.text = "点会话打开继续追问；右侧「删除」删单条；「清空历史」需二次确认"
        renderHistoryRows(query = "")
    }

    private fun hideHistoryList() {
        historyScroll.visibility = View.GONE
        historyBar.visibility = View.GONE
        scrollView.visibility = View.VISIBLE
        historyClearBtn.text = "清空历史"
        clearConfirmUntilMs = 0L
    }

    private fun onHistoryFilterClicked() {
        val block = InputPrivacyGuard.blockReason(service.currentInputEditorInfo)
        val q = if (block != null) "" else inputTextController.captureSnapshot()?.promptText()?.trim().orEmpty()
        renderHistoryRows(query = q)
        statusView.text = if (q.isEmpty()) "未在输入框填写筛选词（或当前为保护框），已显示全部最近历史" else "按输入框筛选词「${q.take(20)}」过滤历史"
    }

    private fun onHistoryClearClicked() {
        val now = SystemClock.elapsedRealtime()
        if (now > clearConfirmUntilMs) {
            clearConfirmUntilMs = now + 4_000L
            historyClearBtn.text = "确认清空全部？"
            statusView.text = "4 秒内再点一次「确认清空全部？」才会删除本地 AI 历史（不影响输入框与 Vault）"
            return
        }
        clearConfirmUntilMs = 0L
        historyClearBtn.text = "清空历史"
        service.lifecycleScope.launch {
            withContext(Dispatchers.IO) { historyRepository.clearAll() }
            activeSession = null
            renderHistoryRows(query = "")
            statusView.text = "本地 AI 历史已全部清空"
        }
    }

    private fun renderHistoryRows(query: String) {
        val seq = requestSeq
        service.lifecycleScope.launch {
            val items = withContext(Dispatchers.IO) {
                if (query.isBlank()) historyRepository.list().take(40) else historyRepository.search(query, limit = 40)
            }
            if (seq != requestSeq || root.visibility != View.VISIBLE) return@launch
            historyItems.removeAllViews()
            historyRowViewRefs.clear()
            val textColor = scope.colors.keyTextColor
            val subColor = scope.colors.commentTextColor
            val df = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault())
            if (items.isEmpty()) {
                val emptyTv = TextView(service).apply {
                    text = if (query.isBlank()) "本地暂无 AI 历史会话（只有联网/对话成功或失败的非敏感会话才会留存）" else "没有匹配筛选词的历史会话"
                    setTextColor(subColor)
                    textSize = 13f
                    setPadding(service.dp(4), service.dp(16), service.dp(4), service.dp(16))
                }
                historyItems.addView(emptyTv)
                return@launch
            }
            items.forEach { s ->
                val row = LinearLayout(service).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, service.dp(4), 0, service.dp(4))
                }
                val main = TextView(service).apply {
                    val flag = when {
                        s.lastTruncated -> " · [上次截断]"
                        s.lastError != null -> " · [有错误状态]"
                        else -> ""
                    }
                    text = "${s.title}\n${s.source.label} · ${s.provider}/${s.model} · ${df.format(java.util.Date(s.updatedAtMs))}$flag\n${AiHistoryPolicy.previewOf(s, 70)}"
                    textSize = 12f
                    setTextColor(textColor)
                    isClickable = true
                    isFocusable = false
                    setPadding(service.dp(6), service.dp(4), service.dp(6), service.dp(4))
                    background = GradientDrawable().apply {
                        setColor(scope.colors.hilitedCandidateBackColor)
                        cornerRadius = service.dp(8).toFloat()
                    }
                    setOnClickListener { openSessionFromHistory(s.sessionId) }
                }
                val del = TextView(service).apply {
                    text = "删除"
                    textSize = 12f
                    gravity = Gravity.CENTER
                    isFocusable = false
                    isClickable = true
                    setTextColor(textColor)
                    setPadding(service.dp(6), 0, service.dp(6), 0)
                    setOnClickListener {
                        service.lifecycleScope.launch {
                            withContext(Dispatchers.IO) { historyRepository.delete(s.sessionId) }
                            if (activeSession?.sessionId == s.sessionId) activeSession = null
                            renderHistoryRows(query)
                            statusView.text = "已删除单条历史会话「${s.title.take(20)}」"
                        }
                    }
                }
                row.addView(main, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                row.addView(del, LinearLayout.LayoutParams(service.dp(52), service.dp(40)))
                historyItems.addView(row)
                historyRowViewRefs.add(Triple(s.sessionId, main, del))
            }
        }
    }

    private fun openSessionFromHistory(sessionId: String) {
        activeJob?.cancel()
        ++requestSeq
        retryLastTurn = null
        val session = runCatching { historyRepository.get(sessionId) }.getOrNull()
        if (session == null) {
            renderHistoryRows("")
            return
        }
        service.lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) { historyRepository.get(sessionId) } ?: session
            activeSession = loaded
            actionMode = AiActionMode.ASK
            hideHistoryList()
            applyGuard.reset()
            val priv = InputPrivacyGuard.blockReason(service.currentInputEditorInfo)
            snapshot = if (priv == null) runCatching { inputTextController.captureSnapshot() }.getOrNull() else null
            val lastA = loaded.messages.lastOrNull { it.role == "assistant" && it.error == null && it.content.isNotBlank() }
            if (lastA != null) {
                lastAssistantText = lastA.content
                reducer = KimiStreamReducer(AiStreamState.Succeeded(lastA.content, loaded.model, 200, 0L, lastA.finishReason))
                renderState(reducer.state, null)
                titleView.text = "历史会话 · 继续追问"
                statusView.text = "${loaded.source.label} · ${loaded.provider}/${loaded.model} · 可直接「继续展开」，或在输入框输入追问后点「输入框追问」"
            } else {
                lastAssistantText = ""
                reducer = KimiStreamReducer()
                outputView.text = loaded.lastError ?: "该历史会话暂无成功正文，可直接输入追问"
                statusView.text = "${loaded.source.label} · ${loaded.provider}/${loaded.model}"
                continueButton.visibility = View.GONE
                cancelButton.text = "关闭"
            }
            if (loaded.lastTruncated || lastA?.truncated == true) {
                statusView.text = "上次回答被长度截断，可点「继续」接着写，或输入新问题追问"
                continueButton.visibility = View.VISIBLE
            } else {
                continueButton.visibility = View.GONE
            }
            updateButtonsAlpha()
            scrollToBottom()
        }
    }

    private fun cardBtnObj(name: String, v: View): org.json.JSONObject {
        val loc = IntArray(2).also { v.getLocationOnScreen(it) }
        return org.json.JSONObject()
            .put("name", name)
            .put("cx", loc[0] + v.width / 2)
            .put("cy", loc[1] + v.height / 2)
            .put("shown", v.isShown && v.width > 0)
            .put("enabled", v.isEnabled)
    }

    fun debugCardStateJson(): String {
        val debuggable = (service.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        val rowsArr = org.json.JSONArray()
        if (historyScroll.visibility == View.VISIBLE) {
            for ((sid, main, del) in historyRowViewRefs) {
                if (!main.isShown) continue
                val l1 = IntArray(2).also { main.getLocationOnScreen(it) }
                val l2 = IntArray(2).also { del.getLocationOnScreen(it) }
                rowsArr.put(
                    org.json.JSONObject()
                        .put("sessionId", sid)
                        .put("cx", l1[0] + main.width / 2)
                        .put("cy", l1[1] + main.height / 2)
                        .put("delCx", l2[0] + del.width / 2)
                        .put("delCy", l2[1] + del.height / 2),
                )
            }
        }
        return org.json.JSONObject()
            .put("rootVisible", root.visibility == View.VISIBLE)
            .put("title", titleView.text?.toString() ?: "")
            .put("status", statusView.text?.toString() ?: "")
            .put("outputLength", outputView.text?.length ?: 0)
            .put("outputText", if (debuggable) outputView.text?.toString() ?: "" else "")
            .put("sessionId", activeSession?.sessionId ?: "")
            .put("sessionMessageCount", activeSession?.messages?.size ?: 0)
            .put("lastTruncated", (reducer.state as? AiStreamState.Succeeded)?.isTruncated == true || (reducer.state as? AiStreamState.EmptyResult)?.isTruncated == true)
            .put("streamState", reducer.state::class.simpleName ?: "")
            .put("failureMessage", (reducer.state as? AiStreamState.Failed)?.message ?: "")
            .put("historyClearText", historyClearBtn.text?.toString() ?: "")
            .put("historyVisible", historyScroll.visibility == View.VISIBLE)
            .put("isStreaming", reducer.state is AiStreamState.Streaming)
            .put(
                "buttons",
                org.json.JSONArray().apply {
                    put(cardBtnObj("length", lengthButton))
                    put(cardBtnObj("deep", deepButton))
                    put(cardBtnObj("expand", expandButton))
                    put(cardBtnObj("continue", continueButton))
                    put(cardBtnObj("field_followup", fieldFollowupButton))
                    put(cardBtnObj("history", historyButton))
                    put(cardBtnObj("copy", copyButton))
                    put(cardBtnObj("cancel", cancelButton))
                    put(cardBtnObj("replace", replaceButton))
                    put(cardBtnObj("append", appendButton))
                    put(cardBtnObj("close", closeButton))
                    put(cardBtnObj("translate", translateButton))
                    put(cardBtnObj("vocab", vocabButton))
                    put(cardBtnObj("vocab_open", vocabOpenButton))
                    put(cardBtnObj("history_back", historyBackBtn))
                    put(cardBtnObj("history_search", historySearchBtn))
                    put(cardBtnObj("history_clear", historyClearBtn))
                },
            )
            .put("historyRows", rowsArr)
            .toString()
    }

    private fun vocabBlacklistPrefixes(): List<String> {
        val extra = AppPrefs.defaultInstance().screenAssist.blacklistExtra.getValue()
            .split(',', '\n', '；', ';')
            .map { it.trim() }
            .filter { it.isNotBlank() }
        return ScreenSafetyGate.DEFAULT_BLACKLIST_PREFIXES + extra
    }

    private fun addCurrentToVocabBook() {
        val block = InputPrivacyGuard.blockReason(service.currentInputEditorInfo)
        if (block != null) {
            statusView.text = "隐私保护拦截，未加入生词本：$block"
            return
        }
        val hostPkg = service.currentInputEditorInfo?.packageName?.toString().orEmpty()
        if (ScreenSafetyGate.isBlacklistedPackage(hostPkg, vocabBlacklistPrefixes())) {
            statusView.text = "敏感应用黑名单保护，未加入生词本（0外发0落盘）"
            return
        }
        val snap = inputTextController.captureSnapshot()
        if (snap == null) {
            statusView.text = "未读取到输入框内容，未加入生词本"
            return
        }
        val term = VocabBookPolicy.candidateFromBounds(snap.fullText, snap.selectionStart, snap.selectionEnd)
        if (!VocabBookPolicy.isWordOrPhrase(term)) {
            titleView.text = "加入生词本"
            statusView.text = "请先选中一个单词或短语（不超过80字且非长句）再加入生词本"
            return
        }
        val contextText = (if (snap.hasValidSelection()) snap.fullText else term).take(VocabBookPolicy.MAX_CONTEXT_CHARS)
        val prefillMeaning = if (activeSession?.source == AiSessionSource.TRANSLATE && lastAssistantText.isNotBlank()) {
            lastAssistantText.take(VocabBookPolicy.MAX_MEANING_CHARS)
        } else {
            ""
        }
        val now = System.currentTimeMillis()
        val entry = com.osfans.trime.ime.ai.vocab.VocabEntry(
            id = VocabBookPolicy.newId(),
            term = term,
            context = contextText,
            meaning = prefillMeaning,
            sourceUrl = "",
            pageTitle = "键盘输入框",
            createdAtMs = now,
            updatedAtMs = now,
            sourcePackage = service.currentInputEditorInfo?.packageName?.toString().orEmpty(),
        )
        service.lifecycleScope.launch {
            val saved = withContext(Dispatchers.IO) { vocabRepository.upsert(entry) }
            val count = withContext(Dispatchers.IO) { vocabRepository.list().size }
            statusView.text = if (prefillMeaning.isNotBlank()) {
                "已加入本地生词本「${saved.term}」（已带入本地译文作释义，共 $count 条，未写入问历史）"
            } else {
                "已加入本地生词本「${saved.term}」（共 $count 条，未写入问历史）"
            }
            if (prefillMeaning.isBlank() && AppPrefs.defaultInstance().kimi.vocabAutoMeaning.getValue()) {
                requestCardVocabAiMeaning(saved)
            }
        }
    }

    private fun requestCardVocabAiMeaning(e: com.osfans.trime.ime.ai.vocab.VocabEntry) {
        if (InputPrivacyGuard.blockReason(service.currentInputEditorInfo) != null) return
        val sourcePkg = e.sourcePackage.ifBlank { service.currentInputEditorInfo?.packageName?.toString().orEmpty() }
        if (ScreenSafetyGate.isBlacklistedPackage(sourcePkg, vocabBlacklistPrefixes())) {
            statusView.text = "敏感应用黑名单保护，未请求生词 AI 释义（0外发）"
            return
        }
        val providerId = AiProviderId.fromWire(AppPrefs.defaultInstance().kimi.chatProvider.getValue())
        val ep = ProviderEndpointResolver.resolve(service, providerId, vision = false)
        if (ep.apiKey.isNullOrBlank()) return
        service.lifecycleScope.launch {
            val result = sessionRunner.runTurn(
                RunTurnParams(
                    sessionId = "vocab-card-" + e.id,
                    source = AiSessionSource.KEYBOARD_ASK,
                    existingSession = null,
                    userText = AiTranslatePolicy.vocabAiMeaningPrompt(e.term, e.context),
                    storeUserText = e.term,
                    kind = AiTurnKind.NEW_TOPIC,
                    provider = providerId,
                    endpoint = RunnerEndpoint(ep.baseUrl, ep.apiKey, ep.model),
                    baseSystemPrompt = "你是简明词典助手，只给单词或短语的准确释义与语境含义，不输出无关内容。",
                    length = AiAnswerLength.BRIEF,
                    deepMode = false,
                    allowNetwork = true,
                    allowPersist = false,
                ),
            )
            if (result is AiSessionResult.Ok) {
                withContext(Dispatchers.IO) { vocabRepository.updateMeaning(e.id, result.answerText) }
                if (root.visibility == View.VISIBLE) statusView.text = "已补充生词「${e.term}」的 AI 释义（未写入问历史）"
            }
        }
    }

    private fun openVocabBook() {
        runCatching {
            service.startActivity(
                android.content.Intent(service, com.osfans.trime.ui.vocab.VocabBookActivity::class.java)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }

    fun dismissCard() {
        requestSeq++
        activeJob?.cancel()
        activeJob = null
        clearPendingToolPlan()
        retryLastTurn = null
        toolConfirming = false
        root.visibility = View.GONE
    }

    fun onInputContextChanged() {
        inputSessionEpoch++
        activeSession = null
        retryLastTurn = null
        if (root.visibility == View.VISIBLE) {
            dismissCard()
        }
    }

    fun onViewDestroyed() {
        inputSessionEpoch++
        dismissCard()
    }
}
