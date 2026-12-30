/*
 * SPDX-FileCopyrightText: 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.gates

import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

private fun parseManifestXml(file: File): Element {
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

class ManifestAndIpcStaticGateTest :
    BehaviorSpec({
        given("GATE-SEC-13 Exported 组件、ProviderPaths 与 IPC 静态门禁") {
            val componentTags = setOf("activity", "activity-alias", "service", "receiver", "provider")
            val nsA = "http://schemas.android.com/apk/res/android"

            fun componentElements(root: Element): List<Element> {
                val app = root.getElementsByTagName("application").item(0) as Element
                val out = mutableListOf<Element>()
                for (i in 0 until app.childNodes.length) {
                    val n = app.childNodes.item(i)
                    if (n is Element && n.tagName in componentTags) out.add(n)
                }
                return out
            }

            then("主源码清单全部组件显式 android:exported 且 exported=true 精确等于 5 个审批组件") {
                val root = parseManifestXml(File("src/main/AndroidManifest.xml"))
                val comps = componentElements(root)
                (comps.size > 5) shouldBe true
                for (c in comps) c.hasAttributeNS(nsA, "exported") shouldBe true
                val exportedTrue = comps.filter { it.getAttributeNS(nsA, "exported") == "true" }
                    .map { it.getAttributeNS(nsA, "name") }.toSet()
                exportedTrue shouldBe setOf(
                    ".ime.core.TrimeInputMethodService",
                    ".screenassist.ScreenAssistAccessibilityService",
                    ".provider.RimeDataProvider",
                    ".ui.main.MainActivity",
                    "com.osfans.trime.MainLauncherAlias",
                )
                File("src/main/AndroidManifest.xml").readText() shouldNotContain "debugtools"
            }

            then("Release 合并清单存在且无 debugtools/root-path、绑定备份与网络安全规则、导出白名单精确受控") {
                val mergedFile = File("build/intermediates/merged_manifest/release/processReleaseMainManifest/AndroidManifest.xml")
                mergedFile.isFile shouldBe true
                val mergedText = mergedFile.readText(Charsets.UTF_8)
                mergedText shouldNotContain "debugtools"
                mergedText shouldNotContain "root-path"
                mergedText shouldNotContain "WorkManagerInitializer"
                File("src/main/AndroidManifest.xml").readText() shouldContain "tools:node=\"remove\""
                val root = parseManifestXml(mergedFile)
                val app = root.getElementsByTagName("application").item(0) as Element
                app.getAttributeNS(nsA, "allowBackup") shouldBe "false"
                app.getAttributeNS(nsA, "dataExtractionRules") shouldBe "@xml/data_extraction_rules"
                app.getAttributeNS(nsA, "fullBackupContent") shouldBe "@xml/backup_rules"
                app.getAttributeNS(nsA, "networkSecurityConfig") shouldBe "@xml/network_security_config"

                val exported = componentElements(root).filter { it.getAttributeNS(nsA, "exported") == "true" }
                val expectedNames = setOf(
                    "com.osfans.trime.ime.core.TrimeInputMethodService",
                    "com.osfans.trime.screenassist.ScreenAssistAccessibilityService",
                    "com.osfans.trime.provider.RimeDataProvider",
                    "com.osfans.trime.ui.main.MainActivity",
                    "com.osfans.trime.MainLauncherAlias",
                    "androidx.work.impl.background.systemjob.SystemJobService",
                    "androidx.work.impl.diagnostics.DiagnosticsReceiver",
                )
                exported.map { it.getAttributeNS(nsA, "name") }.toSet() shouldBe expectedNames
                exported.first { it.getAttributeNS(nsA, "name") == "androidx.work.impl.background.systemjob.SystemJobService" }
                    .getAttributeNS(nsA, "permission") shouldBe "android.permission.BIND_JOB_SERVICE"
                exported.first { it.getAttributeNS(nsA, "name") == "androidx.work.impl.diagnostics.DiagnosticsReceiver" }
                    .getAttributeNS(nsA, "permission") shouldBe "android.permission.DUMP"
            }

            then("provider_paths.xml 无 root-path 仅最小子目录，源码无 FLAG_MUTABLE，PendingIntent 全部 FLAG_IMMUTABLE + 显式组件") {
                val pp = File("src/main/res/xml/provider_paths.xml").readText()
                pp shouldNotContain "root-path"
                val ppRoot = parseManifestXml(File("src/main/res/xml/provider_paths.xml"))
                for (i in 0 until ppRoot.childNodes.length) {
                    val n = ppRoot.childNodes.item(i)
                    if (n is Element) (n.tagName == "cache-path" || n.tagName == "files-path" || n.tagName == "external-files-path") shouldBe true
                }

                val ktFiles = File("src/main").walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
                for (f in ktFiles) {
                    val txt = f.readText(Charsets.UTF_8)
                    txt shouldNotContain "FLAG_MUTABLE"
                    txt shouldNotContain "FLAG_ALLOW_UNSAFE_IMPLICIT_INTENT"
                    if (txt.contains("PendingIntent.get")) {
                        txt shouldContain "FLAG_IMMUTABLE"
                    }
                }

                val appRcvr = readMainSource("java/com/osfans/trime/TrimeApplication.kt")
                appRcvr shouldContain "PERMISSION_TEST_INPUT_METHOD"
                val imsRcvr = readMainSource("java/com/osfans/trime/ime/core/TrimeInputMethodService.kt")
                imsRcvr shouldContain "ContextCompat.RECEIVER_NOT_EXPORTED"
            }
        }
    })
