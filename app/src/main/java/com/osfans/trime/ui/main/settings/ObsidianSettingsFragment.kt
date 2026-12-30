/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ui.main.settings

import android.os.Bundle
import android.provider.DocumentsContract
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import androidx.preference.EditTextPreference
import androidx.preference.Preference
import androidx.preference.SwitchPreference
import com.osfans.trime.R
import com.osfans.trime.data.obsidian.ObsidianRelativePath
import com.osfans.trime.data.obsidian.ObsidianRules
import com.osfans.trime.data.obsidian.TodoRuntime
import com.osfans.trime.data.prefs.AppPrefs
import com.osfans.trime.ui.common.PaddingPreferenceFragment
import io.github.whiredplanck.storageaccess.StorageAccess
import kotlinx.coroutines.launch

class ObsidianSettingsFragment : PaddingPreferenceFragment() {
    private val storageAccess = StorageAccess(this)
    private lateinit var vaultPreference: Preference
    private lateinit var authStatusPreference: Preference
    private lateinit var inboxPreference: EditTextPreference
    private lateinit var dailyPreference: EditTextPreference

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        val ctx = preferenceManager.context
        preferenceScreen = preferenceManager.createPreferenceScreen(ctx).apply {
            isIconSpaceReserved = false

            vaultPreference = Preference(ctx).apply {
                key = "obsidian_vault_tree"
                isIconSpaceReserved = false
                setTitle(R.string.obsidian_vault_tree)
                setOnPreferenceClickListener {
                    lifecycleScope.launch {
                        val documentsRoot = DocumentsContract.buildDocumentUri(
                            "com.android.externalstorage.documents",
                            "primary:Documents",
                        )
                        val picked = storageAccess.pickDirectory(initialUri = documentsRoot)
                        if (picked != null) {
                            val prefs = AppPrefs.defaultInstance().obsidian
                            prefs.treeUri.setValue(picked.uri.toString())
                            refreshPrefsUi()
                            TodoRuntime.refresh()
                        } else {
                            refreshPrefsUi()
                        }
                    }
                    true
                }
            }
            addPreference(vaultPreference)

            inboxPreference = EditTextPreference(ctx).apply {
                key = AppPrefs.Obsidian.INBOX_FILE
                isIconSpaceReserved = false
                setTitle(R.string.obsidian_inbox_file)
                setDialogTitle(R.string.obsidian_inbox_file)
                setDialogMessage(R.string.obsidian_path_dialog_hint)
                setDefaultValue(AppPrefs.Obsidian.DEFAULT_INBOX_FILE)
                setOnPreferenceChangeListener { _, newValue ->
                    val raw = (newValue as? String).orEmpty().trim()
                    try {
                        ObsidianRelativePath.resolveRelativePath(raw)
                        summary = buildPathSummary(raw)
                        lifecycleScope.launch { TodoRuntime.refresh(updateStatus = false) }
                        true
                    } catch (e: Exception) {
                        Toast.makeText(ctx, e.message ?: "路径不合法", Toast.LENGTH_LONG).show()
                        false
                    }
                }
            }
            addPreference(inboxPreference)

            dailyPreference = EditTextPreference(ctx).apply {
                key = AppPrefs.Obsidian.DAILY_FILE
                isIconSpaceReserved = false
                setTitle(R.string.obsidian_daily_file)
                setDialogTitle(R.string.obsidian_daily_file)
                setDialogMessage(R.string.obsidian_path_dialog_hint)
                setDefaultValue(AppPrefs.Obsidian.DEFAULT_DAILY_FILE)
                setOnPreferenceChangeListener { _, newValue ->
                    val raw = (newValue as? String).orEmpty().trim()
                    try {
                        ObsidianRelativePath.resolveRelativePath(raw)
                        summary = buildPathSummary(raw)
                        lifecycleScope.launch { TodoRuntime.refresh(updateStatus = false) }
                        true
                    } catch (e: Exception) {
                        Toast.makeText(ctx, e.message ?: "路径不合法", Toast.LENGTH_LONG).show()
                        false
                    }
                }
            }
            addPreference(dailyPreference)

            authStatusPreference = Preference(ctx).apply {
                key = "obsidian_auth_status"
                isIconSpaceReserved = false
                isSelectable = false
                setTitle(R.string.obsidian_auth_status)
            }
            addPreference(authStatusPreference)

            listOf(
                Triple(ObsidianRules.MARQUEE_SHOW_STATUS, R.string.obsidian_marquee_show_status, true),
                Triple(ObsidianRules.MARQUEE_SHOW_OPEN, R.string.obsidian_marquee_show_open, true),
                Triple(ObsidianRules.MARQUEE_SHOW_DONE, R.string.obsidian_marquee_show_done, false),
            ).forEach { (key, titleRes, defaultVal) ->
                addPreference(
                    SwitchPreference(ctx).apply {
                        this.key = key
                        isIconSpaceReserved = false
                        setTitle(titleRes)
                        setDefaultValue(defaultVal)
                        setOnPreferenceChangeListener { _, _ ->
                            lifecycleScope.launch { TodoRuntime.refresh(updateStatus = false) }
                            true
                        }
                    },
                )
            }
        }
        refreshPrefsUi()
    }

    override fun onResume() {
        super.onResume()
        if (::vaultPreference.isInitialized) refreshPrefsUi()
    }

    private fun buildPathSummary(raw: String): String = try {
        val resolved = ObsidianRelativePath.resolveRelativePath(raw)
        getString(R.string.obsidian_path_summary_format, raw.ifBlank { "(空)" }, resolved)
    } catch (e: Exception) {
        e.message ?: "路径不合法"
    }

    private fun refreshPrefsUi() {
        val prefs = AppPrefs.defaultInstance().obsidian
        inboxPreference.summary = buildPathSummary(prefs.inboxFile.getValue())
        dailyPreference.summary = buildPathSummary(prefs.dailyFile.getValue())
        val raw = prefs.treeUri.getValue()
        if (raw.isBlank()) {
            vaultPreference.summary = getString(R.string.obsidian_vault_empty_summary)
            authStatusPreference.summary = getString(R.string.obsidian_auth_none_summary)
        } else {
            vaultPreference.summary = raw
            val tree = android.net.Uri.parse(raw)
            val perm = requireContext().contentResolver.persistedUriPermissions.firstOrNull { it.uri == tree }
            val r = perm?.isReadPermission == true
            val w = perm?.isWritePermission == true
            authStatusPreference.summary = getString(
                R.string.obsidian_auth_flags_summary,
                if (r) "支持" else "无",
                if (w) "支持" else "无",
            )
        }
    }
}
