/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.jarvis.capture

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

enum class CaptureFeatureFlag {
    QUICK_CAPTURE,
    AUDIO_RECORDING,
    LOCAL_TRANSCRIPTION,
    AI_CLEANUP,
    OBSIDIAN_EXPORT,
}

data class CaptureFeatureStatus(
    val flag: CaptureFeatureFlag,
    val configuredEnabled: Boolean,
    val effectiveEnabled: Boolean,
    val blockedBy: Set<CaptureFeatureFlag>,
)

@ConsistentCopyVisibility
data class CaptureFeatureToken internal constructor(
    val flag: CaptureFeatureFlag,
    val generation: Long,
)

interface CaptureFeatureRegistry {
    val statuses: StateFlow<Map<CaptureFeatureFlag, CaptureFeatureStatus>>

    fun isEffectivelyEnabled(flag: CaptureFeatureFlag): Boolean
    fun issueToken(flag: CaptureFeatureFlag): CaptureFeatureToken?
    fun isTokenValid(token: CaptureFeatureToken): Boolean
    suspend fun set(flag: CaptureFeatureFlag, enabled: Boolean)
}

internal class CaptureFeatureRegistryRuntime : CaptureFeatureRegistry {
    private data class State(
        val configured: Map<CaptureFeatureFlag, Boolean> =
            CaptureFeatureFlag.values().associateWith { false },
        val generations: Map<CaptureFeatureFlag, Long> =
            CaptureFeatureFlag.values().associateWith { 0L },
    )

    private val lock = Any()

    @Volatile
    private var state = State()

    private val mutableStatuses = MutableStateFlow(state.statuses())

    override val statuses: StateFlow<Map<CaptureFeatureFlag, CaptureFeatureStatus>> = mutableStatuses

    override fun isEffectivelyEnabled(flag: CaptureFeatureFlag): Boolean = state.isEffective(flag)

    override fun issueToken(flag: CaptureFeatureFlag): CaptureFeatureToken? {
        val snapshot = state
        if (!snapshot.isEffective(flag)) return null
        return CaptureFeatureToken(flag, snapshot.generations.getValue(flag))
    }

    override fun isTokenValid(token: CaptureFeatureToken): Boolean {
        val snapshot = state
        return snapshot.isEffective(token.flag) &&
            snapshot.generations.getValue(token.flag) == token.generation
    }

    override suspend fun set(flag: CaptureFeatureFlag, enabled: Boolean) {
        synchronized(lock) {
            val snapshot = state
            if (snapshot.configured.getValue(flag) == enabled) return
            val invalidated = when {
                !enabled && flag == CaptureFeatureFlag.QUICK_CAPTURE -> CaptureFeatureFlag.values().toSet()
                !enabled -> setOf(flag)
                else -> emptySet()
            }
            state = snapshot.copy(
                configured = snapshot.configured + (flag to enabled),
                generations = snapshot.generations + invalidated.map { it to snapshot.generations.getValue(it) + 1 },
            )
            mutableStatuses.value = state.statuses()
        }
    }

    private fun State.isEffective(flag: CaptureFeatureFlag): Boolean = configured.getValue(flag) &&
        (flag == CaptureFeatureFlag.QUICK_CAPTURE || configured.getValue(CaptureFeatureFlag.QUICK_CAPTURE))

    private fun State.statuses(): Map<CaptureFeatureFlag, CaptureFeatureStatus> = CaptureFeatureFlag.values().associateWith { flag ->
        val parentBlocked = flag != CaptureFeatureFlag.QUICK_CAPTURE &&
            !configured.getValue(CaptureFeatureFlag.QUICK_CAPTURE)
        CaptureFeatureStatus(
            flag = flag,
            configuredEnabled = configured.getValue(flag),
            effectiveEnabled = isEffective(flag),
            blockedBy = if (parentBlocked) setOf(CaptureFeatureFlag.QUICK_CAPTURE) else emptySet(),
        )
    }
}
