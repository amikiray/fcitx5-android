/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.voice

import kotlin.math.min
import kotlin.math.sqrt

/**
 * 本地 SenseVoice 长语音智能分段与结果拼接工具。
 *
 * SenseVoiceSmall 编码器按 ≤30s 语句训练，超过 30s 直接整段送入识别准确率会快速退化。
 * 本工具对 >[MAX_SEGMENT_SEC] 的音频，在 [[SEARCH_START_SEC], [MAX_SEGMENT_SEC]] 区间内
 * 寻找 300ms 滑动窗口能量最低的自然停顿点切分，保证每段 ≤28s 且不腰斩字词。
 */
internal object VoiceAudioSegmenter {
    const val SAMPLE_RATE = 16000
    const val MAX_SEGMENT_SEC = 28
    const val SEARCH_START_SEC = 18
    private const val WINDOW_MS = 300

    /**
     * 将 16kHz FloatArray 按自然静音停顿切分为不超过 [maxSegmentSamples] 的若干片段。
     */
    fun segmentByEnergyPause(
        samples: FloatArray,
        sampleRate: Int = SAMPLE_RATE,
        maxSegmentSamples: Int = MAX_SEGMENT_SEC * sampleRate,
        searchStartSamples: Int = SEARCH_START_SEC * sampleRate
    ): List<FloatArray> {
        if (samples.isEmpty()) return emptyList()
        if (samples.size <= maxSegmentSamples) return listOf(samples)

        val windowSize = (sampleRate * WINDOW_MS / 1000).coerceAtLeast(1)
        val step = (windowSize / 3).coerceAtLeast(1)
        val result = ArrayList<FloatArray>()
        var start = 0

        while (start < samples.size) {
            val remaining = samples.size - start
            if (remaining <= maxSegmentSamples) {
                result.add(samples.copyOfRange(start, samples.size))
                break
            }
            val searchFrom = start + searchStartSamples.coerceAtMost(maxSegmentSamples - windowSize)
            val searchTo = start + maxSegmentSamples
            val splitPoint = findLowestEnergyMidpoint(samples, searchFrom, searchTo, windowSize, step)
            val end = splitPoint.coerceIn(start + 1, samples.size)
            result.add(samples.copyOfRange(start, end))
            start = end
        }
        return result
    }

    /** 拼接多分段识别文本：仅在 ASCII 字母/数字相邻处自动补空格，中文直接衔接。 */
    fun joinSegments(segments: List<String>): String {
        val sb = StringBuilder()
        for (raw in segments) {
            val s = raw.trim()
            if (s.isEmpty()) continue
            if (sb.isNotEmpty()) {
                val last = sb[sb.length - 1]
                val first = s[0]
                if (last.isAsciiWord() && first.isAsciiWord()) {
                    sb.append(' ')
                }
            }
            sb.append(s)
        }
        return sb.toString()
    }

    private fun findLowestEnergyMidpoint(
        samples: FloatArray,
        searchFrom: Int,
        searchTo: Int,
        windowSize: Int,
        step: Int
    ): Int {
        var bestRms = Double.MAX_VALUE
        var bestPos = searchTo
        var pos = searchFrom
        while (pos + windowSize <= searchTo) {
            var sumSq = 0.0
            val end = min(pos + windowSize, samples.size)
            for (i in pos until end) {
                val v = samples[i].toDouble()
                sumSq += v * v
            }
            val rms = sqrt(sumSq / (end - pos).coerceAtLeast(1))
            if (rms < bestRms) {
                bestRms = rms
                bestPos = pos + (end - pos) / 2
            }
            pos += step
        }
        return bestPos
    }

    private fun Char.isAsciiWord(): Boolean =
        (this in 'a'..'z') || (this in 'A'..'Z') || (this in '0'..'9')
}
