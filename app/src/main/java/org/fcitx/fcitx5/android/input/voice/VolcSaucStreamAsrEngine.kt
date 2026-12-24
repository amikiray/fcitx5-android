/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.input.voice

import android.content.Context
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.fcitx.fcitx5.android.R
import org.json.JSONObject
import timber.log.Timber
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * 火山引擎豆包流式 ASR（SAUC v3 BigModel WebSocket 二进制协议）。
 *
 * 协议帧结构（大端序）：
 * - 4 字节头：`[version(4b)|headerSize(4b)] [msgType(4b)|flags(4b)] [serial(4b)|compression(4b)] [reserved]`
 * - 建连后发 Full Client Request（msgType=0x1, JSON+GZIP），随后逐帧发 Audio-Only Request
 *   （msgType=0x2, RAW+GZIP），结束时发带 `flags=0x2`（last packet）的末帧触发终稿。
 * - 服务端返回 Full Server Response（msgType=0x9）携带实时 `result.text`，出错返回 `0xF`。
 */
internal class VolcSaucStreamAsrEngine(
    private val context: Context,
    private val scope: CoroutineScope,
    private val auth: VolcAuthValues,
    private val model: VolcAsrModelEnum,
    private val enableDdc: Boolean,
    private val listener: VoiceAsrEngine.Listener
) : VoiceAsrEngine {

    companion object {
        private const val SAUC_ENDPOINT =
            "wss://openspeech.bytedance.com/api/v3/sauc/bigmodel"
        private const val FINAL_TIMEOUT_MS = 6000L
        private const val SAMPLE_RATE = 16000
        private const val BITS_PER_SAMPLE = 16
        private const val CHANNELS = 1
        private const val MAX_PREBUFFER_FRAMES = 25
    }

    override val supportsPartial: Boolean = true

    private val running = AtomicBoolean(false)
    private val cancelled = AtomicBoolean(false)
    private val finalDelivered = AtomicBoolean(false)
    private val sendLock = Any()
    private val prebuffer = ArrayDeque<ByteArray>()

    @Volatile private var ws: WebSocket? = null
    @Volatile private var wsReady = false
    @Volatile private var latestText = ""
    @Volatile private var finalDeferred: CompletableDeferred<String?>? = null

    override val isRunning: Boolean get() = running.get()

    override fun start() {
        if (running.get()) return
        if (!auth.hasCredentials()) {
            listener.onError(context.getString(R.string.voice_error_volc_unavailable))
            return
        }
        cancelled.set(false)
        finalDelivered.set(false)
        latestText = ""
        finalDeferred = null
        synchronized(sendLock) {
            wsReady = false
            prebuffer.clear()
        }
        running.set(true)

        val reqId = UUID.randomUUID().toString()
        val request = Request.Builder()
            .url(SAUC_ENDPOINT)
            .volcHeaders(
                auth = auth,
                resourceId = model.streamingResourceId,
                requestId = reqId,
                sequence = null,
                connectId = reqId
            )
            .build()

        ws = VoiceHttpClients.streamingClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (!running.get() || cancelled.get()) {
                    webSocket.close(1000, "stopped_before_open")
                    return
                }
                try {
                    val initJson = buildFullClientRequestJson()
                    synchronized(sendLock) {
                        if (!running.get() || cancelled.get()) {
                            prebuffer.clear()
                            webSocket.close(1000, "stopped_before_init")
                            return
                        }
                        webSocket.send(VolcSaucCodec.encodeFullClientRequest(initJson).toByteString())
                        while (prebuffer.isNotEmpty()) {
                            val frame = prebuffer.removeFirst()
                            webSocket.send(
                                VolcSaucCodec.encodeAudioFrame(frame, isLast = false).toByteString()
                            )
                        }
                        wsReady = true
                    }
                } catch (t: Throwable) {
                    Timber.e(t, "Volc SAUC init frame failed")
                    failSession(t.message ?: "init failed")
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                handleServerFrame(bytes.toByteArray())
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val detail = response?.header("X-Api-Message") ?: t.message ?: "WebSocket failure"
                Timber.w(t, "Volc SAUC failure: $detail")
                failSession(detail)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!cancelled.get() && finalDelivered.compareAndSet(false, true)) {
                    // 正常收尾中若服务端提前关闭且已有识别文本则兜底交付，否则按错误提示
                    if (latestText.isNotEmpty() && finalDeferred != null) {
                        listener.onFinal(latestText)
                    } else if (code != 1000) {
                        listener.onError(
                            context.getString(R.string.voice_error_volc_http, code, reason.take(120))
                        )
                    } else {
                        listener.onFinal(latestText)
                    }
                }
                finalDeferred?.complete(latestText)
            }
        })
    }

    override fun appendPcm(pcm: ByteArray) {
        if (!running.get()) return
        synchronized(sendLock) {
            if (!running.get()) return
            if (!wsReady) {
                prebuffer.addLast(pcm)
                while (prebuffer.size > MAX_PREBUFFER_FRAMES) prebuffer.removeFirst()
            } else {
                runCatching {
                    ws?.send(VolcSaucCodec.encodeAudioFrame(pcm, isLast = false).toByteString())
                }.onFailure { Timber.w(it, "Volc SAUC sendAudio failed") }
            }
        }
    }

    override fun stop() {
        if (!running.compareAndSet(true, false)) return
        try {
            listener.onStopped()
        } catch (t: Throwable) {
            Timber.e(t, "Volc SAUC onStopped failed")
        }
        val deferred = CompletableDeferred<String?>()
        finalDeferred = deferred

        scope.launch(Dispatchers.IO) {
            try {
                val socket = ws
                if (socket == null || !wsReady) {
                    deliverFallback(deferred)
                } else {
                    synchronized(sendLock) {
                        runCatching {
                            socket.send(
                                VolcSaucCodec.encodeAudioFrame(ByteArray(0), isLast = true)
                                    .toByteString()
                            )
                        }.onFailure { Timber.w(it, "Volc SAUC final packet send failed") }
                    }
                    val awaited = withTimeoutOrNull(FINAL_TIMEOUT_MS) { deferred.await() }
                    if (awaited == null && !cancelled.get() &&
                        finalDelivered.compareAndSet(false, true)
                    ) {
                        listener.onFinal(latestText.trim())
                    }
                }
            } finally {
                if (!deferred.isCompleted) deferred.complete(latestText)
                finalDeferred = null
                closeSocket("stop_finished")
            }
        }
    }

    override fun cancel() {
        cancelled.set(true)
        running.set(false)
        finalDelivered.set(true)
        finalDeferred?.complete(null)
        closeSocket("cancelled")
    }

    private fun handleServerFrame(raw: ByteArray) {
        val parsed = VolcSaucCodec.decodeServerFrame(raw) ?: return
        when (parsed) {
            is VolcSaucCodec.ServerFrame.Error -> {
                failSession(parsed.message.ifBlank { "error ${parsed.code}" }, parsed.code)
            }
            is VolcSaucCodec.ServerFrame.Response -> {
                val text = try {
                    JSONObject(parsed.payloadJson)
                        .optJSONObject("result")
                        ?.optString("text", "")
                        .orEmpty()
                } catch (_: Throwable) {
                    ""
                }
                if (text.isNotEmpty()) {
                    latestText = text
                    if (running.get() && !cancelled.get()) {
                        listener.onPartial(text)
                    }
                }
                if (parsed.isLast) {
                    val finalStr = latestText.trim()
                    if (!cancelled.get() && finalDelivered.compareAndSet(false, true)) {
                        running.set(false)
                        listener.onFinal(finalStr)
                    }
                    finalDeferred?.complete(finalStr)
                    closeSocket("completed")
                }
            }
        }
    }

    private fun failSession(message: String, code: Int = 0) {
        running.set(false)
        if (!cancelled.get() && finalDelivered.compareAndSet(false, true)) {
            val formatted = if (code != 0) {
                context.getString(R.string.voice_error_volc_http, code, message.take(120))
            } else {
                context.getString(R.string.voice_error_failed) + ": ${message.take(120)}"
            }
            listener.onError(formatted)
        }
        finalDeferred?.complete(null)
        closeSocket("error")
    }

    private fun deliverFallback(deferred: CompletableDeferred<String?>) {
        val text = latestText.trim()
        if (!cancelled.get() && finalDelivered.compareAndSet(false, true)) {
            listener.onFinal(text)
        }
        if (!deferred.isCompleted) deferred.complete(text)
    }

    private fun closeSocket(reason: String) {
        synchronized(sendLock) {
            wsReady = false
            prebuffer.clear()
        }
        val socket = ws
        ws = null
        runCatching { socket?.close(1000, reason) }
    }

    private fun buildFullClientRequestJson(): String = JSONObject().apply {
        put("user", JSONObject().apply { put("uid", auth.appKey) })
        put("audio", JSONObject().apply {
            put("format", "pcm")
            put("rate", SAMPLE_RATE)
            put("bits", BITS_PER_SAMPLE)
            put("channel", CHANNELS)
        })
        put("request", JSONObject().apply {
            put("model_name", "bigmodel")
            put("enable_itn", true)
            put("enable_punc", true)
            put("enable_ddc", enableDdc)
            put("show_utterances", true)
        })
    }.toString()
}

/**
 * 火山引擎 SAUC v3 二进制帧编解码器（纯 JVM，无 Android 依赖，可直接单测）。
 */
internal object VolcSaucCodec {
    private const val PROTOCOL_VERSION_HEADER_SIZE: Byte = 0x11 // v1, header=4B
    private const val MSG_FULL_CLIENT_REQUEST = 0x1
    private const val MSG_AUDIO_ONLY_REQUEST = 0x2
    private const val MSG_FULL_SERVER_RESPONSE = 0x9
    private const val MSG_SERVER_ERROR_RESPONSE = 0xF

    private const val FLAG_NONE = 0x0
    private const val FLAG_POS_SEQUENCE = 0x1
    private const val FLAG_LAST_PACKET = 0x2
    private const val FLAG_NEG_WITH_SEQUENCE = 0x3

    private const val SERIAL_NONE = 0x0
    private const val SERIAL_JSON = 0x1
    private const val COMPRESSION_NONE = 0x0
    private const val COMPRESSION_GZIP = 0x1

    sealed class ServerFrame {
        data class Response(val payloadJson: String, val isLast: Boolean) : ServerFrame()
        data class Error(val code: Int, val message: String) : ServerFrame()
    }

    fun encodeFullClientRequest(json: String): ByteArray {
        val compressed = gzip(json.toByteArray(Charsets.UTF_8))
        return ByteBuffer.allocate(8 + compressed.size).order(ByteOrder.BIG_ENDIAN).apply {
            put(PROTOCOL_VERSION_HEADER_SIZE)
            put(((MSG_FULL_CLIENT_REQUEST shl 4) or FLAG_NONE).toByte())
            put(((SERIAL_JSON shl 4) or COMPRESSION_GZIP).toByte())
            put(0)
            putInt(compressed.size)
            put(compressed)
        }.array()
    }

    fun encodeAudioFrame(pcm: ByteArray, isLast: Boolean): ByteArray {
        val compressed = gzip(pcm)
        val flags = if (isLast) FLAG_LAST_PACKET else FLAG_NONE
        return ByteBuffer.allocate(8 + compressed.size).order(ByteOrder.BIG_ENDIAN).apply {
            put(PROTOCOL_VERSION_HEADER_SIZE)
            put(((MSG_AUDIO_ONLY_REQUEST shl 4) or flags).toByte())
            put(((SERIAL_NONE shl 4) or COMPRESSION_GZIP).toByte())
            put(0)
            putInt(compressed.size)
            put(compressed)
        }.array()
    }

    fun decodeServerFrame(raw: ByteArray): ServerFrame? {
        if (raw.size < 8) return null
        val headerWords = raw[0].toInt() and 0x0F
        val headerBytes = (headerWords * 4).coerceAtLeast(4)
        if (raw.size < headerBytes + 4) return null

        val b1 = raw[1].toInt() and 0xFF
        val msgType = (b1 ushr 4) and 0x0F
        val flags = b1 and 0x0F
        val compression = raw[2].toInt() and 0x0F

        val buf = ByteBuffer.wrap(raw).order(ByteOrder.BIG_ENDIAN)
        var offset = headerBytes

        if (msgType == MSG_SERVER_ERROR_RESPONSE) {
            if (raw.size < offset + 8) return null
            val code = buf.getInt(offset)
            val msgLen = buf.getInt(offset + 4)
            offset += 8
            val end = (offset + msgLen).coerceAtMost(raw.size)
            val payloadBytes = raw.copyOfRange(offset, end)
            val text = decodePayload(payloadBytes, compression)
            return ServerFrame.Error(code, text)
        }

        if (msgType != MSG_FULL_SERVER_RESPONSE) return null

        val hasSequence = (flags == FLAG_POS_SEQUENCE || flags == FLAG_NEG_WITH_SEQUENCE)
        val isLast = (flags == FLAG_LAST_PACKET || flags == FLAG_NEG_WITH_SEQUENCE)
        if (hasSequence) {
            if (raw.size < offset + 4) return null
            offset += 4 // 跳过 sequence 字段
        }
        if (raw.size < offset + 4) return null
        val payloadSize = buf.getInt(offset)
        offset += 4
        if (payloadSize < 0 || offset + payloadSize > raw.size) return null

        val payloadBytes = raw.copyOfRange(offset, offset + payloadSize)
        val json = decodePayload(payloadBytes, compression)
        return ServerFrame.Response(json, isLast)
    }

    private fun decodePayload(bytes: ByteArray, compression: Int): String = try {
        val raw = if (compression == COMPRESSION_GZIP) gunzip(bytes) else bytes
        String(raw, Charsets.UTF_8)
    } catch (_: Throwable) {
        ""
    }

    private fun gzip(data: ByteArray): ByteArray {
        val baos = ByteArrayOutputStream()
        GZIPOutputStream(baos).use { it.write(data) }
        return baos.toByteArray()
    }

    private fun gunzip(data: ByteArray): ByteArray {
        if (data.isEmpty()) return ByteArray(0)
        return GZIPInputStream(ByteArrayInputStream(data)).use { it.readBytes() }
    }
}
