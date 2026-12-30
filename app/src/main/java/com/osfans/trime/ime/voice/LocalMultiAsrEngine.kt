/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.voice

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineParaformerModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineParaformerModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.osfans.trime.data.voice.AsrModelStatus
import com.osfans.trime.data.voice.LocalModelBundleStore
import com.osfans.trime.data.voice.LocalModelKind
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

object LocalSherpaConfigFactory {
    const val ENCODER_ZIP = "encoder-epoch-99-avg-1.int8.onnx"
    const val DECODER_ZIP = "decoder-epoch-99-avg-1.onnx"
    const val JOINER_ZIP = "joiner-epoch-99-avg-1.int8.onnx"

    fun onlineConfig(kind: LocalModelKind, dir: File): OnlineRecognizerConfig {
        val mc = OnlineModelConfig().apply {
            tokens = File(dir, "tokens.txt").absolutePath
            numThreads = 2
            debug = false
            provider = "cpu"
        }
        when (kind) {
            LocalModelKind.ZIPFORMER -> {
                val transducer = OnlineTransducerModelConfig()
                transducer.encoder = File(dir, ENCODER_ZIP).absolutePath
                transducer.decoder = File(dir, DECODER_ZIP).absolutePath
                transducer.joiner = File(dir, JOINER_ZIP).absolutePath
                mc.transducer = transducer
            }

            LocalModelKind.PARAFORMER_ONLINE -> {
                val pf = OnlineParaformerModelConfig()
                pf.encoder = File(dir, "encoder.int8.onnx").absolutePath
                pf.decoder = File(dir, "decoder.int8.onnx").absolutePath
                mc.paraformer = pf
            }

            else -> throw IllegalArgumentException("not an online kind: $kind")
        }
        return OnlineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
            modelConfig = mc,
            enableEndpoint = false,
            decodingMethod = "greedy_search",
        )
    }

    fun offlineConfig(kind: LocalModelKind, dir: File): OfflineRecognizerConfig {
        require(kind == LocalModelKind.SENSE_VOICE_SMALL) { "unsupported offline kind $kind" }
        val sv = OfflineSenseVoiceModelConfig()
        sv.model = File(dir, "model.int8.onnx").absolutePath
        sv.language = "auto"
        sv.useInverseTextNormalization = true
        val mc = OfflineModelConfig().apply {
            senseVoice = sv
            tokens = File(dir, "tokens.txt").absolutePath
            numThreads = 2
            debug = false
            provider = "cpu"
        }
        return OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
            modelConfig = mc,
            decodingMethod = "greedy_search",
        )
    }
}

/**
 * Hold-space local sherpa engine supporting streaming Zipformer, streaming Paraformer and offline SenseVoice Small.
 * Streaming models emit hold partials and one final on release; SenseVoice Small records to PCM buffer and decodes once on release.
 * Cancel/session end invalidates generation so late callbacks are dropped and mic is released in finally.
 */
class LocalMultiAsrEngine(
    context: Context,
    val kind: LocalModelKind,
    private val listener: Listener,
) {
    interface Listener {
        fun onMicReady()
        fun onPartial(text: String)
        fun onFinal(text: String)
        fun onError(reason: String)
        fun onModelStateChanged(note: String)
    }

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { r -> Thread(r, "sherpa-multi-asr") }

    private class CaptureSession(
        val gen: Int,
        val stopRequested: AtomicBoolean = AtomicBoolean(false),
        val cancelRequested: AtomicBoolean = AtomicBoolean(false),
    )

    @Volatile private var generation: Int = 0

    @Volatile private var currentSession: CaptureSession? = null
    private val sessionLock = Any()
    private var audioRecord: AudioRecord? = null

    private val modelLock = Any()
    private val fullReleased = AtomicBoolean(false)
    private var onlineRecognizer: OnlineRecognizer? = null
    private var offlineRecognizer: OfflineRecognizer? = null

    private val idleUnloadRunnable = Runnable {
        unloadModelsIfIdle()
    }

    companion object {
        const val MAX_CAPTURE_SECONDS = 30
        const val MAX_CAPTURE_SAMPLES = 16000 * MAX_CAPTURE_SECONDS
        const val IDLE_MODEL_UNLOAD_MS = AsrIdlePolicy.IDLE_RELEASE_TIMEOUT_MS
    }

    private fun scheduleIdleModelUnload() {
        mainHandler.removeCallbacks(idleUnloadRunnable)
        mainHandler.postDelayed(idleUnloadRunnable, IDLE_MODEL_UNLOAD_MS)
    }

    private fun unloadModelsSync() {
        synchronized(modelLock) {
            runCatching { onlineRecognizer?.release() }
            onlineRecognizer = null
            runCatching { offlineRecognizer?.release() }
            offlineRecognizer = null
        }
    }

    private fun unloadModelsIfIdle() {
        if (currentSession != null) return
        runCatching {
            executor.execute {
                if (currentSession == null) unloadModelsSync()
            }
        }
    }

    fun releaseModelsForMemoryPressure() {
        mainHandler.removeCallbacks(idleUnloadRunnable)
        unloadModelsIfIdle()
    }

    private fun postIfCurrent(gen: Int, block: () -> Unit) {
        mainHandler.post {
            if (gen == generation) block()
        }
    }

    private fun ensureOnlineRecognizer(gen: Int): OnlineRecognizer? = synchronized(modelLock) {
        onlineRecognizer?.let { return@synchronized it }
        if (fullReleased.get()) return@synchronized null
        val t0 = System.currentTimeMillis()
        postIfCurrent(gen) { listener.onModelStateChanged("正在加载${kind.label}…") }
        val dir = LocalModelBundleStore.modelDir(appContext, kind)
        val cfg = LocalSherpaConfigFactory.onlineConfig(kind, dir)
        val r = OnlineRecognizer(null, cfg)
        onlineRecognizer = r
        val loadMs = System.currentTimeMillis() - t0
        postIfCurrent(gen) { listener.onModelStateChanged("${kind.label} 已加载（${loadMs}ms）") }
        r
    }

    private fun ensureOfflineRecognizer(gen: Int): OfflineRecognizer? = synchronized(modelLock) {
        offlineRecognizer?.let { return@synchronized it }
        if (fullReleased.get()) return@synchronized null
        val t0 = System.currentTimeMillis()
        postIfCurrent(gen) { listener.onModelStateChanged("正在加载 SenseVoiceSmall int8（首次约数秒）…") }
        val dir = LocalModelBundleStore.modelDir(appContext, kind)
        val cfg = LocalSherpaConfigFactory.offlineConfig(kind, dir)
        val r = OfflineRecognizer(null, cfg)
        offlineRecognizer = r
        val loadMs = System.currentTimeMillis() - t0
        postIfCurrent(gen) { listener.onModelStateChanged("SenseVoiceSmall 已加载（${loadMs}ms）") }
        r
    }

    @SuppressLint("MissingPermission")
    fun start() {
        mainHandler.removeCallbacks(idleUnloadRunnable)
        stopInternal()
        val gen = ++generation
        val session = CaptureSession(gen)
        currentSession = session

        executor.execute {
            var rec: AudioRecord? = null
            try {
                if (gen != generation || session.cancelRequested.get()) return@execute
                val status = LocalModelBundleStore.inspect(appContext, kind, verifyHash = true)
                if (status !is AsrModelStatus.Ready) {
                    postIfCurrent(gen) {
                        listener.onError("本地模型未就绪：${LocalModelBundleStore.statusSummary(kind, status)}。请在「设置 → 语音/语音识别」下载所选模型或切换模型/引擎。")
                    }
                    return@execute
                }

                if (kind.isStreaming) {
                    val online = ensureOnlineRecognizer(gen) ?: return@execute
                    if (gen != generation || session.cancelRequested.get()) return@execute
                    val stream = online.createStream("")
                    val minBuf = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                    val created = AudioRecord(
                        MediaRecorder.AudioSource.VOICE_RECOGNITION,
                        16000,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        maxOf(minBuf * 2, 6400),
                    )
                    if (created.state != AudioRecord.STATE_INITIALIZED) {
                        created.release()
                        stream.release()
                        throw IllegalStateException("AudioRecord 初始化失败，请检查麦克风占用")
                    }
                    synchronized(sessionLock) {
                        if (gen != generation || session.cancelRequested.get()) {
                            runCatching { created.release() }
                            runCatching { stream.release() }
                            return@execute
                        }
                        audioRecord = created
                        rec = created
                    }
                    created.startRecording()
                    postIfCurrent(gen) {
                        listener.onMicReady()
                        listener.onPartial("")
                    }
                    val chunk = ShortArray(1600)
                    val fbuf = FloatArray(1600)
                    var lastText = ""
                    while (!session.stopRequested.get() && !session.cancelRequested.get() && gen == generation) {
                        val n = created.read(chunk, 0, chunk.size)
                        if (n > 0) {
                            for (i in 0 until n) fbuf[i] = chunk[i] / 32768.0f
                            stream.acceptWaveform(fbuf.copyOf(n), 16000)
                            while (online.isReady(stream)) online.decode(stream)
                            val t = online.getResult(stream).text.trim()
                            if (t != lastText && t.isNotEmpty() && !session.stopRequested.get()) {
                                lastText = t
                                postIfCurrent(gen) { listener.onPartial(t) }
                            }
                        } else if (n < 0) {
                            if (session.stopRequested.get() || session.cancelRequested.get()) break
                            throw IllegalStateException("麦克风读取错误 code=$n")
                        }
                    }
                    if (!session.cancelRequested.get() && gen == generation) {
                        stream.inputFinished()
                        while (online.isReady(stream)) online.decode(stream)
                        val finalText = online.getResult(stream).text.trim()
                        postIfCurrent(gen) {
                            listener.onFinal(finalText)
                        }
                    }
                    runCatching { stream.release() }
                } else {
                    // Offline SenseVoice Small: preload model first, then record PCM into bounded buffer; decode once on release.
                    val offline = ensureOfflineRecognizer(gen) ?: return@execute
                    if (gen != generation || session.cancelRequested.get()) return@execute
                    val minBuf = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                    val created = AudioRecord(
                        MediaRecorder.AudioSource.VOICE_RECOGNITION,
                        16000,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        maxOf(minBuf * 2, 6400),
                    )
                    if (created.state != AudioRecord.STATE_INITIALIZED) {
                        created.release()
                        throw IllegalStateException("AudioRecord 初始化失败，请检查麦克风占用")
                    }
                    synchronized(sessionLock) {
                        if (gen != generation || session.cancelRequested.get()) {
                            runCatching { created.release() }
                            return@execute
                        }
                        audioRecord = created
                        rec = created
                    }
                    created.startRecording()
                    postIfCurrent(gen) { listener.onMicReady() }
                    val parts = mutableListOf<FloatArray>()
                    val chunk = ShortArray(1600)
                    try {
                        var total = 0
                        while (!session.stopRequested.get() && !session.cancelRequested.get() && gen == generation) {
                            val n = created.read(chunk, 0, chunk.size)
                            if (n > 0) {
                                val remain = MAX_CAPTURE_SAMPLES - total
                                if (remain <= 0) break
                                val take = minOf(n, remain)
                                val f = FloatArray(take)
                                for (i in 0 until take) f[i] = chunk[i] / 32768.0f
                                parts.add(f)
                                total += take
                                if (total >= MAX_CAPTURE_SAMPLES) break
                            } else if (n < 0) {
                                if (session.stopRequested.get() || session.cancelRequested.get()) break
                                throw IllegalStateException("麦克风读取错误 code=$n")
                            }
                        }
                        if (!session.cancelRequested.get() && gen == generation) {
                            val pcm = FloatArray(total)
                            try {
                                var off = 0
                                for (p in parts) {
                                    p.copyInto(pcm, off)
                                    off += p.size
                                }
                                postIfCurrent(gen) { listener.onModelStateChanged("SenseVoiceSmall 正在本地识别（松手解码）…") }
                                val s = offline.createStream()
                                try {
                                    val t0 = System.currentTimeMillis()
                                    s.acceptWaveform(pcm, 16000)
                                    offline.decode(s)
                                    val text = offline.getResult(s).text.trim()
                                    val dt = System.currentTimeMillis() - t0
                                    postIfCurrent(gen) { listener.onModelStateChanged("SenseVoiceSmall 解码完成（${dt}ms）") }
                                    postIfCurrent(gen) {
                                        listener.onFinal(text)
                                    }
                                } finally {
                                    runCatching { s.release() }
                                    pcm.fill(0.0f)
                                }
                            } finally {
                                pcm.fill(0.0f)
                            }
                        }
                    } finally {
                        for (p in parts) p.fill(0.0f)
                        parts.clear()
                        chunk.fill(0)
                    }
                }
            } catch (oom: OutOfMemoryError) {
                postIfCurrent(gen) {
                    listener.onError("本地模型内存不足（OutOfMemoryError），已停止收音")
                }
            } catch (t: Throwable) {
                if (!session.cancelRequested.get()) {
                    postIfCurrent(gen) {
                        listener.onError("本地离线识别失败：${t.message ?: t.javaClass.simpleName}")
                    }
                }
            } finally {
                synchronized(sessionLock) {
                    if (audioRecord === rec) audioRecord = null
                }
                runCatching { rec?.stop() }
                runCatching { rec?.release() }
                if (currentSession === session) {
                    currentSession = null
                }
                if (!fullReleased.get()) scheduleIdleModelUnload()
            }
        }
    }

    fun stop() {
        currentSession?.stopRequested?.set(true)
        synchronized(sessionLock) {
            runCatching { audioRecord?.stop() }
        }
    }

    fun cancel() {
        generation++
        stopInternal()
    }

    private fun stopInternal() {
        currentSession?.let { s ->
            s.cancelRequested.set(true)
            s.stopRequested.set(true)
        }
        synchronized(sessionLock) {
            runCatching { audioRecord?.stop() }
        }
    }

    fun release() {
        if (!fullReleased.compareAndSet(false, true)) return
        mainHandler.removeCallbacks(idleUnloadRunnable)
        stopInternal()
        generation++
        runCatching {
            executor.execute {
                unloadModelsSync()
            }
        }
        executor.shutdown()
    }
}
