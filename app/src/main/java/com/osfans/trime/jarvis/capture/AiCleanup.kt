/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.jarvis.capture

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

@JvmInline
value class CleanupProviderIdentity(val value: String) {
    init {
        require(value.isNotBlank()) { "Provider identity must not be blank" }
    }
}

interface CleanupProvider {
    val identity: CleanupProviderIdentity

    suspend fun clean(text: RawText): String
}

sealed interface CleanupSafetyDecision {
    data object Allowed : CleanupSafetyDecision
    data object DeviceLocked : CleanupSafetyDecision
    data object SensitiveContext : CleanupSafetyDecision
}

fun interface CleanupSafetyGate {
    fun check(): CleanupSafetyDecision
}

sealed interface AiCleanupState {
    data class Running(val provider: CleanupProviderIdentity) : AiCleanupState

    data class Ready(
        val provider: CleanupProviderIdentity,
        val cleanedText: CleanedText,
    ) : AiCleanupState

    data class Failed(val error: CaptureError) : AiCleanupState
}

data object DeviceLockedOrDirectBoot : CaptureError
data object SensitiveContextBlocked : CaptureError
data object AiCleanupBlankResult : CaptureError
data object AiCleanupFailed : CaptureError

interface AiCleanup {
    val states: StateFlow<Map<CaptureId, AiCleanupState>>

    suspend fun clean(note: CaptureNote): CaptureResult<AiCleanupState.Ready>
}

internal class AiCleanupRuntime(
    private val features: CaptureFeatureRegistry,
    private val provider: CleanupProvider,
    private val safetyGate: CleanupSafetyGate,
) : AiCleanup {
    private val writer = Mutex()
    private val mutableStates = MutableStateFlow<Map<CaptureId, AiCleanupState>>(emptyMap())
    private val readyRawTexts = mutableMapOf<CaptureId, RawText>()

    override val states: StateFlow<Map<CaptureId, AiCleanupState>> = mutableStates

    override suspend fun clean(note: CaptureNote): CaptureResult<AiCleanupState.Ready> = writer.withLock {
        val token = features.issueToken(CaptureFeatureFlag.AI_CLEANUP)
            ?: return@withLock CaptureResult.Failure(
                FeatureDisabled(CaptureFeatureFlag.AI_CLEANUP),
            )
        when (safetyGate.check()) {
            CleanupSafetyDecision.Allowed -> Unit

            CleanupSafetyDecision.DeviceLocked ->
                return@withLock fail(note.id, DeviceLockedOrDirectBoot)

            CleanupSafetyDecision.SensitiveContext ->
                return@withLock fail(note.id, SensitiveContextBlocked)
        }
        (mutableStates.value[note.id] as? AiCleanupState.Ready)
            ?.takeIf { readyRawTexts[note.id] == note.rawText() }
            ?.let { ready ->
                return@withLock CaptureResult.Success(ready)
            }
        mutableStates.value += note.id to AiCleanupState.Running(provider.identity)

        val cleaned = try {
            provider.clean(note.rawText())
        } catch (error: CancellationException) {
            mutableStates.value -= note.id
            throw error
        } catch (_: Exception) {
            if (!features.isTokenValid(token)) {
                return@withLock failDisabled(note.id)
            }
            return@withLock fail(note.id, AiCleanupFailed)
        }
        if (!features.isTokenValid(token)) {
            return@withLock failDisabled(note.id)
        }
        if (cleaned.isBlank()) {
            return@withLock fail(note.id, AiCleanupBlankResult)
        }

        val ready = AiCleanupState.Ready(provider.identity, CleanedText(cleaned))
        readyRawTexts[note.id] = note.rawText()
        mutableStates.value += note.id to ready
        CaptureResult.Success(ready)
    }

    private fun failDisabled(noteId: CaptureId): CaptureResult.Failure = fail(noteId, FeatureDisabled(CaptureFeatureFlag.AI_CLEANUP))

    private fun fail(noteId: CaptureId, error: CaptureError): CaptureResult.Failure {
        mutableStates.value += noteId to AiCleanupState.Failed(error)
        return CaptureResult.Failure(error)
    }
}
