/*
 * SPDX-FileCopyrightText: 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.gates

import com.osfans.trime.ime.ai.KimiStreamEvent
import com.osfans.trime.ime.ai.provider.AiChatProvider
import com.osfans.trime.ime.ai.provider.AiChatRequest
import com.osfans.trime.ime.ai.provider.AiProviderId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

fun gateTempDir(prefix: String): java.io.File = Files.createTempDirectory(prefix).toFile()

fun readMainSource(relativeToJava: String): String = java.io.File("src/main/$relativeToJava").readText(Charsets.UTF_8)

fun listMainSourceFiles(dir: java.io.File = java.io.File("src/main")): List<java.io.File> = dir.walkTopDown().filter { it.isFile && (it.extension == "kt" || it.extension == "xml") }.toList()

open class FakeGateHttpConnection(
    url: URL,
    private val code: Int = 200,
    private val body: String = "",
    private val errBody: String = "",
) : HttpURLConnection(url) {
    private var followFlag: Boolean = true
    val disconnected = AtomicInteger(0)
    val headersSeen = linkedMapOf<String, String>()

    override fun setInstanceFollowRedirects(followRedirects: Boolean) {
        followFlag = followRedirects
        super.setInstanceFollowRedirects(followRedirects)
    }

    override fun getInstanceFollowRedirects(): Boolean = followFlag

    override fun getResponseCode(): Int = code

    override fun getInputStream(): InputStream = ByteArrayInputStream(body.toByteArray(Charsets.UTF_8))

    override fun getErrorStream(): InputStream = ByteArrayInputStream(errBody.toByteArray(Charsets.UTF_8))

    override fun getOutputStream(): OutputStream = ByteArrayOutputStream()

    override fun setRequestProperty(key: String?, value: String?) {
        if (key != null && value != null) headersSeen[key] = value
    }

    override fun connect() {}

    override fun disconnect() {
        disconnected.incrementAndGet()
    }

    override fun usingProxy(): Boolean = false
}

class CountingFakeProvider(
    override val id: AiProviderId = AiProviderId.KIMI,
    private val events: List<KimiStreamEvent> = emptyList(),
) : AiChatProvider {
    val calls = AtomicInteger(0)

    override fun streamChat(baseUrl: String, apiKey: String, request: AiChatRequest): Flow<KimiStreamEvent> {
        calls.incrementAndGet()
        return flowOf(*events.toTypedArray())
    }
}
