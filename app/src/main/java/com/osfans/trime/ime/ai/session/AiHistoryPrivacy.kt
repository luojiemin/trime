/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.ai.session

import com.osfans.trime.screenassist.ScreenSafetyGate

object AiHistoryPrivacy {
    fun canStoreScreenSession(
        gateCtx: ScreenSafetyGate.ContextSnapshot,
        networkPlanAllowed: Boolean,
        textGateAllowed: Boolean,
    ): Boolean {
        if (!networkPlanAllowed || !textGateAllowed) return false
        if (!gateCtx.enabled || !gateCtx.accessibilityGranted || gateCtx.keyguardLocked || gateCtx.browserIncognito) return false
        if (gateCtx.focusedNodeIsPassword || ScreenSafetyGate.isPasswordInputType(gateCtx.inputType)) return false
        if (gateCtx.imeNoPersonalizedLearning || gateCtx.hasSecureFlag) return false
        if (gateCtx.screenshotErrorCode == ScreenSafetyGate.SCREENSHOT_ERR_SECURE_WINDOW) return false
        val extra = gateCtx.extraBlacklist.split(',', '\n', '；', ';').filter { it.isNotBlank() }
        if (ScreenSafetyGate.isBlacklistedPackage(gateCtx.packageName, ScreenSafetyGate.DEFAULT_BLACKLIST_PREFIXES + extra)) return false
        return true
    }

    fun isSessionSafeForModelHistory(s: AiChatSession): Boolean {
        if (s.messages.isEmpty()) return false
        return s.messages.none { it.content.contains("data:image/", ignoreCase = true) }
    }
}
