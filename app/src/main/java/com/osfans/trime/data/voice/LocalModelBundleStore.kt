/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.data.voice

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.coroutineContext

object LocalModelBundleStore {
    private const val MAX_FILE_BYTES = 300_000_000L

    fun modelDir(context: Context, kind: LocalModelKind): File = AsrModelCatalog.modelDir(context, kind)

    fun inspect(context: Context, kind: LocalModelKind, verifyHash: Boolean = true): AsrModelStatus {
        val dir = modelDir(context, kind)
        return AsrModelCatalog.inspectDir(dir, AsrModelCatalog.bundle(kind).files, verifyHash)
    }

    fun statusSummary(kind: LocalModelKind, status: AsrModelStatus): String {
        val b = AsrModelCatalog.bundle(kind)
        return when (status) {
            is AsrModelStatus.Ready -> "就绪：${b.files.size} 个文件齐备且校验通过（${"%.1f".format(b.totalMiB)} MiB）"
            is AsrModelStatus.Missing -> "未下载或不完整（缺 ${status.missingNames.size}/${b.files.size} 个文件）"
            is AsrModelStatus.Corrupt -> "损坏/不完整：${status.reason}"
        }
    }

    /** Downloads to .part under app-private dir, verifies SHA-256 before atomic move, cleans partials on failure. */
    suspend fun downloadOfficial(context: Context, kind: LocalModelKind, progress: suspend (Float, String) -> Unit): Unit = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val b = AsrModelCatalog.bundle(kind)
        val dir = modelDir(app, kind).apply { mkdirs() }
        val partDir = File(File(app.filesDir, "asr-models/_download_part"), kind.wire).apply { mkdirs() }
        val total = b.totalBytes.coerceAtLeast(1L)
        var done = 0L
        try {
            for (spec in b.files) {
                val part = File(partDir, spec.fileName + ".part")
                if (part.exists()) part.delete()
                val target = File(dir, spec.fileName)
                val validExisting = target.isFile && target.length() == spec.sizeBytes &&
                    AsrModelCatalog.sha256Hex(target).equals(spec.sha256, ignoreCase = true)
                if (!validExisting) {
                    val url = URL(spec.downloadUrl)
                    val conn = url.openConnection() as HttpURLConnection
                    try {
                        conn.connectTimeout = 20_000
                        conn.readTimeout = 60_000
                        conn.instanceFollowRedirects = true
                        val code = conn.responseCode
                        if (code !in 200..299) throw IllegalStateException("下载 ${spec.fileName} HTTP $code")
                        var got = 0L
                        conn.inputStream.use { input ->
                            FileOutputStream(part).use { out ->
                                val buf = ByteArray(256 * 1024)
                                while (true) {
                                    coroutineContext.ensureActive()
                                    val n = input.read(buf)
                                    if (n < 0) break
                                    out.write(buf, 0, n)
                                    got += n
                                    if (got > MAX_FILE_BYTES || got > spec.sizeBytes * 2 + 4096L) {
                                        throw IllegalStateException("${spec.fileName} 下载字节超限，已中止")
                                    }
                                    progress((done + got).toFloat() / total, "下载 ${spec.fileName.take(14)} ${"%.0f".format((done + got) * 100.0 / total)}%")
                                }
                            }
                        }
                    } finally {
                        runCatching { conn.disconnect() }
                    }
                }
                val src = if (part.exists()) part else target
                if (!AsrModelCatalog.sha256Hex(src).equals(spec.sha256, ignoreCase = true)) {
                    part.delete()
                    throw IllegalStateException("${spec.fileName} SHA-256 不匹配，临时文件已删除")
                }
                if (part.exists()) {
                    if (target.exists() && !target.delete()) throw IllegalStateException("无法替换旧文件 ${spec.fileName}")
                    if (!part.renameTo(target)) {
                        part.copyTo(target, overwrite = true)
                        part.delete()
                    }
                }
                done += spec.sizeBytes
                progress(done.toFloat() / total, "已校验 ${spec.fileName}")
            }
            runCatching { partDir.delete() }
            val finalStatus = inspect(app, kind, verifyHash = true)
            if (finalStatus !is AsrModelStatus.Ready) throw IllegalStateException("入库后校验未通过：$finalStatus")
        } catch (e: Throwable) {
            partDir.listFiles()?.forEach { it.delete() }
            throw e
        }
    }
}
