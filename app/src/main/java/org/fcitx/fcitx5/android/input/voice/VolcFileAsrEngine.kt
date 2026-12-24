/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.voice

import android.content.Context
import android.util.Base64
import android.util.Base64OutputStream
import kotlinx.coroutines.CoroutineScope
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import org.fcitx.fcitx5.android.R
import org.json.JSONObject
import java.util.UUID

/**
 * 火山引擎文件识别引擎（非流式，AUC v3 flash）。
 *
 * - 采用流式 [RequestBody] 直接将 WAV 头与 PCM 分块经 [Base64OutputStream] 编入 JSON，
 *   避免在 IME 进程堆上连续拷贝 PCM/WAV/Base64/JSON 字符串导致 OOM。
 * - 检查 HTTP 状态码及火山业务响应头 `X-Api-Status-Code`。
 */
internal class VolcFileAsrEngine(
    context: Context,
    scope: CoroutineScope,
    /** 鉴权值（useNewAuth/apiKey/appKey/accessKey），至少一组就绪。 */
    private val auth: VolcAuthValues,
    /** 模型 enum（提供 resourceId）。 */
    private val model: VolcAsrModelEnum,
    /** 去口语化开关。 */
    private val enableDdc: Boolean,
    listener: StreamingAsrEngine.Listener
) : BaseFileAsrEngine(
    context = context,
    scope = scope,
    maxPcmBytes = MAX_PCM_BYTES,
    listener = listener
) {

    companion object {
        private const val VOLC_ENDPOINT =
            "https://openspeech.bytedance.com/api/v3/auc/bigmodel/recognize/flash"

        /** PCM 缓冲上限（对齐 SF：16kHz/16bit/mono ≈ 32KB/s，≈10min）。 */
        private const val MAX_PCM_BYTES = 19_200_000

        /** 火山 OpenSpeech AUC v3 成功码与静音无语音码。 */
        private const val VOLC_STATUS_OK = "20000000"
        private const val VOLC_STATUS_SILENT_AUDIO = "20000003"

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }

    override val logTag: String = "Volc"

    override fun validateStart(): String? =
        if (!auth.hasCredentials()) context.getString(R.string.voice_error_volc_unavailable) else null

    override fun timeoutErrorMessage(): String =
        context.getString(R.string.voice_error_volc_timeout)

    override suspend fun processAudio(pcmChunks: List<ByteArray>, totalBytes: Int) {
        val request = Request.Builder()
            .url(VOLC_ENDPOINT)
            .volcHeaders(
                auth = auth,
                resourceId = model.resourceId,
                requestId = UUID.randomUUID().toString()
            )
            .post(buildStreamingRequestBody(pcmChunks, totalBytes))
            .build()

        val response = executeCall(request) ?: return
        response.use { resp ->
            if (!resp.isSuccessful) {
                val msg = resp.header("X-Api-Message") ?: resp.message
                listener.onError(
                    context.getString(
                        R.string.voice_error_volc_http,
                        resp.code,
                        msg.take(120)
                    )
                )
                return@use
            }
            // 火山 OpenSpeech v3 业务错误可能随 HTTP 200 返回，通过 X-Api-Status-Code 区分
            val apiStatus = resp.header("X-Api-Status-Code")
            if (apiStatus != null && apiStatus != VOLC_STATUS_OK) {
                if (apiStatus == VOLC_STATUS_SILENT_AUDIO) {
                    listener.onFinal("")
                    return@use
                }
                val msg = resp.header("X-Api-Message").orEmpty().ifBlank { "status=$apiStatus" }
                listener.onError(
                    context.getString(
                        R.string.voice_error_volc_http,
                        apiStatus.toIntOrNull() ?: resp.code,
                        msg.take(120)
                    )
                )
                return@use
            }
            val bodyStr = resp.body.string()
            val text = try {
                val obj = JSONObject(bodyStr)
                if (obj.has("result")) {
                    obj.getJSONObject("result").optString("text", "")
                } else {
                    ""
                }
            } catch (_: Throwable) {
                ""
            }
            listener.onFinal(text)
        }
    }

    /**
     * 流式构建火山引擎 JSON 请求体：
     * {user:{uid:<appKey>}, audio:{data:<b64wav>,format:"wav",rate:16000,bits:16,channel:1},
     *  request:{model_name:"bigmodel",enable_itn:true,enable_punc:true,enable_ddc:<bool>}}
     */
    private fun buildStreamingRequestBody(
        pcmChunks: List<ByteArray>,
        totalPcmBytes: Int
    ): RequestBody = object : RequestBody() {
        override fun contentType(): MediaType = JSON_MEDIA_TYPE
        override fun isOneShot(): Boolean = true

        override fun writeTo(sink: BufferedSink) {
            val uidJson = JSONObject.quote(auth.appKey)
            sink.writeUtf8("{\"user\":{\"uid\":$uidJson},\"audio\":{\"data\":\"")
            // NO_CLOSE：关闭 Base64OutputStream 时只刷出 Base64 尾块，不关闭底层 Okio sink
            Base64OutputStream(
                sink.outputStream(),
                Base64.NO_WRAP or Base64.NO_CLOSE
            ).use { b64Out ->
                writeWavHeader(b64Out, totalPcmBytes)
                for (chunk in pcmChunks) {
                    b64Out.write(chunk)
                }
            }
            sink.writeUtf8(
                "\",\"format\":\"wav\",\"rate\":$SAMPLE_RATE,\"bits\":$BITS_PER_SAMPLE," +
                    "\"channel\":$CHANNELS},\"request\":{\"model_name\":\"bigmodel\"," +
                    "\"enable_itn\":true,\"enable_punc\":true,\"enable_ddc\":$enableDdc}}"
            )
        }
    }
}
