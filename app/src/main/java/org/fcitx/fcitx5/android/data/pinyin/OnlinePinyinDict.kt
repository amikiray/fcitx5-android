/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.data.pinyin

import androidx.annotation.StringRes
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.fcitx.fcitx5.android.R
import java.io.File
import java.util.Locale

/**
 * Metadata for an on-demand downloadable LibIME `.dict` pinyin dictionary.
 *
 * All fallback URLs and LibIME binary headers (`00 0F C6 13`) have been verified
 * against upstream GitHub Releases. Repositories whose release assets embed a
 * snapshot date in the filename (e.g. `zhwiki-YYYYMMDD.dict`) also declare
 * [githubLatestAssetPrefix] so the downloader can resolve newer releases via the
 * GitHub Releases API while falling back to [fallbackUrl] on rate-limit or timeout.
 */
data class OnlinePinyinDict(
    val id: String,
    @param:StringRes val titleRes: Int,
    @param:StringRes val summaryRes: Int,
    val approxSizeLabel: String,
    val sourceRepo: String,
    val fallbackUrl: String,
    val githubLatestAssetPrefix: String? = null
) {
    val fileName: String
        get() = "$id.dict"

    companion object {
        /**
         * LibIME `pinyinBinaryFormatMagic = 0x000fc613` written big-endian by `libime::marshall`.
         */
        val LIBIME_BINARY_MAGIC: ByteArray = byteArrayOf(
            0x00, 0x0F, 0xC6.toByte(), 0x13
        )

        /** Minimum valid size: 4-byte magic + 4-byte version + non-empty zstd payload. */
        const val MIN_VALID_DICT_BYTES: Long = 9L

        val MIRROR_PREFIXES: List<String> = listOf(
            "https://gh-proxy.com/",
            "https://ghfast.top/"
        )

        private val SAFE_DICT_NAME_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")

        private val releaseJson = Json { ignoreUnknownKeys = true }

        @Serializable
        private data class GitHubRelease(
            val assets: List<GitHubReleaseAsset> = emptyList()
        )

        @Serializable
        private data class GitHubReleaseAsset(
            val name: String = "",
            @SerialName("browser_download_url")
            val browserDownloadUrl: String = ""
        )

        val catalog: List<OnlinePinyinDict> = listOf(
            OnlinePinyinDict(
                id = "zhwiki",
                titleRes = R.string.online_dict_zhwiki_title,
                summaryRes = R.string.online_dict_zhwiki_summary,
                approxSizeLabel = "~34 MB",
                sourceRepo = "felixonmars/fcitx5-pinyin-zhwiki",
                fallbackUrl = "https://github.com/felixonmars/fcitx5-pinyin-zhwiki/releases/download/0.3.1/zhwiki-20261018.dict",
                githubLatestAssetPrefix = "zhwiki-"
            ),
            OnlinePinyinDict(
                id = "zhwiktionary",
                titleRes = R.string.online_dict_zhwiktionary_title,
                summaryRes = R.string.online_dict_zhwiktionary_summary,
                approxSizeLabel = "~5 MB",
                sourceRepo = "felixonmars/fcitx5-pinyin-zhwiki",
                fallbackUrl = "https://github.com/felixonmars/fcitx5-pinyin-zhwiki/releases/download/0.3.1/zhwiktionary-20261018.dict",
                githubLatestAssetPrefix = "zhwiktionary-"
            ),
            OnlinePinyinDict(
                id = "web-slang",
                titleRes = R.string.online_dict_web_slang_title,
                summaryRes = R.string.online_dict_web_slang_summary,
                approxSizeLabel = "~10 KB",
                sourceRepo = "felixonmars/fcitx5-pinyin-zhwiki",
                fallbackUrl = "https://github.com/felixonmars/fcitx5-pinyin-zhwiki/releases/download/0.3.1/web-slang-20261018.dict",
                githubLatestAssetPrefix = "web-slang-"
            ),
            OnlinePinyinDict(
                id = "custom-pinyin",
                titleRes = R.string.online_dict_custom_pinyin_title,
                summaryRes = R.string.online_dict_custom_pinyin_summary,
                approxSizeLabel = "~28 MB",
                sourceRepo = "wuhgit/CustomPinyinDictionary",
                fallbackUrl = "https://github.com/wuhgit/CustomPinyinDictionary/releases/download/assets/CustomPinyinDictionary_Fcitx.dict"
            ),
            OnlinePinyinDict(
                id = "moegirl",
                titleRes = R.string.online_dict_moegirl_title,
                summaryRes = R.string.online_dict_moegirl_summary,
                approxSizeLabel = "~2.7 MB",
                sourceRepo = "outloudvi/mw2fcitx",
                fallbackUrl = "https://github.com/outloudvi/mw2fcitx/releases/latest/download/moegirl.dict"
            ),
            OnlinePinyinDict(
                id = "zhwikisource",
                titleRes = R.string.online_dict_zhwikisource_title,
                summaryRes = R.string.online_dict_zhwikisource_summary,
                approxSizeLabel = "~38 MB",
                sourceRepo = "felixonmars/fcitx5-pinyin-zhwiki",
                fallbackUrl = "https://github.com/felixonmars/fcitx5-pinyin-zhwiki/releases/download/0.3.1/zhwikisource-20261018.dict",
                githubLatestAssetPrefix = "zhwikisource-"
            ),
            OnlinePinyinDict(
                id = "sougou",
                titleRes = R.string.online_dict_sougou_title,
                summaryRes = R.string.online_dict_sougou_summary,
                approxSizeLabel = "~144 MB",
                sourceRepo = "blackteahamburger/fcitx5-pinyin-sougou-dict",
                fallbackUrl = "https://github.com/blackteahamburger/fcitx5-pinyin-sougou-dict/releases/latest/download/sougou.dict"
            )
        )

        fun isValidDictName(name: String): Boolean {
            if (!SAFE_DICT_NAME_REGEX.matches(name)) return false
            if (".." in name) return false
            return true
        }

        fun hasValidLibImeMagic(bytes: ByteArray, length: Int = bytes.size): Boolean {
            if (length < LIBIME_BINARY_MAGIC.size) return false
            for (i in LIBIME_BINARY_MAGIC.indices) {
                if (bytes[i] != LIBIME_BINARY_MAGIC[i]) return false
            }
            return true
        }

        fun isValidLibImeDictFile(file: File): Boolean {
            if (!file.isFile || file.length() < MIN_VALID_DICT_BYTES) return false
            return runCatching {
                file.inputStream().use { input ->
                    val header = ByteArray(LIBIME_BINARY_MAGIC.size)
                    val read = input.read(header)
                    hasValidLibImeMagic(header, read)
                }
            }.getOrDefault(false)
        }

        fun candidateUrls(downloadUrl: String, useMirror: Boolean): List<String> =
            if (useMirror) {
                MIRROR_PREFIXES.map { it + downloadUrl } + downloadUrl
            } else {
                listOf(downloadUrl)
            }

        /**
         * Extracts the first `.dict` asset download URL matching [assetPrefix] from a
         * GitHub `/releases/latest` JSON payload, or `null` if unavailable/malformed.
         */
        fun parseLatestReleaseAssetUrl(jsonBody: String, assetPrefix: String): String? {
            if (assetPrefix.isEmpty()) return null
            val release = runCatching {
                releaseJson.decodeFromString<GitHubRelease>(jsonBody)
            }.getOrNull() ?: return null
            return release.assets.firstOrNull { asset ->
                asset.name.startsWith(assetPrefix) &&
                    asset.name.endsWith(".dict") &&
                    asset.browserDownloadUrl.startsWith("https://")
            }?.browserDownloadUrl
        }

        fun formatFileSize(bytes: Long): String {
            if (bytes < 0L) return ""
            return when {
                bytes >= 1024L * 1024L ->
                    String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
                bytes >= 1024L ->
                    String.format(Locale.US, "%.0f KB", bytes / 1024.0)
                else -> "$bytes B"
            }
        }
    }
}
