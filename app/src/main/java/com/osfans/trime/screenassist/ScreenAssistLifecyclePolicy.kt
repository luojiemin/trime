/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.screenassist

/** Pure policy for screen-assistant exit, dormant state and keyboard toolbar quick-enable menu. */
object ScreenAssistLifecyclePolicy {
    enum class QuickAction {
        OPEN_ACCESSIBILITY_SETTINGS,
        ENABLE,
        EXIT,
    }

    data class QuickMenuState(
        val label: String,
        val action: QuickAction,
        val enabledAfterAction: Boolean,
        val explanation: String,
    )

    const val EXIT_NOTE = "退出只关闭悬浮球与面板并停止后台工作，不会撤销系统无障碍权限；重新开启开关即可恢复，无需再次授权。"

    fun quickMenuState(screenAssistEnabled: Boolean, accessibilityGranted: Boolean): QuickMenuState = when {
        !accessibilityGranted -> QuickMenuState(
            label = "屏幕助手：启用(需授权)",
            action = QuickAction.OPEN_ACCESSIBILITY_SETTINGS,
            enabledAfterAction = false,
            explanation = "无障碍尚未授权，需先跳转系统无障碍设置开启 Trime 屏幕助手服务",
        )

        screenAssistEnabled -> QuickMenuState(
            label = "屏幕助手：退出",
            action = QuickAction.EXIT,
            enabledAfterAction = false,
            explanation = EXIT_NOTE,
        )

        else -> QuickMenuState(
            label = "屏幕助手：启用",
            action = QuickAction.ENABLE,
            enabledAfterAction = true,
            explanation = "无障碍已授权，一键启用悬浮球，无需进入主设置",
        )
    }

    fun componentMatches(entry: String, expectedPackage: String, expectedFullClass: String): Boolean {
        val parts = entry.trim().split('/', limit = 2)
        if (parts.size != 2 || parts[0].trim() != expectedPackage) return false
        val rawClass = parts[1].trim()
        val expanded = when {
            rawClass.startsWith(".") -> expectedPackage + rawClass
            else -> rawClass
        }
        return expanded == expectedFullClass
    }

    fun isAccessibilityGrantedBySettings(
        enabledServicesRaw: String?,
        accessibilityEnabledRaw: String?,
        expectedPackage: String,
        expectedFullClass: String,
    ): Boolean {
        if (accessibilityEnabledRaw?.trim() != "1") return false
        if (enabledServicesRaw.isNullOrBlank() || enabledServicesRaw.trim() == "null") return false
        return enabledServicesRaw.split(':').any { componentMatches(it, expectedPackage, expectedFullClass) }
    }

    /** When false the service must do zero node reads, zero screenshots and zero AI network calls. */
    fun allowsCaptureReadOrNetwork(enabledPref: Boolean, accessibilityGranted: Boolean): Boolean = enabledPref && accessibilityGranted

    fun exitRestoresIdleFlags(currentFlags: Int): Boolean = ScreenAssistWindowPolicy.idleFlags(currentFlags).let { flags ->
        (flags and ScreenAssistWindowPolicy.FLAG_NOT_FOCUSABLE) != 0 &&
            (flags and ScreenAssistWindowPolicy.FLAG_ALT_FOCUSABLE_IM) == 0
    }
}
