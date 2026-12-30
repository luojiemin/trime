/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ui.main.settings

import android.content.Intent
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import androidx.preference.ListPreference
import androidx.preference.Preference
import com.osfans.trime.R
import com.osfans.trime.data.prefs.AppPrefs
import com.osfans.trime.data.voice.AsrModelStatus
import com.osfans.trime.data.voice.LocalAsrModelStore
import com.osfans.trime.data.voice.LocalModelBundleStore
import com.osfans.trime.data.voice.LocalModelKind
import com.osfans.trime.data.voice.SherpaFileBenchmark
import com.osfans.trime.data.voice.SherpaModelSpec
import com.osfans.trime.data.voice.VoiceLanguageMode
import com.osfans.trime.data.voice.VoiceRecognitionSpec
import com.osfans.trime.data.voice.VoiceTextCleanup
import com.osfans.trime.ui.common.PaddingPreferenceFragment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class VoiceSettingsFragment : PaddingPreferenceFragment() {
    private lateinit var enginePreference: ListPreference
    private lateinit var languagePreference: ListPreference
    private lateinit var requestSummaryPreference: Preference
    private lateinit var modelStatusPreference: Preference
    private lateinit var downloadModelPreference: Preference
    private lateinit var importModelPreference: Preference
    private lateinit var verifyModelPreference: Preference
    private lateinit var benchPreference: Preference

    private var busyModelTask = false

    private val importTreeLauncher = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) return@registerForActivityResult
        runCatching {
            requireContext().contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runModelTask("正在从所选目录导入模型…") { progress ->
            LocalAsrModelStore.importFromTree(requireContext(), uri, progress)
        }
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        val ctx = preferenceManager.context
        preferenceScreen = preferenceManager.createPreferenceScreen(ctx).apply {
            isIconSpaceReserved = false

            enginePreference = ListPreference(ctx).apply {
                key = AppPrefs.Voice.ENGINE
                isIconSpaceReserved = false
                title = "语音识别引擎"
                entries = arrayOf("系统识别服务（SpeechRecognizer）", "本地离线识别（sherpa-onnx）")
                entryValues = arrayOf(AppPrefs.Voice.ENGINE_SYSTEM, AppPrefs.Voice.ENGINE_SHERPA)
                setDefaultValue(AppPrefs.Voice.DEFAULT_ENGINE)
                summaryProvider = ListPreference.SimpleSummaryProvider.getInstance()
                setOnPreferenceChangeListener { _, _ ->
                    view?.post { refreshStatusSummaries() }
                    true
                }
            }
            addPreference(enginePreference)

            addPreference(
                Preference(ctx).apply {
                    key = "voice_engine_rationale"
                    isIconSpaceReserved = false
                    title = "引擎方案说明"
                    summary = "默认系统识别免下载模型、占用存储小且系统兼容；本地离线识别（sherpa-onnx 流式 bilingual Zipformer int8，约 199.1 MB）适合离线无网与隐私需求。"
                    isSelectable = false
                },
            )

            addPreference(
                ListPreference(ctx).apply {
                    key = AppPrefs.Voice.AI_FORMAT
                    isIconSpaceReserved = false
                    title = "语音结果 AI 整理"
                    entries = arrayOf("关闭", "轻度整理（默认）")
                    entryValues = arrayOf(VoiceTextCleanup.OFF, VoiceTextCleanup.LIGHT)
                    setDefaultValue(AppPrefs.Voice.DEFAULT_AI_FORMAT)
                    summaryProvider = ListPreference.SimpleSummaryProvider.getInstance()
                    dialogMessage = "仅把识别文字交给当前 AI 提供方整理标点与分段，不上传音频；失败、超时或未配置 Key 时直接上屏原始结果。"
                },
            )

            addPreference(
                ListPreference(ctx).apply {
                    key = AppPrefs.Voice.LOCAL_MODEL
                    isIconSpaceReserved = false
                    title = "本地离线模型选择（引擎选本地时生效）"
                    entries = LocalModelKind.entries.map { it.label }.toTypedArray()
                    entryValues = LocalModelKind.entries.map { it.wire }.toTypedArray()
                    setDefaultValue(AppPrefs.Voice.DEFAULT_LOCAL_MODEL)
                    summaryProvider = ListPreference.SimpleSummaryProvider.getInstance()
                },
            )

            addPreference(
                Preference(ctx).apply {
                    key = "download_selected_local_model"
                    isIconSpaceReserved = false
                    title = "下载所选本地模型到应用私有目录"
                    val selKind = LocalModelKind.fromWire(AppPrefs.defaultInstance().voice.localModel.getValue())
                    summary = LocalModelBundleStore.statusSummary(selKind, LocalModelBundleStore.inspect(requireContext(), selKind, verifyHash = false))
                    setOnPreferenceClickListener {
                        val k = LocalModelKind.fromWire(AppPrefs.defaultInstance().voice.localModel.getValue())
                        isEnabled = false
                        summary = "开始下载并逐文件 SHA-256 校验…"
                        lifecycleScope.launch {
                            try {
                                LocalModelBundleStore.downloadOfficial(requireContext(), k) { p, msg ->
                                    view?.post { summary = "$msg (${(p * 100).toInt()}%)" }
                                }
                                view?.post {
                                    summary = "下载完成：" + LocalModelBundleStore.statusSummary(k, LocalModelBundleStore.inspect(requireContext(), k, verifyHash = true))
                                    isEnabled = true
                                }
                            } catch (e: Exception) {
                                view?.post {
                                    summary = "下载失败（已清理临时文件）：${e.message}"
                                    isEnabled = true
                                }
                            }
                        }
                        true
                    }
                },
            )

            languagePreference = ListPreference(ctx).apply {
                key = "voice_language"
                isIconSpaceReserved = false
                setTitle(R.string.voice_language)
                entries = arrayOf(
                    getString(R.string.voice_language_zh_en),
                    getString(R.string.voice_language_zh),
                    getString(R.string.voice_language_en),
                )
                entryValues = VoiceLanguageMode.entries.map { it.wire }.toTypedArray()
                setDefaultValue(VoiceLanguageMode.DEFAULT_WIRE)
                summaryProvider = ListPreference.SimpleSummaryProvider.getInstance()
                setOnPreferenceChangeListener { _, newValue ->
                    updateRequestSummary(VoiceLanguageMode.fromWire(newValue as? String))
                    true
                }
            }
            addPreference(languagePreference)

            requestSummaryPreference = Preference(ctx).apply {
                key = "voice_request_summary"
                isIconSpaceReserved = false
                isSelectable = false
                setTitle(R.string.voice_request_summary)
            }
            addPreference(requestSummaryPreference)

            modelStatusPreference = Preference(ctx).apply {
                key = "sherpa_model_status"
                isIconSpaceReserved = false
                isSelectable = false
                title = "本地模型状态（流式中英 Zipformer int8）"
            }
            addPreference(modelStatusPreference)

            downloadModelPreference = Preference(ctx).apply {
                key = "sherpa_model_download"
                isIconSpaceReserved = false
                title = "下载本地模型到应用私有目录"
                setOnPreferenceClickListener {
                    if (!busyModelTask) {
                        runModelTask("正在下载官方模型…") { progress ->
                            LocalAsrModelStore.downloadOfficial(requireContext(), progress)
                        }
                    }
                    true
                }
            }
            addPreference(downloadModelPreference)

            importModelPreference = Preference(ctx).apply {
                key = "sherpa_model_import"
                isIconSpaceReserved = false
                title = "从本地文件夹导入模型（SAF 目录选择）"
                setOnPreferenceClickListener {
                    if (!busyModelTask) importTreeLauncher.launch(null)
                    true
                }
            }
            addPreference(importModelPreference)

            verifyModelPreference = Preference(ctx).apply {
                key = "sherpa_model_verify"
                isIconSpaceReserved = false
                title = "重新校验本地模型 SHA-256"
                setOnPreferenceClickListener {
                    if (!busyModelTask) {
                        runModelTask("正在重新计算 SHA-256…") { _ ->
                            withContext(Dispatchers.IO) {
                                LocalAsrModelStore.clearVerifiedCache(requireContext())
                                val st = LocalAsrModelStore.inspect(requireContext(), verifyHash = true)
                                if (st !is AsrModelStatus.Ready) throw IllegalStateException(LocalAsrModelStore.statusSummary(st))
                            }
                        }
                    }
                    true
                }
            }
            addPreference(verifyModelPreference)

            benchPreference = Preference(ctx).apply {
                key = "sherpa_bench_run"
                isIconSpaceReserved = false
                title = "运行本地模型音频文件基准测试"
                setOnPreferenceClickListener {
                    if (!busyModelTask) {
                        runModelTask("正在运行音频基准测试…", isBench = true) { progress ->
                            withContext(Dispatchers.Main) {
                                val msg = SherpaFileBenchmark.run(requireContext(), progress)
                                benchPreference.summary = "$msg\n目录：${SherpaFileBenchmark.benchDir(requireContext()).absolutePath}"
                            }
                        }
                    }
                    true
                }
            }
            addPreference(benchPreference)
        }
        updateRequestSummary(VoiceLanguageMode.fromWire(preferenceManager.sharedPreferences?.getString("voice_language", VoiceLanguageMode.DEFAULT_WIRE)))
        refreshStatusSummaries()
    }

    override fun onResume() {
        super.onResume()
        if (::languagePreference.isInitialized) {
            updateRequestSummary(VoiceLanguageMode.fromWire(preferenceManager.sharedPreferences?.getString("voice_language", VoiceLanguageMode.DEFAULT_WIRE)))
        }
        if (::modelStatusPreference.isInitialized && !busyModelTask) refreshStatusSummaries()
    }

    private fun updateRequestSummary(mode: VoiceLanguageMode) {
        val spec = VoiceRecognitionSpec.forMode(mode)
        requestSummaryPreference.summary = getString(
            R.string.voice_request_summary_format,
            spec.primaryLanguage,
            spec.preferredLanguages.joinToString(" → "),
        )
    }

    private fun refreshStatusSummaries() {
        val ctx = context ?: return
        val status = LocalAsrModelStore.inspect(ctx, verifyHash = false)
        modelStatusPreference.summary = buildString {
            append(LocalAsrModelStore.statusSummary(status))
            append("\n模型：").append(SherpaModelSpec.MODEL_LABEL)
            append("\n许可：").append(SherpaModelSpec.LICENSE_NOTE)
            append("\n目录：").append(LocalAsrModelStore.modelDir(ctx).absolutePath)
        }
        downloadModelPreference.summary = "来源（官方 HF 模型仓库，逐文件 SHA-256 校验后才入库）：${SherpaModelSpec.FILES.first().downloadUrl}"
        if (!busyModelTask) benchPreference.summary = "读取应用私有目录 files/asr_bench/cases.txt 与 WAV，输出 asr_bench_report.json（含 CER/WER/RTF/PSS）"
    }

    private fun runModelTask(initialLabel: String, isBench: Boolean = false, block: suspend (suspend (Float, String) -> Unit) -> Unit) {
        busyModelTask = true
        downloadModelPreference.isEnabled = false
        importModelPreference.isEnabled = false
        verifyModelPreference.isEnabled = false
        benchPreference.isEnabled = false
        modelStatusPreference.summary = initialLabel
        val progressCb: suspend (Float, String) -> Unit = { p, msg ->
            withContext(Dispatchers.Main) {
                if (isAdded) {
                    if (isBench) benchPreference.summary = "$msg (${(p * 100).toInt()}%)" else modelStatusPreference.summary = msg
                }
            }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                block(progressCb)
                if (isAdded) {
                    refreshStatusSummaries()
                    if (!isBench) modelStatusPreference.summary = "完成：${LocalAsrModelStore.statusSummary(LocalAsrModelStore.inspect(requireContext(), verifyHash = false))}"
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (isAdded) {
                    modelStatusPreference.summary = "操作失败（未破坏已就绪文件）：${e.message ?: e.javaClass.simpleName}"
                }
            } finally {
                busyModelTask = false
                if (isAdded) {
                    downloadModelPreference.isEnabled = true
                    importModelPreference.isEnabled = true
                    verifyModelPreference.isEnabled = true
                    benchPreference.isEnabled = true
                }
            }
        }
    }
}
