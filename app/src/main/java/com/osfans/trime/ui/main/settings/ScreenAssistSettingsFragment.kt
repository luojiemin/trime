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
                title = "启用屏幕助手悬浮球（本地预览后才外发）"
                summary = "默认关闭。需先手动开启下方系统无障碍服务；悬浮球键盘收起也可点击。"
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
                summary = buildString {
                    append("1. 开启上方开关与系统无障碍后，屏幕右侧边缘出现「屏AI」悬浮球（键盘收起也在）。\n")
                    append("2. 点击悬浮球只采集一次当前窗口非密码节点摘要与一张压缩截图（内存压缩，最长边 1280px，不落外部相册），立即弹出本地预览面板。\n")
                    append("3. 只有点击「确认发送」才会上传给所选模型；「取消丢弃」立即删除内存截图不上传；「复制结果」只写剪贴板，绝不自动点击或回填其他应用。\n")
                    append("4. 密码输入框、密码节点（isPassword）、IME_FLAG_NO_PERSONALIZED_LEARNING、FLAG_SECURE/SECURE_WINDOW、敏感包黑名单、截屏限频均在联网前硬拦截。屏幕文字视为不可信资料防提示注入。")
                }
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
