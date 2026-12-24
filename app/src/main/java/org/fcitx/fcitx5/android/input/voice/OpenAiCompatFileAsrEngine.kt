/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.voice

import android.content.Context
import androidx.annotation.StringRes
import kotlinx.coroutines.CoroutineScope
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import org.fcitx.fcitx5.android.R
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

/**
 * 通用 OpenAI Audio Transcriptions (`/v1/audio/transcriptions`) 兼容文件转写引擎。
 *
 * 同时支撑：
 * - SiliconFlow 免费通道（固定端点 + 用户自有/内置双轨 API Key）
 * - 通用 OpenAI 兼容渠道（OpenAI Whisper、Groq、Fireworks、自建 faster-whisper / Speaches / LocalAI）
 */
internal class OpenAiCompatFileAsrEngine(
    context: Context,
    scope: CoroutineScope,
    private val endpointUrl: String,
    private val apiKey: String,
    private val model: String,
    private val language: String = "",
    private val prompt: String = "",
    private val allowEmptyApiKey: Boolean = false,
    override val logTag: String = "OpenAI-ASR",
    @StringRes private val unavailableMsgRes: Int = R.string.voice_error_openai_unavailable,
    @StringRes private val timeoutMsgRes: Int = R.string.voice_error_openai_timeout,
    @StringRes private val httpErrorMsgRes: Int = R.string.voice_error_openai_http,
    listener: VoiceAsrEngine.Listener
) : BaseFileAsrEngine(
    context = context,
    scope = scope,
    maxPcmBytes = MAX_PCM_BYTES,
    listener = listener
) {

    companion object {
        const val DEFAULT_ENDPOINT = "https://api.openai.com/v1/audio/transcriptions"
        const val DEFAULT_MODEL = "whisper-1"
        const val SF_ENDPOINT = "https://api.siliconflow.cn/v1/audio/transcriptions"
        const val DEFAULT_SF_FREE_MODEL = "FunAudioLLM/SenseVoiceSmall"

        /** PCM 缓冲上限：16kHz/16bit/mono ≈ 32KB/s，19.2MB ≈ 10min。 */
        private const val MAX_PCM_BYTES = 19_200_000

        /** 规范化用户填写的 Base URL：若未以 `/audio/transcriptions` 结尾则自动补全路径。 */
        fun normalizeEndpoint(rawUrl: String): String {
            val trimmed = rawUrl.trim().trimEnd('/')
            if (trimmed.isBlank()) return DEFAULT_ENDPOINT
            return when {
                trimmed.endsWith("/audio/transcriptions", ignoreCase = true) -> trimmed
                trimmed.endsWith("/v1", ignoreCase = true) -> "$trimmed/audio/transcriptions"
                else -> "$trimmed/v1/audio/transcriptions"
            }
        }
    }

    override fun validateStart(): String? {
        if (endpointUrl.isBlank()) return context.getString(unavailableMsgRes)
        if (!allowEmptyApiKey && apiKey.isBlank()) return context.getString(unavailableMsgRes)
        return null
    }

    override fun timeoutErrorMessage(): String = context.getString(timeoutMsgRes)

    override suspend fun processAudio(pcmChunks: List<ByteArray>, totalBytes: Int) {
        if (!allowEmptyApiKey && apiKey.isBlank()) {
            listener.onError(context.getString(unavailableMsgRes))
            return
        }

        var tmp: File? = null
        try {
            // 流式直写 WAV 头 + PCM 分块至缓存文件（零额外大数组堆分配）
            tmp = File.createTempFile("asr_oai_", ".wav", context.cacheDir)
            FileOutputStream(tmp).buffered().use { out ->
                writeWavHeader(out, totalBytes)
                for (chunk in pcmChunks) {
                    out.write(chunk)
                }
            }
            if (cancelRequested) return

            val multipartBuilder = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("model", model.ifBlank { DEFAULT_MODEL })
                .addFormDataPart(
                    "file",
                    "audio.wav",
                    tmp.asRequestBody("audio/wav".toMediaType())
                )
            language.trim().takeIf { it.isNotEmpty() }?.let {
                multipartBuilder.addFormDataPart("language", it)
            }
            prompt.trim().takeIf { it.isNotEmpty() }?.let {
                multipartBuilder.addFormDataPart("prompt", it)
            }

            val reqBuilder = Request.Builder()
                .url(endpointUrl)
                .post(multipartBuilder.build())
            val sanitizedKey = apiKey.stripNonHeaderChars()
            if (sanitizedKey.isNotEmpty()) {
                reqBuilder.addHeader("Authorization", "Bearer $sanitizedKey")
            }

            val response = executeCall(reqBuilder.build()) ?: return
            response.use { resp ->
                val bodyStr = resp.body.string()
                if (!resp.isSuccessful) {
                    val detail = extractErrorMessage(bodyStr).ifBlank { resp.message }
                    listener.onError(
                        context.getString(httpErrorMsgRes, resp.code, detail.take(120))
                    )
                    return@use
                }
                val text = try {
                    JSONObject(bodyStr).optString("text", "")
                } catch (_: Throwable) {
                    bodyStr.trim()
                }
                listener.onFinal(text)
            }
        } finally {
            tmp?.let { f ->
                if (!f.delete()) f.deleteOnExit()
            }
        }
    }

    private fun extractErrorMessage(bodyStr: String): String = try {
        val obj = JSONObject(bodyStr)
        obj.optJSONObject("error")?.optString("message", "").orEmpty()
            .ifBlank { obj.optString("message", "") }
    } catch (_: Throwable) {
        ""
    }
}

/**
 * 剥离 HTTP 头值中的非法字符（非 ASCII 可见字符 0x20-0x7E）。
 * 凭证内混入控制字符/多字节字符时 okhttp Headers.Builder.add 抛
 * IllegalArgumentException，异常消息内嵌原始值——剥离后既防崩也防泄。
 */
internal fun String.stripNonHeaderChars(): String =
    replace(Regex("[^\\x20-\\x7E]"), "")
