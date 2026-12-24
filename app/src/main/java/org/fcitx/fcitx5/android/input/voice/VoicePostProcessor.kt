/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.voice

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber

/** 语音识别文本后处理器接口（在 onFinal 与最终上屏之间串行执行）。 */
internal interface VoicePostProcessor {
    suspend fun process(text: String): String
}

/**
 * 本地零延迟文本规整器：
 * - [stripTrailingPeriod]：去掉单句末尾孤立句号（`。` / `.`，保留省略号 `...`）。
 * - [panguSpacing]：在中日韩汉字与 ASCII 字母/数字之间自动插入空格（盘古之白）。
 */
internal class BasicTextPostProcessor(
    private val stripTrailingPeriod: Boolean,
    private val panguSpacing: Boolean
) : VoicePostProcessor {

    override suspend fun process(text: String): String {
        var out = text.trim()
        if (out.isEmpty()) return out
        if (panguSpacing) {
            out = applyPanguSpacing(out)
        }
        if (stripTrailingPeriod) {
            out = stripSingleTrailingPeriod(out)
        }
        return out
    }

    companion object {
        private val CJK_BEFORE_ASCII = Regex("([\\u4E00-\\u9FFF\\u3400-\\u4DBF])([A-Za-z0-9])")
        private val ASCII_BEFORE_CJK = Regex("([A-Za-z0-9])([\\u4E00-\\u9FFF\\u3400-\\u4DBF])")

        fun applyPanguSpacing(input: String): String = input
            .replace(CJK_BEFORE_ASCII, "$1 $2")
            .replace(ASCII_BEFORE_CJK, "$1 $2")

        fun stripSingleTrailingPeriod(input: String): String = when {
            input.endsWith("。") && !input.endsWith("。。") -> input.dropLast(1)
            input.endsWith(".") && !input.endsWith("..") -> input.dropLast(1)
            else -> input
        }
    }
}

/**
 * 可选 OpenAI-Compatible LLM 文本润色后处理器（默认关闭）。
 *
 * 强降级 SLA：8 秒硬超时，任何网络/HTTP/解析失败或返回空串均静默降级为原始 ASR 文本，
 * 绝不因 LLM 故障丢失用户已识别的语音。
 */
internal class LlmPolishPostProcessor(
    private val baseUrl: String,
    private val apiKey: String,
    private val model: String,
    private val systemPrompt: String
) : VoicePostProcessor {

    companion object {
        const val DEFAULT_BASE_URL = "https://api.openai.com/v1"
        const val DEFAULT_MODEL = "gpt-4o-mini"
        const val DEFAULT_SYSTEM_PROMPT =
            "你是语音输入润色助手。请去除口语重复与语气词、修正明显同音错别字并整理标点，" +
                "严格保持原意且不扩写，只直接输出整理后的最终文本。"

        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

        fun normalizeChatEndpoint(rawUrl: String): String {
            val trimmed = rawUrl.trim().trimEnd('/')
            if (trimmed.isBlank()) return "$DEFAULT_BASE_URL/chat/completions"
            return when {
                trimmed.endsWith("/chat/completions", ignoreCase = true) -> trimmed
                trimmed.endsWith("/v1", ignoreCase = true) -> "$trimmed/chat/completions"
                else -> "$trimmed/v1/chat/completions"
            }
        }
    }

    override suspend fun process(text: String): String {
        val raw = text.trim()
        if (raw.isEmpty() || apiKey.isBlank()) return raw

        return withContext(Dispatchers.IO) {
            try {
                val prompt = systemPrompt.ifBlank { DEFAULT_SYSTEM_PROMPT }
                val payload = JSONObject().apply {
                    put("model", model.ifBlank { DEFAULT_MODEL })
                    put("temperature", 0.1)
                    put("messages", JSONArray().apply {
                        put(JSONObject().apply {
                            put("role", "system")
                            put("content", prompt)
                        })
                        put(JSONObject().apply {
                            put("role", "user")
                            put("content", raw)
                        })
                    })
                }.toString()

                val req = Request.Builder()
                    .url(normalizeChatEndpoint(baseUrl))
                    .addHeader("Authorization", "Bearer ${apiKey.stripNonHeaderChars()}")
                    .post(payload.toRequestBody(JSON_MEDIA))
                    .build()

                val call = VoiceHttpClients.llmClient.newCall(req)
                val cancelHandle = coroutineContext[Job]?.invokeOnCompletion { cause ->
                    if (cause != null) call.cancel()
                }
                try {
                    call.execute().use { resp ->
                        if (!resp.isSuccessful) {
                            Timber.w("LLM polish HTTP ${resp.code}, falling back to raw ASR text")
                            return@withContext raw
                        }
                        val body = resp.body.string()
                        val polished = JSONObject(body)
                            .optJSONArray("choices")
                            ?.optJSONObject(0)
                            ?.optJSONObject("message")
                            ?.optString("content", "")
                            ?.trim()
                            .orEmpty()
                        polished.ifBlank { raw }
                    }
                } finally {
                    cancelHandle?.dispose()
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Timber.w(t, "LLM polish failed, falling back to raw ASR text")
                raw
            }
        }
    }
}

/** 按当前偏好组装后处理管线。 */
internal object VoicePostProcessPipeline {
    fun applyLocalOnly(rawText: String, prefs: AppPrefs): String {
        val v = prefs.voice
        var out = rawText.trim()
        if (out.isEmpty()) return out
        if (v.voicePostPanguSpacing.getValue()) {
            out = BasicTextPostProcessor.applyPanguSpacing(out)
        }
        if (v.voicePostStripTrailingPeriod.getValue()) {
            out = BasicTextPostProcessor.stripSingleTrailingPeriod(out)
        }
        return out
    }

    fun buildLlmFromPrefs(prefs: AppPrefs): LlmPolishPostProcessor? {
        val v = prefs.voice
        if (!v.voicePostLlmEnabled.getValue() || v.voicePostLlmApiKey.getValue().isBlank()) {
            return null
        }
        return LlmPolishPostProcessor(
            baseUrl = v.voicePostLlmBaseUrl.getValue(),
            apiKey = v.voicePostLlmApiKey.getValue(),
            model = v.voicePostLlmModel.getValue(),
            systemPrompt = v.voicePostLlmPrompt.getValue()
        )
    }

    fun buildFromPrefs(prefs: AppPrefs): List<VoicePostProcessor> {
        val v = prefs.voice
        val processors = mutableListOf<VoicePostProcessor>()
        val stripPeriod = v.voicePostStripTrailingPeriod.getValue()
        val pangu = v.voicePostPanguSpacing.getValue()
        if (stripPeriod || pangu) {
            processors += BasicTextPostProcessor(stripPeriod, pangu)
        }
        if (v.voicePostLlmEnabled.getValue() && v.voicePostLlmApiKey.getValue().isNotBlank()) {
            processors += LlmPolishPostProcessor(
                baseUrl = v.voicePostLlmBaseUrl.getValue(),
                apiKey = v.voicePostLlmApiKey.getValue(),
                model = v.voicePostLlmModel.getValue(),
                systemPrompt = v.voicePostLlmPrompt.getValue()
            )
        }
        return processors
    }

    suspend fun run(rawText: String, processors: List<VoicePostProcessor>): String {
        var current = rawText
        for (p in processors) {
            if (current.isBlank()) break
            current = p.process(current)
        }
        return current
    }
}
