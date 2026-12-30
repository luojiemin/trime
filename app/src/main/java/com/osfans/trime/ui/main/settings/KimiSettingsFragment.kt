/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ui.main.settings

import android.os.Bundle
import android.text.InputType
import android.widget.EditText
import android.widget.FrameLayout
import androidx.appcompat.app.AlertDialog
import androidx.preference.EditTextPreference
import androidx.preference.Preference
import com.osfans.trime.R
import com.osfans.trime.data.prefs.AppPrefs
import com.osfans.trime.ime.ai.KimiConfig
import com.osfans.trime.ime.ai.KimiKeyStore
import com.osfans.trime.ui.common.PaddingPreferenceFragment
import splitties.dimensions.dp

class KimiSettingsFragment : PaddingPreferenceFragment() {
    private val keyStore by lazy { KimiKeyStore(requireContext()) }

    private lateinit var keyPreference: Preference
    private lateinit var statusPreference: Preference

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        val ctx = preferenceManager.context
        val prefs = AppPrefs.defaultInstance().kimi
        preferenceScreen = preferenceManager.createPreferenceScreen(ctx).apply {
            isIconSpaceReserved = false

            keyPreference = Preference(ctx).apply {
                key = "kimi_api_key_entry"
                isIconSpaceReserved = false
                setTitle(R.string.kimi_api_key)
                setOnPreferenceClickListener {
                    showKeyDialog()
                    true
                }
            }
            addPreference(keyPreference)

            val baseUrlPref = EditTextPreference(ctx).apply {
                key = AppPrefs.Kimi.BASE_URL
                isIconSpaceReserved = false
                setTitle(R.string.kimi_base_url)
                setDialogTitle(R.string.kimi_base_url)
                setDefaultValue(KimiConfig.DEFAULT_BASE_URL)
                summaryProvider = EditTextPreference.SimpleSummaryProvider.getInstance()
            }
            addPreference(baseUrlPref)

            val modelPref = EditTextPreference(ctx).apply {
                key = AppPrefs.Kimi.MODEL
                isIconSpaceReserved = false
                setTitle(R.string.kimi_model)
                setDialogTitle(R.string.kimi_model)
                setDefaultValue(KimiConfig.DEFAULT_MODEL)
                summaryProvider = EditTextPreference.SimpleSummaryProvider.getInstance()
            }
            addPreference(modelPref)

            statusPreference = Preference(ctx).apply {
                key = "kimi_config_status"
                isIconSpaceReserved = false
                isSelectable = false
                setTitle(R.string.kimi_config_status)
            }
            addPreference(statusPreference)
        }
        refreshSummaries()
    }

    override fun onResume() {
        super.onResume()
        if (::keyPreference.isInitialized) refreshSummaries()
    }

    private fun refreshSummaries() {
        val masked = KimiConfig.maskApiKey(keyStore.load())
        keyPreference.summary = getString(R.string.kimi_key_status_format, masked)
        val prefs = AppPrefs.defaultInstance().kimi
        val baseUrl = prefs.baseUrl.getValue().ifBlank { KimiConfig.DEFAULT_BASE_URL }
        val model = prefs.model.getValue().ifBlank { KimiConfig.DEFAULT_MODEL }
        statusPreference.summary = getString(
            R.string.kimi_endpoint_status_format,
            KimiConfig.resolveEndpoint(baseUrl),
            model,
        )
    }

    private fun showKeyDialog() {
        val ctx = requireContext()
        val edit = EditText(ctx).apply {
            isSingleLine = true
            typeface = android.graphics.Typeface.DEFAULT
            transformationMethod = android.text.method.PasswordTransformationMethod.getInstance()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            hint = getString(R.string.kimi_api_key_dialog_hint)
        }
        val container = FrameLayout(ctx).apply {
            val paddingH = ctx.dp(24)
            setPadding(paddingH, ctx.dp(8), paddingH, 0)
            addView(edit)
        }

        val dialog = AlertDialog.Builder(ctx)
            .setTitle(R.string.kimi_api_key)
            .setMessage(R.string.kimi_api_key_dialog_message)
            .setView(container)
            .setPositiveButton(R.string.ok, null)
            .setNeutralButton(R.string.kimi_clear_key, null)
            .setNegativeButton(R.string.cancel, null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val saved = keyStore.save(edit.text?.toString().orEmpty())
                if (saved) {
                    refreshSummaries()
                    dialog.dismiss()
                } else {
                    edit.error = getString(R.string.kimi_save_failed)
                }
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                keyStore.clear()
                refreshSummaries()
                dialog.dismiss()
            }
        }
        dialog.show()
    }
}
