/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.data.pinyin

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import org.fcitx.fcitx5.android.core.reloadPinyinDict
import org.fcitx.fcitx5.android.daemon.FcitxDaemon
import org.fcitx.fcitx5.android.data.pinyin.dict.LibIMEDictionary
import timber.log.Timber
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

private const val RELEASE_CACHE_TTL_MS = 5 * 60 * 1000L

sealed class DictDownloadState {
    object Idle : DictDownloadState()
    object Resolving : DictDownloadState()
    data class Downloading(
        val progressPercent: Int,
        val downloadedBytes: Long,
        val totalBytes: Long
    ) : DictDownloadState()

    object Verifying : DictDownloadState()
    data class Error(val message: String) : DictDownloadState()
}

/**
 * Process-level on-demand downloader for LibIME `.dict` pinyin dictionaries.
 *
 * Downloads survive dialog dismissal / configuration changes, support per-dict
 * concurrency and cancellation, fall back across mirrors to direct GitHub,
 * validate the LibIME binary magic header (`00 0F C6 13`) before atomically
 * installing into [PinyinDictManager], and trigger a fcitx5 dict reload on success.
 */
object PinyinDictDownloader {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _states = MutableStateFlow<Map<String, DictDownloadState>>(emptyMap())
    val states: StateFlow<Map<String, DictDownloadState>> = _states.asStateFlow()

    private val _installedEvents = MutableSharedFlow<LibIMEDictionary>(extraBufferCapacity = 16)
    val installedEvents: SharedFlow<LibIMEDictionary> = _installedEvents.asSharedFlow()

    private val jobs = ConcurrentHashMap<String, Job>()
    private val activeCalls = ConcurrentHashMap<String, Call>()
    private val activeTempNames = ConcurrentHashMap<String, String>()

    private data class CachedRelease(
        val fetchedAtMs: Long,
        val jsonBody: String?
    )

    private val releaseCache = ConcurrentHashMap<String, CachedRelease>()

    private val downloadClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private val metadataClient: OkHttpClient by lazy {
        downloadClient.newBuilder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .callTimeout(5, TimeUnit.SECONDS)
            .build()
    }

    fun activeTempFileNames(): Set<String> = activeTempNames.values.toSet()

    fun startDownload(dict: OnlinePinyinDict, useMirror: Boolean) {
        val id = dict.id
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val currentJob = coroutineContext[Job]
            var tmpFile: File? = null
            var tmpFileName: String? = null
            try {
                updateStateIfCurrent(id, currentJob, DictDownloadState.Resolving)
                val primaryUrl = resolveDownloadUrl(dict)
                coroutineContext.ensureActive()

                val urls = buildList {
                    addAll(OnlinePinyinDict.candidateUrls(primaryUrl, useMirror))
                    if (primaryUrl != dict.fallbackUrl) {
                        addAll(OnlinePinyinDict.candidateUrls(dict.fallbackUrl, useMirror))
                    }
                }.distinct()

                val targetTmp = PinyinDictManager.createTempDownloadFile(id)
                tmpFile = targetTmp
                tmpFileName = targetTmp.name
                activeTempNames[id] = targetTmp.name
                downloadFromCandidates(id, currentJob, urls, targetTmp)
                coroutineContext.ensureActive()

                updateStateIfCurrent(id, currentJob, DictDownloadState.Verifying)
                val installed = PinyinDictManager.installDownloadedDict(targetTmp, id).getOrThrow()
                tmpFile = null
                coroutineContext.ensureActive()

                // Trigger fcitx5 dict reload immediately so background completions take effect
                // even if the user already navigated away from PinyinDictionaryFragment.
                // Guard with runCatching because a client may disconnect right after lookup.
                runCatching {
                    FcitxDaemon.getFirstConnectionOrNull()?.runIfReady {
                        reloadPinyinDict()
                    }
                }.onFailure {
                    Timber.w(it, "Skipped immediate reloadPinyinDict after installing $id")
                }
                clearStateIfCurrent(id, currentJob)
                _installedEvents.tryEmit(installed)
            } catch (ce: CancellationException) {
                tmpFile?.delete()
                clearStateIfCurrent(id, currentJob)
                throw ce
            } catch (t: Throwable) {
                tmpFile?.delete()
                coroutineContext.ensureActive()
                Timber.e(t, "Failed to download dictionary $id")
                val msg = t.message.orEmpty().ifBlank { t.javaClass.simpleName }.take(120)
                updateStateIfCurrent(id, currentJob, DictDownloadState.Error(msg))
            } finally {
                tmpFileName?.let { activeTempNames.remove(id, it) }
                jobs.remove(id, currentJob)
            }
        }
        val registered = jobs.compute(id) { _, existing ->
            if (existing?.isActive == true) existing else job
        }
        if (registered === job) {
            job.start()
        } else {
            job.cancel()
        }
    }

    fun cancelDownload(id: String) {
        // Cancel the Job BEFORE cancelling the OkHttp Call so coroutineContext.isActive
        // is already false when call.execute() unblocks with IOException("Canceled").
        jobs.remove(id)?.cancel()
        activeCalls.remove(id)?.cancel()
        clearState(id)
    }

    private suspend fun resolveDownloadUrl(dict: OnlinePinyinDict): String {
        val prefix = dict.githubLatestAssetPrefix ?: return dict.fallbackUrl
        val now = System.currentTimeMillis()
        val cached = releaseCache[dict.sourceRepo]
        if (cached != null && now - cached.fetchedAtMs < RELEASE_CACHE_TTL_MS) {
            return cached.jsonBody?.let {
                OnlinePinyinDict.parseLatestReleaseAssetUrl(it, prefix)
            } ?: dict.fallbackUrl
        }
        val apiUrl = "https://api.github.com/repos/${dict.sourceRepo}/releases/latest"
        return try {
            coroutineContext.ensureActive()
            val req = Request.Builder()
                .url(apiUrl)
                .header("Accept", "application/vnd.github+json")
                .get()
                .build()
            val call = metadataClient.newCall(req)
            activeCalls[dict.id] = call
            try {
                call.execute().use { resp ->
                    if (!resp.isSuccessful) {
                        releaseCache[dict.sourceRepo] = CachedRelease(now, null)
                        return dict.fallbackUrl
                    }
                    val body = resp.body.string()
                    releaseCache[dict.sourceRepo] = CachedRelease(now, body)
                    OnlinePinyinDict.parseLatestReleaseAssetUrl(body, prefix) ?: dict.fallbackUrl
                }
            } finally {
                activeCalls.remove(dict.id, call)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            coroutineContext.ensureActive()
            releaseCache[dict.sourceRepo] = CachedRelease(now, null)
            Timber.d(t, "Latest release lookup failed for ${dict.id}, using fallback URL")
            dict.fallbackUrl
        }
    }

    private suspend fun downloadFromCandidates(
        id: String,
        currentJob: Job?,
        urls: List<String>,
        tmpFile: File
    ) {
        var lastError: Throwable? = null
        for (url in urls) {
            coroutineContext.ensureActive()
            tmpFile.delete()
            try {
                downloadSingle(id, currentJob, url, tmpFile)
                return
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                coroutineContext.ensureActive()
                Timber.w(t, "Dictionary source failed for $id: $url")
                tmpFile.delete()
                lastError = t
            }
        }
        throw lastError ?: IOException("All download sources failed")
    }

    private suspend fun downloadSingle(
        id: String,
        currentJob: Job?,
        url: String,
        tmpFile: File
    ) {
        val req = Request.Builder().url(url).get().build()
        val call = downloadClient.newCall(req)
        activeCalls[id] = call
        try {
            call.execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IOException("HTTP ${resp.code}: ${resp.message}")
                }
                val contentType = resp.header("Content-Type").orEmpty()
                if (contentType.startsWith("text/html", ignoreCase = true) ||
                    contentType.startsWith("application/json", ignoreCase = true)
                ) {
                    throw IOException("Unexpected response type: $contentType")
                }
                val body = resp.body
                val totalBytes = body.contentLength()
                updateStateIfCurrent(id, currentJob, DictDownloadState.Downloading(0, 0L, totalBytes))

                var downloaded = 0L
                var lastPct = -1
                var lastReportedBytes = 0L
                val headerBuf = ByteArray(OnlinePinyinDict.LIBIME_BINARY_MAGIC.size)
                var headerFilled = 0
                var headerChecked = false

                FileOutputStream(tmpFile).buffered().use { out ->
                    val input = body.byteStream()
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        coroutineContext.ensureActive()
                        val n = input.read(buf)
                        if (n < 0) break

                        // Fail fast if a mirror returns HTML/corrupt data instead of a LibIME dict.
                        if (!headerChecked) {
                            val toCopy = minOf(n, headerBuf.size - headerFilled)
                            System.arraycopy(buf, 0, headerBuf, headerFilled, toCopy)
                            headerFilled += toCopy
                            if (headerFilled == headerBuf.size) {
                                if (!OnlinePinyinDict.hasValidLibImeMagic(headerBuf)) {
                                    throw IOException("Invalid LibIME dictionary header")
                                }
                                headerChecked = true
                            }
                        }

                        out.write(buf, 0, n)
                        downloaded += n
                        if (totalBytes > 0L) {
                            val pct = (downloaded * 100 / totalBytes).toInt().coerceIn(0, 100)
                            if (pct != lastPct) {
                                lastPct = pct
                                updateStateIfCurrent(
                                    id,
                                    currentJob,
                                    DictDownloadState.Downloading(pct, downloaded, totalBytes)
                                )
                            }
                        } else if (downloaded - lastReportedBytes >= 256 * 1024L) {
                            lastReportedBytes = downloaded
                            updateStateIfCurrent(
                                id,
                                currentJob,
                                DictDownloadState.Downloading(-1, downloaded, -1L)
                            )
                        }
                    }
                }
                if (!headerChecked || downloaded < OnlinePinyinDict.MIN_VALID_DICT_BYTES) {
                    throw IOException("Downloaded dictionary file is incomplete or invalid")
                }
                if (totalBytes > 0L && downloaded != totalBytes) {
                    throw IOException("Incomplete download: $downloaded / $totalBytes bytes")
                }
            }
        } finally {
            activeCalls.remove(id, call)
        }
    }

    private fun updateStateIfCurrent(id: String, currentJob: Job?, state: DictDownloadState) {
        if (jobs[id] === currentJob) {
            _states.update { it + (id to state) }
        }
    }

    private fun clearStateIfCurrent(id: String, currentJob: Job?) {
        if (jobs[id] === currentJob) {
            clearState(id)
        }
    }

    private fun clearState(id: String) {
        _states.update { it - id }
    }
}
