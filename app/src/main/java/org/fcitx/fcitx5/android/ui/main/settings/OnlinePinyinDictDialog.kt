/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.ui.main.settings

import android.content.Context
import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DividerItemDecoration
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.SimpleItemAnimator
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.pinyin.DictDownloadState
import org.fcitx.fcitx5.android.data.pinyin.OnlinePinyinDict
import org.fcitx.fcitx5.android.data.pinyin.PinyinDictDownloader
import org.fcitx.fcitx5.android.data.pinyin.PinyinDictManager
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import splitties.dimensions.dp
import splitties.resources.styledColor
import splitties.views.dsl.core.add
import splitties.views.dsl.core.button
import splitties.views.dsl.core.checkBox
import splitties.views.dsl.core.horizontalLayout
import splitties.views.dsl.core.lParams
import splitties.views.dsl.core.matchParent
import splitties.views.dsl.core.textView
import splitties.views.dsl.core.verticalLayout
import splitties.views.dsl.core.wrapContent
import splitties.views.dsl.recyclerview.recyclerView
import splitties.views.horizontalPadding
import splitties.views.verticalPadding

object OnlinePinyinDictDialog {

    fun show(context: Context, lifecycleOwner: LifecycleOwner): AlertDialog {
        val mirrorPref = AppPrefs.getInstance().internal.pinyinDictUseMirror
        val adapter = CatalogAdapter(
            items = OnlinePinyinDict.catalog,
            useMirrorProvider = { mirrorPref.getValue() }
        )

        val mirrorCheckBox = context.checkBox {
            setText(R.string.online_dict_use_mirror)
            isChecked = mirrorPref.getValue()
            setOnCheckedChangeListener { _, isChecked ->
                mirrorPref.setValue(isChecked)
            }
        }

        val listView = context.recyclerView {
            layoutManager = LinearLayoutManager(context)
            this.adapter = adapter
            isVerticalScrollBarEnabled = true
            (itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
            addItemDecoration(DividerItemDecoration(context, DividerItemDecoration.VERTICAL))
        }

        val root = context.verticalLayout {
            add(mirrorCheckBox, lParams(matchParent, wrapContent) {
                leftMargin = dp(16)
                rightMargin = dp(16)
                topMargin = dp(8)
                bottomMargin = dp(4)
            })
            add(listView, lParams(matchParent, wrapContent))
        }

        val dialog = AlertDialog.Builder(context)
            .setTitle(R.string.online_dict)
            .setView(root)
            .setPositiveButton(R.string.done, null)
            .create()

        var stateJob: Job? = null
        var installedJob: Job? = null

        dialog.setOnShowListener {
            stateJob = lifecycleOwner.lifecycleScope.launch {
                PinyinDictDownloader.states.collect { states ->
                    adapter.updateStates(states)
                }
            }
            installedJob = lifecycleOwner.lifecycleScope.launch {
                PinyinDictDownloader.installedEvents.collect { installed ->
                    adapter.notifyInstalled(installed.name)
                }
            }
        }
        dialog.setOnDismissListener {
            stateJob?.cancel()
            installedJob?.cancel()
        }

        dialog.show()
        return dialog
    }

    private class CatalogAdapter(
        private val items: List<OnlinePinyinDict>,
        private val useMirrorProvider: () -> Boolean
    ) : RecyclerView.Adapter<CatalogAdapter.Holder>() {

        private var states: Map<String, DictDownloadState> = PinyinDictDownloader.states.value

        fun updateStates(newStates: Map<String, DictDownloadState>) {
            val oldStates = states
            states = newStates
            items.forEachIndexed { index, dict ->
                if (oldStates[dict.id] != newStates[dict.id]) {
                    notifyItemChanged(index)
                }
            }
        }

        fun notifyInstalled(dictName: String) {
            val index = items.indexOfFirst { it.id == dictName }
            if (index >= 0) {
                notifyItemChanged(index)
            }
        }

        override fun getItemCount(): Int = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val ctx = parent.context
            val primaryColor = ctx.styledColor(android.R.attr.textColorPrimary)
            val secondaryColor = ctx.styledColor(android.R.attr.textColorSecondary)
            val accentColor = ctx.styledColor(android.R.attr.colorAccent)
            val errorColor = runCatching {
                ctx.styledColor(androidx.appcompat.R.attr.colorError)
            }.getOrElse { 0xFFD32F2F.toInt() }

            val titleView = ctx.textView {
                textSize = 15f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(primaryColor)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val summaryView = ctx.textView {
                textSize = 12f
                setTextColor(secondaryColor)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
            val statusView = ctx.textView {
                textSize = 11f
                setTextColor(secondaryColor)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
            val progressBar = ProgressBar(
                ctx,
                null,
                android.R.attr.progressBarStyleHorizontal
            ).apply {
                max = 100
                visibility = View.GONE
            }
            val textColumn = ctx.verticalLayout {
                add(titleView, lParams(matchParent, wrapContent))
                add(summaryView, lParams(matchParent, wrapContent) {
                    topMargin = dp(2)
                })
                add(statusView, lParams(matchParent, wrapContent) {
                    topMargin = dp(3)
                })
                add(progressBar, lParams(matchParent, wrapContent) {
                    topMargin = dp(4)
                })
            }
            val actionButton = ctx.button {
                minWidth = dp(68)
                minimumWidth = dp(68)
                isAllCaps = false
                textSize = 13f
            }
            val row = ctx.horizontalLayout {
                gravity = Gravity.CENTER_VERTICAL
                horizontalPadding = dp(16)
                verticalPadding = dp(10)
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
                add(textColumn, lParams(0, wrapContent, weight = 1f) {
                    rightMargin = dp(10)
                })
                add(actionButton, lParams(wrapContent, wrapContent))
            }
            return Holder(
                row = row,
                titleView = titleView,
                summaryView = summaryView,
                statusView = statusView,
                progressBar = progressBar,
                actionButton = actionButton,
                secondaryColor = secondaryColor,
                accentColor = accentColor,
                errorColor = errorColor
            )
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val dict = items[position]
            val ctx = holder.row.context
            val state = states[dict.id] ?: DictDownloadState.Idle

            holder.titleView.setText(dict.titleRes)
            holder.summaryView.setText(dict.summaryRes)

            when (state) {
                DictDownloadState.Idle -> {
                    holder.progressBar.visibility = View.GONE
                    val installed = PinyinDictManager.findUserDictionary(dict.id)
                    if (installed != null) {
                        val sizeText = OnlinePinyinDict.formatFileSize(installed.file.length())
                        holder.statusView.text = if (installed.isEnabled) {
                            ctx.getString(R.string.online_dict_installed, sizeText)
                        } else {
                            ctx.getString(R.string.online_dict_installed_disabled, sizeText)
                        }
                        holder.statusView.setTextColor(holder.accentColor)
                        holder.actionButton.setText(R.string.online_dict_update)
                    } else {
                        holder.statusView.text = "${dict.approxSizeLabel} · ${dict.sourceRepo}"
                        holder.statusView.setTextColor(holder.secondaryColor)
                        holder.actionButton.setText(R.string.online_dict_download)
                    }
                    holder.actionButton.setOnClickListener {
                        PinyinDictDownloader.startDownload(dict, useMirrorProvider())
                    }
                }

                DictDownloadState.Resolving -> {
                    holder.progressBar.visibility = View.VISIBLE
                    holder.progressBar.isIndeterminate = true
                    holder.statusView.setText(R.string.online_dict_resolving)
                    holder.statusView.setTextColor(holder.secondaryColor)
                    holder.actionButton.setText(R.string.online_dict_cancel)
                    holder.actionButton.setOnClickListener {
                        PinyinDictDownloader.cancelDownload(dict.id)
                    }
                }

                is DictDownloadState.Downloading -> {
                    holder.progressBar.visibility = View.VISIBLE
                    if (state.progressPercent in 0..100) {
                        holder.progressBar.isIndeterminate = false
                        holder.progressBar.progress = state.progressPercent
                        val downloadedStr = OnlinePinyinDict.formatFileSize(state.downloadedBytes)
                        val totalStr = OnlinePinyinDict.formatFileSize(state.totalBytes)
                        holder.statusView.text = "${state.progressPercent}% ($downloadedStr / $totalStr)"
                    } else {
                        holder.progressBar.isIndeterminate = true
                        holder.statusView.text = OnlinePinyinDict.formatFileSize(state.downloadedBytes)
                    }
                    holder.statusView.setTextColor(holder.secondaryColor)
                    holder.actionButton.setText(R.string.online_dict_cancel)
                    holder.actionButton.setOnClickListener {
                        PinyinDictDownloader.cancelDownload(dict.id)
                    }
                }

                DictDownloadState.Verifying -> {
                    holder.progressBar.visibility = View.VISIBLE
                    holder.progressBar.isIndeterminate = true
                    holder.statusView.setText(R.string.online_dict_verifying)
                    holder.statusView.setTextColor(holder.secondaryColor)
                    holder.actionButton.setText(R.string.online_dict_cancel)
                    holder.actionButton.setOnClickListener {
                        PinyinDictDownloader.cancelDownload(dict.id)
                    }
                }

                is DictDownloadState.Error -> {
                    holder.progressBar.visibility = View.GONE
                    val installed = PinyinDictManager.findUserDictionary(dict.id)
                    holder.statusView.text = ctx.getString(R.string.online_dict_download_failed, state.message)
                    holder.statusView.setTextColor(holder.errorColor)
                    holder.actionButton.setText(
                        if (installed != null) R.string.online_dict_update else R.string.online_dict_download
                    )
                    holder.actionButton.setOnClickListener {
                        PinyinDictDownloader.startDownload(dict, useMirrorProvider())
                    }
                }
            }
        }

        class Holder(
            val row: LinearLayout,
            val titleView: TextView,
            val summaryView: TextView,
            val statusView: TextView,
            val progressBar: ProgressBar,
            val actionButton: Button,
            val secondaryColor: Int,
            val accentColor: Int,
            val errorColor: Int
        ) : RecyclerView.ViewHolder(row)
    }
}
