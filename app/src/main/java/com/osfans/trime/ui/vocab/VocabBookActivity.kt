/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ui.vocab

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.osfans.trime.data.prefs.AppPrefs
import com.osfans.trime.ime.ai.provider.AiProviderId
import com.osfans.trime.ime.ai.provider.AiProviders
import com.osfans.trime.ime.ai.provider.ProviderEndpointResolver
import com.osfans.trime.ime.ai.session.AiAnswerLength
import com.osfans.trime.ime.ai.session.AiSessionResult
import com.osfans.trime.ime.ai.session.AiSessionRunner
import com.osfans.trime.ime.ai.session.AiSessionSource
import com.osfans.trime.ime.ai.session.AiTranslatePolicy
import com.osfans.trime.ime.ai.session.AiTurnKind
import com.osfans.trime.ime.ai.session.RunTurnParams
import com.osfans.trime.ime.ai.session.RunnerEndpoint
import com.osfans.trime.ime.ai.vocab.VocabBookPolicy
import com.osfans.trime.ime.ai.vocab.VocabBookRepository
import com.osfans.trime.ime.ai.vocab.VocabBookRuntime
import com.osfans.trime.ime.ai.vocab.VocabEntry
import com.osfans.trime.screenassist.ScreenSafetyGate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class VocabBookActivity : AppCompatActivity() {
    private lateinit var repo: VocabBookRepository
    private lateinit var searchEdit: EditText
    private lateinit var exportStatusView: TextView
    private lateinit var rowsBox: LinearLayout
    private lateinit var autoMeaningSwitch: CheckBox
    private var lastExportFile: File? = null
    private val meaningInFlight = mutableSetOf<String>()
    private val runner by lazy {
        AiSessionRunner(com.osfans.trime.ime.ai.session.AiHistoryRuntime.repository(applicationContext)) { id -> AiProviders.create(id) }
    }

    private val dark: Boolean
        get() = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    private fun bgColor() = if (dark) Color.rgb(24, 26, 32) else Color.rgb(246, 247, 250)
    private fun cardColor() = if (dark) Color.rgb(36, 40, 50) else Color.WHITE
    private fun textColor() = if (dark) Color.rgb(238, 240, 245) else Color.rgb(24, 30, 42)
    private fun subColor() = if (dark) Color.rgb(178, 186, 200) else Color.rgb(90, 98, 112)

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        repo = VocabBookRuntime.repository(applicationContext)
        window.statusBarColor = bgColor()
        androidx.core.view.WindowInsetsControllerCompat(window, window.decorView).isAppearanceLightStatusBars = !dark

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(8))
            setBackgroundColor(bgColor())
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(
            TextView(this).apply {
                text = "本地生词本"
                textSize = 20f
                setTextColor(textColor())
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                contentDescription = "vocab_title"
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        header.addView(makeBtn("关闭", "vocab_close") { finish() })
        root.addView(header)

        root.addView(
            TextView(this).apply {
                textSize = 12f
                setTextColor(subColor())
                text = "仅存应用私有目录，与 AI 历史分离（清理问历史不会删生词本），不自动写入 Obsidian。AI 释义仅在你手动点击或开启自动开关且隐私闸通过时发送，且不写入问历史。"
            },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) },
        )

        searchEdit = EditText(this).apply {
            hint = "搜索词条 / 释义 / 语境"
            contentDescription = "vocab_search"
            textSize = 14f
            setSingleLine(true)
            setTextColor(textColor())
            setHintTextColor(subColor())
        }
        root.addView(searchEdit, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })

        val tools = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tools.addView(makeBtn("导出MD", "vocab_export_md") { export("md") }, LinearLayout.LayoutParams(0, dp(38), 1f).apply { rightMargin = dp(6) })
        tools.addView(makeBtn("导出CSV", "vocab_export_csv") { export("csv") }, LinearLayout.LayoutParams(0, dp(38), 1f).apply { rightMargin = dp(6) })
        autoMeaningSwitch = CheckBox(this).apply {
            text = "自动AI释义"
            textSize = 12f
            contentDescription = "vocab_auto_meaning_switch"
            setTextColor(textColor())
            isChecked = AppPrefs.defaultInstance().kimi.vocabAutoMeaning.getValue()
            setOnCheckedChangeListener { _, checked ->
                AppPrefs.defaultInstance().kimi.vocabAutoMeaning.setValue(checked)
            }
        }
        tools.addView(autoMeaningSwitch, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(tools, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })

        exportStatusView = TextView(this).apply {
            textSize = 12f
            contentDescription = "vocab_export_status"
            setTextColor(subColor())
            setTextIsSelectable(true)
        }
        root.addView(exportStatusView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) })

        val scroller = ScrollView(this)
        rowsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroller.addView(rowsBox)
        root.addView(scroller, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(8) })

        searchEdit.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = renderList()
            override fun afterTextChanged(s: Editable?) = Unit
        })

        setContentView(root)
        renderList()
        debugActive = this
    }

    override fun onDestroy() {
        if (debugActive === this) debugActive = null
        super.onDestroy()
    }

    fun debugFillByDesc(desc: String, value: String): Boolean {
        fun findByDesc(v: View): View? {
            if (v.contentDescription?.toString() == desc) return v
            if (v is android.view.ViewGroup) {
                for (i in 0 until v.childCount) {
                    val hit = findByDesc(v.getChildAt(i) ?: continue)
                    if (hit != null) return hit
                }
            }
            return null
        }
        val target = findByDesc(window.decorView) as? EditText ?: return false
        target.setText(value)
        target.setSelection(target.text.length)
        return true
    }

    companion object {
        @Volatile
        var debugActive: VocabBookActivity? = null
    }

    private fun makeBtn(label: String, desc: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        contentDescription = desc
        textSize = 12f
        gravity = Gravity.CENTER
        isClickable = true
        isFocusable = false
        filterTouchesWhenObscured = true
        setTextColor(if (dark) Color.rgb(230, 236, 255) else Color.rgb(38, 52, 130))
        background = GradientDrawable().apply {
            setColor(if (dark) Color.rgb(52, 60, 80) else Color.rgb(230, 235, 248))
            cornerRadius = dp(8).toFloat()
        }
        setPadding(dp(10), 0, dp(10), 0)
        setOnClickListener { onClick() }
    }

    private fun renderList() {
        if (!::rowsBox.isInitialized) return
        val all = VocabBookPolicy.search(repo.list(), searchEdit.text?.toString().orEmpty())
        val totalCount = repo.list().size
        exportStatusView.text = if (lastExportFile == null) {
            "共 $totalCount 个词条（当前显示 ${all.size} 条）"
        } else {
            "共 $totalCount 个词条（当前显示 ${all.size} 条）\n已导出：${lastExportFile?.absolutePath}"
        }
        rowsBox.removeAllViews()
        if (all.isEmpty()) {
            rowsBox.addView(
                TextView(this).apply {
                    text = if (totalCount == 0) "暂无生词。在屏幕助手面板或键盘卡片点「加入生词本」即可收藏单词/短语。" else "没有匹配的生词"
                    textSize = 13f
                    setTextColor(subColor())
                    setPadding(0, dp(16), 0, dp(16))
                    contentDescription = "vocab_empty_view"
                },
            )
            return
        }
        for (e in all) {
            rowsBox.addView(buildEntryCard(e), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) })
        }
    }

    private fun buildEntryCard(e: VocabEntry): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = GradientDrawable().apply {
                setColor(cardColor())
                cornerRadius = dp(10).toFloat()
            }
        }
        card.addView(
            TextView(this).apply {
                text = e.term
                textSize = 16f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(textColor())
                contentDescription = "vocab_term_${e.id}"
            },
        )

        card.addView(
            TextView(this).apply {
                text = "释义：" + e.meaning.ifBlank { "（未填写）" }
                textSize = 14f
                setTextColor(textColor())
                contentDescription = "vocab_meaning_${e.id}"
                setPadding(0, dp(4), 0, dp(2))
            },
        )

        if (e.context.isNotBlank()) {
            card.addView(
                TextView(this).apply {
                    text = "语境：${e.context.take(140)}"
                    textSize = 12f
                    maxLines = 3
                    setTextColor(subColor())
                },
            )
        }
        card.addView(
            TextView(this).apply {
                text = "来源：${VocabBookPolicy.sourceTextOf(e)} · ${VocabBookPolicy.formatTime(e.createdAtMs)}"
                textSize = 11f
                setTextColor(subColor())
                setPadding(0, dp(2), 0, dp(4))
            },
        )

        val editBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        val input = EditText(this).apply {
            setText(e.meaning)
            hint = "输入释义"
            textSize = 14f
            contentDescription = "vocab_meaning_input_${e.id}"
            setTextColor(textColor())
        }
        editBox.addView(input, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        editBox.addView(
            makeBtn("保存释义", "vocab_save_${e.id}") {
                val newMeaning = input.text.toString()
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) { repo.updateMeaning(e.id, newMeaning) }
                    editBox.visibility = View.GONE
                    Toast.makeText(this@VocabBookActivity, "释义已保存到本地生词本", Toast.LENGTH_SHORT).show()
                    renderList()
                }
            },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(34)).apply { topMargin = dp(4) },
        )
        card.addView(editBox)

        val btns = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        btns.addView(
            makeBtn("编辑释义", "vocab_edit_${e.id}") {
                editBox.visibility = if (editBox.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            },
            LinearLayout.LayoutParams(0, dp(34), 1f).apply { rightMargin = dp(6) },
        )
        btns.addView(makeBtn("AI释义", "vocab_ai_${e.id}") { requestAiMeaning(e.id, explicitTap = true) }, LinearLayout.LayoutParams(0, dp(34), 1f).apply { rightMargin = dp(6) })
        btns.addView(
            makeBtn("删除", "vocab_del_${e.id}") {
                AlertDialog.Builder(this)
                    .setTitle("删除该生词？")
                    .setMessage("只删除生词「${e.term}」，不影响问历史。")
                    .setPositiveButton("删除") { _, _ ->
                        lifecycleScope.launch {
                            withContext(Dispatchers.IO) { repo.delete(e.id) }
                            renderList()
                        }
                    }
                    .setNegativeButton("取消", null)
                    .show()
            },
            LinearLayout.LayoutParams(0, dp(34), 1f),
        )
        card.addView(btns)
        return card
    }

    private fun export(format: String) {
        val entries = repo.list()
        lifecycleScope.launch {
            val file = withContext(Dispatchers.IO) {
                val dir = File(filesDir, "vocab_book/exports").apply { mkdirs() }
                val f = File(dir, if (format == "md") "vocab_latest.md" else "vocab_latest.csv")
                val content = if (format == "md") VocabBookPolicy.toMarkdown(entries) else VocabBookPolicy.toCsv(entries)
                f.writeText(content, Charsets.UTF_8)
                f
            }
            lastExportFile = file
            renderList()
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("vocab_export_path", file.absolutePath))
            Toast.makeText(this@VocabBookActivity, "已导出 ${entries.size} 条并复制文件路径（${file.name}）", Toast.LENGTH_LONG).show()
        }
    }

    private fun gateAllowedForEntry(e: VocabEntry): Pair<Boolean, String> {
        val extra = AppPrefs.defaultInstance().screenAssist.blacklistExtra.getValue()
        val pkg = e.sourcePackage.ifBlank { packageName }
        val decision = ScreenSafetyGate.decide(
            ScreenSafetyGate.ContextSnapshot(
                enabled = true,
                accessibilityGranted = true,
                packageName = pkg,
                extraBlacklist = extra,
                keyguardLocked = runCatching { getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked == true }.getOrDefault(false),
            ),
            nowMs = System.currentTimeMillis(),
        )
        return decision.allowed to (if (decision.allowed) "ok" else decision.message)
    }

    private fun requestAiMeaning(entryId: String, explicitTap: Boolean) {
        val e = repo.get(entryId) ?: return
        if (entryId in meaningInFlight) return
        val (gateOk, gateMsg) = gateAllowedForEntry(e)
        val autoSetting = AppPrefs.defaultInstance().kimi.vocabAutoMeaning.getValue()
        if (!VocabBookPolicy.shouldRequestAiMeaning(autoSetting, explicitTap, gateOk)) {
            exportStatusView.text = "AI 释义未发送（隐私闸拦截或自动模式未开启）：$gateMsg"
            return
        }
        val providerId = AiProviderId.fromWire(AppPrefs.defaultInstance().kimi.chatProvider.getValue())
        val ep = ProviderEndpointResolver.resolve(this, providerId, vision = false)
        if (ep.apiKey.isNullOrBlank()) {
            exportStatusView.text = "未配置 ${providerId.displayName} API Key，请手动「编辑释义」"
            return
        }
        meaningInFlight.add(entryId)
        exportStatusView.text = "正在为「${e.term}」生成 AI 释义（不写入问历史）…"
        lifecycleScope.launch {
            val result = runner.runTurn(
                RunTurnParams(
                    sessionId = "vocab-" + e.id,
                    source = AiSessionSource.KEYBOARD_ASK,
                    existingSession = null,
                    userText = AiTranslatePolicy.vocabAiMeaningPrompt(e.term, e.context),
                    storeUserText = e.term,
                    kind = AiTurnKind.NEW_TOPIC,
                    provider = providerId,
                    endpoint = RunnerEndpoint(ep.baseUrl, ep.apiKey, ep.model),
                    baseSystemPrompt = "你是简明词典助手，只给单词/短语的准确释义与语境含义，不输出无关内容。",
                    length = AiAnswerLength.BRIEF,
                    deepMode = false,
                    allowNetwork = true,
                    allowPersist = false,
                    isStale = { isFinishing || isDestroyed },
                ),
            )
            meaningInFlight.remove(entryId)
            when (result) {
                is AiSessionResult.Ok -> {
                    withContext(Dispatchers.IO) { repo.updateMeaning(e.id, result.answerText) }
                    Toast.makeText(this@VocabBookActivity, "已更新「${e.term}」释义", Toast.LENGTH_SHORT).show()
                }

                is AiSessionResult.Failed -> Toast.makeText(this@VocabBookActivity, "AI 释义失败：${result.message.take(60)}", Toast.LENGTH_LONG).show()

                is AiSessionResult.Blocked -> Toast.makeText(this@VocabBookActivity, "已拦截：${result.message}", Toast.LENGTH_LONG).show()

                is AiSessionResult.Stale -> Unit
            }
            renderList()
        }
    }
}
