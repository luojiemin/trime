/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.input

import android.view.inputmethod.EditorInfo
import com.osfans.trime.screenassist.ScreenSafetyGate

/**
 * Shared IME-side privacy gate for sensitive input fields (password variants and
 * IME_FLAG_NO_PERSONALIZED_LEARNING). Prevents reading plaintext for external LLM calls,
 * Vault writes, cloud voice recognition, AI cleanup, or topic history.
 */
object InputPrivacyGuard {
    const val IME_FLAG_NO_PERSONALIZED_LEARNING = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING

    fun isPasswordEditor(inputType: Int): Boolean = ScreenSafetyGate.isPasswordInputType(inputType)

    fun isNoPersonalizedLearning(imeOptions: Int): Boolean = (imeOptions and IME_FLAG_NO_PERSONALIZED_LEARNING) != 0

    fun isSensitiveEditor(inputType: Int, imeOptions: Int): Boolean = isPasswordEditor(inputType) || isNoPersonalizedLearning(imeOptions)

    fun isSensitiveEditor(info: EditorInfo?): Boolean {
        if (info == null) return false
        return isSensitiveEditor(info.inputType, info.imeOptions)
    }

    fun blockReason(inputType: Int, imeOptions: Int): String? = when {
        isPasswordEditor(inputType) -> "当前为密码输入框，禁止读取明文外发 AI 或写入 Vault"
        isNoPersonalizedLearning(imeOptions) -> "当前输入框已开启隐私保护（NO_PERSONALIZED_LEARNING），禁止外发 AI 或写入 Vault"
        else -> null
    }

    fun blockReason(info: EditorInfo?): String? {
        if (info == null) return null
        return blockReason(info.inputType, info.imeOptions)
    }
}
