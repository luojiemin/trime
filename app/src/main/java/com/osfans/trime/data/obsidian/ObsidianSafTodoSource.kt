/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.data.obsidian

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import com.osfans.trime.data.prefs.AppPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * SAF-backed Obsidian store. Uses only the user-picked persisted tree URI and resolves every file
 * inside that tree via DocumentsContract child queries / createDocument. Root-level .md scan is
 * non-recursive (up to MAX_FILES_PER_PASS files); the configured Inbox is additionally always read
 * and can live in subfolders. Parent folders are created on save only (never during list()).
 */
class ObsidianSafTodoSource(
    private val resolver: ContentResolver,
    private val prefs: AppPrefs.Obsidian,
) : TodoSource {
    private val mutex: Mutex get() = sharedMutex

    private data class ChildDoc(
        val documentId: String,
        val uri: Uri,
        val name: String,
        val isDir: Boolean,
    )

    private fun requireTreeUri(): Uri {
        val raw = prefs.treeUri.getValue()
        if (raw.isBlank()) throw ObsidianVaultException("尚未选择 Vault，请在主界面「Obsidian / 待办」中选择目录")
        return Uri.parse(raw)
    }

    fun isTreeAuthorized(): Boolean {
        val raw = prefs.treeUri.getValue()
        if (raw.isBlank()) return false
        val tree = Uri.parse(raw)
        return resolver.persistedUriPermissions.any { perm ->
            perm.uri == tree && perm.isReadPermission && perm.isWritePermission
        }
    }

    private fun requireAuthorizedTree(): Uri {
        val tree = requireTreeUri()
        if (!isTreeAuthorized()) {
            throw ObsidianVaultException("Vault 持久授权不可用，请重新选择 Vault 目录")
        }
        return tree
    }

    fun resolvedInboxPath(): String = try {
        ObsidianRelativePath.resolveRelativePath(prefs.inboxFile.getValue().ifBlank { ObsidianRelativePath.DEFAULT_INBOX_TEMPLATE })
    } catch (e: ObsidianPathException) {
        throw ObsidianVaultException("Inbox 路径无效：${e.message}")
    }

    fun resolvedDailyPath(timeMillis: Long = System.currentTimeMillis()): String = try {
        ObsidianRelativePath.resolveRelativePath(prefs.dailyFile.getValue().ifBlank { ObsidianRelativePath.DEFAULT_DAILY_TEMPLATE }, timeMillis)
    } catch (e: ObsidianPathException) {
        throw ObsidianVaultException("日记路径无效：${e.message}")
    }

    private fun docUri(tree: Uri, documentId: String): Uri = DocumentsContract.buildDocumentUriUsingTree(tree, documentId)

    private fun queryChildren(tree: Uri, parentDocId: String): List<ChildDoc> {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentDocId)
        val docs = mutableListOf<ChildDoc>()
        resolver.query(
            childrenUri,
            arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE),
            null,
            null,
            null,
        )?.use { cursor ->
            val idIdx = cursor.getColumnIndex(Document.COLUMN_DOCUMENT_ID)
            val nameIdx = cursor.getColumnIndex(Document.COLUMN_DISPLAY_NAME)
            val mimeIdx = cursor.getColumnIndex(Document.COLUMN_MIME_TYPE)
            while (cursor.moveToNext()) {
                val docId = cursor.getString(idIdx) ?: continue
                val name = cursor.getString(nameIdx) ?: continue
                val mime = cursor.getString(mimeIdx)
                docs.add(ChildDoc(docId, docUri(tree, docId), name, mime == Document.MIME_TYPE_DIR))
            }
        }
        return docs
    }

    private fun listRootMarkdownDocs(tree: Uri): List<ChildDoc> = queryChildren(tree, DocumentsContract.getTreeDocumentId(tree))
        .filter { !it.isDir && it.name.endsWith(".md", ignoreCase = true) }
        .sortedBy { it.name }

    /** Pure read walk: never creates folders or files. Case-insensitive to match Android SAF/FUSE and prevent snapshot bypass. */
    private fun findExistingDocument(tree: Uri, relPath: String): ChildDoc? {
        val segments = relPath.split("/")
        var currentDocId = DocumentsContract.getTreeDocumentId(tree)
        for ((index, seg) in segments.withIndex()) {
            val isLast = index == segments.lastIndex
            val children = queryChildren(tree, currentDocId)
            val child = matchChildSegment(children, seg, expectDir = !isLast) ?: return null
            if (!isLast) {
                currentDocId = child.documentId
            } else {
                return child
            }
        }
        return null
    }

    private fun findOrCreateDocument(tree: Uri, relPath: String): ChildDoc {
        val segments = relPath.split("/")
        var currentDocId = DocumentsContract.getTreeDocumentId(tree)
        for ((index, seg) in segments.withIndex()) {
            val isLast = index == segments.lastIndex
            val parentDocUri = docUri(tree, currentDocId)
            val children = queryChildren(tree, currentDocId)
            if (!isLast) {
                val existing = children.firstOrNull { it.name == seg }
                    ?: children.firstOrNull { it.name.equals(seg, ignoreCase = true) }
                if (existing != null) {
                    if (!existing.isDir) throw ObsidianVaultException("路径中的「$seg」不是文件夹")
                    currentDocId = existing.documentId
                } else {
                    val created = DocumentsContract.createDocument(resolver, parentDocUri, Document.MIME_TYPE_DIR, seg)
                        ?: throw ObsidianVaultException("创建子目录 $seg 失败")
                    val newId = DocumentsContract.getDocumentId(created)
                    currentDocId = newId
                }
            } else {
                val existingFile = matchChildSegment(children, seg, expectDir = false)
                if (existingFile != null) return existingFile
                val created = DocumentsContract.createDocument(resolver, parentDocUri, "text/markdown", seg)
                    ?: throw ObsidianVaultException("创建文件 $seg 失败")
                val newId = DocumentsContract.getDocumentId(created)
                return ChildDoc(newId, docUri(tree, newId), seg, false)
            }
        }
        throw ObsidianVaultException("无效文件路径")
    }

    private fun readText(uri: Uri): String {
        val input = resolver.openInputStream(uri) ?: throw ObsidianVaultException("无法读取文件流")
        return input.bufferedReader(Charsets.UTF_8).use { reader ->
            val out = StringBuilder()
            val buf = CharArray(8192)
            var n = reader.read(buf)
            while (n >= 0) {
                if (out.length + n > MAX_READ_CHARS) {
                    throw ObsidianVaultException("文件超过 1MB 安全上限（>$MAX_READ_CHARS 字符），拒绝读写以防截断丢失内容")
                }
                out.append(buf, 0, n)
                n = reader.read(buf)
            }
            out.toString()
        }
    }

    private fun writeText(uri: Uri, text: String) {
        val out = resolver.openOutputStream(uri, "wt") ?: throw ObsidianVaultException("无法以覆盖模式写入文件")
        out.bufferedWriter(Charsets.UTF_8).use { writer ->
            writer.write(text)
            writer.flush()
        }
    }

    private fun documentsInReadOrder(tree: Uri): List<ChildDoc> {
        val rootDocs = listRootMarkdownDocs(tree).take(MAX_FILES_PER_PASS)
        val inboxRel = resolvedInboxPath()
        val inboxDoc = findExistingDocument(tree, inboxRel)
        val allCandidates = mutableListOf<ChildDoc>()
        if (inboxDoc != null) allCandidates.add(inboxDoc)
        allCandidates.addAll(rootDocs.filter { it.documentId != inboxDoc?.documentId })
        val byId = allCandidates.associateBy { it.documentId }
        val orderedIds = ObsidianRelativePath.mergeInboxAndRootIds(inboxDoc?.documentId, rootDocs.map { it.documentId })
        return orderedIds.mapNotNull { byId[it] }
    }

    override suspend fun list(): List<TodoItem> = mutex.withLock {
        withContext(Dispatchers.IO) {
            val tree = requireAuthorizedTree()
            val docs = documentsInReadOrder(tree)
            val result = mutableListOf<TodoItem>()
            for (doc in docs) {
                val content = runCatching { readText(doc.uri) }.getOrNull() ?: continue
                result.addAll(MarkdownTodoParser.parse(doc.name, doc.documentId, content))
            }
            result
        }
    }

    override suspend fun toggle(item: TodoItem): Boolean = mutex.withLock {
        withContext(Dispatchers.IO) {
            val tree = requireAuthorizedTree()
            val rootDocs = listRootMarkdownDocs(tree)
            val inboxDoc = findExistingDocument(tree, resolvedInboxPath())
            val allowed = (if (inboxDoc != null) listOf(inboxDoc) else emptyList()) + rootDocs.filter { it.documentId != inboxDoc?.documentId }
            val targetDoc = allowed.firstOrNull { it.documentId == item.documentId }
                ?: throw ObsidianVaultException("目标文件不在当前已授权 Vault 允许范围内")
            val current = readText(targetDoc.uri)
            val updated = MarkdownTodoParser.toggle(current, item)
                ?: throw ObsidianVaultException("原待办行已在外部变动，未写入")
            if (updated != current) writeText(targetDoc.uri, updated)
            true
        }
    }

    suspend fun addTodo(text: String): String = mutex.withLock {
        withContext(Dispatchers.IO) {
            val clean = cleanSingleLine(text, "待办内容为空")
            val relPath = resolvedInboxPath()
            val tree = requireAuthorizedTree()
            val doc = findOrCreateDocument(tree, relPath)
            val current = runCatching { readText(doc.uri) }.getOrDefault("")
            val updated = MarkdownTodoParser.appendRawLine(current, "- [ ] $clean")
                ?: throw ObsidianVaultException("待办内容为空")
            if (updated != current) writeText(doc.uri, updated)
            relPath
        }
    }

    suspend fun saveDailyNote(text: String): String = mutex.withLock {
        withContext(Dispatchers.IO) {
            val clean = cleanSingleLine(text, "保存内容为空")
            val relPath = resolvedDailyPath()
            val tree = requireAuthorizedTree()
            val doc = findOrCreateDocument(tree, relPath)
            val current = runCatching { readText(doc.uri) }.getOrDefault("")
            val updated = MarkdownTodoParser.appendRawLine(current, "- $clean")
                ?: throw ObsidianVaultException("保存内容为空")
            if (updated != current) writeText(doc.uri, updated)
            relPath
        }
    }

    override suspend fun add(text: String): Boolean {
        addTodo(text)
        return true
    }

    fun selectedTreeUriString(): String = prefs.treeUri.getValue()

    /** Pure SAF read for preview: never creates folders or files. Pair.first = file exists. */
    suspend fun readRelativeForPreview(relPath: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val tree = requireAuthorizedTree()
        val canonical = try {
            ObsidianRelativePath.resolveRelativePath(relPath, expandDate = false)
        } catch (e: ObsidianPathException) {
            throw ObsidianVaultException("相对路径不安全：${e.message}")
        }
        if (!canonical.endsWith(".md", ignoreCase = true)) throw ObsidianVaultException("仅允许读取 Markdown（.md）文件")
        val doc = findExistingDocument(tree, canonical) ?: return@withContext false to ""
        true to readText(doc.uri)
    }

    /** Snapshot-checked write of a user-confirmed plan. Refuses any external change since preview. */
    suspend fun writePlannedAfterText(plan: ObsidianAiToolPlan.Plan): Unit = mutex.withLock {
        withContext(Dispatchers.IO) {
            if (plan.vaultTreeUri != prefs.treeUri.getValue()) throw ObsidianVaultException("目标 Vault 已变化，拒绝写入")
            val tree = requireAuthorizedTree()
            val canonical = try {
                ObsidianRelativePath.resolveRelativePath(plan.relativePath, expandDate = false)
            } catch (e: ObsidianPathException) {
                throw ObsidianVaultException("相对路径不安全：${e.message}")
            }
            if (canonical != plan.relativePath || !canonical.endsWith(".md", ignoreCase = true)) {
                throw ObsidianVaultException("计划相对路径非规范 .md 路径，拒绝写入")
            }
            val existing = findExistingDocument(tree, canonical)
            val targetDoc = if (plan.fileExisted) {
                if (existing == null || readText(existing.uri) != plan.beforeText) {
                    throw ObsidianVaultException("文件快照自预览后已变化或被删除，拒绝写入（请重新预览）")
                }
                existing
            } else {
                if (existing != null) {
                    throw ObsidianVaultException("目标文件在预览后被外部创建，快照已变化，拒绝覆盖")
                }
                findOrCreateDocument(tree, canonical)
            }
            writeText(targetDoc.uri, plan.afterText)
        }
    }

    private fun cleanSingleLine(text: String, emptyMessage: String): String {
        val clean = text.replace(Regex("\\s*[\\r\\n]+\\s*"), " ").trim()
        if (clean.isEmpty()) throw ObsidianVaultException(emptyMessage)
        return clean
    }

    companion object {
        private const val MAX_FILES_PER_PASS = 30
        private const val MAX_READ_CHARS = 1_000_000
        internal val sharedMutex = Mutex()

        internal fun <T> matchNameCaseInsensitive(
            entries: List<T>,
            targetName: String,
            nameOf: (T) -> String,
            isDirOf: (T) -> Boolean,
            expectDir: Boolean,
        ): T? = entries.firstOrNull { isDirOf(it) == expectDir && nameOf(it) == targetName }
            ?: entries.firstOrNull { isDirOf(it) == expectDir && nameOf(it).equals(targetName, ignoreCase = true) }

        private fun matchChildSegment(children: List<ChildDoc>, segment: String, expectDir: Boolean): ChildDoc? = matchNameCaseInsensitive(children, segment, { it.name }, { it.isDir }, expectDir)
    }
}
