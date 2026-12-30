/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.mode

import com.osfans.trime.data.obsidian.MarkdownTodoParser
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import java.io.File

class TodoWindowDialogTest :
    BehaviorSpec({
        given("add-todo dialog context theme compatibility (P0 crash regression)") {
            then("TodoWindow uses framework AlertDialog compatible with BoardWindow ContextThemeWrapper, not AppCompat AlertDialog") {
                val src = File("src/main/java/com/osfans/trime/ime/mode/TodoWindow.kt").readText()
                src.contains("import android.app.AlertDialog") shouldBe true
                src.contains("import androidx.appcompat.app.AlertDialog") shouldBe false
                src.contains("DialogInterface.BUTTON_POSITIVE") shouldBe true
            }

            then("existing ClipboardWindow IME dialog reference also uses framework AlertDialog") {
                val clipSrc = File("src/main/java/com/osfans/trime/ime/clipboard/ClipboardWindow.kt").readText()
                clipSrc.contains("import android.app.AlertDialog") shouldBe true
            }
        }

        given("normalizeTodoInput for add-todo dialog text") {
            then("blank or whitespace-only input normalizes to empty string") {
                MarkdownTodoParser.normalizeTodoInput("") shouldBe ""
                MarkdownTodoParser.normalizeTodoInput("   \n\t  ") shouldBe ""
            }

            then("normal text is trimmed and multiline text collapses to single line") {
                MarkdownTodoParser.normalizeTodoInput("  买鸡蛋  ") shouldBe "买鸡蛋"
                MarkdownTodoParser.normalizeTodoInput("第一行\r\n第二行\n第三行") shouldBe "第一行 第二行 第三行"
            }

            then("appending normalized text never writes blank todo lines") {
                val current = "- [ ] 已有任务\r\n"
                val normalized = MarkdownTodoParser.normalizeTodoInput("   ")
                val next = if (normalized.isEmpty()) current else MarkdownTodoParser.appendCheckboxItem(current, normalized)
                next shouldBe current
            }
        }
    })
