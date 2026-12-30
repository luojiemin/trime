/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.data.voice

import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import java.io.File

class VoiceSessionLogicTest :
    BehaviorSpec({
        given("P3 voice recognition session state machine") {
            then("initial state is idle and not recording; start begins a session") {
                val init = VoiceSessionLogic.initial()
                init.stage shouldBe VoiceStage.IDLE
                init.sessionActive shouldBe false
                init.micActive shouldBe false

                val started = VoiceSessionLogic.onStartRequested(init)
                started.sessionActive shouldBe true
                started.micActive shouldBe true
            }

            then("partial results only update preview and never produce commit effect") {
                val s = VoiceSessionLogic.onStartRequested(VoiceSessionLogic.initial())
                val p = VoiceSessionLogic.onPartial(s, "你好")
                p.previewText shouldBe "你好"
                p.sessionActive shouldBe true
            }

            then("stop then final commits once and duplicate late results never commit again") {
                val s = VoiceSessionLogic.onStopRequested(VoiceSessionLogic.onStartRequested(VoiceSessionLogic.initial()))
                s.micActive shouldBe false
                s.sessionActive shouldBe true

                val r1 = VoiceSessionLogic.onResults(s, "你好世界")
                r1.commitEffect shouldBe "你好世界"
                r1.state.stage shouldBe VoiceStage.SUCCEEDED
                r1.state.sessionActive shouldBe false

                val r2 = VoiceSessionLogic.onResults(r1.state, "你好世界")
                r2.commitEffect shouldBe null
            }

            then("cancel clears session and ignores late partial/final results") {
                val s = VoiceSessionLogic.onCancelRequested(VoiceSessionLogic.onStartRequested(VoiceSessionLogic.initial()))
                s.stage shouldBe VoiceStage.CANCELLED
                s.sessionActive shouldBe false
                VoiceSessionLogic.onResults(s, "迟到结果").commitEffect shouldBe null
                VoiceSessionLogic.onPartial(s, "迟到预览") shouldBe s
            }

            then("empty final text commits nothing and shows error") {
                val s = VoiceSessionLogic.onStartRequested(VoiceSessionLogic.initial())
                val t = VoiceSessionLogic.onResults(s, "   ")
                t.commitEffect shouldBe null
                t.state.error shouldBe true
                t.state.stage shouldBe VoiceStage.ERROR
            }

            then("permission denial shows visible error and grant with autoStart starts immediately") {
                val denied = VoiceSessionLogic.onPermissionResult(VoiceSessionLogic.initial(), false)
                denied.error shouldBe true
                denied.statusText.contains("RECORD_AUDIO") shouldBe true
                denied.sessionActive shouldBe false

                val manual = VoiceSessionLogic.onPermissionResult(VoiceSessionLogic.initial(), true)
                manual.error shouldBe false
                manual.sessionActive shouldBe false
                manual.micActive shouldBe false

                val auto = VoiceSessionLogic.onPermissionResult(VoiceSessionLogic.initial(), true, autoStart = true)
                auto.error shouldBe false
                auto.sessionActive shouldBe true
                auto.micActive shouldBe true

                val requesting = VoiceSessionLogic.onPermissionRequested(VoiceSessionLogic.initial())
                requesting.statusText.contains("RECORD_AUDIO") shouldBe true
                requesting.error shouldBe false

                VoiceSessionLogic.errorReason(9).contains("权限") shouldBe true
                val e = VoiceSessionLogic.onError(VoiceSessionLogic.onStartRequested(VoiceSessionLogic.initial()), 2)
                e.error shouldBe true
                e.sessionActive shouldBe false
                val unavailable = VoiceSessionLogic.onServiceUnavailable(VoiceSessionLogic.initial(), "no service")
                unavailable.error shouldBe true
                unavailable.statusText.contains("no service") shouldBe true
            }

            then("late ERROR_CLIENT after cancel or session end does not override cancelled state") {
                val cancelled = VoiceSessionLogic.onCancelRequested(VoiceSessionLogic.onStartRequested(VoiceSessionLogic.initial()))
                val afterCancelError = VoiceSessionLogic.onError(cancelled, 5)
                afterCancelError shouldBe cancelled
                afterCancelError.stage shouldBe VoiceStage.CANCELLED
                afterCancelError.error shouldBe false

                val ended = VoiceSessionLogic.onInputSessionEnded(VoiceSessionLogic.onStartRequested(VoiceSessionLogic.initial()))
                VoiceSessionLogic.onError(ended, 5) shouldBe ended
            }

            then("ending the input session stops recording and produces no commit") {
                val active = VoiceSessionLogic.onStartRequested(VoiceSessionLogic.initial())
                val ended = VoiceSessionLogic.onInputSessionEnded(active)
                ended.sessionActive shouldBe false
                ended.micActive shouldBe false
                ended.stage shouldBe VoiceStage.CANCELLED
                ended.error shouldBe false
                VoiceSessionLogic.onResults(ended, "迟到结果").commitEffect shouldBe null
            }
        }

        given("voice recognition language configuration") {
            then("default language mode is Chinese + English with zh-CN primary and en-US preferred") {
                VoiceLanguageMode.DEFAULT_WIRE shouldBe "zh_en"
                VoiceLanguageMode.fromWire(null) shouldBe VoiceLanguageMode.ZH_EN
                VoiceLanguageMode.fromWire("") shouldBe VoiceLanguageMode.ZH_EN
                VoiceLanguageMode.fromWire("unknown") shouldBe VoiceLanguageMode.ZH_EN

                val spec = VoiceRecognitionSpec.forMode(VoiceLanguageMode.fromWire(VoiceLanguageMode.DEFAULT_WIRE))
                spec.primaryLanguage shouldBe "zh-CN"
                spec.preferredLanguages shouldContainExactly listOf("zh-CN", "en-US")
            }

            then("Chinese-only and English-only modes send their single language") {
                val zh = VoiceRecognitionSpec.forMode(VoiceLanguageMode.ZH)
                zh.primaryLanguage shouldBe "zh-CN"
                zh.preferredLanguages shouldContainExactly listOf("zh-CN")
                val en = VoiceRecognitionSpec.forMode(VoiceLanguageMode.EN)
                en.primaryLanguage shouldBe "en-US"
                en.preferredLanguages shouldContainExactly listOf("en-US")
            }

            then("all enum wire names round-trip and are offered in settings") {
                VoiceLanguageMode.entries.forEach { mode ->
                    VoiceLanguageMode.fromWire(mode.wire) shouldBe mode
                }
                val settings = File("src/main/java/com/osfans/trime/ui/main/settings/VoiceSettingsFragment.kt").readText()
                settings.contains("VoiceLanguageMode.entries.map { it.wire }") shouldBe true
                val prefs = File("src/main/java/com/osfans/trime/data/prefs/AppPrefs.kt").readText()
                prefs.contains("const val DEFAULT_LANGUAGE = \"zh_en\"") shouldBe true
            }
        }

        given("voice window wiring") {
            then("entering voice via space long-press starts recognition immediately; toolbar voice removed") {
                val src = File("src/main/java/com/osfans/trime/ime/mode/VoiceWindow.kt").readText().replace("\r\n", "\n")
                val attachBody = src.substringAfter("override fun onAttached() {\n").substringBefore("\n    }")
                attachBody.contains("requestOrStartRecognition()") shouldBe true
                attachBody.contains("suppressAutoStartOnce") shouldBe true

                val initial = VoiceSessionLogic.initial()
                initial.stage shouldBe VoiceStage.IDLE
                initial.sessionActive shouldBe false
                initial.micActive shouldBe false

                val yaml = File("src/main/assets/shared/trime.yaml").readText().replace("\r\n", "\n")
                val def = yaml.substringAfter("\n  default:\n    name: 預設40鍵").substringBefore("\n  mini:")
                def.contains("click: space, long_click: Space_hold_voice, width: 24") shouldBe true
                def.contains("label_symbol: ic@microphone") shouldBe true
                val ctrl = File("src/main/java/com/osfans/trime/ime/voice/SpaceHoldVoiceController.kt").readText()
                ctrl.contains("VoiceWindow") shouldBe false
                ctrl.contains("KeyboardMode.VOICE") shouldBe false
                ctrl.contains("attachWindow") shouldBe false
                val tb = yaml.substringAfter("\ntool_bar:\n").substringBefore("\npreset_keyboards:\n")
                tb.contains("Ime_mode_voice") shouldBe false
            }

            then("recognizer intent requests free form, partial results, zh-CN and EXTRA_LANGUAGE_PREFERENCES") {
                val src = File("src/main/java/com/osfans/trime/ime/mode/VoiceWindow.kt").readText().replace("\r\n", "\n")
                src.contains("EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM") shouldBe true
                src.contains("EXTRA_LANGUAGE_PREFERENCES") shouldBe true
                src.contains("EXTRA_PARTIAL_RESULTS, true") shouldBe true
                src.contains("EXTRA_LANGUAGE, spec.primaryLanguage") shouldBe true
            }

            then("only user Start click permission flow resumes or shows denial after dialog rebind; cancel invalidates pending") {
                val src = File("src/main/java/com/osfans/trime/ime/mode/VoiceWindow.kt").readText().replace("\r\n", "\n")
                val callback = src.substringAfter("VoicePermissionActivity.pendingCallback = { granted ->").substringBefore("try {")
                callback.contains("PendingAfterPermission.SHOW_ERROR") shouldBe true
                callback.contains("PendingAfterPermission.RESUME_USER_START") shouldBe true
                val callbackBody = callback + src.substringAfter("private fun scheduleAfterPermissionDialog(").substringBefore("fun handleStartInputResume()")
                callbackBody.contains("scheduleAfterPermissionDialog(gen)") shouldBe true
                src.substringAfter("private fun scheduleAfterPermissionDialog(").contains("outcome == PendingAfterPermission.RESUME_USER_START && hasRecordPermission()") shouldBe true
                src.contains("fun handleStartInputResume(): Boolean") shouldBe true
                src.contains("fun onInputSessionEnded()") shouldBe true
                val inputView = File("src/main/java/com/osfans/trime/ime/core/InputView.kt").readText()
                inputView.contains("if (!voiceWindow.handleStartInputResume())") shouldBe true
                val cancelBody = src.substringAfter("private fun onCancelClicked() {\n").substringBefore("\n    }")
                cancelBody.contains("pendingAfterPermission = null") shouldBe true
                val detachBody = src.substringAfter("override fun onDetached()").substringBefore("override fun refreshColors()")
                detachBody.contains("pendingCallback = null") shouldBe false
                val onAttachedBody = src.substringAfter("override fun onAttached() {\n").substringBefore("\n    }")
                onAttachedBody.contains("pendingAfterPermission") shouldBe false

                // Hiding the input view while the permission dialog is on top must not cancel the pending result.
                val sessionEndBody = src.substringAfter("fun onInputSessionEnded() {\n").substringBefore("\n    }")
                sessionEndBody.contains("pendingAfterPermission") shouldBe false
                sessionEndBody.contains("permissionFlowGeneration") shouldBe false
                val schedBody = src.substringAfter("private fun scheduleAfterPermissionDialog(").substringBefore("fun handleStartInputResume()")
                schedBody.contains("service.isInputViewShown") shouldBe true
                schedBody.contains("attempt < 6") shouldBe true
            }

            then("leaving input session, detaching, and switching mode stop the recognizer") {
                val src = File("src/main/java/com/osfans/trime/ime/mode/VoiceWindow.kt").readText().replace("\r\n", "\n")
                src.contains("fun onInputSessionEnded()") shouldBe true
                val detachBody = src.substringAfter("override fun onDetached()").substringBefore("override fun refreshColors()")
                detachBody.contains("destroyRecognizer()") shouldBe true
                detachBody.contains("onCancelRequested") shouldBe true
                val service = File("src/main/java/com/osfans/trime/ime/core/TrimeInputMethodService.kt").readText()
                service.contains("onWindowHidden()") shouldBe true
                service.substringAfter("override fun onFinishInputView").substringBefore("fun finishCompositionForTextEdit").contains("onInputSessionEnded()") shouldBe true
            }

            then("space long-press routes to in-place hold voice and toolbar omits duplicate voice button") {
                val yaml = File("src/main/assets/shared/trime.yaml").readText().replace("\r\n", "\n")
                val def = yaml.substringAfter("\n  default:\n    name: 預設40鍵").substringBefore("\n  mini:")
                def.contains("long_click: Space_hold_voice") shouldBe true
                def.contains("long_click: Ime_mode_voice") shouldBe false
                val tb = yaml.substringAfter("\ntool_bar:\n").substringBefore("\npreset_keyboards:\n")
                tb.contains("Ime_mode_voice") shouldBe false
            }
        }
    })
