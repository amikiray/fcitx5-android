/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.bar.ui.idle

import android.content.Context
import android.text.TextUtils
import android.view.View
import android.widget.ImageView
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.utils.rippleDrawable
import splitties.dimensions.dp
import splitties.resources.drawable
import splitties.views.dsl.constraintlayout.after
import splitties.views.dsl.constraintlayout.before
import splitties.views.dsl.constraintlayout.centerInParent
import splitties.views.dsl.constraintlayout.centerVertically
import splitties.views.dsl.constraintlayout.constraintLayout
import splitties.views.dsl.constraintlayout.endOfParent
import splitties.views.dsl.constraintlayout.lParams
import splitties.views.dsl.constraintlayout.matchConstraints
import splitties.views.dsl.constraintlayout.startOfParent
import splitties.views.dsl.core.Ui
import splitties.views.dsl.core.add
import splitties.views.dsl.core.imageView
import splitties.views.dsl.core.lParams
import splitties.views.dsl.core.matchParent
import splitties.views.dsl.core.textView
import splitties.views.dsl.core.verticalMargin
import splitties.views.dsl.core.wrapContent

/**
 * 语音状态工具栏视图（承载于 [IdleUi.State.VoiceStatus]）：
 * - 识别中（Processing）：展示语音图标 +「识别中…」+ 显式取消（×）按钮。
 * - 可撤回（Undo）：上屏后 6 秒内展示「撤回语音」芯片，点击安全撤回上次整句上屏。
 */
class VoiceStatusBarUi(override val ctx: Context, private val theme: Theme) : Ui {

    private val leadingIcon = imageView {
        scaleType = ImageView.ScaleType.CENTER_INSIDE
    }

    private val labelText = textView {
        isSingleLine = true
        ellipsize = TextUtils.TruncateAt.END
        setTextColor(theme.altKeyTextColor)
    }

    private val cancelButton = imageView {
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        setImageDrawable(drawable(R.drawable.ic_baseline_close_24)?.mutate()?.apply {
            setTint(theme.altKeyTextColor)
        })
        background = rippleDrawable(theme.keyPressHighlightColor)
        contentDescription = ctx.getString(android.R.string.cancel)
        visibility = View.GONE
    }

    private val chipContainer = constraintLayout {
        val spacing = dp(6)
        add(leadingIcon, lParams(dp(18), dp(18)) {
            startOfParent(spacing)
            before(labelText)
            centerVertically()
        })
        add(labelText, lParams(wrapContent, wrapContent) {
            after(leadingIcon, spacing)
            before(cancelButton)
            centerVertically()
        })
        add(cancelButton, lParams(dp(28), dp(28)) {
            after(labelText, spacing)
            endOfParent(dp(2))
            centerVertically()
        })
        background = rippleDrawable(theme.keyPressHighlightColor)
    }

    override val root = constraintLayout {
        add(chipContainer, lParams(wrapContent, matchConstraints) {
            centerInParent()
            verticalMargin = dp(4)
        })
    }

    fun showProcessing(onCancel: () -> Unit) {
        leadingIcon.setImageDrawable(
            ctx.drawable(R.drawable.ic_baseline_keyboard_voice_24)?.mutate()?.apply {
                setTint(theme.genericActiveBackgroundColor)
            }
        )
        labelText.text = ctx.getString(R.string.voice_status_processing)
        cancelButton.visibility = View.VISIBLE
        cancelButton.setOnClickListener { onCancel() }
        chipContainer.setOnClickListener { onCancel() }
    }

    fun showUndo(onUndo: () -> Unit) {
        leadingIcon.setImageDrawable(
            ctx.drawable(R.drawable.ic_baseline_undo_24)?.mutate()?.apply {
                setTint(theme.altKeyTextColor)
            }
        )
        labelText.text = ctx.getString(R.string.voice_action_undo)
        cancelButton.visibility = View.GONE
        cancelButton.setOnClickListener(null)
        chipContainer.setOnClickListener { onUndo() }
    }
}
