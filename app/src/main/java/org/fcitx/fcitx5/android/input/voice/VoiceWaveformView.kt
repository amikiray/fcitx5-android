/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.voice

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import androidx.annotation.ColorInt
import androidx.core.graphics.ColorUtils
import kotlin.math.PI
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sin

/**
 * 纯硬件加速 Canvas 声波动画视图（替代 550 行 SurfaceView + RenderThread 实现）。
 *
 * - 通过 [postInvalidateOnAnimation] 对齐 VSync 渲染 4 条正弦包络曲线，
 *   无独立渲染线程、无跨线程锁、无 SurfaceView Z-Order 穿透/打孔瑕疵。
 * - 支持三种视觉态：连接呼吸波（connecting）、实时音量波（listening）、
 *   上滑取消警示红（cancelArmed），静音时平滑归零为平线。
 */
class VoiceWaveformView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    companion object {
        private const val SAMPLING_SIZE = 56
        private const val AMPLITUDE_GAIN = 1.6
        private const val AMPLITUDE_LOG_K = 18.0
        private const val PHASE_SPEED_MS = 240.0
        private const val CANCEL_TINT_COLOR = 0xFFE53935.toInt()
        private val PATH_SCALES = floatArrayOf(0.68f, 0.42f, 0.2f, -0.16f)
        private val PATH_ALPHAS = intArrayOf(255, 130, 85, 65)

        fun rmsToAmplitude(rms: Int): Float = (rms.coerceIn(0, 32767) / 32767f)

        fun amplitudeToLevel(amplitude: Float): Float {
            val a = (amplitude.coerceIn(0f, 1f) * AMPLITUDE_GAIN).coerceIn(0.0, 1.0)
            return (ln(1.0 + AMPLITUDE_LOG_K * a) / ln(1.0 + AMPLITUDE_LOG_K)).toFloat()
                .coerceIn(0f, 1f)
        }
    }

    private val density = context.resources.displayMetrics.density
    private val thickStrokePx = 2.4f * density
    private val thinStrokePx = 1.1f * density

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val paths = Array(PATH_SCALES.size) { Path() }
    private val mapX = FloatArray(SAMPLING_SIZE + 1)
    private val envelope = FloatArray(SAMPLING_SIZE + 1)
    private val sampleX = FloatArray(SAMPLING_SIZE + 1)

    @ColorInt private var normalColor: Int = Color.WHITE
    @ColorInt private var cancelColor: Int = CANCEL_TINT_COLOR

    private var isRunning = false
    private var isConnecting = false
    private var cancelArmed = false
    private var cancelBlend = 0f

    private var targetLevel = 0f
    private var currentLevel = 0f
    private var startTimeMs = 0L

    init {
        for (i in 0..SAMPLING_SIZE) {
            val mx = (i.toFloat() / SAMPLING_SIZE) * 4f - 2f
            mapX[i] = mx
            envelope[i] = (4.0 / (4.0 + mx.toDouble().pow(4.0))).toFloat()
        }
    }

    fun setWaveformColor(@ColorInt color: Int) {
        normalColor = color
        invalidate()
    }

    fun setCancelColor(@ColorInt color: Int) {
        cancelColor = color
        invalidate()
    }

    fun setConnecting(connecting: Boolean) {
        if (isConnecting == connecting) return
        isConnecting = connecting
        if (!connecting && targetLevel == 0f) {
            currentLevel = 0f
        }
        if (isRunning) postInvalidateOnAnimation()
    }

    fun setCancelArmed(armed: Boolean) {
        if (cancelArmed == armed) return
        cancelArmed = armed
        if (isRunning) postInvalidateOnAnimation()
    }

    fun updateAmplitude(amplitude: Float) {
        if (!isRunning) return
        targetLevel = amplitudeToLevel(amplitude)
    }

    fun start() {
        if (isRunning) return
        isRunning = true
        startTimeMs = SystemClock.uptimeMillis()
        postInvalidateOnAnimation()
    }

    fun stop() {
        isRunning = false
        targetLevel = 0f
        currentLevel = 0f
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0) return
        val step = w.toFloat() / SAMPLING_SIZE
        for (i in 0..SAMPLING_SIZE) {
            sampleX[i] = i * step
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return

        val elapsed = SystemClock.uptimeMillis() - startTimeMs
        val offset = ((elapsed / PHASE_SPEED_MS) % 2.0)

        // 连接态提供柔和低幅呼吸波；录音态平滑逼近实时音量（上升快、回落平滑至 0）
        val desiredLevel = if (isConnecting) {
            0.14f + 0.06f * sin(elapsed / 320.0).toFloat()
        } else {
            targetLevel
        }
        val lerpRate = if (desiredLevel > currentLevel) 0.32f else 0.16f
        currentLevel += (desiredLevel - currentLevel) * lerpRate
        if (!isConnecting && targetLevel == 0f && currentLevel < 0.005f) {
            currentLevel = 0f
        }

        val targetBlend = if (cancelArmed) 1f else 0f
        cancelBlend += (targetBlend - cancelBlend) * 0.25f

        val baseColor = ColorUtils.blendARGB(normalColor, cancelColor, cancelBlend.coerceIn(0f, 1f))
        val centerY = h * 0.5f
        val maxAmplitude = h * 0.34f * currentLevel

        for (p in paths) {
            p.rewind()
            p.moveTo(0f, centerY)
        }

        for (i in 0..SAMPLING_SIZE) {
            val x = sampleX[i]
            val wave = sin(PI * mapX[i] - offset * PI).toFloat() * envelope[i] * maxAmplitude
            for (n in paths.indices) {
                paths[n].lineTo(x, centerY + wave * PATH_SCALES[n])
            }
        }

        for (n in paths.indices) {
            paint.strokeWidth = if (n == 0) thickStrokePx else thinStrokePx
            paint.color = ColorUtils.setAlphaComponent(baseColor, PATH_ALPHAS[n])
            canvas.drawPath(paths[n], paint)
        }

        if (isRunning && visibility == VISIBLE && isAttachedToWindow) {
            postInvalidateOnAnimation()
        }
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE && isRunning) {
            postInvalidateOnAnimation()
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        stop()
    }
}
