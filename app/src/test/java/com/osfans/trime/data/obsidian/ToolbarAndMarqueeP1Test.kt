/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.data.obsidian

import com.osfans.trime.data.theme.ThemeTestSupport
import com.osfans.trime.ime.bar.ToolbarVisibility
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe

class ToolbarAndMarqueeP1Test :
    BehaviorSpec({
        val todos = listOf(
            TodoItem("d", "a.md", 0, "- [x] 已完成甲", "已完成甲", true),
            TodoItem("d", "a.md", 1, "- [ ] 待办甲", "待办甲", false),
            TodoItem("d", "a.md", 2, "- [ ] 待办乙", "待办乙", false),
        )

        given("marquee content options (P1)") {
            then("default shows status and open summary, completed hidden") {
                ObsidianRules.marqueeText("已同步", todos) shouldBe "已同步 · 待办：待办甲（未完成 2/3）"
            }

            then("showDone=true adds completed summary without mutating todos or files") {
                val before = todos.map { it.checked }
                val text = ObsidianRules.marqueeText("已同步", todos, showStatus = true, showOpen = true, showDone = true)
                text.contains("已完成：已完成甲（已完成 1 项）") shouldBe true
                text.contains("待办甲") shouldBe true
                todos.map { it.checked } shouldBe before
            }

            then("disabling todo content or all options never yields blank marquee and keeps status hint") {
                ObsidianRules.marqueeText("已读取 Vault", todos, showStatus = true, showOpen = false, showDone = false) shouldBe "已读取 Vault"
                ObsidianRules.marqueeText("已读取 Vault", todos, showStatus = false, showOpen = false, showDone = false) shouldBe "已读取 Vault"
                ObsidianRules.marqueeText("", todos, showStatus = false, showOpen = false, showDone = false) shouldBe "待办状态"
            }

            then("status off + open on shows only todo summary") {
                val text = ObsidianRules.marqueeText("已同步", todos, showStatus = false, showOpen = true, showDone = false)
                text shouldBe "待办：待办甲（未完成 2/3）"
            }
        }

        given("toolbar visibility options (P1)") {
            then("polish hidden and clipboard shown by default; other core buttons always stay") {
                val actions = listOf("Insert_time", "Kimi_ask", "Kimi_polish", "Toolbar_clipboard", "Ime_mode_todo", "Ime_mode_code", "Ime_mode_typing")
                ToolbarVisibility.visibleActions(actions, showPolish = false, showClipboard = true) shouldBe
                    listOf("Insert_time", "Kimi_ask", "Toolbar_clipboard", "Ime_mode_todo", "Ime_mode_code", "Ime_mode_typing")

                for (showUndo in listOf(false, true)) {
                    ToolbarVisibility.isButtonVisible("Toolbar_undo", false, true, showUndo) shouldBe showUndo
                    ToolbarVisibility.isButtonVisible("Toolbar_undo", false, true) shouldBe true
                }
                for (flagA in listOf(false, true)) {
                    for (flagB in listOf(false, true)) {
                        ToolbarVisibility.isButtonVisible("Kimi_ask", flagA, flagB) shouldBe true
                        ToolbarVisibility.isButtonVisible("Insert_time", flagA, flagB) shouldBe true
                        ToolbarVisibility.isButtonVisible("Ime_mode_todo", flagA, flagB) shouldBe true
                    }
                }
            }

            then("trime.yaml toolbar and AppPrefs defaults match specification") {
                val theme = ThemeTestSupport.decodeBuiltinTheme("trime.yaml")
                theme.toolBar.buttons.map { it.action } shouldBe listOf(
                    "Insert_time",
                    "Toolbar_undo",
                    "Kimi_ask",
                    "Kimi_polish",
                    "Toolbar_clipboard",
                    "Ime_mode_todo",
                    "Ime_mode_code",
                    "Ime_mode_typing",
                )
                val clipPreset = theme.presetKeys.getValue("Toolbar_clipboard")
                clipPreset.label shouldBe "剪贴板"
                clipPreset.command shouldBe "clipboard_window"
                clipPreset.option shouldBe "0"

                val prefsSrc = java.io.File("src/main/java/com/osfans/trime/data/prefs/AppPrefs.kt").readText()
                prefsSrc.contains("switch(R.string.toolbar_show_polish, SHOW_TOOLBAR_POLISH, false)") shouldBe true
                prefsSrc.contains("switch(R.string.toolbar_show_clipboard, SHOW_TOOLBAR_CLIPBOARD, true)") shouldBe true
                prefsSrc.contains("switch(R.string.toolbar_show_undo, SHOW_TOOLBAR_UNDO, true)") shouldBe true
            }
        }
    })
