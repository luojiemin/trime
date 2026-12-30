/*
 * SPDX-FileCopyrightText: 2015 - 2025 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ui.main.settings

import androidx.lifecycle.lifecycleScope
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceScreen
import com.osfans.trime.data.prefs.AppPrefs
import com.osfans.trime.data.prefs.PreferenceDelegateFragment
import com.osfans.trime.ime.keyboard.KeyboardVisualPolicy
import kotlinx.coroutines.launch

class KeyboardSettingsFragment : PreferenceDelegateFragment(AppPrefs.defaultInstance().keyboard) {

    override fun onPreferenceUiCreated(screen: PreferenceScreen) {
        screen.findPreference<Preference>("custom_sound_effect_name")?.apply {
            setOnPreferenceClickListener {
                lifecycleScope.launch {
                    SoundEffectPickerDialog.build(lifecycleScope, requireContext())
                        .show()
                }
                true
            }
        }

        fun listPref(key: String, title: String, labels: Array<String>, values: Array<String>, default: String): ListPreference = ListPreference(requireContext()).apply {
            this.key = key
            isIconSpaceReserved = false
            this.title = title
            entries = labels
            entryValues = values
            setDefaultValue(default)
            summaryProvider = ListPreference.SimpleSummaryProvider.getInstance()
        }

        listOf(
            listPref(
                AppPrefs.Keyboard.HEIGHT_LEVEL,
                "键盘高度档位",
                arrayOf("紧凑", "标准（默认）", "舒适"),
                arrayOf(KeyboardVisualPolicy.HEIGHT_COMPACT, KeyboardVisualPolicy.HEIGHT_STANDARD, KeyboardVisualPolicy.HEIGHT_COMFORTABLE),
                KeyboardVisualPolicy.DEFAULT_HEIGHT,
            ),
            listPref(
                AppPrefs.Keyboard.VISUAL_STYLE,
                "键盘样式",
                arrayOf("经典", "简洁（Gboard风格，默认）"),
                arrayOf(KeyboardVisualPolicy.STYLE_CLASSIC, KeyboardVisualPolicy.STYLE_CLEAN),
                KeyboardVisualPolicy.DEFAULT_STYLE,
            ),
            listPref(
                AppPrefs.Keyboard.FLOATING_MODE,
                "浮动键盘模式",
                arrayOf("自动（全屏/游戏及横屏屏助编辑）", "始终浮动键盘", "仅底部键盘"),
                arrayOf("auto", "float", "bottom"),
                "auto",
            ),
        ).forEach { lp ->
            screen.findPreference<Preference>(lp.key)?.let { screen.removePreference(it) }
            screen.addPreference(lp)
        }
    }
}
