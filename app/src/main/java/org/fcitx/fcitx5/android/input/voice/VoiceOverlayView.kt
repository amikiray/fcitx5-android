/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.voice

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.ColorInt
import androidx.core.graphics.ColorUtils
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.theme.Theme
import splitties.dimensions.dp
import splitties.resources.drawable

/**
 * 全键盘语音会话覆盖层：
 * - 开启 [keepScreenOn] 防止长口述期间自动息屏丢稿；
 * - [isClickable] = true 防止 Toggle 模式下点击穿透到底层隐藏按键造成盲打
 *   （Hold 模式下空格键已在 ACTION_DOWN 绑定 touch target，不会受影响）；
 * - Hold 模式展示底部手势提示（「松开发送 · 上滑取消」/ 警示红「松开取消」）；
 * - Toggle 模式提供显式「取消（×）」与「完成（✓）」按钮以及时长计时。
 */
internal class VoiceOverlayView(
    context: Context,
    theme: Theme,
    private val onCancelClick: () -> Unit,
    private val onFinishClick: () -> Unit
) : FrameLayout(context) {

    companion object {
        private const val DANGER_COLOR = 0xFFE53935.toInt()
    }

    private val bgColor: Int
    private val primaryColor: Int
    private val subtleTextColor: Int
    private val buttonBgColor: Int

    val waveformView: VoiceWaveformView
    private val hintText: TextView
    private val toggleControls: LinearLayout
    private val cancelBtn: ImageView
    private val doneBtn: ImageView
    private val timerText: TextView

    init {
        val kb = theme.keyboardColor
        bgColor = if (Color.alpha(kb) == 255) {
            kb
        } else {
            ColorUtils.compositeColors(kb, theme.backgroundColor or 0xFF000000.toInt())
        }
        primaryColor = listOf(
            theme.genericActiveForegroundColor,
            theme.accentKeyBackgroundColor,
            theme.keyTextColor
        ).firstOrNull { candidate ->
            runCatching { ColorUtils.calculateContrast(candidate, bgColor) >= 2.5 }
                .getOrDefault(false)
        } ?: theme.keyTextColor

        subtleTextColor = ColorUtils.setAlphaComponent(theme.keyTextColor, 190)
        buttonBgColor = ColorUtils.setAlphaComponent(theme.keyTextColor, 28)

        setBackgroundColor(bgColor)
        keepScreenOn = true
        isClickable = true
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS

        waveformView = VoiceWaveformView(context).apply {
            setWaveformColor(primaryColor)
            setCancelColor(DANGER_COLOR)
        }
        addView(
            waveformView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT).apply {
                bottomMargin = dp(44)
            }
        )

        // Hold 模式底部提示文案
        hintText = TextView(context).apply {
            textSize = 13f
            setTextColor(subtleTextColor)
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(8), dp(16), dp(12))
            visibility = GONE
        }
        addView(
            hintText,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM)
        )

        // Toggle 模式底部控制栏：左侧取消、中间时长、右侧完成
        cancelBtn = createCircleButton(
            iconRes = R.drawable.ic_baseline_close_24,
            tint = theme.keyTextColor,
            bg = buttonBgColor,
            contentDesc = context.getString(android.R.string.cancel)
        ).apply {
            setOnClickListener { onCancelClick() }
        }
        timerText = TextView(context).apply {
            textSize = 13f
            setTextColor(subtleTextColor)
            gravity = Gravity.CENTER
            text = context.getString(R.string.voice_overlay_tap_to_finish)
        }
        doneBtn = createCircleButton(
            iconRes = R.drawable.ic_baseline_done_24,
            tint = theme.genericActiveForegroundColor,
            bg = theme.genericActiveBackgroundColor,
            contentDesc = context.getString(R.string.voice_action_finish)
        ).apply {
            setOnClickListener { onFinishClick() }
        }

        toggleControls = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(24), dp(4), dp(24), dp(12))
            addView(cancelBtn, LinearLayout.LayoutParams(dp(40), dp(40)))
            addView(
                timerText,
                LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(12)
                    marginEnd = dp(12)
                }
            )
            addView(doneBtn, LinearLayout.LayoutParams(dp(40), dp(40)))
            visibility = GONE
        }
        addView(
            toggleControls,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM)
        )

        // Toggle 模式下点击波形空白区域也可结束录音；Hold 模式下点击事件不会到达覆盖层
        setOnClickListener {
            if (toggleControls.visibility == VISIBLE) {
                onFinishClick()
            }
        }
    }

    fun render(state: VoiceUiState) {
        when (state) {
            is VoiceUiState.Connecting -> {
                waveformView.setConnecting(true)
                waveformView.setCancelArmed(false)
                waveformView.start()
                applyModeUi(isHold = state.isHold, cancelArmed = false, elapsedSec = 0, connecting = true)
            }
            is VoiceUiState.Listening -> {
                waveformView.setConnecting(false)
                waveformView.setCancelArmed(state.cancelArmed)
                waveformView.start()
                applyModeUi(
                    isHold = state.isHold,
                    cancelArmed = state.cancelArmed,
                    elapsedSec = state.elapsedSec,
                    connecting = false
                )
            }
            else -> {
                waveformView.stop()
            }
        }
    }

    fun updateAmplitude(rms: Int) {
        waveformView.updateAmplitude(VoiceWaveformView.rmsToAmplitude(rms))
    }

    private fun applyModeUi(
        isHold: Boolean,
        cancelArmed: Boolean,
        elapsedSec: Int,
        connecting: Boolean
    ) {
        if (isHold) {
            toggleControls.visibility = GONE
            hintText.visibility = VISIBLE
            if (cancelArmed) {
                hintText.text = context.getString(R.string.voice_overlay_release_to_cancel)
                hintText.setTextColor(DANGER_COLOR)
            } else {
                hintText.text = context.getString(
                    if (connecting) R.string.voice_overlay_connecting
                    else R.string.voice_overlay_hold_hint
                )
                hintText.setTextColor(subtleTextColor)
            }
        } else {
            hintText.visibility = GONE
            toggleControls.visibility = VISIBLE
            timerText.text = if (connecting) {
                context.getString(R.string.voice_overlay_connecting)
            } else {
                val min = elapsedSec / 60
                val sec = elapsedSec % 60
                context.getString(
                    R.string.voice_overlay_toggle_hint_timer,
                    "%d:%02d".format(min, sec)
                )
            }
        }
    }

    private fun createCircleButton(
        iconRes: Int,
        @ColorInt tint: Int,
        @ColorInt bg: Int,
        contentDesc: String
    ): ImageView = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        setPadding(dp(8), dp(8), dp(8), dp(8))
        setImageDrawable(drawable(iconRes)?.mutate()?.apply { setTint(tint) })
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(bg)
        }
        contentDescription = contentDesc
        isClickable = true
        isFocusable = false
    }
}
