// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0

package org.avium.files.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.BufferedWriter
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStreamWriter
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.Locale
import kotlin.coroutines.coroutineContext

/**
 * Android OTA block-image & Brotli streaming engine:
 * - `.br` single-file Brotli decompression & compression (via in-process native Brotli JNI)
 * - `.new.dat` + `.transfer.list` (v1–v4) Android `sdat2img` decompression
 * - `.new.dat.br` 2-stage decompression (Brotli -> `sdat2img`, or Brotli-only if no `.transfer.list`)
 * - Raw `.img` & Android sparse `.simg` (`0xED26FF3A`) -> `.new.dat` (+ optional `.new.dat.br`) + v4 `.transfer.list` + `.patch.dat`
 */
object OtaBlockImageEngine {

    const val BLOCK_SIZE: Int = 4096
    const val BLOCK_SIZE_LONG: Long = 4096L

    private const val IO_BUFFER_SIZE: Int = 256 * 1024 // 64 x 4096-byte blocks
    private const val PROGRESS_INTERVAL_NS: Long = 80_000_000L // 80ms
    private const val MAX_BLOCKS_PER_TRANSFER_CMD: Long = 1024L

    // Android libsparse constants (sparse_format.h)
    const val SPARSE_HEADER_MAGIC: Int = 0xED26FF3A.toInt()
    private const val SPARSE_HEADER_MIN_SIZE: Int = 28
    private const val SPARSE_CHUNK_HEADER_MIN_SIZE: Int = 12
    private const val CHUNK_TYPE_RAW: Int = 0xCAC1
    private const val CHUNK_TYPE_FILL: Int = 0xCAC2
    private const val CHUNK_TYPE_DONT_CARE: Int = 0xCAC3
    private const val CHUNK_TYPE_CRC32: Int = 0xCAC4

    private data class BlockRange(var begin: Long, var end: Long) {
        val count: Long get() = end - begin
    }

    private class ByteSpeedTracker {
        private val startNs: Long = System.nanoTime()
        private var lastSampleNs: Long = startNs
        private var lastSampleBytes: Long = 0L
        private var emaSpeed: Double = 0.0

        fun record(bytesDone: Long, totalBytes: Long): Pair<Long, Long> {
            val nowNs = System.nanoTime()
            val dtNs = nowNs - lastSampleNs
            val dBytes = (bytesDone - lastSampleBytes).coerceAtLeast(0L)
            if (dtNs >= 100_000_000L && dBytes > 0L) {
                val instant = dBytes.toDouble() / (dtNs.toDouble() / 1_000_000_000.0)
                emaSpeed = if (emaSpeed <= 0.0) instant else (emaSpeed * 0.75 + instant * 0.25)
                lastSampleNs = nowNs
                lastSampleBytes = bytesDone
            } else if (emaSpeed <= 0.0 && bytesDone > 0L) {
                val totalSec = (nowNs - startNs).toDouble() / 1_000_000_000.0
                if (totalSec > 0.01) {
                    emaSpeed = bytesDone.toDouble() / totalSec
                }
            }
            val speed = emaSpeed.toLong().coerceAtLeast(0L)
            val eta = when {
                totalBytes <= 0L -> -1L
                bytesDone >= totalBytes -> 0L
                speed <= 0L -> -1L
                else -> ((totalBytes - bytesDone) / speed).coerceAtLeast(1L)
            }
            return speed to eta
        }
    }

    // =========================================================================
    // File Format Detection Helpers
    // =========================================================================

    fun isBrotliFile(name: String): Boolean {
        val lower = name.lowercase(Locale.ROOT)
        return lower.endsWith(".br") && !lower.endsWith(".new.dat.br")
    }

    fun isNewDatFile(name: String): Boolean {
        return name.lowercase(Locale.ROOT).endsWith(".new.dat")
    }

    fun isNewDatBrFile(name: String): Boolean {
        return name.lowercase(Locale.ROOT).endsWith(".new.dat.br")
    }

    fun isOtaBlockOrBrFile(name: String): Boolean {
        return isBrotliFile(name) || isNewDatFile(name) || isNewDatBrFile(name)
    }

    fun findSiblingTransferList(datOrBrFile: File): File? {
        val parent = datOrBrFile.parentFile ?: return null
        val prefix = stripNewDatSuffix(datOrBrFile.name) ?: return null
        val candidate = File(parent, "$prefix.transfer.list")
        return if (candidate.exists() && candidate.isFile) candidate else null
    }

    private fun stripNewDatSuffix(fileName: String): String? {
        val lower = fileName.lowercase(Locale.ROOT)
        return when {
            lower.endsWith(".new.dat.br") && fileName.length > ".new.dat.br".length ->
                fileName.dropLast(".new.dat.br".length)
            lower.endsWith(".new.dat") && fileName.length > ".new.dat".length ->
                fileName.dropLast(".new.dat".length)
            else -> null
        }
    }

    // =========================================================================
    // Brotli Single-File Streaming Codec (via NativeArchiveBridge)
    // =========================================================================

    suspend fun decompressBrotli(
        srcFile: File,
        destFile: File,
        isCancelled: () -> Boolean = { false },
        onProgress: (OperationProgress) -> Unit = {},
    ): Result<File> = withContext(Dispatchers.IO) {
        try {
            if (!srcFile.exists() || !srcFile.isFile) {
                return@withContext Result.failure(
                    IllegalArgumentException("Source file not found: ${srcFile.absolutePath}"),
                )
            }
            if (!NativeArchiveBridge.available) {
                return@withContext Result.failure(
                    IllegalStateException("Native archive/Brotli library is unavailable"),
                )
            }
            destFile.parentFile?.mkdirs()
            val tempFile = makeTempFile(destFile)
            try {
                val srcTotal = srcFile.length().coerceAtLeast(0L)
                val tracker = ByteSpeedTracker()

                onProgress(
                    OperationProgress(
                        label = "decompress",
                        current = 0,
                        total = 1,
                        currentFileName = destFile.name,
                        bytesProcessed = 0L,
                        totalBytes = srcTotal,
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
                        val effectiveTotal = if (totalBytes > 0L) totalBytes else srcTotal
                        val done = bytesDone.coerceAtLeast(0L)
                        val (speed, eta) = tracker.record(done, effectiveTotal)
                        onProgress(
                            OperationProgress(
                                label = "decompress",
                                current = currentIndex.coerceIn(0, totalCount.coerceAtLeast(1)),
                                total = totalCount.coerceAtLeast(1),
                                currentFileName = currentName.ifEmpty { destFile.name },
                                bytesProcessed = done,
                                totalBytes = effectiveTotal,
                                speedBytesPerSec = speed,
                                etaSeconds = eta,
                                cancellable = true,
                            ),
                        )
                        return !isCancelled()
                    }
                }

                val rc = NativeArchiveBridge.nativeBrotliDecompressFile(
                    srcPath = srcFile.absolutePath,
                    dstPath = tempFile.absolutePath,
                    callback = callback,
                )

                if (rc == -5 || isCancelled()) {
                    runCatching { tempFile.delete() }
                    throw CancellationException("Brotli decompression cancelled")
                }
                if (rc != 0) {
                    runCatching { tempFile.delete() }
                    return@withContext Result.failure(
                        IllegalStateException("Brotli decompression failed (code=$rc) for ${srcFile.name}"),
                    )
                }

                val committed = commitTempFile(tempFile, destFile)
                val (finalSpeed, _) = tracker.record(srcTotal, srcTotal)
                onProgress(
                    OperationProgress(
                        label = "decompress",
                        current = 1,
                        total = 1,
                        currentFileName = committed.name,
                        bytesProcessed = srcTotal,
                        totalBytes = srcTotal,
                        speedBytesPerSec = finalSpeed,
                        etaSeconds = 0L,
                        cancellable = true,
                    ),
                )
                Result.success(committed)
            } catch (t: Throwable) {
                runCatching { tempFile.delete() }
                throw t
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            Result.failure(t)
        }
    }

    suspend fun compressBrotli(
        srcFile: File,
        destFile: File,
        quality: Int = 6,
        isCancelled: () -> Boolean = { false },
        onProgress: (OperationProgress) -> Unit = {},
    ): Result<File> = withContext(Dispatchers.IO) {
        try {
            if (!srcFile.exists() || !srcFile.isFile) {
                return@withContext Result.failure(
                    IllegalArgumentException("Source file not found: ${srcFile.absolutePath}"),
                )
            }
            if (!NativeArchiveBridge.available) {
                return@withContext Result.failure(
                    IllegalStateException("Native archive/Brotli library is unavailable"),
                )
            }
            destFile.parentFile?.mkdirs()
            val tempFile = makeTempFile(destFile)
            try {
                val srcTotal = srcFile.length().coerceAtLeast(0L)
                val clampedQuality = quality.coerceIn(0, 11)
                val tracker = ByteSpeedTracker()

                onProgress(
                    OperationProgress(
                        label = "compress",
                        current = 0,
                        total = 1,
                        currentFileName = destFile.name,
                        bytesProcessed = 0L,
                        totalBytes = srcTotal,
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
                        val effectiveTotal = if (totalBytes > 0L) totalBytes else srcTotal
                        val done = bytesDone.coerceAtLeast(0L)
                        val (speed, eta) = tracker.record(done, effectiveTotal)
                        onProgress(
                            OperationProgress(
                                label = "compress",
                                current = currentIndex.coerceIn(0, totalCount.coerceAtLeast(1)),
                                total = totalCount.coerceAtLeast(1),
                                currentFileName = currentName.ifEmpty { destFile.name },
                                bytesProcessed = done,
                                totalBytes = effectiveTotal,
                                speedBytesPerSec = speed,
                                etaSeconds = eta,
                                cancellable = true,
                            ),
                        )
                        return !isCancelled()
                    }
                }

                val rc = NativeArchiveBridge.nativeBrotliCompressFile(
                    srcPath = srcFile.absolutePath,
                    dstPath = tempFile.absolutePath,
                    quality = clampedQuality,
                    lgwin = 22,
                    callback = callback,
                )

                if (rc == -5 || isCancelled()) {
                    runCatching { tempFile.delete() }
                    throw CancellationException("Brotli compression cancelled")
                }
                if (rc != 0) {
                    runCatching { tempFile.delete() }
                    return@withContext Result.failure(
                        IllegalStateException("Brotli compression failed (code=$rc) for ${srcFile.name}"),
                    )
                }

                val committed = commitTempFile(tempFile, destFile)
                val (finalSpeed, _) = tracker.record(srcTotal, srcTotal)
                onProgress(
                    OperationProgress(
                        label = "compress",
                        current = 1,
                        total = 1,
                        currentFileName = committed.name,
                        bytesProcessed = srcTotal,
                        totalBytes = srcTotal,
                        speedBytesPerSec = finalSpeed,
                        etaSeconds = 0L,
                        cancellable = true,
                    ),
                )
                Result.success(committed)
            } catch (t: Throwable) {
                runCatching { tempFile.delete() }
                throw t
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            Result.failure(t)
        }
    }

    // =========================================================================
    // Android sdat2img (.new.dat + .transfer.list v1–v4 -> .img)
    // =========================================================================

    private data class ParsedTransferList(
        val version: Int,
        val headerNewBlocks: Long,
        val newRanges: List<BlockRange>,
        val maxBlock: Long,
        val totalNewBlocks: Long,
    )

    private fun parseRangeSet(spec: String): List<BlockRange> {
        val parts = spec.split(',')
        if (parts.isEmpty()) {
            throw IllegalArgumentException("Empty range set in transfer.list")
        }
        val count = parts[0].toIntOrNull()
            ?: throw IllegalArgumentException("Invalid range set count: '${parts[0]}'")
        if (count < 0 || count % 2 != 0 || parts.size != count + 1) {
            throw IllegalArgumentException(
                "Malformed range set (count=$count, tokens=${parts.size - 1}): '$spec'",
            )
        }
        val result = ArrayList<BlockRange>(count / 2)
        var idx = 1
        while (idx < parts.size) {
            val begin = parts[idx].toLongOrNull()
                ?: throw IllegalArgumentException("Invalid range start: '${parts[idx]}'")
            val end = parts[idx + 1].toLongOrNull()
                ?: throw IllegalArgumentException("Invalid range end: '${parts[idx + 1]}'")
            if (begin < 0L || end < begin) {
                throw IllegalArgumentException("Invalid block range [$begin, $end)")
            }
            result.add(BlockRange(begin, end))
            idx += 2
        }
        return result
    }

    private fun parseTransferList(transferListFile: File): ParsedTransferList {
        val lines = transferListFile.readLines(StandardCharsets.UTF_8)
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        if (lines.size < 2) {
            throw IllegalArgumentException("transfer.list is too short: ${transferListFile.name}")
        }

        val version = lines[0].toIntOrNull()
            ?: throw IllegalArgumentException("Invalid transfer.list version: '${lines[0]}'")
        if (version !in 1..4) {
            throw IllegalArgumentException(
                "Unsupported transfer.list version: $version (expected 1..4)",
            )
        }

        val headerNewBlocks = lines[1].toLongOrNull()
            ?: throw IllegalArgumentException("Invalid total blocks header: '${lines[1]}'")

        // v1 has 2 header lines; v2..v4 have 4 header lines (lines 3 & 4 are stash entries & max stash blocks).
        val firstCmdLine = if (version >= 2) 4 else 2
        if (lines.size < firstCmdLine) {
            throw IllegalArgumentException("Truncated v$version transfer.list header")
        }

        val newRanges = ArrayList<BlockRange>()
        var maxBlock = 0L
        var totalNewBlocks = 0L

        for (i in firstCmdLine until lines.size) {
            val line = lines[i]
            val tokens = line.split(' ', '\t').filter { it.isNotEmpty() }
            if (tokens.isEmpty()) continue
            when (val cmd = tokens[0]) {
                "new" -> {
                    if (tokens.size < 2) {
                        throw IllegalArgumentException("Missing range set for 'new' at line ${i + 1}")
                    }
                    val ranges = parseRangeSet(tokens[1])
                    for (r in ranges) {
                        if (r.end > maxBlock) maxBlock = r.end
                        totalNewBlocks += r.count
                        newRanges.add(r)
                    }
                }
                "zero", "erase" -> {
                    if (tokens.size >= 2) {
                        val ranges = parseRangeSet(tokens[1])
                        for (r in ranges) {
                            if (r.end > maxBlock) maxBlock = r.end
                        }
                    }
                }
                "stash", "free" -> {
                    // Metadata commands without raw new.dat payload; safe to skip for full OTA images.
                }
                "move", "bsdiff", "pkgdiff" -> {
                    throw UnsupportedOperationException(
                        "Incremental OTA command '$cmd' in ${transferListFile.name} requires the original source partition image",
                    )
                }
                else -> {
                    // Ignore unknown/comment lines gracefully.
                }
            }
        }

        return ParsedTransferList(
            version = version,
            headerNewBlocks = headerNewBlocks,
            newRanges = newRanges,
            maxBlock = maxBlock,
            totalNewBlocks = totalNewBlocks,
        )
    }

    suspend fun decompressNewDat(
        datFile: File,
        transferListFile: File,
        destImgFile: File,
        isCancelled: () -> Boolean = { false },
        onProgress: (OperationProgress) -> Unit = {},
    ): Result<File> = withContext(Dispatchers.IO) {
        try {
            if (!datFile.exists() || !datFile.isFile) {
                return@withContext Result.failure(
                    IllegalArgumentException("Source .new.dat not found: ${datFile.absolutePath}"),
                )
            }
            if (!transferListFile.exists() || !transferListFile.isFile) {
                return@withContext Result.failure(
                    IllegalArgumentException("transfer.list not found: ${transferListFile.absolutePath}"),
                )
            }
            if (isCancelled()) throw CancellationException("Operation cancelled")
            coroutineContext.ensureActive()

            val parsed = parseTransferList(transferListFile)
            val totalCopyBytes = parsed.totalNewBlocks * BLOCK_SIZE_LONG
            val outputSizeBytes = maxOf(parsed.maxBlock, parsed.headerNewBlocks) * BLOCK_SIZE_LONG

            destImgFile.parentFile?.mkdirs()
            val tempImg = makeTempFile(destImgFile)

            try {
                val tracker = ByteSpeedTracker()
                var lastEmitNs = System.nanoTime()
                var bytesCopied = 0L

                onProgress(
                    OperationProgress(
                        label = "decompress",
                        current = 0,
                        total = parsed.newRanges.size.coerceAtLeast(1),
                        currentFileName = destImgFile.name,
                        bytesProcessed = 0L,
                        totalBytes = totalCopyBytes.coerceAtLeast(outputSizeBytes),
                        cancellable = true,
                    ),
                )

                val buf = ByteArray(IO_BUFFER_SIZE)
                BufferedInputStream(FileInputStream(datFile), IO_BUFFER_SIZE).use { input ->
                    RandomAccessFile(tempImg, "rw").use { raf ->
                        // Pre-set sparse length so zero/erase regions remain sparse zero holes.
                        raf.setLength(0L)
                        if (outputSizeBytes > 0L) {
                            raf.setLength(outputSizeBytes)
                        }

                        val totalRanges = parsed.newRanges.size.coerceAtLeast(1)
                        val progressTotal = if (totalCopyBytes > 0L) totalCopyBytes else outputSizeBytes

                        for ((rangeIdx, range) in parsed.newRanges.withIndex()) {
                            if (isCancelled()) throw CancellationException("sdat2img cancelled")
                            coroutineContext.ensureActive()

                            val byteOffset = range.begin * BLOCK_SIZE_LONG
                            var remaining = range.count * BLOCK_SIZE_LONG
                            if (remaining == 0L) continue

                            raf.seek(byteOffset)
                            while (remaining > 0L) {
                                if (isCancelled()) throw CancellationException("sdat2img cancelled")
                                coroutineContext.ensureActive()

                                val toRead = minOf(remaining, buf.size.toLong()).toInt()
                                val n = readFullyOrEof(input, buf, 0, toRead)
                                if (n < toRead) {
                                    throw EOFException(
                                        "Unexpected EOF in ${datFile.name} while writing block range [${range.begin}, ${range.end})",
                                    )
                                }
                                raf.write(buf, 0, n)
                                remaining -= n.toLong()
                                bytesCopied += n.toLong()

                                val nowNs = System.nanoTime()
                                if (nowNs - lastEmitNs >= PROGRESS_INTERVAL_NS) {
                                    lastEmitNs = nowNs
                                    val (speed, eta) = tracker.record(bytesCopied, progressTotal)
                                    onProgress(
                                        OperationProgress(
                                            label = "decompress",
                                            current = rangeIdx + 1,
                                            total = totalRanges,
                                            currentFileName = destImgFile.name,
                                            bytesProcessed = bytesCopied,
                                            totalBytes = progressTotal,
                                            speedBytesPerSec = speed,
                                            etaSeconds = eta,
                                            cancellable = true,
                                        ),
                                    )
                                }
                            }
                        }

                        if (raf.length() < outputSizeBytes) {
                            raf.setLength(outputSizeBytes)
                        }
                    }
                }

                val committed = commitTempFile(tempImg, destImgFile)
                val finalBytes = if (totalCopyBytes > 0L) totalCopyBytes else outputSizeBytes
                val (finalSpeed, _) = tracker.record(finalBytes, finalBytes)
                onProgress(
                    OperationProgress(
                        label = "decompress",
                        current = parsed.newRanges.size.coerceAtLeast(1),
                        total = parsed.newRanges.size.coerceAtLeast(1),
                        currentFileName = committed.name,
                        bytesProcessed = finalBytes,
                        totalBytes = finalBytes,
                        speedBytesPerSec = finalSpeed,
                        etaSeconds = 0L,
                        cancellable = true,
                    ),
                )
                Result.success(committed)
            } catch (t: Throwable) {
                runCatching { tempImg.delete() }
                throw t
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            Result.failure(t)
        }
    }

    // =========================================================================
    // 2-Stage .new.dat.br Decompression
    // =========================================================================

    suspend fun decompressNewDatBr(
        brFile: File,
        destDir: File,
        transferListOverride: File? = null,
        isCancelled: () -> Boolean = { false },
        onProgress: (OperationProgress) -> Unit = {},
    ): Result<File> = withContext(Dispatchers.IO) {
        if (!brFile.exists() || !brFile.isFile) {
            return@withContext Result.failure(
                IllegalArgumentException("Source file not found: ${brFile.absolutePath}"),
            )
        }
        destDir.mkdirs()

        val prefix = stripNewDatSuffix(brFile.name)
            ?: brFile.name.removeSuffix(".br").removeSuffix(".BR")
        val transferList = transferListOverride?.takeIf { it.exists() && it.isFile }
            ?: findSiblingTransferList(brFile)

        // If no .transfer.list exists, cleanly perform Brotli-only decompression -> <prefix>.new.dat
        if (transferList == null) {
            val outDat = File(destDir, "$prefix.new.dat")
            return@withContext decompressBrotli(
                srcFile = brFile,
                destFile = outDat,
                isCancelled = isCancelled,
                onProgress = onProgress,
            )
        }

        var stage1File: File? = null
        val tempDatTarget = makeTempFile(File(destDir, "$prefix.new.dat"))
        val destImg = File(destDir, "$prefix.img")
        try {
            // Stage 1 (0%–55%): Brotli decompress -> <prefix>.new.dat.aviumtmp
            val stage1 = decompressBrotli(
                srcFile = brFile,
                destFile = tempDatTarget,
                isCancelled = isCancelled,
                onProgress = { p ->
                    val rawTotal = p.totalBytes.coerceAtLeast(1L)
                    val scaledTotal = ((rawTotal * 100L) / 55L).coerceAtLeast(rawTotal)
                    onProgress(
                        p.copy(
                            current = 0,
                            total = 2,
                            currentFileName = brFile.name,
                            bytesProcessed = p.bytesProcessed.coerceAtMost(rawTotal),
                            totalBytes = scaledTotal,
                        ),
                    )
                },
            )
            if (stage1.isFailure) {
                return@withContext Result.failure(
                    stage1.exceptionOrNull() ?: IllegalStateException("Brotli decompression failed"),
                )
            }
            stage1File = stage1.getOrThrow()

            if (isCancelled()) throw CancellationException("Operation cancelled")
            coroutineContext.ensureActive()

            // Stage 2 (55%–100%): sdat2img -> <prefix>.img (writes via .aviumtmp + unique commit)
            decompressNewDat(
                datFile = stage1File,
                transferListFile = transferList,
                destImgFile = destImg,
                isCancelled = isCancelled,
                onProgress = { p ->
                    val rawTotal = p.totalBytes.coerceAtLeast(1L)
                    val baseOffset = (rawTotal * 55L) / 45L
                    val scaledTotal = baseOffset + rawTotal
                    val scaledDone = (baseOffset + p.bytesProcessed).coerceAtMost(scaledTotal)
                    onProgress(
                        p.copy(
                            current = if (scaledDone >= scaledTotal) 2 else 1,
                            total = 2,
                            currentFileName = destImg.name,
                            bytesProcessed = scaledDone,
                            totalBytes = scaledTotal,
                        ),
                    )
                },
            )
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            Result.failure(t)
        } finally {
            runCatching { stage1File?.delete() }
            runCatching { tempDatTarget.delete() }
        }
    }

    // =========================================================================
    // Android img2sdat (.img / .simg -> .new.dat[.br] + v4 .transfer.list + .patch.dat)
    // =========================================================================

    suspend fun compressImgToNewDat(
        srcImgFile: File,
        destDir: File,
        outputBaseName: String = "",
        brotliCompress: Boolean = false,
        brotliQuality: Int = 6,
        isCancelled: () -> Boolean = { false },
        onProgress: (OperationProgress) -> Unit = {},
    ): Result<List<File>> = withContext(Dispatchers.IO) {
        if (!srcImgFile.exists() || !srcImgFile.isFile) {
            return@withContext Result.failure(
                IllegalArgumentException("Source image not found: ${srcImgFile.absolutePath}"),
            )
        }
        destDir.mkdirs()

        val rawBaseName = if (outputBaseName.isNotBlank()) {
            outputBaseName.trim()
        } else {
            deriveImageBaseName(srcImgFile.name)
        }
        val baseName = uniqueOtaBaseName(destDir, rawBaseName, brotliCompress)

        val transferListFinal = File(destDir, "$baseName.transfer.list")
        val patchDatFinal = File(destDir, "$baseName.patch.dat")
        val datFinal = File(destDir, "$baseName.new.dat")
        val brFinal = File(destDir, "$baseName.new.dat.br")

        val transferListFile = makeTempFile(transferListFinal)
        val patchDatFile = makeTempFile(patchDatFinal)
        val datFile = makeTempFile(datFinal)
        var brTempCommitted: File? = null

        fun cleanupAll() {
            runCatching { datFile.delete() }
            runCatching { transferListFile.delete() }
            runCatching { patchDatFile.delete() }
            runCatching { brTempCommitted?.delete() }
        }

        try {
            if (isCancelled()) throw CancellationException("Operation cancelled")
            coroutineContext.ensureActive()

            val isSparse = hasSparseMagic(srcImgFile)
            val newRanges = ArrayList<BlockRange>()
            val zeroRanges = ArrayList<BlockRange>()
            val tracker = ByteSpeedTracker()

            val stage1Progress: (Long, Long) -> Unit = { doneBytes, totalBytes ->
                val safeTotal = totalBytes.coerceAtLeast(1L)
                val safeDone = doneBytes.coerceIn(0L, safeTotal)
                val (speed, eta) = tracker.record(safeDone, safeTotal)
                if (brotliCompress) {
                    val scaledTotal = ((safeTotal * 100L) / 55L).coerceAtLeast(safeTotal)
                    onProgress(
                        OperationProgress(
                            label = "compress",
                            current = 0,
                            total = 2,
                            currentFileName = "$baseName.new.dat",
                            bytesProcessed = safeDone,
                            totalBytes = scaledTotal,
                            speedBytesPerSec = speed,
                            etaSeconds = eta,
                            cancellable = true,
                        ),
                    )
                } else {
                    onProgress(
                        OperationProgress(
                            label = "compress",
                            current = if (safeDone >= safeTotal) 1 else 0,
                            total = 1,
                            currentFileName = "$baseName.new.dat",
                            bytesProcessed = safeDone,
                            totalBytes = safeTotal,
                            speedBytesPerSec = speed,
                            etaSeconds = eta,
                            cancellable = true,
                        ),
                    )
                }
            }

            val totalBlocks: Long = BufferedOutputStream(FileOutputStream(datFile), IO_BUFFER_SIZE).use { datOut ->
                if (isSparse) {
                    packSparseImageToNewDat(
                        srcImgFile = srcImgFile,
                        datOut = datOut,
                        newRanges = newRanges,
                        zeroRanges = zeroRanges,
                        isCancelled = isCancelled,
                        onBytesProgress = stage1Progress,
                    )
                } else {
                    packRawImageToNewDat(
                        srcImgFile = srcImgFile,
                        datOut = datOut,
                        newRanges = newRanges,
                        zeroRanges = zeroRanges,
                        isCancelled = isCancelled,
                        onBytesProgress = stage1Progress,
                    )
                }
            }

            if (isCancelled()) throw CancellationException("Operation cancelled")
            coroutineContext.ensureActive()

            // Write Android OTA v4 transfer.list
            writeV4TransferList(
                transferListFile = transferListFile,
                totalBlocks = totalBlocks,
                newRanges = newRanges,
                zeroRanges = zeroRanges,
            )

            // Create 0-byte <base>.patch.dat
            FileOutputStream(patchDatFile).use { /* 0-byte empty patch file */ }

            if (!brotliCompress) {
                val committedDat = commitTempFile(datFile, datFinal)
                val committedTransfer = commitTempFile(transferListFile, transferListFinal)
                val committedPatch = commitTempFile(patchDatFile, patchDatFinal)
                return@withContext Result.success(listOf(committedDat, committedTransfer, committedPatch))
            }

            // Stage 2 (55%–100%): Brotli compress <base>.new.dat.aviumtmp -> <base>.new.dat.br
            val brTempTarget = makeTempFile(brFinal)
            try {
                val brResult = compressBrotli(
                    srcFile = datFile,
                    destFile = brTempTarget,
                    quality = brotliQuality,
                    isCancelled = isCancelled,
                    onProgress = { p ->
                        val rawTotal = p.totalBytes.coerceAtLeast(1L)
                        val baseOffset = (rawTotal * 55L) / 45L
                        val scaledTotal = baseOffset + rawTotal
                        val scaledDone = (baseOffset + p.bytesProcessed).coerceAtMost(scaledTotal)
                        onProgress(
                            p.copy(
                                current = if (scaledDone >= scaledTotal) 2 else 1,
                                total = 2,
                                currentFileName = brFinal.name,
                                bytesProcessed = scaledDone,
                                totalBytes = scaledTotal,
                            ),
                        )
                    },
                )
                if (brResult.isFailure) {
                    cleanupAll()
                    runCatching { brTempTarget.delete() }
                    return@withContext Result.failure(
                        brResult.exceptionOrNull() ?: IllegalStateException("Brotli compression failed"),
                    )
                }
                brTempCommitted = brResult.getOrThrow()
            } finally {
                runCatching { datFile.delete() }
            }

            val committedBr = commitTempFile(brTempCommitted!!, brFinal)
            brTempCommitted = null
            val committedTransfer = commitTempFile(transferListFile, transferListFinal)
            val committedPatch = commitTempFile(patchDatFile, patchDatFinal)
            Result.success(listOf(committedBr, committedTransfer, committedPatch))
        } catch (t: Throwable) {
            cleanupAll()
            if (t is CancellationException) throw t
            Result.failure(t)
        }
    }

    private suspend fun packRawImageToNewDat(
        srcImgFile: File,
        datOut: BufferedOutputStream,
        newRanges: MutableList<BlockRange>,
        zeroRanges: MutableList<BlockRange>,
        isCancelled: () -> Boolean,
        onBytesProgress: (Long, Long) -> Unit,
    ): Long {
        val fileLen = srcImgFile.length().coerceAtLeast(0L)
        val totalBlocks = (fileLen + BLOCK_SIZE_LONG - 1L) / BLOCK_SIZE_LONG
        val totalLogicalBytes = totalBlocks * BLOCK_SIZE_LONG

        onBytesProgress(0L, totalLogicalBytes)

        val buf = ByteArray(IO_BUFFER_SIZE)
        var blockIndex = 0L
        var lastEmitNs = System.nanoTime()

        BufferedInputStream(FileInputStream(srcImgFile), IO_BUFFER_SIZE).use { input ->
            while (blockIndex < totalBlocks) {
                if (isCancelled()) throw CancellationException("img2sdat cancelled")
                coroutineContext.ensureActive()

                val bytesRead = readFullyOrEof(input, buf, 0, buf.size)
                if (bytesRead <= 0) break

                val paddedLen = ((bytesRead + BLOCK_SIZE - 1) / BLOCK_SIZE) * BLOCK_SIZE
                if (paddedLen > bytesRead) {
                    buf.fill(0, bytesRead, paddedLen)
                }

                var off = 0
                while (off < paddedLen && blockIndex < totalBlocks) {
                    if (isAllZeroBlock(buf, off, BLOCK_SIZE)) {
                        appendRange(zeroRanges, blockIndex, blockIndex + 1L)
                    } else {
                        datOut.write(buf, off, BLOCK_SIZE)
                        appendRange(newRanges, blockIndex, blockIndex + 1L)
                    }
                    blockIndex++
                    off += BLOCK_SIZE
                }

                val nowNs = System.nanoTime()
                if (nowNs - lastEmitNs >= PROGRESS_INTERVAL_NS) {
                    lastEmitNs = nowNs
                    onBytesProgress(blockIndex * BLOCK_SIZE_LONG, totalLogicalBytes)
                }
            }
        }

        datOut.flush()
        onBytesProgress(totalLogicalBytes, totalLogicalBytes)
        return totalBlocks
    }

    private suspend fun packSparseImageToNewDat(
        srcImgFile: File,
        datOut: BufferedOutputStream,
        newRanges: MutableList<BlockRange>,
        zeroRanges: MutableList<BlockRange>,
        isCancelled: () -> Boolean,
        onBytesProgress: (Long, Long) -> Unit,
    ): Long {
        BufferedInputStream(FileInputStream(srcImgFile), IO_BUFFER_SIZE).use { input ->
            val hdrBytes = ByteArray(SPARSE_HEADER_MIN_SIZE)
            if (readFullyOrEof(input, hdrBytes, 0, SPARSE_HEADER_MIN_SIZE) < SPARSE_HEADER_MIN_SIZE) {
                throw EOFException("Truncated Android sparse header in ${srcImgFile.name}")
            }
            val hdr = ByteBuffer.wrap(hdrBytes).order(ByteOrder.LITTLE_ENDIAN)
            val magic = hdr.int
            if (magic != SPARSE_HEADER_MAGIC) {
                throw IllegalArgumentException("Invalid sparse image magic")
            }
            val majorVersion = hdr.short.toInt() and 0xFFFF
            hdr.short // minorVersion
            val fileHdrSz = hdr.short.toInt() and 0xFFFF
            val chunkHdrSz = hdr.short.toInt() and 0xFFFF
            val blkSz = hdr.int.toLong() and 0xFFFFFFFFL
            val totalSparseBlks = hdr.int.toLong() and 0xFFFFFFFFL
            val totalChunks = hdr.int.toLong() and 0xFFFFFFFFL
            hdr.int // imageChecksum

            if (majorVersion != 1 || fileHdrSz < SPARSE_HEADER_MIN_SIZE || chunkHdrSz < SPARSE_CHUNK_HEADER_MIN_SIZE) {
                throw IllegalArgumentException(
                    "Unsupported sparse header (v$majorVersion, hdr=$fileHdrSz, chunkHdr=$chunkHdrSz)",
                )
            }
            if (blkSz <= 0L || blkSz % 4L != 0L) {
                throw IllegalArgumentException("Invalid sparse block size: $blkSz")
            }
            if (fileHdrSz > SPARSE_HEADER_MIN_SIZE) {
                skipExactly(input, (fileHdrSz - SPARSE_HEADER_MIN_SIZE).toLong())
            }

            val totalLogicalBytes = totalSparseBlks * blkSz
            val total4kBlocks = (totalLogicalBytes + BLOCK_SIZE_LONG - 1L) / BLOCK_SIZE_LONG
            onBytesProgress(0L, totalLogicalBytes)

            val chunkHdrBytes = ByteArray(SPARSE_CHUNK_HEADER_MIN_SIZE)
            val extraChunkHdrBytes = (chunkHdrSz - SPARSE_CHUNK_HEADER_MIN_SIZE).toLong()
            var lastEmitNs = System.nanoTime()

            if (blkSz % BLOCK_SIZE_LONG == 0L) {
                // Fast zero-copy block-aligned path (standard 4096-byte and 4K-multiple sparse blocks).
                val subBlocksPerSparse = blkSz / BLOCK_SIZE_LONG
                val ioBuf = ByteArray(IO_BUFFER_SIZE)
                val fillBlock = ByteArray(BLOCK_SIZE)
                val fillWord = ByteArray(4)
                var current4kBlock = 0L

                for (chunkIdx in 0L until totalChunks) {
                    if (isCancelled()) throw CancellationException("img2sdat cancelled")
                    coroutineContext.ensureActive()

                    if (readFullyOrEof(input, chunkHdrBytes, 0, SPARSE_CHUNK_HEADER_MIN_SIZE) < SPARSE_CHUNK_HEADER_MIN_SIZE) {
                        throw EOFException("Truncated sparse chunk header at chunk $chunkIdx")
                    }
                    if (extraChunkHdrBytes > 0L) {
                        skipExactly(input, extraChunkHdrBytes)
                    }
                    val ch = ByteBuffer.wrap(chunkHdrBytes).order(ByteOrder.LITTLE_ENDIAN)
                    val chunkType = ch.short.toInt() and 0xFFFF
                    ch.short // reserved
                    val chunkSparseBlks = ch.int.toLong() and 0xFFFFFFFFL
                    val chunkTotalSz = ch.int.toLong() and 0xFFFFFFFFL
                    val payloadBytes = (chunkTotalSz - chunkHdrSz.toLong()).coerceAtLeast(0L)
                    val chunk4kBlocks = chunkSparseBlks * subBlocksPerSparse

                    when (chunkType) {
                        CHUNK_TYPE_DONT_CARE -> {
                            if (payloadBytes > 0L) skipExactly(input, payloadBytes)
                            if (chunk4kBlocks > 0L) {
                                appendRange(zeroRanges, current4kBlock, current4kBlock + chunk4kBlocks)
                                current4kBlock += chunk4kBlocks
                            }
                        }
                        CHUNK_TYPE_FILL -> {
                            if (payloadBytes < 4L) {
                                throw EOFException("Truncated FILL chunk payload at chunk $chunkIdx")
                            }
                            if (readFullyOrEof(input, fillWord, 0, 4) < 4) {
                                throw EOFException("Unexpected EOF reading FILL value at chunk $chunkIdx")
                            }
                            if (payloadBytes > 4L) {
                                skipExactly(input, payloadBytes - 4L)
                            }
                            val isZeroFill = (
                                fillWord[0].toInt() or
                                    fillWord[1].toInt() or
                                    fillWord[2].toInt() or
                                    fillWord[3].toInt()
                                ) == 0
                            if (chunk4kBlocks > 0L) {
                                if (isZeroFill) {
                                    appendRange(zeroRanges, current4kBlock, current4kBlock + chunk4kBlocks)
                                    current4kBlock += chunk4kBlocks
                                } else {
                                    var off = 0
                                    while (off < BLOCK_SIZE) {
                                        fillBlock[off] = fillWord[0]
                                        fillBlock[off + 1] = fillWord[1]
                                        fillBlock[off + 2] = fillWord[2]
                                        fillBlock[off + 3] = fillWord[3]
                                        off += 4
                                    }
                                    appendRange(newRanges, current4kBlock, current4kBlock + chunk4kBlocks)
                                    var remBlocks = chunk4kBlocks
                                    while (remBlocks > 0L) {
                                        if (isCancelled()) throw CancellationException("img2sdat cancelled")
                                        coroutineContext.ensureActive()
                                        datOut.write(fillBlock, 0, BLOCK_SIZE)
                                        current4kBlock++
                                        remBlocks--
                                        val nowNs = System.nanoTime()
                                        if (nowNs - lastEmitNs >= PROGRESS_INTERVAL_NS) {
                                            lastEmitNs = nowNs
                                            onBytesProgress(current4kBlock * BLOCK_SIZE_LONG, totalLogicalBytes)
                                        }
                                    }
                                }
                            }
                        }
                        CHUNK_TYPE_RAW -> {
                            val expectedBytes = chunk4kBlocks * BLOCK_SIZE_LONG
                            var remaining = expectedBytes
                            while (remaining > 0L) {
                                if (isCancelled()) throw CancellationException("img2sdat cancelled")
                                coroutineContext.ensureActive()

                                val toRead = minOf(remaining, ioBuf.size.toLong()).toInt()
                                val n = readFullyOrEof(input, ioBuf, 0, toRead)
                                if (n < toRead) {
                                    throw EOFException("Unexpected EOF in RAW sparse chunk $chunkIdx")
                                }
                                var off = 0
                                while (off < n) {
                                    if (isAllZeroBlock(ioBuf, off, BLOCK_SIZE)) {
                                        appendRange(zeroRanges, current4kBlock, current4kBlock + 1L)
                                    } else {
                                        datOut.write(ioBuf, off, BLOCK_SIZE)
                                        appendRange(newRanges, current4kBlock, current4kBlock + 1L)
                                    }
                                    current4kBlock++
                                    off += BLOCK_SIZE
                                }
                                remaining -= n.toLong()
                                val nowNs = System.nanoTime()
                                if (nowNs - lastEmitNs >= PROGRESS_INTERVAL_NS) {
                                    lastEmitNs = nowNs
                                    onBytesProgress(current4kBlock * BLOCK_SIZE_LONG, totalLogicalBytes)
                                }
                            }
                            if (payloadBytes > expectedBytes) {
                                skipExactly(input, payloadBytes - expectedBytes)
                            }
                        }
                        CHUNK_TYPE_CRC32 -> {
                            if (payloadBytes > 0L) skipExactly(input, payloadBytes)
                        }
                        else -> {
                            throw IllegalArgumentException(
                                "Unknown sparse chunk type 0x${chunkType.toString(16)} at chunk $chunkIdx",
                            )
                        }
                    }

                    val nowNs = System.nanoTime()
                    if (nowNs - lastEmitNs >= PROGRESS_INTERVAL_NS) {
                        lastEmitNs = nowNs
                        onBytesProgress(current4kBlock * BLOCK_SIZE_LONG, totalLogicalBytes)
                    }
                }

                if (current4kBlock < total4kBlocks) {
                    appendRange(zeroRanges, current4kBlock, total4kBlocks)
                }
            } else {
                // Streaming accumulator for non-4K-multiple sparse block sizes (zero temp file).
                val blockAcc = ByteArray(BLOCK_SIZE)
                var accPos = 0
                var current4kBlock = 0L
                val fillWord = ByteArray(4)
                val ioBuf = ByteArray(IO_BUFFER_SIZE)

                fun flushAccBlock() {
                    if (isAllZeroBlock(blockAcc, 0, BLOCK_SIZE)) {
                        appendRange(zeroRanges, current4kBlock, current4kBlock + 1L)
                    } else {
                        datOut.write(blockAcc, 0, BLOCK_SIZE)
                        appendRange(newRanges, current4kBlock, current4kBlock + 1L)
                    }
                    current4kBlock++
                    accPos = 0
                }

                fun feedZeroBytes(count: Long) {
                    var rem = count
                    if (accPos > 0) {
                        val take = minOf(rem, (BLOCK_SIZE - accPos).toLong()).toInt()
                        blockAcc.fill(0, accPos, accPos + take)
                        accPos += take
                        rem -= take.toLong()
                        if (accPos == BLOCK_SIZE) flushAccBlock()
                    }
                    val fullZeroBlocks = rem / BLOCK_SIZE_LONG
                    if (fullZeroBlocks > 0L) {
                        appendRange(zeroRanges, current4kBlock, current4kBlock + fullZeroBlocks)
                        current4kBlock += fullZeroBlocks
                        rem -= fullZeroBlocks * BLOCK_SIZE_LONG
                    }
                    if (rem > 0L) {
                        val tail = rem.toInt()
                        blockAcc.fill(0, 0, tail)
                        accPos = tail
                    }
                }

                fun feedBytes(src: ByteArray, offset: Int, len: Int) {
                    var pos = offset
                    var rem = len
                    while (rem > 0) {
                        val take = minOf(rem, BLOCK_SIZE - accPos)
                        System.arraycopy(src, pos, blockAcc, accPos, take)
                        accPos += take
                        pos += take
                        rem -= take
                        if (accPos == BLOCK_SIZE) flushAccBlock()
                    }
                }

                for (chunkIdx in 0L until totalChunks) {
                    if (isCancelled()) throw CancellationException("img2sdat cancelled")
                    coroutineContext.ensureActive()

                    if (readFullyOrEof(input, chunkHdrBytes, 0, SPARSE_CHUNK_HEADER_MIN_SIZE) < SPARSE_CHUNK_HEADER_MIN_SIZE) {
                        throw EOFException("Truncated sparse chunk header at chunk $chunkIdx")
                    }
                    if (extraChunkHdrBytes > 0L) skipExactly(input, extraChunkHdrBytes)
                    val ch = ByteBuffer.wrap(chunkHdrBytes).order(ByteOrder.LITTLE_ENDIAN)
                    val chunkType = ch.short.toInt() and 0xFFFF
                    ch.short
                    val chunkSparseBlks = ch.int.toLong() and 0xFFFFFFFFL
                    val chunkTotalSz = ch.int.toLong() and 0xFFFFFFFFL
                    val payloadBytes = (chunkTotalSz - chunkHdrSz.toLong()).coerceAtLeast(0L)
                    val chunkOutBytes = chunkSparseBlks * blkSz

                    when (chunkType) {
                        CHUNK_TYPE_DONT_CARE -> {
                            if (payloadBytes > 0L) skipExactly(input, payloadBytes)
                            feedZeroBytes(chunkOutBytes)
                        }
                        CHUNK_TYPE_FILL -> {
                            if (payloadBytes < 4L || readFullyOrEof(input, fillWord, 0, 4) < 4) {
                                throw EOFException("Truncated FILL chunk at chunk $chunkIdx")
                            }
                            if (payloadBytes > 4L) skipExactly(input, payloadBytes - 4L)
                            val isZeroFill = (
                                fillWord[0].toInt() or
                                    fillWord[1].toInt() or
                                    fillWord[2].toInt() or
                                    fillWord[3].toInt()
                                ) == 0
                            if (isZeroFill) {
                                feedZeroBytes(chunkOutBytes)
                            } else {
                                var off = 0
                                while (off < ioBuf.size) {
                                    ioBuf[off] = fillWord[0]
                                    ioBuf[off + 1] = fillWord[1]
                                    ioBuf[off + 2] = fillWord[2]
                                    ioBuf[off + 3] = fillWord[3]
                                    off += 4
                                }
                                var rem = chunkOutBytes
                                while (rem > 0L) {
                                    if (isCancelled()) throw CancellationException("img2sdat cancelled")
                                    coroutineContext.ensureActive()
                                    val step = minOf(rem, ioBuf.size.toLong()).toInt()
                                    feedBytes(ioBuf, 0, step)
                                    rem -= step.toLong()
                                }
                            }
                        }
                        CHUNK_TYPE_RAW -> {
                            var rem = chunkOutBytes
                            while (rem > 0L) {
                                if (isCancelled()) throw CancellationException("img2sdat cancelled")
                                coroutineContext.ensureActive()
                                val step = minOf(rem, ioBuf.size.toLong()).toInt()
                                val n = readFullyOrEof(input, ioBuf, 0, step)
                                if (n < step) throw EOFException("Unexpected EOF in RAW sparse chunk $chunkIdx")
                                feedBytes(ioBuf, 0, n)
                                rem -= n.toLong()
                            }
                            if (payloadBytes > chunkOutBytes) skipExactly(input, payloadBytes - chunkOutBytes)
                        }
                        CHUNK_TYPE_CRC32 -> {
                            if (payloadBytes > 0L) skipExactly(input, payloadBytes)
                        }
                        else -> {
                            throw IllegalArgumentException(
                                "Unknown sparse chunk type 0x${chunkType.toString(16)}",
                            )
                        }
                    }

                    val nowNs = System.nanoTime()
                    if (nowNs - lastEmitNs >= PROGRESS_INTERVAL_NS) {
                        lastEmitNs = nowNs
                        onBytesProgress(current4kBlock * BLOCK_SIZE_LONG + accPos, totalLogicalBytes)
                    }
                }

                if (accPos > 0) {
                    blockAcc.fill(0, accPos, BLOCK_SIZE)
                    flushAccBlock()
                }
            }

            datOut.flush()
            onBytesProgress(totalLogicalBytes, totalLogicalBytes)
            return total4kBlocks
        }
    }

    private fun writeV4TransferList(
        transferListFile: File,
        totalBlocks: Long,
        newRanges: List<BlockRange>,
        zeroRanges: List<BlockRange>,
    ) {
        BufferedWriter(
            OutputStreamWriter(FileOutputStream(transferListFile), StandardCharsets.UTF_8),
        ).use { w ->
            w.write("4\n")
            w.write("$totalBlocks\n")
            w.write("0\n")
            w.write("0\n")

            writeSplitTransferCommands(w, "new", newRanges)
            writeSplitTransferCommands(w, "zero", zeroRanges)
        }
    }

    private fun writeSplitTransferCommands(
        writer: BufferedWriter,
        cmd: String,
        ranges: List<BlockRange>,
    ) {
        if (ranges.isEmpty()) return
        val batch = ArrayList<BlockRange>()
        var batchBlocks = 0L

        fun flushBatch() {
            if (batch.isEmpty()) return
            writer.write(cmd)
            writer.write(' '.code)
            writer.write((batch.size * 2).toString())
            for (r in batch) {
                writer.write(','.code)
                writer.write(r.begin.toString())
                writer.write(','.code)
                writer.write(r.end.toString())
            }
            writer.write('\n'.code)
            batch.clear()
            batchBlocks = 0L
        }

        for (r in ranges) {
            var cur = r.begin
            val end = r.end
            while (cur < end) {
                val capacity = MAX_BLOCKS_PER_TRANSFER_CMD - batchBlocks
                val take = minOf(end - cur, capacity)
                batch.add(BlockRange(cur, cur + take))
                batchBlocks += take
                cur += take
                if (batchBlocks >= MAX_BLOCKS_PER_TRANSFER_CMD) {
                    flushBatch()
                }
            }
        }
        flushBatch()
    }

    // =========================================================================
    // Low-Level Helpers
    // =========================================================================

    private fun appendRange(list: MutableList<BlockRange>, begin: Long, end: Long) {
        if (end <= begin) return
        val last = list.lastOrNull()
        if (last != null && last.end == begin) {
            last.end = end
        } else {
            list.add(BlockRange(begin, end))
        }
    }

    private fun hasSparseMagic(file: File): Boolean {
        if (file.length() < SPARSE_HEADER_MIN_SIZE.toLong()) return false
        return runCatching {
            val magicBytes = ByteArray(4)
            FileInputStream(file).use { fis ->
                if (readFullyOrEof(fis, magicBytes, 0, 4) < 4) return false
            }
            val magic = ByteBuffer.wrap(magicBytes).order(ByteOrder.LITTLE_ENDIAN).int
            magic == SPARSE_HEADER_MAGIC
        }.getOrDefault(false)
    }

    private fun deriveImageBaseName(fileName: String): String {
        val lower = fileName.lowercase(Locale.ROOT)
        val suffixes = listOf(".new.dat.br", ".new.dat", ".simg", ".img", ".raw")
        for (s in suffixes) {
            if (lower.endsWith(s) && fileName.length > s.length) {
                return fileName.dropLast(s.length)
            }
        }
        val dot = fileName.lastIndexOf('.')
        return if (dot > 0) fileName.substring(0, dot) else fileName
    }

    internal fun isAllZeroBlock(buf: ByteArray, offset: Int, length: Int): Boolean {
        var i = offset
        val end = offset + length
        val end8 = end - 7
        while (i < end8) {
            val combined = buf[i].toInt() or
                buf[i + 1].toInt() or
                buf[i + 2].toInt() or
                buf[i + 3].toInt() or
                buf[i + 4].toInt() or
                buf[i + 5].toInt() or
                buf[i + 6].toInt() or
                buf[i + 7].toInt()
            if (combined != 0) return false
            i += 8
        }
        while (i < end) {
            if (buf[i].toInt() != 0) return false
            i++
        }
        return true
    }

    private fun readFullyOrEof(input: InputStream, buf: ByteArray, offset: Int, length: Int): Int {
        var total = 0
        while (total < length) {
            val n = input.read(buf, offset + total, length - total)
            if (n < 0) break
            total += n
        }
        return total
    }

    private fun makeTempFile(destFile: File): File {
        val parent = destFile.parentFile ?: File(".")
        var candidate = File(parent, "${destFile.name}.aviumtmp")
        var idx = 1
        while (candidate.exists()) {
            candidate = File(parent, "${destFile.name}.aviumtmp.$idx")
            idx++
        }
        return candidate
    }

    private fun uniqueFile(destFile: File): File {
        if (!destFile.exists()) return destFile
        val parent = destFile.parentFile ?: File(".")
        val name = destFile.name
        val lower = name.lowercase(Locale.ROOT)
        val compoundSuffix = listOf(".new.dat.br", ".new.dat", ".transfer.list", ".patch.dat")
            .firstOrNull { lower.endsWith(it) }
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

    private fun uniqueOtaBaseName(destDir: File, rawBase: String, brotliCompress: Boolean): String {
        fun collides(base: String): Boolean {
            if (File(destDir, "$base.transfer.list").exists()) return true
            if (File(destDir, "$base.patch.dat").exists()) return true
            return if (brotliCompress) {
                File(destDir, "$base.new.dat.br").exists()
            } else {
                File(destDir, "$base.new.dat").exists()
            }
        }
        if (!collides(rawBase)) return rawBase
        var counter = 1
        while (collides("$rawBase ($counter)")) {
            counter++
        }
        return "$rawBase ($counter)"
    }

    private fun commitTempFile(tempFile: File, desiredDest: File): File {
        val finalDest = uniqueFile(desiredDest)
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

    private fun skipExactly(input: InputStream, bytesToSkip: Long) {
        var rem = bytesToSkip
        while (rem > 0L) {
            val skipped = input.skip(rem)
            if (skipped > 0L) {
                rem -= skipped
            } else {
                if (input.read() < 0) {
                    throw EOFException("Unexpected EOF while skipping $bytesToSkip bytes")
                }
                rem--
            }
        }
    }
}
