/*
 * SPDX-FileCopyrightText: 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.provider

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.io.File
import java.nio.file.Files

class RimeDataProviderTraversalTest :
    BehaviorSpec({
        given("BASE-01 / GATE-SEC-13 RimeDataProvider 文档 ID 规范路径包含校验") {
            val sandbox = Files.createTempDirectory("rime-doc-traverse").toFile()
            try {
                val docRoot = File(sandbox, "files_parent").apply { mkdirs() }
                val containment = File(docRoot, "files").apply { mkdirs() }
                val sub = File(containment, "sub").apply { mkdirs() }
                File(sub, "a.yml").writeText("schema: test")
                val siblingSecret = File(docRoot, "shared_prefs/secret.xml").apply {
                    parentFile!!.mkdirs()
                    writeText("secret-pref")
                }

                then("合法根 docId 与子路径解析正确") {
                    RimeDataPathPolicy.safeResolveWithinRoot(docRoot, containment, "files").canonicalFile shouldBe containment.canonicalFile
                    RimeDataPathPolicy.safeResolveWithinRoot(docRoot, containment, "files/sub/a.yml").canonicalFile shouldBe File(sub, "a.yml").canonicalFile
                    siblingSecret.exists() shouldBe true
                }

                then("../、跨目录穿越与根外路径全部抛 SecurityException") {
                    for (bad in listOf("../shared_prefs/secret.xml", "files/../../outside", "files/../shared_prefs/secret.xml", "..")) {
                        shouldThrow<SecurityException> {
                            RimeDataPathPolicy.safeResolveWithinRoot(docRoot, containment, bad)
                        }
                    }
                    shouldThrow<SecurityException> {
                        RimeDataPathPolicy.safeResolveWithinRoot(docRoot, containment, "")
                    }
                }

                then("isStrictChildDoc 防前缀陷阱 files 与 files2/x，且父目录必须是真父级") {
                    RimeDataPathPolicy.isStrictChildDoc(containment, docRoot, "files", "files/sub/a.yml") shouldBe true
                    RimeDataPathPolicy.isStrictChildDoc(containment, docRoot, "files", "files") shouldBe false
                    val files2Dir = File(docRoot, "files2").apply { mkdirs() }
                    File(files2Dir, "x").writeText("x")
                    RimeDataPathPolicy.isStrictChildDoc(containment, docRoot, "files", "files2/x") shouldBe false
                    RimeDataPathPolicy.isStrictChildDoc(containment, docRoot, "files", "files/../shared_prefs/secret.xml") shouldBe false
                }

                then("safeDisplayName 拒绝点穿越与路径分隔符") {
                    RimeDataPathPolicy.safeDisplayName("a.yml") shouldBe "a.yml"
                    for (bad in listOf("..", ".", "../evil", "a/b", "a\\b", "evil\u0000name", "")) {
                        shouldThrow<SecurityException> { RimeDataPathPolicy.safeDisplayName(bad) }
                    }
                }

                then("RimeDataProvider 源码全部文件入口经 RimeDataPathPolicy 校验且重命名保护根目录") {
                    val src = File("src/main/java/com/osfans/trime/provider/RimeDataProvider.kt").readText()
                    src shouldContain "RimeDataPathPolicy.safeResolveWithinRoot"
                    src shouldContain "RimeDataPathPolicy.safeDisplayName"
                    src shouldContain "RimeDataPathPolicy.checkCanonicalInside"
                    src shouldContain "isStrictChildDoc"
                    src shouldContain "Cannot rename root document itself"
                }
            } finally {
                sandbox.deleteRecursively()
            }
        }
    })
