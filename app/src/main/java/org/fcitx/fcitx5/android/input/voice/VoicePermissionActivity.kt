/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.voice

import android.Manifest
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.AppPrefs

/**
 * 透明权限引导 Activity：当用户在键盘内触发语音输入却缺少 `RECORD_AUDIO` 权限时，
 * 直接在当前应用上方弹出系统授权窗并在结束后返回原输入框，避免手动切回主设置页。
 */
class VoicePermissionActivity : ComponentActivity() {

    private var targetPermission: String = Manifest.permission.RECORD_AUDIO
    private var requestedOnce = false

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                Toast.makeText(
                    this,
                    R.string.voice_mic_permission_granted_toast,
                    Toast.LENGTH_SHORT
                ).show()
                finish()
                return@registerForActivityResult
            }
            val shouldExplain = shouldShowRequestPermissionRationale(targetPermission)
            if (!shouldExplain && hasPromptedBefore()) {
                // 已被永久拒绝（勾选不再询问）：弹窗一键直达系统应用详情页
                AlertDialog.Builder(this)
                    .setTitle(R.string.voice_mic_permission)
                    .setMessage(R.string.voice_mic_permission_go_settings)
                    .setPositiveButton(android.R.string.ok) { _, _ ->
                        startActivity(
                            Intent(
                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.fromParts("package", packageName, null)
                            )
                        )
                        finish()
                    }
                    .setNegativeButton(android.R.string.cancel) { _, _ -> finish() }
                    .setOnCancelListener { finish() }
                    .show()
            } else {
                markPrompted()
                Toast.makeText(this, R.string.voice_error_no_permission, Toast.LENGTH_SHORT).show()
                finish()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        targetPermission = intent.getStringExtra(EXTRA_PERMISSION)
            ?: Manifest.permission.RECORD_AUDIO
        if (savedInstanceState == null && !requestedOnce) {
            requestedOnce = true
            permissionLauncher.launch(targetPermission)
        }
    }

    private fun hasPromptedBefore(): Boolean =
        runCatching {
            AppPrefs.getInstance().voice.voiceMicPermissionPrompted.getValue()
        }.getOrDefault(false)

    private fun markPrompted() {
        runCatching {
            AppPrefs.getInstance().voice.voiceMicPermissionPrompted.setValue(true)
        }
    }

    companion object {
        private const val EXTRA_PERMISSION = "permission"

        fun launch(context: Context, permission: String = Manifest.permission.RECORD_AUDIO) {
            val intent = Intent(context, VoicePermissionActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                putExtra(EXTRA_PERMISSION, permission)
            }
            runCatching { context.startActivity(intent) }
        }
    }
}
