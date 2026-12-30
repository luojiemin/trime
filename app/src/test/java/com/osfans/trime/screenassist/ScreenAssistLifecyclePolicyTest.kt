/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.screenassist

import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain

class ScreenAssistLifecyclePolicyTest :
    BehaviorSpec({
        given("快捷菜单状态项与无障碍授权分支") {
            then("无障碍未授权时动作是跳转系统设置而非直接改开关") {
                val s = ScreenAssistLifecyclePolicy.quickMenuState(screenAssistEnabled = true, accessibilityGranted = false)
                s.action shouldBe ScreenAssistLifecyclePolicy.QuickAction.OPEN_ACCESSIBILITY_SETTINGS
                s.enabledAfterAction shouldBe false
                s.label shouldContain "授权"
            }

            then("已授权且已开启时菜单项显示退出并执行退出") {
                val s = ScreenAssistLifecyclePolicy.quickMenuState(screenAssistEnabled = true, accessibilityGranted = true)
                s.action shouldBe ScreenAssistLifecyclePolicy.QuickAction.EXIT
                s.label shouldContain "退出"
                s.explanation shouldContain "无障碍权限"
            }

            then("已授权但未开启时菜单项显示启用并一键启用悬浮球") {
                val s = ScreenAssistLifecyclePolicy.quickMenuState(screenAssistEnabled = false, accessibilityGranted = true)
                s.action shouldBe ScreenAssistLifecyclePolicy.QuickAction.ENABLE
                s.label shouldContain "启用"
                s.enabledAfterAction shouldBe true
            }
        }

        given("无障碍开关设置的精确匹配") {
            val pkg = "com.osfans.trime.debug"
            val cls = "com.osfans.trime.screenassist.ScreenAssistAccessibilityService"

            then("完整类名扁平化形式匹配且要求 accessibility_enabled=1") {
                val raw = "com.other/.Svc:$pkg/$cls"
                ScreenAssistLifecyclePolicy.isAccessibilityGrantedBySettings(raw, "1", pkg, cls) shouldBe true
                ScreenAssistLifecyclePolicy.isAccessibilityGrantedBySettings(raw, "0", pkg, cls) shouldBe false
            }

            then("短类名后缀形式匹配、null 值或别的服务不误判") {
                val shortRaw = "com.osfans.trime/.screenassist.ScreenAssistAccessibilityService"
                ScreenAssistLifecyclePolicy.isAccessibilityGrantedBySettings(
                    shortRaw,
                    "1",
                    "com.osfans.trime",
                    "com.osfans.trime.screenassist.ScreenAssistAccessibilityService",
                ) shouldBe true
                ScreenAssistLifecyclePolicy.isAccessibilityGrantedBySettings(null, "1", pkg, cls) shouldBe false
                ScreenAssistLifecyclePolicy.isAccessibilityGrantedBySettings("null", "1", pkg, cls) shouldBe false
                ScreenAssistLifecyclePolicy.isAccessibilityGrantedBySettings("com.other/com.other.OtherService", "1", pkg, cls) shouldBe false
            }
        }

        given("退出后休眠与窗口 flags 恢复") {
            then("开关关闭即禁止读取截屏网络，无障碍撤销也禁止") {
                ScreenAssistLifecyclePolicy.allowsCaptureReadOrNetwork(enabledPref = false, accessibilityGranted = true) shouldBe false
                ScreenAssistLifecyclePolicy.allowsCaptureReadOrNetwork(enabledPref = true, accessibilityGranted = false) shouldBe false
                ScreenAssistLifecyclePolicy.allowsCaptureReadOrNetwork(enabledPref = true, accessibilityGranted = true) shouldBe true
            }

            then("退出恢复 idleFlags 包含 NOT_FOCUSABLE 且不含 ALT_FOCUSABLE_IM") {
                val editing = ScreenAssistWindowPolicy.editingFlags(0) or ScreenAssistWindowPolicy.FLAG_ALT_FOCUSABLE_IM
                ScreenAssistLifecyclePolicy.exitRestoresIdleFlags(editing) shouldBe true
                ScreenAssistLifecyclePolicy.exitRestoresIdleFlags(0) shouldBe true
            }
        }
    })
