/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.mode

import android.view.View
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import com.osfans.trime.data.theme.ThemeScope
import com.osfans.trime.ime.window.BoardWindow
import com.osfans.trime.ime.window.ResidentWindow
import org.kodein.di.DI
import org.kodein.di.instance
import splitties.dimensions.dp

class TodoWindow(di: DI) :
    BoardWindow.BarBoardWindow(di),
    ResidentWindow {
    private val scope: ThemeScope by instance()

    override val title: String = "待办"

    private val items = listOf("整理今日工作与打卡记录", "补充项目词库与快捷短语", "检查输入法各模式与快捷键")
    private val checked = booleanArrayOf(false, false, false)

    companion object : ResidentWindow.Key

    override val key: ResidentWindow.Key
        get() = TodoWindow

    override fun onCreateView(): View {
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(20), context.dp(4), context.dp(20), context.dp(8))
        }

        root.addView(
            TextView(context).apply {
                text = "本地占位（勾选仅保留在内存，Obsidian 集成后续接入）"
                textSize = 12f
                setTextColor(scope.colors.commentTextColor)
            },
        )

        items.forEachIndexed { index, text ->
            root.addView(
                CheckBox(context).apply {
                    this.text = text
                    textSize = 16f
                    setTextColor(scope.colors.keyTextColor)
                    isChecked = checked[index]
                    setOnCheckedChangeListener { _, isChecked -> checked[index] = isChecked }
                },
            )
        }

        return root
    }

    override fun onAttached() {
    }

    override fun onDetached() {
    }
}
