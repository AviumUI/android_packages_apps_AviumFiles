/*
 * Copyright (C) 2026 The AviumUI Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.avium.files.ui.components

import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.avium.files.R
import org.avium.files.data.ActiveImageMount
import org.avium.files.data.FileItem
import org.avium.files.ui.theme.ExpressiveShapes
import org.avium.files.ui.theme.formatBytes
import java.io.File
import java.io.RandomAccessFile
import java.util.Locale

private val MOUNT_FS_TYPES = listOf(
    "auto",
    "ext4",
    "erofs",
    "f2fs",
    "exfat",
    "vfat",
    "ntfs",
    "iso9660",
    "udf",
    "squashfs",
)

private val READ_ONLY_FS_TYPES = setOf("erofs", "iso9660", "squashfs")

private const val SPARSE_MAGIC = 0xED26FF3A.toInt()
private const val LP_GEOMETRY_MAGIC = 0x616C4467
private const val CHUNK_TYPE_RAW = 0xCAC1
private const val CHUNK_TYPE_FILL = 0xCAC2
private const val CHUNK_TYPE_DONT_CARE = 0xCAC3
private const val CHUNK_TYPE_CRC32 = 0xCAC4

private data class DetectedDiskImageInfo(
    val formatLabel: String,
    val detectedFsType: String = "",
    val isSparse: Boolean = false,
    val isSuper: Boolean = false,
    val forceReadOnly: Boolean = false,
)

private fun readLeU16(buf: ByteArray, offset: Int): Int =
    (buf[offset].toInt() and 0xFF) or ((buf[offset + 1].toInt() and 0xFF) shl 8)

private fun readLeInt(buf: ByteArray, offset: Int): Int =
    (buf[offset].toInt() and 0xFF) or
        ((buf[offset + 1].toInt() and 0xFF) shl 8) or
        ((buf[offset + 2].toInt() and 0xFF) shl 16) or
        ((buf[offset + 3].toInt() and 0xFF) shl 24)

private fun readLeU32(buf: ByteArray, offset: Int): Long =
    readLeInt(buf, offset).toLong() and 0xFFFFFFFFL

private fun readAt(raf: RandomAccessFile, offset: Long, len: Int): ByteArray? {
    val fileLen = raf.length()
    if (offset < 0L || offset + len > fileLen) return null
    val buf = ByteArray(len)
    raf.seek(offset)
    var read = 0
    while (read < len) {
        val n = raf.read(buf, read, len - read)
        if (n <= 0) return null
        read += n
    }
    return buf
}

private fun readSparseLogicalRegion(
    raf: RandomAccessFile,
    logicalStart: Long,
    length: Int,
): ByteArray? {
    val hdr = readAt(raf, 0L, 28) ?: return null
    if (readLeInt(hdr, 0) != SPARSE_MAGIC) return null
    val fileHdrSz = readLeU16(hdr, 8).toLong()
    val chunkHdrSz = readLeU16(hdr, 10).toLong()
    val blkSz = readLeU32(hdr, 12)
    val totalChunks = readLeU32(hdr, 20)
    if (fileHdrSz < 28L || chunkHdrSz < 12L || blkSz == 0L) return null

    val out = ByteArray(length)
    val targetEnd = logicalStart + length
    var fileOffset = fileHdrSz
    var logicalPos = 0L
    var anyHit = false

    val maxChunks = totalChunks.coerceAtMost(2048L)
    for (i in 0L until maxChunks) {
        if (logicalPos >= targetEnd) break
        val ch = readAt(raf, fileOffset, 12) ?: break
        val chunkType = readLeU16(ch, 0)
        val chunkBlocks = readLeU32(ch, 4)
        val totalSz = readLeU32(ch, 8)
        if (totalSz < chunkHdrSz) break
        val payloadOffset = fileOffset + chunkHdrSz
        val payloadBytes = totalSz - chunkHdrSz
        val outBytes = chunkBlocks * blkSz
        val chunkEnd = logicalPos + outBytes

        if (chunkEnd > logicalStart && logicalPos < targetEnd) {
            val overlapStart = maxOf(logicalPos, logicalStart)
            val overlapEnd = minOf(chunkEnd, targetEnd)
            val copyLen = (overlapEnd - overlapStart).toInt()
            val dstOff = (overlapStart - logicalStart).toInt()
            when (chunkType) {
                CHUNK_TYPE_RAW -> {
                    val srcOff = payloadOffset + (overlapStart - logicalPos)
                    val data = readAt(raf, srcOff, copyLen)
                    if (data != null) {
                        System.arraycopy(data, 0, out, dstOff, copyLen)
                        anyHit = true
                    }
                }
                CHUNK_TYPE_FILL -> {
                    if (payloadBytes >= 4L) {
                        val pat = readAt(raf, payloadOffset, 4)
                        if (pat != null) {
                            for (k in 0 until copyLen) {
                                out[dstOff + k] = pat[((overlapStart - logicalPos + k) and 3L).toInt()]
                            }
                            anyHit = true
                        }
                    }
                }
                CHUNK_TYPE_DONT_CARE, CHUNK_TYPE_CRC32 -> {
                    anyHit = true
                }
            }
        }

        if (chunkType != CHUNK_TYPE_CRC32) {
            logicalPos = chunkEnd
        }
        fileOffset += totalSz
    }
    return if (anyHit) out else null
}

private fun detectFsFromBuffer(head4096: ByteArray, isoProbe: ByteArray?): Pair<String, String>? {
    if (head4096.size >= 4) {
        val m0 = readLeInt(head4096, 0)
        if (m0 == 0x73717368 || m0 == 0x68737173) {
            return "SQUASHFS" to "squashfs"
        }
    }
    if (head4096.size >= 1082) {
        if (readLeU16(head4096, 0x438) == 0xEF53) {
            return "EXT4" to "ext4"
        }
    }
    if (head4096.size >= 1028) {
        val m1024 = readLeInt(head4096, 0x400)
        if (m1024 == 0xE0F5E1E2.toInt()) {
            return "EROFS" to "erofs"
        }
        if (m1024 == 0xF2F52010.toInt()) {
            return "F2FS" to "f2fs"
        }
    }
    if (isoProbe != null && isoProbe.size >= 5) {
        val isoSig = String(isoProbe, 0, 5, Charsets.US_ASCII)
        if (isoSig == "CD001") {
            return "ISO9660" to "iso9660"
        }
    }
    if (head4096.size >= 512) {
        val oem = String(head4096, 3, 8, Charsets.US_ASCII)
        if (oem == "EXFAT   ") return "EXFAT" to "exfat"
        if (oem == "NTFS    ") return "NTFS" to "ntfs"
        if ((head4096[0x1FE].toInt() and 0xFF) == 0x55 &&
            (head4096[0x1FF].toInt() and 0xFF) == 0xAA
        ) {
            val fat32 = String(head4096, 0x52, 8, Charsets.US_ASCII)
            val fat16 = String(head4096, 0x36, 8, Charsets.US_ASCII)
            if (fat32.startsWith("FAT32") || fat16.startsWith("FAT16") ||
                fat16.startsWith("FAT12") || fat16.startsWith("FAT ")
            ) {
                return "VFAT" to "vfat"
            }
        }
    }
    return null
}

private fun readSparseLogicalRegionFromBytes(
    buf: ByteArray,
    logicalStart: Long,
    length: Int,
): ByteArray? {
    if (buf.size < 28) return null
    if (readLeInt(buf, 0) != SPARSE_MAGIC) return null
    val fileHdrSz = readLeU16(buf, 8).toLong()
    val chunkHdrSz = readLeU16(buf, 10).toLong()
    val blkSz = readLeU32(buf, 12)
    val totalChunks = readLeU32(buf, 20)
    if (fileHdrSz < 28L || chunkHdrSz < 12L || blkSz == 0L) return null

    val out = ByteArray(length)
    val targetEnd = logicalStart + length
    var fileOffset = fileHdrSz
    var logicalPos = 0L
    var anyHit = false

    val maxChunks = totalChunks.coerceAtMost(2048L)
    for (i in 0L until maxChunks) {
        if (logicalPos >= targetEnd) break
        if (fileOffset < 0L || fileOffset + 12L > buf.size.toLong()) break
        val off = fileOffset.toInt()
        val chunkType = readLeU16(buf, off)
        val chunkBlocks = readLeU32(buf, off + 4)
        val totalSz = readLeU32(buf, off + 8)
        if (totalSz < chunkHdrSz) break
        val payloadOffset = fileOffset + chunkHdrSz
        val payloadBytes = totalSz - chunkHdrSz
        val outBytes = chunkBlocks * blkSz
        val chunkEnd = logicalPos + outBytes

        if (chunkEnd > logicalStart && logicalPos < targetEnd) {
            val overlapStart = maxOf(logicalPos, logicalStart)
            val overlapEnd = minOf(chunkEnd, targetEnd)
            val copyLen = (overlapEnd - overlapStart).toInt()
            val dstOff = (overlapStart - logicalStart).toInt()
            when (chunkType) {
                CHUNK_TYPE_RAW -> {
                    val srcOff = payloadOffset + (overlapStart - logicalPos)
                    if (srcOff >= 0L && srcOff + copyLen <= buf.size.toLong()) {
                        System.arraycopy(buf, srcOff.toInt(), out, dstOff, copyLen)
                        anyHit = true
                    }
                }
                CHUNK_TYPE_FILL -> {
                    if (payloadBytes >= 4L && payloadOffset >= 0L && payloadOffset + 4L <= buf.size.toLong()) {
                        val patOff = payloadOffset.toInt()
                        for (k in 0 until copyLen) {
                            out[dstOff + k] = buf[patOff + ((overlapStart - logicalPos + k) and 3L).toInt()]
                        }
                        anyHit = true
                    }
                }
                CHUNK_TYPE_DONT_CARE, CHUNK_TYPE_CRC32 -> {
                    anyHit = true
                }
            }
        }

        if (chunkType != CHUNK_TYPE_CRC32) {
            logicalPos = chunkEnd
        }
        fileOffset += totalSz
    }
    return if (anyHit) out else null
}

private fun sniffDiskImageFromHeaderBytes(
    buf: ByteArray,
    ext: String,
): DetectedDiskImageInfo {
    val isSparse = (buf.size >= 4 && readLeInt(buf, 0) == SPARSE_MAGIC) || ext == "simg"
    if (isSparse) {
        val lp1 = readSparseLogicalRegionFromBytes(buf, 0x1000L, 4)
        val lp2 = readSparseLogicalRegionFromBytes(buf, 0x2000L, 4)
        val isSuper = (lp1 != null && readLeInt(lp1, 0) == LP_GEOMETRY_MAGIC) ||
            (lp2 != null && readLeInt(lp2, 0) == LP_GEOMETRY_MAGIC)
        if (isSuper) {
            return DetectedDiskImageInfo(
                formatLabel = "Android Super (SIMG)",
                isSparse = true,
                isSuper = true,
                forceReadOnly = true,
            )
        }
        val head = readSparseLogicalRegionFromBytes(buf, 0L, 4096)
        val inner = if (head != null) detectFsFromBuffer(head, null) else null
        if (inner != null) {
            return DetectedDiskImageInfo(
                formatLabel = "Android Sparse (${inner.first})",
                detectedFsType = inner.second,
                isSparse = true,
                forceReadOnly = inner.second in READ_ONLY_FS_TYPES,
            )
        }
        return DetectedDiskImageInfo(
            formatLabel = "Android Sparse (SIMG)",
            isSparse = true,
        )
    }

    val hasLp1 = buf.size >= 0x1004 && readLeInt(buf, 0x1000) == LP_GEOMETRY_MAGIC
    val hasLp2 = buf.size >= 0x2004 && readLeInt(buf, 0x2000) == LP_GEOMETRY_MAGIC
    if (hasLp1 || hasLp2) {
        return DetectedDiskImageInfo(
            formatLabel = "Android Super (LP)",
            isSuper = true,
            forceReadOnly = true,
        )
    }

    val headLen = minOf(buf.size, 4096)
    val head = if (headLen > 0) buf.copyOfRange(0, headLen) else null
    val isoProbe = when {
        buf.size >= 0x8006 -> buf.copyOfRange(0x8001, 0x8006)
        else -> null
    }?.takeIf { String(it, Charsets.US_ASCII) == "CD001" }
        ?: (if (buf.size >= 0x8806) buf.copyOfRange(0x8801, 0x8806) else null)
            ?.takeIf { String(it, Charsets.US_ASCII) == "CD001" }
        ?: (if (buf.size >= 0x9006) buf.copyOfRange(0x9001, 0x9006) else null)
            ?.takeIf { String(it, Charsets.US_ASCII) == "CD001" }
    val detected = if (head != null) detectFsFromBuffer(head, isoProbe) else null
    if (detected != null) {
        return DetectedDiskImageInfo(
            formatLabel = detected.first,
            detectedFsType = detected.second,
            forceReadOnly = detected.second in READ_ONLY_FS_TYPES,
        )
    }

    return when (ext) {
        "iso" -> DetectedDiskImageInfo(
            formatLabel = "ISO9660",
            detectedFsType = "iso9660",
            forceReadOnly = true,
        )
        else -> DetectedDiskImageInfo(formatLabel = "")
    }
}

private suspend fun sniffDiskImageHeader(
    item: FileItem,
    readHeaderBytes: (suspend (String, Int) -> ByteArray?)? = null,
): DetectedDiskImageInfo {
    val ext = item.extension.lowercase(Locale.ROOT)
    val file = File(item.path)
    if (!file.exists() || !file.isFile || !file.canRead()) {
        if (readHeaderBytes != null) {
            val headerBuf = runCatching { readHeaderBytes(item.path, 65536) }.getOrNull()
            if (headerBuf != null && headerBuf.isNotEmpty()) {
                return sniffDiskImageFromHeaderBytes(headerBuf, ext)
            }
        }
        return when (ext) {
            "simg" -> DetectedDiskImageInfo(formatLabel = "Android Sparse (SIMG)", isSparse = true)
            "iso" -> DetectedDiskImageInfo(formatLabel = "ISO9660", detectedFsType = "iso9660", forceReadOnly = true)
            else -> DetectedDiskImageInfo(formatLabel = "")
        }
    }

    return runCatching {
        RandomAccessFile(file, "r").use { raf ->
            val magic4 = readAt(raf, 0L, 4)
            val isSparse = (magic4 != null && readLeInt(magic4, 0) == SPARSE_MAGIC) || ext == "simg"

            if (isSparse) {
                val lp1 = readSparseLogicalRegion(raf, 0x1000L, 4)
                val lp2 = readSparseLogicalRegion(raf, 0x2000L, 4)
                val isSuper = (lp1 != null && readLeInt(lp1, 0) == LP_GEOMETRY_MAGIC) ||
                    (lp2 != null && readLeInt(lp2, 0) == LP_GEOMETRY_MAGIC)
                if (isSuper) {
                    return@use DetectedDiskImageInfo(
                        formatLabel = "Android Super (SIMG)",
                        isSparse = true,
                        isSuper = true,
                        forceReadOnly = true,
                    )
                }
                val head = readSparseLogicalRegion(raf, 0L, 4096)
                val inner = if (head != null) detectFsFromBuffer(head, null) else null
                if (inner != null) {
                    return@use DetectedDiskImageInfo(
                        formatLabel = "Android Sparse (${inner.first})",
                        detectedFsType = inner.second,
                        isSparse = true,
                        forceReadOnly = inner.second in READ_ONLY_FS_TYPES,
                    )
                }
                return@use DetectedDiskImageInfo(
                    formatLabel = "Android Sparse (SIMG)",
                    isSparse = true,
                )
            }

            val lp1 = readAt(raf, 0x1000L, 4)
            val lp2 = readAt(raf, 0x2000L, 4)
            if ((lp1 != null && readLeInt(lp1, 0) == LP_GEOMETRY_MAGIC) ||
                (lp2 != null && readLeInt(lp2, 0) == LP_GEOMETRY_MAGIC)
            ) {
                return@use DetectedDiskImageInfo(
                    formatLabel = "Android Super (LP)",
                    isSuper = true,
                    forceReadOnly = true,
                )
            }

            val headLen = minOf(raf.length(), 4096L).toInt()
            val head = if (headLen > 0) readAt(raf, 0L, headLen) else null
            val isoProbe = readAt(raf, 0x8001L, 5) ?: readAt(raf, 0x8801L, 5) ?: readAt(raf, 0x9001L, 5)
            val detected = if (head != null) detectFsFromBuffer(head, isoProbe) else null
            if (detected != null) {
                return@use DetectedDiskImageInfo(
                    formatLabel = detected.first,
                    detectedFsType = detected.second,
                    forceReadOnly = detected.second in READ_ONLY_FS_TYPES,
                )
            }

            if (ext == "iso") {
                DetectedDiskImageInfo(
                    formatLabel = "ISO9660",
                    detectedFsType = "iso9660",
                    forceReadOnly = true,
                )
            } else {
                DetectedDiskImageInfo(formatLabel = "")
            }
        }
    }.getOrElse {
        when (ext) {
            "simg" -> DetectedDiskImageInfo(formatLabel = "Android Sparse (SIMG)", isSparse = true)
            "iso" -> DetectedDiskImageInfo(formatLabel = "ISO9660", detectedFsType = "iso9660", forceReadOnly = true)
            else -> DetectedDiskImageInfo(formatLabel = "")
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun MountImageQuickBottomSheet(
    item: FileItem,
    existingMount: ActiveImageMount?,
    canMount: Boolean,
    onMountAndBrowse: (readOnly: Boolean, fsType: String) -> Unit,
    onBrowseExisting: (String) -> Unit,
    onUnmountExisting: (ActiveImageMount) -> Unit,
    onOpenAsArchive: () -> Unit,
    onInspectSuper: () -> Unit,
    onCheckFs: () -> Unit,
    onConvertSimgToRaw: () -> Unit,
    onDismiss: () -> Unit,
    readHeaderBytes: (suspend (String, Int) -> ByteArray?)? = null,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val extLower = remember(item.extension) { item.extension.lowercase(Locale.ROOT) }

    var isDetecting by remember(item.path) { mutableStateOf(true) }
    var detected by remember(item.path) { mutableStateOf<DetectedDiskImageInfo?>(null) }
    var readOnly by remember(item.path) { mutableStateOf(true) }
    var selectedFs by remember(item.path) { mutableStateOf("auto") }

    LaunchedEffect(item.path, readHeaderBytes) {
        isDetecting = true
        val info = withContext(Dispatchers.IO) { sniffDiskImageHeader(item, readHeaderBytes) }
        detected = info
        if (info.forceReadOnly) {
            readOnly = true
        }
        isDetecting = false
    }

    val isSparse = detected?.isSparse == true || extLower == "simg"
    val isSuper = detected?.isSuper == true || item.name.lowercase(Locale.ROOT).startsWith("super")
    val isIso = extLower == "iso" || detected?.detectedFsType == "iso9660"
    val forceReadOnly = (detected?.forceReadOnly == true) || (selectedFs in READ_ONLY_FS_TYPES)
    val effectiveReadOnly = if (forceReadOnly) true else readOnly

    val formatPillText = when {
        isDetecting -> stringResource(R.string.mount_quick_detecting)
        !detected?.formatLabel.isNullOrBlank() -> detected!!.formatLabel
        else -> stringResource(R.string.mount_quick_unknown_format)
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = ExpressiveShapes.SheetShape,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                // Header: Icon, Name, Size, Detected Format Pill
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = if (isSuper) {
                            MaterialTheme.colorScheme.tertiaryContainer
                        } else {
                            MaterialTheme.colorScheme.primaryContainer
                        },
                        contentColor = if (isSuper) {
                            MaterialTheme.colorScheme.onTertiaryContainer
                        } else {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        },
                        modifier = Modifier.size(48.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                painter = painterResource(
                                    if (isSuper) R.drawable.ic_layers else R.drawable.ic_disc,
                                ),
                                contentDescription = null,
                                modifier = Modifier.size(24.dp),
                            )
                        }
                    }
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = item.name,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = formatBytes(item.sizeBytes),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Surface(
                                shape = ExpressiveShapes.PillShape,
                                color = when {
                                    isSuper -> MaterialTheme.colorScheme.tertiaryContainer
                                    isSparse -> MaterialTheme.colorScheme.secondaryContainer
                                    else -> MaterialTheme.colorScheme.surfaceContainerHighest
                                },
                                contentColor = when {
                                    isSuper -> MaterialTheme.colorScheme.onTertiaryContainer
                                    isSparse -> MaterialTheme.colorScheme.onSecondaryContainer
                                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            ) {
                                Text(
                                    text = formatPillText,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
                                )
                            }
                        }
                    }
                }

                // Already Mounted State vs Mount Controls
                if (existingMount != null) {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f),
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_check),
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(R.string.mount_quick_already_mounted, existingMount.mountPoint),
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                val meta = buildList {
                                    if (existingMount.fsType.isNotBlank()) add(existingMount.fsType.uppercase(Locale.ROOT))
                                    add(if (existingMount.readOnly) "RO" else "RW")
                                    if (existingMount.loopDev.isNotBlank()) add(existingMount.loopDev)
                                }.joinToString(" · ")
                                if (meta.isNotBlank()) {
                                    Text(
                                        text = meta,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f),
                                    )
                                }
                            }
                        }
                    }

                    Button(
                        onClick = { onBrowseExisting(existingMount.mountPoint) },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        contentPadding = PaddingValues(vertical = 14.dp),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_folder_open),
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.mount_quick_browse_mounted))
                    }

                    OutlinedButton(
                        onClick = { onUnmountExisting(existingMount) },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = MaterialTheme.colorScheme.error,
                        ),
                        contentPadding = PaddingValues(vertical = 12.dp),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_eject),
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.tools_action_unmount))
                    }
                } else {
                    if (isSuper) {
                        Button(
                            onClick = onInspectSuper,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(16.dp),
                            contentPadding = PaddingValues(vertical = 14.dp),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_layers),
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.mount_quick_inspect_super))
                        }
                    }

                    if (canMount) {
                        if (!isSuper) {
                            Button(
                                onClick = {
                                    onMountAndBrowse(
                                        effectiveReadOnly,
                                        if (selectedFs == "auto") "" else selectedFs,
                                    )
                                },
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(16.dp),
                                contentPadding = PaddingValues(vertical = 14.dp),
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_disc),
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(stringResource(R.string.mount_quick_mount_and_browse))
                            }
                        }

                        // Inline Read-Only Toggle
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = stringResource(R.string.tools_mount_read_only),
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Medium,
                                    )
                                    if (forceReadOnly) {
                                        Text(
                                            text = stringResource(R.string.mount_quick_ro_forced_hint),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                                Switch(
                                    checked = effectiveReadOnly,
                                    onCheckedChange = { readOnly = it },
                                    enabled = !forceReadOnly,
                                )
                            }
                        }

                        // Compact FS Type Chip Row
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = stringResource(R.string.mount_quick_fs_type_label),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                fontWeight = FontWeight.SemiBold,
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                MOUNT_FS_TYPES.forEach { fs ->
                                    val isSelected = selectedFs == fs
                                    FilterChip(
                                        selected = isSelected,
                                        onClick = {
                                            selectedFs = fs
                                            if (fs in READ_ONLY_FS_TYPES) {
                                                readOnly = true
                                            }
                                        },
                                        shape = ExpressiveShapes.PillShape,
                                        leadingIcon = if (isSelected) {
                                            {
                                                Icon(
                                                    painter = painterResource(R.drawable.ic_check),
                                                    contentDescription = null,
                                                    modifier = Modifier.size(15.dp),
                                                )
                                            }
                                        } else {
                                            null
                                        },
                                        label = {
                                            Text(
                                                text = if (fs == "auto") "Auto" else fs,
                                                style = MaterialTheme.typography.labelMedium,
                                            )
                                        },
                                    )
                                }
                            }
                        }

                        if (isSuper) {
                            FilledTonalButton(
                                onClick = {
                                    onMountAndBrowse(
                                        effectiveReadOnly,
                                        if (selectedFs == "auto") "" else selectedFs,
                                    )
                                },
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(14.dp),
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_disc),
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(stringResource(R.string.mount_quick_mount_and_browse))
                            }
                        }

                        if (isSparse) {
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f),
                                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    modifier = Modifier.padding(12.dp),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    verticalAlignment = Alignment.Top,
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_info),
                                        contentDescription = null,
                                        modifier = Modifier
                                            .padding(top = 2.dp)
                                            .size(16.dp),
                                    )
                                    Text(
                                        text = stringResource(R.string.mount_quick_simg_hint),
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                            }
                        }
                    } else {
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.Top,
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_info),
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier
                                        .padding(top = 2.dp)
                                        .size(16.dp),
                                )
                                Text(
                                    text = stringResource(R.string.mount_quick_no_root_hint),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                // Secondary 1-tap Actions
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = stringResource(R.string.mount_quick_more_actions),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontWeight = FontWeight.SemiBold,
                    )

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (isIso || extLower in setOf("img", "simg", "iso", "raw")) {
                            QuickActionTonalChip(
                                iconRes = R.drawable.ic_archive,
                                label = stringResource(R.string.mount_quick_open_archive),
                                emphasized = isIso && !canMount,
                                onClick = onOpenAsArchive,
                            )
                        }

                        if (!isSuper && extLower in setOf("img", "simg")) {
                            QuickActionTonalChip(
                                iconRes = R.drawable.ic_layers,
                                label = stringResource(R.string.mount_quick_inspect_super),
                                emphasized = false,
                                onClick = onInspectSuper,
                            )
                        }

                        if (!isIso) {
                            QuickActionTonalChip(
                                iconRes = R.drawable.ic_build,
                                label = stringResource(R.string.mount_quick_check_fs),
                                emphasized = false,
                                onClick = onCheckFs,
                            )
                        }

                        if (isSparse) {
                            QuickActionTonalChip(
                                iconRes = R.drawable.ic_save,
                                label = stringResource(R.string.mount_quick_convert_simg),
                                emphasized = true,
                                onClick = onConvertSimgToRaw,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun QuickActionTonalChip(
    @DrawableRes iconRes: Int,
    label: String,
    emphasized: Boolean,
    onClick: () -> Unit,
) {
    FilledTonalButton(
        onClick = onClick,
        shape = RoundedCornerShape(14.dp),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
        colors = if (emphasized) {
            ButtonDefaults.filledTonalButtonColors(
                containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
            )
        } else {
            ButtonDefaults.filledTonalButtonColors()
        },
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = null,
            modifier = Modifier.size(16.dp),
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
        )
    }
}
