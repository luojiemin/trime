/*
 * SPDX-FileCopyrightText: 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.gates

import com.osfans.trime.ime.ai.KimiStreamEvent
import com.osfans.trime.ime.ai.provider.AiChatRequest
import com.osfans.trime.ime.ai.provider.AiProviderId
import com.osfans.trime.ime.ai.provider.OpenAiCompatProvider
import com.osfans.trime.ime.ai.session.AiHistorySanitizer
import com.osfans.trime.jarvis.security.SecretRedactor
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

private fun parseXmlSafe(file: File): Element {
    val dbf = DocumentBuilderFactory.newInstance().apply {
        setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        isNamespaceAware = true
        setFeature("http://xml.org/sax/features/external-general-entities", false)
        setFeature("http://xml.org/sax/features/external-parameter-entities", false)
        isXIncludeAware = false
        isExpandEntityReferences = false
    }
    return dbf.newDocumentBuilder().parse(file).documentElement
}

class TlsKeyBackupStaticGateTest :
    BehaviorSpec({
        given("GATE-SEC-08 TLS、密钥、备份排除与脱敏静态及行为门禁") {
            then("network_security_config 禁明文且只信 system CA，Manifest 绑定四安全属性且 allowBackup=false") {
                val nsc = parseXmlSafe(File("src/main/res/xml/network_security_config.xml"))
                val baseConfigs = nsc.getElementsByTagName("base-config")
                baseConfigs.length shouldBe 1
                val bc = baseConfigs.item(0) as Element
                bc.getAttribute("cleartextTrafficPermitted") shouldBe "false"
                val certs = bc.getElementsByTagName("certificates")
                val certSrcs = (0 until certs.length).map { (certs.item(it) as Element).getAttribute("src") }.toSet()
                certSrcs shouldBe setOf("system")
                nsc.getElementsByTagName("domain-config").length shouldBe 0

                val m = parseXmlSafe(File("src/main/AndroidManifest.xml"))
                val app = m.getElementsByTagName("application").item(0) as Element
                val nsA = "http://schemas.android.com/apk/res/android"
                app.getAttributeNS(nsA, "allowBackup") shouldBe "false"
                app.getAttributeNS(nsA, "fullBackupContent") shouldBe "@xml/backup_rules"
                app.getAttributeNS(nsA, "dataExtractionRules") shouldBe "@xml/data_extraction_rules"
                app.getAttributeNS(nsA, "networkSecurityConfig") shouldBe "@xml/network_security_config"
                app.getAttributeNS(nsA, "usesCleartextTraffic") shouldBe "false"
            }

            then("data_extraction_rules 与 backup_rules 全量排除 KeyStore 偏好、历史、记忆、生词、审计、剪贴板与 cache") {
                val der = parseXmlSafe(File("src/main/res/xml/data_extraction_rules.xml"))
                val bkr = parseXmlSafe(File("src/main/res/xml/backup_rules.xml"))
                bkr.tagName shouldBe "full-backup-content"

                val required = mapOf(
                    "sharedpref" to setOf("trime_kimi_secure.xml", "trime_provider_keys_secure.xml"),
                    "file" to setOf("ai_history/", "jarvis_memory/", "vocab/", "vocab_book/", "audit/"),
                    "database" to setOf("clipboard.db"),
                )

                fun assertExcludes(parent: Element) {
                    val excludes = parent.getElementsByTagName("exclude")
                    val got = mutableSetOf<Pair<String, String>>()
                    for (i in 0 until excludes.length) {
                        val el = excludes.item(i) as Element
                        got.add(el.getAttribute("domain") to el.getAttribute("path"))
                    }
                    for ((domain, paths) in required) {
                        for (p in paths) got.contains(domain to p) shouldBe true
                        got.none { it.first == "cache" } shouldBe true
                    }
                    got.any { it.first == "database" && it.second.startsWith("clipboard.db") } shouldBe true
                }

                assertExcludes(bkr)
                val clouds = der.getElementsByTagName("cloud-backup")
                val transfers = der.getElementsByTagName("device-transfer")
                clouds.length shouldBe 1
                transfers.length shouldBe 1
                assertExcludes(clouds.item(0) as Element)
                assertExcludes(transfers.item(0) as Element)
            }

            then("KimiKeyStore 禁明文 Base64 降级且 API<23 拒绝保存，SecretRedactor 与历史清洗器脱敏 Bearer/JWT/sk/AIza/URL token") {
                val ks = readMainSource("java/com/osfans/trime/ime/ai/KimiKeyStore.kt")
                ks shouldContain "AndroidKeyStore"
                ks shouldContain "if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M)"
                ks.contains("getString(KEY_FALLBACK_B64") shouldBe false
                ks.contains("KEY_FALLBACK_B64, null") shouldBe false

                val secret = "sk-AbCdEfGhIjKlMnOpQrSt123456"
                val jwt = "eyJhbGciOiJIUzI1NiJ9.eyJ1c2VyIjoiYWxpY2UifQ.c2lnbmF0dXJlX3ZhbHVl"
                val googleKey = "AIzaSyA1234567890abcdefghijklmno"
                val raw = "Authorization: Bearer $secret jwt=$jwt google=$googleKey url=https://x.test/cb?token=tokensecret99&x=1"
                for (out in listOf(SecretRedactor.redact(raw, listOf(secret), 1000), AiHistorySanitizer.sanitizeText(raw, 1000))) {
                    out shouldNotContain secret
                    out shouldNotContain jwt
                    out shouldNotContain googleKey
                    out shouldNotContain "tokensecret99"
                }

                runBlocking {
                    val conn = FakeGateHttpConnection(
                        java.net.URL("https://api.kimi.com/coding/v1/chat/completions"),
                        code = 500,
                        errBody = """{"error":{"message":"upstream error Bearer $secret and token=tokensecret99 and key $googleKey"}}""",
                    )
                    val provider = OpenAiCompatProvider(AiProviderId.KIMI, connectionFactory = { conn })
                    val events = provider.streamChat("https://api.kimi.com/coding/v1", secret, AiChatRequest("k3.2-flash", "s", "u")).toList()
                    val fail = events.last().shouldBeInstanceOf<KimiStreamEvent.Failure>()
                    fail.message shouldNotContain secret
                    fail.message shouldNotContain "tokensecret99"
                    fail.message shouldNotContain googleKey
                    fail.message shouldNotContain jwt
                    conn.instanceFollowRedirects shouldBe false
                }
            }
        }
    })
