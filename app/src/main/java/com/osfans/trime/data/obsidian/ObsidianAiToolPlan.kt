/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.data.obsidian

import java.security.MessageDigest
import java.util.TimeZone

/**
 * Offline safety boundary for future "Ask AI edits Obsidian" tools.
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
        CREATE_NOTE("create_note"),
    }

    data class Request(
        val tool: Tool,
        val vaultTreeUri: String,
        val relativePath: String,
        val text: String,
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

    fun buildPlan(
        req: Request,
        selectedVaultTreeUri: String,
        existingFileText: String?,
        fileExists: Boolean,
        nowMs: Long,
        timeZone: TimeZone = TimeZone.getDefault(),
        ttlMs: Long = DEFAULT_TTL_MS,
    ): PlanResult {
        if (selectedVaultTreeUri.isBlank()) return PlanResult.Refused("当前未选择已授权 Vault")
        if (req.vaultTreeUri.isBlank() || req.vaultTreeUri != selectedVaultTreeUri) {
            return PlanResult.Refused("请求目标 Vault 与当前已选 Vault 不一致，禁止跨库写入")
        }
        val rel = try {
            ObsidianRelativePath.resolveRelativePath(req.relativePath, nowMs, timeZone)
        } catch (e: Exception) {
            return PlanResult.Refused("相对路径不安全：${e.message ?: "非法路径"}")
        }
        if (!rel.endsWith(".md", ignoreCase = true)) {
            return PlanResult.Refused("仅允许写入 Vault 内 Markdown（.md）文件")
        }
        val limit = if (req.tool == Tool.CREATE_NOTE) MAX_NOTE_CHARS else MAX_SHORT_TEXT_CHARS
        if (req.text.length > limit) return PlanResult.Refused("写入内容超长（>$limit 字符），拒绝执行")

        val before = existingFileText.orEmpty()
        val after = when (req.tool) {
            Tool.APPEND_INBOX_TODO -> MarkdownTodoParser.appendCheckboxItem(before, req.text)
                ?: return PlanResult.Refused("待办内容为空或不可写入")

            Tool.APPEND_DAILY_NOTE -> MarkdownTodoParser.appendNoteLine(before, req.text)
                ?: return PlanResult.Refused("日记内容为空或不可写入")

            Tool.CREATE_NOTE -> {
                if (fileExists && before.isNotEmpty()) return PlanResult.Refused("目标文件已存在且非空，禁止 AI 覆盖已有笔记")
                if (req.text.isBlank()) return PlanResult.Refused("新建笔记内容为空")
                req.text
            }
        }
        if (after.length > before.length + limit + 16) {
            return PlanResult.Refused("预计写入量超出上限")
        }

        val canonical = canonicalPayload(req.vaultTreeUri, req.tool, rel, before, after, nowMs, nowMs + ttlMs)
        val planId = sha256Hex(canonical)
        val previewSummary = when (req.tool) {
            Tool.APPEND_INBOX_TODO -> "向 $rel 追加待办：${MarkdownTodoParser.normalizeTodoInput(req.text)}"
            Tool.APPEND_DAILY_NOTE -> "向 $rel 追加日记行：${MarkdownTodoParser.normalizeTodoInput(req.text)}"
            Tool.CREATE_NOTE -> "在 $rel 新建笔记（${req.text.length} 字符），不会覆盖已有非空文件"
        }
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
        )
        return PlanResult.Ready(plan, userTokenFor(plan))
    }

    fun userTokenFor(plan: Plan): String = sha256Hex(
        "USER_CONFIRM:" + canonicalPayload(
            plan.vaultTreeUri,
            plan.tool,
            plan.relativePath,
            plan.beforeText,
            plan.afterText,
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
        createdAt: Long,
        expiresAt: Long,
    ): String = listOf(vault, tool.wire, rel, before.hashCode().toString(), sha256Hex(after), createdAt.toString(), expiresAt.toString()).joinToString("|")

    private fun sha256Hex(input: String): String = MessageDigest.getInstance("SHA-256")
        .digest(input.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
}

/** Tracks used plan IDs so each user confirmation executes at most once. */
class ObsidianAiConfirmationLedger {
    private val consumedPlanIds = mutableSetOf<String>()

    @Synchronized
    fun confirmAndExecute(
        plan: ObsidianAiToolPlan.Plan,
        token: String,
        selectedVaultTreeUriNow: String,
        nowMs: Long,
        executor: (ObsidianAiToolPlan.Plan) -> Unit,
    ): ObsidianAiToolPlan.ExecutionResult {
        if (plan.vaultTreeUri != selectedVaultTreeUriNow) {
            return ObsidianAiToolPlan.ExecutionResult.Rejected("预览后已切换 Vault，拒绝执行旧计划")
        }
        if (nowMs < plan.createdAtMs || nowMs > plan.expiresAtMs) {
            return ObsidianAiToolPlan.ExecutionResult.Rejected("确认预览已过期，请重新生成并确认")
        }
        if (token != ObsidianAiToolPlan.userTokenFor(plan)) {
            return ObsidianAiToolPlan.ExecutionResult.Rejected("确认凭证与计划内容不匹配，禁止未确认或篡改后执行")
        }
        if (plan.planId in consumedPlanIds) {
            return ObsidianAiToolPlan.ExecutionResult.Rejected("该确认已消费过，禁止重放执行")
        }
        consumedPlanIds.add(plan.planId)
        return try {
            executor(plan)
            ObsidianAiToolPlan.ExecutionResult.Executed(plan.planId)
        } catch (e: Exception) {
            ObsidianAiToolPlan.ExecutionResult.Rejected("执行失败：${e.message ?: e.javaClass.simpleName}")
        }
    }
}
