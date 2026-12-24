/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.voice

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.fcitx.fcitx5.android.R
import java.io.File
import kotlin.coroutines.coroutineContext

/**
 * 本地 SenseVoice 文件式 ASR 引擎（零网络）。
 *
 * - [start]：轻量检查模型文件存在；异步 IO 协程内先经 [SenseVoiceModelManager.checkStatus]
 *   确认完整性通过后再预热 JNI OfflineRecognizer，避免损坏模型进入 native 层。
 * - [stop]：直接从 PCM 分块转为 FloatArray（不拼中间 ByteArray），经
 *   [SenseVoiceRecognizerManager.decodeOffline] 解码并回调。
 */
internal class SenseVoiceFileAsrEngine(
    context: Context,
    scope: CoroutineScope,
    listener: VoiceAsrEngine.Listener
) : BaseFileAsrEngine(
    context = context,
    scope = scope,
    maxPcmBytes = MAX_PCM_BYTES,
    listener = listener
) {

    companion object {
        /**
         * PCM 缓冲上限：16kHz/16bit/mono ≈ 32KB/s × 180s = 3min。
         * 本地 decode 为不可中断 JNI，上限收至 3min 控制解码耗时与瞬时堆占用。
         */
        private const val MAX_PCM_BYTES = 5_760_000

        /**
         * 本地 decode 超时：totalBytes/32 = 音频毫秒（32KB/s），
         * RTF×2 余量 + 30s 基础，封顶 180s（防等 recognizer mutex 无界悬挂）。
         */
        private const val DECODE_TIMEOUT_BASE_MS = 30_000L
        private const val DECODE_TIMEOUT_MAX_MS = 180_000L
    }

    override val logTag: String = "SV"

    override fun validateStart(): String? =
        if (!SenseVoiceModelManager.modelFilesExist(context)) {
            context.getString(R.string.voice_error_sv_model_missing)
        } else {
            null
        }

    override fun onStarted() {
        // 预热 OfflineRecognizer（首次加载 ~1-2s JNI）：在 IO 协程内先校验 SHA-256
        // （命中 hashCache 时 <1ms），确保绝不把损坏/截断的 ONNX 喂给原生层
        val appCtx = context.applicationContext
        scope.launch(Dispatchers.IO) {
            if (SenseVoiceModelManager.checkStatus(appCtx) !is SvModelStatus.Ready) return@launch
            val dir = SenseVoiceModelManager.modelDir(appCtx)
            SenseVoiceRecognizerManager.warmUp(
                modelPath = File(dir, SenseVoiceModelSpec.MODEL_FILE).absolutePath,
                tokensPath = File(dir, SenseVoiceModelSpec.TOKENS_FILE).absolutePath
            )
        }
    }

    override fun timeoutErrorMessage(): String =
        context.getString(R.string.voice_error_sv_timeout)

    override suspend fun processAudio(pcmChunks: List<ByteArray>, totalBytes: Int) {
        val dir = SenseVoiceModelManager.modelDir(context)
        val modelPath = File(dir, SenseVoiceModelSpec.MODEL_FILE).absolutePath
        val tokensPath = File(dir, SenseVoiceModelSpec.TOKENS_FILE).absolutePath

        val status = SenseVoiceModelManager.checkStatus(context)
        if (status !is SvModelStatus.Ready) {
            val msg = when (status) {
                is SvModelStatus.IntegrityError ->
                    context.getString(R.string.voice_error_sv_integrity, status.fileName)
                else ->
                    context.getString(R.string.voice_error_sv_model_missing)
            }
            listener.onError(msg)
            return
        }

        val samples = pcmChunksToFloatArray(pcmChunks, totalBytes)
        if (samples.isEmpty()) {
            listener.onFinal("")
            return
        }
        if (cancelRequested) return

        val segments = VoiceAudioSegmenter.segmentByEnergyPause(samples, SAMPLE_RATE)
        val timeoutMs = (totalBytes / 32L * 2 + DECODE_TIMEOUT_BASE_MS)
            .coerceAtMost(DECODE_TIMEOUT_MAX_MS)
        val decodedSegments = withTimeoutOrNull(timeoutMs) {
            val texts = ArrayList<String>(segments.size)
            for (seg in segments) {
                coroutineContext.ensureActive()
                if (cancelRequested) return@withTimeoutOrNull null
                val segText = SenseVoiceRecognizerManager.decodeOffline(
                    modelPath = modelPath,
                    tokensPath = tokensPath,
                    samples = seg,
                    sampleRate = SAMPLE_RATE
                )
                if (segText.isNotBlank()) {
                    texts.add(segText.trim())
                }
            }
            texts
        }
        if (cancelRequested) return
        if (decodedSegments == null) {
            listener.onError(timeoutErrorMessage())
            return
        }
        coroutineContext.ensureActive()
        listener.onFinal(VoiceAudioSegmenter.joinSegments(decodedSegments))
    }
}

/**
 * 直接将 PCM 分块（s16le）转换为 FloatArray[-1..1]，
 * 省去先拼成连续 ByteArray 的一次大堆分配，并正确处理分块边界上的奇数字节。
 */
internal fun pcmChunksToFloatArray(chunks: List<ByteArray>, totalBytes: Int): FloatArray {
    val sampleCount = totalBytes / 2
    if (sampleCount <= 0) return FloatArray(0)
    val out = FloatArray(sampleCount)
    var outIdx = 0
    var hasCarry = false
    var carryLo = 0
    for (chunk in chunks) {
        var offset = 0
        val len = chunk.size
        if (len == 0) continue
        if (hasCarry) {
            val s = (chunk[0].toInt() shl 8) or carryLo
            out[outIdx++] = (s / 32768.0f).coerceIn(-1f, 1f)
            hasCarry = false
            offset = 1
        }
        while (offset + 1 < len && outIdx < sampleCount) {
            val s = (chunk[offset + 1].toInt() shl 8) or (chunk[offset].toInt() and 0xFF)
            out[outIdx++] = (s / 32768.0f).coerceIn(-1f, 1f)
            offset += 2
        }
        if (offset < len && outIdx < sampleCount) {
            carryLo = chunk[offset].toInt() and 0xFF
            hasCarry = true
        }
    }
    return out
}
