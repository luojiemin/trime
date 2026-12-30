/*
 * SPDX-FileCopyrightText: 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.jarvis.vision

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import androidx.core.content.FileProvider
import java.io.File
import java.util.UUID

/**
 * Minimal non-exported bridge for ACTION_IMAGE_CAPTURE (FileProvider in private cache) and Photo Picker.
 * Zero CAMERA or gallery permissions; temp camera files live in cache/jarvis_camera_tmp and are deleted by caller/cleanup.
 */
class JarvisVisionProxyActivity : Activity() {
    companion object {
        const val EXTRA_MODE = "jarvis_vision_mode"
        const val EXTRA_REQUEST_ID = "jarvis_vision_request_id"
        const val MODE_CAMERA = "camera"
        const val MODE_PICK = "pick"
        private const val RC_VISION = 7321

        @Volatile
        var pendingCallback: ((String, Boolean, String?, String?) -> Unit)? = null

        private val tempLock = Any()
        private val tempFilesByRequest = HashMap<String, File>()

        fun start(context: android.content.Context, mode: String, requestId: String) {
            val intent = Intent(context, JarvisVisionProxyActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(EXTRA_MODE, mode)
                .putExtra(EXTRA_REQUEST_ID, requestId)
            context.startActivity(intent)
        }

        fun consumeTempFile(requestId: String): File? = synchronized(tempLock) {
            tempFilesByRequest.remove(requestId)
        }

        fun discardTempFile(requestId: String) {
            val f = consumeTempFile(requestId) ?: return
            runCatching { if (f.exists()) f.delete() }
        }
    }

    private var requestId = ""
    private var mode = ""
    private var launched = false
    private var delivered = false
    private var deliveredSuccess = false
    private var cameraUri: Uri? = null
    private val grantedPackages = LinkedHashSet<String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestId = intent.getStringExtra(EXTRA_REQUEST_ID).orEmpty()
        mode = intent.getStringExtra(EXTRA_MODE).orEmpty()
        cameraUri = savedInstanceState?.getString("camera_uri")?.let(Uri::parse)
        launched = savedInstanceState?.getBoolean("launched", false) ?: false

        if (requestId.isBlank()) {
            finish()
            return
        }
        if (launched) return
        launched = true

        if (mode == MODE_CAMERA) launchCamera() else launchPicker()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("launched", launched)
        outState.putString("camera_uri", cameraUri?.toString())
    }

    private fun launchCamera() {
        try {
            val dir = File(cacheDir, "jarvis_camera_tmp").apply { mkdirs() }
            val tmp = File(dir, "cap_${UUID.randomUUID().toString().replace("-", "")}.jpg")
            synchronized(tempLock) { tempFilesByRequest[requestId] = tmp }
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", tmp)
            cameraUri = uri
            val intent = Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
                putExtra(MediaStore.EXTRA_OUTPUT, uri)
                addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                clipData = ClipData.newRawUri("jarvis_capture", uri)
            }
            if (intent.resolveActivity(packageManager) == null) {
                failEarly("camera_unavailable")
                return
            }
            val permFlags = Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION
            for (pkg in packageManager.queryIntentActivities(intent, 0).mapNotNull { it.activityInfo?.packageName }) {
                runCatching {
                    grantUriPermission(pkg, uri, permFlags)
                    grantedPackages.add(pkg)
                }
            }
            startActivityForResult(intent, RC_VISION)
        } catch (e: ActivityNotFoundException) {
            failEarly("camera_unavailable")
        } catch (t: Throwable) {
            failEarly("camera_launch_failed_${t.javaClass.simpleName}")
        }
    }

    private fun launchPicker() {
        val primary = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Intent(MediaStore.ACTION_PICK_IMAGES).setType("image/*")
        } else {
            Intent(Intent.ACTION_GET_CONTENT).setType("image/*")
        }
        try {
            startActivityForResult(primary, RC_VISION)
        } catch (_: Exception) {
            try {
                startActivityForResult(Intent(Intent.ACTION_GET_CONTENT).setType("image/*"), RC_VISION)
            } catch (t: Throwable) {
                failEarly("picker_unavailable")
            }
        }
    }

    private fun failEarly(code: String) {
        deliver(false, null, code)
        cleanupTempAndGrants()
        finish()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != RC_VISION) return
        if (resultCode == RESULT_OK) {
            val uriStr = if (mode == MODE_CAMERA) (cameraUri?.toString() ?: data?.data?.toString()) else data?.data?.toString()
            if (!uriStr.isNullOrBlank()) {
                deliver(true, uriStr, null)
            } else {
                JarvisVisionProxyActivity.discardTempFile(requestId)
                deliver(false, null, "empty_result_uri")
            }
        } else {
            JarvisVisionProxyActivity.discardTempFile(requestId)
            deliver(false, null, "user_cancelled")
        }
        revokeCameraGrants()
        finish()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (!delivered && !isChangingConfigurations) {
            JarvisVisionProxyActivity.discardTempFile(requestId)
            deliver(false, null, "proxy_destroyed")
        }
        if (delivered && !deliveredSuccess && !isChangingConfigurations) {
            JarvisVisionProxyActivity.discardTempFile(requestId)
        }
        revokeCameraGrants()
    }

    private fun deliver(ok: Boolean, uri: String?, error: String?) {
        if (delivered) return
        delivered = true
        deliveredSuccess = ok
        val cb = pendingCallback
        pendingCallback = null
        cb?.invoke(requestId, ok, uri, error)
    }

    private fun revokeCameraGrants() {
        if (mode != MODE_CAMERA) return
        val uri = cameraUri ?: return
        val flags = Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION
        runCatching { revokeUriPermission(uri, flags) }
        grantedPackages.clear()
    }

    private fun cleanupTempAndGrants() {
        JarvisVisionProxyActivity.discardTempFile(requestId)
        revokeCameraGrants()
    }
}
