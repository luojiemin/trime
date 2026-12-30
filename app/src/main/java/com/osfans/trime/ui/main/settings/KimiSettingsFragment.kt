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
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.SwitchPreference
import com.osfans.trime.R
import com.osfans.trime.data.prefs.AppPrefs
import com.osfans.trime.ime.ai.KimiConfig
import com.osfans.trime.ime.ai.KimiKeyStore
import com.osfans.trime.ime.ai.provider.AiProviderId
import com.osfans.trime.ime.ai.provider.ProviderKeyStore
import com.osfans.trime.ui.common.PaddingPreferenceFragment
import splitties.dimensions.dp

class KimiSettingsFragment : PaddingPreferenceFragment() {
    private val kimiKeyStore by lazy { KimiKeyStore(requireContext()) }
    private val deepseekKeyStore by lazy { ProviderKeyStore(requireContext(), AiProviderId.DEEPSEEK) }
    private val geminiKeyStore by lazy { ProviderKeyStore(requireContext(), AiProviderId.GEMINI) }

    private lateinit var keyPreference: Preference
    private lateinit var statusPreference: Preference
    private var deepseekKeyPref: Preference? = null
    private var geminiKeyPref: Preference? = null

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
                    showKeyDialog(
                        title = getString(R.string.kimi_api_key),
                        load = { kimiKeyStore.load() },
                        save = { kimiKeyStore.save(it) },
                        clear = { kimiKeyStore.clear() },
                    )
                    true
                }
            }
            addPreference(keyPreference)

            addPreference(
                EditTextPreference(ctx).apply {
                    key = AppPrefs.Kimi.BASE_URL
                    isIconSpaceReserved = false
                    setTitle(R.string.kimi_base_url)
                    setDialogTitle(R.string.kimi_base_url)
                    setDefaultValue(KimiConfig.DEFAULT_BASE_URL)
                    summaryProvider = EditTextPreference.SimpleSummaryProvider.getInstance()
                },
            )
            addPreference(
                EditTextPreference(ctx).apply {
                    key = AppPrefs.Kimi.MODEL
                    isIconSpaceReserved = false
                    setTitle(R.string.kimi_model)
                    setDialogTitle(R.string.kimi_model)
                    setDefaultValue(KimiConfig.DEFAULT_MODEL)
                    summaryProvider = EditTextPreference.SimpleSummaryProvider.getInstance()
                },
            )

            addPreference(
                ListPreference(ctx).apply {
                    key = AppPrefs.Kimi.CHAT_PROVIDER
                    isIconSpaceReserved = false
                    setTitle("默认 AI 提供方（问AI/润色）")
                    entries = arrayOf("Kimi", "DeepSeek", "Gemini")
                    entryValues = arrayOf("kimi", "deepseek", "gemini")
                    setDefaultValue("kimi")
                    summaryProvider = ListPreference.SimpleSummaryProvider.getInstance()
                },
            )

            deepseekKeyPref = Preference(ctx).apply {
                key = "deepseek_api_key_entry"
                isIconSpaceReserved = false
                title = "DeepSeek API Key"
                setOnPreferenceClickListener {
                    showKeyDialog(
                        title = "DeepSeek API Key",
                        load = { deepseekKeyStore.load() },
                        save = { deepseekKeyStore.save(it) },
                        clear = { deepseekKeyStore.clear() },
                    )
                    true
                }
            }.also { addPreference(it) }
            addPreference(
                EditTextPreference(ctx).apply {
                    key = AppPrefs.Kimi.DEEPSEEK_BASE_URL
                    isIconSpaceReserved = false
                    title = "DeepSeek Base URL"
                    setDialogTitle("DeepSeek Base URL")
                    setDefaultValue(prefs.deepseekBaseUrl.getValue())
                    summaryProvider = EditTextPreference.SimpleSummaryProvider.getInstance()
                },
            )
            addPreference(
                EditTextPreference(ctx).apply {
                    key = AppPrefs.Kimi.DEEPSEEK_MODEL
                    isIconSpaceReserved = false
                    title = "DeepSeek 模型（视觉/文本）"
                    setDialogTitle("DeepSeek 模型")
                    setDefaultValue(prefs.deepseekModel.getValue())
                    summaryProvider = EditTextPreference.SimpleSummaryProvider.getInstance()
                },
            )

            geminiKeyPref = Preference(ctx).apply {
                key = "gemini_api_key_entry"
                isIconSpaceReserved = false
                title = "Gemini API Key"
                setOnPreferenceClickListener {
                    showKeyDialog(
                        title = "Gemini API Key",
                        load = { geminiKeyStore.load() },
                        save = { geminiKeyStore.save(it) },
                        clear = { geminiKeyStore.clear() },
                    )
                    true
                }
            }.also { addPreference(it) }
            addPreference(
                EditTextPreference(ctx).apply {
                    key = AppPrefs.Kimi.GEMINI_BASE_URL
                    isIconSpaceReserved = false
                    title = "Gemini Base URL"
                    setDialogTitle("Gemini Base URL")
                    setDefaultValue(prefs.geminiBaseUrl.getValue())
                    summaryProvider = EditTextPreference.SimpleSummaryProvider.getInstance()
                },
            )
            addPreference(
                EditTextPreference(ctx).apply {
                    key = AppPrefs.Kimi.GEMINI_MODEL
                    isIconSpaceReserved = false
                    title = "Gemini 模型"
                    setDialogTitle("Gemini 模型")
                    setDefaultValue(prefs.geminiModel.getValue())
                    summaryProvider = EditTextPreference.SimpleSummaryProvider.getInstance()
                },
            )

            addPreference(
                SwitchPreference(ctx).apply {
                    key = AppPrefs.Kimi.WENYAN_AI_ENABLED
                    isIconSpaceReserved = false
                    title = "文言诗句 AI 语义候选（开启后联网）"
                    summary = "在文言诗句方案中显示可点选上屏的 AI 候选；本地 144 条典籍始终离线可用。默认关闭以节省额度。"
                    setDefaultValue(false)
                },
            )
            addPreference(
                ListPreference(ctx).apply {
                    key = AppPrefs.Kimi.WENYAN_AI_PROVIDER
                    isIconSpaceReserved = false
                    title = "文言诗句 AI 提供方"
                    entries = arrayOf("Kimi", "DeepSeek", "Gemini")
                    entryValues = arrayOf("kimi", "deepseek", "gemini")
                    setDefaultValue("kimi")
                    summaryProvider = ListPreference.SimpleSummaryProvider.getInstance()
                },
            )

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
        val masked = KimiConfig.maskApiKey(kimiKeyStore.load())
        keyPreference.summary = getString(R.string.kimi_key_status_format, masked)
        deepseekKeyPref?.summary = "密钥：${KimiConfig.maskApiKey(deepseekKeyStore.load())}"
        geminiKeyPref?.summary = "密钥：${KimiConfig.maskApiKey(geminiKeyStore.load())}"
        val prefs = AppPrefs.defaultInstance().kimi
        val baseUrl = prefs.baseUrl.getValue().ifBlank { KimiConfig.DEFAULT_BASE_URL }
        val model = prefs.model.getValue().ifBlank { KimiConfig.DEFAULT_MODEL }
        statusPreference.summary = getString(
            R.string.kimi_endpoint_status_format,
            KimiConfig.resolveEndpoint(baseUrl),
            model,
        ) + " · DeepSeek=${AiProviderId.DEEPSEEK.displayName} / Gemini=${AiProviderId.GEMINI.displayName} 独立密钥"
    }

    private fun showKeyDialog(
        title: String,
        load: () -> String?,
        save: (String) -> Boolean,
        clear: () -> Unit,
    ) {
        val ctx = requireContext()
        val edit = EditText(ctx).apply {
            isSingleLine = true
            typeface = android.graphics.Typeface.DEFAULT
            transformationMethod = android.text.method.PasswordTransformationMethod.getInstance()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            hint = "输入新密钥（留空保存即清除）"
        }
        val container = FrameLayout(ctx).apply {
            val paddingH = ctx.dp(24)
            setPadding(paddingH, ctx.dp(8), paddingH, 0)
            addView(edit)
        }

        val dialog = AlertDialog.Builder(ctx)
            .setTitle(title)
            .setMessage("密钥使用 Android Keystore 加密保存，界面只显示尾号脱敏，不写入日志。")
            .setView(container)
            .setPositiveButton(R.string.ok, null)
            .setNeutralButton(R.string.kimi_clear_key, null)
            .setNegativeButton(R.string.cancel, null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val saved = save(edit.text?.toString().orEmpty())
                if (saved) {
                    refreshSummaries()
                    dialog.dismiss()
                } else {
                    edit.error = getString(R.string.kimi_save_failed)
                }
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                clear()
                refreshSummaries()
                dialog.dismiss()
            }
        }
        dialog.show()
    }
}
