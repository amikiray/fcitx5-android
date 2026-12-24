/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.voice

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import org.fcitx.fcitx5.android.R
import timber.log.Timber
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream
import kotlin.coroutines.coroutineContext

/**
 * SenseVoice 模型文件生命周期管理（进程级单例）：
 * - 模型目录：`<getExternalFilesDir(null)>/sensevoice/small-int8/`
 * - 支持 HTTP `Range` 断点续传（`model.zip.part`）与多镜像源自动回退；
 * - 支持 SAF 手动离线导入本地 `.zip` 模型包；
 * - 所有落位均经过 size + SHA-256 严格校验并写入内存 [hashCache]。
 */
object SenseVoiceModelManager {

    sealed class DownloadState {
        object Idle : DownloadState()
        data class Downloading(val progressPercent: Int) : DownloadState()
        object Verifying : DownloadState()
        object Ready : DownloadState()
        data class Error(val message: String) : DownloadState()
    }

    private const val ZIP_PART_FILE = "model.zip.part"

    private val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _downloadState = MutableStateFlow<DownloadState>(DownloadState.Idle)
    val downloadState: StateFlow<DownloadState> get() = _downloadState

    @Volatile private var downloadJob: Job? = null
    @Volatile private var activeCall: Call? = null
    private val downloadMutex = Mutex()
    @Volatile private var downloadGen = 0

    /** sha256 结果内存缓存：key = (absolutePath, length, lastModified)。 */
    private val hashCache = ConcurrentHashMap<Triple<String, Long, Long>, String>()

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .build()
    }

    fun modelDir(context: Context): File {
        val base = runCatching { context.getExternalFilesDir(null) }.getOrNull()
            ?: context.filesDir
        return File(base, "${SenseVoiceModelSpec.SUBDIR}/${SenseVoiceModelSpec.VARIANT_DIR}")
    }

    /** 轻量存在性检查（主线程安全，无文件内容 IO）。 */
    fun modelFilesExist(context: Context): Boolean {
        val dir = modelDir(context)
        return File(dir, SenseVoiceModelSpec.MODEL_FILE).length() > 0 &&
            File(dir, SenseVoiceModelSpec.TOKENS_FILE).length() > 0
    }

    /** 删除模型文件 + 卸载识别器（幂等，在 downloadMutex 内串行执行）。 */
    fun deleteModel(context: Context) {
        val appCtx = context.applicationContext
        cancelDownload()
        managerScope.launch {
            downloadMutex.withLock {
                val dir = modelDir(appCtx)
                File(dir, SenseVoiceModelSpec.MODEL_FILE).delete()
                File(dir, SenseVoiceModelSpec.TOKENS_FILE).delete()
                File(dir, ZIP_PART_FILE).delete()
                cleanupTmpFiles(dir)
                dir.delete()
                hashCache.clear()
                SenseVoiceRecognizerManager.unload()
                if (downloadJob?.isActive != true) {
                    _downloadState.value = DownloadState.Idle
                }
            }
        }
    }

    /** 探测并校验模型文件（同步，IO 线程调用）。 */
    internal fun checkStatus(context: Context): SvModelStatus {
        val dir = modelDir(context.applicationContext)
        val modelFile = File(dir, SenseVoiceModelSpec.MODEL_FILE)
        val tokensFile = File(dir, SenseVoiceModelSpec.TOKENS_FILE)
        if (!modelFile.exists() || !tokensFile.exists()) return SvModelStatus.Missing
        if (modelFile.length() != SenseVoiceModelSpec.model.sizeBytes) {
            return SvModelStatus.IntegrityError(SenseVoiceModelSpec.MODEL_FILE)
        }
        if (tokensFile.length() != SenseVoiceModelSpec.tokens.sizeBytes) {
            return SvModelStatus.IntegrityError(SenseVoiceModelSpec.TOKENS_FILE)
        }
        if (sha256HexCached(tokensFile) != SenseVoiceModelSpec.tokens.sha256) {
            return SvModelStatus.IntegrityError(SenseVoiceModelSpec.TOKENS_FILE)
        }
        if (sha256HexCached(modelFile) != SenseVoiceModelSpec.model.sha256) {
            return SvModelStatus.IntegrityError(SenseVoiceModelSpec.MODEL_FILE)
        }
        return SvModelStatus.Ready
    }

    /**
     * 触发后台下载（支持 HTTP Range 断点续传与多镜像回退）。
     */
    fun startDownload(context: Context, useMirror: Boolean = false) {
        val appCtx = context.applicationContext
        if (downloadJob?.isActive == true) return
        val gen = ++downloadGen
        _downloadState.value = DownloadState.Downloading(0)
        downloadJob = managerScope.launch {
            try {
                downloadMutex.withLock {
                    downloadAndInstall(appCtx, useMirror)
                    coroutineContext.ensureActive()
                    finalizeAfterPlace(appCtx)
                }
            } catch (ce: CancellationException) {
                val dir = modelDir(appCtx)
                cleanupTmpFiles(dir)
                // 用户显式取消：同时清理断点续传分片，释放存储
                File(dir, ZIP_PART_FILE).delete()
                if (gen == downloadGen) {
                    _downloadState.value = DownloadState.Idle
                }
                throw ce
            } catch (t: Throwable) {
                coroutineContext.ensureActive()
                Timber.e(t, "SenseVoice download failed")
                // 失败仅清理 .tmp 解压半成品，保留 .part 供下次点击断点续传
                cleanupTmpFiles(modelDir(appCtx))
                _downloadState.value = DownloadState.Error(t.message.orEmpty().take(120))
            }
        }
    }

    /**
     * 通过 SAF URI 手动离线导入本地 SenseVoice 模型 `.zip` 包（完全无需网络）。
     */
    fun importFromUri(context: Context, uri: Uri) {
        val appCtx = context.applicationContext
        if (downloadJob?.isActive == true) return
        val gen = ++downloadGen
        _downloadState.value = DownloadState.Downloading(0)
        downloadJob = managerScope.launch {
            try {
                downloadMutex.withLock {
                    val dir = modelDir(appCtx)
                    dir.mkdirs()
                    cleanupTmpFiles(dir)
                    val stream = appCtx.contentResolver.openInputStream(uri)
                        ?: throw IllegalStateException("Cannot open selected file")
                    stream.use { input ->
                        extractAndVerifyZip(dir, input)
                    }
                    coroutineContext.ensureActive()
                    finalizeAfterPlace(appCtx)
                }
            } catch (ce: CancellationException) {
                cleanupTmpFiles(modelDir(appCtx))
                if (gen == downloadGen) {
                    _downloadState.value = DownloadState.Idle
                }
                throw ce
            } catch (t: Throwable) {
                coroutineContext.ensureActive()
                Timber.e(t, "SenseVoice local import failed")
                cleanupTmpFiles(modelDir(appCtx))
                _downloadState.value = DownloadState.Error(t.message.orEmpty().take(120))
            }
        }
    }

    /** 取消正在进行的下载或导入（中断在途 HTTP，`.tmp`/`.part` 清理由 IO 协程完成）。 */
    fun cancelDownload() {
        activeCall?.cancel()
        activeCall = null
        downloadJob?.cancel()
        downloadJob = null
        if (downloadJob?.isActive == true || activeCall != null) return
        _downloadState.value = DownloadState.Idle
    }

    // ----- 私有实现 -----

    private suspend fun finalizeAfterPlace(appCtx: Context) {
        _downloadState.value = DownloadState.Verifying
        val status = checkStatus(appCtx)
        coroutineContext.ensureActive()
        _downloadState.value = when (status) {
            SvModelStatus.Ready -> DownloadState.Ready
            is SvModelStatus.IntegrityError ->
                DownloadState.Error(
                    appCtx.getString(R.string.voice_error_sv_integrity, status.fileName)
                )
            SvModelStatus.Missing ->
                DownloadState.Error("model files still missing after install")
        }
    }

    private fun cleanupTmpFiles(dir: File) {
        dir.listFiles()?.forEach { if (it.name.endsWith(".tmp")) it.delete() }
    }

    private suspend fun downloadAndInstall(context: Context, useMirror: Boolean) {
        val dir = modelDir(context)
        dir.mkdirs()
        cleanupTmpFiles(dir)
        val partFile = File(dir, ZIP_PART_FILE)

        val urls = SenseVoiceModelSpec.candidateZipUrls(useMirror)
        var lastError: Throwable? = null
        for (url in urls) {
            coroutineContext.ensureActive()
            try {
                downloadZipResumable(url, partFile)
                coroutineContext.ensureActive()
                _downloadState.value = DownloadState.Verifying
                try {
                    partFile.inputStream().buffered().use { input ->
                        extractAndVerifyZip(dir, input, reportExtractProgress = false)
                    }
                } catch (extractErr: Throwable) {
                    if (extractErr !is CancellationException) {
                        // 压缩包或哈希校验失败：删除损坏的 .part，允许回退到下一个镜像源重下
                        partFile.delete()
                    }
                    throw extractErr
                }
                partFile.delete()
                return
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Timber.w(t, "SenseVoice download source failed: $url")
                lastError = t
            }
        }
        throw lastError ?: IllegalStateException("All download sources failed")
    }

    /**
     * 支持 HTTP `Range` 断点续传的 zip 下载：
     * - 续传前校验 `.part` 头部具备 ZIP 魔数 `PK\x03\x04`，防止脏镜像 HTML 污染断点；
     * - 拒绝 `text/html` 响应，避免公益镜像返回 200 错误页；
     * - `206` 追加写入，`200` 覆写，`416` 交由后续校验。
     */
    private suspend fun downloadZipResumable(url: String, partFile: File) {
        if (partFile.exists() && !hasZipMagicHeader(partFile)) {
            partFile.delete()
        }
        var existingBytes = if (partFile.exists()) partFile.length() else 0L
        val reqBuilder = Request.Builder().url(url).get()
        if (existingBytes > 0L) {
            reqBuilder.addHeader("Range", "bytes=$existingBytes-")
        }
        coroutineContext.ensureActive()
        val call = httpClient.newCall(reqBuilder.build())
        activeCall = call
        coroutineContext.ensureActive()
        try {
            call.execute().use { resp ->
                if (resp.code == 416 && existingBytes > 0L) {
                    return
                }
                if (!resp.isSuccessful && resp.code != 206) {
                    throw IllegalStateException("HTTP ${resp.code}: ${resp.message}")
                }
                val contentType = resp.header("Content-Type").orEmpty()
                if (contentType.startsWith("text/html", ignoreCase = true)) {
                    throw IllegalStateException("Unexpected HTML response from mirror")
                }
                val append = resp.code == 206 && existingBytes > 0L
                if (!append) existingBytes = 0L

                val body = resp.body
                val contentLength = body.contentLength()
                val totalBytes = if (contentLength > 0L) existingBytes + contentLength else -1L
                var written = existingBytes
                var lastPct = if (totalBytes > 0L) {
                    (written * 100 / totalBytes).toInt().coerceIn(0, 100)
                } else 0
                _downloadState.value = DownloadState.Downloading(lastPct)

                FileOutputStream(partFile, append).buffered().use { out ->
                    val input = body.byteStream()
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        coroutineContext.ensureActive()
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        written += n
                        if (totalBytes > 0L) {
                            val pct = (written * 100 / totalBytes).toInt().coerceIn(0, 100)
                            if (pct != lastPct) {
                                lastPct = pct
                                _downloadState.value = DownloadState.Downloading(pct)
                            }
                        }
                    }
                }
            }
        } finally {
            activeCall = null
        }
    }

    /**
     * 从 zip 输入流安全解压 `model.int8.onnx` 与 `tokens.txt`（防 zip bomb 上限 1.5x），
     * 随后逐文件执行 SHA-256 校验与原子落位。
     */
    private suspend fun extractAndVerifyZip(
        dir: File,
        zipInput: InputStream,
        reportExtractProgress: Boolean = true
    ) {
        val targets = mapOf(
            SenseVoiceModelSpec.MODEL_FILE to
                (File(dir, "${SenseVoiceModelSpec.MODEL_FILE}.tmp") to SenseVoiceModelSpec.model),
            SenseVoiceModelSpec.TOKENS_FILE to
                (File(dir, "${SenseVoiceModelSpec.TOKENS_FILE}.tmp") to SenseVoiceModelSpec.tokens)
        )
        val totalExpectedBytes =
            SenseVoiceModelSpec.model.sizeBytes + SenseVoiceModelSpec.tokens.sizeBytes
        val maxInflatedBytes = totalExpectedBytes * 3 / 2
        var extractedBytes = 0L
        var inflatedBytes = 0L
        var lastPct = -1
        val buf = ByteArray(DEFAULT_BUFFER_SIZE)
        val found = mutableSetOf<String>()

        ZipInputStream(zipInput).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                coroutineContext.ensureActive()
                val name = entry.name.substringAfterLast('/')
                val target = targets[name]
                if (target != null && !entry.isDirectory) {
                    val (tmpFile, _) = target
                    tmpFile.outputStream().use { out ->
                        while (true) {
                            coroutineContext.ensureActive()
                            val n = zis.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            extractedBytes += n
                            inflatedBytes += n
                            if (inflatedBytes > maxInflatedBytes) {
                                throw IllegalStateException("zip inflated size exceeds limit")
                            }
                            if (reportExtractProgress) {
                                val pct = (extractedBytes * 100 / totalExpectedBytes)
                                    .toInt().coerceIn(0, 100)
                                if (pct != lastPct) {
                                    lastPct = pct
                                    _downloadState.value = DownloadState.Downloading(pct)
                                }
                            }
                        }
                    }
                    coroutineContext.ensureActive()
                    found += name
                } else {
                    while (true) {
                        val n = zis.read(buf)
                        if (n < 0) break
                        inflatedBytes += n
                        if (inflatedBytes > maxInflatedBytes) {
                            throw IllegalStateException("zip inflated size exceeds limit")
                        }
                        coroutineContext.ensureActive()
                    }
                }
                coroutineContext.ensureActive()
                entry = zis.nextEntry
            }
        }
        if (found != targets.keys) {
            throw IllegalStateException(
                "zip missing entries: ${(targets.keys - found).joinToString(",")}"
            )
        }

        coroutineContext.ensureActive()
        _downloadState.value = DownloadState.Verifying
        verifyAndPlace(
            File(dir, "${SenseVoiceModelSpec.MODEL_FILE}.tmp"),
            File(dir, SenseVoiceModelSpec.MODEL_FILE),
            SenseVoiceModelSpec.model
        )
        coroutineContext.ensureActive()
        verifyAndPlace(
            File(dir, "${SenseVoiceModelSpec.TOKENS_FILE}.tmp"),
            File(dir, SenseVoiceModelSpec.TOKENS_FILE),
            SenseVoiceModelSpec.tokens
        )
    }

    private suspend fun verifyAndPlace(tmp: File, dest: File, spec: LocalModelFileSpec) {
        var destTouched = false
        try {
            if (tmp.length() != spec.sizeBytes) {
                throw IllegalStateException(
                    "${spec.name} size mismatch: ${tmp.length()} != ${spec.sizeBytes}"
                )
            }
            if (sha256Hex(tmp) != spec.sha256) {
                throw IllegalStateException("${spec.name} sha256 mismatch")
            }
            coroutineContext.ensureActive()
            dest.delete()
            destTouched = true
            coroutineContext.ensureActive()
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }
            hashCache.keys.removeIf { it.first == dest.absolutePath }
            hashCache[Triple(dest.absolutePath, dest.length(), dest.lastModified())] = spec.sha256
        } catch (t: Throwable) {
            tmp.delete()
            if (destTouched) dest.delete()
            throw t
        }
    }

    private fun hasZipMagicHeader(file: File): Boolean {
        if (file.length() < 4L) return false
        return runCatching {
            file.inputStream().use { input ->
                val magic = ByteArray(4)
                input.read(magic) == 4 &&
                    magic[0] == 0x50.toByte() &&
                    magic[1] == 0x4B.toByte() &&
                    magic[2] == 0x03.toByte() &&
                    magic[3] == 0x04.toByte()
            }
        }.getOrDefault(false)
    }

    private fun sha256HexCached(file: File): String {
        val key = Triple(file.absolutePath, file.length(), file.lastModified())
        return hashCache.getOrPut(key) { sha256Hex(file) }
    }

    private fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val read = input.read(buf)
                if (read < 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }
}
