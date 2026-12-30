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
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.osfans.trime.data.voice.AsrModelStatus
import com.osfans.trime.data.voice.LocalAsrModelStore
import com.osfans.trime.data.voice.SherpaModelSpec
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Offline streaming recognition engine using sherpa-onnx OnlineRecognizer + AudioRecord.
 * Partial results are preview-only; a single non-blank final text is emitted via onFinal on stop.
 * Cancel/switch-away increments session generation so late callbacks are dropped and never commit.
 */
class SherpaOnnxVoiceEngine(
    private val context: Context,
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
    private val decodeExecutor: ExecutorService = Executors.newSingleThreadExecutor { r -> Thread(r, "sherpa-asr-decode") }

    @Volatile private var recognizer: OnlineRecognizer? = null

    @Volatile private var generation: Int = 0

    @Volatile private var active: Boolean = false

    private val stopRequested = AtomicBoolean(false)
    private val cancelRequested = AtomicBoolean(false)
    private val sessionLock = Any()
    private var audioRecord: AudioRecord? = null
    private var stream: OnlineStream? = null
    private var captureThread: Thread? = null

    private fun postIfCurrent(gen: Int, block: () -> Unit) {
        mainHandler.post {
            if (gen == generation) block()
        }
    }

    @Synchronized
    private fun ensureRecognizer(gen: Int): OnlineRecognizer {
        recognizer?.let { return it }
        val dir = LocalAsrModelStore.modelDir(appContext)
        val cfg = OnlineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
            modelConfig = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(
                    encoder = java.io.File(dir, SherpaModelSpec.ENCODER_NAME).absolutePath,
                    decoder = java.io.File(dir, SherpaModelSpec.DECODER_NAME).absolutePath,
                    joiner = java.io.File(dir, SherpaModelSpec.JOINER_NAME).absolutePath,
                ),
                tokens = java.io.File(dir, SherpaModelSpec.TOKENS_NAME).absolutePath,
                numThreads = 2,
                debug = false,
                provider = "cpu",
            ),
            enableEndpoint = false,
            decodingMethod = "greedy_search",
        )
        val r = OnlineRecognizer(null, cfg)
        recognizer = r
        return r
    }

    /** Preloads model off main thread; also used by benchmark and settings preload. */
    fun preloadAsync() {
        val gen = generation
        decodeExecutor.execute {
            runCatching {
                if (LocalAsrModelStore.inspect(appContext, verifyHash = true) == AsrModelStatus.Ready) {
                    postIfCurrent(gen) { listener.onModelStateChanged("正在后台预热本地模型…") }
                    ensureRecognizer(gen)
                    postIfCurrent(gen) { listener.onModelStateChanged("本地模型已加载到内存") }
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun start() {
        stopInternal(postNothing = true)
        val gen = ++generation
        stopRequested.set(false)
        cancelRequested.set(false)
        active = true

        decodeExecutor.execute {
            var rec: AudioRecord? = null
            var st: OnlineStream? = null
            try {
                postIfCurrent(gen) { listener.onModelStateChanged("正在校验本地模型文件…") }
                val status = LocalAsrModelStore.inspect(appContext, verifyHash = true)
                if (status !is AsrModelStatus.Ready) {
                    postIfCurrent(gen) { listener.onError("本地模型未就绪：${LocalAsrModelStore.statusSummary(status)}。请到「设置 → 语音/语音识别」下载或导入模型，或切换回系统识别服务。") }
                    return@execute
                }
                postIfCurrent(gen) { listener.onModelStateChanged("正在加载本地离线模型…") }
                val r = ensureRecognizer(gen)
                if (gen != generation || cancelRequested.get()) return@execute

                st = r.createStream("")
                val minBuf = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                if (minBuf <= 0) throw IllegalStateException("AudioRecord 最小缓冲区不可用（$minBuf）")
                val bufBytes = maxOf(minBuf * 2, 6400)
                val source = MediaRecorder.AudioSource.VOICE_RECOGNITION
                val created = AudioRecord(source, 16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufBytes)
                if (created.state != AudioRecord.STATE_INITIALIZED) {
                    created.release()
                    throw IllegalStateException("AudioRecord 初始化失败，请检查麦克风占用情况")
                }
                rec = created
                synchronized(sessionLock) {
                    if (gen != generation || cancelRequested.get()) {
                        runCatching { created.release() }
                        runCatching { st?.release() }
                        return@execute
                    }
                    audioRecord = created
                    stream = st
                }

                created.startRecording()
                postIfCurrent(gen) { listener.onMicReady() }

                val chunkShorts = ShortArray(1600) // 100 ms @ 16kHz
                val floatBuf = FloatArray(chunkShorts.size)
                var lastText = ""
                while (!stopRequested.get() && !cancelRequested.get() && gen == generation) {
                    val n = created.read(chunkShorts, 0, chunkShorts.size)
                    if (n > 0) {
                        for (i in 0 until n) floatBuf[i] = chunkShorts[i] / 32768.0f
                        st.acceptWaveform(floatBuf.copyOf(n), 16000)
                        while (r.isReady(st)) r.decode(st)
                        val t = r.getResult(st).text.trim()
                        if (t != lastText) {
                            lastText = t
                            if (t.isNotEmpty() && !stopRequested.get()) postIfCurrent(gen) { listener.onPartial(t) }
                        }
                    } else if (n < 0) {
                        throw IllegalStateException("麦克风读取错误 AudioRecord code=$n")
                    }
                }

                if (!cancelRequested.get() && gen == generation) {
                    st.inputFinished()
                    while (r.isReady(st)) r.decode(st)
                    val finalText = r.getResult(st).text.trim()
                    postIfCurrent(gen) {
                        active = false
                        listener.onFinal(finalText)
                    }
                }
            } catch (oom: OutOfMemoryError) {
                postIfCurrent(gen) { listener.onError("本地模型内存不足（OutOfMemoryError），已停止收音；请重试或切换回系统识别服务") }
            } catch (t: Throwable) {
                if (!cancelRequested.get()) {
                    postIfCurrent(gen) { listener.onError("本地离线识别失败：${t.message ?: t.javaClass.simpleName}") }
                }
            } finally {
                synchronized(sessionLock) {
                    audioRecord = null
                    stream = null
                }
                runCatching { rec?.stop() }
                runCatching { rec?.release() }
                runCatching { st?.release() }
                active = false
            }
        }
    }

    fun stop() {
        if (!active) return
        stopRequested.set(true)
        synchronized(sessionLock) {
            runCatching { audioRecord?.stop() }
        }
    }

    fun cancel() {
        stopInternal(postNothing = true)
    }

    private fun stopInternal(postNothing: Boolean) {
        generation++
        cancelRequested.set(true)
        stopRequested.set(true)
        synchronized(sessionLock) {
            runCatching { audioRecord?.stop() }
        }
        active = false
    }

    fun release() {
        stopInternal(postNothing = true)
        runCatching {
            decodeExecutor.execute {
                runCatching { recognizer?.release() }
                recognizer = null
            }
        }
        decodeExecutor.shutdown()
    }
}
