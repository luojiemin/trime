/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.provider

import java.io.File

/** Pure canonical-path containment policy for DocumentsProvider document IDs and display names. */
object RimeDataPathPolicy {
    private fun isInsideOrEqual(baseCanon: File, targetCanon: File): Boolean {
        val b = baseCanon.path
        val t = targetCanon.path
        return t == b || t.startsWith(b + File.separator)
    }

    /** Resolves docId relative to docIdRootDir and requires canonical result inside containmentBase (usually external files dir). */
    fun safeResolveWithinRoot(docIdRootDir: File, containmentBase: File, docId: String): File {
        if (docId.isBlank() || docId.contains('\u0000')) throw SecurityException("Invalid document ID")
        val resolved = try {
            File(docIdRootDir, docId).canonicalFile
        } catch (e: Exception) {
            throw SecurityException("Cannot canonicalize document path")
        }
        if (!isInsideOrEqual(containmentBase.canonicalFile, resolved)) {
            throw SecurityException("Document path escapes root containment")
        }
        return resolved
    }

    /** Checks an existing or new candidate File stays inside containmentBase after canonicalization (resolves .. and symlinks). */
    fun checkCanonicalInside(containmentBase: File, target: File): File {
        val resolved = try {
            target.canonicalFile
        } catch (e: Exception) {
            throw SecurityException("Cannot canonicalize target path")
        }
        if (!isInsideOrEqual(containmentBase.canonicalFile, resolved)) {
            throw SecurityException("Target path escapes root containment")
        }
        return target
    }

    fun safeDisplayName(displayName: String): String {
        if (displayName.isBlank() || displayName == "." || displayName == ".." ||
            displayName.contains('/') || displayName.contains('\\') || displayName.contains('\u0000') ||
            displayName.any { it.isISOControl() }
        ) {
            throw SecurityException("Unsafe document display name")
        }
        return displayName
    }

    fun isStrictChildDoc(containmentBase: File, docIdRootDir: File, parentDocId: String, childDocId: String): Boolean = try {
        val parent = safeResolveWithinRoot(docIdRootDir, containmentBase, parentDocId)
        val child = safeResolveWithinRoot(docIdRootDir, containmentBase, childDocId)
        child.path.startsWith(parent.path.trimEnd(File.separatorChar) + File.separator) &&
            child.path != parent.path
    } catch (_: SecurityException) {
        false
    }
}
