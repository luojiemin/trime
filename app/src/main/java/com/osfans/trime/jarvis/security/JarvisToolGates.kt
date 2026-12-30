/*
 * SPDX-FileCopyrightText: 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.jarvis.security

import java.security.MessageDigest
import java.util.UUID

enum class RiskTier {
    T0,
    T1,
    T2,
    T3,
}

enum class JarvisToolId(val wire: String, val risk: RiskTier, val label: String) {
    READ_LOCAL_TIME("read_local_time", RiskTier.T0, "读取本机时间"),
    READ_BATTERY("read_battery", RiskTier.T0, "读取本机电量"),
    OPEN_WIFI_SETTINGS("open_wifi_settings", RiskTier.T1, "打开系统无线设置页"),
    OPEN_BLUETOOTH_SETTINGS("open_bluetooth_settings", RiskTier.T1, "打开系统蓝牙设置页"),
    TOGGLE_TORCH("toggle_torch", RiskTier.T1, "切换手电筒"),
    SET_ALARM("set_alarm", RiskTier.T2, "设置系统闹钟"),
    OPEN_HTTPS_URL("open_https_url", RiskTier.T2, "打开指定 https 网页"),
    ;

    companion object {
        fun fromWire(raw: String?): JarvisToolId? = entries.firstOrNull { it.wire == raw }
    }
}

object TaintGate {
    fun isForbidden(risk: RiskTier): Boolean = risk == RiskTier.T3

    fun canExecuteSilently(risk: RiskTier, tainted: Boolean): Boolean = false

    fun mustConfirm(risk: RiskTier, tainted: Boolean): Boolean = !isForbidden(risk)
}

class JarvisConfirmationLedger(
    maxEntries: Int = 512,
    ttlMs: Long = 120_000L,
) {
    private val maxEntries: Int = maxEntries.coerceIn(1, 512)
    private val ttlMs: Long = ttlMs.coerceIn(1_000L, 120_000L)
    private val processSalt: String = UUID.randomUUID().toString()

    private class PendingEntry(
        val tokenDigest: ByteArray,
        val paramsHash: String,
        val sessionTokenHash: String,
        val createdAtElapsedMs: Long,
        val expiresAtElapsedMs: Long,
        val tool: JarvisToolId,
    )

    private val pending = LinkedHashMap<String, PendingEntry>()

    val trackedCount: Int
        get() = synchronized(this) { pending.size }

    class IssuedTicket internal constructor(
        val planId: String,
        val token: String,
        val createdAtElapsedMs: Long,
        val expiresAtElapsedMs: Long,
    ) {
        override fun toString(): String = "IssuedTicket(planId=$planId, expiresAtElapsedMs=$expiresAtElapsedMs)"
    }

    sealed class ConfirmResult {
        data object Allowed : ConfirmResult()

        data class Rejected(val reason: String) : ConfirmResult()
    }

    fun issue(
        planId: String,
        tool: JarvisToolId,
        canonicalParams: String,
        sessionToken: String,
        nowElapsedMs: Long,
        ttlMs: Long = this.ttlMs,
    ): IssuedTicket {
        require(planId.isNotBlank()) { "planId must not be blank" }
        require(canonicalParams.length <= 2_000) { "canonical params exceed 2000 chars" }
        require(sessionToken.isNotBlank()) { "sessionToken must not be blank" }
        if (TaintGate.isForbidden(tool.risk)) throw IllegalArgumentException("Tool risk tier is forbidden")
        val safeTtl = ttlMs.coerceIn(1_000L, this.ttlMs.coerceAtMost(120_000L))
        val created = nowElapsedMs
        val expires = nowElapsedMs + safeTtl
        val paramsHash = sha256Hex(canonicalParams)
        val sessionHash = sha256Hex(sessionToken)
        val token = sha256Hex("JARVIS_TOOL:$processSalt:$planId:${tool.wire}:$paramsHash:$sessionHash:$created:$expires")
        synchronized(this) {
            pruneExpiredLocked(nowElapsedMs)
            while (pending.size >= maxEntries) {
                val eldest = pending.keys.firstOrNull() ?: break
                pending.remove(eldest)
            }
            pending[planId] = PendingEntry(
                tokenDigest = sha256Bytes(token),
                paramsHash = paramsHash,
                sessionTokenHash = sessionHash,
                createdAtElapsedMs = created,
                expiresAtElapsedMs = expires,
                tool = tool,
            )
        }
        return IssuedTicket(planId, token, created, expires)
    }

    @Synchronized
    fun consumeAndConfirm(
        planId: String,
        token: String,
        canonicalParams: String,
        sessionToken: String,
        nowElapsedMs: Long,
        tainted: Boolean,
        explicitUserConfirm: Boolean,
        risk: RiskTier? = null,
    ): ConfirmResult {
        pruneExpiredLocked(nowElapsedMs)
        if (TaintGate.canExecuteSilently(risk ?: RiskTier.T1, tainted)) return ConfirmResult.Rejected("silent_tool_forbidden")
        if (!explicitUserConfirm || (tainted && !explicitUserConfirm)) return ConfirmResult.Rejected("explicit_user_confirmation_required")
        if (risk != null && TaintGate.isForbidden(risk)) return ConfirmResult.Rejected("tool_risk_forbidden")
        val entry = pending[planId] ?: return ConfirmResult.Rejected("unknown_plan_or_already_consumed")
        if (nowElapsedMs < entry.createdAtElapsedMs || nowElapsedMs > entry.expiresAtElapsedMs) {
            pending.remove(planId)
            return ConfirmResult.Rejected("ticket_expired_or_not_yet_valid")
        }
        if (sha256Hex(canonicalParams) != entry.paramsHash) {
            return ConfirmResult.Rejected("canonical_params_tampered")
        }
        if (sha256Hex(sessionToken) != entry.sessionTokenHash) {
            return ConfirmResult.Rejected("session_token_mismatch")
        }
        if (TaintGate.isForbidden(entry.tool.risk)) return ConfirmResult.Rejected("tool_forbidden")
        val expectedTokenDigest = sha256Bytes(token)
        if (!MessageDigest.isEqual(entry.tokenDigest, expectedTokenDigest)) {
            return ConfirmResult.Rejected("token_mismatch")
        }
        pending.remove(planId)
        return ConfirmResult.Allowed
    }

    fun modelSafeSummary(planId: String, tool: JarvisToolId): String = "待确认工具：${tool.label}（${tool.wire}，计划 $planId），需用户手动点击确认后执行"

    private fun pruneExpiredLocked(nowElapsedMs: Long) {
        val it = pending.entries.iterator()
        while (it.hasNext()) {
            if (nowElapsedMs > it.next().value.expiresAtElapsedMs) it.remove()
        }
    }

    private fun sha256Bytes(input: String): ByteArray = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))

    private fun sha256Hex(input: String): String = sha256Bytes(input).joinToString("") { "%02x".format(it) }
}
