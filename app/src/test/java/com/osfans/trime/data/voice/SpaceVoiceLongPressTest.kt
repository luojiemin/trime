/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.data.voice

import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import java.io.File

class SpaceVoiceLongPressTest :
    BehaviorSpec({
        given("everyday QWERTY preset keyboards selected by smartMatchKeyboard") {
            then("default, qwerty0, qwerty_ and qwerty all bind space long-press to Ime_mode_voice without moving widths") {
                val yaml = File("src/main/assets/shared/trime.yaml").readText().replace("\r\n", "\n")
                val lines = yaml.substringAfter("\npreset_keyboards:\n").lines()
                fun blockOf(id: String): String {
                    val start = lines.indexOfFirst { it.trimEnd() == "  $id:" && !it.startsWith("    ") }
                    (start >= 0) shouldBe true
                    val end = ((start + 1) until lines.size).firstOrNull { lines[it].startsWith("  ") && !lines[it].startsWith("    ") && lines[it].contains(":") }
                        ?: lines.size
                    return lines.subList(start, end).joinToString("\n")
                }
                val widths = mapOf("default" to 24, "qwerty0" to 30, "qwerty_" to 40, "qwerty" to 30)
                for ((id, w) in widths) {
                    val block = blockOf(id)
                    block.contains("click: space, long_click: Space_hold_voice, width: $w") shouldBe true
                    block.contains("label_symbol: ic@microphone") shouldBe true
                    // Bottom marquee bar covers bottom ~70px of space row; keep schema label above it with mic icon above label.
                    block.contains("hint: \"\"") shouldBe true
                    block.contains("key_text_offset_y: 0") shouldBe true
                    block.contains("symbol_text_size: 10") shouldBe true
                }
                blockOf("code").contains("Ime_mode_voice") shouldBe false
            }
        }
    })
