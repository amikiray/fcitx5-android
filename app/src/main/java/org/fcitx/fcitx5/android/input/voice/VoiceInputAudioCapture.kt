/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import androidx.core.content.ContextCompat
import org.fcitx.fcitx5.android.R
import timber.log.Timber
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.math.sqrt

/** 单帧音频特征（每 ~100ms 一次），供波形显示与能量/过零率 VAD 共用。 */
data class AudioFrameMetrics(
    val rms: Int,
    val zcr: Float
)

/**
 * 麦克风 PCM 采集器（16kHz / 16bit / mono）：
 * - 优先使用 [MediaRecorder.AudioSource.VOICE_RECOGNITION]，初始化失败自动回退 MIC。
 * - 自动协调 [VoiceAudioPipeline]（AudioFocus + 可选蓝牙麦）与硬件 [NoiseSuppressor]。
 * - 采集线程退出前原子释放 AudioRecord/NoiseSuppressor/AudioPipeline，避免并发 release。
 */
class VoiceInputAudioCapture(
    private val context: Context,
    private val config: Config = Config(),
    private val audioFocusMode: VoiceAudioFocusMode = VoiceAudioFocusMode.Duck,
    private val preferBluetoothMic: Boolean = false,
    private val onPcm: (ByteArray, Int, Int, Long) -> Unit,
    private val onLevel: ((Int) -> Unit)? = null,
    private val onMetrics: ((AudioFrameMetrics) -> Unit)? = null,
    private val onError: (String) -> Unit,
) {
    data class Config(
        val sampleRate: Int = DEFAULT_SAMPLE_RATE,
        val bitsPerSample: Int = DEFAULT_BITS_PER_SAMPLE,
        val channels: Int = DEFAULT_CHANNELS,
    )

    companion object {
        const val DEFAULT_SAMPLE_RATE = 16000
        const val DEFAULT_BITS_PER_SAMPLE = 16
        const val DEFAULT_CHANNELS = 1

        // 权限撤回看门狗：连续 ~1s（10×100ms 帧）rms 低于阈值才复查权限
        private const val SILENT_RMS_THRESHOLD = 5
        private const val SILENT_FRAME_LIMIT = 10

        fun hasPermission(context: Context): Boolean =
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
    }

    private val pipeline = VoiceAudioPipeline(context)
    private val recorderRef = AtomicReference<AudioRecord?>(null)
    private val suppressorRef = AtomicReference<NoiseSuppressor?>(null)
    @Volatile private var worker: Thread? = null
    @Volatile private var running = false

    fun start(): Boolean {
        if (!hasPermission(context)) {
            onError(context.getString(R.string.voice_error_no_permission))
            return false
        }
        val minBuf = AudioRecord.getMinBufferSize(
            config.sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) {
            onError(context.getString(R.string.voice_error_audio_minbuf, minBuf))
            return false
        }

        val preferredBtDevice = pipeline.acquire(audioFocusMode, preferBluetoothMic)
        val rec = createAudioRecordWithFallback(minBuf)
        if (rec == null) {
            pipeline.release()
            return false
        }

        if (preferredBtDevice != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            runCatching { rec.setPreferredDevice(preferredBtDevice) }
                .onFailure { Timber.w(it, "setPreferredDevice(bluetooth) failed") }
        }

        // 可用时挂载硬件降噪（厂商不支持或抛异常则静默跳过）
        runCatching {
            if (NoiseSuppressor.isAvailable()) {
                NoiseSuppressor.create(rec.audioSessionId)?.let { ns ->
                    ns.enabled = true
                    suppressorRef.set(ns)
                }
            }
        }.onFailure { Timber.d(it, "NoiseSuppressor unavailable") }

        recorderRef.set(rec)
        running = true
        try {
            rec.startRecording()
        } catch (e: IllegalStateException) {
            releaseResources()
            running = false
            onError(context.getString(R.string.voice_error_audio_start_failed, e.message))
            return false
        }

        val chunkSamples = config.sampleRate / 10
        val chunkBytes = chunkSamples * config.bitsPerSample / 8 * config.channels
        val buf = ByteArray(chunkBytes)
        val startedAt = System.currentTimeMillis()

        worker = thread(name = "voice-input-capture", isDaemon = true) {
            runCatching {
                android.os.Process.setThreadPriority(
                    android.os.Process.THREAD_PRIORITY_URGENT_AUDIO
                )
            }
            var silentFrames = 0
            try {
                while (running) {
                    val activeRec = recorderRef.get() ?: break
                    val read = activeRec.read(buf, 0, chunkBytes)
                    if (read < 0) {
                        Timber.w("AudioRecord.read error=$read")
                        if (running) {
                            onError(context.getString(R.string.voice_error_audio_read, read))
                        }
                        break
                    }
                    if (read == 0) continue
                    val pts = System.currentTimeMillis() - startedAt
                    onPcm(buf, 0, read, pts)
                    val metrics = computeMetrics(buf, read)
                    onLevel?.invoke(metrics.rms)
                    onMetrics?.invoke(metrics)
                    silentFrames =
                        if (metrics.rms < SILENT_RMS_THRESHOLD) silentFrames + 1 else 0
                    if (silentFrames >= SILENT_FRAME_LIMIT && !hasPermission(context)) {
                        Timber.w("RECORD_AUDIO revoked mid-session, stopping capture")
                        if (running) {
                            onError(context.getString(R.string.voice_error_no_permission))
                        }
                        break
                    }
                }
            } catch (e: Throwable) {
                Timber.w(e, "capture thread crashed")
                if (running) {
                    onError(
                        context.getString(R.string.voice_error_failed) +
                            ": ${e.message.orEmpty().take(80)}"
                    )
                }
            } finally {
                running = false
                releaseResources()
            }
        }
        Timber.i(
            "VoiceInputAudioCapture started: config=$config minBuf=$minBuf " +
                "bt=${preferredBtDevice != null} ns=${suppressorRef.get() != null}"
        )
        return true
    }

    fun stop() {
        running = false
        // 先 stop() 唤醒阻塞中的 read()，待采集线程退出后再释放全部原生资源
        try {
            recorderRef.get()?.stop()
        } catch (_: Exception) {
        }
        worker?.let {
            try {
                it.join(300)
            } catch (_: InterruptedException) {
            }
        }
        worker = null
        releaseResources()
    }

    private fun releaseResources() {
        suppressorRef.getAndSet(null)?.let { ns ->
            try {
                ns.release()
            } catch (_: Exception) {
            }
        }
        recorderRef.getAndSet(null)?.let { r ->
            try {
                r.stop()
            } catch (_: Exception) {
            }
            try {
                r.release()
            } catch (_: Exception) {
            }
        }
        pipeline.release()
    }

    /**
     * 优先使用 VOICE_RECOGNITION 音源（启用系统语音识别优化通路），
     * 若个别 ROM 初始化失败则回退到通用 MIC。
     */
    private fun createAudioRecordWithFallback(minBuf: Int): AudioRecord? {
        val sources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC
        )
        var lastException: Exception? = null
        for (source in sources) {
            val rec = try {
                AudioRecord(
                    source,
                    config.sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf * 2,
                )
            } catch (e: SecurityException) {
                onError(context.getString(R.string.voice_error_audio_construct, e.message))
                return null
            } catch (e: IllegalArgumentException) {
                lastException = e
                null
            }
            if (rec != null) {
                if (rec.state == AudioRecord.STATE_INITIALIZED) {
                    return rec
                }
                rec.release()
            }
        }
        if (lastException != null) {
            onError(context.getString(R.string.voice_error_audio_construct, lastException.message))
        } else {
            onError(context.getString(R.string.voice_error_audio_not_init))
        }
        return null
    }

    private fun computeMetrics(buf: ByteArray, len: Int): AudioFrameMetrics {
        if (len < 2) return AudioFrameMetrics(0, 0f)
        val count = len / 2
        var sumSq = 0.0
        var zeroCrossings = 0
        var prevSign = 0
        var i = 0
        while (i < len - 1) {
            val lo = buf[i].toInt() and 0xff
            val hi = buf[i + 1].toInt()
            val s = (hi shl 8) or lo
            sumSq += (s * s).toDouble()
            val sign = if (s >= 0) 1 else -1
            if (prevSign != 0 && sign != prevSign) {
                zeroCrossings++
            }
            prevSign = sign
            i += 2
        }
        val rms = sqrt(sumSq / count).toInt().coerceIn(0, 32767)
        val zcr = if (count > 1) zeroCrossings.toFloat() / (count - 1) else 0f
        return AudioFrameMetrics(rms, zcr)
    }
}
