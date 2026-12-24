/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.voice

/** 内置 ASR 引擎统一接口（涵盖流式与文件式引擎）。 */
interface VoiceAsrEngine {
    val isRunning: Boolean

    /** 是否支持实时 partial 预览；非流式文件引擎为 false。 */
    val supportsPartial: Boolean
        get() = false

    fun start()
    fun stop()

    /**
     * 取消废弃会话（丢弃结果）：不得将废弃音频上传至第三方，也不得空等超时。
     */
    fun cancel() {
        stop()
    }

    /** 推入一帧 PCM（16kHz / 16bit / mono，独占数组）。 */
    fun appendPcm(pcm: ByteArray) {}

    interface Listener {
        fun onPartial(text: String)
        fun onFinal(text: String)
        fun onError(message: String)
        /** 录音阶段结束（进入上传/识别收尾阶段）。 */
        fun onStopped() {}
    }
}
