/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.mode

import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.osfans.trime.data.theme.ThemeScope
import com.osfans.trime.ime.keyboard.KeyboardWindow
import com.osfans.trime.ime.window.BoardWindow
import com.osfans.trime.ime.window.BoardWindowManager
import com.osfans.trime.ime.window.ResidentWindow
import org.kodein.di.DI
import org.kodein.di.instance
import splitties.dimensions.dp

class VoiceWindow(di: DI) :
    BoardWindow.NoBarBoardWindow(di),
    ResidentWindow {
    private val scope: ThemeScope by instance()
    private val windowManager: BoardWindowManager by instance()
    private val keyboardWindow: KeyboardWindow by instance()

    companion object : ResidentWindow.Key

    override val key: ResidentWindow.Key
        get() = VoiceWindow

    override fun onCreateView(): View {
        val textColor = scope.colors.keyTextColor
        val accentColor = scope.colors.hilitedCandidateTextColor

        fun label(text: String, sizeSp: Float, color: Int, bold: Boolean = false) = TextView(context).apply {
            this.text = text
            textSize = sizeSp
            setTextColor(color)
            gravity = Gravity.CENTER
            if (bold) setTypeface(typeface, Typeface.BOLD)
        }

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(context.dp(16), context.dp(8), context.dp(16), context.dp(8))
        }

        root.addView(label("语音模式", 22f, textColor, bold = true))

        val wave = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            val heights = listOf(12, 22, 34, 22, 12)
            heights.forEach { h ->
                val bar = View(context)
                bar.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = context.dp(3).toFloat()
                    setColor(accentColor)
                }
                val lp = LinearLayout.LayoutParams(context.dp(5), context.dp(h))
                lp.setMargins(context.dp(4), context.dp(12), context.dp(4), context.dp(12))
                addView(bar, lp)
            }
        }
        root.addView(wave)

        root.addView(label("界面就绪 · 未在录音（识别引擎后续接入）", 13f, scope.colors.commentTextColor))

        val backButton = Button(context).apply {
            text = "返回打字键盘"
            isAllCaps = false
            backgroundTintList = ColorStateList.valueOf(scope.colors.hilitedCandidateBackColor)
            setTextColor(scope.colors.hilitedCandidateTextColor)
            setOnClickListener { windowManager.attachWindow(keyboardWindow) }
        }
        root.addView(
            backButton,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = context.dp(10) },
        )

        return root
    }

    override fun onAttached() {
    }

    override fun onDetached() {
    }
}
