/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android

import org.fcitx.fcitx5.android.input.voice.BaseFileAsrEngine
import org.fcitx.fcitx5.android.input.voice.DASH_MODEL_FUN_ASR_REALTIME
import org.fcitx.fcitx5.android.input.voice.DASH_MODEL_QWEN3_REALTIME
import org.fcitx.fcitx5.android.input.voice.DASH_MODEL_QWEN_AUDIO_31_MESSAGE
import org.fcitx.fcitx5.android.input.voice.DEFAULT_DASH_MODEL
import org.fcitx.fcitx5.android.input.voice.VolcAuthValues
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
        assertEquals(1.toShort(), buf.getShort(20)) // PCM
        assertEquals(1.toShort(), buf.getShort(22)) // mono
        assertEquals(16000, buf.getInt(24))         // sample rate
        assertEquals(32000, buf.getInt(28))         // byte rate
        assertEquals(2.toShort(), buf.getShort(32)) // block align
        assertEquals(16.toShort(), buf.getShort(34)) // bits per sample
        assertEquals(pcmSize, buf.getInt(40))
    }

    @Test
    fun pcmChunksToFloatArrayHandlesOddChunkBoundariesAndExtremes() {
        // Samples: 0, 16384 (0.5), -32768 (-1.0), 32767 (~1.0)
        val raw = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(0)
            .putShort(16384)
            .putShort(Short.MIN_VALUE)
            .putShort(Short.MAX_VALUE)
            .array()

        // Split across odd byte boundaries: [3 bytes, 2 bytes, 3 bytes]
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
}
