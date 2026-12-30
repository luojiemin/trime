/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.audit

import com.osfans.trime.data.voice.AsrModelCatalog
import com.osfans.trime.data.voice.AsrModelFileSpec
import com.osfans.trime.data.voice.AsrModelStatus
import com.osfans.trime.data.voice.HoldAction
import com.osfans.trime.data.voice.HoldPhase
import com.osfans.trime.data.voice.LocalModelKind
import com.osfans.trime.data.voice.SpaceHoldState
import com.osfans.trime.data.voice.SpaceHoldVoiceLogic
import com.osfans.trime.data.voice.VoiceDefaultModelPolicy
import com.osfans.trime.data.voice.VoiceSessionLogic
import com.osfans.trime.data.voice.VoiceStage
import com.osfans.trime.data.voice.VoiceTextCleanup
import com.osfans.trime.ime.ai.provider.AiCallResult
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import kotlin.random.Random

/**
 * Area 4 adversarial suite: Hold/release races, early final arrival, slide cancel,
 * permission revoke, engine/model corruption, AI cleanup timeout/blank/meaning-destruction,
 * and late-result wrong-field protection.
 */
class VoiceAdversarialTest :
    BehaviorSpec({
        given("VoiceTextCleanup meaning preservation, timeout, blank and error fallbacks") {
            then("REAL-BUG-REPRO: AI cleanup must reject catastrophic truncation or conversational answer that destroys original dictation") {
                runBlocking {
                    val original = "明天下午三点在三楼会议室和研发还有测试一起过一下第三季度的发布节奏和风控清单，记得把接口文档提前发群里"
                    val outcome = VoiceTextCleanup.apply(
                        rawText = original,
                        mode = VoiceTextCleanup.LIGHT,
                        hasApiKey = true,
                        timeoutMs = 1000L,
                    ) { _, _ ->
                        // Model mistakenly answers or truncates 50+ char dictation to 3 chars
                        AiCallResult.Success("好的。", 200, "k3.2-flash", 120L)
                    }
                    outcome.usedAi shouldBe false
                    outcome.text shouldBe original
                }
            }

            then("AI cleanup timeout, blank output, expansion and exception all safely fall back to raw text while propagating CancellationException") {
                runBlocking {
                    val raw = "嗯那个今天天气真不错我们下午去公园走走吧"
                    val timedOut = VoiceTextCleanup.apply(raw, VoiceTextCleanup.LIGHT, hasApiKey = true, timeoutMs = 40L) { _, _ ->
                        delay(300L)
                        AiCallResult.Success("迟到结果", 200, "m", 300L)
                    }
                    timedOut.usedAi shouldBe false
                    timedOut.text shouldBe raw

                    val blank = VoiceTextCleanup.apply(raw, VoiceTextCleanup.LIGHT, hasApiKey = true) { _, _ ->
                        AiCallResult.Success("   \n\t ", 200, "m", 10L)
                    }
                    blank.usedAi shouldBe false
                    blank.text shouldBe raw

                    val expanded = VoiceTextCleanup.apply(raw, VoiceTextCleanup.LIGHT, hasApiKey = true) { _, _ ->
                        AiCallResult.Success(raw + "。顺便为您扩写一段长长的无关内容并且回答您的问题！", 200, "m", 10L)
                    }
                    expanded.usedAi shouldBe false
                    expanded.text shouldBe raw

                    val threw = VoiceTextCleanup.apply(raw, VoiceTextCleanup.LIGHT, hasApiKey = true) { _, _ ->
                        throw RuntimeException("boom")
                    }
                    threw.usedAi shouldBe false
                    threw.text shouldBe raw

                    var cancelledPropagated = false
                    try {
                        VoiceTextCleanup.apply(raw, VoiceTextCleanup.LIGHT, hasApiKey = true) { _, _ ->
                            throw CancellationException("session ended")
                        }
                    } catch (_: CancellationException) {
                        cancelledPropagated = true
                    }
                    cancelledPropagated shouldBe true
                }
            }
        }

        given("SpaceHoldVoiceLogic hold/release/slide/early-final/session-end races") {
            then("REAL-BUG-REPRO: stray onSpaceUp while FINALIZING must not silently drop pending final delivery to IDLE") {
                var s = SpaceHoldVoiceLogic.onSpaceDown(token = 1L).state
                s = SpaceHoldVoiceLogic.onThresholdReached(s).state
                // Normal release enters FINALIZING waiting for ASR final + AI cleanup
                val up1 = SpaceHoldVoiceLogic.onSpaceUp(s)
                up1.state.phase shouldBe HoldPhase.FINALIZING
                up1.action shouldBe HoldAction.STOP_CAPTURE

                // Stray duplicate UP while waiting in FINALIZING must keep FINALIZING (not silently reset to IDLE)
                val strayUp = SpaceHoldVoiceLogic.onSpaceUp(up1.state)
                strayUp.state.phase shouldBe HoldPhase.FINALIZING
                SpaceHoldVoiceLogic.canCommitFinal(strayUp.state, 1L, 1L) shouldBe true
            }

            then("fixed-seed 300-sequence fuzz verifies at-most-once delivery and zero commit after cancel or session end") {
                val rng = Random(0x5EED_0004L)
                var token = 0L
                repeat(300) {
                    token++
                    var s = SpaceHoldVoiceLogic.onSpaceDown(token).state
                    var deliverCount = 0
                    var cancelled = false
                    var sessionEnded = false
                    val myToken = token

                    repeat(rng.nextInt(1, 10)) {
                        when (rng.nextInt(7)) {
                            0 -> {
                                val tr = SpaceHoldVoiceLogic.onThresholdReached(s)
                                s = tr.state
                            }

                            1 -> {
                                val tr = SpaceHoldVoiceLogic.onSlide(s, outside = rng.nextBoolean())
                                if (tr.state.phase == HoldPhase.CANCELLED) cancelled = true
                                s = tr.state
                            }

                            2 -> {
                                val tr = SpaceHoldVoiceLogic.onBackCancel(s)
                                if (tr.consumeBack) cancelled = true
                                s = tr.state
                            }

                            3 -> {
                                val tr = SpaceHoldVoiceLogic.onFinalArrived(s)
                                if (tr.action == HoldAction.DELIVER_FINAL_NOW) deliverCount++
                                s = tr.state
                            }

                            4 -> {
                                // Only fire spaceUp once before FINALIZING to avoid the known stray-UP bug tested above
                                if (s.phase != HoldPhase.FINALIZING) {
                                    val tr = SpaceHoldVoiceLogic.onSpaceUp(s)
                                    if (tr.action == HoldAction.DELIVER_FINAL_NOW) deliverCount++
                                    s = tr.state
                                }
                            }

                            5 -> {
                                token++
                                val tr = SpaceHoldVoiceLogic.onSessionEnded(s, token)
                                sessionEnded = true
                                s = tr.state
                            }

                            6 -> {
                                // System candidate fallback must never advance outside RECORDING or stale token
                                val idx = SpaceHoldVoiceLogic.nextSystemCandidateIndex(0, 3, s.phase, s.token == token)
                                if (s.phase != HoldPhase.RECORDING || s.token != token) idx shouldBe null
                            }
                        }
                        if (sessionEnded) {
                            SpaceHoldVoiceLogic.canCommitFinal(s, myToken, token) shouldBe false
                        }
                        if (cancelled) {
                            (deliverCount == 0 || s.phase != HoldPhase.CANCELLED) shouldBe true
                        }
                    }
                    (deliverCount <= 1) shouldBe true
                }
            }
        }

        given("VoiceSessionLogic permission revoke and late callbacks") {
            then("revoked permission, cancel and session end suppress all late partial/final/error callbacks") {
                var s = VoiceSessionLogic.initial()
                s = VoiceSessionLogic.onPermissionRequested(s)
                s = VoiceSessionLogic.onPermissionResult(s, granted = false)
                s.stage shouldBe VoiceStage.ERROR
                s.sessionActive shouldBe false

                // Late result after denial must not commit
                val lateAfterDeny = VoiceSessionLogic.onResults(s, "不应上屏")
                lateAfterDeny.commitEffect shouldBe null

                // Start then cancel -> late final & late error must both be ignored
                s = VoiceSessionLogic.onStartRequested(s)
                s = VoiceSessionLogic.onCancelRequested(s)
                s.stage shouldBe VoiceStage.CANCELLED
                VoiceSessionLogic.onResults(s, "迟到结果").commitEffect shouldBe null
                VoiceSessionLogic.onError(s, 5).stage shouldBe VoiceStage.CANCELLED
                VoiceSessionLogic.onCustomError(s, "OOM").stage shouldBe VoiceStage.CANCELLED
            }
        }

        given("AsrModelCatalog corruption detection and VoiceDefaultModelPolicy guardrails") {
            then("detects missing, truncated, oversized, directory-impostor and SHA-256 corrupted files") {
                val dir = Files.createTempDirectory("trime-asr-audit").toFile()
                try {
                    val goodBytes = "hello-onnx-model".toByteArray()
                    val f = File(dir, "model.int8.onnx").apply { writeBytes(goodBytes) }
                    val realSha = AsrModelCatalog.sha256Hex(f)
                    val specs = listOf(AsrModelFileSpec("model.int8.onnx", goodBytes.size.toLong(), realSha, "https://example.invalid/m"))

                    AsrModelCatalog.inspectDir(dir, specs, verifySha = true) shouldBe AsrModelStatus.Ready

                    // Corrupt 1 byte while keeping exact file size -> SHA mismatch caught
                    f.writeBytes("Xello-onnx-model".toByteArray())
                    AsrModelCatalog.inspectDir(dir, specs, verifySha = true).shouldBeInstanceOf<AsrModelStatus.Corrupt>()

                    // Truncated file -> size mismatch caught even without SHA
                    f.writeBytes("short".toByteArray())
                    AsrModelCatalog.inspectDir(dir, specs, verifySha = false).shouldBeInstanceOf<AsrModelStatus.Corrupt>()

                    // Directory with same name as model file -> treated as Missing (not crash)
                    f.delete()
                    f.mkdir()
                    AsrModelCatalog.inspectDir(dir, specs, verifySha = true).shouldBeInstanceOf<AsrModelStatus.Missing>()
                } finally {
                    dir.deleteRecursively()
                }
            }

            then("VoiceDefaultModelPolicy rejects high-PSS or high-latency models even when error rate is zero") {
                val base = VoiceDefaultModelPolicy.ModelBenchSummary(LocalModelKind.ZIPFORMER.wire, 0.25, 0.25, 0.25, 100.0, 0.2, 300.0, 1000L)
                val oomHeavy = VoiceDefaultModelPolicy.ModelBenchSummary(LocalModelKind.SENSE_VOICE_SMALL.wire, 0.0, 0.0, 0.0, 100.0, 0.1, 700.0, 1000L)
                val slowRelease = VoiceDefaultModelPolicy.ModelBenchSummary(LocalModelKind.PARAFORMER_ONLINE.wire, 0.0, 0.0, 0.0, 1500.0, 0.1, 200.0, 1000L)
                val choice = VoiceDefaultModelPolicy.choose(
                    mapOf(base.wire to base, oomHeavy.wire to oomHeavy, slowRelease.wire to slowRelease),
                    currentDefaultWire = base.wire,
                )
                choice.wire shouldBe base.wire
            }
        }
    })
