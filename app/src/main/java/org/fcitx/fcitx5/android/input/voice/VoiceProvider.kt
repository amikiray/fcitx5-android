/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.voice

import android.content.Context
import androidx.annotation.StringRes
import kotlinx.coroutines.CoroutineScope
import org.fcitx.fcitx5.android.BuildConfig
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.AppPrefs

/**
 * 内置语音引擎提供者描述符：统一承载 ID、显示名称、前置校验与引擎工厂，
 * 让 VoiceInputManager 与设置页列表单源驱动，彻底消除散落的 when(providerId) 分支。
 */
internal interface VoiceProvider {
    val id: String
    @get:StringRes val displayNameRes: Int
    fun validateConfig(context: Context, prefs: AppPrefs): Int?
    fun createEngine(
        context: Context,
        scope: CoroutineScope,
        prefs: AppPrefs,
        listener: VoiceAsrEngine.Listener
    ): VoiceAsrEngine
}

internal object VoiceProviderRegistry {

    private val dashScopeProvider = object : VoiceProvider {
        override val id = VoiceInputManager.BUILTIN_PROVIDER_ID
        override val displayNameRes = R.string.voice_provider_builtin

        override fun validateConfig(context: Context, prefs: AppPrefs): Int? =
            if (prefs.voice.voiceInputDashscopeApiKey.getValue().isBlank()) {
                R.string.voice_error_no_api_key
            } else null

        override fun createEngine(
            context: Context,
            scope: CoroutineScope,
            prefs: AppPrefs,
            listener: VoiceAsrEngine.Listener
        ): VoiceAsrEngine {
            val v = prefs.voice
            val languages = v.voiceInputDashscopeLanguage.getValue()
                .split(',').map { it.trim() }.filter { it.isNotEmpty() }
            return DashscopeStreamAsrEngine(
                context = context,
                scope = scope,
                apiKey = v.voiceInputDashscopeApiKey.getValue(),
                model = v.voiceInputDashscopeModel.getValue().modelId,
                languages = languages,
                keepDialect = v.voiceInputDashscopeKeepDialect.getValue(),
                disfluencyRemoval = v.voiceInputDashscopeDisfluencyRemoval.getValue(),
                prompt = v.voiceInputDashscopePrompt.getValue(),
                wsRealtimeUrl = "wss://maas.qianwenaiapi.com/api-ws/v1/realtime",
                wsInferenceUrl = "wss://maas.qianwenaiapi.com/api-ws/v1/inference",
                listener = listener
            )
        }
    }

    private val siliconFlowProvider = object : VoiceProvider {
        override val id = VoiceInputManager.BUILTIN_SF_PROVIDER_ID
        override val displayNameRes = R.string.voice_provider_siliconflow

        override fun validateConfig(context: Context, prefs: AppPrefs): Int? =
            if (resolveKey(prefs).isBlank()) R.string.voice_error_sf_unavailable else null

        override fun createEngine(
            context: Context,
            scope: CoroutineScope,
            prefs: AppPrefs,
            listener: VoiceAsrEngine.Listener
        ): VoiceAsrEngine = OpenAiCompatFileAsrEngine(
            context = context,
            scope = scope,
            endpointUrl = OpenAiCompatFileAsrEngine.SF_ENDPOINT,
            apiKey = resolveKey(prefs),
            model = prefs.voice.voiceInputSfModel.getValue().modelId,
            logTag = "SF",
            unavailableMsgRes = R.string.voice_error_sf_unavailable,
            timeoutMsgRes = R.string.voice_error_sf_timeout,
            httpErrorMsgRes = R.string.voice_error_sf_http,
            listener = listener
        )

        private fun resolveKey(prefs: AppPrefs): String =
            prefs.voice.voiceInputSfApiKey.getValue().ifBlank { BuildConfig.SF_FREE_API_KEY }
    }

    private val openAiCompatProvider = object : VoiceProvider {
        override val id = VoiceInputManager.BUILTIN_OPENAI_PROVIDER_ID
        override val displayNameRes = R.string.voice_provider_openai_compat

        override fun validateConfig(context: Context, prefs: AppPrefs): Int? {
            val v = prefs.voice
            val endpoint = v.voiceInputOpenAiBaseUrl.getValue()
            val key = v.voiceInputOpenAiApiKey.getValue()
            // 自建内网服务（http://localhost / 192.168 / 10. / 127.）允许空 API Key；公网 HTTPS 须填 Key
            val isLocalSelfHost = endpoint.trim().startsWith("http://", ignoreCase = true)
            if (!isLocalSelfHost && key.isBlank()) {
                return R.string.voice_error_openai_unavailable
            }
            return null
        }

        override fun createEngine(
            context: Context,
            scope: CoroutineScope,
            prefs: AppPrefs,
            listener: VoiceAsrEngine.Listener
        ): VoiceAsrEngine {
            val v = prefs.voice
            val rawUrl = v.voiceInputOpenAiBaseUrl.getValue()
            val isLocalSelfHost = rawUrl.trim().startsWith("http://", ignoreCase = true)
            return OpenAiCompatFileAsrEngine(
                context = context,
                scope = scope,
                endpointUrl = OpenAiCompatFileAsrEngine.normalizeEndpoint(rawUrl),
                apiKey = v.voiceInputOpenAiApiKey.getValue(),
                model = v.voiceInputOpenAiModel.getValue(),
                language = v.voiceInputOpenAiLanguage.getValue(),
                prompt = v.voiceInputOpenAiPrompt.getValue(),
                allowEmptyApiKey = isLocalSelfHost,
                logTag = "OpenAI-ASR",
                unavailableMsgRes = R.string.voice_error_openai_unavailable,
                timeoutMsgRes = R.string.voice_error_openai_timeout,
                httpErrorMsgRes = R.string.voice_error_openai_http,
                listener = listener
            )
        }
    }

    private val volcProvider = object : VoiceProvider {
        override val id = VoiceInputManager.BUILTIN_VOLC_PROVIDER_ID
        override val displayNameRes = R.string.voice_provider_volc

        override fun validateConfig(context: Context, prefs: AppPrefs): Int? {
            val v = prefs.voice
            val auth = VolcAuthValues(
                useNewAuth = v.voiceInputVolcUseNewAuth.getValue(),
                apiKey = v.voiceInputVolcApiKey.getValue(),
                appKey = v.voiceInputVolcAppKey.getValue(),
                accessKey = v.voiceInputVolcAccessKey.getValue()
            )
            return if (auth.hasCredentials()) null else R.string.voice_error_volc_unavailable
        }

        override fun createEngine(
            context: Context,
            scope: CoroutineScope,
            prefs: AppPrefs,
            listener: VoiceAsrEngine.Listener
        ): VoiceAsrEngine {
            val v = prefs.voice
            val auth = VolcAuthValues(
                useNewAuth = v.voiceInputVolcUseNewAuth.getValue(),
                apiKey = v.voiceInputVolcApiKey.getValue(),
                appKey = v.voiceInputVolcAppKey.getValue(),
                accessKey = v.voiceInputVolcAccessKey.getValue()
            )
            val model = v.voiceInputVolcModel.getValue()
            val enableDdc = v.voiceInputVolcDdc.getValue()
            return if (v.voiceInputVolcStreaming.getValue()) {
                VolcSaucStreamAsrEngine(
                    context = context,
                    scope = scope,
                    auth = auth,
                    model = model,
                    enableDdc = enableDdc,
                    listener = listener
                )
            } else {
                VolcFileAsrEngine(
                    context = context,
                    scope = scope,
                    auth = auth,
                    model = model,
                    enableDdc = enableDdc,
                    listener = listener
                )
            }
        }
    }

    private val senseVoiceProvider = object : VoiceProvider {
        override val id = VoiceInputManager.BUILTIN_SV_PROVIDER_ID
        override val displayNameRes = R.string.voice_provider_sensevoice

        override fun validateConfig(context: Context, prefs: AppPrefs): Int? =
            if (!SenseVoiceModelManager.modelFilesExist(context)) {
                R.string.voice_error_sv_model_missing
            } else null

        override fun createEngine(
            context: Context,
            scope: CoroutineScope,
            prefs: AppPrefs,
            listener: VoiceAsrEngine.Listener
        ): VoiceAsrEngine = SenseVoiceFileAsrEngine(
            context = context,
            scope = scope,
            listener = listener
        )
    }

    val all: List<VoiceProvider> = listOf(
        dashScopeProvider,
        siliconFlowProvider,
        openAiCompatProvider,
        volcProvider,
        senseVoiceProvider
    )

    private val byId: Map<String, VoiceProvider> = all.associateBy { it.id }

    fun findById(id: String): VoiceProvider? = byId[id]

    fun isBuiltinId(id: String): Boolean = id in byId
}
