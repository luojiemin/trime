/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.ai.provider

import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain

class NetworkErrorSupportTest :
    BehaviorSpec({
        given("DNS/network failure mapping and bounded auto retry") {
            then("UnknownHostException maps to friendly message with exact requested wording and optional VPN hint") {
                NetworkErrorSupport.isNetworkOrDnsError("UnknownHostException", "Unable to resolve host \"api.kimi.com\"") shouldBe true
                val msg = NetworkErrorSupport.userFacingMessage("UnknownHostException", "Unable to resolve host \"api.kimi.com\"", vpnActive = false)
                msg shouldBe "网络/DNS连接失败，请检查网络后重试"
                val msgVpn = NetworkErrorSupport.userFacingMessage("UnknownHostException", "x", vpnActive = true)
                msgVpn shouldContain "网络/DNS连接失败，请检查网络后重试"
                msgVpn.contains("VPN") shouldBe true
            }

            then("non-network HTTP 401 or parse errors keep original message") {
                NetworkErrorSupport.isNetworkOrDnsError("http_401", "Unauthorized") shouldBe false
                NetworkErrorSupport.userFacingMessage("http_401", "API Key 无效", false) shouldBe "API Key 无效"
            }

            then("auto retry only once before tokens received and only for network errors") {
                NetworkErrorSupport.shouldAutoRetry(true, receivedAnyToken = false, attemptIndex = 0) shouldBe true
                NetworkErrorSupport.shouldAutoRetry(true, receivedAnyToken = false, attemptIndex = 1) shouldBe false
                NetworkErrorSupport.shouldAutoRetry(true, receivedAnyToken = true, attemptIndex = 0) shouldBe false
                NetworkErrorSupport.shouldAutoRetry(false, receivedAnyToken = false, attemptIndex = 0) shouldBe false
            }
        }
    })
