/*
 * SPDX-FileCopyrightText: 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.gates

import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe

class NoWebViewStaticGateTest :
    BehaviorSpec({
        given("GATE-SEC-11 WebView 与 JS 全面禁令") {
            then("app/src/main 全量 .kt/.xml 中 WebView 与 JS 桥接关键字命中数为 0") {
                val tokens = listOf("WebView", "evaluateJavascript", "addJavascriptInterface", "setJavaScriptEnabled")
                val counts = tokens.associateWith { token ->
                    listMainSourceFiles().sumOf { f -> f.readText(Charsets.UTF_8).split(token).size - 1 }
                }
                counts.forEach { (_, v) -> v shouldBe 0 }
            }

            then("网页抓取走纯静态提取并提示 SPA/JS 页面改用浏览器当前页问屏幕") {
                val src = readMainSource("java/com/osfans/trime/screenassist/web/WebPageFetcher.kt")
                src.contains("likelyJsHeavy") shouldBe true
                src.contains("浏览器") shouldBe true
            }
        }
    })
