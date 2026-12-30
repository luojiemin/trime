/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.data.voice

enum class VoiceStage {
    IDLE,
    LISTENING,
    WAITING_FINAL,
    SUCCEEDED,
    CANCELLED,
    ERROR,
}

/** Recognition language preference offered in voice settings. */
enum class VoiceLanguageMode(val wire: String) {
    ZH_EN("zh_en"),
    ZH("zh"),
    EN("en"),
    ;

    companion object {
        const val DEFAULT_WIRE = "zh_en"

        fun fromWire(raw: String?): VoiceLanguageMode = entries.firstOrNull { it.wire == raw } ?: ZH_EN
    }
}

/** Pure description of the recognizer request for a language mode. */
data class VoiceRecognitionSpec(
    val mode: VoiceLanguageMode,
    val primaryLanguage: String,
    val preferredLanguages: List<String>,
) {
    companion object {
        /** Ordered language preference extra (literal key used by recognizer services that support it). */
        const val EXTRA_LANGUAGE_PREFERENCES = "android.speech.extra.LANGUAGE_PREFERENCES"

        fun forMode(mode: VoiceLanguageMode): VoiceRecognitionSpec = when (mode) {
            VoiceLanguageMode.ZH_EN -> VoiceRecognitionSpec(mode, "zh-CN", listOf("zh-CN", "en-US"))
            VoiceLanguageMode.ZH -> VoiceRecognitionSpec(mode, "zh-CN", listOf("zh-CN"))
            VoiceLanguageMode.EN -> VoiceRecognitionSpec(mode, "en-US", listOf("en-US"))
        }
    }
}

data class VoiceState(
    val stage: VoiceStage = VoiceStage.IDLE,
    val statusText: String = "语音模式已打开，正在启动识别…",
    val previewText: String = "",
    val error: Boolean = false,
    val sessionActive: Boolean = false,
    val micActive: Boolean = false,
    val languageLabel: String = "",
    val preferredLanguages: List<String> = emptyList(),
    val serviceLabel: String = "",
)

data class VoiceTransition(
    val state: VoiceState,
    val commitEffect: String? = null,
)

object VoiceSessionLogic {
    fun initial(): VoiceState = VoiceState()

    fun onStartRequested(s: VoiceState): VoiceState = if (s.sessionActive) {
        s
    } else {
        s.copy(
            stage = VoiceStage.LISTENING,
            statusText = "正在启动语音识别服务…",
            previewText = "",
            error = false,
            sessionActive = true,
            micActive = true,
        )
    }

    fun onReadyForSpeech(s: VoiceState): VoiceState = if (!s.sessionActive) s else s.copy(statusText = "正在聆听，请说话…")

    fun onPartial(s: VoiceState, partial: String): VoiceState = if (!s.sessionActive || partial.isBlank()) {
        s
    } else {
        s.copy(previewText = partial, statusText = "识别中（部分结果仅预览，最终一次性上屏）…")
    }

    fun onStopRequested(s: VoiceState): VoiceState = if (!s.sessionActive || !s.micActive) {
        s
    } else {
        s.copy(stage = VoiceStage.WAITING_FINAL, statusText = "已停止收音，等待识别结果…", micActive = false)
    }

    fun onEndOfSpeech(s: VoiceState): VoiceState = if (!s.sessionActive) s else s.copy(stage = VoiceStage.WAITING_FINAL, statusText = "语音结束，正在获取识别结果…", micActive = false)

    fun onResults(s: VoiceState, finalText: String): VoiceTransition {
        if (!s.sessionActive) return VoiceTransition(s, null)
        return if (finalText.isNotBlank()) {
            VoiceTransition(
                s.copy(
                    stage = VoiceStage.SUCCEEDED,
                    statusText = "已上屏：${finalText.take(40)}",
                    previewText = finalText,
                    error = false,
                    sessionActive = false,
                    micActive = false,
                ),
                commitEffect = finalText,
            )
        } else {
            VoiceTransition(
                s.copy(
                    stage = VoiceStage.ERROR,
                    statusText = "识别结果为空，未上屏",
                    error = true,
                    sessionActive = false,
                    micActive = false,
                ),
                null,
            )
        }
    }

    fun onCancelRequested(s: VoiceState, silent: Boolean = false): VoiceState = if (!s.sessionActive && silent) {
        s.copy(micActive = false, sessionActive = false)
    } else {
        s.copy(
            stage = VoiceStage.CANCELLED,
            statusText = "已取消本次识别（未上屏）",
            previewText = "",
            error = false,
            sessionActive = false,
            micActive = false,
        )
    }

    fun onPermissionRequested(s: VoiceState): VoiceState = s.copy(
        stage = VoiceStage.IDLE,
        statusText = "正在申请麦克风权限（RECORD_AUDIO）…",
        error = false,
        sessionActive = false,
        micActive = false,
    )

    fun onPermissionResult(
        s: VoiceState,
        granted: Boolean,
        autoStart: Boolean = false,
    ): VoiceState = when {
        !granted -> s.copy(
            stage = VoiceStage.ERROR,
            statusText = "未授予麦克风权限（RECORD_AUDIO），无法语音识别；请在系统设置中允许麦克风权限后重试",
            error = true,
            sessionActive = false,
            micActive = false,
        )

        autoStart -> onStartRequested(s).copy(statusText = "麦克风权限已授予，正在开始识别…")

        else -> s.copy(
            stage = VoiceStage.IDLE,
            statusText = "麦克风权限已授予 · 点击「开始识别」后开始录音",
            error = false,
            sessionActive = false,
            micActive = false,
        )
    }

    fun onInputSessionEnded(s: VoiceState): VoiceState = if (s.sessionActive) {
        s.copy(
            stage = VoiceStage.CANCELLED,
            statusText = "键盘已关闭或输入会话已结束，已停止收音（未上屏）",
            previewText = "",
            error = false,
            sessionActive = false,
            micActive = false,
        )
    } else {
        s.copy(micActive = false, sessionActive = false)
    }

    fun onServiceUnavailable(s: VoiceState, reason: String): VoiceState = s.copy(
        stage = VoiceStage.ERROR,
        statusText = "语音识别不可用：$reason",
        error = true,
        sessionActive = false,
        micActive = false,
    )

    fun onCustomError(s: VoiceState, fullMessage: String): VoiceState = if (!s.sessionActive) {
        s
    } else {
        s.copy(
            stage = VoiceStage.ERROR,
            statusText = fullMessage,
            error = true,
            sessionActive = false,
            micActive = false,
        )
    }

    fun onError(s: VoiceState, code: Int): VoiceState = if (!s.sessionActive) {
        // Late callbacks (e.g. ERROR_CLIENT emitted by SpeechRecognizer.cancel()) must not override cancel/stop.
        s
    } else {
        s.copy(
            stage = VoiceStage.ERROR,
            statusText = "语音识别失败：${errorReason(code)}",
            error = true,
            sessionActive = false,
            micActive = false,
        )
    }

    fun errorReason(code: Int): String = when (code) {
        1 -> "网络超时（ERROR_NETWORK_TIMEOUT=1）"
        2 -> "网络不可用或识别服务需联网（ERROR_NETWORK=2）"
        3 -> "音频录制错误（ERROR_AUDIO=3）"
        4 -> "识别服务端错误（ERROR_SERVER=4）"
        5 -> "客户端错误（ERROR_CLIENT=5）"
        6 -> "未检测到语音输入超时（ERROR_SPEECH_TIMEOUT=6）"
        7 -> "未识别到匹配语音（ERROR_NO_MATCH=7）"
        8 -> "识别服务忙（ERROR_RECOGNIZER_BUSY=8）"
        9 -> "缺少麦克风录音权限（ERROR_INSUFFICIENT_PERMISSIONS=9）"
        else -> "识别错误码 $code"
    }
}
