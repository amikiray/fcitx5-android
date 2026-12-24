/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.voice

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.fcitx.fcitx5.android.R
import timber.log.Timber
import java.io.InterruptedIOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 语音文件识别共享 HTTP 客户端：
 * - 单例连接池与线程池，避免每个文件引擎各建一套 OkHttpClient。
 * - 使用 OkHttp 原生 callTimeout(45s) 控制总超时，避免 async+withTimeoutOrNull
 *   取消时子协程异常冒泡导致进程崩溃或 Response 泄漏。
 * - 禁用重定向（followRedirects=false），防带鉴权头跨域转发泄漏。
 */
internal object VoiceHttpClients {
    const val UPLOAD_TIMEOUT_SECONDS = 45L
    const val LLM_TIMEOUT_SECONDS = 8L

    private val sharedBaseClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .followRedirects(false)
            .build()
    }

    val fileAsrClient: OkHttpClient by lazy {
        sharedBaseClient.newBuilder()
            .readTimeout(UPLOAD_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .writeTimeout(UPLOAD_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .callTimeout(UPLOAD_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
    }

    val llmClient: OkHttpClient by lazy {
        sharedBaseClient.newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(LLM_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .writeTimeout(LLM_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .callTimeout(LLM_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
    }

    val streamingClient: OkHttpClient by lazy {
        sharedBaseClient.newBuilder()
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
    }
}

/**
 * 文件式（非流式）ASR 引擎公共基类：统一 PCM 分块缓冲、时长上限截断、
 * stop/cancel 取消状态机、OkHttp Call 中断与超时/异常兜底。
 */
internal abstract class BaseFileAsrEngine(
    protected val context: Context,
    protected val scope: CoroutineScope,
    private val maxPcmBytes: Int,
    protected val listener: VoiceAsrEngine.Listener
) : VoiceAsrEngine {

    companion object {
        const val SAMPLE_RATE = 16000
        const val BITS_PER_SAMPLE = 16
        const val CHANNELS = 1
        const val WAV_HEADER_SIZE = 44

        /**
         * 将 44 字节标准 RIFF PCM WAV 头直接写入 [out]，
         * 供各引擎流式写出 PCM 分块而无需在堆上拼装整块 WAV 数组。
         */
        fun writeWavHeader(
            out: OutputStream,
            pcmDataSize: Int,
            sampleRate: Int = SAMPLE_RATE,
            channels: Int = CHANNELS,
            bitsPerSample: Int = BITS_PER_SAMPLE
        ) {
            val totalSize = WAV_HEADER_SIZE + pcmDataSize
            val byteRate = sampleRate * channels * bitsPerSample / 8
            val blockAlign = (channels * bitsPerSample / 8).toShort()
            val header = ByteBuffer.allocate(WAV_HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray(Charsets.US_ASCII))
                putInt(totalSize - 8)
                put("WAVE".toByteArray(Charsets.US_ASCII))
                put("fmt ".toByteArray(Charsets.US_ASCII))
                putInt(16)
                putShort(1)
                putShort(channels.toShort())
                putInt(sampleRate)
                putInt(byteRate)
                putShort(blockAlign)
                putShort(bitsPerSample.toShort())
                put("data".toByteArray(Charsets.US_ASCII))
                putInt(pcmDataSize)
            }
            out.write(header.array())
        }
    }

    private val running = AtomicBoolean(false)
    private val pcmBuffer = ArrayList<ByteArray>()
    private val bufferLock = Any()
    private var bufferedBytes = 0

    @Volatile private var durationCapped = false
    @Volatile private var workJob: Job? = null
    @Volatile private var activeCall: Call? = null
    @Volatile protected var cancelRequested = false
        private set

    override val isRunning: Boolean get() = running.get()

    protected abstract val logTag: String

    /** 校验启动前置条件；返回 null 表示通过，否则返回向用户展示的错误文案。 */
    protected abstract fun validateStart(): String?

    /** start() 成功置位后的可选钩子（如本地模型预热）。 */
    protected open fun onStarted() {}

    /** 在 IO 协程内处理采集到的非空 PCM 分块并自行回调 listener.onFinal / onError。 */
    protected abstract suspend fun processAudio(pcmChunks: List<ByteArray>, totalBytes: Int)

    /** 网络/执行超时错误文案（由子类提供对应渠道提示）。 */
    protected abstract fun timeoutErrorMessage(): String

    override fun start() {
        if (running.get()) return
        val error = validateStart()
        if (error != null) {
            listener.onError(error)
            return
        }
        synchronized(bufferLock) {
            pcmBuffer.clear()
            bufferedBytes = 0
        }
        durationCapped = false
        cancelRequested = false
        running.set(true)
        onStarted()
    }

    override fun appendPcm(pcm: ByteArray) {
        if (!running.get()) return
        synchronized(bufferLock) {
            if (bufferedBytes + pcm.size > maxPcmBytes) {
                durationCapped = true
                return
            }
            pcmBuffer.add(pcm)
            bufferedBytes += pcm.size
        }
    }

    override fun stop() {
        if (!running.compareAndSet(true, false)) return
        try {
            listener.onStopped()
        } catch (t: Throwable) {
            Timber.e(t, "$logTag onStopped notify failed")
        }
        workJob = scope.launch(Dispatchers.IO) {
            val chunks: List<ByteArray>
            val totalBytes: Int
            synchronized(bufferLock) {
                chunks = ArrayList(pcmBuffer)
                totalBytes = bufferedBytes
                pcmBuffer.clear()
                bufferedBytes = 0
            }
            if (cancelRequested) return@launch
            if (durationCapped) {
                durationCapped = false
                Timber.d("$logTag pcm capped, processing $totalBytes bytes")
            }
            if (totalBytes == 0) {
                listener.onFinal("")
                return@launch
            }
            try {
                processAudio(chunks, totalBytes)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: InterruptedIOException) {
                if (cancelRequested) return@launch
                Timber.w(e, "$logTag timed out")
                listener.onError(timeoutErrorMessage())
            } catch (t: Throwable) {
                if (cancelRequested) return@launch
                Timber.e(t, "$logTag file ASR failed")
                listener.onError(
                    context.getString(R.string.voice_error_failed) +
                        ": ${t.message.orEmpty().take(120)}"
                )
            } finally {
                activeCall = null
            }
        }
    }

    override fun cancel() {
        cancelRequested = true
        activeCall?.cancel()
        workJob?.cancel()
        workJob = null
        if (!running.compareAndSet(true, false)) return
        synchronized(bufferLock) {
            pcmBuffer.clear()
            bufferedBytes = 0
        }
        durationCapped = false
        try {
            listener.onFinal("")
        } catch (t: Throwable) {
            Timber.e(t, "$logTag cancel final notify failed")
        }
    }

    /**
     * 执行 HTTP 请求并与 [cancel] 协同：
     * 在 newCall 与赋值窗口之间复查 [cancelRequested]，确保废弃会话的音频不会外发；
     * 若已被取消返回 null，调用方直接退出即可。
     */
    protected fun executeCall(request: Request): Response? {
        if (cancelRequested) return null
        val call = VoiceHttpClients.fileAsrClient.newCall(request)
        activeCall = call
        if (cancelRequested) {
            activeCall = null
            call.cancel()
            return null
        }
        return try {
            call.execute()
        } finally {
            activeCall = null
        }
    }
}
