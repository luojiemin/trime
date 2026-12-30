/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ui.main.settings

import android.os.Bundle
import androidx.preference.ListPreference
import androidx.preference.Preference
import com.osfans.trime.R
import com.osfans.trime.data.voice.VoiceLanguageMode
import com.osfans.trime.data.voice.VoiceRecognitionSpec
import com.osfans.trime.ui.common.PaddingPreferenceFragment

class VoiceSettingsFragment : PaddingPreferenceFragment() {
    private lateinit var languagePreference: ListPreference
    private lateinit var requestSummaryPreference: Preference

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        val ctx = preferenceManager.context
        preferenceScreen = preferenceManager.createPreferenceScreen(ctx).apply {
            isIconSpaceReserved = false

            languagePreference = ListPreference(ctx).apply {
                key = "voice_language"
                isIconSpaceReserved = false
                setTitle(R.string.voice_language)
                entries = arrayOf(
                    getString(R.string.voice_language_zh_en),
                    getString(R.string.voice_language_zh),
                    getString(R.string.voice_language_en),
                )
                entryValues = VoiceLanguageMode.entries.map { it.wire }.toTypedArray()
                setDefaultValue(VoiceLanguageMode.DEFAULT_WIRE)
                summaryProvider = ListPreference.SimpleSummaryProvider.getInstance()
                setOnPreferenceChangeListener { _, newValue ->
                    updateRequestSummary(VoiceLanguageMode.fromWire(newValue as? String))
                    true
                }
            }
            addPreference(languagePreference)

            requestSummaryPreference = Preference(ctx).apply {
                key = "voice_request_summary"
                isIconSpaceReserved = false
                isSelectable = false
                setTitle(R.string.voice_request_summary)
            }
            addPreference(requestSummaryPreference)
        }
        updateRequestSummary(VoiceLanguageMode.fromWire(preferenceManager.sharedPreferences?.getString("voice_language", VoiceLanguageMode.DEFAULT_WIRE)))
    }

    override fun onResume() {
        super.onResume()
        if (::languagePreference.isInitialized) {
            updateRequestSummary(VoiceLanguageMode.fromWire(preferenceManager.sharedPreferences?.getString("voice_language", VoiceLanguageMode.DEFAULT_WIRE)))
        }
    }

    private fun updateRequestSummary(mode: VoiceLanguageMode) {
        val spec = VoiceRecognitionSpec.forMode(mode)
        requestSummaryPreference.summary = getString(
            R.string.voice_request_summary_format,
            spec.primaryLanguage,
            spec.preferredLanguages.joinToString(" → "),
        )
    }
}
