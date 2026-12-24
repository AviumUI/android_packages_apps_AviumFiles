// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0

package org.avium.files.data

import android.content.Context
import android.os.Process
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.coroutines.coroutineContext

enum class SuperImageFormat {
    RAW,
    SPARSE,
    LIVE_BLOCK,
}

data class LpExtentInfo(
    val numSectors: Long,
    val targetType: Int,
    val targetData: Long,
    val targetSource: Int,
) {
    val sizeBytes: Long get() = numSectors * 512L
    val isLinear: Boolean get() = targetType == SuperImageEngine.LP_TARGET_TYPE_LINEAR
    val isZero: Boolean get() = targetType == SuperImageEngine.LP_TARGET_TYPE_ZERO
}

data class LpGroupInfo(
    val name: String,
    val flags: Int,
    val maximumSizeBytes: Long,
    val usedSizeBytes: Long,
) {
    val usedFraction: Float
        get() = if (maximumSizeBytes > 0L) {
            (usedSizeBytes.toFloat() / maximumSizeBytes.toFloat()).coerceIn(0f, 1f)
        } else {
            0f
        }
}

data class LpBlockDeviceInfo(
    val firstLogicalSector: Long,
    val alignment: Long,
    val alignmentOffset: Long,
    val sizeBytes: Long,
    val partitionName: String,
    val flags: Int,
)

data class LpPartitionInfo(
    val name: String,
    val groupName: String,
    val attributes: Int,
    val sizeBytes: Long,
    val extents: List<LpExtentInfo>,
    val detectedFs: String,
    val currentMountPoint: String = "",
) {
    val isReadOnly: Boolean get() = (attributes and SuperImageEngine.LP_PARTITION_ATTR_READONLY) != 0
    val isUpdated: Boolean get() = (attributes and SuperImageEngine.LP_PARTITION_ATTR_UPDATED) != 0
    val isDisabled: Boolean get() = (attributes and SuperImageEngine.LP_PARTITION_ATTR_DISABLED) != 0
    val isEmpty: Boolean get() = sizeBytes <= 0L || extents.isEmpty() || detectedFs == "EMPTY"
}

data class SuperImageInfo(
    val sourcePath: String,
    val displayName: String,
    val format: SuperImageFormat,
    val totalSizeBytes: Long,
    val fileSizeBytes: Long,
    val majorVersion: Int,
    val minorVersion: Int,
    val metadataMaxSize: Int,
    val slotCount: Int,
    val selectedSlot: Int,
    val logicalBlockSize: Int,
    val isVirtualAb: Boolean,
    val groups: List<LpGroupInfo>,
    val blockDevices: List<LpBlockDeviceInfo>,
    val partitions: List<LpPartitionInfo>,
    val activeSlotIndex: Int = -1,
    val fallbackFromSlot: Int = -1,
    val hasActiveSnapshot: Boolean = false,
)

interface RandomAccessImageSource : Closeable {
    val logicalSize: Long
    fun readAt(logicalOffset: Long, dst: ByteArray, dstOff: Int, len: Int): Int
}

private class ByteArrayImageSource(
    private val data: ByteArray,
    override val logicalSize: Long = data.size.toLong(),
) : RandomAccessImageSource {
    override fun readAt(logicalOffset: Long, dst: ByteArray, dstOff: Int, len: Int): Int {
        if (logicalOffset < 0L || logicalOffset >= data.size.toLong() || len <= 0) return 0
        val off = logicalOffset.toInt()
        val avail = (data.size - off).coerceAtMost(len)
        System.arraycopy(data, off, dst, dstOff, avail)
        return avail
    }

    override fun close() = Unit
}

class RawImageSource(private val raf: RandomAccessFile) : RandomAccessImageSource {
    override val logicalSize: Long = raf.length()

    override fun readAt(logicalOffset: Long, dst: ByteArray, dstOff: Int, len: Int): Int {
        if (len <= 0 || logicalOffset >= logicalSize) return 0
        val toRead = minOf(len.toLong(), logicalSize - logicalOffset).toInt()
        raf.seek(logicalOffset)
        var total = 0
        while (total < toRead) {
            val r = raf.read(dst, dstOff + total, toRead - total)
            if (r < 0) break
            total += r
        }
        return total
    }

    override fun close() {
        raf.close()
    }
}

/**
 * Random-access reader backed by `aviumfiles_rootd` (`OP_READ_FILE`) with a 256 KiB
 * read-ahead buffer so Root-only RAW or SPARSE `super.img` files can be inspected
 * and extracted without copying gigabytes to app cache.
 */
private class RootDaemonImageSource(
    private val client: RootDaemonClient,
    private val path: String,
    override val logicalSize: Long,
) : RandomAccessImageSource {
    private var cacheStart: Long = -1L
    private var cacheBytes: ByteArray = ByteArray(0)

    override fun readAt(logicalOffset: Long, dst: ByteArray, dstOff: Int, len: Int): Int {
        if (len <= 0 || logicalOffset < 0L || logicalOffset >= logicalSize) return 0
        val maxRead = minOf(len.toLong(), logicalSize - logicalOffset).toInt()
        var total = 0
        var curOff = logicalOffset
        var curDst = dstOff

        while (total < maxRead) {
            val remaining = maxRead - total
            // Serve from read-ahead cache when covered
            if (cacheStart >= 0L && curOff >= cacheStart && curOff < cacheStart + cacheBytes.size) {
                val cOff = (curOff - cacheStart).toInt()
                val avail = minOf(remaining, cacheBytes.size - cOff)
                System.arraycopy(cacheBytes, cOff, dst, curDst, avail)
                total += avail
                curOff += avail
                curDst += avail
                continue
            }

            // For small metadata/header reads, prefetch 256 KiB into cache to minimize IPC round-trips
            val fetchSize = if (remaining < CACHE_WINDOW_BYTES) {
                minOf(CACHE_WINDOW_BYTES.toLong(), logicalSize - curOff).toInt()
            } else {
                minOf(remaining, MAX_RPC_CHUNK_BYTES)
            }
            val chunk = runBlocking {
                client.readFile(path = path, offset = curOff, maxBytes = fetchSize)
            }.getOrThrow().data
            if (chunk.isEmpty()) break

            if (remaining < CACHE_WINDOW_BYTES) {
                cacheStart = curOff
                cacheBytes = chunk
                val copyLen = minOf(remaining, chunk.size)
                System.arraycopy(chunk, 0, dst, curDst, copyLen)
                total += copyLen
                curOff += copyLen
                curDst += copyLen
            } else {
                val copyLen = minOf(remaining, chunk.size)
                System.arraycopy(chunk, 0, dst, curDst, copyLen)
                total += copyLen
                curOff += copyLen
                curDst += copyLen
            }
        }
        return total
    }

    override fun close() {
        cacheStart = -1L
        cacheBytes = ByteArray(0)
    }

    companion object {
        private const val CACHE_WINDOW_BYTES = 256 * 1024
        private const val MAX_RPC_CHUNK_BYTES = 4 * 1024 * 1024
    }
}

/**
 * Random-access reader for Android Sparse images (system/core/libsparse/sparse_format.h)
 * without unsparsing gigabytes to disk.
 */
class SparseImageReader private constructor(
    private val backing: RandomAccessImageSource,
    val blockSize: Long,
    override val logicalSize: Long,
    private val chunks: List<SparseChunk>,
) : RandomAccessImageSource {

    private data class SparseChunk(
        val outStart: Long,
        val outLen: Long,
        val type: Int,
        val fileDataOffset: Long,
        val fillPattern: ByteArray,
    )

    override fun readAt(logicalOffset: Long, dst: ByteArray, dstOff: Int, len: Int): Int {
        if (len <= 0 || logicalOffset < 0L || logicalOffset >= logicalSize) return 0
        val maxLen = minOf(len.toLong(), logicalSize - logicalOffset).toInt()
        var remaining = maxLen
        var curLogical = logicalOffset
        var curDst = dstOff

        while (remaining > 0) {
            val idx = findChunkIndex(curLogical)
            if (idx < 0) {
                // Unmapped tail -> zero fill
                dst.fill(0, curDst, curDst + remaining)
                curDst += remaining
                remaining = 0
                break
            }
            val chunk = chunks[idx]
            val offsetInChunk = curLogical - chunk.outStart
            val avail = minOf(remaining.toLong(), chunk.outLen - offsetInChunk).toInt()

            when (chunk.type) {
                CHUNK_TYPE_RAW -> {
                    val got = backing.readAt(chunk.fileDataOffset + offsetInChunk, dst, curDst, avail)
                    if (got < avail) {
                        dst.fill(0, curDst + got.coerceAtLeast(0), curDst + avail)
                    }
                }
                CHUNK_TYPE_FILL -> {
                    val pat = chunk.fillPattern
                    var phase = (offsetInChunk and 3L).toInt()
                    for (i in 0 until avail) {
                        dst[curDst + i] = pat[phase]
                        phase = (phase + 1) and 3
                    }
                }
                else -> {
                    // DONT_CARE / unknown -> zero fill
                    dst.fill(0, curDst, curDst + avail)
                }
            }

            curLogical += avail
            curDst += avail
            remaining -= avail
        }
        return maxLen
    }

    private fun findChunkIndex(offset: Long): Int {
        var lo = 0
        var hi = chunks.size - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val c = chunks[mid]
            when {
                offset < c.outStart -> hi = mid - 1
                offset >= c.outStart + c.outLen -> lo = mid + 1
                else -> return mid
            }
        }
        return -1
    }

    override fun close() {
        backing.close()
    }

    companion object {
        const val SPARSE_HEADER_MAGIC = 0xED26FF3A.toInt()
        const val CHUNK_TYPE_RAW = 0xCAC1
        const val CHUNK_TYPE_FILL = 0xCAC2
        const val CHUNK_TYPE_DONT_CARE = 0xCAC3
        const val CHUNK_TYPE_CRC32 = 0xCAC4

        private fun readFullyFrom(source: RandomAccessImageSource, offset: Long, dst: ByteArray, len: Int) {
            var pos = 0
            while (pos < len) {
                val r = source.readAt(offset + pos, dst, pos, len - pos)
                if (r <= 0) throw EOFException("Unexpected EOF reading sparse image at offset ${offset + pos}")
                pos += r
            }
        }

        fun isSparse(raf: RandomAccessFile): Boolean {
            if (raf.length() < 28L) return false
            val hdr = ByteArray(4)
            raf.seek(0L)
            if (raf.read(hdr) != 4) return false
            val magic = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN).int
            return magic == SPARSE_HEADER_MAGIC
        }

        fun isSparse(source: RandomAccessImageSource): Boolean {
            if (source.logicalSize < 28L) return false
            val hdr = ByteArray(4)
            if (source.readAt(0L, hdr, 0, 4) != 4) return false
            val magic = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN).int
            return magic == SPARSE_HEADER_MAGIC
        }

        fun open(raf: RandomAccessFile): SparseImageReader = open(RawImageSource(raf))

        fun open(source: RandomAccessImageSource): SparseImageReader {
            val hdrBytes = ByteArray(28)
            readFullyFrom(source, 0L, hdrBytes, 28)
            val bb = ByteBuffer.wrap(hdrBytes).order(ByteOrder.LITTLE_ENDIAN)
            val magic = bb.int
            require(magic == SPARSE_HEADER_MAGIC) { "Not an Android sparse image" }
            val major = bb.short.toInt() and 0xFFFF
            val minor = bb.short.toInt() and 0xFFFF
            val fileHdrSz = bb.short.toInt() and 0xFFFF
            val chunkHdrSz = bb.short.toInt() and 0xFFFF
            val blkSz = bb.int.toLong() and 0xFFFFFFFFL
            val totalBlks = bb.int.toLong() and 0xFFFFFFFFL
            val totalChunks = bb.int.toLong() and 0xFFFFFFFFL

            require(major == 1 && minor >= 0) { "Unsupported sparse version $major.$minor" }
            require(fileHdrSz >= 28 && chunkHdrSz >= 12) { "Invalid sparse header sizes" }
            require(blkSz >= 4L && (blkSz % 4L) == 0L) { "Invalid sparse block size $blkSz" }

            var filePos = fileHdrSz.toLong()
            var outPos = 0L
            val chunkList = ArrayList<SparseChunk>(totalChunks.coerceAtMost(1_000_000L).toInt())
            val chBytes = ByteArray(12)
            val fillBuf = ByteArray(4)
            val fileLen = source.logicalSize

            var i = 0L
            while (i < totalChunks && filePos + 12L <= fileLen) {
                readFullyFrom(source, filePos, chBytes, 12)
                val cb = ByteBuffer.wrap(chBytes).order(ByteOrder.LITTLE_ENDIAN)
                val chunkType = cb.short.toInt() and 0xFFFF
                cb.short // reserved1
                val chunkSzBlks = cb.int.toLong() and 0xFFFFFFFFL
                val totalSzBytes = cb.int.toLong() and 0xFFFFFFFFL
                val dataOffset = filePos + chunkHdrSz.toLong()
                val outLen = chunkSzBlks * blkSz

                when (chunkType) {
                    CHUNK_TYPE_RAW -> {
                        if (outLen > 0L) {
                            chunkList.add(SparseChunk(outPos, outLen, CHUNK_TYPE_RAW, dataOffset, EMPTY_FILL))
                            outPos += outLen
                        }
                    }
                    CHUNK_TYPE_FILL -> {
                        readFullyFrom(source, dataOffset, fillBuf, 4)
                        if (outLen > 0L) {
                            chunkList.add(
                                SparseChunk(outPos, outLen, CHUNK_TYPE_FILL, dataOffset, fillBuf.copyOf()),
                            )
                            outPos += outLen
                        }
                    }
                    CHUNK_TYPE_DONT_CARE -> {
                        if (outLen > 0L) {
                            chunkList.add(SparseChunk(outPos, outLen, CHUNK_TYPE_DONT_CARE, dataOffset, EMPTY_FILL))
                            outPos += outLen
                        }
                    }
                    CHUNK_TYPE_CRC32 -> {
                        // Consumes 0 output blocks
                    }
                    else -> {
                        if (outLen > 0L) {
                            chunkList.add(SparseChunk(outPos, outLen, CHUNK_TYPE_DONT_CARE, dataOffset, EMPTY_FILL))
                            outPos += outLen
                        }
                    }
                }

                filePos += totalSzBytes.coerceAtLeast(chunkHdrSz.toLong())
                i++
            }

            val totalSize = maxOf(totalBlks * blkSz, outPos)
            return SparseImageReader(source, blkSz, totalSize, chunkList)
        }

        private val EMPTY_FILL = ByteArray(4)
    }
}

object SuperImageEngine {

    // Constants from system/core/fs_mgr/liblp/include/liblp/metadata_format.h
    const val LP_METADATA_GEOMETRY_MAGIC = 0x616C4467
    const val LP_METADATA_GEOMETRY_SIZE = 4096
    const val LP_METADATA_HEADER_MAGIC = 0x414C5030
    const val LP_PARTITION_RESERVED_BYTES = 4096
    const val LP_METADATA_MAJOR_VERSION = 10
    const val LP_SECTOR_SIZE = 512L

    const val LP_PARTITION_ATTR_READONLY = 1 shl 0
    const val LP_PARTITION_ATTR_SLOT_SUFFIXED = 1 shl 1
    const val LP_PARTITION_ATTR_UPDATED = 1 shl 2
    const val LP_PARTITION_ATTR_DISABLED = 1 shl 3
    const val LP_HEADER_FLAG_VIRTUAL_AB_DEVICE = 0x1

    const val LP_TARGET_TYPE_LINEAR = 0
    const val LP_TARGET_TYPE_ZERO = 1

    const val LIVE_SUPER_BLOCK_DEV = "/dev/block/by-name/super"

    private const val TAG = "SuperImageEngine"
    private const val LIVE_SUPER_HEADER_READ_BYTES = 8L * 1024L * 1024L

    private val LIVE_SUPER_CANDIDATES = listOf(
        LIVE_SUPER_BLOCK_DEV,
        "/dev/block/bootdevice/by-name/super",
        "/dev/block/platform/soc/1d84000.ufshc/by-name/super",
    )

    private val CMDLINE_SLOT_SUFFIX_REGEX = Regex("""(?:^|\s)androidboot\.slot_suffix=([^\s]+)""")
    private val CMDLINE_SLOT_REGEX = Regex("""(?:^|\s)androidboot\.slot=([^\s]+)""")
    private val IGNORED_VIRTUAL_FS = setOf(
        "tmpfs",
        "proc",
        "sysfs",
        "devpts",
        "cgroup",
        "cgroup2",
        "selinuxfs",
        "devtmpfs",
        "pstore",
        "tracefs",
        "debugfs",
        "configfs",
        "binder",
        "autofs",
    )
    private val REAL_BLOCK_FS = setOf("EROFS", "EXT4", "EXT3", "EXT2", "F2FS", "SQUASHFS")

    private const val EROFS_SUPER_MAGIC = 0xE0F5E1E2.toInt()
    private const val F2FS_SUPER_MAGIC = 0xF2F52010.toInt()
    private const val EXT_SUPER_MAGIC = 0xEF53
    private const val SQUASHFS_MAGIC = 0x73717368 // "hsqs" LE
    private const val PROGRESS_THROTTLE_MS = 100L

    private data class ProcMountEntry(
        val device: String,
        val mountPoint: String,
        val fsType: String,
    )

    private data class LiveShellProbeResult(
        val fsTypes: Map<String, String>,
        val mapperRealPaths: Map<String, String>,
    )

    fun isSuperImageFile(path: String): Boolean {
        val f = File(path)
        if (!f.exists() || !f.isFile || f.length() < 16384L) return false
        return runCatching {
            RandomAccessFile(f, "r").use { raf ->
                val src: RandomAccessImageSource = if (SparseImageReader.isSparse(raf)) {
                    SparseImageReader.open(raf)
                } else {
                    RawImageSource(raf)
                }
                val buf = ByteArray(4)
                val r1 = src.readAt(LP_PARTITION_RESERVED_BYTES.toLong(), buf, 0, 4)
                if (r1 == 4 && readIntLE(buf, 0) == LP_METADATA_GEOMETRY_MAGIC) return@use true
                val r2 = src.readAt((LP_PARTITION_RESERVED_BYTES + LP_METADATA_GEOMETRY_SIZE).toLong(), buf, 0, 4)
                r2 == 4 && readIntLE(buf, 0) == LP_METADATA_GEOMETRY_MAGIC
            }
        }.getOrDefault(false)
    }

    suspend fun inspectSuperImage(
        path: String,
        slotIndex: Int = 0,
        backend: PrivilegedBackend? = null,
    ): Result<SuperImageInfo> =
        withContext(Dispatchers.IO) {
            runCatching {
                val file = File(path)
                val directlyReadable = file.exists() && file.isFile && file.canRead()
                if (directlyReadable) {
                    RandomAccessFile(file, "r").use { raf ->
                        val isSparse = SparseImageReader.isSparse(raf)
                        val source: RandomAccessImageSource = if (isSparse) {
                            SparseImageReader.open(raf)
                        } else {
                            RawImageSource(raf)
                        }
                        parseLpMetadata(
                            source = source,
                            sourcePath = path,
                            displayName = file.name,
                            format = if (isSparse) SuperImageFormat.SPARSE else SuperImageFormat.RAW,
                            fileSizeBytes = file.length(),
                            requestedSlot = slotIndex,
                            probeFsFromSource = true,
                        )
                    }
                } else if (backend?.capabilities?.value?.hasRoot == true) {
                    val useDaemon = backend.ensureRootDaemon()
                    if (!useDaemon) {
                        throw SecurityException("Root daemon is required to inspect Root-only super image: $path")
                    }
                    val st = backend.rootDaemonClient.stat(path).getOrThrow()
                    require(st.exists && !st.isDir) { "File not found: $path" }
                    val rawSource = RootDaemonImageSource(
                        client = backend.rootDaemonClient,
                        path = path,
                        logicalSize = st.size,
                    )
                    val isSparse = SparseImageReader.isSparse(rawSource)
                    val source: RandomAccessImageSource = if (isSparse) {
                        SparseImageReader.open(rawSource)
                    } else {
                        rawSource
                    }
                    source.use { src ->
                        parseLpMetadata(
                            source = src,
                            sourcePath = path,
                            displayName = file.name,
                            format = if (isSparse) SuperImageFormat.SPARSE else SuperImageFormat.RAW,
                            fileSizeBytes = st.size,
                            requestedSlot = slotIndex,
                            probeFsFromSource = true,
                        )
                    }
                } else {
                    require(file.exists() && file.isFile) { "File not found: $path" }
                    throw SecurityException("Cannot read super image (Root required): $path")
                }
            }
        }

    suspend fun inspectLiveSuperPartition(
        context: Context,
        backend: PrivilegedBackend,
        slotIndex: Int = -1,
    ): Result<SuperImageInfo> = withContext(Dispatchers.IO) {
        runCatching {
            if (!backend.capabilities.value.hasRoot) {
                throw SecurityException("Root access (KernelSU / Magisk / su) is required to inspect live super partition")
            }

            val useDaemon = backend.ensureRootDaemon()
            val liveSuperDev = resolveLiveSuperBlockDev(backend, useDaemon)
                ?: throw IllegalStateException(
                    "This device does not have a live super partition (checked /dev/block/by-name/super, /dev/block/bootdevice/by-name/super, and /dev/block/platform)",
                )
            val detectedActiveSlot = detectActiveSlotIndex(backend, useDaemon)
            val effectiveSlot = if (slotIndex < 0) detectedActiveSlot.coerceAtLeast(0) else slotIndex
            val procMounts = readProcMounts(backend, useDaemon)

            // Fast path: single zero-fork native C++ RPC via aviumfiles_rootd (~3 ms)
            if (useDaemon) {
                val probeRes = backend.rootDaemonClient.probeSuper(
                    superDevPath = liveSuperDev,
                    headerReadBytes = LIVE_SUPER_HEADER_READ_BYTES,
                )
                val probe = probeRes.getOrNull()
                if (probe != null && probe.headerBytes.size >= 8192) {
                    val superSize = probe.deviceSizeBytes.coerceAtLeast(0L)
                    val parsed = ByteArrayImageSource(
                        data = probe.headerBytes,
                        logicalSize = maxOf(superSize, probe.headerBytes.size.toLong()),
                    ).use { memSource ->
                        parseLpMetadata(
                            source = memSource,
                            sourcePath = liveSuperDev,
                            displayName = "super (live)",
                            format = SuperImageFormat.LIVE_BLOCK,
                            fileSizeBytes = superSize,
                            requestedSlot = effectiveSlot,
                            probeFsFromSource = false,
                        )
                    }
                    val mapperFs = HashMap<String, String>(probe.mappers.size)
                    val mapperMountPoints = HashMap<String, String>(probe.mappers.size)
                    for (m in probe.mappers) {
                        if (m.fsType.isNotBlank()) {
                            mapperFs[m.name] = m.fsType.uppercase(Locale.ROOT)
                        }
                        val mp = m.mountPoint.ifBlank {
                            findMountPointForDevice(
                                realPath = m.realPath,
                                mapperPath = "/dev/block/mapper/${m.name}",
                                procMounts = procMounts,
                            )
                        }
                        if (mp.isNotBlank()) {
                            mapperMountPoints[m.name] = mp
                        }
                    }
                    val devToRead = probe.resolvedDev.ifBlank { liveSuperDev }
                    val probedPartitions = parsed.partitions.map { part ->
                        if (part.extents.isEmpty() || part.sizeBytes == 0L) {
                            part.copy(detectedFs = "EMPTY", currentMountPoint = "")
                        } else {
                            val mountPoint = resolveLiveMountPoint(
                                part = part,
                                activeSlotIndex = detectedActiveSlot,
                                slotCount = parsed.slotCount,
                                mapperMountPoints = mapperMountPoints,
                                procMounts = procMounts,
                            )
                            val fromMapper = mapperFs[part.name]
                                ?: mapperFs["${part.name}-verity"]
                                ?: mapperFs["${part.name}_verity"]
                            val detected = if (fromMapper != null) {
                                fromMapper
                            } else {
                                val firstLinear = part.extents.firstOrNull { it.isLinear }
                                val fromHdr = if (firstLinear == null) {
                                    "EMPTY"
                                } else {
                                    val hdr = backend.rootDaemonClient.readFile(
                                        path = devToRead,
                                        offset = firstLinear.targetData * LP_SECTOR_SIZE,
                                        maxBytes = 65536,
                                    ).getOrNull()?.data
                                    if (hdr != null && hdr.size >= 4096) detectFsFromHeader(hdr) else "RAW"
                                }
                                if (fromHdr == "RAW" && mountPoint.isNotBlank()) {
                                    findFsTypeForMountPoint(mountPoint, procMounts) ?: fromHdr
                                } else {
                                    fromHdr
                                }
                            }
                            part.copy(detectedFs = detected, currentMountPoint = mountPoint)
                        }
                    }
                    val activeSnapshot = detectActiveSnapshot(
                        backend = backend,
                        useDaemon = true,
                        mapperNames = probe.mappers.map { it.name },
                    )
                    return@runCatching parsed.copy(
                        totalSizeBytes = if (superSize > 0L) superSize else parsed.totalSizeBytes,
                        partitions = probedPartitions,
                        activeSlotIndex = detectedActiveSlot,
                        hasActiveSnapshot = activeSnapshot,
                    )
                }
                val err = probeRes.exceptionOrNull()
                if (err is CancellationException) throw err
                if (err is RootDaemonException && err.errnoVal == 2) {
                    throw IllegalStateException("This device does not have a live super partition ($liveSuperDev)")
                }
            }

            val tmpFile = File(context.cacheDir, "live_super_meta.bin")
            val qTmp = PrivilegedBackend.shellQuote(tmpFile.absolutePath)
            val qSuper = PrivilegedBackend.shellQuote(liveSuperDev)
            val metaScript = """
                if [ ! -e $qSuper ]; then echo 'NO_SUPER'; exit 2; fi
                dd if=$qSuper of=$qTmp bs=4096 count=2048 status=none && chmod 644 $qTmp || exit 3
                real=$(readlink -f $qSuper 2>/dev/null || echo $qSuper)
                base="${'$'}{real##*/}"
                if [ -r "/sys/class/block/${'$'}base/size" ] && read sec < "/sys/class/block/${'$'}base/size" 2>/dev/null; then
                  printf 'SZ_SEC:%s\n' "${'$'}sec"
                else
                  printf 'SZ_BYTES:%s\n' "$(blockdev --getsize64 "${'$'}real" 2>/dev/null || echo 0)"
                fi
            """.trimIndent()
            val ddRes = backend.runRoot(metaScript, timeoutSec = 20L)
            if (!ddRes.isSuccess) {
                throw IllegalStateException(
                    if (ddRes.stdout.contains("NO_SUPER")) "This device does not have a live super partition ($liveSuperDev)"
                    else "Failed to read live super metadata: ${ddRes.combinedOutput}",
                )
            }
            var superSize = 0L
            for (line in ddRes.stdout.lineSequence()) {
                when {
                    line.startsWith("SZ_SEC:") -> {
                        val sec = line.removePrefix("SZ_SEC:").trim().toLongOrNull() ?: 0L
                        superSize = sec * LP_SECTOR_SIZE
                    }
                    line.startsWith("SZ_BYTES:") -> {
                        superSize = line.removePrefix("SZ_BYTES:").trim().toLongOrNull() ?: 0L
                    }
                }
            }

            try {
                val parsed = RandomAccessFile(tmpFile, "r").use { raf ->
                    parseLpMetadata(
                        source = RawImageSource(raf),
                        sourcePath = liveSuperDev,
                        displayName = "super (live)",
                        format = SuperImageFormat.LIVE_BLOCK,
                        fileSizeBytes = superSize,
                        requestedSlot = effectiveSlot,
                        probeFsFromSource = false,
                    )
                }
                // Batch-probe FS type & mapper realpaths across ALL live partitions in 1 single root shell script
                val shellProbe = probeLivePartitionsFsBatch(parsed.partitions, backend, liveSuperDev)
                val mapperMountPoints = HashMap<String, String>(shellProbe.mapperRealPaths.size)
                for ((mName, mReal) in shellProbe.mapperRealPaths) {
                    val mp = findMountPointForDevice(
                        realPath = mReal,
                        mapperPath = "/dev/block/mapper/$mName",
                        procMounts = procMounts,
                    )
                    if (mp.isNotBlank()) {
                        mapperMountPoints[mName] = mp
                    }
                }
                val probedPartitions = parsed.partitions.map { part ->
                    if (part.extents.isEmpty() || part.sizeBytes == 0L) {
                        part.copy(detectedFs = "EMPTY", currentMountPoint = "")
                    } else {
                        val mountPoint = resolveLiveMountPoint(
                            part = part,
                            activeSlotIndex = detectedActiveSlot,
                            slotCount = parsed.slotCount,
                            mapperMountPoints = mapperMountPoints,
                            procMounts = procMounts,
                        )
                        val rawFs = shellProbe.fsTypes[part.name] ?: "RAW"
                        val fs = if (rawFs == "RAW" && mountPoint.isNotBlank()) {
                            findFsTypeForMountPoint(mountPoint, procMounts) ?: rawFs
                        } else {
                            rawFs
                        }
                        part.copy(detectedFs = fs, currentMountPoint = mountPoint)
                    }
                }
                val activeSnapshot = detectActiveSnapshot(
                    backend = backend,
                    useDaemon = useDaemon,
                    mapperNames = shellProbe.mapperRealPaths.keys,
                )
                parsed.copy(
                    totalSizeBytes = if (superSize > 0L) superSize else parsed.totalSizeBytes,
                    partitions = probedPartitions,
                    activeSlotIndex = detectedActiveSlot,
                    hasActiveSnapshot = activeSnapshot,
                )
            } finally {
                runCatching { tmpFile.delete() }
            }
        }
    }

    private suspend fun detectActiveSnapshot(
        backend: PrivilegedBackend,
        useDaemon: Boolean,
        mapperNames: Collection<String>,
    ): Boolean {
        if (mapperNames.any { n ->
                val lower = n.lowercase(Locale.ROOT)
                lower.endsWith("-cow") || lower.endsWith("-cow-img") || lower.contains("-snapshot")
            }
        ) {
            return true
        }
        val stateText = if (useDaemon) {
            backend.rootDaemonClient.readFile("/metadata/ota/snapshot_state", 0L, 4096)
                .getOrNull()?.data?.toString(Charsets.UTF_8).orEmpty()
        } else {
            backend.runRoot("cat /metadata/ota/snapshot_state 2>/dev/null || true", timeoutSec = 5L).stdout
        }
        if (stateText.isNotBlank()) {
            val lower = stateText.lowercase(Locale.ROOT)
            if (lower.contains("initiated") || lower.contains("unverified") || lower.contains("merging") ||
                lower.contains("merge_needs_reboot") || lower.contains("cow")
            ) {
                if (!lower.contains("merge_completed") && !lower.contains("none")) {
                    return true
                }
            }
        }
        val hasSnapshotFiles = if (useDaemon) {
            backend.rootDaemonClient.listDir("/metadata/ota/snapshots", includeHidden = false)
                .getOrNull()?.any { it.name != "." && it.name != ".." } == true
        } else {
            backend.runRoot("ls -A /metadata/ota/snapshots 2>/dev/null || true", timeoutSec = 5L).stdout.isNotBlank()
        }
        return hasSnapshotFiles
    }

    private suspend fun resolveLiveSuperBlockDev(
        backend: PrivilegedBackend,
        useDaemon: Boolean,
    ): String? {
        if (useDaemon) {
            for (candidate in LIVE_SUPER_CANDIDATES) {
                val st = backend.rootDaemonClient.stat(candidate).getOrNull()
                if (st != null && st.exists && !st.isDir) {
                    return candidate
                }
            }
        }
        val findScript = """
            for p in /dev/block/by-name/super /dev/block/bootdevice/by-name/super /dev/block/platform/soc/1d84000.ufshc/by-name/super; do
              if [ -b "${'$'}p" ]; then printf '%s\n' "${'$'}p"; exit 0; fi
            done
            for p in $(find /dev/block/platform -maxdepth 4 -name super 2>/dev/null); do
              if [ -b "${'$'}p" ]; then printf '%s\n' "${'$'}p"; exit 0; fi
            done
            exit 1
        """.trimIndent()
        val res = backend.runRoot(findScript, timeoutSec = 5L)
        if (res.isSuccess) {
            val found = res.stdout.lineSequence().map { it.trim() }.firstOrNull { it.startsWith("/dev/") }
            if (!found.isNullOrBlank()) return found
        }
        return null
    }

    private suspend fun detectActiveSlotIndex(
        backend: PrivilegedBackend,
        useDaemon: Boolean,
    ): Int {
        // 1. Try Android SystemProperties (ro.boot.slot_suffix) locally
        val propSuffix = runCatching {
            val cls = Class.forName("android.os.SystemProperties")
            val get = cls.getMethod("get", String::class.java, String::class.java)
            (get.invoke(null, "ro.boot.slot_suffix", "") as? String).orEmpty()
        }.getOrDefault("")
        parseSlotSuffixValue(propSuffix)?.let { return it }

        // 2. Try local /proc/cmdline
        val localCmdline = runCatching { File("/proc/cmdline").readText() }.getOrDefault("")
        parseSlotFromCmdline(localCmdline)?.let { return it }

        // 3. Try rootd zero-fork read of /proc/cmdline
        if (useDaemon) {
            val daemonCmdline = backend.rootDaemonClient.readFile("/proc/cmdline", 0L, 8192)
                .getOrNull()?.data?.toString(Charsets.UTF_8).orEmpty()
            parseSlotFromCmdline(daemonCmdline)?.let { return it }
        }

        // 4. Shell fallback: getprop ro.boot.slot_suffix + /proc/cmdline
        val res = backend.runRoot(
            "getprop ro.boot.slot_suffix 2>/dev/null; echo ''; cat /proc/cmdline 2>/dev/null || true",
            timeoutSec = 5L,
        )
        if (res.stdout.isNotBlank()) {
            val lines = res.stdout.lines()
            lines.firstOrNull()?.let { firstLine ->
                parseSlotSuffixValue(firstLine)?.let { return it }
            }
            parseSlotFromCmdline(res.stdout)?.let { return it }
        }
        return -1
    }

    private fun parseSlotSuffixValue(raw: String): Int? =
        when (raw.trim().lowercase(Locale.ROOT)) {
            "_a", "a", "0" -> 0
            "_b", "b", "1" -> 1
            else -> null
        }

    private fun parseSlotFromCmdline(cmdline: String): Int? {
        if (cmdline.isBlank()) return null
        CMDLINE_SLOT_SUFFIX_REGEX.find(cmdline)?.groupValues?.getOrNull(1)?.let { suffix ->
            parseSlotSuffixValue(suffix)?.let { return it }
        }
        CMDLINE_SLOT_REGEX.find(cmdline)?.groupValues?.getOrNull(1)?.let { suffix ->
            parseSlotSuffixValue(suffix)?.let { return it }
        }
        return null
    }

    private suspend fun readProcMounts(
        backend: PrivilegedBackend,
        useDaemon: Boolean,
    ): List<ProcMountEntry> {
        var text = runCatching { File("/proc/mounts").readText() }.getOrDefault("")
        if (text.isBlank() && useDaemon) {
            text = backend.rootDaemonClient.readFile("/proc/mounts", 0L, 131072)
                .getOrNull()?.data?.toString(Charsets.UTF_8).orEmpty()
        }
        if (text.isBlank()) {
            text = backend.runRoot("cat /proc/mounts 2>/dev/null || true", timeoutSec = 5L).stdout
        }
        if (text.isBlank()) return emptyList()

        val entries = ArrayList<ProcMountEntry>(64)
        for (line in text.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val parts = trimmed.split(' ')
            if (parts.size >= 3) {
                entries.add(
                    ProcMountEntry(
                        device = parts[0],
                        mountPoint = parts[1],
                        fsType = parts[2],
                    ),
                )
            }
        }
        return entries
    }

    private fun findMountPointForDevice(
        realPath: String,
        mapperPath: String,
        procMounts: List<ProcMountEntry>,
    ): String {
        if (procMounts.isEmpty()) return ""
        val match = procMounts.firstOrNull { m ->
            (realPath.isNotBlank() && m.device == realPath) || m.device == mapperPath
        }
        return match?.mountPoint.orEmpty()
    }

    private fun findFsTypeForMountPoint(
        mountPoint: String,
        procMounts: List<ProcMountEntry>,
    ): String? {
        for (m in procMounts) {
            if (m.mountPoint == mountPoint) {
                val upper = m.fsType.uppercase(Locale.ROOT)
                if (upper in REAL_BLOCK_FS) return upper
            }
        }
        return null
    }

    private fun resolveLiveMountPoint(
        part: LpPartitionInfo,
        activeSlotIndex: Int,
        slotCount: Int,
        mapperMountPoints: Map<String, String>,
        procMounts: List<ProcMountEntry>,
    ): String {
        if (part.sizeBytes <= 0L || part.extents.isEmpty()) return ""

        // 1. Direct /dev/block/mapper/<name> (or dm-verity wrapper) match
        mapperMountPoints[part.name]?.takeIf { it.isNotBlank() }?.let { return it }
        mapperMountPoints["${part.name}-verity"]?.takeIf { it.isNotBlank() }?.let { return it }
        mapperMountPoints["${part.name}_verity"]?.takeIf { it.isNotBlank() }?.let { return it }

        // 2. Check whether this partition belongs to the currently booted active slot
        val baseName: String
        val matchesActiveSlot: Boolean
        when {
            part.name.endsWith("_a") -> {
                baseName = part.name.removeSuffix("_a")
                matchesActiveSlot = activeSlotIndex == 0
            }
            part.name.endsWith("_b") -> {
                baseName = part.name.removeSuffix("_b")
                matchesActiveSlot = activeSlotIndex == 1
            }
            else -> {
                baseName = part.name
                matchesActiveSlot = slotCount <= 1 || activeSlotIndex < 0
            }
        }
        if (!matchesActiveSlot) return ""

        // 3. Un-suffixed verity/mapper alias for active slot (e.g. vendor-verity -> /vendor)
        mapperMountPoints["$baseName-verity"]?.takeIf { it.isNotBlank() }?.let { return it }
        mapperMountPoints[baseName]?.takeIf { it.isNotBlank() }?.let { return it }

        // 4. Standard Android dynamic partition mount points cross-checked with /proc/mounts
        val standardPath = when (baseName) {
            "system" -> "/"
            "vendor" -> "/vendor"
            "product" -> "/product"
            "system_ext" -> "/system_ext"
            "odm" -> "/odm"
            "vendor_dlkm" -> "/vendor_dlkm"
            "system_dlkm" -> "/system_dlkm"
            "odm_dlkm" -> "/odm_dlkm"
            else -> null
        } ?: return ""

        val isMounted = if (standardPath == "/") {
            procMounts.any { it.mountPoint == "/" }
        } else {
            procMounts.any {
                it.mountPoint == standardPath &&
                    it.fsType.lowercase(Locale.ROOT) !in IGNORED_VIRTUAL_FS
            }
        }
        return if (isMounted) standardPath else ""
    }

    private suspend fun probeLivePartitionsFsBatch(
        partitions: List<LpPartitionInfo>,
        backend: PrivilegedBackend,
        superDevPath: String = LIVE_SUPER_BLOCK_DEV,
    ): LiveShellProbeResult {
        val nonEmpty = partitions.filter { it.sizeBytes > 0L && it.extents.isNotEmpty() }
        if (nonEmpty.isEmpty()) return LiveShellProbeResult(emptyMap(), emptyMap())

        val result = HashMap<String, String>(nonEmpty.size)
        val mapperRealPaths = HashMap<String, String>()
        val probeTargets = ArrayList<Pair<LpPartitionInfo, LpExtentInfo>>(nonEmpty.size)
        for (part in nonEmpty) {
            val firstLinear = part.extents.firstOrNull { it.isLinear }
            if (firstLinear == null) {
                result[part.name] = "EMPTY"
            } else {
                probeTargets.add(part to firstLinear)
            }
        }
        if (probeTargets.isEmpty()) return LiveShellProbeResult(result, mapperRealPaths)

        val qSuper = PrivilegedBackend.shellQuote(superDevPath)
        val script = buildString {
            append("for mp in /dev/block/mapper/*; do\n")
            append("  [ -b \"\$mp\" ] || continue\n")
            append("  mname=\"\${mp##*/}\"\n")
            append("  [ \"\$mname\" = \"control\" ] && continue\n")
            append("  mreal=\$(readlink -f \"\$mp\" 2>/dev/null || echo \"\$mp\")\n")
            append("  printf 'M|%s|%s\\n' \"\$mname\" \"\$mreal\"\n")
            append("done\n")
            append("blkid_typed=\"|\"\n")
            append("set --\n")
            for ((part, _) in probeTargets) {
                val qMapper = PrivilegedBackend.shellQuote("/dev/block/mapper/${part.name}")
                append("[ -e ").append(qMapper).append(" ] && set -- \"\$@\" ").append(qMapper).append('\n')
            }
            append("if [ \"\$#\" -gt 0 ]; then\n")
            append("  blkid_out=\$(blkid \"\$@\" 2>/dev/null || true)\n")
            append("  OLD_IFS=\"\$IFS\"\n")
            append("  IFS='\n'\n")
            append("  for l in \$blkid_out; do\n")
            append("    [ -n \"\$l\" ] || continue\n")
            append("    printf 'B|%s\\n' \"\$l\"\n")
            append("    case \"\$l\" in\n")
            append("      *\"TYPE=\"*)\n")
            append("        dev=\"\${l%%:*}\"\n")
            append("        blkid_typed=\"\${blkid_typed}\${dev##*/}|\"\n")
            append("        ;;\n")
            append("    esac\n")
            append("  done\n")
            append("  IFS=\"\$OLD_IFS\"\n")
            append("fi\n")
            append("probe_hdr() {\n")
            append("  name=\"\$1\"; bs=\"\$2\"; sk=\"\$3\"; cnt=\"\$4\"\n")
            append("  case \"\$blkid_typed\" in\n")
            append("    *\"|\${name}|\"*) return ;;\n")
            append("  esac\n")
            append("  hex=\$(dd if=").append(qSuper)
                .append(" bs=\"\$bs\" skip=\"\$sk\" count=\"\$cnt\" status=none 2>/dev/null | od -An -tx1 -v | tr -d ' \\n')\n")
            append("  printf 'H|%s|%s\\n' \"\$name\" \"\$hex\"\n")
            append("}\n")
            for ((part, firstLinear) in probeTargets) {
                val offsetBytes = firstLinear.targetData * LP_SECTOR_SIZE
                val qName = PrivilegedBackend.shellQuote(part.name)
                if (offsetBytes % 4096L == 0L) {
                    append("probe_hdr ").append(qName).append(" 4096 ").append(offsetBytes / 4096L).append(" 1\n")
                } else {
                    append("probe_hdr ").append(qName).append(" 512 ").append(firstLinear.targetData).append(" 8\n")
                }
            }
            append("true\n")
        }

        val res = backend.runRoot(script, timeoutSec = 20L)
        val typeRegex = Regex("""TYPE="([^"]+)"""")
        val headerBuf = ByteArray(4096)

        for (line in res.stdout.lineSequence()) {
            when {
                line.startsWith("M|") -> {
                    val parts = line.split('|', limit = 3)
                    if (parts.size == 3 && parts[1].isNotBlank() && parts[2].isNotBlank()) {
                        mapperRealPaths[parts[1]] = parts[2].trim()
                    }
                }
                line.startsWith("B|") -> {
                    val body = line.substring(2)
                    val colonIdx = body.indexOf(':')
                    if (colonIdx <= 0) continue
                    val devPath = body.substring(0, colonIdx).trim()
                    val name = devPath.substringAfterLast('/')
                    val typeMatch = typeRegex.find(body)
                    val fs = typeMatch?.groupValues?.getOrNull(1)?.trim()?.uppercase(Locale.ROOT)
                    if (!fs.isNullOrBlank()) {
                        result[name] = fs
                    }
                }
                line.startsWith("H|") -> {
                    val parts = line.split('|', limit = 3)
                    if (parts.size < 3) continue
                    val name = parts[1]
                    if (result.containsKey(name)) continue
                    val hex = parts[2].trim()
                    if (hex.length >= 8192) {
                        for (i in 0 until 4096) {
                            val hi = Character.digit(hex[i * 2], 16)
                            val lo = Character.digit(hex[i * 2 + 1], 16)
                            headerBuf[i] = if (hi >= 0 && lo >= 0) ((hi shl 4) or lo).toByte() else 0
                        }
                        result[name] = detectFsFromHeader(headerBuf)
                    } else {
                        result[name] = "RAW"
                    }
                }
            }
        }
        return LiveShellProbeResult(result, mapperRealPaths)
    }

    private fun parseLpMetadata(
        source: RandomAccessImageSource,
        sourcePath: String,
        displayName: String,
        format: SuperImageFormat,
        fileSizeBytes: Long,
        requestedSlot: Int,
        probeFsFromSource: Boolean,
    ): SuperImageInfo {
        // 1. Read LpMetadataGeometry at offset 4096 (fallback backup at 8192)
        val geomBytes = ByteArray(56)
        var gotGeom = source.readAt(LP_PARTITION_RESERVED_BYTES.toLong(), geomBytes, 0, geomBytes.size)
        if (gotGeom < 52 || readIntLE(geomBytes, 0) != LP_METADATA_GEOMETRY_MAGIC) {
            gotGeom = source.readAt(
                (LP_PARTITION_RESERVED_BYTES + LP_METADATA_GEOMETRY_SIZE).toLong(),
                geomBytes,
                0,
                geomBytes.size,
            )
        }
        require(gotGeom >= 52 && readIntLE(geomBytes, 0) == LP_METADATA_GEOMETRY_MAGIC) {
            "Not a valid Android super.img (LpMetadataGeometry magic not found)"
        }

        val metadataMaxSize = readIntLE(geomBytes, 40)
        val slotCount = readIntLE(geomBytes, 44).coerceAtLeast(1)
        val logicalBlockSize = readIntLE(geomBytes, 48)
        require(metadataMaxSize >= 256 && metadataMaxSize <= 16 * 1024 * 1024) {
            "Invalid metadata_max_size: $metadataMaxSize"
        }

        var slot = requestedSlot.coerceIn(0, slotCount - 1)
        val primaryMetaBase = (LP_PARTITION_RESERVED_BYTES + 2 * LP_METADATA_GEOMETRY_SIZE).toLong()

        val hdrBuf = ByteArray(256)
        fun tryLoadSlot(targetSlot: Int): ByteArray? {
            val primarySlotOffset = primaryMetaBase + targetSlot.toLong() * metadataMaxSize.toLong()
            val backupSlotOffset = primaryMetaBase + (slotCount + targetSlot).toLong() * metadataMaxSize.toLong()
            for (candidateOffset in longArrayOf(primarySlotOffset, backupSlotOffset)) {
                val readHdr = source.readAt(candidateOffset, hdrBuf, 0, hdrBuf.size)
                if (readHdr < 128 || readIntLE(hdrBuf, 0) != LP_METADATA_HEADER_MAGIC) continue
                val major = readShortLE(hdrBuf, 4)
                val hdrSize = readIntLE(hdrBuf, 8)
                val tblSize = readIntLE(hdrBuf, 44)
                if (major != LP_METADATA_MAJOR_VERSION) continue
                if (hdrSize !in 128..4096 || tblSize !in 0..(metadataMaxSize - hdrSize)) continue
                val tblBuf = ByteArray(tblSize)
                val readTables = source.readAt(candidateOffset + hdrSize.toLong(), tblBuf, 0, tblSize)
                if (readTables == tblSize) {
                    return tblBuf
                }
            }
            return null
        }

        var fallbackFromSlot = -1
        var tables = tryLoadSlot(slot)
        if (tables == null && slot != 0) {
            Log.w(TAG, "LpMetadataHeader magic not found or truncated in slot $slot ($sourcePath); falling back to slot 0")
            fallbackFromSlot = slot
            slot = 0
            tables = tryLoadSlot(0)
        }
        require(tables != null) {
            "LpMetadataHeader magic not found in slot $slot"
        }

        val majorVer = readShortLE(hdrBuf, 4)
        val minorVer = readShortLE(hdrBuf, 6)
        val headerSize = readIntLE(hdrBuf, 8)
        val partDesc = readTableDesc(hdrBuf, 80)
        val extDesc = readTableDesc(hdrBuf, 92)
        val grpDesc = readTableDesc(hdrBuf, 104)
        val devDesc = readTableDesc(hdrBuf, 116)
        val headerFlags = if (headerSize >= 132) readIntLE(hdrBuf, 128) else 0
        val isVirtualAb = (headerFlags and LP_HEADER_FLAG_VIRTUAL_AB_DEVICE) != 0

        // Parse Block Devices
        val blockDevices = ArrayList<LpBlockDeviceInfo>(devDesc.numEntries)
        for (i in 0 until devDesc.numEntries) {
            val off = devDesc.offset + i * devDesc.entrySize
            if (off + 64 > tables.size) break
            blockDevices.add(
                LpBlockDeviceInfo(
                    firstLogicalSector = readLongLE(tables, off + 0),
                    alignment = readUIntLE(tables, off + 8),
                    alignmentOffset = readUIntLE(tables, off + 12),
                    sizeBytes = readLongLE(tables, off + 16),
                    partitionName = readNullTerminatedAscii(tables, off + 24, 36),
                    flags = readIntLE(tables, off + 60),
                ),
            )
        }

        // Parse Extents
        val extents = ArrayList<LpExtentInfo>(extDesc.numEntries)
        for (i in 0 until extDesc.numEntries) {
            val off = extDesc.offset + i * extDesc.entrySize
            if (off + 24 > tables.size) break
            extents.add(
                LpExtentInfo(
                    numSectors = readLongLE(tables, off + 0),
                    targetType = readIntLE(tables, off + 8),
                    targetData = readLongLE(tables, off + 12),
                    targetSource = readIntLE(tables, off + 20),
                ),
            )
        }

        // Parse Groups
        val rawGroups = ArrayList<Triple<String, Int, Long>>(grpDesc.numEntries)
        for (i in 0 until grpDesc.numEntries) {
            val off = grpDesc.offset + i * grpDesc.entrySize
            if (off + 48 > tables.size) break
            val gName = readNullTerminatedAscii(tables, off + 0, 36)
            val gFlags = readIntLE(tables, off + 36)
            val gMax = readLongLE(tables, off + 40)
            rawGroups.add(Triple(gName, gFlags, gMax))
        }

        val groupUsedBytes = LongArray(rawGroups.size)

        // Parse Partitions
        val partitions = ArrayList<LpPartitionInfo>(partDesc.numEntries)
        val probeBuf = ByteArray(4096)
        for (i in 0 until partDesc.numEntries) {
            val off = partDesc.offset + i * partDesc.entrySize
            if (off + 52 > tables.size) break
            val pName = readNullTerminatedAscii(tables, off + 0, 36)
            val pAttrs = readIntLE(tables, off + 36)
            val firstExt = readIntLE(tables, off + 40)
            val numExt = readIntLE(tables, off + 44)
            val grpIdx = readIntLE(tables, off + 48)

            val partExtents = ArrayList<LpExtentInfo>(numExt.coerceAtLeast(0))
            var totalSectors = 0L
            for (eIdx in 0 until numExt) {
                val idx = firstExt + eIdx
                if (idx in extents.indices) {
                    val ex = extents[idx]
                    partExtents.add(ex)
                    totalSectors += ex.numSectors
                }
            }
            val sizeBytes = totalSectors * LP_SECTOR_SIZE
            if (grpIdx in groupUsedBytes.indices) {
                groupUsedBytes[grpIdx] += sizeBytes
            }

            val detectedFs = if (sizeBytes == 0L || partExtents.isEmpty()) {
                "EMPTY"
            } else if (probeFsFromSource) {
                val firstLinear = partExtents.firstOrNull { it.isLinear }
                if (firstLinear == null) {
                    "EMPTY"
                } else {
                    probeBuf.fill(0)
                    val got = source.readAt(firstLinear.targetData * LP_SECTOR_SIZE, probeBuf, 0, probeBuf.size)
                    if (got > 0) detectFsFromHeader(probeBuf) else "RAW"
                }
            } else {
                "RAW"
            }

            val groupName = rawGroups.getOrNull(grpIdx)?.first.orEmpty().ifBlank { "default" }
            partitions.add(
                LpPartitionInfo(
                    name = pName,
                    groupName = groupName,
                    attributes = pAttrs,
                    sizeBytes = sizeBytes,
                    extents = partExtents,
                    detectedFs = detectedFs,
                ),
            )
        }

        val groups = rawGroups.mapIndexed { idx, (name, flags, maxSz) ->
            LpGroupInfo(
                name = name,
                flags = flags,
                maximumSizeBytes = maxSz,
                usedSizeBytes = groupUsedBytes[idx],
            )
        }

        val totalDeviceSize = blockDevices.firstOrNull()?.sizeBytes?.takeIf { it > 0L } ?: source.logicalSize
        return SuperImageInfo(
            sourcePath = sourcePath,
            displayName = displayName,
            format = format,
            totalSizeBytes = totalDeviceSize,
            fileSizeBytes = fileSizeBytes,
            majorVersion = majorVer,
            minorVersion = minorVer,
            metadataMaxSize = metadataMaxSize,
            slotCount = slotCount,
            selectedSlot = slot,
            logicalBlockSize = logicalBlockSize,
            isVirtualAb = isVirtualAb,
            groups = groups,
            blockDevices = blockDevices,
            partitions = partitions,
            fallbackFromSlot = fallbackFromSlot,
        )
    }

    /**
     * Extracts a single logical partition to [destFile].
     * Works WITHOUT root on both RAW and SPARSE super.img files!
     */
    suspend fun extractLogicalPartition(
        superInfo: SuperImageInfo,
        partition: LpPartitionInfo,
        destFile: File,
        backend: PrivilegedBackend? = null,
        onProgress: (writtenBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            require(partition.sizeBytes > 0L && partition.extents.isNotEmpty()) {
                "Logical partition ${partition.name} is empty"
            }
            destFile.parentFile?.mkdirs()

            if (superInfo.format == SuperImageFormat.LIVE_BLOCK) {
                val b = backend ?: throw SecurityException("Root backend required for live super extraction")
                if (!b.capabilities.value.hasRoot) {
                    throw SecurityException("Root access required to extract from live super partition")
                }
                return@runCatching extractFromLiveSuper(
                    partition = partition,
                    destFile = destFile,
                    backend = b,
                    onProgress = onProgress,
                    superDevPath = superInfo.sourcePath.ifBlank { LIVE_SUPER_BLOCK_DEV },
                )
            }

            val total = partition.sizeBytes
            val srcFile = File(superInfo.sourcePath)
            val directlyReadable = srcFile.exists() && srcFile.isFile && srcFile.canRead()
            val openedSource: RandomAccessImageSource = if (directlyReadable) {
                val raf = RandomAccessFile(srcFile, "r")
                try {
                    if (superInfo.format == SuperImageFormat.SPARSE) {
                        SparseImageReader.open(raf)
                    } else {
                        RawImageSource(raf)
                    }
                } catch (t: Throwable) {
                    runCatching { raf.close() }
                    throw t
                }
            } else if (backend?.capabilities?.value?.hasRoot == true && backend.ensureRootDaemon()) {
                val st = backend.rootDaemonClient.stat(superInfo.sourcePath).getOrThrow()
                require(st.exists && !st.isDir) { "File not found: ${superInfo.sourcePath}" }
                val rawSource = RootDaemonImageSource(
                    client = backend.rootDaemonClient,
                    path = superInfo.sourcePath,
                    logicalSize = st.size,
                )
                if (superInfo.format == SuperImageFormat.SPARSE) {
                    SparseImageReader.open(rawSource)
                } else {
                    rawSource
                }
            } else {
                throw SecurityException("Cannot read super image: ${superInfo.sourcePath}")
            }

            openedSource.use { source ->
                val buf = ByteArray(1024 * 1024)
                val zeroBuf = ByteArray(1024 * 1024)
                var written = 0L
                var lastProgressMs = 0L

                fun emitProgress(cur: Long, force: Boolean = false) {
                    val now = System.currentTimeMillis()
                    if (force || lastProgressMs == 0L || now - lastProgressMs >= PROGRESS_THROTTLE_MS) {
                        lastProgressMs = now
                        onProgress(cur, total)
                    }
                }

                FileOutputStream(destFile).use { out ->
                    for (ext in partition.extents) {
                        coroutineContext.ensureActive()
                        var rem = ext.sizeBytes
                        if (ext.isZero) {
                            while (rem > 0L) {
                                coroutineContext.ensureActive()
                                val chunk = minOf(rem, zeroBuf.size.toLong()).toInt()
                                out.write(zeroBuf, 0, chunk)
                                written += chunk
                                rem -= chunk
                                emitProgress(written)
                            }
                        } else {
                            var srcOff = ext.targetData * LP_SECTOR_SIZE
                            while (rem > 0L) {
                                coroutineContext.ensureActive()
                                val chunk = minOf(rem, buf.size.toLong()).toInt()
                                val got = source.readAt(srcOff, buf, 0, chunk)
                                if (got < chunk) {
                                    buf.fill(0, got.coerceAtLeast(0), chunk)
                                }
                                out.write(buf, 0, chunk)
                                srcOff += chunk
                                written += chunk
                                rem -= chunk
                                emitProgress(written)
                            }
                        }
                    }
                    out.flush()
                }
                emitProgress(total, force = true)
                destFile
            }
        }
    }

    private suspend fun extractFromLiveSuper(
        partition: LpPartitionInfo,
        destFile: File,
        backend: PrivilegedBackend,
        onProgress: (Long, Long) -> Unit,
        superDevPath: String = LIVE_SUPER_BLOCK_DEV,
    ): File = coroutineScope {
        val total = partition.sizeBytes
        val mapperDev = "/dev/block/mapper/${partition.name}"

        if (backend.ensureRootDaemon()) {
            val myUid = Process.myUid()
            var lastEmitMs = 0L
            fun emitThrottled(cur: Long, tot: Long, force: Boolean = false) {
                val now = System.currentTimeMillis()
                val effectiveTot = if (tot > 0L) tot else maxOf(total, cur)
                if (force || lastEmitMs == 0L || now - lastEmitMs >= PROGRESS_THROTTLE_MS || cur >= effectiveTot) {
                    lastEmitMs = now
                    onProgress(cur, effectiveTot)
                }
            }

            val mapperStat = backend.rootDaemonClient.stat(mapperDev).getOrNull()
            val singleLinearExt = if (partition.extents.size == 1 && partition.extents[0].isLinear) {
                partition.extents[0]
            } else {
                null
            }

            val copyRpc = when {
                mapperStat?.exists == true -> backend.rootDaemonClient.copyFile(
                    srcPath = mapperDev,
                    dstPath = destFile.absolutePath,
                    srcOffset = 0L,
                    length = -1L,
                    chmodMode = 0x1A4,
                    chownUid = myUid,
                    chownGid = myUid,
                    onProgress = { copied, streamTotal -> emitThrottled(copied, streamTotal) },
                )
                singleLinearExt != null -> backend.rootDaemonClient.copyFile(
                    srcPath = superDevPath,
                    dstPath = destFile.absolutePath,
                    srcOffset = singleLinearExt.targetData * LP_SECTOR_SIZE,
                    length = singleLinearExt.sizeBytes,
                    chmodMode = 0x1A4,
                    chownUid = myUid,
                    chownGid = myUid,
                    onProgress = { copied, streamTotal -> emitThrottled(copied, streamTotal) },
                )
                else -> null
            }

            if (copyRpc != null) {
                if (copyRpc.isSuccess) {
                    emitThrottled(total, total, force = true)
                    return@coroutineScope destFile
                }
                val err = copyRpc.exceptionOrNull()
                runCatching { destFile.delete() }
                if (err is CancellationException) throw err
                if (err is RootDaemonException) throw err
            } else {
                // Multi-extent or zero-extent unmapped partition: stream each extent in 4 MiB chunks via rootd
                val chunkBytes = 4 * 1024 * 1024
                val zeroBuf = ByteArray(1024 * 1024)
                var written = 0L
                try {
                    FileOutputStream(destFile).use { out ->
                        for (ext in partition.extents) {
                            coroutineContext.ensureActive()
                            var rem = ext.sizeBytes
                            if (ext.isZero) {
                                while (rem > 0L) {
                                    coroutineContext.ensureActive()
                                    val n = minOf(rem, zeroBuf.size.toLong()).toInt()
                                    out.write(zeroBuf, 0, n)
                                    written += n
                                    rem -= n
                                    emitThrottled(written, total)
                                }
                            } else {
                                var srcOff = ext.targetData * LP_SECTOR_SIZE
                                while (rem > 0L) {
                                    coroutineContext.ensureActive()
                                    val want = minOf(rem, chunkBytes.toLong()).toInt()
                                    val readRes = backend.rootDaemonClient.readFile(
                                        path = superDevPath,
                                        offset = srcOff,
                                        maxBytes = want,
                                    ).getOrThrow()
                                    val data = readRes.data
                                    if (data.isNotEmpty()) {
                                        out.write(data)
                                    }
                                    if (data.size < want) {
                                        var pad = want - data.size
                                        while (pad > 0) {
                                            val z = minOf(pad, zeroBuf.size)
                                            out.write(zeroBuf, 0, z)
                                            pad -= z
                                        }
                                    }
                                    srcOff += want
                                    written += want
                                    rem -= want
                                    emitThrottled(written, total)
                                }
                            }
                        }
                        out.flush()
                    }
                    emitThrottled(total, total, force = true)
                    return@coroutineScope destFile
                } catch (t: Throwable) {
                    runCatching { destFile.delete() }
                    if (t is CancellationException) throw t
                    if (t is RootDaemonException) throw t
                    Log.w(TAG, "Multi-extent rootd stream failed for ${partition.name}: ${t.message}; falling back to shell dd")
                }
            }
        }

        val qDst = PrivilegedBackend.shellQuote(destFile.absolutePath)
        val qMapper = PrivilegedBackend.shellQuote(mapperDev)
        val qSuper = PrivilegedBackend.shellQuote(superDevPath)

        val progressJob = launch(Dispatchers.IO) {
            var lastReported = -1L
            var lastEmitMs = 0L
            while (isActive) {
                val cur = runCatching { destFile.length() }.getOrDefault(0L)
                val now = System.currentTimeMillis()
                if (cur != lastReported && (lastEmitMs == 0L || now - lastEmitMs >= PROGRESS_THROTTLE_MS)) {
                    lastReported = cur
                    lastEmitMs = now
                    onProgress(cur, total)
                }
                delay(200L)
            }
        }
        try {
            val checkMapper = backend.runRoot("test -e $qMapper && echo YES || echo NO", timeoutSec = 5L)
            val res = if (checkMapper.stdout.contains("YES")) {
                backend.runRoot("dd if=$qMapper of=$qDst bs=4194304 status=none && chmod 644 $qDst", timeoutSec = 1800L)
            } else {
                val cmds = buildString {
                    append("rm -f $qDst && ")
                    var outSector = 0L
                    for (ext in partition.extents) {
                        val alignedSectors = longArrayOf(8192L, 2048L, 128L, 8L, 1L).first { step ->
                            (outSector % step == 0L) && (ext.numSectors % step == 0L) &&
                                (ext.isZero || ext.targetData % step == 0L)
                        }
                        val bs = alignedSectors * LP_SECTOR_SIZE
                        val seekBlocks = outSector / alignedSectors
                        val countBlocks = ext.numSectors / alignedSectors
                        if (ext.isZero) {
                            append("dd if=/dev/zero of=$qDst bs=$bs seek=$seekBlocks count=$countBlocks conv=notrunc status=none && ")
                        } else {
                            val skipBlocks = ext.targetData / alignedSectors
                            append("dd if=$qSuper of=$qDst bs=$bs skip=$skipBlocks seek=$seekBlocks count=$countBlocks conv=notrunc status=none && ")
                        }
                        outSector += ext.numSectors
                    }
                    append("chmod 644 $qDst")
                }
                backend.runRoot(cmds, timeoutSec = 1800L)
            }
            if (!res.isSuccess) {
                runCatching { destFile.delete() }
                throw IllegalStateException(res.combinedOutput.ifBlank { "Live partition extraction failed" })
            }
            onProgress(total, total)
            destFile
        } finally {
            progressJob.cancel()
        }
    }

    /**
     * Mounts a logical partition inside super.img via BlockD or Root mode.
     */
    suspend fun mountLogicalPartition(
        context: Context,
        superInfo: SuperImageInfo,
        partition: LpPartitionInfo,
        backend: PrivilegedBackend,
        onProgress: (writtenBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): Result<ActiveImageMount> = withContext(Dispatchers.IO) {
        runCatching {
            require(!partition.isEmpty) { "Logical partition ${partition.name} is empty" }

            val fsHint = when (partition.detectedFs.uppercase(Locale.ROOT)) {
                "EROFS" -> "erofs"
                "EXT4" -> "ext4"
                "F2FS" -> "f2fs"
                "SQUASHFS" -> "squashfs"
                else -> ""
            }

            // Case 1: Live super block device
            if (superInfo.format == SuperImageFormat.LIVE_BLOCK) {
                val superDevPath = superInfo.sourcePath.ifBlank { LIVE_SUPER_BLOCK_DEV }

                // Case A: Already mounted live partition -> jump straight to its live mount point (never double-mount!)
                if (partition.currentMountPoint.isNotBlank()) {
                    return@runCatching ActiveImageMount(
                        id = "live_${PrivilegedBackend.sanitizeMountName(partition.name)}",
                        sourcePath = superDevPath,
                        displayName = partition.name,
                        mountPoint = partition.currentMountPoint,
                        loopDev = "",
                        dmName = null,
                        fsType = fsHint.ifBlank { partition.detectedFs.lowercase(Locale.ROOT) },
                        readOnly = true,
                        backend = "Live-System",
                    )
                }

                val caps = backend.capabilities.value
                if (!caps.canMountImages) {
                    throw SecurityException("MountManager/BlockD or Root access is required to mount logical partitions")
                }

                // Case B: Mapped in /dev/block/mapper/<name> but not currently mounted
                val mapperDev = "/dev/block/mapper/${partition.name}"
                val mapperExists = if (backend.ensureRootDaemon()) {
                    backend.rootDaemonClient.stat(mapperDev).getOrNull()?.exists == true
                } else {
                    backend.runRoot(
                        "test -e ${PrivilegedBackend.shellQuote(mapperDev)} && echo Y || echo N",
                        timeoutSec = 5L,
                    ).stdout.contains("Y")
                }
                if (mapperExists) {
                    val existingRes = backend.mountExistingBlockDeviceRo(
                        blockDev = mapperDev,
                        displayName = partition.name,
                        fsTypeHint = fsHint,
                    )
                    if (existingRes.isSuccess) return@runCatching existingRes.getOrThrow()
                    val existingErr = existingRes.exceptionOrNull()
                    if (existingErr is CancellationException) throw existingErr
                    Log.w(TAG, "mountExistingBlockDeviceRo failed for $mapperDev: ${existingErr?.message}; trying loop/dm fallback")
                }

                // Case C: Unmapped inactive slot partition (e.g. system_b while booted in Slot A)
                // C1: Single linear extent -> prefer zero-fork kernel loop ioctl (works without dmsetup!)
                if (partition.extents.size == 1 && partition.extents[0].isLinear) {
                    val ext = partition.extents[0]
                    val loopRes = backend.mountRawImageRange(
                        filePath = superDevPath,
                        displayName = partition.name,
                        offsetBytes = ext.targetData * LP_SECTOR_SIZE,
                        sizeLimitBytes = ext.sizeBytes,
                        fsTypeHint = fsHint,
                        readOnly = true,
                    )
                    if (loopRes.isSuccess) return@runCatching loopRes.getOrThrow()
                    val loopErr = loopRes.exceptionOrNull()
                    if (loopErr is CancellationException) throw loopErr
                    Log.w(TAG, "mountRawImageRange on live $superDevPath failed for ${partition.name}: ${loopErr?.message}; trying dmsetup")
                }

                // C2: Multi-extent (or loop fallback) -> dmsetup linear table
                val dmTable = buildDmTable(partition)
                val dmRes = backend.mountRawMultiExtentViaDm(
                    backingPath = superDevPath,
                    displayName = partition.name,
                    dmTableLines = dmTable,
                    fsTypeHint = fsHint,
                    backingIsBlockDevice = true,
                )
                if (dmRes.isSuccess) return@runCatching dmRes.getOrThrow()
                val dmErr = dmRes.exceptionOrNull()
                if (dmErr is CancellationException) throw dmErr
                Log.w(TAG, "mountRawMultiExtentViaDm failed for ${partition.name}: ${dmErr?.message}; falling back to cache extract")
                // C3: Fall through to Case 3 (extract single partition to cacheDir/super_mounts & mount)
            } else {
                val caps = backend.capabilities.value
                if (!caps.canMountImages) {
                    throw SecurityException("MountManager/BlockD or Root access is required to mount logical partitions")
                }

                // Case 2: Raw super.img
                if (superInfo.format == SuperImageFormat.RAW) {
                    if (partition.extents.size == 1 && partition.extents.first().isLinear) {
                        val ext = partition.extents.first()
                        return@runCatching backend.mountRawImageRange(
                            filePath = superInfo.sourcePath,
                            displayName = "${partition.name}.img",
                            offsetBytes = ext.targetData * LP_SECTOR_SIZE,
                            sizeLimitBytes = ext.sizeBytes,
                            fsTypeHint = fsHint,
                            readOnly = true,
                        ).getOrThrow()
                    }
                    if (caps.hasRoot) {
                        val dmTable = buildDmTable(partition)
                        val dmRes = backend.mountRawMultiExtentViaDm(
                            backingPath = superInfo.sourcePath,
                            displayName = partition.name,
                            dmTableLines = dmTable,
                            fsTypeHint = fsHint,
                            backingIsBlockDevice = false,
                        )
                        dmRes.getOrNull()?.let { return@runCatching it }
                        val dmErr = dmRes.exceptionOrNull()
                        if (dmErr is CancellationException) throw dmErr
                        Log.w(TAG, "mountRawMultiExtentViaDm failed for raw super ${partition.name}: ${dmErr?.message}; falling back to cache extract")
                    }
                }
            }

            // Case 3: Sparse super.img (or live/multi-extent fallback without dmsetup) -> extract single partition to cache & mount!
            val tmpDir = File(context.cacheDir, "super_mounts").apply { mkdirs() }
            val tmpImg = File(tmpDir, "${PrivilegedBackend.sanitizeMountName(partition.name)}_${System.currentTimeMillis()}.img")
            extractLogicalPartition(superInfo, partition, tmpImg, backend, onProgress).getOrThrow()
            backend.mountImageFile(
                filePath = tmpImg.absolutePath,
                readOnly = true,
                fsTypeHint = fsHint,
                tempExtractedFile = tmpImg.absolutePath,
                displayNameOverride = "${partition.name}.img",
            ).getOrThrow()
        }
    }

    private fun buildDmTable(partition: LpPartitionInfo): List<String> {
        val lines = ArrayList<String>(partition.extents.size)
        var logicalSector = 0L
        for (ext in partition.extents) {
            if (ext.isZero) {
                lines.add("$logicalSector ${ext.numSectors} zero")
            } else {
                lines.add("$logicalSector ${ext.numSectors} linear __DEV__ ${ext.targetData}")
            }
            logicalSector += ext.numSectors
        }
        return lines
    }

    private fun detectFsFromHeader(buf: ByteArray): String {
        if (buf.all { it == 0.toByte() }) return "EMPTY"
        if (buf.size >= 4 && readIntLE(buf, 0) == SQUASHFS_MAGIC) return "SQUASHFS"
        if (buf.size >= 1028) {
            val magic1024 = readIntLE(buf, 1024)
            if (magic1024 == EROFS_SUPER_MAGIC) return "EROFS"
            if (magic1024 == F2FS_SUPER_MAGIC) return "F2FS"
        }
        if (buf.size >= 1082) {
            val extMagic = readShortLE(buf, 1080)
            if (extMagic == EXT_SUPER_MAGIC) return "EXT4"
        }
        return "RAW"
    }

    private data class TableDesc(val offset: Int, val numEntries: Int, val entrySize: Int)

    private fun readTableDesc(buf: ByteArray, off: Int): TableDesc = TableDesc(
        offset = readIntLE(buf, off),
        numEntries = readIntLE(buf, off + 4),
        entrySize = readIntLE(buf, off + 8),
    )

    private fun readShortLE(buf: ByteArray, off: Int): Int =
        (buf[off].toInt() and 0xFF) or ((buf[off + 1].toInt() and 0xFF) shl 8)

    private fun readIntLE(buf: ByteArray, off: Int): Int =
        (buf[off].toInt() and 0xFF) or
            ((buf[off + 1].toInt() and 0xFF) shl 8) or
            ((buf[off + 2].toInt() and 0xFF) shl 16) or
            ((buf[off + 3].toInt() and 0xFF) shl 24)

    private fun readUIntLE(buf: ByteArray, off: Int): Long =
        readIntLE(buf, off).toLong() and 0xFFFFFFFFL

    private fun readLongLE(buf: ByteArray, off: Int): Long {
        val lo = readUIntLE(buf, off)
        val hi = readUIntLE(buf, off + 4)
        return lo or (hi shl 32)
    }

    private fun readNullTerminatedAscii(buf: ByteArray, off: Int, maxLen: Int): String {
        var end = 0
        while (end < maxLen && off + end < buf.size && buf[off + end] != 0.toByte()) {
            end++
        }
        return String(buf, off, end, Charsets.US_ASCII)
    }
}
