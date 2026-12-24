/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android

import org.fcitx.fcitx5.android.data.pinyin.OnlinePinyinDict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PinyinDictDownloaderTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun catalogEntriesAreValidAndUnique() {
        val ids = mutableSetOf<String>()
        assertTrue(OnlinePinyinDict.catalog.isNotEmpty())
        for (entry in OnlinePinyinDict.catalog) {
            assertTrue("Duplicate catalog id: ${entry.id}", ids.add(entry.id))
            assertTrue("Invalid dict name: ${entry.id}", OnlinePinyinDict.isValidDictName(entry.id))
            assertTrue("Fallback URL must be https: ${entry.fallbackUrl}", entry.fallbackUrl.startsWith("https://"))
            assertTrue("Fallback URL must point to .dict: ${entry.fallbackUrl}", entry.fallbackUrl.endsWith(".dict"))
            assertTrue("Target filename must end with .dict", entry.fileName.endsWith(".dict"))
        }
    }

    @Test
    fun dictNameValidationRejectsTraversalAndIllegalNames() {
        assertTrue(OnlinePinyinDict.isValidDictName("zhwiki"))
        assertTrue(OnlinePinyinDict.isValidDictName("web-slang"))
        assertTrue(OnlinePinyinDict.isValidDictName("custom_dict.v2"))

        assertFalse(OnlinePinyinDict.isValidDictName(""))
        assertFalse(OnlinePinyinDict.isValidDictName(".hidden"))
        assertFalse(OnlinePinyinDict.isValidDictName("../escape"))
        assertFalse(OnlinePinyinDict.isValidDictName("a/b"))
        assertFalse(OnlinePinyinDict.isValidDictName("a\\b"))
        assertFalse(OnlinePinyinDict.isValidDictName("a..b"))
        assertFalse(OnlinePinyinDict.isValidDictName("has space"))
    }

    @Test
    fun libImeMagicHeaderValidation() {
        // Real LibIME binary v2 header: 00 0F C6 13 00 00 00 02 + payload
        val validBytes = byteArrayOf(
            0x00, 0x0F, 0xC6.toByte(), 0x13,
            0x00, 0x00, 0x00, 0x02,
            0x28, 0xB5.toByte(), 0x2F, 0xFD.toByte()
        )
        assertTrue(OnlinePinyinDict.hasValidLibImeMagic(validBytes))

        val htmlBytes = "<!DOCTYPE html><html>error</html>".toByteArray()
        assertFalse(OnlinePinyinDict.hasValidLibImeMagic(htmlBytes))

        // Wrong endianness (13 C6 0F 00) must be rejected
        val reversedBytes = byteArrayOf(0x13, 0xC6.toByte(), 0x0F, 0x00, 0x02, 0x00, 0x00, 0x00, 0x01)
        assertFalse(OnlinePinyinDict.hasValidLibImeMagic(reversedBytes))

        assertFalse(OnlinePinyinDict.hasValidLibImeMagic(byteArrayOf(0x00, 0x0F), 2))

        val validFile = tempFolder.newFile("valid.dict").apply { writeBytes(validBytes) }
        assertTrue(OnlinePinyinDict.isValidLibImeDictFile(validFile))

        val truncatedFile = tempFolder.newFile("truncated.dict").apply {
            writeBytes(validBytes.copyOf(8))
        }
        assertFalse(OnlinePinyinDict.isValidLibImeDictFile(truncatedFile))

        val htmlFile = tempFolder.newFile("error.dict").apply { writeBytes(htmlBytes) }
        assertFalse(OnlinePinyinDict.isValidLibImeDictFile(htmlFile))

        assertFalse(OnlinePinyinDict.isValidLibImeDictFile(File(tempFolder.root, "missing.dict")))
    }

    @Test
    fun candidateUrlsRespectMirrorToggleWithDirectFallback() {
        val direct = "https://github.com/outloudvi/mw2fcitx/releases/latest/download/moegirl.dict"
        assertEquals(listOf(direct), OnlinePinyinDict.candidateUrls(direct, useMirror = false))

        val mirrored = OnlinePinyinDict.candidateUrls(direct, useMirror = true)
        assertEquals(OnlinePinyinDict.MIRROR_PREFIXES.size + 1, mirrored.size)
        assertTrue(mirrored.first().startsWith("https://gh-proxy.com/https://github.com/"))
        assertEquals(direct, mirrored.last())
    }

    @Test
    fun parseLatestReleaseAssetUrlMatchesPrefixAndIgnoresMalformedInput() {
        val sampleJson = """
            {
              "tag_name": "0.3.2",
              "assets": [
                {
                  "name": "web-slang-20261201.dict",
                  "browser_download_url": "https://github.com/felixonmars/fcitx5-pinyin-zhwiki/releases/download/0.3.2/web-slang-20261201.dict"
                },
                {
                  "name": "zhwiki-20261201.dict.sha256",
                  "browser_download_url": "https://github.com/felixonmars/fcitx5-pinyin-zhwiki/releases/download/0.3.2/zhwiki-20261201.dict.sha256"
                },
                {
                  "name": "zhwiki-20261201.dict",
                  "browser_download_url": "https://github.com/felixonmars/fcitx5-pinyin-zhwiki/releases/download/0.3.2/zhwiki-20261201.dict"
                },
                {
                  "name": "insecure-20261201.dict",
                  "browser_download_url": "http://example.com/insecure-20261201.dict"
                }
              ]
            }
        """.trimIndent()

        assertEquals(
            "https://github.com/felixonmars/fcitx5-pinyin-zhwiki/releases/download/0.3.2/zhwiki-20261201.dict",
            OnlinePinyinDict.parseLatestReleaseAssetUrl(sampleJson, "zhwiki-")
        )
        assertEquals(
            "https://github.com/felixonmars/fcitx5-pinyin-zhwiki/releases/download/0.3.2/web-slang-20261201.dict",
            OnlinePinyinDict.parseLatestReleaseAssetUrl(sampleJson, "web-slang-")
        )
        assertNull(OnlinePinyinDict.parseLatestReleaseAssetUrl(sampleJson, "insecure-"))
        assertNull(OnlinePinyinDict.parseLatestReleaseAssetUrl(sampleJson, "moegirl-"))
        assertNull(OnlinePinyinDict.parseLatestReleaseAssetUrl("not json", "zhwiki-"))
        assertNull(OnlinePinyinDict.parseLatestReleaseAssetUrl(sampleJson, ""))
    }

    @Test
    fun formatFileSizeCoversBytesKbAndMb() {
        assertEquals("512 B", OnlinePinyinDict.formatFileSize(512))
        assertEquals("10 KB", OnlinePinyinDict.formatFileSize(10 * 1024))
        assertEquals("34.2 MB", OnlinePinyinDict.formatFileSize(35_865_725))
        assertEquals("", OnlinePinyinDict.formatFileSize(-1))
    }
}
