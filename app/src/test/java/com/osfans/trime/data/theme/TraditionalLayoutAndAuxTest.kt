/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.data.theme

import com.osfans.trime.data.theme.model.KeyActionToken
import com.osfans.trime.data.theme.model.TextKeyboard
import com.osfans.trime.data.theme.model.TextKeyboard.TextKey
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import java.io.File

private fun splitKeyboardRows(
    keys: List<TextKey>,
    allowedWidth: Int,
    keyboardWidth: Float,
    maxColumns: Int,
): List<List<TextKey>> {
    val rows = mutableListOf<MutableList<TextKey>>()
    var current = mutableListOf<TextKey>()
    var x = 0
    var column = 0
    for (key in keys) {
        val weight = if (key.width == 0f && key.click != null) keyboardWidth else key.width
        val widthPx = (weight * allowedWidth / 100f).toInt()
        if (column >= maxColumns || x + widthPx > allowedWidth) {
            rows.add(current)
            current = mutableListOf()
            x = 0
            column = 0
        }
        current.add(key)
        if (key.click != null) column++
        x += widthPx
    }
    if (current.isNotEmpty()) rows.add(current)
    return rows
}

private fun plainClick(key: TextKey): String? = (key.click as? KeyActionToken.Plain)?.token

class TraditionalLayoutAndAuxTest :
    BehaviorSpec({
        val theme = ThemeTestSupport.decodeBuiltinTheme("trime.yaml")

        given("rearranged default preset letter geometry aligned with standard mode") {
            val def = theme.presetKeyboards.getValue("default")
            val rows = splitKeyboardRows(def.keys, 1080, def.width, def.columns)
            val qwerty = theme.presetKeyboards.getValue("qwerty")
            val qwertyRows = splitKeyboardRows(qwerty.keys, 1080, qwerty.width, qwerty.columns)

            then("preset wraps into exact 5 rows at common portrait widths") {
                for (w in listOf(1080, 1200, 1215, 1260)) {
                    val r = splitKeyboardRows(def.keys, w, def.width, def.columns)
                    r.size shouldBe 5
                    r.map { it.size } shouldBe listOf(10, 10, 11, 9, 9)
                }
            }

            then("digit row and row 1 q..p stay ten full keys") {
                rows[0].map { plainClick(it) } shouldBe listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0")
                rows[1].map { plainClick(it) } shouldBe "qwertyuiop".map { it.toString() }
                rows[1].all { it.width == 0f } shouldBe true
            }

            then("letter row 2 is a..l nine keys with standard 5-unit indents on both sides") {
                rows[2].size shouldBe 11
                rows[2].first().click shouldBe null
                rows[2].first().width shouldBe 5f
                rows[2].last().click shouldBe null
                rows[2].last().width shouldBe 5f
                rows[2].subList(1, 10).map { plainClick(it) } shouldBe "asdfghjkl".map { it.toString() }
                rows[2].subList(1, 10).all { it.width == 0f } shouldBe true
                rows[2].first().width shouldBe qwertyRows[1].first().width
                rows[2].last().width shouldBe qwertyRows[1].last().width
            }

            then("letter row 3 is Shift(15) + z..m + BackSpace(15) without punctuation") {
                rows[3].map { plainClick(it) } shouldBe listOf("Shift_L", "z", "x", "c", "v", "b", "n", "m", "BackSpace")
                rows[3].first().width shouldBe 15f
                rows[3].last().width shouldBe 15f
                rows[3].first().width shouldBe qwerty.presetShiftWidth()
                rows[3].last().width shouldBe qwerty.presetBackspaceWidth()
            }

            then("bottom row has no duplicate Shift or BackSpace and keeps mode/symbol/space/enter functions") {
                rows[4].map { plainClick(it) } shouldBe listOf(
                    "Ctrl_key", "Mode_switch", "space", ";", ",", ".", "/", "'", "Return",
                )
                rows[4].mapNotNull { plainClick(it) }.contains("Shift_L") shouldBe false
                rows[4].mapNotNull { plainClick(it) }.contains("BackSpace") shouldBe false
            }
        }

        given("long-click actions and punctuation reachability on default") {
            val def = theme.presetKeyboards.getValue("default")
            val byClick = def.keys.filter { it.click != null }.associateBy { plainClick(it) }

            then("a select_all and x/c/v cut/copy/paste are kept") {
                byClick.getValue("a").longClick shouldBe KeyActionToken.Plain("select_all")
                byClick.getValue("x").longClick shouldBe KeyActionToken.Plain("cut")
                byClick.getValue("c").longClick shouldBe KeyActionToken.Plain("copy")
                byClick.getValue("v").longClick shouldBe KeyActionToken.Plain("paste")
            }

            then("Z/B/N long-press select word/sentence/paragraph and Shift long-press selection mode, no Insert") {
                byClick.getValue("z").longClick shouldBe KeyActionToken.Plain("Select_word")
                byClick.getValue("b").longClick shouldBe KeyActionToken.Plain("Select_sentence")
                byClick.getValue("n").longClick shouldBe KeyActionToken.Plain("Select_paragraph")
                def.keys.none { it.longClick == KeyActionToken.Plain("Insert") } shouldBe true
                val shift = def.keys.first { plainClick(it) == "Shift_L" }
                shift.click shouldBe KeyActionToken.Plain("Shift_L")
                shift.longClick shouldBe KeyActionToken.Plain("Select_mode_toggle")
            }

            then("all displaced punctuation and long-press symbols remain inputtable") {
                byClick.getValue(";").longClick shouldBe KeyActionToken.Plain(":")
                byClick.getValue(",").longClick shouldBe KeyActionToken.Plain("<")
                byClick.getValue(".").longClick shouldBe KeyActionToken.Plain(">")
                byClick.getValue("/").longClick shouldBe KeyActionToken.Plain("?")
                byClick.getValue("'").longClick shouldBe KeyActionToken.Plain("\"")
            }

            then("symbol/number switch, schema/mode switch, space and Return capabilities stay") {
                byClick.getValue("Ctrl_key").longClick shouldBe KeyActionToken.Plain("Tab_key")
                theme.presetKeys.getValue("Keyboard_symbols").select shouldBe "symbols"
                theme.presetKeys.getValue("Keyboard_number").select shouldBe "number"
                byClick.getValue("Mode_switch").longClick shouldBe KeyActionToken.Plain("Menu")
                byClick.getValue("space").width shouldBe 24f
                byClick.getValue("Return").longClick shouldBe KeyActionToken.Plain("Editor_send")
                byClick.getValue("Return").composing shouldBe KeyActionToken.Plain("Return1")
            }
        }

        given("other presets, modes, toolbars and zrm aux stay unchanged") {
            then("standard qwerty and other presets are not altered, toolbar actions unchanged") {
                theme.presetKeyboards.size shouldBe 19
                theme.presetKeyboards.getValue("qwerty").keys.size shouldBe 37
                theme.presetKeyboards.getValue("code").keys.size shouldBe 52
                theme.presetKeyboards.getValue("code").asciiMode shouldBe 1
                theme.presetKeyboards.getValue("symbols").keys.size shouldBe 47
                theme.presetKeyboards.getValue("number").keys.size shouldBe 25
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
            }

            then("zrm aux filter, commit processor and data are mounted") {
                val schemaText = File("src/main/assets/shared/double_pinyin.schema.yaml").readText()
                schemaText.contains("- lua_segmentor@*zrm_aux_segmentor") shouldBe false
                schemaText.contains("- lua_filter@*zrm_aux_filter") shouldBe true
                (schemaText.indexOf("- lua_filter@*zrm_aux_filter") < schemaText.indexOf("- lua_filter@*corrector")) shouldBe true
                (schemaText.indexOf("- lua_processor@*zrm_aux_commit") in 0 until schemaText.indexOf("- speller")) shouldBe true

                listOf("zrm_aux_parser.lua", "zrm_aux_filter.lua", "zrm_aux_commit.lua").forEach { name ->
                    val f = File("src/main/assets/shared/lua/$name")
                    f.isFile shouldBe true
                    f.readText().trimEnd().endsWith("return M") shouldBe true
                }

                val codes = File("src/main/assets/shared/lua/zrm_aux_codes.lua").readText()
                codes.contains("""["你"] = {"re"}""") shouldBe true
                codes.contains("""["林"] = {"mm"}""") shouldBe true
                codes.contains("""["好"] = {"nz"}""") shouldBe true
                File("src/main/assets/shared/zrm_aux_LICENSE.txt").isFile shouldBe true
            }
        }
    })

private fun TextKeyboard.presetShiftWidth(): Float = keys.first { plainClick(it) == "Shift_L" }.width

private fun TextKeyboard.presetBackspaceWidth(): Float = keys.first { plainClick(it) == "BackSpace" }.width
