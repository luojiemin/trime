/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.data.obsidian

import kotlinx.coroutines.CancellationException
import java.security.MessageDigest
import java.util.TimeZone

/**
 * Offline safety boundary for "Ask AI edits Obsidian" tools.
 * The model may only produce a structured request for allowlisted tools inside the already-selected Vault.
 * Execution requires a user-previewed, expiring, single-use confirmation token and never runs model-supplied code or paths.
 */
object ObsidianAiToolPlan {
    const val MAX_SHORT_TEXT_CHARS = 500
    const val MAX_NOTE_CHARS = 8000
    const val DEFAULT_TTL_MS = 120_000L

    enum class Tool(val wire: String) {
        APPEND_INBOX_TODO("append_inbox_todo"),
        APPEND_DAILY_NOTE("append_daily_note"),
        TOGGLE_TODO("toggle_todo"),
        APPEND_MARKDOWN("append_markdown"),
        CREATE_NOTE("create_note"),
    }

    data class Request(
        val tool: Tool,
        val vaultTreeUri: String,
        val relativePath: String,
        val text: String,
        val targetChecked: Boolean = true,
        val todoMatchText: String = "",
        val todoLineIndex: Int = -1,
    )

    data class Plan(
        val planId: String,
        val vaultTreeUri: String,
        val tool: Tool,
        val relativePath: String,
        val beforeText: String,
        val afterText: String,
        val previewSummary: String,
        val createdAtMs: Long,
        val expiresAtMs: Long,
        val fileExisted: Boolean = true,
    )

    sealed class PlanResult {
        /** userToken is for the UI confirmation button only; never include it in model prompts. */
        data class Ready(val plan: Plan, val userToken: String) : PlanResult()

        data class Refused(val reason: String) : PlanResult()
    }

    sealed class ExecutionResult {
        data class Executed(val planId: String) : ExecutionResult()

        data class Rejected(val reason: String) : ExecutionResult()
    }

    fun resolveTargetRelativePath(
        req: Request,
        inboxPath: String,
        dailyPath: String,
        nowMs: Long,
        timeZone: TimeZone = TimeZone.getDefault(),
    ): String {
        val (raw, expandDate) = when (req.tool) {
            Tool.APPEND_INBOX_TODO -> inboxPath to true
            Tool.APPEND_DAILY_NOTE -> dailyPath to true
            Tool.TOGGLE_TODO -> req.relativePath.trim().ifBlank { inboxPath } to false
            Tool.APPEND_MARKDOWN, Tool.CREATE_NOTE -> req.relativePath to false
        }
        return ObsidianRelativePath.resolveRelativePath(raw, nowMs, timeZone, expandDate = expandDate)
    }

    fun buildPlan(
        req: Request,
        selectedVaultTreeUri: String,
        existingFileText: String?,
        fileExists: Boolean,
        nowMs: Long,
        timeZone: TimeZone = TimeZone.getDefault(),
        ttlMs: Long = DEFAULT_TTL_MS,
        resolvedInboxPath: String = ObsidianRelativePath.DEFAULT_INBOX_TEMPLATE,
        resolvedDailyPath: String = ObsidianRelativePath.DEFAULT_DAILY_TEMPLATE,
    ): PlanResult {
        if (selectedVaultTreeUri.isBlank()) return PlanResult.Refused("当前未选择已授权 Vault")
        if (req.vaultTreeUri.isBlank() || req.vaultTreeUri != selectedVaultTreeUri) {
            return PlanResult.Refused("请求目标 Vault 与当前已选 Vault 不一致，禁止跨库写入")
        }
        val rel = try {
            resolveTargetRelativePath(req, resolvedInboxPath, resolvedDailyPath, nowMs, timeZone)
        } catch (e: Exception) {
            return PlanResult.Refused("相对路径不安全：${e.message ?: "非法路径"}")
        }
        if (!rel.endsWith(".md", ignoreCase = true)) {
            return PlanResult.Refused("仅允许写入 Vault 内 Markdown（.md）文件")
        }
        val limit = if (req.tool == Tool.CREATE_NOTE || req.tool == Tool.APPEND_MARKDOWN) MAX_NOTE_CHARS else MAX_SHORT_TEXT_CHARS
        if (req.tool != Tool.TOGGLE_TODO && req.text.length > limit) return PlanResult.Refused("写入内容超长（>$limit 字符），拒绝执行")
        if (req.todoMatchText.length > MAX_SHORT_TEXT_CHARS) return PlanResult.Refused("待办定位文字超长，拒绝执行")

        val before = existingFileText.orEmpty()
        val after: String
        val previewSummary: String
        when (req.tool) {
            Tool.APPEND_INBOX_TODO -> {
                after = MarkdownTodoParser.appendCheckboxItem(before, req.text)
                    ?: return PlanResult.Refused("待办内容为空或不可写入")
                previewSummary = "向 Inbox $rel 新增待办：${MarkdownTodoParser.normalizeTodoInput(req.text)}"
            }

            Tool.APPEND_DAILY_NOTE -> {
                after = MarkdownTodoParser.appendNoteLine(before, req.text)
                    ?: return PlanResult.Refused("日记内容为空或不可写入")
                previewSummary = "向当天日记 $rel 追加日记行：${MarkdownTodoParser.normalizeTodoInput(req.text)}"
            }

            Tool.APPEND_MARKDOWN -> {
                after = MarkdownTodoParser.appendMarkdownBlock(before, req.text)
                    ?: return PlanResult.Refused("追加内容为空或不可写入")
                previewSummary = "向指定笔记 $rel 追加内容（${MarkdownTodoParser.normalizeTodoInput(req.text).take(60)}）"
            }

            Tool.TOGGLE_TODO -> {
                if (before.isEmpty()) return PlanResult.Refused("目标文件 $rel 不存在或为空，无法勾选待办")
                val item = MarkdownTodoParser.findUniqueTodo(before, rel, req.todoMatchText, req.todoLineIndex)
                    ?: return PlanResult.Refused("在 $rel 中未找到唯一匹配的待办（匹配文字：「${req.todoMatchText}」，行号：${req.todoLineIndex}），请补充精确待办文字")
                if (item.checked == req.targetChecked) {
                    return PlanResult.Refused("该待办已是目标状态（${if (req.targetChecked) "已勾选" else "未勾选"}），无需重复写入")
                }
                after = MarkdownTodoParser.toggle(before, item, req.targetChecked)
                    ?: return PlanResult.Refused("待办行在外部已变动或无法安全定位，拒绝勾选")
                previewSummary = "在 $rel 第 ${item.lineIndex + 1} 行${if (req.targetChecked) "勾选" else "取消勾选"}待办：${item.text}"
            }

            Tool.CREATE_NOTE -> {
                if (fileExists && before.isNotEmpty()) return PlanResult.Refused("目标文件已存在且非空，禁止 AI 覆盖已有笔记")
                if (req.text.isBlank()) return PlanResult.Refused("新建笔记内容为空")
                after = req.text
                previewSummary = "在 $rel 新建笔记（${req.text.length} 字符），不会覆盖已有非空文件"
            }
        }
        val growthCap = if (req.tool == Tool.TOGGLE_TODO) 8 else limit * 2 + 16
        if (after.length > before.length + growthCap || after.length > 2_000_000) {
            return PlanResult.Refused("预计写入量超出上限")
        }

        val canonical = canonicalPayload(req.vaultTreeUri, req.tool, rel, before, after, fileExists, nowMs, nowMs + ttlMs)
        val planId = sha256Hex(canonical)
        val plan = Plan(
            planId = planId,
            vaultTreeUri = req.vaultTreeUri,
            tool = req.tool,
            relativePath = rel,
            beforeText = before,
            afterText = after,
            previewSummary = previewSummary,
            createdAtMs = nowMs,
            expiresAtMs = nowMs + ttlMs,
            fileExisted = fileExists,
        )
        return PlanResult.Ready(plan, userTokenFor(plan))
    }

    fun diffPreview(before: String, after: String, maxLines: Int = 24): String {
        val a = before.split('\n')
        val b = after.split('\n')
        val lines = mutableListOf<String>()
        var i = 0
        var j = 0
        while ((i < a.size || j < b.size) && lines.size < maxLines) {
            val la = a.getOrNull(i)
            val lb = b.getOrNull(j)
            when {
                la != null && lb != null && la == lb -> {
                    i++
                    j++
                }

                la != null && (lb == null || !b.subList(j, minOf(b.size, j + 4)).contains(la)) -> {
                    lines.add("- ${la.take(80)}")
                    i++
                }

                lb != null -> {
                    lines.add("+ ${lb.take(80)}")
                    j++
                }
            }
        }
        return if (lines.isEmpty()) "（内容无变化）" else lines.joinToString("\n") + if (lines.size >= maxLines) "\n…（差异过长已截断）" else ""
    }

    private val processSalt: String = java.util.UUID.randomUUID().toString()

    fun userTokenFor(plan: Plan): String = sha256Hex(
        "USER_CONFIRM:$processSalt:" + canonicalPayload(
            plan.vaultTreeUri,
            plan.tool,
            plan.relativePath,
            plan.beforeText,
            plan.afterText,
            plan.fileExisted,
            plan.createdAtMs,
            plan.expiresAtMs,
        ),
    )

    private fun canonicalPayload(
        vault: String,
        tool: Tool,
        rel: String,
        before: String,
        after: String,
        fileExisted: Boolean,
        createdAt: Long,
        expiresAt: Long,
    ): String = listOf(
        vault,
        tool.wire,
        rel,
        sha256Hex(before),
        sha256Hex(after),
        fileExisted.toString(),
        createdAt.toString(),
        expiresAt.toString(),
    ).joinToString("|")

    internal fun sha256Hex(input: String): String = MessageDigest.getInstance("SHA-256")
        .digest(input.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
}

/** Tracks used plan IDs so each user confirmation executes at most once (bounded to prevent unbounded growth). */
class ObsidianAiConfirmationLedger(
    private val maxTrackedIds: Int = 512,
) {
    private val consumedPlanIds = LinkedHashMap<String, Long>()

    private fun pruneExpired(nowMs: Long) {
        val it = consumedPlanIds.entries.iterator()
        while (it.hasNext()) {
            if (it.next().value < nowMs) it.remove()
        }
        while (consumedPlanIds.size > maxTrackedIds) {
            val eldest = consumedPlanIds.entries.firstOrNull()?.key ?: break
            consumedPlanIds.remove(eldest)
        }
    }

    fun trackedCount(): Int = synchronized(this) { consumedPlanIds.size }

    fun validateAndConsumeLocked(
        plan: ObsidianAiToolPlan.Plan,
        token: String,
        selectedVaultTreeUriNow: String,
        nowMs: Long,
        expectedSessionToken: String? = null,
        currentSessionToken: String? = expectedSessionToken,
    ): String? {
        pruneExpired(nowMs)
        if (plan.vaultTreeUri != selectedVaultTreeUriNow) {
            return "预览后已切换 Vault，拒绝执行旧计划"
        }
        if (nowMs < plan.createdAtMs || nowMs > plan.expiresAtMs) {
            return "确认预览已过期，请重新生成并确认"
        }
        if (token != ObsidianAiToolPlan.userTokenFor(plan)) {
            return "确认凭证与计划内容不匹配，禁止未确认或篡改后执行"
        }
        if (expectedSessionToken != null && currentSessionToken != expectedSessionToken) {
            return "输入会话已变化，拒绝写入，请重新生成并确认"
        }
        if (plan.planId in consumedPlanIds) {
            return "该确认已消费过，禁止重放执行"
        }
        consumedPlanIds[plan.planId] = plan.expiresAtMs
        pruneExpired(nowMs)
        return null
    }

    @Synchronized
    fun confirmAndExecute(
        plan: ObsidianAiToolPlan.Plan,
        token: String,
        selectedVaultTreeUriNow: String,
        nowMs: Long,
        expectedSessionToken: String? = null,
        currentSessionToken: String? = expectedSessionToken,
        executor: (ObsidianAiToolPlan.Plan) -> Unit,
    ): ObsidianAiToolPlan.ExecutionResult {
        val error = validateAndConsumeLocked(plan, token, selectedVaultTreeUriNow, nowMs, expectedSessionToken, currentSessionToken)
        if (error != null) return ObsidianAiToolPlan.ExecutionResult.Rejected(error)
        return try {
            executor(plan)
            ObsidianAiToolPlan.ExecutionResult.Executed(plan.planId)
        } catch (e: Exception) {
            ObsidianAiToolPlan.ExecutionResult.Rejected("执行失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    suspend fun confirmAndExecuteSuspend(
        plan: ObsidianAiToolPlan.Plan,
        token: String,
        selectedVaultTreeUriNow: String,
        nowMs: Long,
        expectedSessionToken: String? = null,
        currentSessionToken: String? = expectedSessionToken,
        executor: suspend (ObsidianAiToolPlan.Plan) -> Unit,
    ): ObsidianAiToolPlan.ExecutionResult {
        val error = synchronized(this) {
            validateAndConsumeLocked(plan, token, selectedVaultTreeUriNow, nowMs, expectedSessionToken, currentSessionToken)
        }
        if (error != null) return ObsidianAiToolPlan.ExecutionResult.Rejected(error)
        return try {
            executor(plan)
            ObsidianAiToolPlan.ExecutionResult.Executed(plan.planId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ObsidianAiToolPlan.ExecutionResult.Rejected("执行失败（未写入或写入被安全闸拒绝）：${e.message ?: e.javaClass.simpleName}")
        }
    }
}
