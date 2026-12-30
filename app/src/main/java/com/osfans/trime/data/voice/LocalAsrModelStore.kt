/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.data.voice

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

object LocalAsrModelStore {
    private const val PREFS = "sherpa_model_store_state"
    private const val KEY_VERIFIED_PREFIX = "verified_sig_"
    private const val MAX_DOWNLOAD_BYTES = 400_000_000L

    fun modelDir(context: Context): File = File(File(context.filesDir, "asr-models"), SherpaModelSpec.MODEL_ID)

    fun targetFile(context: Context, name: String): File = File(modelDir(context), name)

    private fun signature(f: File): String = "${f.length()}:${f.lastModified()}"

    fun inspect(context: Context, verifyHash: Boolean = false): AsrModelStatus {
        val dir = modelDir(context)
        val missing = mutableListOf<String>()
        for (spec in SherpaModelSpec.FILES) {
            val f = File(dir, spec.fileName)
            if (!f.isFile) {
                missing.add(spec.fileName)
            } else if (f.length() != spec.sizeBytes) {
                return AsrModelStatus.Corrupt("${spec.fileName} 大小不符（${f.length()} != ${spec.sizeBytes}），文件不完整或被截断")
            }
        }
        if (missing.isNotEmpty()) return AsrModelStatus.Missing(missing)
        if (verifyHash) {
            val sp = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            for (spec in SherpaModelSpec.FILES) {
                val f = File(dir, spec.fileName)
                val sig = signature(f)
                val cached = sp.getString(KEY_VERIFIED_PREFIX + spec.fileName, null)
                if (cached != sig) {
                    val actual = sha256OfFile(f)
                    if (!actual.equals(spec.sha256, ignoreCase = true)) {
                        return AsrModelStatus.Corrupt("${spec.fileName} SHA-256 校验失败（期望 ${spec.sha256.take(12)}… 实际 ${actual.take(12)}…），请重新下载或导入")
                    }
                    sp.edit().putString(KEY_VERIFIED_PREFIX + spec.fileName, sig).apply()
                }
            }
        }
        return AsrModelStatus.Ready
    }

    fun markVerified(context: Context) {
        val sp = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val e = sp.edit()
        for (spec in SherpaModelSpec.FILES) {
            val f = targetFile(context, spec.fileName)
            if (f.isFile) e.putString(KEY_VERIFIED_PREFIX + spec.fileName, signature(f))
        }
        e.apply()
    }

    fun clearVerifiedCache(context: Context) {
        val sp = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val e = sp.edit()
        for (spec in SherpaModelSpec.FILES) e.remove(KEY_VERIFIED_PREFIX + spec.fileName)
        e.apply()
    }

    fun statusSummary(s: AsrModelStatus): String = when (s) {
        is AsrModelStatus.Ready -> "就绪：4/4 文件齐备且 SHA-256 匹配（共 ${"%.1f".format(SherpaModelSpec.TOTAL_BYTES / 1e6)} MB）"
        is AsrModelStatus.Missing -> if (s.missingNames.size == SherpaModelSpec.FILES.size) "未下载（私有目录为空）" else "不完整：缺少 ${s.missingNames.size} 个文件（${s.missingNames.joinToString(", ").take(40)}）"
        is AsrModelStatus.Corrupt -> "文件损坏/不完整：${s.reason}"
    }

    suspend fun downloadOfficial(context: Context, progress: suspend (Float, String) -> Unit): Unit = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val dir = modelDir(app).apply { mkdirs() }
        val partDir = File(app.filesDir, "asr-models/_download_part").apply { mkdirs() }
        val totalBytes = SherpaModelSpec.TOTAL_BYTES
        var doneBefore = 0L
        try {
            for (spec in SherpaModelSpec.FILES) {
                val partFile = File(partDir, spec.fileName + ".part")
                if (partFile.exists()) partFile.delete()
                val finalTarget = File(dir, spec.fileName)
                val already = finalTarget.isFile && finalTarget.length() == spec.sizeBytes && sha256OfFile(finalTarget).equals(spec.sha256, true)
                if (!already) {
                    val url = URL(spec.downloadUrl)
                    val conn = url.openConnection() as HttpURLConnection
                    try {
                        conn.connectTimeout = 20_000
                        conn.readTimeout = 60_000
                        conn.instanceFollowRedirects = true
                        val code = conn.responseCode
                        if (code !in 200..299) throw IllegalStateException("下载 ${spec.fileName} HTTP $code")
                        val len = conn.contentLengthLong.takeIf { it > 0 } ?: spec.sizeBytes
                        if (len > MAX_DOWNLOAD_BYTES) throw IllegalStateException("文件大小超出安全上限")
                        var downloaded = 0L
                        conn.inputStream.use { input ->
                            FileOutputStream(partFile).use { out ->
                                val buf = ByteArray(256 * 1024)
                                while (true) {
                                    coroutineContext.ensureActive()
                                    val n = input.read(buf)
                                    if (n < 0) break
                                    out.write(buf, 0, n)
                                    downloaded += n
                                    if (downloaded > MAX_DOWNLOAD_BYTES) throw IllegalStateException("下载字节数异常增大，已中止")
                                    progress((doneBefore + downloaded).toFloat() / totalBytes, "下载 ${spec.fileName.take(12)}… ${"%.0f".format((doneBefore + downloaded) * 100.0 / totalBytes)}%")
                                }
                            }
                        }
                    } finally {
                        runCatching { conn.disconnect() }
                    }
                }
                val actualSha = sha256OfFile(if (partFile.exists()) partFile else finalTarget)
                if (!actualSha.equals(spec.sha256, ignoreCase = true)) {
                    partFile.delete()
                    throw IllegalStateException("${spec.fileName} SHA-256 不匹配，已删除临时文件，未写入正式目录")
                }
                if (partFile.exists()) {
                    if (finalTarget.exists() && !finalTarget.delete()) throw IllegalStateException("无法替换旧文件 ${spec.fileName}")
                    if (!partFile.renameTo(finalTarget)) {
                        partFile.copyTo(finalTarget, overwrite = true)
                        partFile.delete()
                    }
                }
                doneBefore += spec.sizeBytes
                progress(doneBefore.toFloat() / totalBytes, "已校验 ${spec.fileName}")
            }
            markVerified(app)
            runCatching { partDir.delete() }
        } catch (e: Throwable) {
            partDir.listFiles()?.forEach { it.delete() }
            throw e
        }
    }

    suspend fun importFromTree(context: Context, treeUri: Uri, progress: suspend (Float, String) -> Unit): Unit = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val resolver = app.contentResolver
        val rootId = DocumentsContract.getTreeDocumentId(treeUri)
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, rootId)
        val found = mutableMapOf<String, String>()
        resolver.query(childrenUri, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c ->
            val idIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            while (c.moveToNext()) {
                val id = c.getString(idIdx)
                val name = c.getString(nameIdx)
                if (id != null && name != null && SherpaModelSpec.isSafeModelFileName(name)) found[name] = id
            }
        }
        val missing = SherpaModelSpec.FILES.map { it.fileName } - found.keys
        if (missing.isNotEmpty()) throw IllegalStateException("所选文件夹缺少模型文件：${missing.joinToString()}")

        val dir = modelDir(app).apply { mkdirs() }
        val partDir = File(app.filesDir, "asr-models/_import_part").apply { mkdirs() }
        val total = SherpaModelSpec.TOTAL_BYTES
        var done = 0L
        try {
            for (spec in SherpaModelSpec.FILES) {
                val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, found[spec.fileName]!!)
                val part = File(partDir, spec.fileName + ".part")
                if (part.exists()) part.delete()
                var copied = 0L
                val input = resolver.openInputStream(docUri) ?: throw IllegalStateException("无法读取 ${spec.fileName}")
                input.use { ins ->
                    FileOutputStream(part).use { out ->
                        val buf = ByteArray(256 * 1024)
                        while (true) {
                            coroutineContext.ensureActive()
                            val n = ins.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            copied += n
                            if (copied > MAX_DOWNLOAD_BYTES) throw IllegalStateException("导入文件过大，已中止")
                            progress((done + copied).toFloat() / total, "导入 ${spec.fileName}…")
                        }
                    }
                }
                if (copied != spec.sizeBytes) {
                    part.delete()
                    throw IllegalStateException("${spec.fileName} 大小 $copied 与期望 ${spec.sizeBytes} 不符，已跳过未写入")
                }
                if (!sha256OfFile(part).equals(spec.sha256, true)) {
                    part.delete()
                    throw IllegalStateException("${spec.fileName} SHA-256 校验失败，文件已拒绝导入")
                }
                val target = File(dir, spec.fileName)
                if (target.exists()) target.delete()
                if (!part.renameTo(target)) {
                    part.copyTo(target, overwrite = true)
                    part.delete()
                }
                done += spec.sizeBytes
                progress(done.toFloat() / total, "已导入并校验 ${spec.fileName}")
            }
            markVerified(app)
            runCatching { partDir.delete() }
        } catch (e: Throwable) {
            partDir.listFiles()?.forEach { it.delete() }
            throw e
        }
    }

    fun sha256OfFile(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        FileInputStream(f).use { input ->
            val buf = ByteArray(1024 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
