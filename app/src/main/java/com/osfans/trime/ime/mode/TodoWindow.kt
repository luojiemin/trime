/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.mode

import android.app.AlertDialog
import android.content.DialogInterface
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import com.osfans.trime.data.obsidian.MarkdownTodoParser
import com.osfans.trime.data.obsidian.ObsidianRelativePath
import com.osfans.trime.data.obsidian.ObsidianRules
import com.osfans.trime.data.obsidian.TodoItem
import com.osfans.trime.data.obsidian.TodoRuntime
import com.osfans.trime.data.obsidian.TodoSource
import com.osfans.trime.data.prefs.AppPrefs
import com.osfans.trime.data.theme.ThemeScope
import com.osfans.trime.ime.core.TrimeInputMethodService
import com.osfans.trime.ime.p4.P4DispatchController
import com.osfans.trime.ime.window.BoardWindow
import com.osfans.trime.ime.window.ResidentWindow
import com.osfans.trime.util.AppUtils
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.kodein.di.DI
import org.kodein.di.instance
import splitties.dimensions.dp

class TodoWindow(di: DI) :
    BoardWindow.BarBoardWindow(di),
    ResidentWindow {
    private val scope: ThemeScope by instance()
    private val service: TrimeInputMethodService by instance()
    private val p4DispatchController: P4DispatchController by instance()
    private val aiCardController: com.osfans.trime.ime.ai.AiCardController by instance()

    override val title: String = "待办"

    private val source: TodoSource by lazy { TodoRuntime.sourceFor(service) }

    private var statusView: TextView? = null
    private var listContainer: LinearLayout? = null
    private var collectJob: Job? = null
    private var lastSignature: List<Triple<String, Int, Boolean>>? = null

    companion object : ResidentWindow.Key

    override val key: ResidentWindow.Key
        get() = TodoWindow

    private fun makeButton(label: String, onClick: () -> Unit): TextView = TextView(context).apply {
        text = label
        textSize = 12f
        gravity = android.view.Gravity.CENTER
        setTextColor(scope.colors.keyTextColor)
        isFocusable = false
        background = GradientDrawable().apply {
            setColor(scope.colors.keyBackColor)
            cornerRadius = context.dp(6).toFloat()
        }
        setOnClickListener { onClick() }
    }

    override fun onCreateView(): View {
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(12), context.dp(4), context.dp(12), context.dp(8))
        }

        val buttonRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            val labels = listOf(
                "存日记" to { p4DispatchController.saveDailyNote() },
                "刷新" to { onRefreshClicked() },
                "新增待办" to { onAddClicked() },
                "AI 写库" to { aiCardController.start("ob_tool") },
                "选 Vault" to { AppUtils.launchMainToObsidian(service) },
            )
            labels.forEach { (label, action) ->
                val lp = LinearLayout.LayoutParams(0, context.dp(32), 1f)
                lp.setMargins(context.dp(3), context.dp(2), context.dp(3), context.dp(4))
                addView(makeButton(label, action), lp)
            }
        }
        root.addView(buttonRow)

        val status = TextView(context).apply {
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(scope.colors.commentTextColor)
            setPadding(context.dp(4), context.dp(2), context.dp(4), context.dp(4))
        }
        statusView = status
        root.addView(status)

        val container = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        listContainer = container
        val scroll = ScrollView(context).apply { addView(container) }
        root.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        renderState(TodoRuntime.state.value)
        return root
    }

    private fun renderState(snapshot: TodoRuntime.Snapshot) {
        statusView?.let {
            it.text = snapshot.status
            it.setTextColor(if (snapshot.error) Color.rgb(0xB5, 0x2B, 0x1F) else scope.colors.commentTextColor)
        }
        val signature = snapshot.todos.map { Triple(it.documentId, it.lineIndex, it.checked) }
        if (signature == lastSignature) return
        lastSignature = signature
        val container = listContainer ?: return
        container.removeAllViews()

        if (snapshot.todos.isEmpty()) {
            container.addView(
                TextView(context).apply {
                    text = "当前 Vault 根目录未读到复选框待办（格式：- [ ] 内容）"
                    textSize = 13f
                    setTextColor(scope.colors.commentTextColor)
                },
            )
            return
        }

        snapshot.todos.forEach { item ->
            container.addView(
                CheckBox(context).apply {
                    text = "${item.text}  ·  ${item.fileName}:${item.lineIndex + 1}"
                    textSize = 14f
                    setTextColor(scope.colors.keyTextColor)
                    isChecked = item.checked
                    setOnClickListener {
                        val target = isChecked
                        isChecked = item.checked
                        doToggle(item, target)
                    }
                },
            )
        }
    }

    private fun onRefreshClicked() {
        service.lifecycleScope.launch { TodoRuntime.refresh(updateStatus = true) }
    }

    private fun doToggle(item: TodoItem, target: Boolean) {
        service.lifecycleScope.launch {
            try {
                source.toggle(item)
                TodoRuntime.refresh(updateStatus = false)
                TodoRuntime.setStatus(if (target) "已勾选回写 ${item.fileName}" else "已取消勾选并回写 ${item.fileName}")
            } catch (e: Exception) {
                TodoRuntime.setStatus("勾选回写失败：${e.message ?: e.javaClass.simpleName}", isError = true)
                TodoRuntime.refresh(updateStatus = false)
            }
        }
    }

    private fun onAddClicked() {
        val edit = EditText(context).apply {
            hint = "输入新待办内容"
            isSingleLine = true
        }
        val dialog = AlertDialog.Builder(context)
            .setTitle("新增待办到 Vault")
            .setView(edit)
            .setPositiveButton("确定", null)
            .setNegativeButton("取消", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                val text = MarkdownTodoParser.normalizeTodoInput(edit.text?.toString().orEmpty())
                dialog.dismiss()
                if (text.isNotEmpty()) {
                    service.lifecycleScope.launch {
                        try {
                            source.add(text)
                            TodoRuntime.refresh(updateStatus = false)
                            val file = ObsidianRelativePath.resolveRelativePath(
                                AppPrefs.defaultInstance().obsidian.inboxFile.getValue(),
                            )
                            TodoRuntime.setStatus("已新增待办到 $file")
                        } catch (e: Exception) {
                            TodoRuntime.setStatus("新增待办失败：${e.message ?: e.javaClass.simpleName}", isError = true)
                        }
                    }
                }
            }
        }
        service.showDialog(dialog)
    }

    override fun onAttached() {
        collectJob?.cancel()
        collectJob = service.lifecycleScope.launch {
            TodoRuntime.state.collect { renderState(it) }
        }
        service.lifecycleScope.launch { TodoRuntime.refresh(updateStatus = true) }
    }

    override fun onDetached() {
        collectJob?.cancel()
        collectJob = null
    }

    override fun refreshColors() {
    }
}
