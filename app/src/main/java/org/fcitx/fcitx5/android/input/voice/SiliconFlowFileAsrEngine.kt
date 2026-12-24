/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.voice

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import org.fcitx.fcitx5.android.BuildConfig
import org.fcitx.fcitx5.android.R
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

/**
 * SiliconFlow 文件转写引擎（非流式）。
 *
 * - 录音期间按帧缓冲 PCM，停止后流式写出 WAV 临时文件并经 multipart POST 上传，
 *   避免在堆上额外分配整块 PCM/WAV 数组。
 * - 所有构造参数由 VoiceInputManager 注入，不读取 Prefs/SharedPreferences。
 */
internal class SiliconFlowFileAsrEngine(
    context: Context,
    scope: CoroutineScope,
    /** 用户自有 SF key（可为空串）；优先于 BuildConfig 内置 key。 */
    private val userApiKey: String,
    /** 识别模型 id（如 "FunAudioLLM/SenseVoiceSmall"）。 */
    private val model: String,
    listener: StreamingAsrEngine.Listener
) : BaseFileAsrEngine(
    context = context,
    scope = scope,
    maxPcmBytes = MAX_PCM_BYTES,
    listener = listener
) {

    companion object {
        private const val SF_ENDPOINT = "https://api.siliconflow.cn/v1/audio/transcriptions"

        /**
         * PCM 缓冲上限：16kHz/16bit/mono ≈ 32KB/s，19.2MB ≈ 10min。
         * SF 接口单文件上限 50MB，且低端机 IME 进程有 OOM 风险。
         */
        private const val MAX_PCM_BYTES = 19_200_000
    }

    override val logTag: String = "SF"

    override fun validateStart(): String? =
        if (resolveApiKey() == null) context.getString(R.string.voice_error_sf_unavailable) else null

    override fun timeoutErrorMessage(): String =
        context.getString(R.string.voice_error_sf_timeout)

    override suspend fun processAudio(pcmChunks: List<ByteArray>, totalBytes: Int) {
        val key = resolveApiKey()
        if (key == null) {
            listener.onError(context.getString(R.string.voice_error_sf_unavailable))
            return
        }

        var tmp: File? = null
        try {
            // 流式直写 WAV 头 + PCM 分块至缓存文件（零额外大数组堆分配，且 multipart 具备精确 Content-Length）
            tmp = File.createTempFile("asr_sf_", ".wav", context.cacheDir)
            FileOutputStream(tmp).buffered().use { out ->
                writeWavHeader(out, totalBytes)
                for (chunk in pcmChunks) {
                    out.write(chunk)
                }
            }
            if (cancelRequested) return

            val resolvedModel = model.ifBlank { DEFAULT_SF_FREE_MODEL }
            val multipart = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("model", resolvedModel)
                .addFormDataPart(
                    "file",
                    "audio.wav",
                    tmp.asRequestBody("audio/wav".toMediaType())
                )
                .build()

            val request = Request.Builder()
                .url(SF_ENDPOINT)
                // 剥离非 ASCII 可见字符：非法头值会让 okhttp 抛异常，
                // 其异常消息内嵌原始凭证值，可能经 toast/logcat 泄漏
                .addHeader("Authorization", "Bearer ${key.stripNonHeaderChars()}")
                .post(multipart)
                .build()

            val response = executeCall(request) ?: return
            response.use { resp ->
                val bodyStr = resp.body.string()
                if (!resp.isSuccessful) {
                    val detail = try {
                        JSONObject(bodyStr).optString("message", "")
                    } catch (_: Throwable) {
                        ""
                    }
                    listener.onError(
                        context.getString(
                            R.string.voice_error_sf_http,
                            resp.code,
                            detail.ifBlank { resp.message }.take(120)
                        )
                    )
                    return@use
                }
                val text = try {
                    JSONObject(bodyStr).optString("text", "")
                } catch (_: Throwable) {
                    ""
                }
                listener.onFinal(text)
            }
        } finally {
            tmp?.let { f ->
                if (!f.delete()) f.deleteOnExit()
            }
        }
    }

    /**
     * 解析生效的 API key（不写入日志）。
     * 返回 null 表示用户自有 key 与内置 key 均为空。
     */
    private fun resolveApiKey(): String? {
        if (userApiKey.isNotBlank()) return userApiKey
        val builtin = BuildConfig.SF_FREE_API_KEY
        if (builtin.isNotBlank()) return builtin
        return null
    }
}

/** v1 默认免费模型（与 BiBi DEFAULT_SF_FREE_ASR_MODEL 保持一致）。 */
internal const val DEFAULT_SF_FREE_MODEL = "FunAudioLLM/SenseVoiceSmall"

/**
 * 剥离 HTTP 头值中的非法字符（非 ASCII 可见字符 0x20-0x7E）。
 * 凭证内混入控制字符/多字节字符时 okhttp Headers.Builder.add 抛
 * IllegalArgumentException，异常消息内嵌原始值——剥离后既防崩也防泄。
 */
internal fun String.stripNonHeaderChars(): String =
    replace(Regex("[^\\x20-\\x7E]"), "")
