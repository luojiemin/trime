/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.debugtools

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Debug-only synthetic test page for screen assistant and KeyEvent verification.
 * Never shipped in release APKs. Uses only synthetic strings and records real KeyEvent metadata.
 */
class ScreenAssistTestActivity : Activity() {
    private lateinit var normalEdit: EditText
    private lateinit var secondEdit: EditText
    private lateinit var passwordEdit: EditText
    private lateinit var keyLogView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.rgb(20, 60, 120)

        val darkMode = intent.getBooleanExtra("dark_mode", false)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 80, 48, 40)
            setBackgroundColor(if (darkMode) Color.rgb(0, 0, 0) else Color.rgb(248, 249, 252))
        }

        fun tv(text: String, sizeSp: Float, bold: Boolean = false) = TextView(this).apply {
            this.text = text
            textSize = sizeSp
            setTextColor(if (darkMode) Color.WHITE else Color.rgb(20, 30, 45))
            if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, 10, 0, 10)
        }

        root.addView(tv("ScreenAssistTestActivity 合成测试页", 22f, true))
        val marker = tv("NEBULA7391", 38f, true)
        marker.setTextColor(if (darkMode) Color.rgb(220, 230, 255) else Color.rgb(10, 60, 170))
        root.addView(marker)
        root.addView(tv("SYNTHETIC-MARKER-ALPHA-8842 屏幕合成样本", 20f, false))

        normalEdit = EditText(this).apply {
            contentDescription = "normal_field"
            setText("normal_text_123")
            if (darkMode) {
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.rgb(26, 26, 30))
            }
            inputType = InputType.TYPE_CLASS_TEXT
            setTextSize(20f)
            isFocusable = true
            isFocusableInTouchMode = true
        }
        root.addView(normalEdit, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = 24 })

        secondEdit = EditText(this).apply {
            contentDescription = "second_field"
            setText("second_field_text")
            hint = "second_field"
            if (darkMode) {
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.rgb(26, 26, 30))
            }
            inputType = InputType.TYPE_CLASS_TEXT
            setTextSize(20f)
            isFocusable = true
            isFocusableInTouchMode = true
        }
        root.addView(secondEdit, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = 12 })

        passwordEdit = EditText(this).apply {
            setText("PwdSecret5566")
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setTextSize(20f)
            hint = "password_field"
            isFocusable = true
            isFocusableInTouchMode = true
        }
        root.addView(passwordEdit, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = 20 })

        val secureBtn = Button(this).apply {
            text = "切换 FLAG_SECURE 状态"
            gravity = Gravity.CENTER
            setOnClickListener {
                val cur = (window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0
                if (cur) window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) else window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
        }
        root.addView(secureBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = 24 })

        keyLogView = TextView(this).apply {
            setTextSize(11f)
            setTextColor(if (darkMode) Color.WHITE else Color.rgb(20, 30, 45))
            text = "KEYLOG:"
        }
        normalEdit.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN || event.action == KeyEvent.ACTION_UP) {
                val tag = (if (event.action == KeyEvent.ACTION_DOWN) "D:" else "U:") + keyCode + ":" + event.metaState
                synchronized(events) {
                    if (events.size >= 40) events.removeAt(0)
                    events.add(tag)
                }
                keyLogView.post { keyLogView.text = "KEYLOG:" + synchronized(events) { events.joinToString(" ") } }
            }
            false
        }
        activeInstance = this
        keyLogRef = java.lang.ref.WeakReference(keyLogView)
        root.addView(keyLogView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = 8 })

        root.addView(tv("底部合成说明文本 SYNTHETIC-FOOTER-773", 16f, false))
        setContentView(root)
        applyMode(intent)
    }

    override fun onDestroy() {
        if (activeInstance === this) activeInstance = null
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        applyMode(intent)
    }

    private fun applyMode(src: Intent) {
        if (src.getBooleanExtra("secure", false)) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        if (src.getBooleanExtra("focus_password", false)) {
            passwordEdit.post {
                passwordEdit.requestFocus()
                passwordEdit.setSelection(passwordEdit.text.length)
            }
        } else {
            normalEdit.post {
                normalEdit.requestFocus()
                normalEdit.setSelection(normalEdit.text.length)
            }
        }
    }

    fun applySyntheticFieldEdit(which: String, text: String) {
        val target = if (which == "second") secondEdit else normalEdit
        target.requestFocus()
        target.setText(text)
        target.setSelection(text.length)
        target.invalidate()
    }

    companion object {
        private val events = mutableListOf<String>()
        private var keyLogRef: java.lang.ref.WeakReference<TextView>? = null

        @Volatile private var activeInstance: ScreenAssistTestActivity? = null

        fun setFieldText(which: String, text: String) {
            activeInstance?.let { act -> act.runOnUiThread { act.applySyntheticFieldEdit(which, text) } }
        }

        fun clearKeyLog() {
            synchronized(events) { events.clear() }
            val tv = keyLogRef?.get()
            tv?.post { tv.text = "KEYLOG:" }
        }
    }
}
