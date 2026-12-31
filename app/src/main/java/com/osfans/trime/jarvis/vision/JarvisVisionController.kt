/*
 * SPDX-FileCopyrightText: 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.jarvis.vision

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.osfans.trime.BuildConfig
import com.osfans.trime.data.prefs.AppPrefs
import com.osfans.trime.ime.ai.provider.AiImagePart
import com.osfans.trime.ime.ai.provider.AiProviderId
import com.osfans.trime.ime.ai.provider.ProviderEndpointResolver
import com.osfans.trime.ime.ai.session.AiAnswerLength
import com.osfans.trime.ime.ai.session.AiChatSession
import com.osfans.trime.ime.ai.session.AiSessionResult
import com.osfans.trime.ime.ai.session.AiSessionRunner
import com.osfans.trime.ime.ai.session.AiSessionSource
import com.osfans.trime.ime.ai.session.AiTurnKind
import com.osfans.trime.ime.ai.session.RunTurnParams
import com.osfans.trime.ime.ai.session.RunnerEndpoint
import com.osfans.trime.screenassist.ScreenSafetyGate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.util.UUID

/** Camera / Photo Picker vision controller: local EXIF-stripped preview -> explicit tap -> unified AI session. */
class JarvisVisionController(
    private val context: Context,
    private val callbacks: Callbacks,
) {
    interface Callbacks {
        fun sessionScope(): CoroutineScope

        fun runner(): AiSessionRunner

        fun onSessionUpdated(session: AiChatSession?)

        fun onExternalCaptureLaunched(requestId: String, mode: String)

        fun onExternalCaptureFinished(requestId: String)

        fun onExternalCaptureAborted(requestId: String)

        fun checkVisionGate(): ScreenSafetyGate.Decision

        fun getQuestionText(): String

        fun showAnswerText(text: String, isPartial: Boolean)

        fun onVisionDebugEvent(state: String, reason: String, imageBytes: Int)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var rootBox: LinearLayout? = null
    private var thumbView: ImageView? = null
    private var infoView: TextView? = null
    private val buttonRefs = linkedMapOf<String, View>()

    private var pendingImage: AndroidVisionImageProcessor.ProcessedImage? = null
    private var previewBitmap: Bitmap? = null
    private var activeRequestId: String? = null
    private var activeMode: String = JarvisVisionProxyActivity.MODE_PICK
    private var fetchJob: Job? = null
    private var aiJob: Job? = null
    private var visionSession: AiChatSession? = null
    private var visionSessionId: String = "jarvis-vision-" + UUID.randomUUID().toString()
    private var visionTurnSeq: Long = 0L
    private var proxyCallbackRef: ((String, Boolean, String?, String?) -> Unit)? = null
    private var released = false

    fun buildPanelView(ctx: Context): View {
        releaseViewsOnly()
        val dp = { v: Int -> (v * ctx.resources.displayMetrics.density).toInt() }
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(8), dp(7), dp(8), dp(7))
            background = GradientDrawable().apply {
                setColor(Color.rgb(32, 36, 48))
                cornerRadius = dp(10).toFloat()
            }
            contentDescription = "jarvis_vision_panel"
        }

        fun chip(key: String, label: String, primary: Boolean = false, onClick: () -> Unit): TextView = TextView(ctx).apply {
            text = label
            contentDescription = "jarvis_$key"
            textSize = 11f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            filterTouchesWhenObscured = true
            setPadding(dp(8), dp(5), dp(8), dp(5))
            background = GradientDrawable().apply {
                setColor(if (primary) Color.rgb(76, 94, 255) else Color.rgb(52, 58, 76))
                cornerRadius = dp(7).toFloat()
            }
            setOnClickListener { onClick() }
        }

        val titleRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val label = TextView(ctx).apply {
            text = "视觉预览（确认后发送，不入原图）"
            textSize = 11f
            setTextColor(Color.rgb(190, 204, 240))
        }
        titleRow.addView(label, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val clearB = chip("vision_clear", "取消图片") { clearAndCancel("user_clear") }
        buttonRefs["jvision_clear"] = clearB
        titleRow.addView(clearB)
        box.addView(titleRow)

        val prevRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val iv = ImageView(ctx).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        thumbView = iv
        prevRow.addView(iv, LinearLayout.LayoutParams(dp(86), dp(64)).apply { rightMargin = dp(8) })
        val info = TextView(ctx).apply {
            text = "未选图：点上方「拍照」走系统相机，点「选图」走系统 Photo Picker（0相册权限）"
            textSize = 11f
            setTextColor(Color.rgb(220, 226, 244))
        }
        infoView = info
        prevRow.addView(info, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        box.addView(prevRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })

        val r1 = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        for ((key, labelText, act) in listOf(
            Triple("vision_ocr", "OCR", VisionPromptPolicy.Action.OCR),
            Triple("vision_explain", "解释", VisionPromptPolicy.Action.EXPLAIN),
            Triple("vision_translate", "翻译", VisionPromptPolicy.Action.TRANSLATE),
            Triple("vision_summary", "总结", VisionPromptPolicy.Action.SUMMARY),
        )) {
            val b = chip(key, labelText) { onVisionAction(act) }
            buttonRefs["jvision_${act.wire}"] = b
            r1.addView(b, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(6) })
        }
        box.addView(r1, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(5) })

        val sendB = chip("vision_send", "按下方问题提问/追问", true) { onVisionAction(VisionPromptPolicy.Action.ASK, callbacks.getQuestionText()) }
        buttonRefs["jvision_send"] = sendB
        box.addView(sendB, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(5) })

        rootBox = box
        return box
    }

    fun showSection(visible: Boolean) {
        rootBox?.visibility = if (visible) View.VISIBLE else View.GONE
        if (!visible && !released) clearAndCancel("section_hidden")
    }

    fun launchCamera() = launchPickerOrCamera(JarvisVisionProxyActivity.MODE_CAMERA)

    fun launchPhotoPicker() = launchPickerOrCamera(JarvisVisionProxyActivity.MODE_PICK)

    private fun launchPickerOrCamera(mode: String) {
        if (released) return
        val gate = callbacks.checkVisionGate()
        if (!gate.allowed) {
            infoView?.text = "当前敏感环境已拦截（${gate.code}）"
            callbacks.onVisionDebugEvent("vision_entry_blocked", gate.code, 0)
            return
        }
        clearAndCancel("start_new_capture")
        released = false
        rootBox?.visibility = View.VISIBLE
        val reqId = UUID.randomUUID().toString()
        activeRequestId = reqId
        activeMode = mode
        callbacks.onExternalCaptureLaunched(reqId, mode)
        infoView?.text = if (mode == JarvisVisionProxyActivity.MODE_CAMERA) "已打开系统相机（不申请 CAMERA 权限）…" else "已打开系统选图（Photo Picker）…"
        val cb: (String, Boolean, String?, String?) -> Unit = { returnedReq, ok, uri, err ->
            mainHandler.post { onProxyCallback(reqId, returnedReq, ok, uri, err) }
        }
        proxyCallbackRef = cb
        JarvisVisionProxyActivity.pendingCallback = cb
        try {
            JarvisVisionProxyActivity.start(context, mode, reqId)
        } catch (t: Throwable) {
            if (JarvisVisionProxyActivity.pendingCallback === cb) JarvisVisionProxyActivity.pendingCallback = null
            proxyCallbackRef = null
            JarvisVisionProxyActivity.discardTempFile(reqId)
            activeRequestId = null
            callbacks.onExternalCaptureAborted(reqId)
            infoView?.text = "无法调起系统相机/选图（${t.javaClass.simpleName}），已回滚并恢复面板"
        }
    }

    private fun onProxyCallback(expectedId: String, returnedId: String, ok: Boolean, uriString: String?, errorCode: String?) {
        if (expectedId != returnedId || activeRequestId != expectedId) {
            JarvisVisionProxyActivity.discardTempFile(returnedId)
            return
        }
        callbacks.onExternalCaptureFinished(expectedId)
        if (released) return
        if (!ok || uriString.isNullOrBlank()) {
            JarvisVisionProxyActivity.discardTempFile(expectedId)
            activeRequestId = null
            val isCancel = errorCode == "user_cancelled" || errorCode == "proxy_destroyed"
            infoView?.text = if (isCancel) "已取消，未读取图片也未发送" else "图片读取未完成（${errorCode ?: "unknown"}），未发送"
            callbacks.onVisionDebugEvent(if (isCancel) "vision_cancelled" else "vision_pick_error", errorCode ?: "", 0)
            return
        }
        readAndPreviewUri(expectedId, Uri.parse(uriString), activeMode)
    }

    private fun readAndPreviewUri(expectedId: String, uri: Uri, mode: String) {
        callbacks.onVisionDebugEvent("vision_preview_decoding", mode, 0)
        fetchJob?.cancel()
        fetchJob = callbacks.sessionScope().launch {
            val outcome = withContext(Dispatchers.IO) {
                try {
                    val raw = if (mode == JarvisVisionProxyActivity.MODE_CAMERA) {
                        val f = JarvisVisionProxyActivity.consumeTempFile(expectedId)
                            ?: return@withContext AndroidVisionImageProcessor.Outcome.Failure("temp_missing", "临时照片文件不存在或已清理")
                        try {
                            VisionImagePolicy.readCapped(FileInputStream(f), VisionImagePolicy.MAX_SOURCE_BYTES)
                                ?: return@withContext AndroidVisionImageProcessor.Outcome.Failure("too_large", "照片超过 10MB 上限，已拒绝处理")
                        } finally {
                            runCatching { if (f.exists()) f.delete() }
                        }
                    } else {
                        if (!VisionImagePolicy.isAllowedExternalContentUri(uri.scheme, uri.authority, context.packageName)) {
                            return@withContext AndroidVisionImageProcessor.Outcome.Failure("self_or_scheme_uri", "已拦截非法或自指来源 URI")
                        }
                        val stream = runCatching { context.contentResolver.openInputStream(uri) }.getOrNull()
                            ?: return@withContext AndroidVisionImageProcessor.Outcome.Failure("uri_open_failed", "无法打开所选图片（可能已被移动）")
                        stream.use { s ->
                            VisionImagePolicy.readCapped(s, VisionImagePolicy.MAX_SOURCE_BYTES)
                                ?: return@withContext AndroidVisionImageProcessor.Outcome.Failure("too_large", "图片超过 10MB 上限，已拒绝处理")
                        }
                    }
                    AndroidVisionImageProcessor.processBytes(raw)
                } catch (t: Throwable) {
                    AndroidVisionImageProcessor.Outcome.Failure("read_error", "读取失败（${t.javaClass.simpleName}）")
                } finally {
                    JarvisVisionProxyActivity.consumeTempFile(expectedId)?.let { f -> runCatching { if (f.exists()) f.delete() } }
                }
            }

            if (released || activeRequestId != expectedId) {
                if (outcome is AndroidVisionImageProcessor.Outcome.Success) outcome.image.jpegBytes.fill(0)
                return@launch
            }
            activeRequestId = null
            when (outcome) {
                is AndroidVisionImageProcessor.Outcome.Success -> {
                    clearPreviewBitmapOnly()
                    pendingImage = outcome.image
                    val img = outcome.image
                    val bmp = runCatching { BitmapFactory.decodeByteArray(img.jpegBytes, 0, img.jpegBytes.size) }.getOrNull()
                    previewBitmap = bmp
                    if (bmp != null) thumbView?.setImageBitmap(bmp)
                    infoView?.text = "本地预览 ${img.width}×${img.height}（原图 ${img.sourceWidth}×${img.sourceHeight}）· 已去EXIF · ${img.jpegBytes.size / 1024}KB · 未发送\n点下方 OCR/解释/翻译/总结或提问发送"
                    callbacks.onVisionDebugEvent("vision_preview_ready", "ok", img.jpegBytes.size)
                }

                is AndroidVisionImageProcessor.Outcome.Failure -> {
                    clearPendingBytesOnly()
                    infoView?.text = "未能预览（${outcome.code}）：${outcome.message}"
                    callbacks.onVisionDebugEvent("vision_preview_failed", outcome.code, 0)
                }
            }
        }
    }

    fun onVisionAction(action: VisionPromptPolicy.Action, explicitQuestion: String? = null) {
        if (released) return
        val gate = callbacks.checkVisionGate()
        if (!gate.allowed) {
            val hadImage = pendingImage != null
            clearAndCancel("gate_blocked")
            infoView?.text = "敏感上下文，已清除图片且未发送（${gate.code}）"
            callbacks.onVisionDebugEvent("vision_ai_blocked", gate.code, if (hadImage) 1 else 0)
            return
        }
        val image = pendingImage
        if (image == null && visionSession == null) {
            infoView?.text = "请先拍照或选图完成本地预览，再点动作确认发送"
            return
        }
        if (image == null && action != VisionPromptPolicy.Action.ASK) {
            infoView?.text = "原图字节已释放，请直接输入追问文字并点「提问/追问」，或选新图"
            return
        }
        val userQ = explicitQuestion ?: callbacks.getQuestionText()
        val translateLabel = VisionPromptPolicy.translateTargetInstruction(AppPrefs.defaultInstance().kimi.translateTarget.getValue())

        val imagePart: AiImagePart?
        val modelText: String
        val storeText: String
        val kind: AiTurnKind
        if (image != null) {
            val cleanJpeg = image.jpegBytes.copyOf()
            imagePart = AiImagePart("image/jpeg", Base64.encodeToString(cleanJpeg, Base64.NO_WRAP))
            cleanJpeg.fill(0)
            modelText = VisionPromptPolicy.modelUserText(action, userQ, translateLabel)
            storeText = VisionPromptPolicy.storeUserText(action, userQ, image.width, image.height, image.exifStripped)
            kind = if (visionSession == null) AiTurnKind.NEW_TOPIC else AiTurnKind.FOLLOW_UP
        } else {
            imagePart = null
            modelText = userQ.trim().take(500).ifBlank { "请继续结合刚才的图片回答" }
            storeText = "[图像追问·纯文字] $modelText"
            kind = AiTurnKind.FOLLOW_UP
        }

        aiJob?.cancel()
        val sid = visionSession?.sessionId ?: visionSessionId
        val prefs = AppPrefs.defaultInstance()
        val providerId = AiProviderId.fromWire(prefs.kimi.chatProvider.getValue())
        val ep = ProviderEndpointResolver.resolve(context, providerId, vision = imagePart != null)
        if (ep.apiKey.isNullOrBlank()) {
            infoView?.text = "未配置 ${providerId.displayName} API Key，图片未发送"
            return
        }
        val turnSeq = ++visionTurnSeq
        val imageByteCount = image?.jpegBytes?.size ?: 0
        aiJob = callbacks.sessionScope().launch {
            val result = try {
                callbacks.runner().runTurn(
                    RunTurnParams(
                        sessionId = sid,
                        source = AiSessionSource.SCREEN_IMAGE,
                        existingSession = visionSession,
                        userText = modelText,
                        storeUserText = storeText,
                        kind = kind,
                        provider = providerId,
                        endpoint = RunnerEndpoint(ep.baseUrl, ep.apiKey, ep.model),
                        baseSystemPrompt = VisionPromptPolicy.SYSTEM_PROMPT,
                        length = AiAnswerLength.STANDARD,
                        deepMode = false,
                        image = imagePart,
                        allowNetwork = true,
                        allowPersist = true,
                        isStale = { released || visionTurnSeq != turnSeq },
                        onPartial = { partial -> callbacks.showAnswerText(partial, true) },
                    ),
                )
            } finally {
                clearPendingImageAfterTurn(keepNote = true)
            }
            when (result) {
                is AiSessionResult.Ok -> {
                    visionSession = result.session
                    callbacks.onSessionUpdated(result.session)
                    callbacks.showAnswerText(result.answerText, false)
                    infoView?.text = "已发送并释放原图字节（历史仅存文字）· 可继续输入追问"
                    callbacks.onVisionDebugEvent("vision_ai_done", action.wire, result.answerText.length)
                }

                is AiSessionResult.Failed -> {
                    callbacks.showAnswerText(result.message, false)
                    infoView?.text = "请求失败（${result.errorType}），未自动换厂商，可重试或追问"
                    callbacks.onVisionDebugEvent("vision_ai_failed", result.errorType, imageByteCount)
                }

                is AiSessionResult.Blocked -> {
                    callbacks.showAnswerText(result.message, false)
                    callbacks.onVisionDebugEvent("vision_ai_blocked", result.code, 0)
                }

                is AiSessionResult.Stale -> Unit
            }
        }
    }

    fun clearAndCancel(reason: String) {
        visionTurnSeq++
        fetchJob?.cancel()
        fetchJob = null
        aiJob?.cancel()
        aiJob = null
        val req = activeRequestId
        activeRequestId = null
        if (req != null) {
            JarvisVisionProxyActivity.discardTempFile(req)
            callbacks.onExternalCaptureFinished(req)
        }
        val cb = proxyCallbackRef
        if (cb != null && JarvisVisionProxyActivity.pendingCallback === cb) JarvisVisionProxyActivity.pendingCallback = null
        proxyCallbackRef = null
        clearPendingBytesOnly()
        clearPreviewBitmapOnly()
        visionSession = null
        visionSessionId = "jarvis-vision-" + UUID.randomUUID().toString()
        if (!released) {
            infoView?.text = "已取消并清除本地预览（未发送）"
        }
        callbacks.onVisionDebugEvent("vision_cleared", reason, 0)
    }

    private fun clearPendingImageAfterTurn(keepNote: Boolean) {
        clearPendingBytesOnly()
        // Release full-size preview bitmap as well; thumbnail keeps tiny downsampled preview if needed -> clear all image pixels.
        clearPreviewBitmapOnly()
        thumbView?.setImageDrawable(null)
        if (keepNote && !released) infoView?.text = "图片字节已从内存清除（0图片入库）· 可直接文字追问或选新图"
    }

    private fun clearPendingBytesOnly() {
        pendingImage?.let { runCatching { it.jpegBytes.fill(0) } }
        pendingImage = null
    }

    private fun clearPreviewBitmapOnly() {
        thumbView?.setImageDrawable(null)
        previewBitmap?.let { bmp -> if (!bmp.isRecycled) runCatching { bmp.recycle() } }
        previewBitmap = null
    }

    private fun releaseViewsOnly() {
        rootBox?.let { v -> (v.parent as? ViewGroup)?.let { runCatching { it.removeView(v) } } }
        rootBox = null
        thumbView = null
        infoView = null
        buttonRefs.clear()
    }

    fun releaseAll() {
        released = true
        clearAndCancel("release_all")
        releaseViewsOnly()
    }

    fun debugButtons(): Map<String, View> = buttonRefs.toMap()

    fun debugHasPendingImage(): Boolean = pendingImage != null

    fun debugPendingImageMaxEdge(): Int = pendingImage?.let { maxOf(it.width, it.height) } ?: 0

    fun debugPendingImageExifStripped(): Boolean = pendingImage?.exifStripped == true

    fun debugPendingBytes(): Int = pendingImage?.jpegBytes?.size ?: 0

    fun debugIsSectionVisible(): Boolean = rootBox?.visibility == View.VISIBLE

    /** Debug-only synthetic image carrying fake GPS EXIF APP1 segment, routed through real cache temp file + processor. */
    fun debugLoadSyntheticImageForTest() {
        if (!BuildConfig.DEBUG || released) return
        clearAndCancel("debug_synthetic_load")
        released = false
        val reqId = "synthetic-" + UUID.randomUUID().toString()
        activeRequestId = reqId
        activeMode = JarvisVisionProxyActivity.MODE_PICK
        infoView?.text = "正在处理本地合成测试图（非相册图片）…"
        fetchJob = callbacks.sessionScope().launch {
            val outcome = withContext(Dispatchers.IO) {
                val dir = File(context.cacheDir, "jarvis_camera_tmp").apply { mkdirs() }
                val tmp = File(dir, "synthetic_${System.currentTimeMillis()}.jpg")
                try {
                    val bmp = Bitmap.createBitmap(640, 360, Bitmap.Config.ARGB_8888)
                    val canvas = Canvas(bmp)
                    canvas.drawColor(Color.rgb(30, 40, 70))
                    val paint = Paint().apply {
                        color = Color.WHITE
                        textSize = 38f
                        isAntiAlias = true
                    }
                    canvas.drawText("SYNTHETIC VISION CARD", 40f, 120f, paint)
                    canvas.drawText("CODE 7391 - PUBLIC TEST", 40f, 200f, paint)
                    canvas.drawText("合成公开测试图", 40f, 280f, paint)
                    val rawBos = ByteArrayOutputStream()
                    bmp.compress(Bitmap.CompressFormat.JPEG, 95, rawBos)
                    bmp.recycle()
                    val plainJpeg = rawBos.toByteArray()
                    // Insert fake EXIF APP1 segment right after SOI (FF D8) to prove stripper removes GPS metadata.
                    val exifPayload = "Exif\u0000\u0000GPS_LATITUDE_SECRET_31_2304".toByteArray(Charsets.ISO_8859_1)
                    val segLen = exifPayload.size + 2
                    val app1 = byteArrayOf(0xFF.toByte(), 0xE1.toByte(), ((segLen shr 8) and 0xFF).toByte(), (segLen and 0xFF).toByte()) + exifPayload
                    val withExif = ByteArray(plainJpeg.size + app1.size)
                    plainJpeg.copyInto(withExif, 0, 0, 2)
                    app1.copyInto(withExif, 2)
                    plainJpeg.copyInto(withExif, 2 + app1.size, 2, plainJpeg.size)
                    tmp.writeBytes(withExif)
                    val rawRead = VisionImagePolicy.readCapped(FileInputStream(tmp), VisionImagePolicy.MAX_SOURCE_BYTES)
                        ?: return@withContext AndroidVisionImageProcessor.Outcome.Failure("too_large", "synthetic too large")
                    AndroidVisionImageProcessor.processBytes(rawRead)
                } catch (t: Throwable) {
                    AndroidVisionImageProcessor.Outcome.Failure("synthetic_error", t.javaClass.simpleName)
                } finally {
                    runCatching { if (tmp.exists()) tmp.delete() }
                }
            }
            if (released || activeRequestId != reqId) return@launch
            activeRequestId = null
            when (outcome) {
                is AndroidVisionImageProcessor.Outcome.Success -> {
                    val img = outcome.image
                    pendingImage = img
                    val bmp = runCatching { BitmapFactory.decodeByteArray(img.jpegBytes, 0, img.jpegBytes.size) }.getOrNull()
                    previewBitmap = bmp
                    if (bmp != null) thumbView?.setImageBitmap(bmp)
                    infoView?.text = "合成图本地预览 ${img.width}×${img.height} · EXIF已剥离 · ${img.jpegBytes.size / 1024}KB · 未发送"
                    callbacks.onVisionDebugEvent("vision_synthetic_preview_ready", "exif_stripped", img.jpegBytes.size)
                }

                is AndroidVisionImageProcessor.Outcome.Failure -> {
                    infoView?.text = "合成图处理失败：${outcome.message}"
                    callbacks.onVisionDebugEvent("vision_synthetic_failed", outcome.code, 0)
                }
            }
        }
    }
}
