/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import androidx.core.content.ContextCompat
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.ManagedPreferenceEnum
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean

/** 语音录音期间的媒体音频焦点策略。 */
enum class VoiceAudioFocusMode(override val stringRes: Int) : ManagedPreferenceEnum {
    Off(R.string.voice_audio_focus_off),
    Duck(R.string.voice_audio_focus_duck),
    Pause(R.string.voice_audio_focus_pause)
}

/**
 * 语音录音音频通路协调器：
 * - 按用户配置申请/释放 AudioFocus（压低或暂停背景媒体，防串音）。
 * - 可选路由到蓝牙耳机/车载麦克风（API 31+ setCommunicationDevice / 旧版 SCO），
 *   不可用时静默回退内置麦克风，[release] 幂等释放全部系统资源。
 */
internal class VoiceAudioPipeline(private val context: Context) {

    private val audioManager =
        context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val active = AtomicBoolean(false)

    @Volatile private var focusRequest: AudioFocusRequest? = null
    @Volatile private var legacyFocusListener: AudioManager.OnAudioFocusChangeListener? = null
    @Volatile private var usingCommunicationDevice = false
    @Volatile private var usingLegacySco = false

    companion object {
        fun hasBluetoothConnectPermission(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
            return ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    /**
     * 准备音频通路；返回可选的蓝牙输入设备（供 AudioRecord.setPreferredDevice 使用）。
     * 须与 [release] 成对调用（幂等）。
     */
    fun acquire(
        focusMode: VoiceAudioFocusMode,
        preferBluetooth: Boolean
    ): AudioDeviceInfo? {
        val am = audioManager ?: return null
        if (!active.compareAndSet(false, true)) return null

        requestFocus(am, focusMode)

        if (!preferBluetooth) return null
        return acquireBluetoothMic(am)
    }

    fun release() {
        if (!active.compareAndSet(true, false)) return
        val am = audioManager ?: return
        releaseBluetoothMic(am)
        abandonFocus(am)
    }

    private fun requestFocus(am: AudioManager, mode: VoiceAudioFocusMode) {
        if (mode == VoiceAudioFocusMode.Off) return
        val gain = when (mode) {
            VoiceAudioFocusMode.Duck -> AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
            VoiceAudioFocusMode.Pause -> AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE
            VoiceAudioFocusMode.Off -> return
        }
        val listener = AudioManager.OnAudioFocusChangeListener { /* 语音期间不被动中断 */ }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
                val req = AudioFocusRequest.Builder(gain)
                    .setAudioAttributes(attrs)
                    .setOnAudioFocusChangeListener(listener)
                    .setAcceptsDelayedFocusGain(false)
                    .build()
                am.requestAudioFocus(req)
                focusRequest = req
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(listener, AudioManager.STREAM_MUSIC, gain)
                legacyFocusListener = listener
            }
        }.onFailure { Timber.w(it, "AudioFocus request failed") }
    }

    private fun abandonFocus(am: AudioManager) {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                focusRequest?.let { am.abandonAudioFocusRequest(it) }
                focusRequest = null
            } else {
                @Suppress("DEPRECATION")
                legacyFocusListener?.let { am.abandonAudioFocus(it) }
                legacyFocusListener = null
            }
        }.onFailure { Timber.w(it, "AudioFocus abandon failed") }
    }

    private fun acquireBluetoothMic(am: AudioManager): AudioDeviceInfo? {
        if (!hasBluetoothConnectPermission(context)) {
            Timber.d("Bluetooth mic preferred but BLUETOOTH_CONNECT not granted; using built-in mic")
            return null
        }
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val commDevice = am.availableCommunicationDevices.firstOrNull { dev ->
                    dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                            dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
                }
                if (commDevice != null && am.setCommunicationDevice(commDevice)) {
                    usingCommunicationDevice = true
                }
                am.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull { dev ->
                    dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                            dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
                }
            } else {
                @Suppress("DEPRECATION")
                if (am.isBluetoothScoAvailableOffCall) {
                    am.startBluetoothSco()
                    am.isBluetoothScoOn = true
                    usingLegacySco = true
                    am.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull {
                        it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                    }
                } else {
                    null
                }
            }
        }.onFailure {
            Timber.w(it, "Failed to route to Bluetooth mic; falling back to built-in mic")
        }.getOrNull()
    }

    private fun releaseBluetoothMic(am: AudioManager) {
        runCatching {
            if (usingCommunicationDevice && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                am.clearCommunicationDevice()
                usingCommunicationDevice = false
            }
            if (usingLegacySco) {
                @Suppress("DEPRECATION")
                am.isBluetoothScoOn = false
                @Suppress("DEPRECATION")
                am.stopBluetoothSco()
                usingLegacySco = false
            }
        }.onFailure { Timber.w(it, "Failed to release Bluetooth mic routing") }
    }
}
