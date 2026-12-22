// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0

package org.avium.files.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.cpio.CpioArchiveInputStream
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream
import org.apache.commons.compress.compressors.lz4.FramedLZ4CompressorInputStream
import org.apache.commons.compress.compressors.lzma.LZMACompressorInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.coroutines.coroutineContext

enum class ArchiveFormat(val displayName: String) {
    ZIP("ZIP"),
    SEVEN_Z("7-Zip"),
    TAR("TAR"),
    TAR_GZ("TAR.GZ"),
    TAR_BZ2("TAR.BZ2"),
    TAR_XZ("TAR.XZ"),
    TAR_LZMA("TAR.LZMA"),
    TAR_LZ4("TAR.LZ4"),
    TAR_ZST("TAR.ZST"),
    GZIP("GZIP"),
    BZIP2("BZIP2"),
    XZ("XZ"),
    LZMA("LZMA"),
    LZ4("LZ4"),
    ZSTD("ZSTD"),
    CPIO("CPIO"),
    ISO("ISO 9660"),
    UDF("UDF"),
    RAR("RAR"),
    CAB("CAB"),
    PAYLOAD_BIN("Android OTA Payload"),
    WIM("Microsoft WIM / ESD"),
    UNKNOWN("Unknown"),
}

object ArchiveEngine {

    private const val IO_BUFFER_SIZE = 64 * 1024
    private const val ISO_SECTOR_SIZE = 2048
    private const val MAX_MANIFEST_BYTES = 128L * 1024L * 1024L
    private const val PROGRESS_THROTTLE_MS = 80L

    fun detectArchiveFormat(path: String): ArchiveFormat {
        val file = File(path)
        if (!file.exists() || !file.isFile) return ArchiveFormat.UNKNOWN
        val lowerName = file.name.lowercase(Locale.ROOT)
        val header = readHeaderBytes(file, 512)

        // 1. Magic-byte detection (works regardless of file extension!)
        if (matchesBytes(header, 0, byteArrayOf('C'.code.toByte(), 'r'.code.toByte(), 'A'.code.toByte(), 'U'.code.toByte()))) {
            return ArchiveFormat.PAYLOAD_BIN
        }
        if (matchesBytes(header, 0, byteArrayOf('M'.code.toByte(), 'S'.code.toByte(), 'W'.code.toByte(), 'I'.code.toByte(), 'M'.code.toByte(), 0, 0, 0))) {
            return ArchiveFormat.WIM
        }
        if (matchesBytes(header, 0, byteArrayOf(0x50, 0x4B, 0x03, 0x04)) ||
            matchesBytes(header, 0, byteArrayOf(0x50, 0x4B, 0x05, 0x06)) ||
            matchesBytes(header, 0, byteArrayOf(0x50, 0x4B, 0x07, 0x08))
        ) {
            return ArchiveFormat.ZIP
        }
        if (matchesBytes(header, 0, byteArrayOf(0x37, 0x7A, 0xBC.toByte(), 0xAF.toByte(), 0x27, 0x1C))) {
            return ArchiveFormat.SEVEN_Z
        }
        if (matchesBytes(header, 0, byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x01, 0x00)) ||
            matchesBytes(header, 0, byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x00))
        ) {
            return ArchiveFormat.RAR
        }
        if (matchesBytes(header, 0, byteArrayOf(0x4D, 0x53, 0x43, 0x46))) {
            return ArchiveFormat.CAB
        }
        if (hasUdfSignature(file)) {
            return ArchiveFormat.UDF
        }
        if (hasIso9660Signature(file)) {
            return ArchiveFormat.ISO
        }
        if (matchesBytes(header, 0, byteArrayOf(0x1F, 0x8B.toByte()))) {
            val isTar = lowerName.endsWith(".tar.gz") || lowerName.endsWith(".tgz") ||
                peekDecompressedIsTar { GzipCompressorInputStream(BufferedInputStream(FileInputStream(file)), true) }
            return if (isTar) ArchiveFormat.TAR_GZ else ArchiveFormat.GZIP
        }
        if (matchesBytes(header, 0, byteArrayOf(0x42, 0x5A, 0x68))) {
            val isTar = lowerName.endsWith(".tar.bz2") || lowerName.endsWith(".tbz2") ||
                peekDecompressedIsTar { BZip2CompressorInputStream(BufferedInputStream(FileInputStream(file)), true) }
            return if (isTar) ArchiveFormat.TAR_BZ2 else ArchiveFormat.BZIP2
        }
        if (matchesBytes(header, 0, byteArrayOf(0xFD.toByte(), 0x37, 0x7A, 0x58, 0x5A, 0x00))) {
            val isTar = lowerName.endsWith(".tar.xz") || lowerName.endsWith(".txz") ||
                peekDecompressedIsTar { XZCompressorInputStream(BufferedInputStream(FileInputStream(file)), true) }
            return if (isTar) ArchiveFormat.TAR_XZ else ArchiveFormat.XZ
        }
        if (matchesBytes(header, 0, byteArrayOf(0x04, 0x22, 0x4D, 0x18))) {
            val isTar = lowerName.endsWith(".tar.lz4") ||
                peekDecompressedIsTar { FramedLZ4CompressorInputStream(BufferedInputStream(FileInputStream(file)), true) }
            return if (isTar) ArchiveFormat.TAR_LZ4 else ArchiveFormat.LZ4
        }
        if (matchesBytes(header, 0, byteArrayOf(0x28, 0xB5.toByte(), 0x2F, 0xFD.toByte()))) {
            val isTar = lowerName.endsWith(".tar.zst") || lowerName.endsWith(".tzst") ||
                peekZstdIsTar(file)
            return if (isTar) ArchiveFormat.TAR_ZST else ArchiveFormat.ZSTD
        }
        if (isCpioHeader(header)) {
            return ArchiveFormat.CPIO
        }
        if (isTarHeader(header)) {
            return ArchiveFormat.TAR
        }

        // 2. Extension fallback (e.g., raw LZMA has no fixed magic)
        return when {
            lowerName.endsWith(".tar.lzma") || lowerName.endsWith(".tlz") -> ArchiveFormat.TAR_LZMA
            lowerName.endsWith(".lzma") -> ArchiveFormat.LZMA
            lowerName.endsWith(".tar.gz") || lowerName.endsWith(".tgz") -> ArchiveFormat.TAR_GZ
            lowerName.endsWith(".tar.bz2") || lowerName.endsWith(".tbz2") -> ArchiveFormat.TAR_BZ2
            lowerName.endsWith(".tar.xz") || lowerName.endsWith(".txz") -> ArchiveFormat.TAR_XZ
            lowerName.endsWith(".tar.lz4") -> ArchiveFormat.TAR_LZ4
            lowerName.endsWith(".tar.zst") || lowerName.endsWith(".tzst") -> ArchiveFormat.TAR_ZST
            lowerName.endsWith(".tar") -> ArchiveFormat.TAR
            lowerName.endsWith(".gz") -> ArchiveFormat.GZIP
            lowerName.endsWith(".bz2") -> ArchiveFormat.BZIP2
            lowerName.endsWith(".xz") -> ArchiveFormat.XZ
            lowerName.endsWith(".lz4") -> ArchiveFormat.LZ4
            lowerName.endsWith(".zst") -> ArchiveFormat.ZSTD
            lowerName.endsWith(".7z") -> ArchiveFormat.SEVEN_Z
            lowerName.endsWith(".rar") || lowerName.endsWith(".cbr") -> ArchiveFormat.RAR
            lowerName.endsWith(".cab") -> ArchiveFormat.CAB
            lowerName.endsWith(".cpio") -> ArchiveFormat.CPIO
            lowerName.endsWith(".udf") -> ArchiveFormat.UDF
            lowerName.endsWith(".iso") -> ArchiveFormat.ISO
            lowerName.endsWith(".wim") || lowerName.endsWith(".esd") || lowerName.endsWith(".swm") -> ArchiveFormat.WIM
            lowerName == "payload.bin" -> ArchiveFormat.PAYLOAD_BIN
            lowerName.endsWith(".zip") || lowerName.endsWith(".apk") ||
                lowerName.endsWith(".jar") || lowerName.endsWith(".apex") ||
                lowerName.endsWith(".cbz") -> ArchiveFormat.ZIP
            header.size >= 13 && header[0] == 0x5D.toByte() && header[1] == 0x00.toByte() -> {
                val isTar = peekDecompressedIsTar {
                    LZMACompressorInputStream(BufferedInputStream(FileInputStream(file)))
                }
                if (isTar) ArchiveFormat.TAR_LZMA else ArchiveFormat.LZMA
            }
            else -> ArchiveFormat.UNKNOWN
        }
    }

    suspend fun listArchiveEntries(
        archivePath: String,
    ): Result<Pair<String, List<ZipEntryItem>>> = withContext(Dispatchers.IO) {
        runCatching {
            val file = File(archivePath)
            if (!file.exists() || !file.isFile) {
                throw IllegalArgumentException("Archive not found: $archivePath")
            }
            val format = detectArchiveFormat(archivePath)
            if (format == ArchiveFormat.UNKNOWN) {
                if (NativeArchiveBridge.available) {
                    val nativeResult = inspectWithNative7z(file)
                    if (nativeResult != null) {
                        return@runCatching nativeResult
                    }
                }
                throw IllegalArgumentException("Unsupported or unrecognized archive format")
            }
            when (format) {
                ArchiveFormat.ZIP -> format.displayName to listZipInternal(file)
                ArchiveFormat.SEVEN_Z -> {
                    val fallback = runCatching { listSevenZInternal(file) }
                    if (fallback.isSuccess) {
                        format.displayName to fallback.getOrThrow()
                    } else if (NativeArchiveBridge.available) {
                        inspectWithNative7z(file) ?: throw fallback.exceptionOrNull()!!
                    } else {
                        throw fallback.exceptionOrNull()!!
                    }
                }
                ArchiveFormat.TAR,
                ArchiveFormat.TAR_GZ,
                ArchiveFormat.TAR_BZ2,
                ArchiveFormat.TAR_XZ,
                ArchiveFormat.TAR_LZMA,
                ArchiveFormat.TAR_LZ4,
                ArchiveFormat.TAR_ZST -> format.displayName to listTarInternal(file, format)
                ArchiveFormat.GZIP,
                ArchiveFormat.BZIP2,
                ArchiveFormat.XZ,
                ArchiveFormat.LZMA,
                ArchiveFormat.LZ4,
                ArchiveFormat.ZSTD -> format.displayName to listSingleStreamInternal(file, format)
                ArchiveFormat.CPIO -> format.displayName to listCpioInternal(file)
                ArchiveFormat.ISO -> {
                    val isoAttempt = runCatching { listIsoInternal(file) }
                    if (isoAttempt.isSuccess && isoAttempt.getOrThrow().isNotEmpty()) {
                        format.displayName to isoAttempt.getOrThrow()
                    } else if (NativeArchiveBridge.available) {
                        inspectWithNative7z(file)
                            ?: isoAttempt.getOrNull()?.let { format.displayName to it }
                            ?: throw isoAttempt.exceptionOrNull()!!
                    } else {
                        format.displayName to isoAttempt.getOrThrow()
                    }
                }
                ArchiveFormat.UDF,
                ArchiveFormat.RAR,
                ArchiveFormat.CAB -> {
                    if (!NativeArchiveBridge.available) {
                        throw UnsupportedOperationException("Native archive library unavailable for ${format.displayName}")
                    }
                    inspectWithNative7z(file)
                        ?: throw IllegalArgumentException("Failed to open ${format.displayName} archive")
                }
                ArchiveFormat.PAYLOAD_BIN -> format.displayName to listPayloadBinInternal(file)
                ArchiveFormat.WIM -> {
                    if (NativeArchiveBridge.available) {
                        inspectWithNative7z(file) ?: (format.displayName to listWimInternal(file))
                    } else {
                        format.displayName to listWimInternal(file)
                    }
                }
                ArchiveFormat.UNKNOWN -> throw IllegalArgumentException("Unsupported archive format")
            }
        }
    }

    suspend fun extractArchive(
        archivePath: String,
        destDir: String,
        singleEntryName: String? = null,
        onProgress: (Int, Int, String) -> Unit = { _, _, _ -> },
    ): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            val file = File(archivePath)
            if (!file.exists() || !file.isFile) {
                throw IllegalArgumentException("Archive not found: $archivePath")
            }
            val dest = File(destDir)
            if (!dest.exists() && !dest.mkdirs()) {
                throw IllegalStateException("Cannot create destination folder: $destDir")
            }
            val throttledProgress = throttleProgress(onProgress)
            val format = detectArchiveFormat(archivePath)
            if (format == ArchiveFormat.UNKNOWN) {
                if (NativeArchiveBridge.available) {
                    return@runCatching extractWithNative7z(file, dest, singleEntryName, throttledProgress)
                }
                throw IllegalArgumentException("Unsupported or unrecognized archive format")
            }
            when (format) {
                ArchiveFormat.ZIP -> extractZipInternal(file, dest, singleEntryName, throttledProgress)
                ArchiveFormat.SEVEN_Z -> {
                    val attempt = runCatching { extractSevenZInternal(file, dest, singleEntryName, throttledProgress) }
                    if (attempt.isSuccess) {
                        attempt.getOrThrow()
                    } else if (NativeArchiveBridge.available) {
                        extractWithNative7z(file, dest, singleEntryName, throttledProgress)
                    } else {
                        throw attempt.exceptionOrNull()!!
                    }
                }
                ArchiveFormat.TAR,
                ArchiveFormat.TAR_GZ,
                ArchiveFormat.TAR_BZ2,
                ArchiveFormat.TAR_XZ,
                ArchiveFormat.TAR_LZMA,
                ArchiveFormat.TAR_LZ4,
                ArchiveFormat.TAR_ZST -> extractTarInternal(file, format, dest, singleEntryName, throttledProgress)
                ArchiveFormat.GZIP,
                ArchiveFormat.BZIP2,
                ArchiveFormat.XZ,
                ArchiveFormat.LZMA,
                ArchiveFormat.LZ4,
                ArchiveFormat.ZSTD -> extractSingleStreamInternal(file, format, dest, throttledProgress)
                ArchiveFormat.CPIO -> extractCpioInternal(file, dest, singleEntryName, throttledProgress)
                ArchiveFormat.ISO -> {
                    val attempt = runCatching { extractIsoInternal(file, dest, singleEntryName, throttledProgress) }
                    if (attempt.isSuccess && attempt.getOrThrow() > 0) {
                        attempt.getOrThrow()
                    } else if (NativeArchiveBridge.available) {
                        extractWithNative7z(file, dest, singleEntryName, throttledProgress)
                    } else {
                        attempt.getOrThrow()
                    }
                }
                ArchiveFormat.UDF,
                ArchiveFormat.RAR,
                ArchiveFormat.CAB -> {
                    if (!NativeArchiveBridge.available) {
                        throw UnsupportedOperationException("Native archive library unavailable for ${format.displayName}")
                    }
                    extractWithNative7z(file, dest, singleEntryName, throttledProgress)
                }
                ArchiveFormat.PAYLOAD_BIN -> extractPayloadBinInternal(file, dest, singleEntryName, throttledProgress)
                ArchiveFormat.WIM -> {
                    if (NativeArchiveBridge.available) {
                        extractWithNative7z(file, dest, singleEntryName, throttledProgress)
                    } else {
                        extractWimInternal(file, dest, singleEntryName, throttledProgress)
                    }
                }
                ArchiveFormat.UNKNOWN -> throw IllegalArgumentException("Unsupported archive format")
            }
        }
    }

    suspend fun listZipEntries(zipPath: String): Result<List<ZipEntryItem>> {
        return listArchiveEntries(zipPath).map { it.second }
    }

    suspend fun extractZip(
        zipPath: String,
        destDirPath: String,
        onProgress: (OperationProgress) -> Unit = {},
    ): Result<Int> {
        return extractArchive(
            archivePath = zipPath,
            destDir = destDirPath,
            singleEntryName = null,
            onProgress = { current, total, name ->
                onProgress(
                    OperationProgress(
                        label = "extract",
                        current = current,
                        total = total,
                        currentFileName = name,
                    ),
                )
            },
        )
    }

    suspend fun compressToZip(
        sourcePaths: List<String>,
        outputZipPath: String,
        onProgress: (OperationProgress) -> Unit = {},
    ): Result<File> = withContext(Dispatchers.IO) {
        val outputFile = File(outputZipPath)
        runCatching {
            val outputCanonical = outputFile.canonicalPath
            val workItems = ArrayList<Pair<File, String>>()

            for (srcPath in sourcePaths) {
                coroutineContext.ensureActive()
                val src = File(srcPath)
                if (!src.exists()) continue
                collectArchiveItems(src, src.name, outputCanonical, workItems)
            }

            outputFile.parentFile?.mkdirs()
            val total = workItems.size.coerceAtLeast(1)
            val buffer = ByteArray(IO_BUFFER_SIZE)
            val throttledProgress = throttleOperationProgress(onProgress)

            ZipOutputStream(BufferedOutputStream(FileOutputStream(outputFile))).use { zos ->
                for ((index, pair) in workItems.withIndex()) {
                    coroutineContext.ensureActive()
                    val (file, entryName) = pair
                    throttledProgress(
                        OperationProgress(
                            label = "compress",
                            current = index,
                            total = total,
                            currentFileName = file.name,
                        ),
                    )
                    if (file.isDirectory) {
                        val dirName = if (entryName.endsWith("/")) entryName else "$entryName/"
                        val entry = ZipEntry(dirName).apply { time = file.lastModified() }
                        zos.putNextEntry(entry)
                        zos.closeEntry()
                    } else {
                        val entry = ZipEntry(entryName).apply { time = file.lastModified() }
                        zos.putNextEntry(entry)
                        BufferedInputStream(FileInputStream(file)).use { bis ->
                            copyStream(bis, zos, buffer)
                        }
                        zos.closeEntry()
                    }
                }
            }
            onProgress(OperationProgress(label = "compress", current = total, total = total))
            outputFile
        }.onFailure {
            runCatching { outputFile.delete() }
        }
    }

    suspend fun compressToTarGz(
        sourcePaths: List<String>,
        destPath: String,
        onProgress: (Int, Int, String) -> Unit = { _, _, _ -> },
    ): Result<File> = withContext(Dispatchers.IO) {
        val outputFile = File(destPath)
        runCatching {
            val outputCanonical = outputFile.canonicalPath
            val workItems = ArrayList<Pair<File, String>>()

            for (srcPath in sourcePaths) {
                coroutineContext.ensureActive()
                val src = File(srcPath)
                if (!src.exists()) continue
                collectArchiveItems(src, src.name, outputCanonical, workItems)
            }

            outputFile.parentFile?.mkdirs()
            val total = workItems.size.coerceAtLeast(1)
            val buffer = ByteArray(IO_BUFFER_SIZE)
            val throttledProgress = throttleProgress(onProgress)

            FileOutputStream(outputFile).use { fos ->
                BufferedOutputStream(fos).use { bos ->
                    GzipCompressorOutputStream(bos).use { gzos ->
                        TarArchiveOutputStream(gzos).use { taos ->
                            taos.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
                            taos.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX)

                            for ((index, pair) in workItems.withIndex()) {
                                coroutineContext.ensureActive()
                                val (file, entryName) = pair
                                throttledProgress(index, total, file.name)
                                val tarName = if (file.isDirectory && !entryName.endsWith("/")) {
                                    "$entryName/"
                                } else {
                                    entryName
                                }
                                val entry = TarArchiveEntry(file, tarName)
                                taos.putArchiveEntry(entry)
                                if (!file.isDirectory) {
                                    BufferedInputStream(FileInputStream(file)).use { bis ->
                                        copyStream(bis, taos, buffer)
                                    }
                                }
                                taos.closeArchiveEntry()
                            }
                            taos.finish()
                        }
                    }
                }
            }

            onProgress(total, total, outputFile.name)
            outputFile
        }.onFailure {
            runCatching { outputFile.delete() }
        }
    }

    // =========================================================================
    // ZIP / APK / JAR / APEX
    // =========================================================================

    private suspend fun listZipInternal(file: File): List<ZipEntryItem> {
        val entries = ArrayList<ZipEntryItem>()
        ZipFile(file).use { zip ->
            val enumEntries = zip.entries()
            while (enumEntries.hasMoreElements()) {
                coroutineContext.ensureActive()
                val entry = enumEntries.nextElement()
                entries.add(
                    ZipEntryItem(
                        name = entry.name,
                        isDirectory = entry.isDirectory,
                        sizeBytes = entry.size.coerceAtLeast(0L),
                        compressedSizeBytes = entry.compressedSize.coerceAtLeast(0L),
                        lastModifiedMillis = entry.time.coerceAtLeast(0L),
                    ),
                )
            }
        }
        return sortEntries(entries)
    }

    private suspend fun extractZipInternal(
        file: File,
        destDir: File,
        singleEntryName: String?,
        onProgress: (Int, Int, String) -> Unit,
    ): Int {
        val buffer = ByteArray(IO_BUFFER_SIZE)
        val destCanonical = destDir.canonicalPath
        var extracted = 0
        ZipFile(file).use { zip ->
            val targetEntries = ArrayList<ZipEntry>()
            val enumEntries = zip.entries()
            while (enumEntries.hasMoreElements()) {
                val entry = enumEntries.nextElement()
                if (matchesSingleTarget(entry.name, singleEntryName)) {
                    targetEntries.add(entry)
                }
            }
            val total = targetEntries.size.coerceAtLeast(1)
            for ((index, entry) in targetEntries.withIndex()) {
                coroutineContext.ensureActive()
                val outFile = guardDestFile(destDir, entry.name, destCanonical)
                onProgress(index, total, entry.name.substringAfterLast('/'))
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    zip.getInputStream(entry).use { input ->
                        BufferedOutputStream(FileOutputStream(outFile)).use { output ->
                            copyStream(input, output, buffer)
                            output.flush()
                        }
                    }
                    if (entry.time > 0L) outFile.setLastModified(entry.time)
                }
                extracted++
            }
            onProgress(total, total, "")
        }
        return extracted
    }

    // =========================================================================
    // 7-Zip (.7z)
    // =========================================================================

    private suspend fun listSevenZInternal(file: File): List<ZipEntryItem> {
        val entries = ArrayList<ZipEntryItem>()
        SevenZFile(file).use { sz ->
            for (entry in sz.entries) {
                coroutineContext.ensureActive()
                val name = entry.name ?: continue
                val mtime = if (entry.hasLastModifiedDate) entry.lastModifiedDate.time else 0L
                entries.add(
                    ZipEntryItem(
                        name = name,
                        isDirectory = entry.isDirectory,
                        sizeBytes = entry.size.coerceAtLeast(0L),
                        compressedSizeBytes = 0L,
                        lastModifiedMillis = mtime,
                    ),
                )
            }
        }
        return sortEntries(entries)
    }

    private suspend fun extractSevenZInternal(
        file: File,
        destDir: File,
        singleEntryName: String?,
        onProgress: (Int, Int, String) -> Unit,
    ): Int {
        val buffer = ByteArray(IO_BUFFER_SIZE)
        val destCanonical = destDir.canonicalPath
        var extracted = 0
        SevenZFile(file).use { sz ->
            val total = sz.entries.count { entry ->
                val name = entry.name
                name != null && matchesSingleTarget(name, singleEntryName)
            }.coerceAtLeast(1)

            var index = 0
            while (true) {
                coroutineContext.ensureActive()
                val entry = sz.nextEntry ?: break
                val name = entry.name ?: continue
                if (!matchesSingleTarget(name, singleEntryName)) continue
                val outFile = guardDestFile(destDir, name, destCanonical)
                onProgress(index, total, name.substringAfterLast('/'))
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    BufferedOutputStream(FileOutputStream(outFile)).use { out ->
                        var remaining = entry.size
                        while (remaining > 0L) {
                            coroutineContext.ensureActive()
                            val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                            val read = sz.read(buffer, 0, toRead)
                            if (read <= 0) break
                            out.write(buffer, 0, read)
                            remaining -= read
                        }
                        out.flush()
                    }
                    if (entry.hasLastModifiedDate) {
                        outFile.setLastModified(entry.lastModifiedDate.time)
                    }
                }
                extracted++
                index++
            }
            onProgress(total, total, "")
        }
        return extracted
    }

    // =========================================================================
    // TAR & Compressed TAR (.tar, .tar.gz, .tar.bz2, .tar.xz, .tar.lzma, .tar.lz4, .tar.zst)
    // =========================================================================

    private suspend fun listTarInternal(file: File, format: ArchiveFormat): List<ZipEntryItem> {
        val entries = ArrayList<ZipEntryItem>()
        openDecompressedStream(file, format) { stream ->
            TarArchiveInputStream(stream).use { tis ->
                while (true) {
                    coroutineContext.ensureActive()
                    val entry = tis.nextTarEntry ?: break
                    entries.add(
                        ZipEntryItem(
                            name = entry.name,
                            isDirectory = entry.isDirectory,
                            sizeBytes = entry.size.coerceAtLeast(0L),
                            compressedSizeBytes = 0L,
                            lastModifiedMillis = entry.lastModifiedDate?.time ?: 0L,
                        ),
                    )
                }
            }
        }
        return sortEntries(entries)
    }

    private suspend fun extractTarInternal(
        file: File,
        format: ArchiveFormat,
        destDir: File,
        singleEntryName: String?,
        onProgress: (Int, Int, String) -> Unit,
    ): Int {
        val buffer = ByteArray(IO_BUFFER_SIZE)
        val destCanonical = destDir.canonicalPath
        var extracted = 0
        openDecompressedStream(file, format) { stream ->
            TarArchiveInputStream(stream).use { tis ->
                while (true) {
                    coroutineContext.ensureActive()
                    val entry = tis.nextTarEntry ?: break
                    if (!matchesSingleTarget(entry.name, singleEntryName)) continue
                    val outFile = guardDestFile(destDir, entry.name, destCanonical)
                    onProgress(extracted, 0, entry.name.substringAfterLast('/'))
                    if (entry.isDirectory) {
                        outFile.mkdirs()
                    } else if (entry.isFile) {
                        outFile.parentFile?.mkdirs()
                        BufferedOutputStream(FileOutputStream(outFile)).use { out ->
                            copyStream(tis, out, buffer)
                            out.flush()
                        }
                        val mtime = entry.lastModifiedDate?.time ?: 0L
                        if (mtime > 0L) outFile.setLastModified(mtime)
                    }
                    extracted++
                }
            }
        }
        onProgress(extracted, extracted.coerceAtLeast(1), "")
        return extracted
    }

    // =========================================================================
    // Single-stream compressed (.gz, .bz2, .xz, .lzma, .lz4, .zst)
    // =========================================================================

    private fun singleStreamInnerName(file: File, format: ArchiveFormat): String {
        val name = file.name
        val suffix = when (format) {
            ArchiveFormat.GZIP -> ".gz"
            ArchiveFormat.BZIP2 -> ".bz2"
            ArchiveFormat.XZ -> ".xz"
            ArchiveFormat.LZMA -> ".lzma"
            ArchiveFormat.LZ4 -> ".lz4"
            ArchiveFormat.ZSTD -> ".zst"
            else -> ""
        }
        val stripped = if (suffix.isNotEmpty() && name.lowercase(Locale.ROOT).endsWith(suffix)) {
            name.dropLast(suffix.length)
        } else {
            "$name.out"
        }
        return stripped.ifBlank { "decompressed.bin" }
    }

    private fun listSingleStreamInternal(file: File, format: ArchiveFormat): List<ZipEntryItem> {
        val innerName = singleStreamInnerName(file, format)
        return listOf(
            ZipEntryItem(
                name = innerName,
                isDirectory = false,
                sizeBytes = 0L,
                compressedSizeBytes = file.length(),
                lastModifiedMillis = file.lastModified(),
            ),
        )
    }

    private suspend fun extractSingleStreamInternal(
        file: File,
        format: ArchiveFormat,
        destDir: File,
        onProgress: (Int, Int, String) -> Unit,
    ): Int {
        val innerName = singleStreamInnerName(file, format)
        val outFile = guardDestFile(destDir, innerName)
        onProgress(0, 1, innerName)
        if (format == ArchiveFormat.ZSTD && NativeArchiveBridge.available) {
            outFile.parentFile?.mkdirs()
            val ok = NativeArchiveBridge.nativeZstdDecompressFile(file.absolutePath, outFile.absolutePath)
            if (!ok) {
                runCatching { outFile.delete() }
                throw IllegalStateException("Failed to decompress ZSTD file: ${file.name}")
            }
            onProgress(1, 1, innerName)
            return 1
        }
        val buffer = ByteArray(IO_BUFFER_SIZE)
        openDecompressedStream(file, format) { input ->
            outFile.parentFile?.mkdirs()
            BufferedOutputStream(FileOutputStream(outFile)).use { out ->
                copyStream(input, out, buffer)
                out.flush()
            }
        }
        onProgress(1, 1, innerName)
        return 1
    }

    // =========================================================================
    // CPIO (.cpio)
    // =========================================================================

    private suspend fun listCpioInternal(file: File): List<ZipEntryItem> {
        val entries = ArrayList<ZipEntryItem>()
        BufferedInputStream(FileInputStream(file)).use { bis ->
            CpioArchiveInputStream(bis).use { cis ->
                while (true) {
                    coroutineContext.ensureActive()
                    val entry = cis.nextCPIOEntry ?: break
                    entries.add(
                        ZipEntryItem(
                            name = entry.name,
                            isDirectory = entry.isDirectory,
                            sizeBytes = entry.size.coerceAtLeast(0L),
                            compressedSizeBytes = 0L,
                            lastModifiedMillis = entry.lastModifiedDate?.time ?: 0L,
                        ),
                    )
                }
            }
        }
        return sortEntries(entries)
    }

    private suspend fun extractCpioInternal(
        file: File,
        destDir: File,
        singleEntryName: String?,
        onProgress: (Int, Int, String) -> Unit,
    ): Int {
        val buffer = ByteArray(IO_BUFFER_SIZE)
        val destCanonical = destDir.canonicalPath
        var extracted = 0
        BufferedInputStream(FileInputStream(file)).use { bis ->
            CpioArchiveInputStream(bis).use { cis ->
                while (true) {
                    coroutineContext.ensureActive()
                    val entry = cis.nextCPIOEntry ?: break
                    if (!matchesSingleTarget(entry.name, singleEntryName)) continue
                    val outFile = guardDestFile(destDir, entry.name, destCanonical)
                    onProgress(extracted, 0, entry.name.substringAfterLast('/'))
                    if (entry.isDirectory) {
                        outFile.mkdirs()
                    } else if (entry.isRegularFile) {
                        outFile.parentFile?.mkdirs()
                        BufferedOutputStream(FileOutputStream(outFile)).use { out ->
                            copyStream(cis, out, buffer)
                            out.flush()
                        }
                        val mtime = entry.lastModifiedDate?.time ?: 0L
                        if (mtime > 0L) outFile.setLastModified(mtime)
                    }
                    extracted++
                }
            }
        }
        onProgress(extracted, extracted.coerceAtLeast(1), "")
        return extracted
    }

    // =========================================================================
    // ISO 9660 + Joliet (.iso) — pure Kotlin parser
    // =========================================================================

    private data class IsoEntry(
        val path: String,
        val isDirectory: Boolean,
        val extentLba: Long,
        val dataLength: Long,
        val lastModifiedMillis: Long,
    )

    private suspend fun parseIsoTree(raf: RandomAccessFile): List<IsoEntry> {
        val sector = ByteArray(ISO_SECTOR_SIZE)
        var pvdRoot: ByteArray? = null
        var jolietRoot: ByteArray? = null

        for (vdIdx in 0 until 32) {
            coroutineContext.ensureActive()
            val offset = (16L + vdIdx) * ISO_SECTOR_SIZE
            if (offset + ISO_SECTOR_SIZE > raf.length()) break
            raf.seek(offset)
            raf.readFully(sector)
            if (sector[1] != 'C'.code.toByte() ||
                sector[2] != 'D'.code.toByte() ||
                sector[3] != '0'.code.toByte() ||
                sector[4] != '0'.code.toByte() ||
                sector[5] != '1'.code.toByte()
            ) {
                break
            }
            val type = sector[0].toInt() and 0xFF
            if (type == 0xFF) break
            if (type == 0x01 && pvdRoot == null) {
                pvdRoot = sector.copyOfRange(156, 190)
            } else if (type == 0x02 && jolietRoot == null && hasJolietEscape(sector)) {
                jolietRoot = sector.copyOfRange(156, 190)
            }
        }

        val useJoliet = jolietRoot != null
        val rootRecord = jolietRoot ?: pvdRoot
            ?: throw IllegalArgumentException("No valid ISO 9660 volume descriptor found")

        val rootLba = readUInt32LE(rootRecord, 2)
        val rootLen = readUInt32LE(rootRecord, 10)

        val results = ArrayList<IsoEntry>()
        val visitedExtents = HashSet<Long>()
        val queue = ArrayDeque<Triple<String, Long, Long>>()
        if (visitedExtents.add(rootLba)) {
            queue.add(Triple("", rootLba, rootLen))
        }

        while (queue.isNotEmpty()) {
            coroutineContext.ensureActive()
            val (prefix, lba, len) = queue.removeFirst()
            if (len <= 0L || len > 32L * 1024L * 1024L) continue
            val byteOffset = lba * ISO_SECTOR_SIZE
            if (byteOffset + len > raf.length()) continue

            val dirBytes = ByteArray(len.toInt())
            raf.seek(byteOffset)
            raf.readFully(dirBytes)

            var pos = 0
            while (pos < dirBytes.size) {
                coroutineContext.ensureActive()
                val recLen = dirBytes[pos].toInt() and 0xFF
                if (recLen == 0) {
                    val nextSector = ((pos / ISO_SECTOR_SIZE) + 1) * ISO_SECTOR_SIZE
                    if (nextSector >= dirBytes.size) break
                    pos = nextSector
                    continue
                }
                if (pos + 33 > dirBytes.size || pos + recLen > dirBytes.size) break

                val childLba = readUInt32LE(dirBytes, pos + 2)
                val childSize = readUInt32LE(dirBytes, pos + 10)
                val mtime = parseIsoRecordingDate(dirBytes, pos + 18)
                val flags = dirBytes[pos + 25].toInt() and 0xFF
                val isDir = (flags and 0x02) != 0
                val nameLen = dirBytes[pos + 32].toInt() and 0xFF

                if (nameLen > 0 && pos + 33 + nameLen <= pos + recLen) {
                    val isDotOrDotDot = nameLen == 1 &&
                        (dirBytes[pos + 33] == 0x00.toByte() || dirBytes[pos + 33] == 0x01.toByte())
                    if (!isDotOrDotDot) {
                        val rawName = if (useJoliet) {
                            String(dirBytes, pos + 33, nameLen, Charsets.UTF_16BE)
                        } else {
                            String(dirBytes, pos + 33, nameLen, Charsets.ISO_8859_1)
                        }
                        var cleanName = rawName.substringBefore(';')
                        if (!isDir && !useJoliet && cleanName.endsWith(".")) {
                            cleanName = cleanName.dropLast(1)
                        }
                        if (cleanName.isNotEmpty() && cleanName != "." && cleanName != "..") {
                            val fullPath = if (prefix.isEmpty()) cleanName else "$prefix/$cleanName"
                            val entryPath = if (isDir) "$fullPath/" else fullPath
                            results.add(
                                IsoEntry(
                                    path = entryPath,
                                    isDirectory = isDir,
                                    extentLba = childLba,
                                    dataLength = childSize,
                                    lastModifiedMillis = mtime,
                                ),
                            )
                            if (isDir && visitedExtents.add(childLba)) {
                                queue.addLast(Triple(fullPath, childLba, childSize))
                            }
                        }
                    }
                }
                pos += recLen
            }
        }

        return results
    }

    private fun hasJolietEscape(sector: ByteArray): Boolean {
        // Escape sequences at bytes 88..119: %/@ (UCS-2 L1), %/C (L2), %/E (L3)
        for (i in 88..117) {
            if (sector[i] == 0x25.toByte() && sector[i + 1] == 0x2F.toByte()) {
                val third = sector[i + 2]
                if (third == 0x40.toByte() || third == 0x43.toByte() || third == 0x45.toByte()) {
                    return true
                }
            }
        }
        return false
    }

    private fun parseIsoRecordingDate(buf: ByteArray, offset: Int): Long {
        val year = 1900 + (buf[offset].toInt() and 0xFF)
        val month = (buf[offset + 1].toInt() and 0xFF).coerceIn(1, 12)
        val day = (buf[offset + 2].toInt() and 0xFF).coerceIn(1, 31)
        val hour = (buf[offset + 3].toInt() and 0xFF).coerceIn(0, 23)
        val minute = (buf[offset + 4].toInt() and 0xFF).coerceIn(0, 59)
        val second = (buf[offset + 5].toInt() and 0xFF).coerceIn(0, 59)
        return utcEpochMillis(year, month, day, hour, minute, second)
    }

    private fun utcEpochMillis(
        year: Int,
        month: Int,
        day: Int,
        hour: Int,
        minute: Int,
        second: Int,
    ): Long {
        val y = if (month <= 2) year - 1 else year
        val era = if (y >= 0) y / 400 else (y - 399) / 400
        val yoe = y - era * 400
        val mAdj = if (month > 2) month - 3 else month + 9
        val doy = (153 * mAdj + 2) / 5 + day - 1
        val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        val daysSinceEpoch = era.toLong() * 146097L + doe.toLong() - 719468L
        val totalSeconds = daysSinceEpoch * 86400L + hour * 3600L + minute * 60L + second
        return totalSeconds * 1000L
    }

    private suspend fun listIsoInternal(file: File): List<ZipEntryItem> {
        RandomAccessFile(file, "r").use { raf ->
            val isoEntries = parseIsoTree(raf)
            return sortEntries(
                isoEntries.map { e ->
                    ZipEntryItem(
                        name = e.path,
                        isDirectory = e.isDirectory,
                        sizeBytes = if (e.isDirectory) 0L else e.dataLength,
                        compressedSizeBytes = if (e.isDirectory) 0L else e.dataLength,
                        lastModifiedMillis = e.lastModifiedMillis,
                    )
                },
            )
        }
    }

    private suspend fun extractIsoInternal(
        file: File,
        destDir: File,
        singleEntryName: String?,
        onProgress: (Int, Int, String) -> Unit,
    ): Int {
        val buffer = ByteArray(IO_BUFFER_SIZE)
        val destCanonical = destDir.canonicalPath
        var extracted = 0
        RandomAccessFile(file, "r").use { raf ->
            val targets = parseIsoTree(raf).filter { matchesSingleTarget(it.path, singleEntryName) }
            val total = targets.size.coerceAtLeast(1)
            for ((index, entry) in targets.withIndex()) {
                coroutineContext.ensureActive()
                val outFile = guardDestFile(destDir, entry.path, destCanonical)
                onProgress(index, total, entry.path.trimEnd('/').substringAfterLast('/'))
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    raf.seek(entry.extentLba * ISO_SECTOR_SIZE)
                    BufferedOutputStream(FileOutputStream(outFile)).use { out ->
                        var remaining = entry.dataLength
                        while (remaining > 0L) {
                            coroutineContext.ensureActive()
                            val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                            val read = raf.read(buffer, 0, toRead)
                            if (read <= 0) break
                            out.write(buffer, 0, read)
                            remaining -= read
                        }
                        out.flush()
                    }
                    if (entry.lastModifiedMillis > 0L) {
                        outFile.setLastModified(entry.lastModifiedMillis)
                    }
                }
                extracted++
            }
            onProgress(total, total, "")
        }
        return extracted
    }

    // =========================================================================
    // Android A/B OTA payload.bin (magic "CrAU") — pure Kotlin protobuf parser
    // =========================================================================

    private data class PayloadExtent(val startBlock: Long, val numBlocks: Long)

    private data class PayloadOperation(
        val type: Int,
        val dataOffset: Long,
        val dataLength: Long,
        val dstExtents: List<PayloadExtent>,
    )

    private data class PayloadPartition(
        val name: String,
        val sizeBytes: Long,
        val operations: List<PayloadOperation>,
    )

    private data class PayloadManifest(
        val blockSize: Long,
        val dataStartOffset: Long,
        val partitions: List<PayloadPartition>,
    )

    private class ProtoReader(
        private val data: ByteArray,
        start: Int = 0,
        private val end: Int = data.size,
    ) {
        var pos: Int = start
            private set

        fun hasRemaining(): Boolean = pos < end

        fun readVarint(): Long {
            var result = 0L
            var shift = 0
            while (pos < end && shift < 64) {
                val b = data[pos++].toInt() and 0xFF
                result = result or ((b and 0x7F).toLong() shl shift)
                if ((b and 0x80) == 0) return result
                shift += 7
            }
            throw IllegalStateException("Truncated protobuf varint")
        }

        fun readTag(): Pair<Int, Int> {
            val tag = readVarint()
            return (tag ushr 3).toInt() to (tag and 0x7L).toInt()
        }

        fun readBytesRange(): Pair<Int, Int> {
            val length = readVarint().toInt()
            if (length < 0 || pos + length > end) {
                throw IllegalStateException("Invalid protobuf length-delimited field")
            }
            val start = pos
            pos += length
            return start to pos
        }

        fun readString(): String {
            val (s, e) = readBytesRange()
            return String(data, s, e - s, Charsets.UTF_8)
        }

        fun skipField(wireType: Int) {
            when (wireType) {
                0 -> readVarint()
                1 -> pos = (pos + 8).coerceAtMost(end)
                2 -> {
                    val len = readVarint().toInt().coerceAtLeast(0)
                    pos = (pos + len).coerceAtMost(end)
                }
                5 -> pos = (pos + 4).coerceAtMost(end)
                else -> throw IllegalStateException("Unsupported protobuf wire type: $wireType")
            }
        }
    }

    private suspend fun parsePayloadManifest(raf: RandomAccessFile): PayloadManifest {
        raf.seek(0L)
        val header = ByteArray(24)
        raf.readFully(header, 0, 20)
        if (header[0] != 'C'.code.toByte() ||
            header[1] != 'r'.code.toByte() ||
            header[2] != 'A'.code.toByte() ||
            header[3] != 'U'.code.toByte()
        ) {
            throw IllegalArgumentException("Invalid payload.bin magic")
        }
        val bb = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
        val version = bb.getLong(4)
        val manifestSize = bb.getLong(12)
        if (manifestSize <= 0L || manifestSize > MAX_MANIFEST_BYTES) {
            throw IllegalArgumentException("Invalid payload.bin manifest size: $manifestSize")
        }
        val metaSigSize = if (version >= 2L) {
            raf.readFully(header, 20, 4)
            bb.getInt(20).toLong() and 0xFFFFFFFFL
        } else {
            0L
        }
        val headerLen = if (version >= 2L) 24L else 20L
        val manifestBytes = ByteArray(manifestSize.toInt())
        raf.readFully(manifestBytes)
        val dataStartOffset = headerLen + manifestSize + metaSigSize

        var blockSize = 4096L
        val partitions = ArrayList<PayloadPartition>()
        val reader = ProtoReader(manifestBytes)
        while (reader.hasRemaining()) {
            coroutineContext.ensureActive()
            val (field, wire) = reader.readTag()
            when {
                field == 3 && wire == 0 -> blockSize = reader.readVarint().coerceAtLeast(512L)
                field == 13 && wire == 2 -> {
                    val (s, e) = reader.readBytesRange()
                    partitions.add(parsePartitionUpdate(manifestBytes, s, e, blockSize))
                }
                else -> reader.skipField(wire)
            }
        }
        return PayloadManifest(blockSize, dataStartOffset, partitions)
    }

    private fun parsePartitionUpdate(
        bytes: ByteArray,
        start: Int,
        end: Int,
        blockSize: Long,
    ): PayloadPartition {
        var name = ""
        var infoSize = -1L
        val ops = ArrayList<PayloadOperation>()
        val reader = ProtoReader(bytes, start, end)
        while (reader.hasRemaining()) {
            val (field, wire) = reader.readTag()
            when {
                field == 1 && wire == 2 -> name = reader.readString()
                field == 7 && wire == 2 -> {
                    val (s, e) = reader.readBytesRange()
                    val infoReader = ProtoReader(bytes, s, e)
                    while (infoReader.hasRemaining()) {
                        val (f, w) = infoReader.readTag()
                        if (f == 1 && w == 0) infoSize = infoReader.readVarint() else infoReader.skipField(w)
                    }
                }
                field == 8 && wire == 2 -> {
                    val (s, e) = reader.readBytesRange()
                    ops.add(parseInstallOperation(bytes, s, e))
                }
                else -> reader.skipField(wire)
            }
        }
        val computedSize = if (infoSize >= 0L) {
            infoSize
        } else {
            val maxBlock = ops.flatMap { it.dstExtents }
                .maxOfOrNull { it.startBlock + it.numBlocks } ?: 0L
            maxBlock * blockSize
        }
        return PayloadPartition(name = name.ifBlank { "partition" }, sizeBytes = computedSize, operations = ops)
    }

    private fun parseInstallOperation(bytes: ByteArray, start: Int, end: Int): PayloadOperation {
        var type = 0
        var dataOffset = 0L
        var dataLength = 0L
        val extents = ArrayList<PayloadExtent>()
        val reader = ProtoReader(bytes, start, end)
        while (reader.hasRemaining()) {
            val (field, wire) = reader.readTag()
            when {
                field == 1 && wire == 0 -> type = reader.readVarint().toInt()
                field == 2 && wire == 0 -> dataOffset = reader.readVarint()
                field == 3 && wire == 0 -> dataLength = reader.readVarint()
                field == 6 && wire == 2 -> {
                    val (s, e) = reader.readBytesRange()
                    var startBlock = 0L
                    var numBlocks = 0L
                    val extReader = ProtoReader(bytes, s, e)
                    while (extReader.hasRemaining()) {
                        val (f, w) = extReader.readTag()
                        when {
                            f == 1 && w == 0 -> startBlock = extReader.readVarint()
                            f == 2 && w == 0 -> numBlocks = extReader.readVarint()
                            else -> extReader.skipField(w)
                        }
                    }
                    extents.add(PayloadExtent(startBlock, numBlocks))
                }
                else -> reader.skipField(wire)
            }
        }
        return PayloadOperation(type, dataOffset, dataLength, extents)
    }

    private suspend fun listPayloadBinInternal(file: File): List<ZipEntryItem> {
        RandomAccessFile(file, "r").use { raf ->
            val manifest = parsePayloadManifest(raf)
            return manifest.partitions.map { part ->
                val compressedTotal = part.operations.sumOf { it.dataLength }
                ZipEntryItem(
                    name = "${part.name}.img",
                    isDirectory = false,
                    sizeBytes = part.sizeBytes,
                    compressedSizeBytes = compressedTotal,
                    lastModifiedMillis = file.lastModified(),
                )
            }
        }
    }

    private suspend fun extractPayloadBinInternal(
        file: File,
        destDir: File,
        singleEntryName: String?,
        onProgress: (Int, Int, String) -> Unit,
    ): Int {
        var extracted = 0
        val destCanonical = destDir.canonicalPath
        RandomAccessFile(file, "r").use { raf ->
            val manifest = parsePayloadManifest(raf)
            val targets = manifest.partitions.filter { part ->
                matchesSingleTarget("${part.name}.img", singleEntryName)
            }
            val total = targets.size.coerceAtLeast(1)
            val buffer = ByteArray(IO_BUFFER_SIZE)
            val zeroBuf = ByteArray(IO_BUFFER_SIZE)

            for ((index, part) in targets.withIndex()) {
                coroutineContext.ensureActive()
                val imgName = "${part.name}.img"
                val outFile = guardDestFile(destDir, imgName, destCanonical)
                outFile.parentFile?.mkdirs()
                onProgress(index, total, imgName)

                RandomAccessFile(outFile, "rw").use { outRaf ->
                    outRaf.setLength(part.sizeBytes)
                    for (op in part.operations) {
                        coroutineContext.ensureActive()
                        when (op.type) {
                            6 -> { // ZERO
                                for (ext in op.dstExtents) {
                                    outRaf.seek(ext.startBlock * manifest.blockSize)
                                    var rem = ext.numBlocks * manifest.blockSize
                                    while (rem > 0L) {
                                        val chunk = minOf(zeroBuf.size.toLong(), rem).toInt()
                                        outRaf.write(zeroBuf, 0, chunk)
                                        rem -= chunk
                                    }
                                }
                            }
                            0, 1, 8, 14 -> { // REPLACE, REPLACE_BZ, REPLACE_XZ, ZSTD
                                val rawStream = BoundedRafInputStream(
                                    raf = raf,
                                    startOffset = manifest.dataStartOffset + op.dataOffset,
                                    length = op.dataLength,
                                )
                                when (op.type) {
                                    0 -> writeStreamToExtents(rawStream, outRaf, op.dstExtents, manifest.blockSize, buffer)
                                    1 -> BZip2CompressorInputStream(BufferedInputStream(rawStream)).use { bz ->
                                        writeStreamToExtents(bz, outRaf, op.dstExtents, manifest.blockSize, buffer)
                                    }
                                    8 -> XZCompressorInputStream(BufferedInputStream(rawStream)).use { xz ->
                                        writeStreamToExtents(xz, outRaf, op.dstExtents, manifest.blockSize, buffer)
                                    }
                                    14 -> extractZstdOperation(rawStream, outRaf, op.dstExtents, manifest.blockSize, buffer)
                                }
                            }
                            else -> {
                                throw UnsupportedOperationException(
                                    "Partition \"${part.name}\" uses incremental delta operation (type=${op.type}) which requires base images.",
                                )
                            }
                        }
                    }
                }
                extracted++
            }
            onProgress(total, total, "")
        }
        return extracted
    }

    private suspend fun writeStreamToExtents(
        input: InputStream,
        outRaf: RandomAccessFile,
        extents: List<PayloadExtent>,
        blockSize: Long,
        buffer: ByteArray,
    ) {
        for (ext in extents) {
            outRaf.seek(ext.startBlock * blockSize)
            var remaining = ext.numBlocks * blockSize
            while (remaining > 0L) {
                coroutineContext.ensureActive()
                val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                val read = input.read(buffer, 0, toRead)
                if (read <= 0) return
                outRaf.write(buffer, 0, read)
                remaining -= read
            }
        }
    }

    private suspend fun extractZstdOperation(
        rawStream: InputStream,
        outRaf: RandomAccessFile,
        extents: List<PayloadExtent>,
        blockSize: Long,
        buffer: ByteArray,
    ) {
        if (NativeArchiveBridge.available) {
            val compressed = rawStream.readBytes()
            val expectedBytes = extents.sumOf { it.numBlocks * blockSize }
            val maxOut = maxOf(expectedBytes + 4L * 1024L * 1024L, 64L * 1024L * 1024L)
            val decompressed = NativeArchiveBridge.nativeZstdDecompressBuffer(compressed, maxOut)
                ?: throw IllegalStateException("Native ZSTD decompression failed for payload.bin operation")
            ByteArrayInputStream(decompressed).use { bis ->
                writeStreamToExtents(bis, outRaf, extents, blockSize, buffer)
            }
            return
        }

        val zstdBin = findZstdBinary()
            ?: throw UnsupportedOperationException("ZSTD OTA operation requires native archive library")
        val process = ProcessBuilder(zstdBin, "-dc").start()
        val feeder = Thread {
            runCatching {
                process.outputStream.use { os ->
                    val feedBuf = ByteArray(32 * 1024)
                    while (true) {
                        val r = rawStream.read(feedBuf)
                        if (r <= 0) break
                        os.write(feedBuf, 0, r)
                    }
                    os.flush()
                }
            }
        }
        feeder.start()
        try {
            process.inputStream.use { zout ->
                writeStreamToExtents(zout, outRaf, extents, blockSize, buffer)
            }
        } finally {
            feeder.join(5000L)
            process.destroy()
        }
    }

    private class BoundedRafInputStream(
        private val raf: RandomAccessFile,
        private val startOffset: Long,
        length: Long,
    ) : InputStream() {
        private var currentPos: Long = startOffset
        private var remaining: Long = length

        override fun read(): Int {
            if (remaining <= 0L) return -1
            raf.seek(currentPos)
            val b = raf.read()
            if (b >= 0) {
                currentPos++
                remaining--
            }
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0L) return -1
            val toRead = minOf(len.toLong(), remaining).toInt()
            raf.seek(currentPos)
            val n = raf.read(b, off, toRead)
            if (n > 0) {
                currentPos += n
                remaining -= n
            }
            return n
        }
    }

    // =========================================================================
    // Microsoft WIM (.wim, magic "MSWIM\0\0\0") — pure Kotlin header + XML + lookup table parser
    // =========================================================================

    private data class WimResHdrShort(
        val size: Long,
        val flags: Int,
        val offset: Long,
        val originalSize: Long,
    ) {
        val isCompressed: Boolean get() = (flags and 0x04) != 0
        val isMetadata: Boolean get() = (flags and 0x02) != 0
    }

    private data class WimLookupEntry(
        val displayName: String,
        val hdr: WimResHdrShort,
    )

    private data class WimInfo(
        val versionMajor: Int,
        val versionMinor: Int,
        val compressionName: String,
        val imageCount: Int,
        val xmlText: String,
        val xmlBytesUtf8: ByteArray,
        val images: List<Triple<Int, String, Long>>,
        val lookupEntries: List<WimLookupEntry>,
    )

    private fun readWimResHdrShort(buf: ByteArray, offset: Int): WimResHdrShort {
        val bb = ByteBuffer.wrap(buf, offset, 24).order(ByteOrder.LITTLE_ENDIAN)
        val sizeAndFlags = bb.getLong(0)
        val size = sizeAndFlags and 0x00FFFFFFFFFFFFFFL
        val flags = ((sizeAndFlags ushr 56) and 0xFFL).toInt()
        val fileOffset = bb.getLong(8)
        val originalSize = bb.getLong(16)
        return WimResHdrShort(size, flags, fileOffset, originalSize)
    }

    private suspend fun parseWimInfo(raf: RandomAccessFile): WimInfo {
        if (raf.length() < 208L) {
            throw IllegalArgumentException("Truncated WIM header")
        }
        val hdr = ByteArray(208)
        raf.seek(0L)
        raf.readFully(hdr)
        if (!matchesBytes(hdr, 0, byteArrayOf('M'.code.toByte(), 'S'.code.toByte(), 'W'.code.toByte(), 'I'.code.toByte(), 'M'.code.toByte(), 0, 0, 0))) {
            throw IllegalArgumentException("Invalid WIM magic")
        }
        val bb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN)
        val version = bb.getInt(12)
        val versionMajor = (version ushr 16) and 0xFF
        val versionMinor = (version ushr 8) and 0xFF
        val flags = bb.getInt(16)
        val imageCount = bb.getInt(44)
        val rhOffsetTable = readWimResHdrShort(hdr, 48)
        val rhXmlData = readWimResHdrShort(hdr, 72)

        val compressionName = when {
            (flags and 0x00080000) != 0 -> "LZMS"
            (flags and 0x00040000) != 0 -> "LZX"
            (flags and 0x00020000) != 0 -> "XPRESS"
            (flags and 0x00000002) != 0 -> "Compressed"
            else -> "None"
        }

        // Parse UTF-16LE XML metadata
        val xmlText = if (rhXmlData.size in 2L..(16L * 1024L * 1024L) &&
            rhXmlData.offset >= 0L &&
            rhXmlData.offset + rhXmlData.size <= raf.length()
        ) {
            val rawXml = ByteArray(rhXmlData.size.toInt())
            raf.seek(rhXmlData.offset)
            raf.readFully(rawXml)
            val startOff = if (rawXml.size >= 2 &&
                rawXml[0] == 0xFF.toByte() &&
                rawXml[1] == 0xFE.toByte()
            ) 2 else 0
            String(rawXml, startOff, rawXml.size - startOff, Charsets.UTF_16LE)
        } else {
            ""
        }

        val images = ArrayList<Triple<Int, String, Long>>()
        if (xmlText.isNotEmpty()) {
            val imgRegex = Regex(
                "<IMAGE\\s+INDEX=\"(\\d+)\"[^>]*>(.*?)</IMAGE>",
                setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
            )
            val nameRegex = Regex("<NAME>(.*?)</NAME>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
            val dispRegex = Regex("<DISPLAYNAME>(.*?)</DISPLAYNAME>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
            val bytesRegex = Regex("<TOTALBYTES>(\\d+)</TOTALBYTES>", RegexOption.IGNORE_CASE)

            for (match in imgRegex.findAll(xmlText)) {
                val idx = match.groupValues[1].toIntOrNull() ?: (images.size + 1)
                val body = match.groupValues[2]
                val rawName = nameRegex.find(body)?.groupValues?.get(1)?.trim()
                    ?.ifBlank { null }
                    ?: dispRegex.find(body)?.groupValues?.get(1)?.trim()?.ifBlank { null }
                    ?: "Image_$idx"
                val totalBytes = bytesRegex.find(body)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                val safeName = rawName.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim()
                images.add(Triple(idx, safeName, totalBytes))
            }
        }

        // Parse Lookup Table (50 bytes per RESHDR_DISK entry)
        val lookupEntries = ArrayList<WimLookupEntry>()
        if (rhOffsetTable.size >= 50L &&
            !rhOffsetTable.isCompressed &&
            rhOffsetTable.offset >= 0L &&
            rhOffsetTable.offset + rhOffsetTable.size <= raf.length()
        ) {
            val maxEntries = minOf((rhOffsetTable.size / 50L).toInt(), 2000)
            val tableBuf = ByteArray(maxEntries * 50)
            raf.seek(rhOffsetTable.offset)
            raf.readFully(tableBuf)

            var metaIndex = 1
            for (i in 0 until maxEntries) {
                coroutineContext.ensureActive()
                val off = i * 50
                val res = readWimResHdrShort(tableBuf, off)
                val hashHex = buildString(12) {
                    for (bIdx in 0 until 6) {
                        val v = tableBuf[off + 30 + bIdx].toInt() and 0xFF
                        append(HEX_CHARS[v ushr 4])
                        append(HEX_CHARS[v and 0x0F])
                    }
                }
                val entryName = if (res.isMetadata) {
                    "metadata/image_${metaIndex++}_$hashHex.meta"
                } else {
                    "resources/$hashHex.bin"
                }
                lookupEntries.add(WimLookupEntry(entryName, res))
            }
        }

        val xmlUtf8 = xmlText.ifBlank {
            "<!-- WIM v$versionMajor.$versionMinor, compression=$compressionName, images=$imageCount -->\n"
        }.toByteArray(Charsets.UTF_8)

        return WimInfo(
            versionMajor = versionMajor,
            versionMinor = versionMinor,
            compressionName = compressionName,
            imageCount = imageCount,
            xmlText = xmlText,
            xmlBytesUtf8 = xmlUtf8,
            images = images,
            lookupEntries = lookupEntries,
        )
    }

    private suspend fun listWimInternal(file: File): List<ZipEntryItem> {
        RandomAccessFile(file, "r").use { raf ->
            val info = parseWimInfo(raf)
            val entries = ArrayList<ZipEntryItem>()
            entries.add(
                ZipEntryItem(
                    name = "[WIM_INFO].xml",
                    isDirectory = false,
                    sizeBytes = info.xmlBytesUtf8.size.toLong(),
                    compressedSizeBytes = info.xmlBytesUtf8.size.toLong(),
                    lastModifiedMillis = file.lastModified(),
                ),
            )
            for ((idx, name, totalBytes) in info.images) {
                entries.add(
                    ZipEntryItem(
                        name = "Image_${idx}_$name/",
                        isDirectory = true,
                        sizeBytes = totalBytes,
                        compressedSizeBytes = 0L,
                        lastModifiedMillis = file.lastModified(),
                    ),
                )
            }
            for (item in info.lookupEntries) {
                entries.add(
                    ZipEntryItem(
                        name = item.displayName,
                        isDirectory = false,
                        sizeBytes = item.hdr.originalSize.coerceAtLeast(item.hdr.size),
                        compressedSizeBytes = item.hdr.size,
                        lastModifiedMillis = file.lastModified(),
                    ),
                )
            }
            return entries
        }
    }

    private suspend fun extractWimInternal(
        file: File,
        destDir: File,
        singleEntryName: String?,
        onProgress: (Int, Int, String) -> Unit,
    ): Int {
        val destCanonical = destDir.canonicalPath
        RandomAccessFile(file, "r").use { raf ->
            val info = parseWimInfo(raf)
            var extracted = 0
            var skippedCompressed = 0
            val buffer = ByteArray(IO_BUFFER_SIZE)

            if (singleEntryName == null || singleEntryName == "[WIM_INFO].xml") {
                onProgress(0, 1, "[WIM_INFO].xml")
                val xmlOut = guardDestFile(destDir, "[WIM_INFO].xml", destCanonical)
                xmlOut.parentFile?.mkdirs()
                FileOutputStream(xmlOut).use { it.write(info.xmlBytesUtf8) }
                extracted++
                if (singleEntryName == "[WIM_INFO].xml") {
                    onProgress(1, 1, "[WIM_INFO].xml")
                    return extracted
                }
            }

            if (singleEntryName != null && singleEntryName.startsWith("Image_")) {
                throw UnsupportedOperationException(
                    "Extracting full WIM image \"$singleEntryName\" (${info.compressionName} compression) requires external wimlib. You can extract [WIM_INFO].xml or uncompressed resources directly.",
                )
            }

            val targets = info.lookupEntries.filter { matchesSingleTarget(it.displayName, singleEntryName) }
            val total = targets.size.coerceAtLeast(1)
            for ((index, entry) in targets.withIndex()) {
                coroutineContext.ensureActive()
                if (entry.hdr.isCompressed) {
                    skippedCompressed++
                    if (singleEntryName != null) {
                        throw UnsupportedOperationException(
                            "WIM resource \"${entry.displayName}\" is compressed (${info.compressionName}) and requires external wimlib to decompress.",
                        )
                    }
                    continue
                }
                val outFile = guardDestFile(destDir, entry.displayName, destCanonical)
                outFile.parentFile?.mkdirs()
                onProgress(index, total, entry.displayName.substringAfterLast('/'))
                raf.seek(entry.hdr.offset)
                BufferedOutputStream(FileOutputStream(outFile)).use { out ->
                    var rem = entry.hdr.size
                    while (rem > 0L) {
                        coroutineContext.ensureActive()
                        val toRead = minOf(buffer.size.toLong(), rem).toInt()
                        val read = raf.read(buffer, 0, toRead)
                        if (read <= 0) break
                        out.write(buffer, 0, read)
                        rem -= read
                    }
                    out.flush()
                }
                extracted++
            }
            onProgress(total, total, "")
            if (skippedCompressed > 0 && extracted <= 1) {
                throw UnsupportedOperationException(
                    "Extracted [WIM_INFO].xml; $skippedCompressed ${info.compressionName}-compressed WIM resource(s) require external wimlib to decompress.",
                )
            }
            return extracted
        }
    }

    // =========================================================================
    // Native 7-Zip Format7zF Bridge (WIM/ESD, RAR/RAR5, UDF, CAB, 7z/ISO/universal fallback)
    // =========================================================================

    private fun inspectWithNative7z(file: File): Pair<String, List<ZipEntryItem>>? {
        if (!NativeArchiveBridge.available) return null
        val rawLines = NativeArchiveBridge.native7zInspect(file.absolutePath) ?: return null
        if (rawLines.isEmpty()) return null

        val rawFormat = rawLines[0].removePrefix("FORMAT:").trim()
        val displayFormat = formatNativeFormatName(rawFormat)
        val entries = ArrayList<ZipEntryItem>((rawLines.size - 1).coerceAtLeast(0))
        for (i in 1 until rawLines.size) {
            val parts = rawLines[i].split('\t')
            if (parts.size < 5) continue
            val name = parts[0]
            if (name.isEmpty()) continue
            val isDir = parts[1] == "1"
            val size = parts[2].toLongOrNull()?.coerceAtLeast(0L) ?: 0L
            val packSize = parts[3].toLongOrNull()?.coerceAtLeast(0L) ?: 0L
            val mtime = parts[4].toLongOrNull()?.coerceAtLeast(0L) ?: 0L
            entries.add(
                ZipEntryItem(
                    name = name,
                    isDirectory = isDir,
                    sizeBytes = size,
                    compressedSizeBytes = packSize,
                    lastModifiedMillis = mtime,
                ),
            )
        }
        return displayFormat to sortEntries(entries)
    }

    private fun extractWithNative7z(
        file: File,
        destDir: File,
        singleEntryName: String?,
        onProgress: (Int, Int, String) -> Unit,
    ): Int {
        if (!NativeArchiveBridge.available) {
            throw UnsupportedOperationException("Native archive library is not available")
        }
        val targetLabel = singleEntryName?.trimEnd('/')?.substringAfterLast('/') ?: file.name
        onProgress(0, 1, targetLabel)
        val extracted = NativeArchiveBridge.native7zExtract(
            archivePath = file.absolutePath,
            destDir = destDir.absolutePath,
            singleEntryPath = singleEntryName,
        )
        when {
            extracted >= 0 -> {
                onProgress(1, 1, "")
                return extracted
            }
            extracted == -4 -> throw SecurityException("Blocked unsafe archive entry path (path traversal)")
            extracted == -2 -> throw IllegalArgumentException("Unsupported or unrecognized archive format")
            extracted == -3 -> throw IllegalStateException(
                "Failed to extract archive (corrupted, unsupported method, or password-protected)",
            )
            else -> throw IllegalStateException("Native extraction failed (code=$extracted)")
        }
    }

    private fun formatNativeFormatName(raw: String): String {
        return when (raw.lowercase(Locale.ROOT)) {
            "wim" -> "Microsoft WIM / ESD"
            "rar" -> "RAR"
            "rar5" -> "RAR5"
            "udf" -> "UDF"
            "iso" -> "ISO 9660"
            "cab" -> "CAB"
            "7z" -> "7-Zip"
            "zip" -> "ZIP"
            "tar" -> "TAR"
            "zstd" -> "ZSTD"
            "gzip" -> "GZIP"
            "bzip2" -> "BZIP2"
            "xz" -> "XZ"
            "cpio" -> "CPIO"
            "squashfs" -> "SquashFS"
            "ext" -> "EXT Filesystem"
            "ntfs" -> "NTFS"
            "fat" -> "FAT"
            "dmg" -> "Apple DMG"
            "rpm" -> "RPM"
            "ar" -> "AR / DEB"
            "compound" -> "MSI / Compound"
            "vhd" -> "VHD"
            "vhdx" -> "VHDX"
            "qcow" -> "QCOW"
            else -> raw.ifBlank { "Archive" }.uppercase(Locale.ROOT)
        }
    }

    // =========================================================================
    // Stream helpers & security guards
    // =========================================================================

    private suspend fun <T> openDecompressedStream(
        file: File,
        format: ArchiveFormat,
        block: suspend (InputStream) -> T,
    ): T {
        if (format == ArchiveFormat.TAR_ZST || format == ArchiveFormat.ZSTD) {
            if (NativeArchiveBridge.available) {
                val tempFile = File.createTempFile("avium_zst_", ".tmp")
                return try {
                    val ok = NativeArchiveBridge.nativeZstdDecompressFile(
                        file.absolutePath,
                        tempFile.absolutePath,
                    )
                    if (!ok) {
                        throw IllegalStateException("Failed to decompress ZSTD archive: ${file.name}")
                    }
                    BufferedInputStream(FileInputStream(tempFile)).use { bis ->
                        block(bis)
                    }
                } finally {
                    runCatching { tempFile.delete() }
                }
            }
            val zstdBin = findZstdBinary()
                ?: throw UnsupportedOperationException("ZSTD archives require native archive library")
            val process = ProcessBuilder(zstdBin, "-dc", file.absolutePath).start()
            return try {
                BufferedInputStream(process.inputStream).use { bis ->
                    block(bis)
                }
            } finally {
                process.destroy()
            }
        }

        return BufferedInputStream(FileInputStream(file)).use { raw ->
            val stream: InputStream = when (format) {
                ArchiveFormat.TAR -> raw
                ArchiveFormat.TAR_GZ, ArchiveFormat.GZIP -> GzipCompressorInputStream(raw, true)
                ArchiveFormat.TAR_BZ2, ArchiveFormat.BZIP2 -> BZip2CompressorInputStream(raw, true)
                ArchiveFormat.TAR_XZ, ArchiveFormat.XZ -> XZCompressorInputStream(raw, true)
                ArchiveFormat.TAR_LZMA, ArchiveFormat.LZMA -> LZMACompressorInputStream(raw)
                ArchiveFormat.TAR_LZ4, ArchiveFormat.LZ4 -> FramedLZ4CompressorInputStream(raw, true)
                else -> raw
            }
            stream.use { s -> block(s) }
        }
    }

    private fun throttleProgress(
        onProgress: (Int, Int, String) -> Unit,
    ): (Int, Int, String) -> Unit {
        var lastEmitMs = 0L
        return { current, total, name ->
            val now = System.currentTimeMillis()
            val isFinal = total > 0 && current >= total
            if (isFinal || lastEmitMs == 0L || now - lastEmitMs >= PROGRESS_THROTTLE_MS) {
                lastEmitMs = now
                onProgress(current, total, name)
            }
        }
    }

    private fun throttleOperationProgress(
        onProgress: (OperationProgress) -> Unit,
    ): (OperationProgress) -> Unit {
        var lastEmitMs = 0L
        return { progress ->
            val now = System.currentTimeMillis()
            val isFinal = progress.total > 0 && progress.current >= progress.total
            if (isFinal || lastEmitMs == 0L || now - lastEmitMs >= PROGRESS_THROTTLE_MS) {
                lastEmitMs = now
                onProgress(progress)
            }
        }
    }

    private fun guardDestFile(
        destDir: File,
        entryName: String,
        destCanonical: String = destDir.canonicalPath,
    ): File {
        val cleaned = entryName.replace('\\', '/').trimStart('/')
        if (cleaned.isEmpty()) {
            throw SecurityException("Empty archive entry path")
        }
        val outFile = File(destDir, cleaned)
        val outCanonical = outFile.canonicalPath
        val prefix = if (destCanonical.endsWith(File.separator)) destCanonical else destCanonical + File.separator
        if (outCanonical != destCanonical && !outCanonical.startsWith(prefix)) {
            throw SecurityException("Blocked unsafe archive entry path: $entryName")
        }
        return outFile
    }

    private fun matchesSingleTarget(entryName: String, singleEntryName: String?): Boolean {
        if (singleEntryName == null) return true
        if (entryName == singleEntryName) return true
        val normTarget = singleEntryName.trimEnd('/')
        return entryName.startsWith("$normTarget/")
    }

    private suspend fun copyStream(
        input: InputStream,
        output: java.io.OutputStream,
        buffer: ByteArray,
    ) {
        while (true) {
            coroutineContext.ensureActive()
            val read = input.read(buffer)
            if (read <= 0) break
            output.write(buffer, 0, read)
        }
    }

    private fun collectArchiveItems(
        file: File,
        relativeName: String,
        outputCanonical: String,
        out: MutableList<Pair<File, String>>,
    ) {
        if (FileRepository.isSymlink(file)) return
        val normalizedName = relativeName.replace('\\', '/')
        if (file.isDirectory) {
            val children = file.listFiles()
            if (children.isNullOrEmpty()) {
                out.add(file to "$normalizedName/")
            } else {
                for (child in children) {
                    collectArchiveItems(child, "$normalizedName/${child.name}", outputCanonical, out)
                }
            }
        } else {
            val canonical = runCatching { file.canonicalPath }.getOrNull()
            if (canonical == outputCanonical) return
            out.add(file to normalizedName)
        }
    }

    private fun sortEntries(entries: List<ZipEntryItem>): List<ZipEntryItem> {
        return entries.sortedWith(
            compareByDescending<ZipEntryItem> { it.isDirectory }
                .thenBy { it.name.lowercase(Locale.ROOT) },
        )
    }

    private fun readHeaderBytes(file: File, maxLen: Int): ByteArray {
        return runCatching {
            val buf = ByteArray(maxLen)
            FileInputStream(file).use { fis ->
                var total = 0
                while (total < maxLen) {
                    val r = fis.read(buf, total, maxLen - total)
                    if (r <= 0) break
                    total += r
                }
                if (total == maxLen) buf else buf.copyOf(total)
            }
        }.getOrDefault(ByteArray(0))
    }

    private fun matchesBytes(buf: ByteArray, offset: Int, magic: ByteArray): Boolean {
        if (buf.size < offset + magic.size) return false
        for (i in magic.indices) {
            if (buf[offset + i] != magic[i]) return false
        }
        return true
    }

    private fun hasUdfSignature(file: File): Boolean {
        if (file.length() < 34822L) return false
        return runCatching {
            RandomAccessFile(file, "r").use { raf ->
                val sig = ByteArray(5)
                for (sector in 16L..24L) {
                    val pos = sector * ISO_SECTOR_SIZE + 1L
                    if (pos + 5L > raf.length()) break
                    raf.seek(pos)
                    raf.readFully(sig)
                    if ((sig[0] == 'B'.code.toByte() && sig[1] == 'E'.code.toByte() && sig[2] == 'A'.code.toByte() && sig[3] == '0'.code.toByte() && sig[4] == '1'.code.toByte()) ||
                        (sig[0] == 'N'.code.toByte() && sig[1] == 'S'.code.toByte() && sig[2] == 'R'.code.toByte() && sig[3] == '0'.code.toByte() && (sig[4] == '2'.code.toByte() || sig[4] == '3'.code.toByte()))
                    ) {
                        return@runCatching true
                    }
                }
                false
            }
        }.getOrDefault(false)
    }

    private fun hasIso9660Signature(file: File): Boolean {
        if (file.length() < 32774L) return false
        return runCatching {
            RandomAccessFile(file, "r").use { raf ->
                val sig = ByteArray(5)
                raf.seek(32769L)
                raf.readFully(sig)
                sig[0] == 'C'.code.toByte() &&
                    sig[1] == 'D'.code.toByte() &&
                    sig[2] == '0'.code.toByte() &&
                    sig[3] == '0'.code.toByte() &&
                    sig[4] == '1'.code.toByte()
            }
        }.getOrDefault(false)
    }

    private fun isCpioHeader(header: ByteArray): Boolean {
        if (header.size >= 6) {
            val prefix = String(header, 0, 6, Charsets.US_ASCII)
            if (prefix == "070701" || prefix == "070702" || prefix == "070707") return true
        }
        if (header.size >= 2) {
            val b0 = header[0].toInt() and 0xFF
            val b1 = header[1].toInt() and 0xFF
            if ((b0 == 0x71 && b1 == 0xC7) || (b0 == 0xC7 && b1 == 0x71)) return true
        }
        return false
    }

    private fun isTarHeader(header: ByteArray): Boolean {
        if (header.size < 512) return false
        if (matchesBytes(header, 257, byteArrayOf('u'.code.toByte(), 's'.code.toByte(), 't'.code.toByte(), 'a'.code.toByte(), 'r'.code.toByte()))) {
            return true
        }
        // Validate standard V7/POSIX tar header checksum
        val checksumStr = String(header, 148, 8, Charsets.US_ASCII).trim('\u0000', ' ')
        val expected = checksumStr.toLongOrNull(8) ?: return false
        var unsignedSum = 0L
        for (i in 0 until 512) {
            unsignedSum += if (i in 148..155) 32L else (header[i].toInt() and 0xFF).toLong()
        }
        return unsignedSum == expected && expected > 0L
    }

    private fun peekDecompressedIsTar(streamFactory: () -> InputStream): Boolean {
        return runCatching {
            streamFactory().use { input ->
                val buf = ByteArray(512)
                var total = 0
                while (total < 512) {
                    val r = input.read(buf, total, 512 - total)
                    if (r <= 0) break
                    total += r
                }
                total >= 512 && isTarHeader(buf)
            }
        }.getOrDefault(false)
    }

    private fun peekZstdIsTar(file: File): Boolean {
        if (NativeArchiveBridge.available) {
            if (file.length() in 1L..(16L * 1024L * 1024L)) {
                return runCatching {
                    val compressed = file.readBytes()
                    val decoded = NativeArchiveBridge.nativeZstdDecompressBuffer(
                        compressed,
                        16L * 1024L * 1024L,
                    )
                    decoded != null && decoded.size >= 512 && isTarHeader(decoded)
                }.getOrDefault(false)
            }
            return false
        }
        val zstdBin = findZstdBinary() ?: return false
        return runCatching {
            val process = ProcessBuilder(zstdBin, "-dc", file.absolutePath).start()
            try {
                val buf = ByteArray(512)
                var total = 0
                process.inputStream.use { ins ->
                    while (total < 512) {
                        val r = ins.read(buf, total, 512 - total)
                        if (r <= 0) break
                        total += r
                    }
                }
                total >= 512 && isTarHeader(buf)
            } finally {
                process.destroy()
            }
        }.getOrDefault(false)
    }

    private fun findZstdBinary(): String? {
        val candidates = arrayOf("/system/bin/zstd", "/system_ext/bin/zstd", "/vendor/bin/zstd")
        return candidates.firstOrNull { File(it).canExecute() }
    }

    private fun readUInt32LE(buf: ByteArray, offset: Int): Long {
        return ((buf[offset].toLong() and 0xFFL)) or
            ((buf[offset + 1].toLong() and 0xFFL) shl 8) or
            ((buf[offset + 2].toLong() and 0xFFL) shl 16) or
            ((buf[offset + 3].toLong() and 0xFFL) shl 24)
    }

    private val HEX_CHARS = "0123456789abcdef".toCharArray()
}
