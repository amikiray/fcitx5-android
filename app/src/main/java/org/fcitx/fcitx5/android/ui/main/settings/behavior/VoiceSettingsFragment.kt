/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2025-2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.ui.main.settings.behavior

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceScreen
import androidx.preference.TwoStatePreference
import kotlinx.coroutines.launch
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.prefs.ManagedPreferenceFragment
import org.fcitx.fcitx5.android.input.voice.SenseVoiceModelManager
import org.fcitx.fcitx5.android.input.voice.VoiceAudioPipeline
import org.fcitx.fcitx5.android.input.voice.VoiceInputAudioCapture

class VoiceSettingsFragment : ManagedPreferenceFragment(AppPrefs.getInstance().voice) {

    private var micPermissionPreference: Preference? = null

    private val micPermissionRequest =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            refreshMicPermissionSummary()
        }

    private val btPermissionRequest =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (!granted) {
                AppPrefs.getInstance().voice.voicePreferBluetoothMic.setValue(false)
                findPreference<TwoStatePreference>(BT_MIC_PREF_KEY)?.isChecked = false
            }
        }

    private val modelImportLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            val ctx = context ?: return@registerForActivityResult
            if (uri != null) {
                SenseVoiceModelManager.importFromUri(ctx, uri)
            }
        }

    override fun onPreferenceUiCreated(screen: PreferenceScreen) {
        val ctx = screen.context
        // 抽取所有由 ManagedPreferenceProvider 生成的偏好项，按功能域重新归类到 PreferenceCategory，
        // 保持设置页层次清晰（ManagedPreferenceVisibilityEvaluator 的 findPreference 仍递归生效）
        val generated = mutableMapOf<String, Preference>()
        while (screen.preferenceCount > 0) {
            val pref = screen.getPreference(0)
            screen.removePreference(pref)
            pref.key?.let { generated[it] = pref }
        }

        // 1. 通用与权限
        val generalCat = PreferenceCategory(ctx).apply {
            isIconSpaceReserved = false
            setTitle(R.string.voice_settings_group_general)
        }
        screen.addPreference(generalCat)
        generalCat.addPreference(Preference(ctx).apply {
            key = "voice_settings_hint"
            isIconSpaceReserved = false
            isSelectable = false
            setTitle(R.string.voice_settings_hint)
        })
        micPermissionPreference = Preference(ctx).apply {
            key = "voice_mic_permission"
            isIconSpaceReserved = false
            setTitle(R.string.voice_mic_permission)
            setOnPreferenceClickListener {
                if (VoiceInputAudioCapture.hasPermission(ctx)) {
                    startActivity(
                        Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.fromParts("package", ctx.packageName, null)
                        )
                    )
                } else {
                    micPermissionRequest.launch(Manifest.permission.RECORD_AUDIO)
                }
                true
            }
        }.also { generalCat.addPreference(it) }
        generated.remove("preferred_voice_input")?.let { generalCat.addPreference(it) }
        refreshMicPermissionSummary()

        // 2. 录音与交互
        val audioCat = PreferenceCategory(ctx).apply {
            isIconSpaceReserved = false
            setTitle(R.string.voice_settings_group_audio)
        }
        screen.addPreference(audioCat)
        AUDIO_KEYS.forEach { key ->
            generated.remove(key)?.let { audioCat.addPreference(it) }
        }
        // 蓝牙麦开关在 Android 12+ 开启时主动请求 BLUETOOTH_CONNECT 权限
        audioCat.findPreference<TwoStatePreference>(BT_MIC_PREF_KEY)
            ?.setOnPreferenceChangeListener { _, newValue ->
                if (newValue == true &&
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    !VoiceAudioPipeline.hasBluetoothConnectPermission(ctx)
                ) {
                    btPermissionRequest.launch(Manifest.permission.BLUETOOTH_CONNECT)
                }
                true
            }

        // 3. 文本后处理
        val postCat = PreferenceCategory(ctx).apply {
            isIconSpaceReserved = false
            setTitle(R.string.voice_settings_group_post)
        }
        val postPrefs = POST_KEYS.mapNotNull { generated.remove(it) }

        // 4. 引擎专属配置（剩余全部偏好项归入此处）
        val engineCat = PreferenceCategory(ctx).apply {
            isIconSpaceReserved = false
            setTitle(R.string.voice_settings_group_engine)
        }
        screen.addPreference(engineCat)
        generated.values.forEach { engineCat.addPreference(it) }

        if (postPrefs.isNotEmpty()) {
            screen.addPreference(postCat)
            postPrefs.forEach { postCat.addPreference(it) }
        }

        // SenseVoice 手动导入本地 zip 模型
        screen.findPreference<Preference>(SV_IMPORT_PREF_KEY)?.setOnPreferenceClickListener {
            modelImportLauncher.launch(arrayOf("application/zip", "application/octet-stream", "*/*"))
            true
        }

        // SenseVoice 下载/导入进度订阅
        screen.findPreference<Preference>(SV_DOWNLOAD_PREF_KEY)?.let { pref ->
            lifecycleScope.launch {
                SenseVoiceModelManager.downloadState.collect { state ->
                    pref.summary = when (state) {
                        is SenseVoiceModelManager.DownloadState.Downloading ->
                            getString(R.string.voice_sv_model_downloading, state.progressPercent)
                        SenseVoiceModelManager.DownloadState.Verifying ->
                            getString(R.string.voice_sv_model_verifying)
                        SenseVoiceModelManager.DownloadState.Ready ->
                            getString(R.string.voice_sv_model_status_ready)
                        is SenseVoiceModelManager.DownloadState.Error ->
                            getString(R.string.voice_sv_model_error, state.message)
                        SenseVoiceModelManager.DownloadState.Idle ->
                            getString(
                                if (SenseVoiceModelManager.modelFilesExist(pref.context)) {
                                    R.string.voice_sv_model_status_ready
                                } else {
                                    R.string.voice_sv_model_status_missing
                                }
                            )
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshMicPermissionSummary()
    }

    private fun refreshMicPermissionSummary() {
        val ctx = context ?: return
        micPermissionPreference?.setSummary(
            if (VoiceInputAudioCapture.hasPermission(ctx)) {
                R.string.voice_mic_permission_granted
            } else {
                R.string.voice_mic_permission_denied
            }
        )
    }

    companion object {
        private const val SV_DOWNLOAD_PREF_KEY = "voice_input_sv_download_model"
        private const val SV_IMPORT_PREF_KEY = "voice_input_sv_import_model"
        private const val BT_MIC_PREF_KEY = "voice_prefer_bluetooth_mic"

        private val AUDIO_KEYS = listOf(
            "voice_audio_focus_mode",
            "voice_prefer_bluetooth_mic",
            "voice_vad_auto_stop",
            "voice_input_preview_mode"
        )

        private val POST_KEYS = listOf(
            "voice_post_strip_trailing_period",
            "voice_post_pangu_spacing",
            "voice_post_llm_enabled",
            "voice_post_llm_base_url",
            "voice_post_llm_api_key",
            "voice_post_llm_model",
            "voice_post_llm_prompt"
        )
    }
}
