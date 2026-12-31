/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.jarvis.capture

import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking

class CaptureFeatureRegistryTest :
    BehaviorSpec({
        val children = CaptureFeatureFlag.values().filter { it != CaptureFeatureFlag.QUICK_CAPTURE }

        fun registry(): CaptureFeatureRegistry = CaptureFeatureRegistryRuntime()

        fun set(registry: CaptureFeatureRegistry, flag: CaptureFeatureFlag, enabled: Boolean) {
            runBlocking { registry.set(flag, enabled) }
        }

        given("a new feature registry") {
            then("all five named features default off") {
                val registry = registry()
                val expectedFlags = setOf(
                    CaptureFeatureFlag.QUICK_CAPTURE,
                    CaptureFeatureFlag.AUDIO_RECORDING,
                    CaptureFeatureFlag.LOCAL_TRANSCRIPTION,
                    CaptureFeatureFlag.AI_CLEANUP,
                    CaptureFeatureFlag.OBSIDIAN_EXPORT,
                )

                CaptureFeatureFlag.values().toSet() shouldBe expectedFlags
                registry.statuses.value.keys shouldBe expectedFlags
                expectedFlags.forEach { flag ->
                    registry.statuses.value.getValue(flag).configuredEnabled shouldBe false
                    registry.statuses.value.getValue(flag).effectiveEnabled shouldBe false
                    registry.isEffectivelyEnabled(flag) shouldBe false
                    registry.issueToken(flag) shouldBe null
                }
            }

            then("enabling the parent does not enable any child") {
                val registry = registry()

                set(registry, CaptureFeatureFlag.QUICK_CAPTURE, true)

                registry.isEffectivelyEnabled(CaptureFeatureFlag.QUICK_CAPTURE) shouldBe true
                children.forEach { flag ->
                    registry.statuses.value.getValue(flag).configuredEnabled shouldBe false
                    registry.statuses.value.getValue(flag).effectiveEnabled shouldBe false
                    registry.isEffectivelyEnabled(flag) shouldBe false
                }
            }
        }

        given("a child configured while its parent is disabled") {
            then("the child remains blocked until the parent is enabled") {
                val registry = registry()
                val child = CaptureFeatureFlag.AUDIO_RECORDING

                set(registry, child, true)

                registry.statuses.value.getValue(child).configuredEnabled shouldBe true
                registry.statuses.value.getValue(child).effectiveEnabled shouldBe false
                registry.statuses.value.getValue(child).blockedBy shouldBe setOf(CaptureFeatureFlag.QUICK_CAPTURE)
                registry.isEffectivelyEnabled(child) shouldBe false
                registry.issueToken(child) shouldBe null

                set(registry, CaptureFeatureFlag.QUICK_CAPTURE, true)

                registry.statuses.value.getValue(child).effectiveEnabled shouldBe true
                registry.statuses.value.getValue(child).blockedBy shouldBe emptySet()
                val token = registry.issueToken(child)
                checkNotNull(token)
                registry.isTokenValid(token) shouldBe true
            }
        }

        given("several independently enabled children") {
            then("disabling one child preserves every other child setting and token") {
                val registry = registry()
                set(registry, CaptureFeatureFlag.QUICK_CAPTURE, true)
                children.forEach { set(registry, it, true) }
                val before = registry.statuses.value
                val unaffectedTokens = children
                    .filter { it != CaptureFeatureFlag.AUDIO_RECORDING }
                    .associateWith { checkNotNull(registry.issueToken(it)) }

                set(registry, CaptureFeatureFlag.AUDIO_RECORDING, false)

                registry.statuses.value.getValue(CaptureFeatureFlag.AUDIO_RECORDING).configuredEnabled shouldBe false
                registry.statuses.value.getValue(CaptureFeatureFlag.AUDIO_RECORDING).effectiveEnabled shouldBe false
                unaffectedTokens.forEach { (flag, token) ->
                    registry.statuses.value.getValue(flag) shouldBe before.getValue(flag)
                    registry.isTokenValid(token) shouldBe true
                }
            }
        }

        given("an active feature with an issued callback token") {
            then("disable invalidates the token and re-enable never revives it") {
                CaptureFeatureFlag.values().forEach { flag ->
                    val registry = registry()
                    if (flag != CaptureFeatureFlag.QUICK_CAPTURE) {
                        set(registry, CaptureFeatureFlag.QUICK_CAPTURE, true)
                    }
                    set(registry, flag, true)
                    val oldToken = checkNotNull(registry.issueToken(flag))
                    registry.isTokenValid(oldToken) shouldBe true

                    set(registry, flag, false)

                    registry.isEffectivelyEnabled(flag) shouldBe false
                    registry.isTokenValid(oldToken) shouldBe false
                    registry.issueToken(flag) shouldBe null

                    set(registry, flag, true)

                    registry.isEffectivelyEnabled(flag) shouldBe true
                    registry.isTokenValid(oldToken) shouldBe false
                    val newToken = checkNotNull(registry.issueToken(flag))
                    registry.isTokenValid(newToken) shouldBe true
                }
            }
        }

        given("a parent shutdown with every child active") {
            then("all children are blocked and all late tokens stay invalid after re-enable") {
                val registry = registry()
                set(registry, CaptureFeatureFlag.QUICK_CAPTURE, true)
                children.forEach { set(registry, it, true) }
                val oldTokens = CaptureFeatureFlag.values().associateWith { checkNotNull(registry.issueToken(it)) }

                set(registry, CaptureFeatureFlag.QUICK_CAPTURE, false)

                CaptureFeatureFlag.values().forEach { flag ->
                    registry.statuses.value.getValue(flag).configuredEnabled shouldBe
                        (flag != CaptureFeatureFlag.QUICK_CAPTURE)
                    registry.statuses.value.getValue(flag).effectiveEnabled shouldBe false
                    registry.isEffectivelyEnabled(flag) shouldBe false
                    registry.isTokenValid(oldTokens.getValue(flag)) shouldBe false
                    registry.issueToken(flag) shouldBe null
                }

                set(registry, CaptureFeatureFlag.QUICK_CAPTURE, true)

                CaptureFeatureFlag.values().forEach { flag ->
                    registry.isEffectivelyEnabled(flag) shouldBe true
                    registry.isTokenValid(oldTokens.getValue(flag)) shouldBe false
                    val newToken = checkNotNull(registry.issueToken(flag))
                    registry.isTokenValid(newToken) shouldBe true
                }
            }
        }
    })
