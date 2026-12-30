/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.ai.session

import com.osfans.trime.ime.ai.provider.AiChatMessage
import kotlinx.serialization.Serializable

enum class AiSessionSource(val wire: String, val label: String) {
    KEYBOARD_ASK("keyboard_ask", "键盘问AI"),
    SCREEN_IMAGE("screen_image", "问屏幕"),
    SCREEN_TEXT("screen_text", "问文字"),
    TRANSLATE("translate", "翻译"),
    WEB_PAGE("web_page", "读网页"),
    ;

    companion object {
        fun fromWire(raw: String?): AiSessionSource = entries.firstOrNull { it.wire == raw } ?: SCREEN_TEXT
    }
}

@Serializable
data class AiChatSession(
    val sessionId: String,
    val mode: String,
    val title: String,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val provider: String,
    val model: String,
    val messages: List<AiChatMessage> = emptyList(),
    val lastError: String? = null,
    val lastTruncated: Boolean = false,
) {
    val source: AiSessionSource get() = AiSessionSource.fromWire(mode)
}

enum class AiAnswerLength(val wire: String, val label: String) {
    BRIEF("brief", "简洁"),
    STANDARD("standard", "标准"),
    DETAILED("detailed", "详细"),
    ;

    companion object {
        fun fromWire(raw: String?): AiAnswerLength = entries.firstOrNull { it.wire == raw } ?: STANDARD
    }
}

enum class AiTurnKind {
    NEW_TOPIC,
    FOLLOW_UP,
    CONTINUE_TRUNCATED,
    EXPAND,
    UPDATE_SNAPSHOT,
}
