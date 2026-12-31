/*
 * SPDX-FileCopyrightText: 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.jarvis.voice

/** Pure offline-only TTS voice selection and speech locale policy (zero cloud synthesis fallback). */
object OfflineTtsPolicy {
    const val IDLE_RELEASE_TIMEOUT_MS = 90_000L

    const val LANG_AUTO = "auto"
    const val LANG_ZH = "zh-CN"
    const val LANG_EN = "en-US"

    data class VoiceCandidate(
        val id: String,
        val languageTag: String,
        val isNetworkConnectionRequired: Boolean,
        val quality: Int = 0,
    )

    fun isOfflineCandidate(c: VoiceCandidate): Boolean = c.isNetworkConnectionRequired == false

    fun isSameBaseLanguage(localeTagA: String, localeTagB: String): Boolean = localeTagA.lowercase().substringBefore('-').substringBefore('_') ==
        localeTagB.lowercase().substringBefore('-').substringBefore('_')

    /** Hard pre-speak guard: engine must currently hold the exact offline voice object we chose (setLanguage could override it). */
    fun isSelectedVoiceOfflineAndMatching(expectedVoiceName: String, actualVoiceName: String?, actualNetworkRequired: Boolean?): Boolean = actualVoiceName != null && actualVoiceName == expectedVoiceName && actualNetworkRequired == false

    /** Never returns a network-required voice. Returns null when no offline voice matches target language. */
    fun chooseOfflineVoice(candidates: List<VoiceCandidate>, targetLanguageTag: String): VoiceCandidate? {
        val offline = candidates.filter { isOfflineCandidate(it) }
        if (offline.isEmpty()) return null
        val targetBase = targetLanguageTag.lowercase().substringBefore('-').substringBefore('_')
        val exact = offline.filter { it.languageTag.lowercase().replace('_', '-') == targetLanguageTag.lowercase().replace('_', '-') }
            .maxByOrNull { it.quality }
        if (exact != null) return exact
        val sameLang = offline.filter { it.languageTag.lowercase().startsWith(targetBase) }.maxByOrNull { it.quality }
        return sameLang
    }

    fun nextLangSetting(current: String): String = when (current) {
        LANG_AUTO -> LANG_ZH
        LANG_ZH -> LANG_EN
        else -> LANG_AUTO
    }

    fun langLabel(setting: String): String = when (setting) {
        LANG_ZH -> "朗读:中文"
        LANG_EN -> "朗读:EN"
        else -> "朗读:自动"
    }

    /** Language follows answer content by default (auto) or explicit user setting. */
    fun resolveSpeechLocaleTag(text: String, userSetting: String = LANG_AUTO): String = when (userSetting) {
        LANG_ZH -> LANG_ZH

        LANG_EN -> LANG_EN

        else -> {
            val cjk = text.count { it.code in 0x4E00..0x9FFF }
            val latin = text.count { it.isLetter() && it.code < 128 }
            when {
                cjk == 0 && latin == 0 -> LANG_ZH
                cjk > 0 && cjk * 2 >= latin -> LANG_ZH
                else -> LANG_EN
            }
        }
    }

    fun nextRate(rate: Float): Float = when {
        kotlin.math.abs(rate - 1.0f) < 0.05f -> 1.2f
        rate > 1.1f -> 0.8f
        else -> 1.0f
    }

    fun rateLabel(rate: Float): String = "${String.format(java.util.Locale.US, "%.1f", rate)}x"
}
