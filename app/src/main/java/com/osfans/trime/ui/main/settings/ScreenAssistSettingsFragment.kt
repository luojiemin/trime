/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ui.main.settings

import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.SwitchPreference
import com.osfans.trime.data.prefs.AppPrefs
import com.osfans.trime.screenassist.ScreenAssistAccessibilityService
import com.osfans.trime.ui.common.PaddingPreferenceFragment

class ScreenAssistSettingsFragment : PaddingPreferenceFragment() {
    private lateinit var enabledPref: SwitchPreference
    private lateinit var serviceStatusPref: Preference

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        val ctx = preferenceManager.context
        preferenceScreen = preferenceManager.createPreferenceScreen(ctx).apply {
            isIconSpaceReserved = false

            enabledPref = SwitchPreference(ctx).apply {
                key = AppPrefs.ScreenAssist.ENABLED
                isIconSpaceReserved = false
                title = "启用屏幕助手悬浮球"
                summary = "默认关闭。开启系统无障碍后显示可拖动的星芒图标悬浮球。"
                setDefaultValue(false)
                setOnPreferenceChangeListener { _, _ ->
                    view?.post { refreshServiceSummary() }
                    true
                }
            }
            addPreference(enabledPref)

            serviceStatusPref = Preference(ctx).apply {
                key = "screen_assist_service_status"
                isIconSpaceReserved = false
                isSelectable = false
                title = "无障碍服务连接状态"
            }
            addPreference(serviceStatusPref)

            Preference(ctx).apply {
                key = "screen_assist_open_a11y_settings"
                isIconSpaceReserved = false
                title = "打开系统无障碍设置（手动授权）"
                summary = "在系统无障碍列表中找到「Trime 屏幕助手（只读）」并手动开启。本服务不申请手势点击权限，只读理解。"
                setOnPreferenceClickListener {
                    runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    true
                }
            }.let(::addPreference)

            ListPreference(ctx).apply {
                key = AppPrefs.ScreenAssist.PROVIDER
                isIconSpaceReserved = false
                title = "屏幕问 AI 使用的模型提供方"
                entries = arrayOf("Kimi（k3.2-flash，有 Key 时可用）", "DeepSeek（deepseek-flash 视觉，需填 DeepSeek Key）", "Gemini（gemini-2.5-flash 视觉，需填 Gemini Key）")
                entryValues = arrayOf("kimi", "deepseek", "gemini")
                setDefaultValue("kimi")
                summaryProvider = ListPreference.SimpleSummaryProvider.getInstance()
            }.let(::addPreference)

            EditTextPreference(ctx).apply {
                key = AppPrefs.ScreenAssist.DEFAULT_PROMPT
                isIconSpaceReserved = false
                title = "默认提示词"
                summary = AppPrefs.defaultInstance().screenAssist.defaultPrompt.getValue()
                dialogTitle = "默认提示词"
                setOnPreferenceChangeListener { _, newVal ->
                    summary = newVal?.toString()?.takeIf { it.isNotBlank() } ?: "解释一下"
                    true
                }
            }.let(::addPreference)

            EditTextPreference(ctx).apply {
                key = AppPrefs.ScreenAssist.BLACKLIST_EXTRA
                isIconSpaceReserved = false
                title = "额外敏感应用黑名单（包名前缀，逗号分隔）"
                summary = "默认已拦截锁屏/系统UI、常见银行支付、密码管理器；输入额外包名前缀可追加拦截。"
                dialogTitle = "额外黑名单包名前缀"
                setOnPreferenceChangeListener { _, newVal ->
                    summary = newVal?.toString().takeIf { !it.isNullOrBlank() } ?: "（未追加自定义黑名单）"
                    true
                }
            }.let(::addPreference)

            Preference(ctx).apply {
                isIconSpaceReserved = false
                isSelectable = false
                title = "使用与安全说明"
                summary = "开启总开关与系统无障碍后，屏幕边缘出现星芒悬浮球（可拖动、键盘收起可点）。\n点悬浮球弹出本地预览，可选「问屏幕」（截图+脱敏摘要）或「问文字」（只发你输入的问题），点「发送」才请求模型，「取消」不上传，「复制」只写剪贴板。\n密码框、FLAG_SECURE、敏感包黑名单与隐私标志均在联网前拦截。"
            }.let(::addPreference)
        }
        refreshServiceSummary()
    }

    override fun onResume() {
        super.onResume()
        if (::serviceStatusPref.isInitialized) refreshServiceSummary()
    }

    private fun refreshServiceSummary() {
        val connected = ScreenAssistAccessibilityService.instance != null
        serviceStatusPref.summary = if (connected) {
            "已连接（悬浮球开关：" + (if (AppPrefs.defaultInstance().screenAssist.enabled.getValue()) "开" else "关") + "）"
        } else {
            "未连接（请点下方「打开系统无障碍设置」手动开启服务；开启后悬浮球才会显示）"
        }
    }
}
