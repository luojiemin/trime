/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.screenassist

enum class ScreenPanelMode(val label: String) {
    ASK_SCREEN("问屏幕"),
    ASK_TEXT("问文字"),
    ASK_HISTORY("问历史"),
}

enum class ScreenSendKind {
    IMAGE_WITH_CONTEXT,
    TEXT_ONLY_USER,
    TEXT_ONLY_SCREEN_SUMMARY,
}

data class ScreenSendPlan(
    val allowed: Boolean,
    val kind: ScreenSendKind,
    val code: String,
    val message: String,
    val showTextFallback: Boolean = false,
    val attachImage: Boolean = false,
    val includeSummaryInPrompt: Boolean = false,
    val showPreviewState: Boolean = false,
)

object ScreenSendPlanner {
    const val DEFAULT_PROMPT = "解释一下"

    fun sanitizeDefaultPrompt(raw: String?): String = raw?.trim()?.takeIf { it.isNotEmpty() }?.take(300) ?: DEFAULT_PROMPT

    /**
     * Pure plan for preview state and for the actual confirm/fallback click.
     * - ASK_TEXT never needs a screenshot and never includes screen summary.
     * - TEXT_ONLY_SCREEN_SUMMARY fallback is offered ONLY for non-secure screenshot failures with safe non-empty
     *   node text, and re-checks all privacy gates (never bypasses password/blacklist/NO_PERSONALIZED_LEARNING).
     * - True FLAG_SECURE / secure-window or redacted black frame stays hard-blocked without fallback.
     */
    fun plan(
        mode: ScreenPanelMode,
        hasImage: Boolean,
        hasSafeSummary: Boolean,
        imageContext: ScreenSafetyGate.ContextSnapshot,
        nowMs: Long,
        lastNetworkSendAtMs: Long = 0L,
        cooldownUntilMs: Long = 0L,
        forceTextFromScreen: Boolean = false,
    ): ScreenSendPlan {
        if (mode == ScreenPanelMode.ASK_HISTORY) {
            return ScreenSendPlan(false, ScreenSendKind.TEXT_ONLY_USER, "history_tab", "问历史模式仅浏览/追问已选会话，不发起屏幕预览发送")
        }
        if (mode == ScreenPanelMode.ASK_TEXT) {
            // Owner policy #2: block everything (including ASK_TEXT) inside default or custom blacklisted apps or revoked accessibility.
            val netCheck = ScreenSafetyGate.decide(
                ctx = ScreenSafetyGate.ContextSnapshot(
                    enabled = imageContext.enabled,
                    accessibilityGranted = imageContext.accessibilityGranted,
                    packageName = imageContext.packageName.ifBlank { "com.osfans.trime" },
                    extraBlacklist = imageContext.extraBlacklist,
                ),
                nowMs = nowMs,
                lastCaptureAtMs = lastNetworkSendAtMs,
                cooldownUntilMs = cooldownUntilMs,
            )
            if (!netCheck.allowed) {
                return ScreenSendPlan(false, ScreenSendKind.TEXT_ONLY_USER, netCheck.code, netCheck.message)
            }
            return ScreenSendPlan(
                allowed = true,
                kind = ScreenSendKind.TEXT_ONLY_USER,
                code = "ok",
                message = "仅发送你输入的问题",
            )
        }

        if (forceTextFromScreen) {
            val privacy = ScreenSafetyGate.decide(
                ctx = imageContext.copy(screenshotErrorCode = null, hasSecureFlag = false),
                nowMs = nowMs,
                lastCaptureAtMs = lastNetworkSendAtMs,
                cooldownUntilMs = cooldownUntilMs,
            )
            val fallbackSafe = !imageContext.hasSecureFlag &&
                imageContext.screenshotErrorCode != ScreenSafetyGate.SCREENSHOT_ERR_SECURE_WINDOW &&
                hasSafeSummary
            return if (fallbackSafe && privacy.allowed) {
                ScreenSendPlan(
                    allowed = true,
                    kind = ScreenSendKind.TEXT_ONLY_SCREEN_SUMMARY,
                    code = "ok",
                    message = "仅用屏幕文字发送（不含截图）",
                    showTextFallback = false,
                    attachImage = false,
                    includeSummaryInPrompt = true,
                )
            } else {
                ScreenSendPlan(
                    false,
                    ScreenSendKind.TEXT_ONLY_SCREEN_SUMMARY,
                    if (!fallbackSafe) "unsafe_or_empty_summary" else privacy.code,
                    "当前不满足仅用屏幕文字发送的安全条件",
                )
            }
        }

        val imageDecision = ScreenSafetyGate.decide(
            ctx = imageContext,
            nowMs = nowMs,
            lastCaptureAtMs = lastNetworkSendAtMs,
            cooldownUntilMs = cooldownUntilMs,
        )
        if (imageDecision.allowed && hasImage) {
            return ScreenSendPlan(
                allowed = true,
                kind = ScreenSendKind.IMAGE_WITH_CONTEXT,
                code = "ok",
                message = "仅本地预览，确认后发送",
                attachImage = true,
                includeSummaryInPrompt = true,
                showPreviewState = true,
            )
        }

        val secureHardBlock = imageContext.hasSecureFlag ||
            imageContext.screenshotErrorCode == ScreenSafetyGate.SCREENSHOT_ERR_SECURE_WINDOW ||
            imageDecision.code == "flag_secure"
        val textPrivacy = ScreenSafetyGate.decide(
            ctx = imageContext.copy(screenshotErrorCode = null, hasSecureFlag = false),
            nowMs = nowMs,
            lastCaptureAtMs = lastNetworkSendAtMs,
            cooldownUntilMs = cooldownUntilMs,
        )
        val canFallback = !secureHardBlock && hasSafeSummary && textPrivacy.allowed
        val code = if (!imageDecision.allowed) imageDecision.code else "screenshot_missing"
        return ScreenSendPlan(
            allowed = false,
            kind = ScreenSendKind.IMAGE_WITH_CONTEXT,
            code = code,
            message = if (secureHardBlock) "当前页面受系统安全保护，无法发送屏幕内容" else "截图暂不可用，可切换「问文字」或仅用屏幕文字",
            showTextFallback = canFallback,
        )
    }

    fun userPromptFor(kind: ScreenSendKind, summary: String, question: String): String {
        val q = question.trim().ifBlank { DEFAULT_PROMPT }.take(500)
        return when (kind) {
            ScreenSendKind.TEXT_ONLY_USER -> q
            ScreenSendKind.IMAGE_WITH_CONTEXT, ScreenSendKind.TEXT_ONLY_SCREEN_SUMMARY -> ScreenPromptBuilder.buildUserPayload(summary, q)
        }
    }

    fun systemPromptFor(kind: ScreenSendKind): String = when (kind) {
        ScreenSendKind.TEXT_ONLY_USER -> "你是简洁准确的中文助手，直接回答用户问题，篇幅精炼。"
        ScreenSendKind.IMAGE_WITH_CONTEXT, ScreenSendKind.TEXT_ONLY_SCREEN_SUMMARY -> ScreenPromptBuilder.SYSTEM_PROMPT
    }
}
