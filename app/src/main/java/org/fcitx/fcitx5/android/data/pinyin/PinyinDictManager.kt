/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2023 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.data.pinyin

import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.core.data.DataManager
import org.fcitx.fcitx5.android.data.pinyin.dict.BuiltinDictionary
import org.fcitx.fcitx5.android.data.pinyin.dict.LibIMEDictionary
import org.fcitx.fcitx5.android.data.pinyin.dict.PinyinDictionary
import org.fcitx.fcitx5.android.utils.appContext
import org.fcitx.fcitx5.android.utils.errorArg
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.io.InputStream

object PinyinDictManager {

    private val pinyinDicDir = File(
        appContext.getExternalFilesDir(null)!!, "data/pinyin/dictionaries"
    ).also { it.mkdirs() }

    private val builtinPinyinDictDir = File(
        DataManager.dataDir, "usr/share/fcitx5/pinyin/dictionaries"
    )

    private val nativeDir = File(appContext.applicationInfo.nativeLibraryDir)

    private val scel2org5 by lazy { File(nativeDir, scel2org5Name) }

    fun listDictionaries(): List<PinyinDictionary> {
        val builtin = mutableListOf<PinyinDictionary>()
        val builtinFileNames = mutableSetOf<String>()
        builtinPinyinDictDir.listFiles()?.forEach {
            if (it.extension == PinyinDictionary.Type.LibIME.ext) {
                builtinFileNames += it.name
                builtin.add(BuiltinDictionary(it, pinyinDicDir))
            }
        }
        builtin.sortBy { it.name }
        val user = mutableListOf<PinyinDictionary>()
        pinyinDicDir.listFiles()?.forEach {
            if (it.name.endsWith(".${LibIMEDictionary.DISABLE}")) {
                // a "<builtin>.dict.disable" in the user dir is the marker that
                // disables a bundled dict; the builtin row already represents it
                if (it.name.dropLast(LibIMEDictionary.DISABLE.length + 1) in builtinFileNames) {
                    return@forEach
                }
                // Clean up orphaned 0-byte disable markers left over from previously bundled
                // dicts (e.g. upgrading from versions that shipped built-in zhwiki dicts).
                if (it.isFile && it.length() == 0L) {
                    it.delete()
                    return@forEach
                }
            }
            PinyinDictionary.new(it)?.let { dict ->
                if (dict is LibIMEDictionary) {
                    user.add(dict)
                }
            }
        }
        user.sortBy { it.name }
        return builtin + user
    }

    fun findUserDictionary(dictName: String): LibIMEDictionary? {
        if (!OnlinePinyinDict.isValidDictName(dictName)) return null
        val enabledFile = File(pinyinDicDir, "$dictName.${PinyinDictionary.Type.LibIME.ext}")
        if (enabledFile.isFile) return LibIMEDictionary(enabledFile)
        val disabledFile = File(
            pinyinDicDir,
            "$dictName.${PinyinDictionary.Type.LibIME.ext}.${LibIMEDictionary.DISABLE}"
        )
        if (disabledFile.isFile) return LibIMEDictionary(disabledFile)
        return null
    }

    fun createTempDownloadFile(dictName: String): File {
        require(OnlinePinyinDict.isValidDictName(dictName)) { "Invalid dictionary name: $dictName" }
        pinyinDicDir.mkdirs()
        return File(pinyinDicDir, ".$dictName.${System.nanoTime()}.dict.tmp")
    }

    fun cleanupOrphanedTempFiles(activeTempNames: Set<String> = emptySet()) {
        pinyinDicDir.listFiles()?.forEach { file ->
            if (file.isFile && file.name.endsWith(".dict.tmp") && file.name !in activeTempNames) {
                file.delete()
            }
        }
    }

    fun installDownloadedDict(tmpFile: File, dictName: String): Result<LibIMEDictionary> =
        runCatching {
            require(OnlinePinyinDict.isValidDictName(dictName)) {
                "Invalid dictionary name: $dictName"
            }
            if (!OnlinePinyinDict.isValidLibImeDictFile(tmpFile)) {
                throw IOException("Invalid LibIME dictionary binary format")
            }
            pinyinDicDir.mkdirs()
            val dest = File(pinyinDicDir, "$dictName.${PinyinDictionary.Type.LibIME.ext}")
            val disabled = File(
                pinyinDicDir,
                "$dictName.${PinyinDictionary.Type.LibIME.ext}.${LibIMEDictionary.DISABLE}"
            )
            // On POSIX/Android, renameTo within the same directory atomically replaces dest
            // without exposing a window where neither old nor new dictionary exists.
            if (!tmpFile.renameTo(dest)) {
                if (dest.exists() && !dest.delete()) {
                    throw IOException("Failed to replace existing dictionary: ${dest.name}")
                }
                tmpFile.copyTo(dest, overwrite = true)
                tmpFile.delete()
            }
            disabled.delete()
            Timber.d("Installed downloaded dictionary $dest")
            LibIMEDictionary(dest)
        }.onFailure {
            tmpFile.delete()
        }

    fun importFromFile(file: File): Result<LibIMEDictionary> = runCatching {
        val raw =
            PinyinDictionary.new(file) ?: errorArg(R.string.exception_dict_filename, file.path)
        // convert to libime format in dictionaries dir
        // preserve original file name
        val new = raw.toLibIMEDictionary(
            File(
                pinyinDicDir,
                file.nameWithoutExtension + ".${PinyinDictionary.Type.LibIME.ext}"
            )
        )
        Timber.d("Converted $raw to $new")
        new
    }

    fun importFromInputStream(stream: InputStream, name: String): Result<LibIMEDictionary> {
        val tempFile = File(appContext.cacheDir, name)
        tempFile.outputStream().use {
            stream.copyTo(it)
        }
        val new = importFromFile(tempFile)
        tempFile.delete()
        return new
    }

    fun sougouDictConv(src: String, dest: String) {
        val process = Runtime.getRuntime()
            .exec(
                arrayOf(scel2org5.absolutePath, "-o", dest, src),
                arrayOf("LD_LIBRARY_PATH=${nativeDir.absolutePath}")
            )
        process.waitFor()
        if (process.exitValue() != 0) {
            throw IOException(process.errorStream.bufferedReader().readText())
        }
    }

    @JvmStatic
    external fun pinyinDictConv(src: String, dest: String, mode: Boolean)

    const val MODE_BIN_TO_TXT = true
    const val MODE_TXT_TO_BIN = false
    private const val scel2org5Name = "libscel2org5.so"

}