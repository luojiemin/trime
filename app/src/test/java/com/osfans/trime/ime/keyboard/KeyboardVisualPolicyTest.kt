/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.keyboard

import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import java.io.File

class KeyboardVisualPolicyTest :
    BehaviorSpec({
        given("KeyboardVisualPolicy Gboard-style refinement and height levels") {
            then("defaults are standard height and clean style; compact < standard < comfortable") {
                KeyboardVisualPolicy.DEFAULT_HEIGHT shouldBe KeyboardVisualPolicy.HEIGHT_STANDARD
                KeyboardVisualPolicy.DEFAULT_STYLE shouldBe KeyboardVisualPolicy.STYLE_CLEAN
                (
                    KeyboardVisualPolicy.heightFactor(KeyboardVisualPolicy.HEIGHT_COMPACT) <
                        KeyboardVisualPolicy.heightFactor(KeyboardVisualPolicy.HEIGHT_STANDARD)
                    ) shouldBe true
                (
                    KeyboardVisualPolicy.heightFactor(KeyboardVisualPolicy.HEIGHT_STANDARD) <
                        KeyboardVisualPolicy.heightFactor(KeyboardVisualPolicy.HEIGHT_COMFORTABLE)
                    ) shouldBe true
            }

            then("clean style opens uniform gaps, rounded corners and tones down aux hints; classic restores originals") {
                KeyboardVisualPolicy.horizontalGapDp(clean = true, fallbackDp = 1) shouldBe 4
                KeyboardVisualPolicy.verticalGapDp(clean = true, fallbackDp = 1) shouldBe 5
                KeyboardVisualPolicy.horizontalGapDp(clean = false, fallbackDp = 1) shouldBe 1
                KeyboardVisualPolicy.roundCornerDp(clean = true, fallbackDp = 8f) shouldBe 8f
                KeyboardVisualPolicy.roundCornerDp(clean = false, fallbackDp = 3f) shouldBe 3f

                (KeyboardVisualPolicy.mainTextScale(true, false) > 1.0f) shouldBe true
                KeyboardVisualPolicy.mainTextScale(false, false) shouldBe 1.0f
                (KeyboardVisualPolicy.hintTextScale(true, false) < 1.0f) shouldBe true
                KeyboardVisualPolicy.hintTextScale(true, true) shouldBe 1.0f

                val c = (0xFF shl 24) or (0x334455)
                val toned = KeyboardVisualPolicy.auxHintColor(c, clean = true)
                (toned and 0x00FFFFFF) shouldBe (c and 0x00FFFFFF)
                (((toned ushr 24) and 0xFF) < 255) shouldBe true
                KeyboardVisualPolicy.auxHintColor(c, clean = false) shouldBe c
            }

            then("code keyboard excluded from clean style and height levels; prefs persist and recreate input view live") {
                KeyboardVisualPolicy.isClean(KeyboardVisualPolicy.STYLE_CLEAN, eligible = false) shouldBe false
                KeyboardVisualPolicy.isClean(KeyboardVisualPolicy.STYLE_CLEAN, eligible = true) shouldBe true
                KeyboardVisualPolicy.isClean(KeyboardVisualPolicy.STYLE_CLASSIC, eligible = true) shouldBe false

                val kw = File("src/main/java/com/osfans/trime/ime/keyboard/KeyboardWindow.kt").readText()
                kw.contains("cleanEligible = target != \"code\"") shouldBe true

                val svc = File("src/main/java/com/osfans/trime/ime/core/TrimeInputMethodService.kt").readText()
                val block = svc.substringAfter("private val recreateInputViewPrefs").substringBefore("private val themeScope")
                block.contains("prefs.keyboard.heightLevel") shouldBe true
                block.contains("prefs.keyboard.visualStyle") shouldBe true

                val frag = File("src/main/java/com/osfans/trime/ui/main/settings/KeyboardSettingsFragment.kt").readText()
                frag.contains("AppPrefs.Keyboard.HEIGHT_LEVEL") shouldBe true
                frag.contains("AppPrefs.Keyboard.VISUAL_STYLE") shouldBe true
            }
        }
    })
