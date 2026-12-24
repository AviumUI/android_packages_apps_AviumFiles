// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0

package org.avium.files.data

import kotlinx.coroutines.CancellationException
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
import java.nio.charset.Charset
import java.util.ArrayDeque
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipException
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

enum class CompressFormat(
    val extension: String,
    val displayName: String,
    val supportsLevel: Boolean,
    val supportsThreads: Boolean,
    val supportsPassword: Boolean,
    val supportsSolid: Boolean,
    val methods: List<String>,
) {
    SEVEN_Z("7z", "7Z", true, true, true, true, listOf("LZMA2", "LZMA", "PPMd", "BZip2", "Copy")),
    ZIP("zip", "ZIP", true, true, true, false, listOf("Deflate", "BZip2", "LZMA", "Copy")),
    TAR("tar", "TAR", false, false, false, false, emptyList()),
    TAR_GZ("tar.gz", "TAR.GZ", true, false, false, false, emptyList()),
    TAR_BZ2("tar.bz2", "TAR.BZ2", true, true, false, false, emptyList()),
    TAR_XZ("tar.xz", "TAR.XZ", true, true, false, false, emptyList()),
    WIM("wim", "WIM", false, false, false, false, emptyList()),
}

data class CompressOptions(
    val format: CompressFormat = CompressFormat.SEVEN_Z,
    val level: Int = 5,
    val threads: Int = 0,
    val method: String = "",
    val solid: Boolean = true,
    val password: String = "",
    val encryptHeaders: Boolean = false,
)

internal class TransferSpeedTracker {
    private val startNs: Long = System.nanoTime()
    private var lastSampleNs: Long = startNs
    private var lastSampleBytes: Long = 0L
    private var smoothedSpeedBps: Double = 0.0

    fun record(bytesDone: Long, totalBytes: Long): Pair<Long, Long> {
        val nowNs = System.nanoTime()
        val deltaNs = nowNs - lastSampleNs
        if (deltaNs >= 250_000_000L) {
            val deltaBytes = (bytesDone - lastSampleBytes).coerceAtLeast(0L)
            val instSpeed = (deltaBytes.toDouble() * 1_000_000_000.0) / deltaNs.toDouble()
            smoothedSpeedBps = if (smoothedSpeedBps <= 0.0) {
                instSpeed
            } else {
                smoothedSpeedBps * 0.65 + instSpeed * 0.35
            }
            lastSampleNs = nowNs
            lastSampleBytes = bytesDone
        } else if (smoothedSpeedBps <= 0.0) {
            val totalElapsedNs = nowNs - startNs
            if (totalElapsedNs >= 100_000_000L && bytesDone > 0L) {
                smoothedSpeedBps = (bytesDone.toDouble() * 1_000_000_000.0) / totalElapsedNs.toDouble()
            }
        }
        val speed = smoothedSpeedBps.toLong().coerceAtLeast(0L)
        val eta = when {
            totalBytes > bytesDone && speed > 0L -> ((totalBytes - bytesDone) / speed).coerceAtLeast(1L)
            totalBytes > 0L && bytesDone >= totalBytes -> 0L
            else -> -1L
        }
        return speed to eta
    }
}

class ArchivePasswordRequiredException(
    val archivePath: String,
    val wrongPassword: Boolean = false,
) : IllegalStateException(
    if (wrongPassword) {
        "Incorrect password for archive: $archivePath"
    } else {
        "Password required for archive: $archivePath"
    },
)

data class ArchiveListResult(
    val entries: List<ZipEntryItem>,
    val truncated: Boolean = false,
    val totalCount: Int = entries.size,
    val formatLabel: String = "",
)

object ArchiveEngine {

    private const val IO_BUFFER_SIZE = 64 * 1024
    private const val ISO_SECTOR_SIZE = 2048
    private const val MAX_MANIFEST_BYTES = 128L * 1024L * 1024L
    private const val PROGRESS_THROTTLE_MS = 80L

    val SUPPORTED_CHARSETS: List<Pair<String, Int>> = listOf(
        "UTF-8" to 65001,
        "GBK" to 936,
        "Shift_JIS" to 932,
        "EUC-KR" to 949,
        "IBM437" to 437,
    )

    fun codepageForCharset(charsetName: String): Int {
        return SUPPORTED_CHARSETS.firstOrNull { it.first.equals(charsetName, ignoreCase = true) }?.second
            ?: 65001
    }

    private fun resolveCharset(charsetName: String): Charset {
        return runCatching { Charset.forName(charsetName) }.getOrDefault(Charsets.UTF_8)
    }

    fun detectFormat(file: File): ArchiveFormat = detectArchiveFormat(file.absolutePath)

    fun detectFormatByMagic(file: File): ArchiveFormat? {
        if (!file.exists() || !file.isFile) return null
        val lowerName = file.name.lowercase(Locale.ROOT)
        val header = readHeaderBytes(file, 512)
        if (header.isEmpty()) return null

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
        if (matchesBytes(header, 0, byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07))) {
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
            val isTar = lowerName.contains(".tar.gz") || lowerName.contains(".tgz") ||
                peekDecompressedIsTar { GzipCompressorInputStream(BufferedInputStream(FileInputStream(file)), true) }
            return if (isTar) ArchiveFormat.TAR_GZ else ArchiveFormat.GZIP
        }
        if (matchesBytes(header, 0, byteArrayOf(0x42, 0x5A, 0x68))) {
            val isTar = lowerName.contains(".tar.bz2") || lowerName.contains(".tbz2") ||
                peekDecompressedIsTar { BZip2CompressorInputStream(BufferedInputStream(FileInputStream(file)), true) }
            return if (isTar) ArchiveFormat.TAR_BZ2 else ArchiveFormat.BZIP2
        }
        if (matchesBytes(header, 0, byteArrayOf(0xFD.toByte(), 0x37, 0x7A, 0x58, 0x5A, 0x00))) {
            val isTar = lowerName.contains(".tar.xz") || lowerName.contains(".txz") ||
                peekDecompressedIsTar { XZCompressorInputStream(BufferedInputStream(FileInputStream(file)), true) }
            return if (isTar) ArchiveFormat.TAR_XZ else ArchiveFormat.XZ
        }
        if (matchesBytes(header, 0, byteArrayOf(0x04, 0x22, 0x4D, 0x18))) {
            val isTar = lowerName.contains(".tar.lz4") ||
                peekDecompressedIsTar { FramedLZ4CompressorInputStream(BufferedInputStream(FileInputStream(file)), true) }
            return if (isTar) ArchiveFormat.TAR_LZ4 else ArchiveFormat.LZ4
        }
        if (matchesBytes(header, 0, byteArrayOf(0x28, 0xB5.toByte(), 0x2F, 0xFD.toByte()))) {
            val isTar = lowerName.contains(".tar.zst") || lowerName.contains(".tzst") ||
                peekZstdIsTar(file)
            return if (isTar) ArchiveFormat.TAR_ZST else ArchiveFormat.ZSTD
        }
        if (isCpioHeader(header)) {
            return ArchiveFormat.CPIO
        }
        if (isTarHeader(header)) {
            return ArchiveFormat.TAR
        }
        if (header.size >= 13 && header[0] == 0x5D.toByte() && header[1] == 0x00.toByte()) {
            val isTar = peekDecompressedIsTar {
                LZMACompressorInputStream(BufferedInputStream(FileInputStream(file)))
            }
            return if (isTar) ArchiveFormat.TAR_LZMA else ArchiveFormat.LZMA
        }
        return null
    }

    private fun detectFormatByExtension(file: File): ArchiveFormat {
        val lowerName = file.name.lowercase(Locale.ROOT)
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
            else -> ArchiveFormat.UNKNOWN
        }
    }

    fun detectArchiveFormat(path: String): ArchiveFormat {
        val file = File(path)
        if (!file.exists() || !file.isFile) return ArchiveFormat.UNKNOWN
        // 1. Magic-byte detection ALWAYS takes precedence over filename extension (supports .apk.1, .zip.bak, extensionless)
        detectFormatByMagic(file)?.let { return it }
        // 2. Extension fallback (e.g., raw LZMA or formats without leading magic)
        return detectFormatByExtension(file)
    }

    suspend fun listArchiveEntries(
        archivePath: String,
        password: String? = null,
        charsetName: String = "UTF-8",
    ): Result<Pair<String, List<ZipEntryItem>>> =
        listArchiveEntriesEx(archivePath, password = password, charsetName = charsetName)
            .map { it.formatLabel to it.entries }

    suspend fun listArchiveEntriesEx(
        archivePath: String,
        password: String? = null,
        charsetName: String = "UTF-8",
    ): Result<ArchiveListResult> = withContext(Dispatchers.IO) {
        runCatching {
            val file = File(archivePath)
            if (!file.exists() || !file.isFile) {
                throw IllegalArgumentException("Archive not found: $archivePath")
            }
            val codepage = codepageForCharset(charsetName)
            val magicFormat = detectFormatByMagic(file)
            val format = magicFormat ?: detectFormatByExtension(file)
            if (format == ArchiveFormat.UNKNOWN) {
                if (NativeArchiveBridge.available) {
                    val nativeResult = inspectWithNative7z(file, password, codepage)
                    if (nativeResult != null) {
                        return@runCatching nativeResult
                    }
                }
                throw IllegalArgumentException("Unsupported or unrecognized archive format")
            }

            val primaryAttempt = runCatching {
                listArchiveForFormat(file, format, password, charsetName, codepage)
            }
            if (primaryAttempt.isSuccess) {
                return@runCatching primaryAttempt.getOrThrow()
            }
            val primaryErr = primaryAttempt.exceptionOrNull()!!
            if (primaryErr is CancellationException || primaryErr is ArchivePasswordRequiredException) {
                throw primaryErr
            }

            // Retry with magic format if primary came from extension and differed
            if (magicFormat != null && magicFormat != format) {
                val magicAttempt = runCatching {
                    listArchiveForFormat(file, magicFormat, password, charsetName, codepage)
                }
                if (magicAttempt.isSuccess) {
                    return@runCatching magicAttempt.getOrThrow()
                }
                val magicErr = magicAttempt.exceptionOrNull()
                if (magicErr is CancellationException || magicErr is ArchivePasswordRequiredException) {
                    throw magicErr
                }
            }

            // Final universal content-probing fallback via native 7-Zip
            if (NativeArchiveBridge.available) {
                val nativeResult = inspectWithNative7z(file, password, codepage)
                if (nativeResult != null) {
                    return@runCatching nativeResult
                }
            }
            throw primaryErr
        }
    }

    private suspend fun listArchiveForFormat(
        file: File,
        format: ArchiveFormat,
        password: String?,
        charsetName: String,
        codepage: Int,
    ): ArchiveListResult {
        return when (format) {
            ArchiveFormat.ZIP -> {
                if (!password.isNullOrEmpty() && NativeArchiveBridge.available) {
                    inspectWithNative7z(file, password, codepage)
                        ?: throw IllegalArgumentException("Failed to open encrypted ZIP archive")
                } else {
                    val zipAttempt = runCatching {
                        val list = listZipInternal(file, charsetName)
                        ArchiveListResult(entries = list, formatLabel = format.displayName)
                    }
                    if (zipAttempt.isSuccess) {
                        zipAttempt.getOrThrow()
                    } else {
                        val err = zipAttempt.exceptionOrNull()!!
                        if (err is CancellationException || err is ArchivePasswordRequiredException) throw err
                        if (NativeArchiveBridge.available) {
                            inspectWithNative7z(file, password, codepage) ?: throw err
                        } else {
                            throw err
                        }
                    }
                }
            }
            ArchiveFormat.SEVEN_Z -> {
                if (!password.isNullOrEmpty() && NativeArchiveBridge.available) {
                    inspectWithNative7z(file, password, codepage)
                        ?: throw IllegalArgumentException("Failed to open 7-Zip archive")
                } else {
                    val fallback = runCatching {
                        ArchiveListResult(entries = listSevenZInternal(file), formatLabel = format.displayName)
                    }
                    if (fallback.isSuccess) {
                        fallback.getOrThrow()
                    } else {
                        val err = fallback.exceptionOrNull()!!
                        if (err is CancellationException || err is ArchivePasswordRequiredException) throw err
                        if (NativeArchiveBridge.available) {
                            inspectWithNative7z(file, password, codepage) ?: throw err
                        } else {
                            if (isPasswordError(err)) {
                                throw ArchivePasswordRequiredException(
                                    file.absolutePath,
                                    wrongPassword = !password.isNullOrEmpty(),
                                )
                            }
                            throw err
                        }
                    }
                }
            }
            ArchiveFormat.TAR,
            ArchiveFormat.TAR_GZ,
            ArchiveFormat.TAR_BZ2,
            ArchiveFormat.TAR_XZ,
            ArchiveFormat.TAR_LZMA,
            ArchiveFormat.TAR_LZ4,
            ArchiveFormat.TAR_ZST -> ArchiveListResult(
                entries = listTarInternal(file, format),
                formatLabel = format.displayName,
            )
            ArchiveFormat.GZIP,
            ArchiveFormat.BZIP2,
            ArchiveFormat.XZ,
            ArchiveFormat.LZMA,
            ArchiveFormat.LZ4,
            ArchiveFormat.ZSTD -> ArchiveListResult(
                entries = listSingleStreamInternal(file, format),
                formatLabel = format.displayName,
            )
            ArchiveFormat.CPIO -> ArchiveListResult(
                entries = listCpioInternal(file),
                formatLabel = format.displayName,
            )
            ArchiveFormat.ISO -> {
                val isoAttempt = runCatching { listIsoInternal(file) }
                if (isoAttempt.isSuccess && isoAttempt.getOrThrow().isNotEmpty()) {
                    ArchiveListResult(entries = isoAttempt.getOrThrow(), formatLabel = format.displayName)
                } else {
                    val err = isoAttempt.exceptionOrNull()
                    if (err is CancellationException) throw err
                    if (NativeArchiveBridge.available) {
                        inspectWithNative7z(file, password, codepage)
                            ?: isoAttempt.getOrNull()?.let {
                                ArchiveListResult(entries = it, formatLabel = format.displayName)
                            }
                            ?: throw err!!
                    } else {
                        ArchiveListResult(entries = isoAttempt.getOrThrow(), formatLabel = format.displayName)
                    }
                }
            }
            ArchiveFormat.UDF,
            ArchiveFormat.RAR,
            ArchiveFormat.CAB -> {
                if (!NativeArchiveBridge.available) {
                    throw UnsupportedOperationException("Native archive library unavailable for ${format.displayName}")
                }
                inspectWithNative7z(file, password, codepage)
                    ?: throw IllegalArgumentException("Failed to open ${format.displayName} archive")
            }
            ArchiveFormat.PAYLOAD_BIN -> ArchiveListResult(
                entries = listPayloadBinInternal(file),
                formatLabel = format.displayName,
            )
            ArchiveFormat.WIM -> {
                if (NativeArchiveBridge.available) {
                    inspectWithNative7z(file, password, codepage)
                        ?: ArchiveListResult(entries = listWimInternal(file), formatLabel = format.displayName)
                } else {
                    ArchiveListResult(entries = listWimInternal(file), formatLabel = format.displayName)
                }
            }
            ArchiveFormat.UNKNOWN -> throw IllegalArgumentException("Unsupported archive format")
        }
    }

    suspend fun extractArchive(
        archivePath: String,
        destDir: String,
        singleEntryName: String? = null,
        selectedEntries: Set<String>? = null,
        isCancelled: () -> Boolean = { false },
        onDetailedProgress: ((OperationProgress) -> Unit)? = null,
        onProgress: (Int, Int, String) -> Unit = { _, _, _ -> },
        password: String? = null,
        charsetName: String = "UTF-8",
    ): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            checkNotCancelled(isCancelled)
            val file = File(archivePath)
            if (!file.exists() || !file.isFile) {
                throw IllegalArgumentException("Archive not found: $archivePath")
            }
            val dest = File(destDir)
            if (!dest.exists() && !dest.mkdirs()) {
                throw IllegalStateException("Cannot create destination folder: $destDir")
            }
            if (selectedEntries != null && selectedEntries.isEmpty()) {
                return@runCatching 0
            }

            val codepage = codepageForCharset(charsetName)
            val combinedProgress = throttleOperationProgress { progress ->
                onDetailedProgress?.invoke(progress)
                onProgress(progress.current, progress.total, progress.currentFileName)
            }

            val magicFormat = detectFormatByMagic(file)
            val format = magicFormat ?: detectFormatByExtension(file)
            if (format == ArchiveFormat.UNKNOWN) {
                if (NativeArchiveBridge.available) {
                    return@runCatching extractWithNative7z(
                        file = file,
                        destDir = dest,
                        singleEntryName = singleEntryName,
                        selectedEntries = selectedEntries,
                        password = password,
                        codepage = codepage,
                        isCancelled = isCancelled,
                        onProgress = combinedProgress,
                    )
                }
                throw IllegalArgumentException("Unsupported or unrecognized archive format")
            }

            val primaryAttempt = runCatching {
                extractArchiveForFormat(
                    file = file,
                    format = format,
                    dest = dest,
                    singleEntryName = singleEntryName,
                    selectedEntries = selectedEntries,
                    password = password,
                    charsetName = charsetName,
                    codepage = codepage,
                    isCancelled = isCancelled,
                    onProgress = combinedProgress,
                )
            }
            if (primaryAttempt.isSuccess) {
                return@runCatching primaryAttempt.getOrThrow()
            }
            val primaryErr = primaryAttempt.exceptionOrNull()!!
            if (primaryErr is CancellationException ||
                primaryErr is SecurityException ||
                primaryErr is ArchivePasswordRequiredException
            ) {
                throw primaryErr
            }

            if (magicFormat != null && magicFormat != format) {
                val magicAttempt = runCatching {
                    extractArchiveForFormat(
                        file = file,
                        format = magicFormat,
                        dest = dest,
                        singleEntryName = singleEntryName,
                        selectedEntries = selectedEntries,
                        password = password,
                        charsetName = charsetName,
                        codepage = codepage,
                        isCancelled = isCancelled,
                        onProgress = combinedProgress,
                    )
                }
                if (magicAttempt.isSuccess) {
                    return@runCatching magicAttempt.getOrThrow()
                }
                val magicErr = magicAttempt.exceptionOrNull()
                if (magicErr is CancellationException ||
                    magicErr is SecurityException ||
                    magicErr is ArchivePasswordRequiredException
                ) {
                    throw magicErr
                }
            }

            if (NativeArchiveBridge.available &&
                format != ArchiveFormat.UDF &&
                format != ArchiveFormat.RAR &&
                format != ArchiveFormat.CAB &&
                format != ArchiveFormat.PAYLOAD_BIN
            ) {
                val nativeAttempt = runCatching {
                    extractWithNative7z(
                        file = file,
                        destDir = dest,
                        singleEntryName = singleEntryName,
                        selectedEntries = selectedEntries,
                        password = password,
                        codepage = codepage,
                        isCancelled = isCancelled,
                        onProgress = combinedProgress,
                    )
                }
                if (nativeAttempt.isSuccess) {
                    return@runCatching nativeAttempt.getOrThrow()
                }
                val nativeErr = nativeAttempt.exceptionOrNull()
                if (nativeErr is CancellationException ||
                    nativeErr is SecurityException ||
                    nativeErr is ArchivePasswordRequiredException
                ) {
                    throw nativeErr
                }
            }
            throw primaryErr
        }
    }

    private suspend fun extractArchiveForFormat(
        file: File,
        format: ArchiveFormat,
        dest: File,
        singleEntryName: String?,
        selectedEntries: Set<String>?,
        password: String?,
        charsetName: String,
        codepage: Int,
        isCancelled: () -> Boolean,
        onProgress: (OperationProgress) -> Unit,
    ): Int {
        return when (format) {
            ArchiveFormat.ZIP -> {
                if (!password.isNullOrEmpty() && NativeArchiveBridge.available) {
                    extractWithNative7z(
                        file = file,
                        destDir = dest,
                        singleEntryName = singleEntryName,
                        selectedEntries = selectedEntries,
                        password = password,
                        codepage = codepage,
                        isCancelled = isCancelled,
                        onProgress = onProgress,
                    )
                } else {
                    val attempt = runCatching {
                        extractZipInternal(
                            file = file,
                            destDir = dest,
                            singleEntryName = singleEntryName,
                            selectedEntries = selectedEntries,
                            charsetName = charsetName,
                            isCancelled = isCancelled,
                            onProgress = onProgress,
                        )
                    }
                    if (attempt.isSuccess) {
                        attempt.getOrThrow()
                    } else {
                        val err = attempt.exceptionOrNull()!!
                        if (err is CancellationException || err is SecurityException) throw err
                        if (NativeArchiveBridge.available) {
                            extractWithNative7z(
                                file = file,
                                destDir = dest,
                                singleEntryName = singleEntryName,
                                selectedEntries = selectedEntries,
                                password = password,
                                codepage = codepage,
                                isCancelled = isCancelled,
                                onProgress = onProgress,
                            )
                        } else {
                            if (err is ArchivePasswordRequiredException) throw err
                            if (isPasswordError(err)) {
                                throw ArchivePasswordRequiredException(
                                    file.absolutePath,
                                    wrongPassword = !password.isNullOrEmpty(),
                                )
                            }
                            throw err
                        }
                    }
                }
            }
            ArchiveFormat.SEVEN_Z -> {
                if (NativeArchiveBridge.available) {
                    val nativeAttempt = runCatching {
                        extractWithNative7z(
                            file = file,
                            destDir = dest,
                            singleEntryName = singleEntryName,
                            selectedEntries = selectedEntries,
                            password = password,
                            codepage = codepage,
                            isCancelled = isCancelled,
                            onProgress = onProgress,
                        )
                    }
                    if (nativeAttempt.isSuccess) {
                        return nativeAttempt.getOrThrow()
                    }
                    val nativeErr = nativeAttempt.exceptionOrNull()!!
                    if (nativeErr is CancellationException ||
                        nativeErr is SecurityException ||
                        nativeErr is ArchivePasswordRequiredException
                    ) {
                        throw nativeErr
                    }
                    extractSevenZInternal(file, dest, singleEntryName, selectedEntries, isCancelled, onProgress)
                } else {
                    extractSevenZInternal(file, dest, singleEntryName, selectedEntries, isCancelled, onProgress)
                }
            }
            ArchiveFormat.TAR,
            ArchiveFormat.TAR_GZ,
            ArchiveFormat.TAR_BZ2,
            ArchiveFormat.TAR_XZ,
            ArchiveFormat.TAR_LZMA,
            ArchiveFormat.TAR_LZ4,
            ArchiveFormat.TAR_ZST -> {
                extractTarInternal(file, format, dest, singleEntryName, selectedEntries, isCancelled, onProgress)
            }
            ArchiveFormat.GZIP,
            ArchiveFormat.BZIP2,
            ArchiveFormat.XZ,
            ArchiveFormat.LZMA,
            ArchiveFormat.LZ4,
            ArchiveFormat.ZSTD -> {
                extractSingleStreamInternal(file, format, dest, isCancelled, onProgress)
            }
            ArchiveFormat.CPIO -> {
                extractCpioInternal(file, dest, singleEntryName, selectedEntries, isCancelled, onProgress)
            }
            ArchiveFormat.ISO -> {
                val attempt = runCatching {
                    extractIsoInternal(file, dest, singleEntryName, selectedEntries, isCancelled, onProgress)
                }
                if (attempt.isSuccess && attempt.getOrThrow() > 0) {
                    attempt.getOrThrow()
                } else {
                    val err = attempt.exceptionOrNull()
                    if (err is CancellationException || err is SecurityException) throw err
                    if (NativeArchiveBridge.available) {
                        extractWithNative7z(
                            file = file,
                            destDir = dest,
                            singleEntryName = singleEntryName,
                            selectedEntries = selectedEntries,
                            password = password,
                            codepage = codepage,
                            isCancelled = isCancelled,
                            onProgress = onProgress,
                        )
                    } else {
                        attempt.getOrThrow()
                    }
                }
            }
            ArchiveFormat.UDF,
            ArchiveFormat.RAR,
            ArchiveFormat.CAB -> {
                if (!NativeArchiveBridge.available) {
                    throw UnsupportedOperationException("Native archive library unavailable for ${format.displayName}")
                }
                extractWithNative7z(
                    file = file,
                    destDir = dest,
                    singleEntryName = singleEntryName,
                    selectedEntries = selectedEntries,
                    password = password,
                    codepage = codepage,
                    isCancelled = isCancelled,
                    onProgress = onProgress,
                )
            }
            ArchiveFormat.PAYLOAD_BIN -> {
                extractPayloadBinInternal(file, dest, singleEntryName, selectedEntries, isCancelled, onProgress)
            }
            ArchiveFormat.WIM -> {
                if (NativeArchiveBridge.available) {
                    extractWithNative7z(
                        file = file,
                        destDir = dest,
                        singleEntryName = singleEntryName,
                        selectedEntries = selectedEntries,
                        password = password,
                        codepage = codepage,
                        isCancelled = isCancelled,
                        onProgress = onProgress,
                    )
                } else {
                    extractWimInternal(file, dest, singleEntryName, selectedEntries, isCancelled, onProgress)
                }
            }
            ArchiveFormat.UNKNOWN -> throw IllegalArgumentException("Unsupported archive format")
        }
    }

    suspend fun extractArchive(
        archiveFile: File,
        destDir: File,
        singleEntryName: String? = null,
        selectedEntries: Set<String>? = null,
        isCancelled: () -> Boolean = { false },
        onProgress: (OperationProgress) -> Unit = {},
        password: String? = null,
        charsetName: String = "UTF-8",
    ): Result<Int> {
        return extractArchive(
            archivePath = archiveFile.absolutePath,
            destDir = destDir.absolutePath,
            singleEntryName = singleEntryName,
            selectedEntries = selectedEntries,
            isCancelled = isCancelled,
            onDetailedProgress = onProgress,
            password = password,
            charsetName = charsetName,
        )
    }

    suspend fun compressWithOptions(
        sources: List<File>,
        destFile: File,
        options: CompressOptions = CompressOptions(),
        isCancelled: () -> Boolean = { false },
        onProgress: (OperationProgress) -> Unit = {},
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            checkNotCancelled(isCancelled)
            if (sources.isEmpty()) {
                throw IllegalArgumentException("No files selected for compression")
            }

            if (!NativeArchiveBridge.available) {
                return@runCatching when (options.format) {
                    CompressFormat.ZIP -> {
                        if (options.password.isNotEmpty()) {
                            throw UnsupportedOperationException(
                                "Encrypted ZIP compression requires native archive library",
                            )
                        }
                        compressToZip(sources, destFile, isCancelled, onProgress).getOrThrow()
                    }
                    CompressFormat.TAR_GZ -> {
                        compressToTarGz(sources, destFile, isCancelled, onProgress).getOrThrow()
                    }
                    else -> throw UnsupportedOperationException(
                        "Native archive library unavailable for ${options.format.displayName} compression",
                    )
                }
            }

            destFile.parentFile?.mkdirs()
            val tempDest = makeTempOutputFile(destFile)
            val tempCanonical = tempDest.canonicalPath
            try {
                val workItems = ArrayList<Pair<File, String>>()
                for (src in sources) {
                    checkNotCancelled(isCancelled)
                    if (!src.exists()) continue
                    collectArchiveItems(src, src.name, tempCanonical, workItems)
                }
                if (workItems.isEmpty()) {
                    throw IllegalArgumentException("No readable files found to compress")
                }

                val totalItems = workItems.size.coerceAtLeast(1)
                val totalInputBytes = workItems.sumOf { (f, _) ->
                    if (f.isDirectory) 0L else f.length().coerceAtLeast(0L)
                }
                val sourcePaths = Array(workItems.size) { workItems[it].first.absolutePath }
                val entryNames = Array(workItems.size) { workItems[it].second.trimEnd('/') }

                val effectiveThreads = if (options.threads > 0) {
                    options.threads.coerceIn(1, 32)
                } else {
                    Runtime.getRuntime().availableProcessors().coerceIn(1, 16)
                }
                val effectiveLevel = options.level.coerceIn(0, 9)
                val effectiveMethod = options.method.trim().ifEmpty { null }
                val effectivePassword = if (options.format.supportsPassword && options.password.isNotEmpty()) {
                    options.password
                } else {
                    null
                }
                val effectiveEncryptHeaders = options.format == CompressFormat.SEVEN_Z &&
                    effectivePassword != null &&
                    options.encryptHeaders

                when (options.format) {
                    CompressFormat.SEVEN_Z,
                    CompressFormat.ZIP,
                    CompressFormat.TAR,
                    CompressFormat.WIM -> {
                        val nativeFormat = when (options.format) {
                            CompressFormat.SEVEN_Z -> "7z"
                            CompressFormat.ZIP -> "zip"
                            CompressFormat.TAR -> "tar"
                            CompressFormat.WIM -> "wim"
                            else -> error("Unreachable")
                        }
                        compressSingleStageNative(
                            nativeFormat = nativeFormat,
                            displayFormat = options.format.displayName,
                            destFile = tempDest,
                            displayName = destFile.name,
                            sourcePaths = sourcePaths,
                            entryNames = entryNames,
                            totalItems = totalItems,
                            totalInputBytes = totalInputBytes,
                            level = if (options.format.supportsLevel) effectiveLevel else 0,
                            threads = if (options.format.supportsThreads) effectiveThreads else 1,
                            method = if (options.format.methods.isNotEmpty()) effectiveMethod else null,
                            solid = options.format.supportsSolid && options.solid,
                            password = effectivePassword,
                            encryptHeaders = effectiveEncryptHeaders,
                            isCancelled = isCancelled,
                            onProgress = onProgress,
                        )
                    }
                    CompressFormat.TAR_GZ,
                    CompressFormat.TAR_BZ2,
                    CompressFormat.TAR_XZ -> {
                        val stage2Format = when (options.format) {
                            CompressFormat.TAR_GZ -> "gzip"
                            CompressFormat.TAR_BZ2 -> "bzip2"
                            CompressFormat.TAR_XZ -> "xz"
                            else -> error("Unreachable")
                        }
                        compressTarThenStreamNative(
                            stage2Format = stage2Format,
                            displayFormat = options.format.displayName,
                            destFile = tempDest,
                            displayName = destFile.name,
                            sourcePaths = sourcePaths,
                            entryNames = entryNames,
                            totalItems = totalItems,
                            totalInputBytes = totalInputBytes,
                            level = effectiveLevel,
                            threads = if (options.format.supportsThreads) effectiveThreads else 1,
                            isCancelled = isCancelled,
                            onProgress = onProgress,
                        )
                    }
                }
                commitTempOutputFile(tempDest, destFile)
            } catch (t: Throwable) {
                runCatching { tempDest.delete() }
                throw t
            }
        }
    }

    private fun compressSingleStageNative(
        nativeFormat: String,
        displayFormat: String,
        destFile: File,
        displayName: String,
        sourcePaths: Array<String>,
        entryNames: Array<String>,
        totalItems: Int,
        totalInputBytes: Long,
        level: Int,
        threads: Int,
        method: String?,
        solid: Boolean,
        password: String?,
        encryptHeaders: Boolean,
        isCancelled: () -> Boolean,
        onProgress: (OperationProgress) -> Unit,
    ) {
        val tracker = TransferSpeedTracker()
        val throttledProgress = throttleOperationProgress(onProgress)
        var lastBytesDone = 0L
        var lastTotalBytes = totalInputBytes

        onProgress(
            OperationProgress(
                label = "compress",
                current = 0,
                total = totalItems,
                currentFileName = displayName,
                bytesProcessed = 0L,
                totalBytes = totalInputBytes,
                cancellable = true,
            ),
        )

        val callback = object : NativeProgressCallback {
            override fun onProgress(
                bytesDone: Long,
                totalBytes: Long,
                currentIndex: Int,
                totalCount: Int,
                currentName: String,
            ): Boolean {
                if (isCancelled()) return false
                lastBytesDone = bytesDone.coerceAtLeast(0L)
                val effectiveTotal = if (totalBytes > 0L) totalBytes else totalInputBytes
                if (effectiveTotal > 0L) lastTotalBytes = effectiveTotal
                val (speed, eta) = tracker.record(lastBytesDone, lastTotalBytes)
                throttledProgress(
                    OperationProgress(
                        label = "compress",
                        current = currentIndex.coerceIn(0, totalCount.coerceAtLeast(totalItems)),
                        total = totalCount.coerceAtLeast(totalItems),
                        currentFileName = currentName.ifEmpty { displayName },
                        bytesProcessed = lastBytesDone,
                        totalBytes = lastTotalBytes,
                        speedBytesPerSec = speed,
                        etaSeconds = eta,
                        cancellable = true,
                    ),
                )
                return !isCancelled()
            }
        }

        val res = NativeArchiveBridge.native7zCreateArchive(
            format = nativeFormat,
            destPath = destFile.absolutePath,
            sourcePaths = sourcePaths,
            entryNames = entryNames,
            level = level,
            threads = threads,
            method = method,
            solid = solid,
            password = password,
            encryptHeaders = encryptHeaders,
            callback = callback,
        )

        if (res == -5 || isCancelled()) {
            runCatching { destFile.delete() }
            throw CancellationException("Compression cancelled")
        }
        if (res != 0) {
            runCatching { destFile.delete() }
            throw IllegalStateException("Failed to create $displayFormat archive (code=$res)")
        }

        val finalBytes = maxOf(lastBytesDone, lastTotalBytes, totalInputBytes)
        val (finalSpeed, _) = tracker.record(finalBytes, finalBytes)
        onProgress(
            OperationProgress(
                label = "compress",
                current = totalItems,
                total = totalItems,
                currentFileName = displayName,
                bytesProcessed = finalBytes,
                totalBytes = finalBytes,
                speedBytesPerSec = finalSpeed,
                etaSeconds = 0L,
                cancellable = true,
            ),
        )
    }

    private fun compressTarThenStreamNative(
        stage2Format: String,
        displayFormat: String,
        destFile: File,
        displayName: String,
        sourcePaths: Array<String>,
        entryNames: Array<String>,
        totalItems: Int,
        totalInputBytes: Long,
        level: Int,
        threads: Int,
        isCancelled: () -> Boolean,
        onProgress: (OperationProgress) -> Unit,
    ) {
        val tempDir = destFile.parentFile?.takeIf { it.exists() || it.mkdirs() }
        val tempTar = File.createTempFile(".avium_tar_", ".tar", tempDir)
        val displayTotalBytes = totalInputBytes.coerceAtLeast(1000L)
        val throttledProgress = throttleOperationProgress(onProgress)

        try {
            onProgress(
                OperationProgress(
                    label = "compress",
                    current = 0,
                    total = totalItems,
                    currentFileName = displayName,
                    bytesProcessed = 0L,
                    totalBytes = displayTotalBytes,
                    cancellable = true,
                ),
            )

            // Phase 1 (0% - 25%): pack files into temporary .tar
            val phase1Tracker = TransferSpeedTracker()
            val phase1Cb = object : NativeProgressCallback {
                override fun onProgress(
                    bytesDone: Long,
                    totalBytes: Long,
                    currentIndex: Int,
                    totalCount: Int,
                    currentName: String,
                ): Boolean {
                    if (isCancelled()) return false
                    val p1Total = if (totalBytes > 0L) totalBytes else totalInputBytes
                    val p1Done = bytesDone.coerceAtLeast(0L)
                    val fraction = if (p1Total > 0L) {
                        (p1Done.toDouble() / p1Total.toDouble()).coerceIn(0.0, 1.0)
                    } else if (totalCount > 0) {
                        (currentIndex.toDouble() / totalCount.toDouble()).coerceIn(0.0, 1.0)
                    } else {
                        0.0
                    }
                    val mappedBytes = (fraction * 0.25 * displayTotalBytes.toDouble()).toLong()
                    val (speed, _) = phase1Tracker.record(p1Done, p1Total)
                    throttledProgress(
                        OperationProgress(
                            label = "compress",
                            current = currentIndex.coerceIn(0, totalCount.coerceAtLeast(totalItems)),
                            total = totalCount.coerceAtLeast(totalItems),
                            currentFileName = currentName.ifEmpty { displayName },
                            bytesProcessed = mappedBytes,
                            totalBytes = displayTotalBytes,
                            speedBytesPerSec = speed,
                            etaSeconds = -1L,
                            cancellable = true,
                        ),
                    )
                    return !isCancelled()
                }
            }

            val tarRes = NativeArchiveBridge.native7zCreateArchive(
                format = "tar",
                destPath = tempTar.absolutePath,
                sourcePaths = sourcePaths,
                entryNames = entryNames,
                level = 0,
                threads = 1,
                method = null,
                solid = false,
                password = null,
                encryptHeaders = false,
                callback = phase1Cb,
            )

            if (tarRes == -5 || isCancelled()) {
                throw CancellationException("Compression cancelled")
            }
            if (tarRes != 0) {
                throw IllegalStateException("Failed to create intermediate TAR archive (code=$tarRes)")
            }

            // Phase 2 (25% - 100%): compress temporary .tar -> .tar.gz / .tar.bz2 / .tar.xz
            val tarSize = tempTar.length().coerceAtLeast(1L)
            val innerTarName = displayName
                .replace(Regex("""\.(gz|bz2|xz)$""", RegexOption.IGNORE_CASE), "")
                .let { if (it.endsWith(".tar", ignoreCase = true)) it else "$it.tar" }

            val phase2Tracker = TransferSpeedTracker()
            val phase2Cb = object : NativeProgressCallback {
                override fun onProgress(
                    bytesDone: Long,
                    totalBytes: Long,
                    currentIndex: Int,
                    totalCount: Int,
                    currentName: String,
                ): Boolean {
                    if (isCancelled()) return false
                    val p2Total = if (totalBytes > 0L) totalBytes else tarSize
                    val p2Done = bytesDone.coerceAtLeast(0L)
                    val fraction = (p2Done.toDouble() / p2Total.toDouble()).coerceIn(0.0, 1.0)
                    val mappedBytes = ((0.25 + fraction * 0.75) * displayTotalBytes.toDouble()).toLong()
                    val (speed, eta) = phase2Tracker.record(p2Done, p2Total)
                    throttledProgress(
                        OperationProgress(
                            label = "compress",
                            current = totalItems,
                            total = totalItems,
                            currentFileName = displayName,
                            bytesProcessed = mappedBytes,
                            totalBytes = displayTotalBytes,
                            speedBytesPerSec = speed,
                            etaSeconds = eta,
                            cancellable = true,
                        ),
                    )
                    return !isCancelled()
                }
            }

            val streamRes = NativeArchiveBridge.native7zCreateArchive(
                format = stage2Format,
                destPath = destFile.absolutePath,
                sourcePaths = arrayOf(tempTar.absolutePath),
                entryNames = arrayOf(innerTarName),
                level = level,
                threads = threads,
                method = null,
                solid = false,
                password = null,
                encryptHeaders = false,
                callback = phase2Cb,
            )

            if (streamRes == -5 || isCancelled()) {
                runCatching { destFile.delete() }
                throw CancellationException("Compression cancelled")
            }
            if (streamRes != 0) {
                runCatching { destFile.delete() }
                throw IllegalStateException("Failed to create $displayFormat archive (code=$streamRes)")
            }

            val (finalSpeed, _) = phase2Tracker.record(tarSize, tarSize)
            onProgress(
                OperationProgress(
                    label = "compress",
                    current = totalItems,
                    total = totalItems,
                    currentFileName = displayName,
                    bytesProcessed = displayTotalBytes,
                    totalBytes = displayTotalBytes,
                    speedBytesPerSec = finalSpeed,
                    etaSeconds = 0L,
                    cancellable = true,
                ),
            )
        } finally {
            runCatching { tempTar.delete() }
        }
    }

    suspend fun compressToZip(
        sources: List<File>,
        destZip: File,
        isCancelled: () -> Boolean = { false },
        onProgress: (OperationProgress) -> Unit = {},
    ): Result<File> {
        return compressToZip(
            sourcePaths = sources.map { it.absolutePath },
            outputZipPath = destZip.absolutePath,
            isCancelled = isCancelled,
            onProgress = onProgress,
        )
    }

    suspend fun compressToTarGz(
        sources: List<File>,
        destTarGz: File,
        isCancelled: () -> Boolean = { false },
        onProgress: (OperationProgress) -> Unit = {},
    ): Result<File> {
        return compressToTarGz(
            sourcePaths = sources.map { it.absolutePath },
            destPath = destTarGz.absolutePath,
            isCancelled = isCancelled,
            onDetailedProgress = onProgress,
        )
    }

    suspend fun extractSelectedEntries(
        archiveFile: File,
        entryPaths: Set<String>,
        destDir: File,
        isCancelled: () -> Boolean = { false },
        onProgress: (OperationProgress) -> Unit = {},
        password: String? = null,
        charsetName: String = "UTF-8",
    ): Result<Int> {
        return extractArchive(
            archivePath = archiveFile.absolutePath,
            destDir = destDir.absolutePath,
            singleEntryName = null,
            selectedEntries = entryPaths,
            isCancelled = isCancelled,
            onDetailedProgress = onProgress,
            password = password,
            charsetName = charsetName,
        )
    }

    suspend fun listZipEntries(
        zipPath: String,
        password: String? = null,
        charsetName: String = "UTF-8",
    ): Result<List<ZipEntryItem>> {
        return listArchiveEntries(zipPath, password = password, charsetName = charsetName).map { it.second }
    }

    suspend fun extractZip(
        zipPath: String,
        destDirPath: String,
        isCancelled: () -> Boolean = { false },
        onProgress: (OperationProgress) -> Unit = {},
        password: String? = null,
        charsetName: String = "UTF-8",
    ): Result<Int> {
        return extractArchive(
            archivePath = zipPath,
            destDir = destDirPath,
            singleEntryName = null,
            selectedEntries = null,
            isCancelled = isCancelled,
            onDetailedProgress = onProgress,
            password = password,
            charsetName = charsetName,
        )
    }

    suspend fun compressToZip(
        sourcePaths: List<String>,
        outputZipPath: String,
        isCancelled: () -> Boolean = { false },
        onProgress: (OperationProgress) -> Unit = {},
    ): Result<File> = withContext(Dispatchers.IO) {
        val outputFile = File(outputZipPath)
        outputFile.parentFile?.mkdirs()
        val tempFile = makeTempOutputFile(outputFile)
        runCatching {
            checkNotCancelled(isCancelled)
            val tempCanonical = tempFile.canonicalPath
            val workItems = ArrayList<Pair<File, String>>()

            for (srcPath in sourcePaths) {
                checkNotCancelled(isCancelled)
                val src = File(srcPath)
                if (!src.exists()) continue
                collectArchiveItems(src, src.name, tempCanonical, workItems)
            }
            if (workItems.isEmpty()) {
                throw IllegalArgumentException("No readable files found to compress")
            }

            val total = workItems.size.coerceAtLeast(1)
            val totalBytes = workItems.sumOf { (f, _) -> if (f.isDirectory) 0L else f.length().coerceAtLeast(0L) }
            val buffer = ByteArray(IO_BUFFER_SIZE)
            val tracker = TransferSpeedTracker()
            val throttledProgress = throttleOperationProgress(onProgress)
            var bytesProcessed = 0L

            ZipOutputStream(BufferedOutputStream(FileOutputStream(tempFile))).use { zos ->
                for ((index, pair) in workItems.withIndex()) {
                    checkNotCancelled(isCancelled)
                    val (file, entryName) = pair
                    val (speed, eta) = tracker.record(bytesProcessed, totalBytes)
                    throttledProgress(
                        OperationProgress(
                            label = "compress",
                            current = index,
                            total = total,
                            currentFileName = file.name,
                            bytesProcessed = bytesProcessed,
                            totalBytes = totalBytes,
                            speedBytesPerSec = speed,
                            etaSeconds = eta,
                            cancellable = true,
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
                            copyStreamWithProgress(bis, zos, buffer, isCancelled) { delta ->
                                bytesProcessed += delta
                                val (curSpeed, curEta) = tracker.record(bytesProcessed, totalBytes)
                                throttledProgress(
                                    OperationProgress(
                                        label = "compress",
                                        current = index,
                                        total = total,
                                        currentFileName = file.name,
                                        bytesProcessed = bytesProcessed,
                                        totalBytes = totalBytes,
                                        speedBytesPerSec = curSpeed,
                                        etaSeconds = curEta,
                                        cancellable = true,
                                    ),
                                )
                            }
                        }
                        zos.closeEntry()
                    }
                }
            }
            val committed = commitTempOutputFile(tempFile, outputFile)
            val (finalSpeed, _) = tracker.record(totalBytes, totalBytes)
            onProgress(
                OperationProgress(
                    label = "compress",
                    current = total,
                    total = total,
                    currentFileName = committed.name,
                    bytesProcessed = totalBytes,
                    totalBytes = totalBytes,
                    speedBytesPerSec = finalSpeed,
                    etaSeconds = 0L,
                    cancellable = true,
                ),
            )
            committed
        }.onFailure {
            runCatching { tempFile.delete() }
        }
    }

    suspend fun compressToTarGz(
        sourcePaths: List<String>,
        destPath: String,
        isCancelled: () -> Boolean = { false },
        onDetailedProgress: ((OperationProgress) -> Unit)? = null,
        onProgress: (Int, Int, String) -> Unit = { _, _, _ -> },
    ): Result<File> = withContext(Dispatchers.IO) {
        val outputFile = File(destPath)
        outputFile.parentFile?.mkdirs()
        val tempFile = makeTempOutputFile(outputFile)
        runCatching {
            checkNotCancelled(isCancelled)
            val tempCanonical = tempFile.canonicalPath
            val workItems = ArrayList<Pair<File, String>>()

            for (srcPath in sourcePaths) {
                checkNotCancelled(isCancelled)
                val src = File(srcPath)
                if (!src.exists()) continue
                collectArchiveItems(src, src.name, tempCanonical, workItems)
            }
            if (workItems.isEmpty()) {
                throw IllegalArgumentException("No readable files found to compress")
            }

            val total = workItems.size.coerceAtLeast(1)
            val totalBytes = workItems.sumOf { (f, _) -> if (f.isDirectory) 0L else f.length().coerceAtLeast(0L) }
            val buffer = ByteArray(IO_BUFFER_SIZE)
            val tracker = TransferSpeedTracker()
            val throttledOp = throttleOperationProgress { progress ->
                onDetailedProgress?.invoke(progress)
                onProgress(progress.current, progress.total, progress.currentFileName)
            }
            var bytesProcessed = 0L

            FileOutputStream(tempFile).use { fos ->
                BufferedOutputStream(fos).use { bos ->
                    GzipCompressorOutputStream(bos).use { gzos ->
                        TarArchiveOutputStream(gzos).use { taos ->
                            taos.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
                            taos.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX)

                            for ((index, pair) in workItems.withIndex()) {
                                checkNotCancelled(isCancelled)
                                val (file, entryName) = pair
                                val (speed, eta) = tracker.record(bytesProcessed, totalBytes)
                                throttledOp(
                                    OperationProgress(
                                        label = "compress",
                                        current = index,
                                        total = total,
                                        currentFileName = file.name,
                                        bytesProcessed = bytesProcessed,
                                        totalBytes = totalBytes,
                                        speedBytesPerSec = speed,
                                        etaSeconds = eta,
                                        cancellable = true,
                                    ),
                                )
                                val tarName = if (file.isDirectory && !entryName.endsWith("/")) {
                                    "$entryName/"
                                } else {
                                    entryName
                                }
                                val entry = TarArchiveEntry(file, tarName)
                                taos.putArchiveEntry(entry)
                                if (!file.isDirectory) {
                                    BufferedInputStream(FileInputStream(file)).use { bis ->
                                        copyStreamWithProgress(bis, taos, buffer, isCancelled) { delta ->
                                            bytesProcessed += delta
                                            val (curSpeed, curEta) = tracker.record(bytesProcessed, totalBytes)
                                            throttledOp(
                                                OperationProgress(
                                                    label = "compress",
                                                    current = index,
                                                    total = total,
                                                    currentFileName = file.name,
                                                    bytesProcessed = bytesProcessed,
                                                    totalBytes = totalBytes,
                                                    speedBytesPerSec = curSpeed,
                                                    etaSeconds = curEta,
                                                    cancellable = true,
                                                ),
                                            )
                                        }
                                    }
                                }
                                taos.closeArchiveEntry()
                            }
                            taos.finish()
                        }
                    }
                }
            }

            val committed = commitTempOutputFile(tempFile, outputFile)
            val (finalSpeed, _) = tracker.record(totalBytes, totalBytes)
            val finalProgress = OperationProgress(
                label = "compress",
                current = total,
                total = total,
                currentFileName = committed.name,
                bytesProcessed = totalBytes,
                totalBytes = totalBytes,
                speedBytesPerSec = finalSpeed,
                etaSeconds = 0L,
                cancellable = true,
            )
            onDetailedProgress?.invoke(finalProgress)
            onProgress(total, total, committed.name)
            committed
        }.onFailure {
            runCatching { tempFile.delete() }
        }
    }

    // =========================================================================
    // ZIP / APK / JAR / APEX
    // =========================================================================

    private suspend fun listZipInternal(file: File, charsetName: String = "UTF-8"): List<ZipEntryItem> {
        val entries = ArrayList<ZipEntryItem>()
        ZipFile(file, resolveCharset(charsetName)).use { zip ->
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
        selectedEntries: Set<String>?,
        charsetName: String = "UTF-8",
        isCancelled: () -> Boolean,
        onProgress: (OperationProgress) -> Unit,
    ): Int {
        val buffer = ByteArray(IO_BUFFER_SIZE)
        val destCanonical = destDir.canonicalPath
        var extracted = 0
        val tracker = TransferSpeedTracker()
        ZipFile(file, resolveCharset(charsetName)).use { zip ->
            val targetEntries = ArrayList<ZipEntry>()
            val enumEntries = zip.entries()
            while (enumEntries.hasMoreElements()) {
                checkNotCancelled(isCancelled)
                val entry = enumEntries.nextElement()
                if (matchesTargets(entry.name, singleEntryName, selectedEntries)) {
                    if (!entry.isDirectory && entry.method == 99) {
                        throw ZipException("encrypted AES entry: ${entry.name}")
                    }
                    targetEntries.add(entry)
                }
            }
            val total = targetEntries.size.coerceAtLeast(1)
            val totalBytes = targetEntries.sumOf { e ->
                if (e.isDirectory) 0L else e.size.coerceAtLeast(0L)
            }
            var bytesProcessed = 0L

            for ((index, entry) in targetEntries.withIndex()) {
                checkNotCancelled(isCancelled)
                val outFile = guardDestFile(destDir, entry.name, destCanonical)
                val shortName = entry.name.trimEnd('/').substringAfterLast('/')
                val (speed, eta) = tracker.record(bytesProcessed, totalBytes)
                onProgress(
                    OperationProgress(
                        label = "extract",
                        current = index,
                        total = total,
                        currentFileName = shortName,
                        bytesProcessed = bytesProcessed,
                        totalBytes = totalBytes,
                        speedBytesPerSec = speed,
                        etaSeconds = eta,
                        cancellable = true,
                    ),
                )
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    try {
                        zip.getInputStream(entry).use { input ->
                            BufferedOutputStream(FileOutputStream(outFile)).use { output ->
                                copyStreamWithProgress(input, output, buffer, isCancelled) { delta ->
                                    bytesProcessed += delta
                                    val (curSpeed, curEta) = tracker.record(bytesProcessed, totalBytes)
                                    onProgress(
                                        OperationProgress(
                                            label = "extract",
                                            current = index,
                                            total = total,
                                            currentFileName = shortName,
                                            bytesProcessed = bytesProcessed,
                                            totalBytes = totalBytes,
                                            speedBytesPerSec = curSpeed,
                                            etaSeconds = curEta,
                                            cancellable = true,
                                        ),
                                    )
                                }
                                output.flush()
                            }
                        }
                    } catch (e: Throwable) {
                        if (e is CancellationException) {
                            runCatching { outFile.delete() }
                        }
                        throw e
                    }
                    if (entry.time > 0L) outFile.setLastModified(entry.time)
                }
                extracted++
            }
            val finalBytes = maxOf(bytesProcessed, totalBytes)
            val (finalSpeed, _) = tracker.record(finalBytes, finalBytes)
            onProgress(
                OperationProgress(
                    label = "extract",
                    current = total,
                    total = total,
                    currentFileName = "",
                    bytesProcessed = finalBytes,
                    totalBytes = finalBytes,
                    speedBytesPerSec = finalSpeed,
                    etaSeconds = 0L,
                    cancellable = true,
                ),
            )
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
        selectedEntries: Set<String>?,
        isCancelled: () -> Boolean,
        onProgress: (OperationProgress) -> Unit,
    ): Int {
        val buffer = ByteArray(IO_BUFFER_SIZE)
        val destCanonical = destDir.canonicalPath
        var extracted = 0
        val tracker = TransferSpeedTracker()
        SevenZFile(file).use { sz ->
            var total = 0
            var totalBytes = 0L
            for (entry in sz.entries) {
                val name = entry.name ?: continue
                if (matchesTargets(name, singleEntryName, selectedEntries)) {
                    total++
                    if (!entry.isDirectory) {
                        totalBytes += entry.size.coerceAtLeast(0L)
                    }
                }
            }
            val safeTotal = total.coerceAtLeast(1)
            var bytesProcessed = 0L
            var index = 0

            while (true) {
                checkNotCancelled(isCancelled)
                val entry = sz.nextEntry ?: break
                val name = entry.name ?: continue
                if (!matchesTargets(name, singleEntryName, selectedEntries)) continue
                val outFile = guardDestFile(destDir, name, destCanonical)
                val shortName = name.trimEnd('/').substringAfterLast('/')
                val (speed, eta) = tracker.record(bytesProcessed, totalBytes)
                onProgress(
                    OperationProgress(
                        label = "extract",
                        current = index,
                        total = safeTotal,
                        currentFileName = shortName,
                        bytesProcessed = bytesProcessed,
                        totalBytes = totalBytes,
                        speedBytesPerSec = speed,
                        etaSeconds = eta,
                        cancellable = true,
                    ),
                )
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    try {
                        BufferedOutputStream(FileOutputStream(outFile)).use { out ->
                            var remaining = entry.size
                            while (remaining > 0L) {
                                checkNotCancelled(isCancelled)
                                val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                                val read = sz.read(buffer, 0, toRead)
                                if (read <= 0) break
                                out.write(buffer, 0, read)
                                remaining -= read
                                bytesProcessed += read
                                val (curSpeed, curEta) = tracker.record(bytesProcessed, totalBytes)
                                onProgress(
                                    OperationProgress(
                                        label = "extract",
                                        current = index,
                                        total = safeTotal,
                                        currentFileName = shortName,
                                        bytesProcessed = bytesProcessed,
                                        totalBytes = totalBytes,
                                        speedBytesPerSec = curSpeed,
                                        etaSeconds = curEta,
                                        cancellable = true,
                                    ),
                                )
                            }
                            out.flush()
                        }
                    } catch (e: Throwable) {
                        if (e is CancellationException) {
                            runCatching { outFile.delete() }
                        }
                        throw e
                    }
                    if (entry.hasLastModifiedDate) {
                        outFile.setLastModified(entry.lastModifiedDate.time)
                    }
                }
                extracted++
                index++
            }
            val finalBytes = maxOf(bytesProcessed, totalBytes)
            val (finalSpeed, _) = tracker.record(finalBytes, finalBytes)
            onProgress(
                OperationProgress(
                    label = "extract",
                    current = safeTotal,
                    total = safeTotal,
                    currentFileName = "",
                    bytesProcessed = finalBytes,
                    totalBytes = finalBytes,
                    speedBytesPerSec = finalSpeed,
                    etaSeconds = 0L,
                    cancellable = true,
                ),
            )
        }
        return extracted
    }

    // =========================================================================
    // TAR & Compressed TAR (.tar, .tar.gz, .tar.bz2, .tar.xz, .tar.lzma, .tar.lz4, .tar.zst)
    // =========================================================================

    private suspend fun listTarInternal(file: File, format: ArchiveFormat): List<ZipEntryItem> {
        val entries = ArrayList<ZipEntryItem>()
        openDecompressedStream(file, format) { stream, _, _ ->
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
        selectedEntries: Set<String>?,
        isCancelled: () -> Boolean,
        onProgress: (OperationProgress) -> Unit,
    ): Int {
        val buffer = ByteArray(IO_BUFFER_SIZE)
        val destCanonical = destDir.canonicalPath
        var extracted = 0
        openDecompressedStream(
            file = file,
            format = format,
            isCancelled = isCancelled,
            onPreDecompressProgress = onProgress,
        ) { stream, getBytesRead, totalSourceBytes ->
            val tracker = TransferSpeedTracker()
            TarArchiveInputStream(stream).use { tis ->
                while (true) {
                    checkNotCancelled(isCancelled)
                    val entry = tis.nextTarEntry ?: break
                    if (!matchesTargets(entry.name, singleEntryName, selectedEntries)) continue
                    val outFile = guardDestFile(destDir, entry.name, destCanonical)
                    val shortName = entry.name.trimEnd('/').substringAfterLast('/')
                    val doneNow = getBytesRead()
                    val (speed, eta) = tracker.record(doneNow, totalSourceBytes)
                    onProgress(
                        OperationProgress(
                            label = "extract",
                            current = extracted,
                            total = 0,
                            currentFileName = shortName,
                            bytesProcessed = doneNow,
                            totalBytes = totalSourceBytes,
                            speedBytesPerSec = speed,
                            etaSeconds = eta,
                            cancellable = true,
                        ),
                    )
                    if (entry.isDirectory) {
                        outFile.mkdirs()
                    } else if (entry.isFile) {
                        outFile.parentFile?.mkdirs()
                        try {
                            BufferedOutputStream(FileOutputStream(outFile)).use { out ->
                                copyStreamWithProgress(tis, out, buffer, isCancelled) { _ ->
                                    val curDone = getBytesRead()
                                    val (curSpeed, curEta) = tracker.record(curDone, totalSourceBytes)
                                    onProgress(
                                        OperationProgress(
                                            label = "extract",
                                            current = extracted,
                                            total = 0,
                                            currentFileName = shortName,
                                            bytesProcessed = curDone,
                                            totalBytes = totalSourceBytes,
                                            speedBytesPerSec = curSpeed,
                                            etaSeconds = curEta,
                                            cancellable = true,
                                        ),
                                    )
                                }
                                out.flush()
                            }
                        } catch (e: Throwable) {
                            if (e is CancellationException) {
                                runCatching { outFile.delete() }
                            }
                            throw e
                        }
                        val mtime = entry.lastModifiedDate?.time ?: 0L
                        if (mtime > 0L) outFile.setLastModified(mtime)
                    }
                    extracted++
                }
            }
            val finalBytes = maxOf(getBytesRead(), totalSourceBytes)
            val (finalSpeed, _) = tracker.record(finalBytes, finalBytes)
            onProgress(
                OperationProgress(
                    label = "extract",
                    current = extracted,
                    total = extracted.coerceAtLeast(1),
                    currentFileName = "",
                    bytesProcessed = finalBytes,
                    totalBytes = finalBytes,
                    speedBytesPerSec = finalSpeed,
                    etaSeconds = 0L,
                    cancellable = true,
                ),
            )
        }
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
        isCancelled: () -> Boolean,
        onProgress: (OperationProgress) -> Unit,
    ): Int {
        val innerName = singleStreamInnerName(file, format)
        val outFile = guardDestFile(destDir, innerName)
        val totalSourceBytes = file.length().coerceAtLeast(0L)
        onProgress(
            OperationProgress(
                label = "extract",
                current = 0,
                total = 1,
                currentFileName = innerName,
                bytesProcessed = 0L,
                totalBytes = totalSourceBytes,
                cancellable = true,
            ),
        )
        if (format == ArchiveFormat.ZSTD && NativeArchiveBridge.available) {
            outFile.parentFile?.mkdirs()
            val tracker = TransferSpeedTracker()
            var cancelledFlag = false
            val cb = object : NativeProgressCallback {
                override fun onProgress(
                    bytesDone: Long,
                    totalBytes: Long,
                    currentIndex: Int,
                    totalCount: Int,
                    currentName: String,
                ): Boolean {
                    if (isCancelled()) {
                        cancelledFlag = true
                        return false
                    }
                    val effectiveTotal = if (totalBytes > 0L) totalBytes else totalSourceBytes
                    val (speed, eta) = tracker.record(bytesDone, effectiveTotal)
                    onProgress(
                        OperationProgress(
                            label = "extract",
                            current = currentIndex,
                            total = totalCount.coerceAtLeast(1),
                            currentFileName = innerName,
                            bytesProcessed = bytesDone,
                            totalBytes = effectiveTotal,
                            speedBytesPerSec = speed,
                            etaSeconds = eta,
                            cancellable = true,
                        ),
                    )
                    return !isCancelled()
                }
            }
            val ok = NativeArchiveBridge.nativeZstdDecompressFileWithProgress(
                file.absolutePath,
                outFile.absolutePath,
                cb,
            )
            if (cancelledFlag || isCancelled()) {
                runCatching { outFile.delete() }
                throw CancellationException("Extraction cancelled")
            }
            if (!ok) {
                runCatching { outFile.delete() }
                throw IllegalStateException("Failed to decompress ZSTD file: ${file.name}")
            }
            val (finalSpeed, _) = tracker.record(totalSourceBytes, totalSourceBytes)
            onProgress(
                OperationProgress(
                    label = "extract",
                    current = 1,
                    total = 1,
                    currentFileName = innerName,
                    bytesProcessed = totalSourceBytes,
                    totalBytes = totalSourceBytes,
                    speedBytesPerSec = finalSpeed,
                    etaSeconds = 0L,
                    cancellable = true,
                ),
            )
            return 1
        }
        val buffer = ByteArray(IO_BUFFER_SIZE)
        val tracker = TransferSpeedTracker()
        try {
            openDecompressedStream(
                file = file,
                format = format,
                isCancelled = isCancelled,
                onPreDecompressProgress = onProgress,
            ) { input, getBytesRead, totalBytes ->
                outFile.parentFile?.mkdirs()
                BufferedOutputStream(FileOutputStream(outFile)).use { out ->
                    copyStreamWithProgress(input, out, buffer, isCancelled) { _ ->
                        val done = getBytesRead()
                        val (speed, eta) = tracker.record(done, totalBytes)
                        onProgress(
                            OperationProgress(
                                label = "extract",
                                current = 0,
                                total = 1,
                                currentFileName = innerName,
                                bytesProcessed = done,
                                totalBytes = totalBytes,
                                speedBytesPerSec = speed,
                                etaSeconds = eta,
                                cancellable = true,
                            ),
                        )
                    }
                    out.flush()
                }
                val finalBytes = maxOf(getBytesRead(), totalBytes)
                val (finalSpeed, _) = tracker.record(finalBytes, finalBytes)
                onProgress(
                    OperationProgress(
                        label = "extract",
                        current = 1,
                        total = 1,
                        currentFileName = innerName,
                        bytesProcessed = finalBytes,
                        totalBytes = finalBytes,
                        speedBytesPerSec = finalSpeed,
                        etaSeconds = 0L,
                        cancellable = true,
                    ),
                )
            }
        } catch (e: Throwable) {
            runCatching { outFile.delete() }
            throw e
        }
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
        selectedEntries: Set<String>?,
        isCancelled: () -> Boolean,
        onProgress: (OperationProgress) -> Unit,
    ): Int {
        val buffer = ByteArray(IO_BUFFER_SIZE)
        val destCanonical = destDir.canonicalPath
        val totalSourceBytes = file.length().coerceAtLeast(0L)
        val tracker = TransferSpeedTracker()
        var extracted = 0
        CountingInputStream(FileInputStream(file)).use { counting ->
            BufferedInputStream(counting).use { bis ->
                CpioArchiveInputStream(bis).use { cis ->
                    while (true) {
                        checkNotCancelled(isCancelled)
                        val entry = cis.nextCPIOEntry ?: break
                        if (!matchesTargets(entry.name, singleEntryName, selectedEntries)) continue
                        val outFile = guardDestFile(destDir, entry.name, destCanonical)
                        val shortName = entry.name.trimEnd('/').substringAfterLast('/')
                        val doneNow = counting.bytesRead
                        val (speed, eta) = tracker.record(doneNow, totalSourceBytes)
                        onProgress(
                            OperationProgress(
                                label = "extract",
                                current = extracted,
                                total = 0,
                                currentFileName = shortName,
                                bytesProcessed = doneNow,
                                totalBytes = totalSourceBytes,
                                speedBytesPerSec = speed,
                                etaSeconds = eta,
                                cancellable = true,
                            ),
                        )
                        if (entry.isDirectory) {
                            outFile.mkdirs()
                        } else if (entry.isRegularFile) {
                            outFile.parentFile?.mkdirs()
                            try {
                                BufferedOutputStream(FileOutputStream(outFile)).use { out ->
                                    copyStreamWithProgress(cis, out, buffer, isCancelled) { _ ->
                                        val curDone = counting.bytesRead
                                        val (curSpeed, curEta) = tracker.record(curDone, totalSourceBytes)
                                        onProgress(
                                            OperationProgress(
                                                label = "extract",
                                                current = extracted,
                                                total = 0,
                                                currentFileName = shortName,
                                                bytesProcessed = curDone,
                                                totalBytes = totalSourceBytes,
                                                speedBytesPerSec = curSpeed,
                                                etaSeconds = curEta,
                                                cancellable = true,
                                            ),
                                        )
                                    }
                                    out.flush()
                                }
                            } catch (e: Throwable) {
                                if (e is CancellationException) {
                                    runCatching { outFile.delete() }
                                }
                                throw e
                            }
                            val mtime = entry.lastModifiedDate?.time ?: 0L
                            if (mtime > 0L) outFile.setLastModified(mtime)
                        }
                        extracted++
                    }
                }
            }
            val finalBytes = maxOf(counting.bytesRead, totalSourceBytes)
            val (finalSpeed, _) = tracker.record(finalBytes, finalBytes)
            onProgress(
                OperationProgress(
                    label = "extract",
                    current = extracted,
                    total = extracted.coerceAtLeast(1),
                    currentFileName = "",
                    bytesProcessed = finalBytes,
                    totalBytes = finalBytes,
                    speedBytesPerSec = finalSpeed,
                    etaSeconds = 0L,
                    cancellable = true,
                ),
            )
        }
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
        selectedEntries: Set<String>?,
        isCancelled: () -> Boolean,
        onProgress: (OperationProgress) -> Unit,
    ): Int {
        val buffer = ByteArray(IO_BUFFER_SIZE)
        val destCanonical = destDir.canonicalPath
        var extracted = 0
        val tracker = TransferSpeedTracker()
        RandomAccessFile(file, "r").use { raf ->
            val targets = parseIsoTree(raf).filter { matchesTargets(it.path, singleEntryName, selectedEntries) }
            val total = targets.size.coerceAtLeast(1)
            val totalBytes = targets.sumOf { if (it.isDirectory) 0L else it.dataLength.coerceAtLeast(0L) }
            var bytesProcessed = 0L

            for ((index, entry) in targets.withIndex()) {
                checkNotCancelled(isCancelled)
                val outFile = guardDestFile(destDir, entry.path, destCanonical)
                val shortName = entry.path.trimEnd('/').substringAfterLast('/')
                val (speed, eta) = tracker.record(bytesProcessed, totalBytes)
                onProgress(
                    OperationProgress(
                        label = "extract",
                        current = index,
                        total = total,
                        currentFileName = shortName,
                        bytesProcessed = bytesProcessed,
                        totalBytes = totalBytes,
                        speedBytesPerSec = speed,
                        etaSeconds = eta,
                        cancellable = true,
                    ),
                )
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    raf.seek(entry.extentLba * ISO_SECTOR_SIZE)
                    try {
                        BufferedOutputStream(FileOutputStream(outFile)).use { out ->
                            var remaining = entry.dataLength
                            while (remaining > 0L) {
                                checkNotCancelled(isCancelled)
                                val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                                val read = raf.read(buffer, 0, toRead)
                                if (read <= 0) break
                                out.write(buffer, 0, read)
                                remaining -= read
                                bytesProcessed += read
                                val (curSpeed, curEta) = tracker.record(bytesProcessed, totalBytes)
                                onProgress(
                                    OperationProgress(
                                        label = "extract",
                                        current = index,
                                        total = total,
                                        currentFileName = shortName,
                                        bytesProcessed = bytesProcessed,
                                        totalBytes = totalBytes,
                                        speedBytesPerSec = curSpeed,
                                        etaSeconds = curEta,
                                        cancellable = true,
                                    ),
                                )
                            }
                            out.flush()
                        }
                    } catch (e: Throwable) {
                        if (e is CancellationException) {
                            runCatching { outFile.delete() }
                        }
                        throw e
                    }
                    if (entry.lastModifiedMillis > 0L) {
                        outFile.setLastModified(entry.lastModifiedMillis)
                    }
                }
                extracted++
            }
            val finalBytes = maxOf(bytesProcessed, totalBytes)
            val (finalSpeed, _) = tracker.record(finalBytes, finalBytes)
            onProgress(
                OperationProgress(
                    label = "extract",
                    current = total,
                    total = total,
                    currentFileName = "",
                    bytesProcessed = finalBytes,
                    totalBytes = finalBytes,
                    speedBytesPerSec = finalSpeed,
                    etaSeconds = 0L,
                    cancellable = true,
                ),
            )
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
        selectedEntries: Set<String>?,
        isCancelled: () -> Boolean,
        onProgress: (OperationProgress) -> Unit,
    ): Int {
        var extracted = 0
        val destCanonical = destDir.canonicalPath
        val tracker = TransferSpeedTracker()
        RandomAccessFile(file, "r").use { raf ->
            val manifest = parsePayloadManifest(raf)
            val targets = manifest.partitions.filter { part ->
                matchesTargets("${part.name}.img", singleEntryName, selectedEntries)
            }
            val total = targets.size.coerceAtLeast(1)
            val totalBytes = targets.sumOf { it.sizeBytes.coerceAtLeast(0L) }
            var bytesProcessed = 0L
            val buffer = ByteArray(IO_BUFFER_SIZE)

            for ((index, part) in targets.withIndex()) {
                checkNotCancelled(isCancelled)
                val imgName = "${part.name}.img"
                val outFile = guardDestFile(destDir, imgName, destCanonical)
                outFile.parentFile?.mkdirs()
                val emitPartProgress: (Long) -> Unit = { delta ->
                    bytesProcessed += delta
                    val (speed, eta) = tracker.record(bytesProcessed, totalBytes)
                    onProgress(
                        OperationProgress(
                            label = "extract",
                            current = index,
                            total = total,
                            currentFileName = imgName,
                            bytesProcessed = bytesProcessed,
                            totalBytes = totalBytes,
                            speedBytesPerSec = speed,
                            etaSeconds = eta,
                            cancellable = true,
                        ),
                    )
                }
                emitPartProgress(0L)

                try {
                    RandomAccessFile(outFile, "rw").use { outRaf ->
                        // Truncate to 0 first so ZERO/DISCARD extents become true sparse zero holes.
                        outRaf.setLength(0L)
                        var maxOffset = part.sizeBytes
                        for (op in part.operations) {
                            checkNotCancelled(isCancelled)
                            when (op.type) {
                                6, 7 -> { // ZERO (6) & DISCARD (7) -> sparse zero holes
                                    for (ext in op.dstExtents) {
                                        checkNotCancelled(isCancelled)
                                        val spanBytes = ext.numBlocks * manifest.blockSize
                                        val endOffset = (ext.startBlock + ext.numBlocks) * manifest.blockSize
                                        if (endOffset > maxOffset) maxOffset = endOffset
                                        outRaf.seek(endOffset)
                                        emitPartProgress(spanBytes)
                                    }
                                }
                                0, 1, 8, 14 -> { // REPLACE, REPLACE_BZ, REPLACE_XZ, ZSTD
                                    for (ext in op.dstExtents) {
                                        val endOffset = (ext.startBlock + ext.numBlocks) * manifest.blockSize
                                        if (endOffset > maxOffset) maxOffset = endOffset
                                    }
                                    val rawStream = BoundedRafInputStream(
                                        raf = raf,
                                        startOffset = manifest.dataStartOffset + op.dataOffset,
                                        length = op.dataLength,
                                    )
                                    when (op.type) {
                                        0 -> writeStreamToExtents(
                                            rawStream, outRaf, op.dstExtents, manifest.blockSize, buffer, isCancelled, emitPartProgress,
                                        )
                                        1 -> BZip2CompressorInputStream(BufferedInputStream(rawStream)).use { bz ->
                                            writeStreamToExtents(
                                                bz, outRaf, op.dstExtents, manifest.blockSize, buffer, isCancelled, emitPartProgress,
                                            )
                                        }
                                        8 -> XZCompressorInputStream(BufferedInputStream(rawStream)).use { xz ->
                                            writeStreamToExtents(
                                                xz, outRaf, op.dstExtents, manifest.blockSize, buffer, isCancelled, emitPartProgress,
                                            )
                                        }
                                        14 -> extractZstdOperation(
                                            rawStream, outRaf, op.dstExtents, manifest.blockSize, buffer, isCancelled, emitPartProgress,
                                        )
                                    }
                                }
                                else -> {
                                    throw UnsupportedOperationException(
                                        "Partition \"${part.name}\" uses incremental delta operation (type=${op.type}) which requires base images.",
                                    )
                                }
                            }
                        }
                        if (maxOffset > 0L && outRaf.length() != maxOffset) {
                            outRaf.setLength(maxOffset)
                        }
                    }
                } catch (e: Throwable) {
                    if (e is CancellationException) {
                        runCatching { outFile.delete() }
                    }
                    throw e
                }
                extracted++
            }
            val finalBytes = maxOf(bytesProcessed, totalBytes)
            val (finalSpeed, _) = tracker.record(finalBytes, finalBytes)
            onProgress(
                OperationProgress(
                    label = "extract",
                    current = total,
                    total = total,
                    currentFileName = "",
                    bytesProcessed = finalBytes,
                    totalBytes = finalBytes,
                    speedBytesPerSec = finalSpeed,
                    etaSeconds = 0L,
                    cancellable = true,
                ),
            )
        }
        return extracted
    }

    private suspend fun writeStreamToExtents(
        input: InputStream,
        outRaf: RandomAccessFile,
        extents: List<PayloadExtent>,
        blockSize: Long,
        buffer: ByteArray,
        isCancelled: () -> Boolean,
        onBytesWritten: (Long) -> Unit,
    ) {
        for (ext in extents) {
            outRaf.seek(ext.startBlock * blockSize)
            var remaining = ext.numBlocks * blockSize
            while (remaining > 0L) {
                checkNotCancelled(isCancelled)
                val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                val read = input.read(buffer, 0, toRead)
                if (read <= 0) return
                outRaf.write(buffer, 0, read)
                remaining -= read
                onBytesWritten(read.toLong())
            }
        }
    }

    private suspend fun extractZstdOperation(
        rawStream: InputStream,
        outRaf: RandomAccessFile,
        extents: List<PayloadExtent>,
        blockSize: Long,
        buffer: ByteArray,
        isCancelled: () -> Boolean,
        onBytesWritten: (Long) -> Unit,
    ) {
        checkNotCancelled(isCancelled)
        if (NativeArchiveBridge.available) {
            val compressed = rawStream.readBytes()
            val expectedBytes = extents.sumOf { it.numBlocks * blockSize }
            val maxOut = maxOf(expectedBytes + 4L * 1024L * 1024L, 64L * 1024L * 1024L)
            val decompressed = NativeArchiveBridge.nativeZstdDecompressBuffer(compressed, maxOut)
                ?: throw IllegalStateException("Native ZSTD decompression failed for payload.bin operation")
            ByteArrayInputStream(decompressed).use { bis ->
                writeStreamToExtents(bis, outRaf, extents, blockSize, buffer, isCancelled, onBytesWritten)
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
                    while (!isCancelled()) {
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
                writeStreamToExtents(zout, outRaf, extents, blockSize, buffer, isCancelled, onBytesWritten)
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
        selectedEntries: Set<String>?,
        isCancelled: () -> Boolean,
        onProgress: (OperationProgress) -> Unit,
    ): Int {
        val destCanonical = destDir.canonicalPath
        val tracker = TransferSpeedTracker()
        RandomAccessFile(file, "r").use { raf ->
            val info = parseWimInfo(raf)
            var extracted = 0
            var skippedCompressed = 0
            val buffer = ByteArray(IO_BUFFER_SIZE)

            val wantXml = matchesTargets("[WIM_INFO].xml", singleEntryName, selectedEntries)
            val targets = info.lookupEntries.filter { matchesTargets(it.displayName, singleEntryName, selectedEntries) }
            val total = (targets.size + if (wantXml) 1 else 0).coerceAtLeast(1)
            val totalBytes = (if (wantXml) info.xmlBytesUtf8.size.toLong() else 0L) +
                targets.sumOf { if (it.hdr.isCompressed) 0L else it.hdr.size.coerceAtLeast(0L) }
            var bytesProcessed = 0L

            if (wantXml) {
                checkNotCancelled(isCancelled)
                val (speed, eta) = tracker.record(bytesProcessed, totalBytes)
                onProgress(
                    OperationProgress(
                        label = "extract",
                        current = 0,
                        total = total,
                        currentFileName = "[WIM_INFO].xml",
                        bytesProcessed = bytesProcessed,
                        totalBytes = totalBytes,
                        speedBytesPerSec = speed,
                        etaSeconds = eta,
                        cancellable = true,
                    ),
                )
                val xmlOut = guardDestFile(destDir, "[WIM_INFO].xml", destCanonical)
                xmlOut.parentFile?.mkdirs()
                FileOutputStream(xmlOut).use { it.write(info.xmlBytesUtf8) }
                bytesProcessed += info.xmlBytesUtf8.size.toLong()
                extracted++
                if (singleEntryName == "[WIM_INFO].xml" && selectedEntries == null) {
                    val (fs, _) = tracker.record(bytesProcessed, totalBytes)
                    onProgress(
                        OperationProgress(
                            label = "extract",
                            current = 1,
                            total = 1,
                            currentFileName = "[WIM_INFO].xml",
                            bytesProcessed = bytesProcessed,
                            totalBytes = bytesProcessed,
                            speedBytesPerSec = fs,
                            etaSeconds = 0L,
                            cancellable = true,
                        ),
                    )
                    return extracted
                }
            }

            if (singleEntryName != null && singleEntryName.startsWith("Image_")) {
                throw UnsupportedOperationException(
                    "Extracting full WIM image \"$singleEntryName\" (${info.compressionName} compression) requires external wimlib. You can extract [WIM_INFO].xml or uncompressed resources directly.",
                )
            }

            for ((index, entry) in targets.withIndex()) {
                checkNotCancelled(isCancelled)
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
                val shortName = entry.displayName.substringAfterLast('/')
                val (speed, eta) = tracker.record(bytesProcessed, totalBytes)
                onProgress(
                    OperationProgress(
                        label = "extract",
                        current = index + if (wantXml) 1 else 0,
                        total = total,
                        currentFileName = shortName,
                        bytesProcessed = bytesProcessed,
                        totalBytes = totalBytes,
                        speedBytesPerSec = speed,
                        etaSeconds = eta,
                        cancellable = true,
                    ),
                )
                raf.seek(entry.hdr.offset)
                try {
                    BufferedOutputStream(FileOutputStream(outFile)).use { out ->
                        var rem = entry.hdr.size
                        while (rem > 0L) {
                            checkNotCancelled(isCancelled)
                            val toRead = minOf(buffer.size.toLong(), rem).toInt()
                            val read = raf.read(buffer, 0, toRead)
                            if (read <= 0) break
                            out.write(buffer, 0, read)
                            rem -= read
                            bytesProcessed += read
                            val (curSpeed, curEta) = tracker.record(bytesProcessed, totalBytes)
                            onProgress(
                                OperationProgress(
                                    label = "extract",
                                    current = index + if (wantXml) 1 else 0,
                                    total = total,
                                    currentFileName = shortName,
                                    bytesProcessed = bytesProcessed,
                                    totalBytes = totalBytes,
                                    speedBytesPerSec = curSpeed,
                                    etaSeconds = curEta,
                                    cancellable = true,
                                ),
                            )
                        }
                        out.flush()
                    }
                } catch (e: Throwable) {
                    if (e is CancellationException) {
                        runCatching { outFile.delete() }
                    }
                    throw e
                }
                extracted++
            }
            val finalBytes = maxOf(bytesProcessed, totalBytes)
            val (finalSpeed, _) = tracker.record(finalBytes, finalBytes)
            onProgress(
                OperationProgress(
                    label = "extract",
                    current = total,
                    total = total,
                    currentFileName = "",
                    bytesProcessed = finalBytes,
                    totalBytes = finalBytes,
                    speedBytesPerSec = finalSpeed,
                    etaSeconds = 0L,
                    cancellable = true,
                ),
            )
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

    private fun inspectWithNative7z(
        file: File,
        password: String? = null,
        codepage: Int = 65001,
    ): ArchiveListResult? {
        if (!NativeArchiveBridge.available) return null
        val rawLines = NativeArchiveBridge.native7zInspectEx(
            archivePath = file.absolutePath,
            password = password,
            codepage = codepage,
        ) ?: return null
        if (rawLines.isEmpty()) return null
        if (rawLines[0] == "__AVIUM_PASSWORD_REQUIRED__") {
            throw ArchivePasswordRequiredException(
                archivePath = file.absolutePath,
                wrongPassword = !password.isNullOrEmpty(),
            )
        }

        val rawFormat = rawLines[0].removePrefix("FORMAT:").trim()
        val displayFormat = formatNativeFormatName(rawFormat)
        val entries = ArrayList<ZipEntryItem>((rawLines.size - 1).coerceAtLeast(0))
        var truncated = false
        var totalUnclipped = 0
        for (i in 1 until rawLines.size) {
            val line = rawLines[i]
            if (line.startsWith("__AVIUM_TRUNCATED__|")) {
                truncated = true
                totalUnclipped = line.removePrefix("__AVIUM_TRUNCATED__|").trim().toIntOrNull() ?: 0
                continue
            }
            val parts = line.split('\t')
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
        val sorted = sortEntries(entries)
        val finalTotal = if (truncated && totalUnclipped > sorted.size) totalUnclipped else sorted.size
        return ArchiveListResult(
            entries = sorted,
            truncated = truncated,
            totalCount = finalTotal,
            formatLabel = displayFormat,
        )
    }

    private fun extractWithNative7z(
        file: File,
        destDir: File,
        singleEntryName: String?,
        selectedEntries: Set<String>?,
        password: String? = null,
        codepage: Int = 65001,
        isCancelled: () -> Boolean,
        onProgress: (OperationProgress) -> Unit,
    ): Int {
        if (!NativeArchiveBridge.available) {
            throw UnsupportedOperationException("Native archive library is not available")
        }
        if (isCancelled()) {
            throw CancellationException("Extraction cancelled")
        }
        val targetLabel = when {
            selectedEntries != null && selectedEntries.size == 1 ->
                selectedEntries.first().trimEnd('/').substringAfterLast('/')
            singleEntryName != null ->
                singleEntryName.trimEnd('/').substringAfterLast('/')
            else -> file.name
        }
        val tracker = TransferSpeedTracker()
        var lastBytesDone = 0L
        var lastTotalBytes = 0L
        var lastTotalCount = 1
        onProgress(
            OperationProgress(
                label = "extract",
                current = 0,
                total = selectedEntries?.size ?: 1,
                currentFileName = targetLabel,
                bytesProcessed = 0L,
                totalBytes = 0L,
                cancellable = true,
            ),
        )
        val nativeCallback = object : NativeProgressCallback {
            override fun onProgress(
                bytesDone: Long,
                totalBytes: Long,
                currentIndex: Int,
                totalCount: Int,
                currentName: String,
            ): Boolean {
                if (isCancelled()) return false
                lastBytesDone = bytesDone.coerceAtLeast(0L)
                if (totalBytes > 0L) lastTotalBytes = totalBytes
                if (totalCount > 0) lastTotalCount = totalCount
                val (speed, eta) = tracker.record(lastBytesDone, lastTotalBytes)
                onProgress(
                    OperationProgress(
                        label = "extract",
                        current = currentIndex.coerceAtLeast(0),
                        total = totalCount.coerceAtLeast(0),
                        currentFileName = currentName.ifEmpty { targetLabel },
                        bytesProcessed = lastBytesDone,
                        totalBytes = lastTotalBytes,
                        speedBytesPerSec = speed,
                        etaSeconds = eta,
                        cancellable = true,
                    ),
                )
                return !isCancelled()
            }
        }
        val entryNames: Array<String>? = when {
            selectedEntries != null -> {
                if (selectedEntries.isEmpty()) return 0
                selectedEntries.toTypedArray()
            }
            singleEntryName != null -> arrayOf(singleEntryName)
            else -> null
        }
        val extracted = NativeArchiveBridge.native7zExtractEntriesEx(
            archivePath = file.absolutePath,
            destDir = destDir.absolutePath,
            entryNames = entryNames,
            password = password,
            codepage = codepage,
            callback = nativeCallback,
        )
        when {
            extracted >= 0 -> {
                val finalBytes = maxOf(lastBytesDone, lastTotalBytes)
                val (finalSpeed, _) = tracker.record(finalBytes, finalBytes)
                val finalTotal = maxOf(lastTotalCount, extracted.coerceAtLeast(1))
                onProgress(
                    OperationProgress(
                        label = "extract",
                        current = finalTotal,
                        total = finalTotal,
                        currentFileName = "",
                        bytesProcessed = finalBytes,
                        totalBytes = finalBytes,
                        speedBytesPerSec = finalSpeed,
                        etaSeconds = 0L,
                        cancellable = true,
                    ),
                )
                return extracted
            }
            extracted == -10 -> throw ArchivePasswordRequiredException(
                archivePath = file.absolutePath,
                wrongPassword = !password.isNullOrEmpty(),
            )
            extracted == -5 -> throw CancellationException("Extraction cancelled")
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

    private class CountingInputStream(
        private val delegate: InputStream,
    ) : InputStream() {
        @Volatile
        var bytesRead: Long = 0L
            private set

        override fun read(): Int {
            val b = delegate.read()
            if (b >= 0) bytesRead++
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = delegate.read(b, off, len)
            if (n > 0) bytesRead += n
            return n
        }

        override fun skip(n: Long): Long {
            val skipped = delegate.skip(n)
            if (skipped > 0L) bytesRead += skipped
            return skipped
        }

        override fun available(): Int = delegate.available()

        override fun close() = delegate.close()
    }

    private suspend fun <T> openDecompressedStream(
        file: File,
        format: ArchiveFormat,
        isCancelled: () -> Boolean = { false },
        onPreDecompressProgress: ((OperationProgress) -> Unit)? = null,
        block: suspend (stream: InputStream, getBytesRead: () -> Long, totalSourceBytes: Long) -> T,
    ): T {
        if (format == ArchiveFormat.TAR_ZST || format == ArchiveFormat.ZSTD) {
            if (NativeArchiveBridge.available) {
                val tempFile = File.createTempFile("avium_zst_", ".tmp")
                return try {
                    val compressedTotal = file.length().coerceAtLeast(0L)
                    val tracker = TransferSpeedTracker()
                    var cancelledFlag = false
                    val cb = if (onPreDecompressProgress != null) {
                        object : NativeProgressCallback {
                            override fun onProgress(
                                bytesDone: Long,
                                totalBytes: Long,
                                currentIndex: Int,
                                totalCount: Int,
                                currentName: String,
                            ): Boolean {
                                if (isCancelled()) {
                                    cancelledFlag = true
                                    return false
                                }
                                val effectiveTotal = if (totalBytes > 0L) totalBytes else compressedTotal
                                val (speed, eta) = tracker.record(bytesDone, effectiveTotal)
                                onPreDecompressProgress(
                                    OperationProgress(
                                        label = "extract",
                                        current = 0,
                                        total = 1,
                                        currentFileName = file.name,
                                        bytesProcessed = bytesDone,
                                        totalBytes = effectiveTotal,
                                        speedBytesPerSec = speed,
                                        etaSeconds = eta,
                                        cancellable = true,
                                    ),
                                )
                                return !isCancelled()
                            }
                        }
                    } else {
                        null
                    }
                    val ok = NativeArchiveBridge.nativeZstdDecompressFileWithProgress(
                        file.absolutePath,
                        tempFile.absolutePath,
                        cb,
                    )
                    if (cancelledFlag || isCancelled()) {
                        throw CancellationException("Extraction cancelled")
                    }
                    if (!ok) {
                        throw IllegalStateException("Failed to decompress ZSTD archive: ${file.name}")
                    }
                    val tempLen = tempFile.length().coerceAtLeast(0L)
                    CountingInputStream(FileInputStream(tempFile)).use { counting ->
                        BufferedInputStream(counting).use { bis ->
                            block(bis, { counting.bytesRead }, tempLen)
                        }
                    }
                } finally {
                    runCatching { tempFile.delete() }
                }
            }
            val zstdBin = findZstdBinary()
                ?: throw UnsupportedOperationException("ZSTD archives require native archive library")
            val process = ProcessBuilder(zstdBin, "-dc", file.absolutePath).start()
            return try {
                CountingInputStream(process.inputStream).use { counting ->
                    BufferedInputStream(counting).use { bis ->
                        block(bis, { counting.bytesRead }, 0L)
                    }
                }
            } finally {
                process.destroy()
            }
        }

        val totalSourceBytes = file.length().coerceAtLeast(0L)
        return CountingInputStream(FileInputStream(file)).use { counting ->
            BufferedInputStream(counting).use { raw ->
                val stream: InputStream = when (format) {
                    ArchiveFormat.TAR -> raw
                    ArchiveFormat.TAR_GZ, ArchiveFormat.GZIP -> GzipCompressorInputStream(raw, true)
                    ArchiveFormat.TAR_BZ2, ArchiveFormat.BZIP2 -> BZip2CompressorInputStream(raw, true)
                    ArchiveFormat.TAR_XZ, ArchiveFormat.XZ -> XZCompressorInputStream(raw, true)
                    ArchiveFormat.TAR_LZMA, ArchiveFormat.LZMA -> LZMACompressorInputStream(raw)
                    ArchiveFormat.TAR_LZ4, ArchiveFormat.LZ4 -> FramedLZ4CompressorInputStream(raw, true)
                    else -> raw
                }
                stream.use { s -> block(s, { counting.bytesRead }, totalSourceBytes) }
            }
        }
    }

    private fun throttleOperationProgress(
        onProgress: (OperationProgress) -> Unit,
    ): (OperationProgress) -> Unit {
        var lastEmitMs = 0L
        return { progress ->
            val now = System.currentTimeMillis()
            val isFinal = (progress.totalBytes > 0L && progress.bytesProcessed >= progress.totalBytes) ||
                (progress.total > 0 && progress.current >= progress.total)
            if (isFinal || lastEmitMs == 0L || now - lastEmitMs >= PROGRESS_THROTTLE_MS) {
                lastEmitMs = now
                onProgress(progress)
            }
        }
    }

    private suspend fun checkNotCancelled(isCancelled: () -> Boolean) {
        coroutineContext.ensureActive()
        if (isCancelled()) {
            throw CancellationException("Operation cancelled")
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
        val normEntry = entryName.replace('\\', '/').trimStart('/').trimEnd('/')
        val normTarget = singleEntryName.replace('\\', '/').trimStart('/').trimEnd('/')
        if (normTarget.isEmpty()) return true
        return normEntry == normTarget || normEntry.startsWith("$normTarget/")
    }

    private fun matchesTargets(
        entryName: String,
        singleEntryName: String?,
        selectedEntries: Set<String>?,
    ): Boolean {
        if (selectedEntries != null) {
            if (selectedEntries.isEmpty()) return false
            return selectedEntries.any { target -> matchesSingleTarget(entryName, target) }
        }
        return matchesSingleTarget(entryName, singleEntryName)
    }

    private suspend fun copyStreamWithProgress(
        input: InputStream,
        output: java.io.OutputStream,
        buffer: ByteArray,
        isCancelled: () -> Boolean,
        onChunk: (Long) -> Unit,
    ) {
        while (true) {
            checkNotCancelled(isCancelled)
            val read = input.read(buffer)
            if (read <= 0) break
            output.write(buffer, 0, read)
            onChunk(read.toLong())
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
                ?: throw SecurityException("Permission denied reading directory: ${file.absolutePath}")
            if (children.isEmpty()) {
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

    private fun isPasswordError(t: Throwable): Boolean {
        val msg = t.message?.lowercase(Locale.ROOT).orEmpty()
        return msg.contains("password") || msg.contains("encrypted") ||
            t.javaClass.simpleName.contains("Password", ignoreCase = true)
    }

    private fun makeTempOutputFile(destFile: File): File {
        val parent = destFile.parentFile ?: File(".")
        var candidate = File(parent, "${destFile.name}.aviumtmp")
        var suffix = 1
        while (candidate.exists()) {
            candidate = File(parent, "${destFile.name}.aviumtmp.$suffix")
            suffix++
        }
        return candidate
    }

    private fun uniqueDestinationFile(destFile: File): File {
        if (!destFile.exists()) return destFile
        val parent = destFile.parentFile ?: File(".")
        val name = destFile.name
        val lower = name.lowercase(Locale.ROOT)
        val compoundSuffix = listOf(
            ".tar.gz", ".tar.bz2", ".tar.xz", ".tar.lzma", ".tar.lz4", ".tar.zst",
        ).firstOrNull { lower.endsWith(it) }
        val (stem, ext) = if (compoundSuffix != null && name.length > compoundSuffix.length) {
            name.dropLast(compoundSuffix.length) to name.takeLast(compoundSuffix.length)
        } else {
            val dot = name.lastIndexOf('.')
            if (dot > 0) name.substring(0, dot) to name.substring(dot) else name to ""
        }
        var counter = 1
        var candidate = File(parent, "$stem ($counter)$ext")
        while (candidate.exists()) {
            counter++
            candidate = File(parent, "$stem ($counter)$ext")
        }
        return candidate
    }

    private fun commitTempOutputFile(tempFile: File, desiredDest: File): File {
        val finalDest = uniqueDestinationFile(desiredDest)
        if (tempFile.renameTo(finalDest)) {
            return finalDest
        }
        FileInputStream(tempFile).use { input ->
            FileOutputStream(finalDest).use { output ->
                input.copyTo(output, IO_BUFFER_SIZE)
                output.flush()
            }
        }
        runCatching { tempFile.delete() }
        return finalDest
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
        val len = file.length()
        if (len < 32774L) return false
        return runCatching {
            RandomAccessFile(file, "r").use { raf ->
                val sig = ByteArray(5)
                val offsets = longArrayOf(0x8001L, 0x8801L, 0x9001L)
                for (pos in offsets) {
                    if (pos + 5L > len) continue
                    raf.seek(pos)
                    raf.readFully(sig)
                    if (sig[0] == 'C'.code.toByte() &&
                        sig[1] == 'D'.code.toByte() &&
                        sig[2] == '0'.code.toByte() &&
                        sig[3] == '0'.code.toByte() &&
                        sig[4] == '1'.code.toByte()
                    ) {
                        return@runCatching true
                    }
                }
                false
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
        val peekLimit = 64 * 1024
        if (NativeArchiveBridge.available) {
            val prefixResult = runCatching {
                val compressedPrefix = readHeaderBytes(file, peekLimit)
                if (compressedPrefix.isEmpty()) return@runCatching null
                val decoded = NativeArchiveBridge.nativeZstdDecompressBuffer(
                    compressedPrefix,
                    peekLimit.toLong(),
                )
                if (decoded != null && decoded.size >= 512) {
                    isTarHeader(decoded)
                } else {
                    null
                }
            }.getOrNull()
            if (prefixResult != null) return prefixResult
        }

        val zstdBin = findZstdBinary()
        if (zstdBin != null) {
            val binResult = runCatching {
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
            }.getOrNull()
            if (binResult != null) return binResult
        }

        if (NativeArchiveBridge.available) {
            return runCatching {
                val tempFile = File.createTempFile("avium_zst_peek_", ".tmp")
                var detected: Boolean? = null
                try {
                    val cb = object : NativeProgressCallback {
                        override fun onProgress(
                            bytesDone: Long,
                            totalBytes: Long,
                            currentIndex: Int,
                            totalCount: Int,
                            currentName: String,
                        ): Boolean {
                            if (tempFile.length() >= 512L) {
                                val head = readHeaderBytes(tempFile, 512)
                                detected = head.size >= 512 && isTarHeader(head)
                                return false
                            }
                            return bytesDone < peekLimit.toLong()
                        }
                    }
                    val ok = NativeArchiveBridge.nativeZstdDecompressFileWithProgress(
                        file.absolutePath,
                        tempFile.absolutePath,
                        cb,
                    )
                    detected ?: if (ok && tempFile.length() >= 512L) {
                        val head = readHeaderBytes(tempFile, 512)
                        head.size >= 512 && isTarHeader(head)
                    } else {
                        false
                    }
                } finally {
                    runCatching { tempFile.delete() }
                }
            }.getOrDefault(false)
        }
        return false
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
