/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.debugtools

import android.app.Activity
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.osfans.trime.ime.floating.FloatingImeState

/**
 * Debug-only synthetic test page for screen assistant and KeyEvent verification.
 * Never shipped in release APKs. Uses only synthetic strings and records real KeyEvent metadata.
 */
class ScreenAssistTestActivity : Activity() {
    private lateinit var normalEdit: EditText
    private lateinit var secondEdit: EditText
    private lateinit var passwordEdit: EditText
    private lateinit var keyLogView: TextView
    private var gameEdit: EditText? = null
    private var emptyPageMode: Boolean = false
    private var markerView: TextView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        emptyPageMode = intent.getBooleanExtra("empty_page", false)
        if (emptyPageMode) {
            window.statusBarColor = Color.rgb(18, 24, 38)
            setContentView(FrameLayout(this).apply { setBackgroundColor(Color.rgb(18, 24, 38)) })
            activeInstance = this
            applyGameWindowMode(false)
            return
        }
        if (intent.getBooleanExtra("game_mode", false)) {
            window.statusBarColor = Color.BLACK
            setContentView(buildGameArena())
            activeInstance = this
            applyMode(intent)
            return
        }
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
        markerView = marker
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
        if (activeInstance === this) {
            activeInstance = null
            FloatingImeState.setHostImmersiveHint(null)
        }
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        applyMode(intent)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        window.decorView.post { applyMode(intent) }
    }

    private fun applyMode(src: Intent) {
        val wantEmpty = src.getBooleanExtra("empty_page", false)
        if (wantEmpty != emptyPageMode) {
            recreate()
            return
        }
        if (emptyPageMode) return
        if (::normalEdit.isInitialized) {
            normalEdit.imeOptions = if (src.getBooleanExtra("no_personalized", false)) {
                android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            } else {
                0
            }
        }
        val wantGame = src.getBooleanExtra("game_mode", false)
        if (wantGame != (gameEdit != null)) {
            recreate()
            return
        }
        applyGameWindowMode(wantGame)
        if (src.getBooleanExtra("secure", false)) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        if (wantGame) {
            gameEdit?.clearFocus()
            return
        }
        if (src.getBooleanExtra("focus_password", false)) {
            if (::passwordEdit.isInitialized) {
                passwordEdit.post {
                    passwordEdit.requestFocus()
                    passwordEdit.setSelection(passwordEdit.text.length)
                }
            }
        } else if (::normalEdit.isInitialized) {
            normalEdit.post {
                normalEdit.requestFocus()
                normalEdit.setSelection(normalEdit.text.length)
            }
        }
    }

    private fun applyGameWindowMode(game: Boolean) {
        if (game) {
            requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)
            WindowCompat.setDecorFitsSystemWindows(window, false)
            val c = WindowCompat.getInsetsController(window, window.decorView)
            c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            c.hide(WindowInsetsCompat.Type.systemBars())
            window.decorView.post { c.hide(WindowInsetsCompat.Type.systemBars()) }
            FloatingImeState.setHostImmersiveHint(true)
        } else {
            FloatingImeState.setHostImmersiveHint(null)
            requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            WindowCompat.setDecorFitsSystemWindows(window, true)
            WindowCompat.getInsetsController(window, window.decorView).show(WindowInsetsCompat.Type.systemBars())
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN)
        }
    }

    private fun buildGameArena(): View {
        val frame = FrameLayout(this)
        val backdrop = object : View(this) {
            private val p = Paint(Paint.ANTI_ALIAS_FLAG)
            private val cols = intArrayOf(
                Color.rgb(28, 98, 92),
                Color.rgb(42, 118, 96),
                Color.rgb(30, 84, 122),
                Color.rgb(60, 110, 140),
            )

            override fun onDraw(canvas: Canvas) {
                super.onDraw(canvas)
                val w = width.toFloat()
                val h = height.toFloat()
                p.shader = LinearGradient(0f, 0f, w, h, Color.rgb(24, 84, 112), Color.rgb(40, 122, 92), Shader.TileMode.CLAMP)
                canvas.drawRect(0f, 0f, w, h, p)
                p.shader = null
                p.color = Color.argb(70, 255, 255, 255)
                p.strokeWidth = 3f
                var gx = 0f
                while (gx < w) {
                    canvas.drawLine(gx, 0f, gx, h, p)
                    gx += 96f
                }
                var gy = 0f
                while (gy < h) {
                    canvas.drawLine(0f, gy, w, gy, p)
                    gy += 96f
                }
                for (i in 0 until 10) {
                    val cx = (w * (0.06f + i * 0.098f))
                    val cy = if (i % 2 == 0) h * 0.28f else h * 0.72f
                    p.style = Paint.Style.FILL
                    p.color = cols[i % cols.size]
                    canvas.drawCircle(cx, cy, 52f, p)
                    p.style = Paint.Style.STROKE
                    p.strokeWidth = 8f
                    p.color = Color.rgb(255, 214, 90)
                    canvas.drawCircle(cx, cy, 52f, p)
                }
                p.style = Paint.Style.STROKE
                p.strokeWidth = 10f
                p.color = Color.argb(180, 255, 255, 255)
                canvas.drawCircle(w * 0.5f, h * 0.22f, 96f, p)
                p.style = Paint.Style.FILL
                p.textSize = 34f
                p.color = Color.rgb(255, 255, 255)
                canvas.drawText("SYNTHETIC GAME ARENA 385", w * 0.36f, h * 0.24f, p)
                canvas.drawText("NEBULA-GAME-MARKER-385", w * 0.05f, h * 0.48f, p)
                canvas.drawText("UNCOVERED-AREA-CHECK", w * 0.52f, h * 0.5f, p)
            }
        }
        backdrop.isFocusable = false
        frame.addView(backdrop, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val ge = EditText(this).apply {
            contentDescription = "game_input_385"
            setText("game_input_385")
            textSize = 15f
            setTextColor(Color.rgb(20, 30, 45))
            inputType = InputType.TYPE_CLASS_TEXT
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.rgb(245, 248, 252))
                cornerRadius = dp(8).toFloat()
                setStroke(2, Color.rgb(70, 120, 220))
            }
            setPadding(dp(10), dp(6), dp(10), dp(6))
            isFocusable = true
            isFocusableInTouchMode = true
        }
        gameEdit = ge
        frame.addView(
            ge,
            FrameLayout.LayoutParams(dp(210), FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START).apply {
                leftMargin = dp(16)
                topMargin = dp(16)
            },
        )

        val hud = TextView(this).apply {
            text = "SYNTHETIC-GAME-385 合成横屏场景"
            textSize = 14f
            setTextColor(Color.WHITE)
            setShadowLayer(4f, 0f, 1f, Color.BLACK)
            isFocusable = false
        }
        frame.addView(
            hud,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.START).apply {
                leftMargin = dp(16)
                bottomMargin = dp(20)
            },
        )
        frame.isFocusableInTouchMode = true
        frame.requestFocus()
        return frame
    }

    fun applySyntheticFieldEdit(which: String, text: String) {
        if (gameEdit != null) {
            val target = gameEdit ?: return
            target.requestFocus()
            target.setText(text)
            val endLen = target.text.length
            target.setSelection(endLen.coerceIn(0, endLen))
            target.invalidate()
            return
        }
        val target = if (which == "second") secondEdit else normalEdit
        target.requestFocus()
        target.setText(text)
        val endLen = target.text.length
        target.setSelection(endLen.coerceIn(0, endLen))
        target.invalidate()
    }

    companion object {
        private val events = mutableListOf<String>()
        private var keyLogRef: java.lang.ref.WeakReference<TextView>? = null

        @Volatile private var activeInstance: ScreenAssistTestActivity? = null

        fun setFieldText(which: String, text: String) {
            activeInstance?.let { act -> act.runOnUiThread { act.applySyntheticFieldEdit(which, text) } }
        }

        fun selectRange(which: String, start: Int, end: Int) {
            activeInstance?.let { act ->
                act.runOnUiThread {
                    val target = if (which == "second") {
                        if (!act::secondEdit.isInitialized) return@runOnUiThread
                        act.secondEdit
                    } else {
                        if (!act::normalEdit.isInitialized) return@runOnUiThread
                        act.normalEdit
                    }
                    target.requestFocus()
                    val maxLen = target.text.length
                    val s = start.coerceIn(0, maxLen)
                    val e = end.coerceIn(s, maxLen)
                    target.setSelection(s, e)
                    target.post { target.setSelection(s, e) }
                }
            }
        }

        fun setMarkerText(text: String) {
            activeInstance?.let { act -> act.runOnUiThread { act.markerView?.text = text } }
        }

        fun clearKeyLog() {
            synchronized(events) { events.clear() }
            val tv = keyLogRef?.get()
            tv?.post { tv.text = "KEYLOG:" }
        }
    }
}
