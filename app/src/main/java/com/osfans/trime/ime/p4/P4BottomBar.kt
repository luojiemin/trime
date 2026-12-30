/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.p4

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.TextView
import androidx.preference.PreferenceManager
import com.osfans.trime.data.obsidian.ObsidianRules
import com.osfans.trime.data.obsidian.TodoRuntime
import com.osfans.trime.data.theme.ThemeScope
import splitties.dimensions.dp

/** Bottom 28dp status marquee: renders configured live status and todo summary options, taps to open Todo panel. */
class P4BottomBar(
    context: Context,
    private val scope: ThemeScope,
    onOpenTodo: () -> Unit,
) {
    private val sharedPrefs: SharedPreferences = PreferenceManager.getDefaultSharedPreferences(context)
    private var listenerRegistered = false

    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        render(TodoRuntime.state.value)
    }

    val marqueeView: TextView = TextView(context).apply {
        textSize = 12f
        gravity = Gravity.CENTER_VERTICAL
        setSingleLine(true)
        ellipsize = TextUtils.TruncateAt.MARQUEE
        marqueeRepeatLimit = -1
        isSelected = true
        isFocusable = false
        isClickable = true
        setPadding(context.dp(12), 0, context.dp(12), 0)
        background = GradientDrawable().apply { setColor(scope.colors.candidateBackground) }
        setTextColor(scope.colors.keyTextColor)
        text = buildText()
        setOnClickListener { onOpenTodo() }
    }

    private fun buildText(): String {
        val snapshot = TodoRuntime.state.value
        return ObsidianRules.marqueeText(
            snapshot.status,
            snapshot.todos,
            showStatus = sharedPrefs.getBoolean(ObsidianRules.MARQUEE_SHOW_STATUS, true),
            showOpen = sharedPrefs.getBoolean(ObsidianRules.MARQUEE_SHOW_OPEN, true),
            showDone = sharedPrefs.getBoolean(ObsidianRules.MARQUEE_SHOW_DONE, false),
        )
    }

    init {
        marqueeView.addOnAttachStateChangeListener(
            object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    if (!listenerRegistered) {
                        sharedPrefs.registerOnSharedPreferenceChangeListener(prefListener)
                        listenerRegistered = true
                    }
                    render(TodoRuntime.state.value)
                }

                override fun onViewDetachedFromWindow(v: View) {
                    if (listenerRegistered) {
                        sharedPrefs.unregisterOnSharedPreferenceChangeListener(prefListener)
                        listenerRegistered = false
                    }
                }
            },
        )
    }

    fun render(snapshot: TodoRuntime.Snapshot) {
        marqueeView.text = ObsidianRules.marqueeText(
            snapshot.status,
            snapshot.todos,
            showStatus = sharedPrefs.getBoolean(ObsidianRules.MARQUEE_SHOW_STATUS, true),
            showOpen = sharedPrefs.getBoolean(ObsidianRules.MARQUEE_SHOW_OPEN, true),
            showDone = sharedPrefs.getBoolean(ObsidianRules.MARQUEE_SHOW_DONE, false),
        )
        marqueeView.setTextColor(if (snapshot.error) Color.rgb(0xB5, 0x2B, 0x1F) else scope.colors.keyTextColor)
        marqueeView.isSelected = true
    }
}
