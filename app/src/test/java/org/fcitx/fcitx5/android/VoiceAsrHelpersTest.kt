/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android

import kotlinx.coroutines.runBlocking
import org.fcitx.fcitx5.android.input.voice.AudioFrameMetrics
import org.fcitx.fcitx5.android.input.voice.BaseFileAsrEngine
import org.fcitx.fcitx5.android.input.voice.BasicTextPostProcessor
import org.fcitx.fcitx5.android.input.voice.DASH_MODEL_FUN_ASR_REALTIME
import org.fcitx.fcitx5.android.input.voice.DASH_MODEL_QWEN3_REALTIME
import org.fcitx.fcitx5.android.input.voice.DASH_MODEL_QWEN_AUDIO_31_MESSAGE
import org.fcitx.fcitx5.android.input.voice.DEFAULT_DASH_MODEL
import org.fcitx.fcitx5.android.input.voice.LlmPolishPostProcessor
import org.fcitx.fcitx5.android.input.voice.OpenAiCompatFileAsrEngine
import org.fcitx.fcitx5.android.input.voice.VoiceActivityDetector
import org.fcitx.fcitx5.android.input.voice.VoiceAudioSegmenter
import org.fcitx.fcitx5.android.input.voice.VoiceWaveformView
import org.fcitx.fcitx5.android.input.voice.VolcAuthValues
import org.fcitx.fcitx5.android.input.voice.VolcSaucCodec
import org.fcitx.fcitx5.android.input.voice.isQwen3RealtimeModel
import org.fcitx.fcitx5.android.input.voice.isRecognitionStreamingModel
import org.fcitx.fcitx5.android.input.voice.normalizeDashAsrModel
import org.fcitx.fcitx5.android.input.voice.parseDashLanguages
import org.fcitx.fcitx5.android.input.voice.pcmChunksToFloatArray
import org.fcitx.fcitx5.android.input.voice.stripNonHeaderChars
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.GZIPOutputStream

class VoiceAsrHelpersTest {

    @Test
    fun writeWavHeaderProducesValidRiffPcmHeader() {
        val pcmSize = 3200
        val out = ByteArrayOutputStream()
        BaseFileAsrEngine.writeWavHeader(out, pcmSize)
        val header = out.toByteArray()

        assertEquals(44, header.size)
        assertEquals("RIFF", String(header, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(header, 8, 4, Charsets.US_ASCII))
        assertEquals("fmt ", String(header, 12, 4, Charsets.US_ASCII))
        assertEquals("data", String(header, 36, 4, Charsets.US_ASCII))

        val buf = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(36 + pcmSize, buf.getInt(4))
        assertEquals(16, buf.getInt(16))
        assertEquals(1.toShort(), buf.getShort(20))
        assertEquals(1.toShort(), buf.getShort(22))
        assertEquals(16000, buf.getInt(24))
        assertEquals(32000, buf.getInt(28))
        assertEquals(2.toShort(), buf.getShort(32))
        assertEquals(16.toShort(), buf.getShort(34))
        assertEquals(pcmSize, buf.getInt(40))
    }

    @Test
    fun pcmChunksToFloatArrayHandlesOddChunkBoundariesAndExtremes() {
        val raw = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(0)
            .putShort(16384)
            .putShort(Short.MIN_VALUE)
            .putShort(Short.MAX_VALUE)
            .array()

        val chunks = listOf(
            raw.copyOfRange(0, 3),
            raw.copyOfRange(3, 5),
            raw.copyOfRange(5, 8)
        )
        val floats = pcmChunksToFloatArray(chunks, raw.size)
        assertEquals(4, floats.size)
        assertEquals(0.0f, floats[0], 1e-5f)
        assertEquals(0.5f, floats[1], 1e-5f)
        assertEquals(-1.0f, floats[2], 1e-5f)
        assertEquals(32767 / 32768.0f, floats[3], 1e-5f)
        assertArrayEquals(FloatArray(0), pcmChunksToFloatArray(listOf(byteArrayOf(0x01)), 1), 0f)
    }

    @Test
    fun volcAuthMasksSecretsAndStripsNonHeaderChars() {
        val newAuth = VolcAuthValues(
            useNewAuth = true,
            apiKey = "secret-key\r\n中文",
            appKey = "",
            accessKey = ""
        )
        assertTrue(newAuth.hasCredentials())
        assertEquals(listOf("X-Api-Key" to "secret-key"), newAuth.credentialHeaders())
        assertFalse(newAuth.toString().contains("secret-key"))
        assertEquals("abc", "a\tb\nc\u007F".stripNonHeaderChars())

        val oldAuthIncomplete = VolcAuthValues(
            useNewAuth = false,
            apiKey = "ignored",
            appKey = "app",
            accessKey = ""
        )
        assertFalse(oldAuthIncomplete.hasCredentials())
    }

    @Test
    fun dashModelHelpersNormalizeAndClassify() {
        assertEquals(DEFAULT_DASH_MODEL, normalizeDashAsrModel("  "))
        assertEquals(
            DASH_MODEL_QWEN3_REALTIME,
            normalizeDashAsrModel("qwen3-asr-flash-realtime-2026-02-10")
        )
        assertTrue(isRecognitionStreamingModel(DASH_MODEL_FUN_ASR_REALTIME))
        assertTrue(isRecognitionStreamingModel(DASH_MODEL_QWEN_AUDIO_31_MESSAGE))
        assertFalse(isRecognitionStreamingModel(DASH_MODEL_QWEN3_REALTIME))
        assertTrue(isQwen3RealtimeModel(DASH_MODEL_QWEN3_REALTIME))
        assertEquals(listOf("zh", "en", "ja", "ko"), parseDashLanguages("zh, en, zh, ja, ko, fr"))
    }

    @Test
    fun vadDetectsSpeechOnsetAndAutoStopsAfterTrailingSilence() {
        val vad = VoiceActivityDetector(frameDurationMs = 100L, autoStopSilenceMs = 500L)
        // 2 silent frames (<3 frames) -> not yet pure silence
        repeat(2) {
            assertFalse(vad.onFrame(AudioFrameMetrics(rms = 20, zcr = 0.05f)))
        }
        assertFalse(vad.isPureSilence)
        // 3rd silent frame -> pure silence confirmed
        assertFalse(vad.onFrame(AudioFrameMetrics(rms = 30, zcr = 0.05f)))
        assertTrue(vad.isPureSilence)
        assertFalse(vad.hasDetectedSpeech)

        // Quiet whisper (rms = 100 >= 60) clears pure silence even before onset
        val whisperVad = VoiceActivityDetector(frameDurationMs = 100L, autoStopSilenceMs = 0L)
        repeat(4) { whisperVad.onFrame(AudioFrameMetrics(rms = 100, zcr = 0.06f)) }
        assertFalse(whisperVad.isPureSilence)

        // Single click frame does not confirm speech
        assertFalse(vad.onFrame(AudioFrameMetrics(rms = 900, zcr = 0.08f)))
        assertFalse(vad.hasDetectedSpeech)
        assertFalse(vad.onFrame(AudioFrameMetrics(rms = 30, zcr = 0.05f)))

        // Two consecutive voice frames confirm speech
        assertFalse(vad.onFrame(AudioFrameMetrics(rms = 1200, zcr = 0.08f)))
        assertFalse(vad.onFrame(AudioFrameMetrics(rms = 1400, zcr = 0.09f)))
        assertTrue(vad.hasDetectedSpeech)
        assertFalse(vad.isPureSilence)

        // 4 silent frames (400ms < 500ms) -> not yet stopped; 5th frame (500ms) -> auto-stop!
        repeat(4) {
            assertFalse(vad.onFrame(AudioFrameMetrics(rms = 35, zcr = 0.04f)))
        }
        assertTrue(vad.onFrame(AudioFrameMetrics(rms = 35, zcr = 0.04f)))
    }

    @Test
    fun audioSegmenterSplitsLongAudioAtPauseAndJoinsSegments() {
        val sr = 100 // 100 Hz synthetic rate for fast test
        val total = FloatArray(40 * sr) { 0.5f }
        // Insert a clear 1s silence pause around 22s..23s (inside [18s, 28s])
        for (i in (22 * sr) until (23 * sr)) {
            total[i] = 0.0f
        }
        val segments = VoiceAudioSegmenter.segmentByEnergyPause(
            samples = total,
            sampleRate = sr,
            maxSegmentSamples = 28 * sr,
            searchStartSamples = 18 * sr
        )
        assertEquals(2, segments.size)
        // First segment should split right inside the 22s..23s silence pause
        assertTrue(segments[0].size in (22 * sr)..(23 * sr))
        assertEquals(total.size, segments[0].size + segments[1].size)

        // Short audio is untouched
        val shortAudio = FloatArray(10 * sr) { 0.3f }
        assertEquals(1, VoiceAudioSegmenter.segmentByEnergyPause(shortAudio, sr, 28 * sr, 18 * sr).size)

        // Smart segment joining
        assertEquals("你好世界", VoiceAudioSegmenter.joinSegments(listOf("你好", "世界")))
        assertEquals("hello world", VoiceAudioSegmenter.joinSegments(listOf("hello", "world")))
        assertEquals("你好world", VoiceAudioSegmenter.joinSegments(listOf("你好", "world")))
    }

    @Test
    fun basicTextPostProcessorAppliesPanguAndPeriodStrip() = runBlocking {
        val processor = BasicTextPostProcessor(stripTrailingPeriod = true, panguSpacing = true)
        assertEquals("今天用了GPT4很不错", BasicTextPostProcessor(false, false).process("今天用了GPT4很不错"))
        assertEquals("今天用了 GPT4 很不错", processor.process("今天用了GPT4很不错。"))
        assertEquals("等等...", processor.process("等等..."))
        assertEquals("啊。。", processor.process("啊。。"))
        assertEquals("Hello world", processor.process("Hello world."))
    }

    @Test
    fun endpointNormalizationHandlesBaseUrlsAndFullPaths() {
        assertEquals(
            "https://api.openai.com/v1/audio/transcriptions",
            OpenAiCompatFileAsrEngine.normalizeEndpoint("https://api.openai.com")
        )
        assertEquals(
            "https://api.groq.com/openai/v1/audio/transcriptions",
            OpenAiCompatFileAsrEngine.normalizeEndpoint("https://api.groq.com/openai/v1/")
        )
        assertEquals(
            "http://192.168.1.5:8000/v1/audio/transcriptions",
            OpenAiCompatFileAsrEngine.normalizeEndpoint("http://192.168.1.5:8000/v1/audio/transcriptions")
        )
        assertEquals(
            "https://api.openai.com/v1/chat/completions",
            LlmPolishPostProcessor.normalizeChatEndpoint("https://api.openai.com/v1")
        )
        assertEquals(
            "https://example.com/v1/chat/completions",
            LlmPolishPostProcessor.normalizeChatEndpoint("https://example.com")
        )
    }

    @Test
    fun volcSaucCodecEncodesClientAndDecodesServerFrames() {
        val initPacket = VolcSaucCodec.encodeFullClientRequest("{\"hello\":1}")
        assertEquals(0x11.toByte(), initPacket[0])
        assertEquals(0x10.toByte(), initPacket[1]) // full client, no flags
        assertEquals(0x11.toByte(), initPacket[2]) // JSON + GZIP

        val audioLast = VolcSaucCodec.encodeAudioFrame(byteArrayOf(1, 2, 3, 4), isLast = true)
        assertEquals(0x22.toByte(), audioLast[1]) // audio-only + last packet flag

        // Construct a synthetic gzipped server response with sequence + last flag (0x93)
        val payloadJson = "{\"result\":{\"text\":\"测试语音\"}}"
        val gz = ByteArrayOutputStream().apply {
            GZIPOutputStream(this).use { it.write(payloadJson.toByteArray(Charsets.UTF_8)) }
        }.toByteArray()
        val serverRaw = ByteBuffer.allocate(4 + 4 + 4 + gz.size).order(ByteOrder.BIG_ENDIAN).apply {
            put(0x11.toByte())
            put(0x93.toByte()) // Full Server Response (0x9) | neg-with-seq/last (0x3)
            put(0x11.toByte()) // JSON + GZIP
            put(0)
            putInt(-1)         // sequence
            putInt(gz.size)
            put(gz)
        }.array()

        val decoded = VolcSaucCodec.decodeServerFrame(serverRaw)
        assertTrue(decoded is VolcSaucCodec.ServerFrame.Response)
        val resp = decoded as VolcSaucCodec.ServerFrame.Response
        assertEquals(payloadJson, resp.payloadJson)
        assertTrue(resp.isLast)

        // Error frame (0xF0, uncompressed)
        val errMsg = "invalid token".toByteArray(Charsets.UTF_8)
        val errRaw = ByteBuffer.allocate(4 + 4 + 4 + errMsg.size).order(ByteOrder.BIG_ENDIAN).apply {
            put(0x11.toByte())
            put(0xF0.toByte())
            put(0x00.toByte())
            put(0)
            putInt(45000001)
            putInt(errMsg.size)
            put(errMsg)
        }.array()
        val errDecoded = VolcSaucCodec.decodeServerFrame(errRaw)
        assertTrue(errDecoded is VolcSaucCodec.ServerFrame.Error)
        val err = errDecoded as VolcSaucCodec.ServerFrame.Error
        assertEquals(45000001, err.code)
        assertEquals("invalid token", err.message)
    }

    @Test
    fun waveformAmplitudeMappingIsBoundedAndMonotonic() {
        assertEquals(0f, VoiceWaveformView.rmsToAmplitude(-10), 0f)
        assertEquals(1f, VoiceWaveformView.rmsToAmplitude(99999), 0f)
        assertEquals(0f, VoiceWaveformView.amplitudeToLevel(0f), 1e-5f)
        val mid = VoiceWaveformView.amplitudeToLevel(0.25f)
        val high = VoiceWaveformView.amplitudeToLevel(0.8f)
        assertTrue(mid in 0f..1f)
        assertTrue(high >= mid && high <= 1f)
    }
}
