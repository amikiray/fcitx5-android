/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.voice

import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.ManagedPreferenceEnum

/** Toggle 模式下说完停顿后的自动结束超时档位。 */
enum class VoiceSilenceAutoStopMode(
    val silenceMs: Long,
    override val stringRes: Int
) : ManagedPreferenceEnum {
    Off(0L, R.string.voice_vad_auto_stop_off),
    Sec1_5(1500L, R.string.voice_vad_auto_stop_1_5s),
    Sec2_0(2000L, R.string.voice_vad_auto_stop_2_0s),
    Sec3_0(3000L, R.string.voice_vad_auto_stop_3_0s)
}

/**
 * 轻量自适应能量 + 过零率（ZCR）语音活动检测器（纯 Kotlin，零外部模型依赖）：
 * - 持续追踪环境底噪 EMA，自适应区分人声与稳态环境噪声；
 * - [hasDetectedSpeech] 供非流式引擎跳过纯静音录音，避免白耗云端配额或空跑 ONNX；
 * - [onFrame] 在 Toggle 模式下达到配置的尾静音时长后返回 true 触发自动收尾。
 */
internal class VoiceActivityDetector(
    private val frameDurationMs: Long = 100L,
    private val autoStopSilenceMs: Long = 0L
) {
    companion object {
        // 最低人声 RMS 绝对门限（16-bit PCM 0..32767）
        private const val MIN_SPEECH_RMS = 140
        // 死麦 / 纯静音预过滤阈值（低于此峰值且录音 ≥3 帧视为无有效语音）
        private const val DEAD_SILENCE_PEAK_RMS = 60
        private const val MIN_SILENCE_CHECK_FRAMES = 3
        // 相对自适应底噪的倍率门限
        private const val NOISE_MULTIPLIER = 2.4f
        // 合理人声 ZCR 范围（过滤直流漂移/极端高频嘶声）
        private const val MIN_SPEECH_ZCR = 0.005f
        private const val MAX_SPEECH_ZCR = 0.45f
        // 连续 2 帧有效语音才确认开口（过滤单帧按键瞬态咔哒声）
        private const val SPEECH_ONSET_FRAMES = 2
    }

    private var noiseFloor = 80f
    private var consecutiveSpeechFrames = 0
    private var trailingSilenceMs = 0L
    @Volatile private var speechConfirmed = false
    @Volatile private var frameCount = 0
    @Volatile private var peakRms = 0

    val hasDetectedSpeech: Boolean
        get() = speechConfirmed

    /**
     * 仅当采集了至少 300ms 且全段峰值低于死静音阈值时才判定为纯静音，
     * 避免在安静环境下误杀轻声细语或极短词。
     */
    val isPureSilence: Boolean
        get() = !speechConfirmed &&
            frameCount >= MIN_SILENCE_CHECK_FRAMES &&
            peakRms < DEAD_SILENCE_PEAK_RMS

    /**
     * 处理一帧特征；返回 true 表示「已检测到说话且尾静音已达 [autoStopSilenceMs]，建议自动结束」。
     */
    fun onFrame(metrics: AudioFrameMetrics): Boolean {
        frameCount++
        if (metrics.rms > peakRms) peakRms = metrics.rms
        val threshold = maxOf(MIN_SPEECH_RMS.toFloat(), noiseFloor * NOISE_MULTIPLIER)
        val isVoiceFrame = metrics.rms >= threshold &&
            metrics.zcr in MIN_SPEECH_ZCR..MAX_SPEECH_ZCR

        if (isVoiceFrame) {
            consecutiveSpeechFrames++
            trailingSilenceMs = 0L
            if (consecutiveSpeechFrames >= SPEECH_ONSET_FRAMES) {
                speechConfirmed = true
            }
            // 说话期间缓慢更新底噪，防底噪被语音抬飞
            noiseFloor = noiseFloor * 0.98f + metrics.rms * 0.02f
        } else {
            consecutiveSpeechFrames = 0
            // 静音期更快跟踪环境底噪（上限封顶，防突发高噪污染基线）
            val clampedRms = metrics.rms.toFloat().coerceAtMost(600f)
            noiseFloor = noiseFloor * 0.85f + clampedRms * 0.15f
            if (speechConfirmed && autoStopSilenceMs > 0L) {
                trailingSilenceMs += frameDurationMs
                if (trailingSilenceMs >= autoStopSilenceMs) {
                    return true
                }
            }
        }
        return false
    }
}
