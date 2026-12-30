/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.ai

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.LayoutInflater
import android.view.View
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
import com.osfans.trime.ime.core.TrimeInputMethodService
import com.osfans.trime.ime.input.InputPrivacyGuard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.kodein.di.DI
import org.kodein.di.DIAware
import org.kodein.di.instance
import splitties.dimensions.dp

private enum class AiActionMode(val label: String) {
    POLISH("极速润色"),
    ASK("问 AI"),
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
    private val scrollView: ScrollView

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
        scrollView = view.findViewById(R.id.ai_scroll)

        styleViews()
        closeButton.setOnClickListener { dismissCard() }
        cancelButton.setOnClickListener { onCancelOrCloseClicked() }
        replaceButton.setOnClickListener {
            if (actionMode == AiActionMode.OB_TOOL) onToolConfirmClicked() else onManualReplace()
        }
        appendButton.setOnClickListener {
            if (actionMode == AiActionMode.OB_TOOL) startObToolPreview() else onManualAppend()
        }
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
        lastOption = option
        showTechDetail = false
        val mode = when {
            option.equals("ask", ignoreCase = true) -> AiActionMode.ASK
            option.equals("ob_tool", ignoreCase = true) || option.equals("ob", ignoreCase = true) -> AiActionMode.OB_TOOL
            else -> AiActionMode.POLISH
        }
        actionMode = mode
        activeJob?.cancel()
        val seq = ++requestSeq
        clearPendingToolPlan()

        root.visibility = View.VISIBLE
        applyGuard.reset()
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
        listOf(cancelButton, replaceButton, appendButton).forEach { btn ->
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
            start(lastOption)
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

    fun dismissCard() {
        requestSeq++
        activeJob?.cancel()
        activeJob = null
        clearPendingToolPlan()
        toolConfirming = false
        root.visibility = View.GONE
    }

    fun onInputContextChanged() {
        inputSessionEpoch++
        if (root.visibility == View.VISIBLE) {
            dismissCard()
        }
    }

    fun onViewDestroyed() {
        inputSessionEpoch++
        dismissCard()
    }
}
