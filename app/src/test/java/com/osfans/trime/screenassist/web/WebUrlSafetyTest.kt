/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.screenassist.web

import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import java.net.InetAddress

class WebUrlSafetyTest :
    BehaviorSpec({
        val publicResolver: (String) -> List<InetAddress> = {
            listOf(InetAddress.getByName("93.184.216.34"), InetAddress.getByName("2606:2800:220:1:248:1893:25c8:1946"))
        }

        given("协议与非公网目标硬拦截") {
            then("http 与 https 合法公网链接放行") {
                WebUrlSafety.checkAndResolve("http://example.com/path", publicResolver).allowed shouldBe true
                WebUrlSafety.checkAndResolve("https://example.com:443/a?b=c", publicResolver).allowed shouldBe true
            }

            then("file/content/data/javascript/ftp 协议全部拒绝") {
                for (u in listOf("file:///sdcard/a.txt", "content://media/external/1", "data:text/html,hi", "javascript:alert(1)", "ftp://example.com/a")) {
                    val c = WebUrlSafety.checkAndResolve(u, publicResolver)
                    c.allowed shouldBe false
                    c.code shouldBe "unsupported_scheme"
                }
            }

            then("localhost、子域 localhost 与 .local/.internal 拒绝") {
                for (u in listOf("http://localhost/", "https://foo.localhost/", "http://printer.local/", "http://nas.internal/")) {
                    WebUrlSafety.validateUrlSyntax(u).allowed shouldBe false
                }
            }

            then("携带 userinfo 或非法主机拒绝") {
                WebUrlSafety.validateUrlSyntax("http://user:pass@example.com/").code shouldBe "userinfo_blocked"
                WebUrlSafety.validateUrlSyntax("http:///nohost").allowed shouldBe false
            }
        }

        given("私网、环回、链路本地与 CGNAT IP 拦截（含 DNS 与变形 IP）") {
            then("IPv4 各私网/环回段与元数据地址全部拦截") {
                val blockedIps = listOf("127.0.0.1", "127.1.2.3", "10.0.0.1", "172.16.0.1", "172.31.255.1", "192.168.1.1", "169.254.169.254", "0.0.0.0", "100.64.0.1", "100.127.255.1")
                for (ip in blockedIps) {
                    WebUrlSafety.isBlockedAddress(InetAddress.getByName(ip)) shouldBe true
                    WebUrlSafety.validateUrlSyntax("http://$ip/admin").allowed shouldBe false
                }
            }

            then("公网边界相邻段不误伤（如 172.32 与 100.63 与 100.128）") {
                for (ip in listOf("172.32.0.1", "100.63.1.1", "100.128.1.1", "8.8.8.8", "1.1.1.1")) {
                    WebUrlSafety.isBlockedAddress(InetAddress.getByName(ip)) shouldBe false
                }
            }

            then("IPv6 环回/ULA/链路本地/IPv4 映射地址拦截") {
                for (h in listOf("[::1]", "[fc00::1]", "[fd12::1]", "[fe80::1]", "[::ffff:127.0.0.1]", "[::ffff:10.0.0.1]")) {
                    WebUrlSafety.validateUrlSyntax("http://$h/").allowed shouldBe false
                }
            }

            then("整数形式 IP 编码绕过被拦截") {
                WebUrlSafety.validateUrlSyntax("http://2130706433/").allowed shouldBe false
            }

            then("DNS 解析到私网或公私混合结果均拒绝，DNS 失败拒绝") {
                val privateDns = { _: String -> listOf(InetAddress.getByName("10.1.2.3")) }
                WebUrlSafety.checkAndResolve("https://evil.test/", privateDns).code shouldBe "private_or_loopback_ip"

                val mixedDns = { _: String -> listOf(InetAddress.getByName("8.8.8.8"), InetAddress.getByName("127.0.0.1")) }
                WebUrlSafety.checkAndResolve("https://evil.test/", mixedDns).allowed shouldBe false

                val failDns = { _: String -> throw java.net.UnknownHostException("simulated") }
                WebUrlSafety.checkAndResolve("https://nx.test/", failDns).code shouldBe "dns_failed"
                WebUrlSafety.checkAndResolve("https://empty.test/", { emptyList() }).code shouldBe "dns_failed"
            }
        }

        given("重定向目标解析安全") {
            then("同源相对跳转解析正确，跨协议 file/私网 IP/环回域名重定向被拦截") {
                val rel = WebUrlSafety.resolveRedirectUrl("https://example.com/a/b", "../c")
                rel.allowed shouldBe true
                rel.normalizedUrl shouldBe "https://example.com/c"

                WebUrlSafety.resolveRedirectUrl("https://example.com/a", "file:///etc/passwd").allowed shouldBe false
                WebUrlSafety.resolveRedirectUrl("https://example.com/a", "//127.0.0.1/admin").allowed shouldBe false
                WebUrlSafety.resolveRedirectUrl("https://example.com/a", "http://localhost/").allowed shouldBe false
                WebUrlSafety.resolveRedirectUrl("https://example.com/a", null).code shouldBe "redirect_missing_location"
            }
        }
    })
