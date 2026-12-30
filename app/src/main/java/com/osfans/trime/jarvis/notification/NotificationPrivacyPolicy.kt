/*
 * SPDX-FileCopyrightText: 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.jarvis.notification

import com.osfans.trime.jarvis.security.DataMinimizationPolicy

/** Pure policy only; no NotificationListenerService runtime is wired into the manifest. */
object NotificationPrivacyPolicy {
    val SENSITIVE_BLACKLIST_PREFIXES: List<String> = listOf(
        "com.android.mms",
        "com.android.messaging",
        "com.google.android.apps.messaging",
        "com.samsung.android.messaging",
        "com.android.providers.telephony",
        "com.eg.android.AlipayGphone",
        "com.unionpay",
        "com.icbc",
        "com.ccb",
        "com.abc",
        "com.cmb",
        "com.boc",
        "com.bankcomm",
        "com.spdbccc",
        "com.cebbank",
        "com.cib",
        "com.psbc",
        "com.hxb",
        "com.lastpass",
        "com.bitwarden",
        "com.agilebits",
        "com.dashlane",
        "com.kunzisoft.keepass",
        "keepass2android",
        "com.google.android.apps.authenticator2",
        "com.azure.authenticator",
        "com.duosecurity.duomobile",
        "org.fedorahosted.freeotp",
        "com.android.systemui",
        "com.android.phone",
        "com.android.incallui",
        "com.android.settings",
    )

    data class NotificationInput(
        val packageName: String,
        val text: String,
        val visibilitySecret: Boolean = false,
        val ongoingEvent: Boolean = false,
        val incomingCall: Boolean = false,
    )

    private val OTP_NEAR_CODE = Regex("(?:验证码|动态码|校验码|短信码|交易密码|支付密码|cvv|verification\\s*code|security\\s*code)[\\s\\S]{0,24}\\d{3,8}", RegexOption.IGNORE_CASE)
    private val CODE_NEAR_OTP = Regex("\\d{4,8}[\\s\\S]{0,16}(?:验证码|动态码|校验码)", RegexOption.IGNORE_CASE)
    private val BANK_CARD_RE = Regex("\\b\\d{16,19}\\b")
    private val ID_CARD_RE = Regex("\\b\\d{17}[\\dXx]\\b")
    private val TX_AMOUNT_RE = Regex("(?:交易|消费|扣款|转账|支出|付款)[\\s\\S]{0,12}[¥￥]\\s*\\d")

    fun isBlacklisted(packageName: String): Boolean {
        for (prefix in SENSITIVE_BLACKLIST_PREFIXES) {
            if (packageName == prefix || packageName.startsWith("$prefix.")) return true
        }
        return false
    }

    /** Returns null when the notification must be dropped entirely (sensitive content never enters buffer). */
    fun preCleanText(raw: String): String? {
        val t = raw.trim()
        if (t.isEmpty()) return null
        val probe = t.take(600)
        if (OTP_NEAR_CODE.containsMatchIn(probe) || CODE_NEAR_OTP.containsMatchIn(probe)) return null
        if (BANK_CARD_RE.containsMatchIn(probe) || ID_CARD_RE.containsMatchIn(probe)) return null
        if (TX_AMOUNT_RE.containsMatchIn(probe)) return null
        return t.take(DataMinimizationPolicy.NOTIFY_ITEM_MAX)
    }

    fun admit(input: NotificationInput, userWhitelist: Set<String>, keyguardLocked: Boolean): Boolean {
        if (keyguardLocked || input.visibilitySecret || input.ongoingEvent || input.incomingCall) return false
        if (!userWhitelist.contains(input.packageName)) return false
        if (isBlacklisted(input.packageName)) return false
        return preCleanText(input.text) != null
    }
}

class NotificationRingBuffer(capacity: Int = DataMinimizationPolicy.NOTIFY_BUFFER_MAX) {
    private val maxCapacity: Int = capacity.coerceIn(1, DataMinimizationPolicy.NOTIFY_BUFFER_MAX)
    private val deque = ArrayDeque<String>()

    val size: Int
        get() = synchronized(deque) { deque.size }

    /** O(1) bounded in-memory write; caller must run NotificationPrivacyPolicy.admit + preCleanText first. */
    fun addCleanEntry(preCleanedText: String) {
        val capped = preCleanedText.take(DataMinimizationPolicy.NOTIFY_ITEM_MAX)
        if (capped.isEmpty()) return
        synchronized(deque) {
            if (deque.size >= maxCapacity) deque.removeFirst()
            deque.addLast(capped)
        }
    }

    fun snapshot(): List<String> = synchronized(deque) { deque.toList() }

    fun clear() {
        synchronized(deque) { deque.clear() }
    }
}
