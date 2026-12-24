// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0

package org.avium.files.data

import android.system.Os
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.coroutineContext

enum class ErofsCompression(
    val cliArg: String?,
    val displayName: String,
    val minLevel: Int,
    val maxLevel: Int,
    val defaultLevel: Int,
) {
    NONE(null, "None (Uncompressed)", 0, 0, 0),
    LZ4("lz4", "LZ4", 0, 0, 0),
    LZ4HC("lz4hc", "LZ4HC", 1, 12, 9),
    LZMA("lzma", "LZMA", 0, 9, 6),
    DEFLATE("deflate", "Deflate", 0, 9, 6),
    ZSTD("zstd", "ZSTD", 0, 22, 6),
}

data class ErofsPackOptions(
    val compression: ErofsCompression = ErofsCompression.LZ4HC,
    val compressionLevel: Int = 9,
    val threads: Int = 0, // 0 = auto
    val clusterSizeBytes: Int = 4096, // 4096, 8192, 16384, 32768, 65536
    val volumeLabel: String = "",
    val legacyCompress: Boolean = false,
    val forceRootUidGid: Boolean = true,
)

data class Ext4PackOptions(
    val sizeMb: Long = 0L, // 0 = auto (source size * 1.25 + 16 MiB, min 16 MiB)
    val volumeLabel: String = "",
    val enableJournal: Boolean = false,
    val convertToSparse: Boolean = false, // convert output .img -> Android sparse .simg via built-in img2simg!
)

/**
 * Filesystem image packer & pure-Kotlin Android sparse converter:
 * - EROFS packing via `mkfs.erofs` (compression algorithm, level, multi-threaded `--workers`, pcluster, label)
 * - EXT4 packing via `mke2fs -t ext4 -d <dir>` (auto/custom size, label, journal toggle, optional `.simg` sparse output)
 * - Pure-Kotlin `img2simg` (`convertRawToSparse`) with zero external dependencies (Android 10–16)
 * - Works BOTH without Root on user-accessible folders AND via [PrivilegedBackend] on Root-protected folders.
 */
object FsImagePacker {

    private const val BLOCK_SIZE: Int = 4096
    private const val BLOCK_SIZE_LONG: Long = 4096L
    private const val IO_BUFFER_SIZE: Int = 256 * 1024 // 64 blocks
    private const val RAW_CHUNK_MAX_BLOCKS: Int = 256 // 1 MiB per RAW sparse chunk
    private const val DONT_CARE_MAX_BLOCKS: Long = 0x7FFFFFFFL
    private const val POLL_INTERVAL_MS: Long = 150L
    private const val PROGRESS_INTERVAL_NS: Long = 80_000_000L

    private const val SPARSE_HEADER_MAGIC: Int = 0xED26FF3A.toInt()
    private const val SPARSE_HEADER_SIZE: Int = 28
    private const val SPARSE_CHUNK_HEADER_SIZE: Int = 12
    private const val CHUNK_TYPE_RAW: Short = 0xCAC1.toShort()
    private const val CHUNK_TYPE_DONT_CARE: Short = 0xCAC3.toShort()

    private val MKFS_EROFS_CANDIDATES = listOf(
        "/system/bin/mkfs.erofs",
        "/vendor/bin/mkfs.erofs",
        "/apex/com.avium.mountmanager/bin/mkfs.erofs",
        "/system_ext/bin/mkfs.erofs",
    )

    private val MKE2FS_CANDIDATES = listOf(
        "/system/bin/mke2fs",
        "/vendor/bin/mke2fs",
        "/apex/com.avium.mountmanager/bin/mke2fs",
        "/system_ext/bin/mke2fs",
    )

    private val MKE2FS_CONFIG_PATH = "/system/etc/mke2fs.conf"

    private val erofsWorkersSupportCache = ConcurrentHashMap<String, Boolean>()
    private val erofsAlgorithmsSupportCache = ConcurrentHashMap<String, Set<ErofsCompression>>()

    private data class DirSizeEstimate(
        val totalBytes: Long,
        val entryCount: Long,
        val encounteredUnreadable: Boolean,
    )

    private data class ExecOutcome(
        val exitCode: Int,
        val output: String,
    )

    private class SpeedTracker {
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
    // Binary Discovery
    // =========================================================================

    suspend fun findMkfsErofsBinary(backend: PrivilegedBackend? = null): String? =
        findBinary(MKFS_EROFS_CANDIDATES, backend)

    suspend fun findMke2fsBinary(backend: PrivilegedBackend? = null): String? =
        findBinary(MKE2FS_CANDIDATES, backend)

    private suspend fun findBinary(candidates: List<String>, backend: PrivilegedBackend?): String? =
        withContext(Dispatchers.IO) {
            for (path in candidates) {
                val f = File(path)
                if (f.exists() && f.canExecute()) {
                    return@withContext path
                }
            }
            if (backend != null && backend.capabilities.value.hasRoot) {
                val quotedList = candidates.joinToString(" ") { shellQuote(it) }
                val res = backend.runRoot(
                    "for p in $quotedList; do if [ -x \"\$p\" ]; then echo \"\$p\"; exit 0; fi; done; exit 1",
                    timeoutSec = 10L,
                )
                if (res.isSuccess) {
                    val found = res.stdout.lineSequence().firstOrNull { it.isNotBlank() }?.trim()
                    if (!found.isNullOrEmpty()) return@withContext found
                }
            }
            null
        }

    private suspend fun supportsMkfsErofsWorkers(
        binaryPath: String,
        backend: PrivilegedBackend?,
    ): Boolean {
        erofsWorkersSupportCache[binaryPath]?.let { return it }
        val supported = withContext(Dispatchers.IO) {
            val directOut = runCatching {
                val proc = ProcessBuilder(binaryPath, "--help")
                    .redirectErrorStream(true)
                    .start()
                val text = proc.inputStream.bufferedReader().use { it.readText() }
                proc.waitFor()
                text
            }.getOrNull()

            if (!directOut.isNullOrEmpty()) {
                directOut.contains("--workers")
            } else if (backend != null && backend.capabilities.value.hasRoot) {
                val res = backend.runRoot("${shellQuote(binaryPath)} --help 2>&1", timeoutSec = 10L)
                res.combinedOutput.contains("--workers")
            } else {
                false
            }
        }
        erofsWorkersSupportCache[binaryPath] = supported
        return supported
    }

    suspend fun probeSupportedErofsAlgorithms(
        backend: PrivilegedBackend? = null,
    ): Set<ErofsCompression> {
        val binaryPath = findMkfsErofsBinary(backend) ?: return setOf(ErofsCompression.NONE)
        erofsAlgorithmsSupportCache[binaryPath]?.let { return it }

        val helpText = withContext(Dispatchers.IO) {
            val directOut = runCatching {
                val proc = ProcessBuilder(binaryPath, "--help")
                    .redirectErrorStream(true)
                    .start()
                val text = proc.inputStream.bufferedReader().use { it.readText() }
                proc.waitFor()
                text
            }.getOrNull()

            if (!directOut.isNullOrBlank()) {
                directOut
            } else if (backend != null && backend.capabilities.value.hasRoot) {
                backend.runRoot("${shellQuote(binaryPath)} --help 2>&1", timeoutSec = 10L).combinedOutput
            } else {
                ""
            }
        }

        val detected = LinkedHashSet<ErofsCompression>()
        detected.add(ErofsCompression.NONE)
        if (helpText.isNotBlank()) {
            val hasLz4hc = Regex("""\blz4hc\b""", RegexOption.IGNORE_CASE).containsMatchIn(helpText)
            val hasLz4 = hasLz4hc || Regex("""\blz4\b""", RegexOption.IGNORE_CASE).containsMatchIn(helpText)
            val hasLzma = Regex("""\blzma\b""", RegexOption.IGNORE_CASE).containsMatchIn(helpText)
            val hasDeflate = Regex("""\bdeflate\b""", RegexOption.IGNORE_CASE).containsMatchIn(helpText)
            val hasZstd = Regex("""\bzstd\b""", RegexOption.IGNORE_CASE).containsMatchIn(helpText)
            if (hasLz4) detected.add(ErofsCompression.LZ4)
            if (hasLz4hc) detected.add(ErofsCompression.LZ4HC)
            if (hasLzma) detected.add(ErofsCompression.LZMA)
            if (hasDeflate) detected.add(ErofsCompression.DEFLATE)
            if (hasZstd) detected.add(ErofsCompression.ZSTD)
        }
        // Fallback when mkfs.erofs --help omits compressor listing
        if (detected.size == 1) {
            detected.add(ErofsCompression.LZ4)
            detected.add(ErofsCompression.LZ4HC)
        }

        erofsAlgorithmsSupportCache[binaryPath] = detected
        return detected
    }

    suspend fun estimateDirectorySizeBytes(
        dir: File,
        backend: PrivilegedBackend? = null,
    ): Long = withContext(Dispatchers.IO) {
        estimateDirectorySize(dir, backend).totalBytes
    }

    // =========================================================================
    // EROFS Image Packing (mkfs.erofs)
    // =========================================================================

    suspend fun packDirectoryToErofs(
        sourceDir: File,
        destImg: File,
        options: ErofsPackOptions = ErofsPackOptions(),
        backend: PrivilegedBackend? = null,
        isCancelled: () -> Boolean = { false },
        onProgress: (OperationProgress) -> Unit = {},
    ): Result<File> = withContext(Dispatchers.IO) {
        var usedRoot = false
        try {
            if (isCancelled()) throw CancellationException("EROFS packing cancelled")
            coroutineContext.ensureActive()

            val binaryPath = findMkfsErofsBinary(backend)
                ?: return@withContext Result.failure(
                    IllegalStateException("mkfs.erofs binary not found on this device"),
                )

            val hasRoot = backend != null && backend.capabilities.value.hasRoot
            val estimate = estimateDirectorySize(sourceDir, backend)
            val estimatedTotalBytes = estimate.totalBytes.coerceAtLeast(1L)

            val parentDir = destImg.parentFile
            val canRunDirect = sourceDir.exists() &&
                sourceDir.isDirectory &&
                sourceDir.canRead() &&
                !estimate.encounteredUnreadable &&
                File(binaryPath).canExecute() &&
                (parentDir == null || parentDir.exists() && parentDir.canWrite() || parentDir.mkdirs())

            if (!canRunDirect && !hasRoot) {
                return@withContext Result.failure(
                    SecurityException("Permission denied accessing ${sourceDir.absolutePath} or ${destImg.absolutePath}"),
                )
            }

            val tempImg = makeTempFile(destImg)
            try {
                if (canRunDirect) {
                    parentDir?.mkdirs()
                    runCatching { if (tempImg.exists()) tempImg.delete() }
                } else {
                    usedRoot = true
                    if (parentDir != null) {
                        backend!!.runRoot("mkdir -p ${shellQuote(parentDir.absolutePath)}", timeoutSec = 15L)
                    }
                    backend!!.runRoot("rm -f ${shellQuote(tempImg.absolutePath)}", timeoutSec = 15L)
                }

                val argv = buildList {
                    add(binaryPath)
                    val algo = options.compression.cliArg
                    if (algo != null) {
                        if (options.compression.maxLevel > 0) {
                            val level = options.compressionLevel.coerceIn(
                                options.compression.minLevel,
                                options.compression.maxLevel,
                            )
                            add("-z$algo,$level")
                        } else {
                            add("-z$algo")
                        }
                    }
                    if (options.clusterSizeBytes > 4096) {
                        add("-C${options.clusterSizeBytes}")
                    }
                    if (options.volumeLabel.isNotBlank()) {
                        add("-L")
                        add(options.volumeLabel.trim())
                    }
                    if (options.legacyCompress) {
                        add("-E")
                        add("legacy-compress")
                    }
                    if (options.forceRootUidGid) {
                        add("--force-uid=0")
                        add("--force-gid=0")
                    }
                    val threadCount = if (options.threads > 0) {
                        options.threads
                    } else {
                        Runtime.getRuntime().availableProcessors().coerceIn(1, 8)
                    }
                    if (threadCount > 1 && supportsMkfsErofsWorkers(binaryPath, backend)) {
                        add("--workers=$threadCount")
                    }
                    add(tempImg.absolutePath)
                    add(sourceDir.absolutePath)
                }

                val tracker = SpeedTracker()
                onProgress(
                    OperationProgress(
                        label = "pack_erofs",
                        current = 0,
                        total = 1,
                        currentFileName = destImg.name,
                        bytesProcessed = 0L,
                        totalBytes = estimatedTotalBytes,
                        cancellable = true,
                    ),
                )

                var outcome: ExecOutcome = if (canRunDirect) {
                    runDirectWithMonitor(
                        argv = argv,
                        env = emptyMap(),
                        monitoredFile = tempImg,
                        useAllocatedBlocks = false,
                        estimatedTotalBytes = estimatedTotalBytes,
                        label = "pack_erofs",
                        displayName = destImg.name,
                        tracker = tracker,
                        isCancelled = isCancelled,
                        onProgress = onProgress,
                    )
                } else {
                    usedRoot = true
                    runRootWithMonitor(
                        backend = backend!!,
                        argv = argv,
                        env = emptyMap(),
                        monitoredFile = tempImg,
                        useAllocatedBlocks = false,
                        estimatedTotalBytes = estimatedTotalBytes,
                        label = "pack_erofs",
                        displayName = destImg.name,
                        tracker = tracker,
                        isCancelled = isCancelled,
                        onProgress = onProgress,
                    )
                }

                // If direct execution hit EACCES / permission denied on a nested file and Root is available, retry via Root.
                if (canRunDirect && outcome.exitCode != 0 && hasRoot && isPermissionError(outcome.output)) {
                    usedRoot = true
                    backend!!.runRoot("rm -f ${shellQuote(tempImg.absolutePath)}", timeoutSec = 15L)
                    outcome = runRootWithMonitor(
                        backend = backend,
                        argv = argv,
                        env = emptyMap(),
                        monitoredFile = tempImg,
                        useAllocatedBlocks = false,
                        estimatedTotalBytes = estimatedTotalBytes,
                        label = "pack_erofs",
                        displayName = destImg.name,
                        tracker = tracker,
                        isCancelled = isCancelled,
                        onProgress = onProgress,
                    )
                }

                if (isCancelled()) {
                    deleteTargetFile(tempImg, if (usedRoot) backend else null)
                    throw CancellationException("EROFS packing cancelled")
                }
                if (outcome.exitCode != 0) {
                    deleteTargetFile(tempImg, if (usedRoot) backend else null)
                    val detail = outcome.output.trim().ifEmpty { "exitCode=${outcome.exitCode}" }
                    return@withContext Result.failure(
                        IllegalStateException("mkfs.erofs failed: $detail"),
                    )
                }

                val committed = commitTempTarget(tempImg, destImg, if (usedRoot) backend else null)
                val finalBytes = readFileSizeBestEffort(committed, false, if (usedRoot) backend else null)
                    .coerceAtLeast(1L)
                val (finalSpeed, _) = tracker.record(finalBytes, finalBytes)
                onProgress(
                    OperationProgress(
                        label = "pack_erofs",
                        current = 1,
                        total = 1,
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
                deleteTargetFile(tempImg, if (usedRoot) backend else null)
                throw t
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            Result.failure(t)
        }
    }

    // =========================================================================
    // EXT4 Image Packing (mke2fs -t ext4 -d <dir>) + Optional Sparse Output
    // =========================================================================

    suspend fun packDirectoryToExt4(
        sourceDir: File,
        destImg: File,
        options: Ext4PackOptions = Ext4PackOptions(),
        backend: PrivilegedBackend? = null,
        isCancelled: () -> Boolean = { false },
        onProgress: (OperationProgress) -> Unit = {},
    ): Result<File> = withContext(Dispatchers.IO) {
        var usedRoot = false
        val rawTarget = makeTempFile(
            if (options.convertToSparse) {
                File(destImg.parentFile ?: File("."), "${destImg.name}.raw")
            } else {
                destImg
            },
        )
        var stagedRawForSparse: File? = null
        var stagedSimgTemp: File? = null

        try {
            if (isCancelled()) throw CancellationException("EXT4 packing cancelled")
            coroutineContext.ensureActive()

            val binaryPath = findMke2fsBinary(backend)
                ?: return@withContext Result.failure(
                    IllegalStateException("mke2fs binary not found on this device"),
                )

            val hasRoot = backend != null && backend.capabilities.value.hasRoot
            val estimate = estimateDirectorySize(sourceDir, backend)

            val targetBytes: Long = if (options.sizeMb > 0L) {
                val raw = options.sizeMb * 1024L * 1024L
                val aligned = ((raw + BLOCK_SIZE_LONG - 1L) / BLOCK_SIZE_LONG) * BLOCK_SIZE_LONG
                aligned.coerceAtLeast(4L * 1024L * 1024L)
            } else {
                val overheadBytes = (estimate.totalBytes.toDouble() * 1.25).toLong() +
                    (estimate.entryCount * BLOCK_SIZE_LONG) +
                    16L * 1024L * 1024L
                val align4M = 4L * 1024L * 1024L
                val rounded = ((overheadBytes + align4M - 1L) / align4M) * align4M
                rounded.coerceAtLeast(16L * 1024L * 1024L)
            }

            val parentDir = destImg.parentFile
            val canRunDirect = sourceDir.exists() &&
                sourceDir.isDirectory &&
                sourceDir.canRead() &&
                !estimate.encounteredUnreadable &&
                File(binaryPath).canExecute() &&
                (parentDir == null || parentDir.exists() && parentDir.canWrite() || parentDir.mkdirs())

            if (!canRunDirect && !hasRoot) {
                return@withContext Result.failure(
                    SecurityException("Permission denied accessing ${sourceDir.absolutePath} or ${destImg.absolutePath}"),
                )
            }

            val mke2fsEnv = buildMap {
                if (File(MKE2FS_CONFIG_PATH).exists()) {
                    put("MKE2FS_CONFIG", MKE2FS_CONFIG_PATH)
                }
            }

            val argv = buildList {
                add(binaryPath)
                add("-t")
                add("ext4")
                add("-b")
                add("4096")
                add("-F")
                if (options.volumeLabel.isNotBlank()) {
                    add("-L")
                    add(options.volumeLabel.trim())
                }
                if (!options.enableJournal) {
                    add("-O")
                    add("^has_journal")
                }
                add("-d")
                add(sourceDir.absolutePath)
                add(rawTarget.absolutePath)
            }

            suspend fun preparePreallocatedTarget(asRoot: Boolean) {
                if (!asRoot) {
                    parentDir?.mkdirs()
                    RandomAccessFile(rawTarget, "rw").use { raf ->
                        raf.setLength(0L)
                        raf.setLength(targetBytes)
                    }
                } else {
                    val mkdirCmd = if (parentDir != null) {
                        "mkdir -p ${shellQuote(parentDir.absolutePath)} && "
                    } else {
                        ""
                    }
                    val qTarget = shellQuote(rawTarget.absolutePath)
                    val res = backend!!.runRoot(
                        "${mkdirCmd}rm -f $qTarget && (truncate -s $targetBytes $qTarget 2>/dev/null || dd if=/dev/zero of=$qTarget bs=1 count=0 seek=$targetBytes)",
                        timeoutSec = 30L,
                    )
                    if (!res.isSuccess) {
                        throw IllegalStateException(
                            "Failed to pre-allocate EXT4 image ($targetBytes bytes): ${res.combinedOutput}",
                        )
                    }
                }
            }

            val estimatedWritten = estimate.totalBytes.coerceAtLeast(1L).coerceAtMost(targetBytes)
            val stage1Progress: (OperationProgress) -> Unit = { p ->
                if (options.convertToSparse) {
                    val rawTotal = p.totalBytes.coerceAtLeast(1L)
                    val scaledTotal = ((rawTotal * 100L) / 60L).coerceAtLeast(rawTotal)
                    onProgress(
                        p.copy(
                            current = 0,
                            total = 2,
                            currentFileName = destImg.name,
                            bytesProcessed = p.bytesProcessed.coerceAtMost(rawTotal),
                            totalBytes = scaledTotal,
                        ),
                    )
                } else {
                    onProgress(p)
                }
            }

            val tracker = SpeedTracker()
            stage1Progress(
                OperationProgress(
                    label = "pack_ext4",
                    current = 0,
                    total = if (options.convertToSparse) 2 else 1,
                    currentFileName = destImg.name,
                    bytesProcessed = 0L,
                    totalBytes = estimatedWritten,
                    cancellable = true,
                ),
            )

            var outcome: ExecOutcome = if (canRunDirect) {
                preparePreallocatedTarget(asRoot = false)
                runDirectWithMonitor(
                    argv = argv,
                    env = mke2fsEnv,
                    monitoredFile = rawTarget,
                    useAllocatedBlocks = true,
                    estimatedTotalBytes = estimatedWritten,
                    label = "pack_ext4",
                    displayName = destImg.name,
                    tracker = tracker,
                    isCancelled = isCancelled,
                    onProgress = stage1Progress,
                )
            } else {
                usedRoot = true
                preparePreallocatedTarget(asRoot = true)
                runRootWithMonitor(
                    backend = backend!!,
                    argv = argv,
                    env = mke2fsEnv,
                    monitoredFile = rawTarget,
                    useAllocatedBlocks = true,
                    estimatedTotalBytes = estimatedWritten,
                    label = "pack_ext4",
                    displayName = destImg.name,
                    tracker = tracker,
                    isCancelled = isCancelled,
                    onProgress = stage1Progress,
                )
            }

            if (canRunDirect && outcome.exitCode != 0 && hasRoot && isPermissionError(outcome.output)) {
                usedRoot = true
                preparePreallocatedTarget(asRoot = true)
                outcome = runRootWithMonitor(
                    backend = backend!!,
                    argv = argv,
                    env = mke2fsEnv,
                    monitoredFile = rawTarget,
                    useAllocatedBlocks = true,
                    estimatedTotalBytes = estimatedWritten,
                    label = "pack_ext4",
                    displayName = destImg.name,
                    tracker = tracker,
                    isCancelled = isCancelled,
                    onProgress = stage1Progress,
                )
            }

            if (isCancelled()) {
                deleteTargetFile(rawTarget, if (usedRoot) backend else null)
                throw CancellationException("EXT4 packing cancelled")
            }
            if (outcome.exitCode != 0) {
                deleteTargetFile(rawTarget, if (usedRoot) backend else null)
                val detail = outcome.output.trim().ifEmpty { "exitCode=${outcome.exitCode}" }
                return@withContext Result.failure(
                    IllegalStateException("mke2fs failed: $detail"),
                )
            }

            if (!options.convertToSparse) {
                val committed = commitTempTarget(rawTarget, destImg, if (usedRoot) backend else null)
                val finalBytes = readFileSizeBestEffort(committed, false, if (usedRoot) backend else null)
                    .coerceAtLeast(targetBytes)
                val (finalSpeed, _) = tracker.record(finalBytes, finalBytes)
                onProgress(
                    OperationProgress(
                        label = "pack_ext4",
                        current = 1,
                        total = 1,
                        currentFileName = committed.name,
                        bytesProcessed = finalBytes,
                        totalBytes = finalBytes,
                        speedBytesPerSec = finalSpeed,
                        etaSeconds = 0L,
                        cancellable = true,
                    ),
                )
                return@withContext Result.success(committed)
            }

            // Stage 2 (60%–100%): Convert packed raw EXT4 image -> Android sparse .simg
            val appTempDir = resolveAppTempDir()
            var sparseInput = rawTarget
            if (usedRoot && backend != null) {
                if (!rawTarget.canRead()) {
                    backend.runRoot("chmod 0644 ${shellQuote(rawTarget.absolutePath)}", timeoutSec = 10L)
                }
                // If parent directory itself isn't app-readable/traversable, move raw image into app cacheDir first.
                if (!rawTarget.canRead()) {
                    val movedRaw = makeTempFile(File(appTempDir, "${destImg.name}.raw"))
                    backend.copyOrMoveRootPath(
                        srcPath = rawTarget.absolutePath,
                        dstPath = movedRaw.absolutePath,
                        isMove = true,
                    ).getOrThrow()
                    backend.runRoot("chmod 0644 ${shellQuote(movedRaw.absolutePath)}", timeoutSec = 10L)
                    stagedRawForSparse = movedRaw
                    sparseInput = movedRaw
                }
            }

            val destParentWritable = parentDir != null && (parentDir.exists() && parentDir.canWrite())
            val needsRootMoveForSimg = usedRoot && backend != null && !destParentWritable
            val sparseWriteTarget = if (needsRootMoveForSimg) {
                makeTempFile(File(appTempDir, destImg.name)).also { stagedSimgTemp = it }
            } else {
                destImg
            }

            try {
                val sparseResult = convertRawToSparse(
                    rawImg = sparseInput,
                    destSimg = sparseWriteTarget,
                    isCancelled = isCancelled,
                    onProgress = { p ->
                        val rawTotal = p.totalBytes.coerceAtLeast(1L)
                        val baseOffset = (rawTotal * 60L) / 40L
                        val scaledTotal = baseOffset + rawTotal
                        val scaledDone = (baseOffset + p.bytesProcessed).coerceAtMost(scaledTotal)
                        onProgress(
                            p.copy(
                                label = "pack_ext4",
                                current = if (scaledDone >= scaledTotal) 2 else 1,
                                total = 2,
                                currentFileName = destImg.name,
                                bytesProcessed = scaledDone,
                                totalBytes = scaledTotal,
                            ),
                        )
                    },
                )
                if (sparseResult.isFailure) {
                    return@withContext sparseResult
                }
                val producedSimg = sparseResult.getOrThrow()
                if (needsRootMoveForSimg) {
                    stagedSimgTemp = producedSimg
                    val finalDest = uniqueTargetFile(destImg, backend)
                    backend!!.copyOrMoveRootPath(
                        srcPath = producedSimg.absolutePath,
                        dstPath = finalDest.absolutePath,
                        isMove = true,
                    ).getOrThrow()
                    stagedSimgTemp = null
                    Result.success(finalDest)
                } else {
                    Result.success(producedSimg)
                }
            } finally {
                deleteTargetFile(rawTarget, if (usedRoot) backend else null)
                stagedRawForSparse?.let { deleteTargetFile(it, if (usedRoot) backend else null) }
                stagedSimgTemp?.let { deleteTargetFile(it, if (usedRoot) backend else null) }
            }
        } catch (t: Throwable) {
            deleteTargetFile(rawTarget, if (usedRoot) backend else null)
            stagedRawForSparse?.let { deleteTargetFile(it, if (usedRoot) backend else null) }
            stagedSimgTemp?.let { deleteTargetFile(it, if (usedRoot) backend else null) }
            if (t is CancellationException) throw t
            Result.failure(t)
        }
    }

    // =========================================================================
    // Pure-Kotlin img2simg (Raw .img -> Android Sparse .simg 0xED26FF3A)
    // =========================================================================

    suspend fun convertRawToSparse(
        rawImg: File,
        destSimg: File,
        isCancelled: () -> Boolean = { false },
        onProgress: (OperationProgress) -> Unit = {},
    ): Result<File> = withContext(Dispatchers.IO) {
        try {
            if (!rawImg.exists() || !rawImg.isFile) {
                return@withContext Result.failure(
                    IllegalArgumentException("Source raw image not found: ${rawImg.absolutePath}"),
                )
            }
            if (isCancelled()) throw CancellationException("Sparse conversion cancelled")
            coroutineContext.ensureActive()

            val fileSize = rawImg.length().coerceAtLeast(0L)
            val totalBlocks = (fileSize + BLOCK_SIZE_LONG - 1L) / BLOCK_SIZE_LONG
            if (totalBlocks > 0xFFFFFFFFL) {
                return@withContext Result.failure(
                    IllegalArgumentException("Image exceeds maximum Android sparse block count (> 16 TiB)"),
                )
            }
            val totalLogicalBytes = totalBlocks * BLOCK_SIZE_LONG
            destSimg.parentFile?.mkdirs()
            val tempSimg = makeTempFile(destSimg)

            try {
                val tracker = SpeedTracker()
                var lastEmitNs = System.nanoTime()

                onProgress(
                    OperationProgress(
                        label = "img2simg",
                        current = 0,
                        total = 1,
                        currentFileName = destSimg.name,
                        bytesProcessed = 0L,
                        totalBytes = totalLogicalBytes,
                        cancellable = true,
                    ),
                )

                var totalChunks = 0L
                val chunkHdrBuf = ByteArray(SPARSE_CHUNK_HEADER_SIZE)
                val chunkHdrBb = ByteBuffer.wrap(chunkHdrBuf).order(ByteOrder.LITTLE_ENDIAN)

                val rawAccum = ByteArray(RAW_CHUNK_MAX_BLOCKS * BLOCK_SIZE)
                var rawAccumBlocks = 0
                var dontCareBlocks = 0L

                BufferedOutputStream(FileOutputStream(tempSimg), IO_BUFFER_SIZE).use { out ->
                // Write placeholder 28-byte sparse file header (patched at offset 0 once totalChunks is known).
                out.write(ByteArray(SPARSE_HEADER_SIZE))

                fun flushRawChunk() {
                    if (rawAccumBlocks <= 0) return
                    val dataBytes = rawAccumBlocks * BLOCK_SIZE
                    chunkHdrBb.clear()
                    chunkHdrBb.putShort(CHUNK_TYPE_RAW)
                    chunkHdrBb.putShort(0)
                    chunkHdrBb.putInt(rawAccumBlocks)
                    chunkHdrBb.putInt(SPARSE_CHUNK_HEADER_SIZE + dataBytes)
                    out.write(chunkHdrBuf, 0, SPARSE_CHUNK_HEADER_SIZE)
                    out.write(rawAccum, 0, dataBytes)
                    totalChunks++
                    rawAccumBlocks = 0
                }

                fun flushDontCareChunk() {
                    while (dontCareBlocks > 0L) {
                        val step = minOf(dontCareBlocks, DONT_CARE_MAX_BLOCKS)
                        chunkHdrBb.clear()
                        chunkHdrBb.putShort(CHUNK_TYPE_DONT_CARE)
                        chunkHdrBb.putShort(0)
                        chunkHdrBb.putInt(step.toInt())
                        chunkHdrBb.putInt(SPARSE_CHUNK_HEADER_SIZE)
                        out.write(chunkHdrBuf, 0, SPARSE_CHUNK_HEADER_SIZE)
                        totalChunks++
                        dontCareBlocks -= step
                    }
                }

                val readBuf = ByteArray(IO_BUFFER_SIZE)
                var blocksDone = 0L

                BufferedInputStream(FileInputStream(rawImg), IO_BUFFER_SIZE).use { input ->
                    while (blocksDone < totalBlocks) {
                        if (isCancelled()) throw CancellationException("Sparse conversion cancelled")
                        coroutineContext.ensureActive()

                        val n = readFullyOrEof(input, readBuf, 0, readBuf.size)
                        if (n <= 0) break

                        val paddedLen = ((n + BLOCK_SIZE - 1) / BLOCK_SIZE) * BLOCK_SIZE
                        if (paddedLen > n) {
                            readBuf.fill(0, n, paddedLen)
                        }

                        var off = 0
                        while (off < paddedLen && blocksDone < totalBlocks) {
                            if (OtaBlockImageEngine.isAllZeroBlock(readBuf, off, BLOCK_SIZE)) {
                                if (rawAccumBlocks > 0) flushRawChunk()
                                dontCareBlocks++
                            } else {
                                if (dontCareBlocks > 0L) flushDontCareChunk()
                                System.arraycopy(readBuf, off, rawAccum, rawAccumBlocks * BLOCK_SIZE, BLOCK_SIZE)
                                rawAccumBlocks++
                                if (rawAccumBlocks >= RAW_CHUNK_MAX_BLOCKS) {
                                    flushRawChunk()
                                }
                            }
                            blocksDone++
                            off += BLOCK_SIZE
                        }

                        val nowNs = System.nanoTime()
                        if (nowNs - lastEmitNs >= PROGRESS_INTERVAL_NS) {
                            lastEmitNs = nowNs
                            val doneBytes = blocksDone * BLOCK_SIZE_LONG
                            val (speed, eta) = tracker.record(doneBytes, totalLogicalBytes)
                            onProgress(
                                OperationProgress(
                                    label = "img2simg",
                                    current = 0,
                                    total = 1,
                                    currentFileName = destSimg.name,
                                    bytesProcessed = doneBytes,
                                    totalBytes = totalLogicalBytes,
                                    speedBytesPerSec = speed,
                                    etaSeconds = eta,
                                    cancellable = true,
                                ),
                            )
                        }
                    }
                }

                flushRawChunk()
                flushDontCareChunk()
                out.flush()
            }

            if (totalChunks > 0xFFFFFFFFL) {
                throw IllegalStateException("Sparse chunk count overflow: $totalChunks")
            }

            // Patch final 28-byte Android sparse header at offset 0.
            val fileHdr = ByteBuffer.allocate(SPARSE_HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN)
            fileHdr.putInt(SPARSE_HEADER_MAGIC)
            fileHdr.putShort(1) // major_version
            fileHdr.putShort(0) // minor_version
            fileHdr.putShort(SPARSE_HEADER_SIZE.toShort())
            fileHdr.putShort(SPARSE_CHUNK_HEADER_SIZE.toShort())
            fileHdr.putInt(BLOCK_SIZE)
            fileHdr.putInt(totalBlocks.toInt())
            fileHdr.putInt(totalChunks.toInt())
            fileHdr.putInt(0) // image_checksum

            RandomAccessFile(tempSimg, "rw").use { raf ->
                raf.seek(0L)
                raf.write(fileHdr.array())
            }

            val committed = commitTempTarget(tempSimg, destSimg, null)
            val (finalSpeed, _) = tracker.record(totalLogicalBytes, totalLogicalBytes)
            onProgress(
                OperationProgress(
                    label = "img2simg",
                    current = 1,
                    total = 1,
                    currentFileName = committed.name,
                    bytesProcessed = totalLogicalBytes,
                    totalBytes = totalLogicalBytes,
                    speedBytesPerSec = finalSpeed,
                    etaSeconds = 0L,
                    cancellable = true,
                ),
            )
            Result.success(committed)
            } catch (t: Throwable) {
                runCatching { tempSimg.delete() }
                throw t
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            Result.failure(t)
        }
    }

    // =========================================================================
    // Process Execution & Live Output-Growth Monitoring
    // =========================================================================

    private suspend fun runDirectWithMonitor(
        argv: List<String>,
        env: Map<String, String>,
        monitoredFile: File,
        useAllocatedBlocks: Boolean,
        estimatedTotalBytes: Long,
        label: String,
        displayName: String,
        tracker: SpeedTracker,
        isCancelled: () -> Boolean,
        onProgress: (OperationProgress) -> Unit,
    ): ExecOutcome = coroutineScope {
        val pb = ProcessBuilder(argv).redirectErrorStream(true)
        if (env.isNotEmpty()) {
            pb.environment().putAll(env)
        }
        val proc = pb.start()
        val outputSb = StringBuilder()

        val readerJob = launch(Dispatchers.IO) {
            runCatching {
                proc.inputStream.bufferedReader().use { reader ->
                    val buf = CharArray(4096)
                    while (true) {
                        val n = reader.read(buf)
                        if (n < 0) break
                        synchronized(outputSb) {
                            if (outputSb.length < 32768) {
                                outputSb.append(buf, 0, n)
                            }
                        }
                    }
                }
            }
        }

        val cancelHandle = coroutineContext[Job]?.invokeOnCompletion { cause ->
            if (cause != null) {
                runCatching { proc.destroyForcibly() }
            }
        }

        val monitorJob = launch(Dispatchers.IO) {
            while (isActive && proc.isAlive) {
                if (isCancelled()) {
                    runCatching { proc.destroyForcibly() }
                    break
                }
                val bytesDone = readFileSizeBestEffort(monitoredFile, useAllocatedBlocks, null)
                val effectiveTotal = maxOf(estimatedTotalBytes, bytesDone)
                val (speed, eta) = tracker.record(bytesDone, effectiveTotal)
                onProgress(
                    OperationProgress(
                        label = label,
                        current = 0,
                        total = 1,
                        currentFileName = displayName,
                        bytesProcessed = bytesDone,
                        totalBytes = effectiveTotal,
                        speedBytesPerSec = speed,
                        etaSeconds = eta,
                        cancellable = true,
                    ),
                )
                delay(POLL_INTERVAL_MS)
            }
        }

        val exitCode = try {
            proc.waitFor()
        } catch (ie: InterruptedException) {
            runCatching { proc.destroyForcibly() }
            throw CancellationException("Process interrupted")
        } finally {
            cancelHandle?.dispose()
            monitorJob.cancel()
            readerJob.join()
        }

        val outText = synchronized(outputSb) { outputSb.toString() }
        ExecOutcome(exitCode = exitCode, output = outText)
    }

    private suspend fun runRootWithMonitor(
        backend: PrivilegedBackend,
        argv: List<String>,
        env: Map<String, String>,
        monitoredFile: File,
        useAllocatedBlocks: Boolean,
        estimatedTotalBytes: Long,
        label: String,
        displayName: String,
        tracker: SpeedTracker,
        isCancelled: () -> Boolean,
        onProgress: (OperationProgress) -> Unit,
    ): ExecOutcome = coroutineScope {
        val envPrefix = if (env.isEmpty()) {
            ""
        } else {
            env.entries.joinToString(" ") { (k, v) -> "$k=${shellQuote(v)}" } + " "
        }
        val cmd = envPrefix + argv.joinToString(" ") { shellQuote(it) }

        val finished = AtomicBoolean(false)
        val execDeferred = async(Dispatchers.IO) {
            try {
                backend.runRoot(cmd, timeoutSec = 3600L)
            } finally {
                finished.set(true)
            }
        }

        val monitorJob = launch(Dispatchers.IO) {
            while (isActive && !finished.get()) {
                if (isCancelled()) {
                    execDeferred.cancel(CancellationException("Root pack command cancelled"))
                    break
                }
                val bytesDone = readFileSizeBestEffort(monitoredFile, useAllocatedBlocks, backend)
                val effectiveTotal = maxOf(estimatedTotalBytes, bytesDone)
                val (speed, eta) = tracker.record(bytesDone, effectiveTotal)
                onProgress(
                    OperationProgress(
                        label = label,
                        current = 0,
                        total = 1,
                        currentFileName = displayName,
                        bytesProcessed = bytesDone,
                        totalBytes = effectiveTotal,
                        speedBytesPerSec = speed,
                        etaSeconds = eta,
                        cancellable = true,
                    ),
                )
                delay(POLL_INTERVAL_MS)
            }
        }

        val res = try {
            execDeferred.await()
        } finally {
            finished.set(true)
            monitorJob.cancel()
        }

        ExecOutcome(exitCode = res.exitCode, output = res.combinedOutput)
    }

    // =========================================================================
    // Directory Sizing & Utilities
    // =========================================================================

    private suspend fun estimateDirectorySize(
        sourceDir: File,
        backend: PrivilegedBackend?,
    ): DirSizeEstimate {
        var totalBytes = 0L
        var entryCount = 0L
        var unreadable = false

        if (sourceDir.exists() && sourceDir.isDirectory && sourceDir.canRead()) {
            val stack = ArrayDeque<File>()
            stack.add(sourceDir)
            while (stack.isNotEmpty()) {
                val dir = stack.removeLast()
                val children = dir.listFiles()
                if (children == null) {
                    unreadable = true
                    continue
                }
                for (child in children) {
                    entryCount++
                    val isSym = isSymlink(child)
                    if (isSym) {
                        totalBytes += 128L
                    } else if (child.isDirectory) {
                        if (child.canRead()) {
                            stack.add(child)
                        } else {
                            unreadable = true
                        }
                    } else {
                        if (!child.canRead()) unreadable = true
                        totalBytes += child.length().coerceAtLeast(0L)
                    }
                }
            }
        } else {
            unreadable = true
        }

        if (unreadable && backend != null && backend.capabilities.value.hasRoot) {
            val qDir = shellQuote(sourceDir.absolutePath)
            val res = backend.runRoot(
                "out=\$(du -sb $qDir 2>/dev/null); if [ -n \"\$out\" ]; then echo \"B \$out\"; else out=\$(du -sk $qDir 2>/dev/null); [ -n \"\$out\" ] && echo \"K \$out\"; fi",
                timeoutSec = 30L,
            )
            if (res.isSuccess) {
                val firstLine = res.stdout.lineSequence().firstOrNull { it.isNotBlank() }?.trim()
                val tokens = firstLine?.split(' ', '\t')?.filter { it.isNotEmpty() }.orEmpty()
                if (tokens.size >= 2) {
                    val unit = tokens[0]
                    val num = tokens[1].toLongOrNull()
                    if (num != null && num > 0L) {
                        val bytes = if (unit == "K") num * 1024L else num
                        totalBytes = maxOf(totalBytes, bytes)
                    }
                }
            }
        }

        return DirSizeEstimate(
            totalBytes = totalBytes,
            entryCount = entryCount,
            encounteredUnreadable = unreadable,
        )
    }

    private fun isSymlink(file: File): Boolean = runCatching {
        val st = Os.lstat(file.absolutePath)
        (st.st_mode and 0xF000) == 0xA000 // S_IFLNK
    }.getOrDefault(false)

    private suspend fun readFileSizeBestEffort(
        file: File,
        useAllocatedBlocks: Boolean,
        backend: PrivilegedBackend?,
    ): Long {
        if (useAllocatedBlocks) {
            val alloc = runCatching { Os.stat(file.absolutePath).st_blocks * 512L }.getOrNull()
            if (alloc != null && alloc > 0L) return alloc
        }
        val directLen = runCatching { if (file.exists()) file.length() else 0L }.getOrDefault(0L)
        if (directLen > 0L && (!useAllocatedBlocks || backend == null)) return directLen
        if (backend != null && backend.capabilities.value.hasRoot) {
            if (useAllocatedBlocks) {
                val blkRes = backend.runRoot(
                    "stat -c '%b %B' ${shellQuote(file.absolutePath)} 2>/dev/null",
                    timeoutSec = 5L,
                )
                if (blkRes.isSuccess) {
                    val parts = blkRes.stdout.trim().split(' ', '\t').filter { it.isNotEmpty() }
                    val blocks = parts.getOrNull(0)?.toLongOrNull()
                    val unit = parts.getOrNull(1)?.toLongOrNull() ?: 512L
                    if (blocks != null && blocks > 0L) {
                        return blocks * unit
                    }
                }
            }
            val daemonStat = runCatching {
                backend.rootDaemonClient.stat(file.absolutePath).getOrNull()
            }.getOrNull()
            if (daemonStat != null && daemonStat.exists && daemonStat.size > 0L) {
                return daemonStat.size
            }
            val res = backend.runRoot("stat -c %s ${shellQuote(file.absolutePath)} 2>/dev/null", timeoutSec = 5L)
            if (res.isSuccess) {
                return res.stdout.trim().toLongOrNull() ?: directLen
            }
        }
        return directLen
    }

    private fun resolveAppTempDir(): File {
        val raw = System.getProperty("java.io.tmpdir")?.takeIf { it.isNotBlank() } ?: "/data/local/tmp"
        return File(raw).apply { runCatching { mkdirs() } }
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

    private suspend fun pathExistsBestEffort(file: File, backend: PrivilegedBackend?): Boolean {
        if (runCatching { file.exists() }.getOrDefault(false)) return true
        if (backend != null && backend.capabilities.value.hasRoot) {
            val st = runCatching { backend.rootDaemonClient.stat(file.absolutePath).getOrNull() }.getOrNull()
            if (st != null) return st.exists
            val res = backend.runRoot("[ -e ${shellQuote(file.absolutePath)} ]", timeoutSec = 5L)
            return res.isSuccess
        }
        return false
    }

    private suspend fun uniqueTargetFile(destFile: File, backend: PrivilegedBackend?): File {
        if (!pathExistsBestEffort(destFile, backend)) return destFile
        val parent = destFile.parentFile ?: File(".")
        val name = destFile.name
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var counter = 1
        var candidate = File(parent, "$stem ($counter)$ext")
        while (pathExistsBestEffort(candidate, backend)) {
            counter++
            candidate = File(parent, "$stem ($counter)$ext")
        }
        return candidate
    }

    private suspend fun commitTempTarget(
        tempFile: File,
        desiredDest: File,
        backend: PrivilegedBackend?,
    ): File {
        val finalDest = uniqueTargetFile(desiredDest, backend)
        if (runCatching { tempFile.renameTo(finalDest) }.getOrDefault(false)) {
            return finalDest
        }
        if (backend != null && backend.capabilities.value.hasRoot) {
            backend.copyOrMoveRootPath(
                srcPath = tempFile.absolutePath,
                dstPath = finalDest.absolutePath,
                isMove = true,
            ).getOrThrow()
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

    private suspend fun deleteTargetFile(file: File, backend: PrivilegedBackend?) {
        val deleted = runCatching { !file.exists() || file.delete() }.getOrDefault(false)
        if (!deleted && backend != null && backend.capabilities.value.hasRoot) {
            runCatching { backend.runRoot("rm -f ${shellQuote(file.absolutePath)}", timeoutSec = 10L) }
        }
    }

    private fun isPermissionError(output: String): Boolean {
        val lower = output.lowercase(Locale.ROOT)
        return lower.contains("permission denied") ||
            lower.contains("operation not permitted") ||
            lower.contains("eacces") ||
            lower.contains("eperm")
    }

    private fun shellQuote(arg: String): String =
        "'${arg.replace("'", "'\"'\"'")}'"

    private fun readFullyOrEof(input: InputStream, buf: ByteArray, offset: Int, length: Int): Int {
        var total = 0
        while (total < length) {
            val n = input.read(buf, offset + total, length - total)
            if (n < 0) break
            total += n
        }
        return total
    }
}
