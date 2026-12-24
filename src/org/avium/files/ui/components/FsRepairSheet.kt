// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0

package org.avium.files.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.DrawableRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.avium.files.R
import org.avium.files.data.ActiveImageMount
import org.avium.files.data.DevicePartitionInfo
import org.avium.files.data.ExternalDiskInfo
import org.avium.files.data.FsRepairMode
import org.avium.files.data.FsRepairResult
import org.avium.files.ui.theme.ExpressiveShapes
import org.avium.files.ui.theme.formatBytes
import org.avium.files.ui.theme.groupedItemShape
import java.io.File
import java.io.FileInputStream
import java.util.Locale

enum class FsRepairVerdict {
    HEALTHY,
    REPAIRED,
    ERRORS_FOUND,
    TOOL_MISSING,
    FAILED,
}

fun evaluateFsRepairVerdict(result: FsRepairResult): FsRepairVerdict = when {
    result.exitCode == 0 -> FsRepairVerdict.HEALTHY
    (result.exitCode == 1 || result.exitCode == 2) && result.mode != FsRepairMode.CHECK_ONLY -> FsRepairVerdict.REPAIRED
    (result.exitCode == 1 || result.exitCode == 4) && result.mode == FsRepairMode.CHECK_ONLY -> FsRepairVerdict.ERRORS_FOUND
    result.exitCode == 127 -> FsRepairVerdict.TOOL_MISSING
    else -> FsRepairVerdict.FAILED
}

@Composable
fun FsRepairVerdictPill(
    result: FsRepairResult,
    modifier: Modifier = Modifier,
) {
    val verdict = evaluateFsRepairVerdict(result)
    val containerColor = when (verdict) {
        FsRepairVerdict.HEALTHY, FsRepairVerdict.REPAIRED -> MaterialTheme.colorScheme.primaryContainer
        FsRepairVerdict.ERRORS_FOUND -> MaterialTheme.colorScheme.tertiaryContainer
        FsRepairVerdict.TOOL_MISSING, FsRepairVerdict.FAILED -> MaterialTheme.colorScheme.errorContainer
    }
    val contentColor = when (verdict) {
        FsRepairVerdict.HEALTHY, FsRepairVerdict.REPAIRED -> MaterialTheme.colorScheme.onPrimaryContainer
        FsRepairVerdict.ERRORS_FOUND -> MaterialTheme.colorScheme.onTertiaryContainer
        FsRepairVerdict.TOOL_MISSING, FsRepairVerdict.FAILED -> MaterialTheme.colorScheme.onErrorContainer
    }
    val iconRes = when (verdict) {
        FsRepairVerdict.HEALTHY -> R.drawable.ic_check
        FsRepairVerdict.REPAIRED -> R.drawable.ic_build
        FsRepairVerdict.ERRORS_FOUND, FsRepairVerdict.TOOL_MISSING -> R.drawable.ic_info
        FsRepairVerdict.FAILED -> R.drawable.ic_close
    }
    val label = when (verdict) {
        FsRepairVerdict.HEALTHY -> stringResource(R.string.tools_fs_status_healthy)
        FsRepairVerdict.REPAIRED -> stringResource(R.string.tools_fs_status_repaired)
        FsRepairVerdict.ERRORS_FOUND -> stringResource(R.string.tools_fs_status_errors_found)
        FsRepairVerdict.TOOL_MISSING -> stringResource(R.string.tools_fs_status_tool_missing)
        FsRepairVerdict.FAILED -> stringResource(R.string.tools_fs_status_failed, result.exitCode)
    }

    Surface(
        modifier = modifier,
        shape = ExpressiveShapes.PillShape,
        color = containerColor,
        contentColor = contentColor,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = null,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private data class QuickTargetOption(
    val key: String,
    val path: String,
    val title: String,
    val subtitle: String,
    val fsType: String,
    val sizeLabel: String,
    @DrawableRes val iconRes: Int,
    val isMounted: Boolean = false,
)

private val SUPPORTED_FS_TYPES = listOf("auto", "ext4", "f2fs", "exfat", "vfat", "ntfs", "erofs")

private val EXCLUDED_PARTITION_BASES = setOf(
    "boot",
    "init_boot",
    "vendor_boot",
    "recovery",
    "dtbo",
    "vbmeta",
    "misc",
    "super",
    "frp",
    "fsc",
    "fsg",
    "modem",
    "dsp",
    "abl",
    "xbl",
    "tz",
    "hyp",
    "keymaster",
    "devcfg",
    "rpm",
    "aop",
    "qupfw",
    "uefisecapp",
    "storsec",
    "imagefv",
    "featenabler",
    "shrm",
    "cpucp",
    "logfs",
    "spunvm",
    "ssd",
    "keystore",
    "ddr",
    "cdt",
    "splash",
    "logo",
    "param",
    "secdata",
    "devinfo",
    "dip",
    "mdtp",
    "rawdump",
    "userdata",
    "metadata",
    "persist",
)

private val EXCLUDED_SYSTEM_MOUNTS = setOf(
    "/",
    "/system",
    "/vendor",
    "/product",
    "/system_ext",
    "/odm",
    "/data",
    "/metadata",
    "/mnt/vendor/persist",
    "/apex",
)

private val EXTERNAL_BLOCK_DEV_REGEX = Regex("^/dev/block/(sd[a-z][0-9]+|mmcblk[1-9]p[0-9]+)$")

private fun isSparseImagePathOrMagic(path: String): Boolean {
    val clean = path.trim()
    if (clean.isEmpty()) return false
    if (clean.lowercase(Locale.ROOT).endsWith(".simg")) return true
    if (clean.startsWith("/dev/")) return false
    val file = File(clean)
    if (!file.exists() || !file.isFile || !file.canRead() || file.length() < 28L) return false
    return runCatching {
        FileInputStream(file).use { fis ->
            val hdr = ByteArray(4)
            if (fis.read(hdr) != 4) return@use false
            val magic = (hdr[0].toInt() and 0xFF) or
                ((hdr[1].toInt() and 0xFF) shl 8) or
                ((hdr[2].toInt() and 0xFF) shl 16) or
                ((hdr[3].toInt() and 0xFF) shl 24)
            magic == 0xED26FF3A.toInt()
        }
    }.getOrDefault(false)
}

private fun normalizeSupportedFsType(raw: String?): String {
    val cleaned = raw?.trim()?.lowercase(Locale.ROOT).orEmpty()
    return when (cleaned) {
        "ext2", "ext3", "ext4" -> "ext4"
        "f2fs" -> "f2fs"
        "exfat" -> "exfat"
        "vfat", "fat", "fat16", "fat32", "msdos" -> "vfat"
        "ntfs", "ntfs3" -> "ntfs"
        "erofs" -> "erofs"
        else -> "auto"
    }
}

private fun externalDiskPartitionPath(baseDev: String, partNumber: Int): String {
    val clean = baseDev.trim()
    val separator = if (clean.isNotEmpty() && clean.last().isDigit()) "p" else ""
    return "$clean$separator$partNumber"
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun FsRepairBottomSheet(
    initialTarget: String,
    externalDisks: List<ExternalDiskInfo>,
    activeMounts: List<ActiveImageMount>,
    devicePartitions: List<DevicePartitionInfo>,
    isRunning: Boolean,
    lastResult: FsRepairResult?,
    onRun: (target: String, fsType: String, mode: FsRepairMode) -> Unit,
    onClearResult: () -> Unit,
    onConvertSimgToRaw: ((srcPath: String, onConverted: (String) -> Unit) -> Unit)? = null,
    onUnmountTarget: ((String) -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()

    var target by remember(initialTarget) { mutableStateOf(initialTarget) }
    var fsType by remember { mutableStateOf("auto") }
    var mode by remember { mutableStateOf(FsRepairMode.CHECK_ONLY) }
    var isResolvingPickedFile by remember { mutableStateOf(false) }
    var pickedViaSafTempCopy by remember { mutableStateOf(false) }
    var isSparseTarget by remember { mutableStateOf(false) }

    LaunchedEffect(target) {
        val current = target.trim()
        isSparseTarget = if (current.isEmpty()) {
            false
        } else {
            withContext(Dispatchers.IO) { isSparseImagePathOrMagic(current) }
        }
    }

    val imagePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        coroutineScope.launch {
            isResolvingPickedFile = true
            val resolved = withContext(Dispatchers.IO) {
                resolvePickedImagePath(context, uri)
            }
            isResolvingPickedFile = false
            if (resolved != null && resolved.path.isNotBlank()) {
                target = resolved.path
                fsType = "auto"
                pickedViaSafTempCopy = resolved.isSafTempCopy
            }
        }
    }

    val externalTargets = remember(externalDisks) {
        buildList {
            externalDisks.forEach { disk ->
                val baseDev = disk.blockDevPath?.trim().orEmpty()
                if (baseDev.isEmpty() && disk.volumes.none { it.blockDevPath.isNotBlank() }) return@forEach
                val iconRes = if (disk.isUsb) R.drawable.ic_usb else R.drawable.ic_sd_storage
                val diskSize = if (disk.sizeBytes > 0L) formatBytes(disk.sizeBytes) else ""
                if (disk.volumes.isNotEmpty()) {
                    disk.volumes.forEachIndexed { idx, vol ->
                        val partPath = vol.blockDevPath.trim().ifBlank {
                            if (baseDev.isNotEmpty()) externalDiskPartitionPath(baseDev, idx + 1) else ""
                        }
                        if (partPath.isEmpty()) return@forEachIndexed
                        val label = vol.fsLabel.ifBlank { vol.label }
                            .ifBlank { disk.description }
                            .ifBlank { partPath.substringAfterLast('/') }
                        val subtitle = if (vol.isMounted && vol.path.isNotBlank()) {
                            context.getString(R.string.tools_fs_mounted_label, vol.path)
                        } else {
                            partPath
                        }
                        add(
                            QuickTargetOption(
                                key = "ext:${disk.id}:${vol.id}:$idx",
                                path = partPath,
                                title = label,
                                subtitle = subtitle,
                                fsType = vol.fsType,
                                sizeLabel = diskSize,
                                iconRes = iconRes,
                                isMounted = vol.isMounted,
                            ),
                        )
                    }
                } else if (baseDev.isNotEmpty()) {
                    val partPath = externalDiskPartitionPath(baseDev, 1)
                    add(
                        QuickTargetOption(
                            key = "ext:${disk.id}:raw",
                            path = partPath,
                            title = disk.description.ifBlank { partPath.substringAfterLast('/') },
                            subtitle = partPath,
                            fsType = "",
                            sizeLabel = diskSize,
                            iconRes = iconRes,
                            isMounted = false,
                        ),
                    )
                }
            }
        }
    }

    val mountTargets = remember(activeMounts) {
        activeMounts.mapNotNull { mount ->
            if (mount.backend.equals("Live-System", ignoreCase = true)) return@mapNotNull null
            val path = mount.sourcePath.ifBlank { mount.loopDev }.trim()
            if (path.isEmpty()) return@mapNotNull null
            val subtitle = if (mount.mountPoint.isNotBlank()) {
                context.getString(R.string.tools_fs_mounted_label, mount.mountPoint)
            } else {
                mount.loopDev.ifBlank { path }
            }
            QuickTargetOption(
                key = "mnt:${mount.id}:$path",
                path = path,
                title = mount.displayName.ifBlank { path.substringAfterLast('/') },
                subtitle = subtitle,
                fsType = mount.fsType,
                sizeLabel = if (mount.readOnly) "RO" else "RW",
                iconRes = R.drawable.ic_disc,
                isMounted = true,
            )
        }
    }

    val partitionTargets = remember(devicePartitions) {
        val seenPaths = HashSet<String>()
        devicePartitions
            .asSequence()
            .filter { p ->
                val resolvedPath = p.devPath.ifBlank { p.realPath }.trim()
                if (resolvedPath.isBlank()) return@filter false
                val baseName = p.name.lowercase(Locale.ROOT).removeSuffix("_a").removeSuffix("_b")
                if (baseName in EXCLUDED_PARTITION_BASES ||
                    baseName.startsWith("vbmeta_") ||
                    baseName.startsWith("xbl_")
                ) {
                    return@filter false
                }
                val mnt = p.mountPoint.trim()
                if (mnt in EXCLUDED_SYSTEM_MOUNTS || mnt.startsWith("/apex/")) {
                    return@filter false
                }
                val hasCheckableFs = normalizeSupportedFsType(p.fsType) != "auto"
                val isUnmountedExternalOrCacheOrDsu = mnt.isEmpty() && (
                    baseName == "cache" ||
                        baseName.contains("_gsi") ||
                        EXTERNAL_BLOCK_DEV_REGEX.matches(resolvedPath)
                    )
                hasCheckableFs || isUnmountedExternalOrCacheOrDsu
            }
            .sortedWith(
                compareBy<DevicePartitionInfo> { it.mountPoint.isNotBlank() }
                    .thenByDescending { it.sizeBytes },
            )
            .mapNotNull { p ->
                val resolvedPath = p.devPath.ifBlank { p.realPath }.trim()
                if (!seenPaths.add(resolvedPath)) return@mapNotNull null
                val mnt = p.mountPoint.trim()
                val subtitle = if (mnt.isNotEmpty()) {
                    context.getString(R.string.tools_fs_mounted_label, mnt)
                } else {
                    resolvedPath.substringAfterLast('/')
                }
                QuickTargetOption(
                    key = "part:$resolvedPath",
                    path = resolvedPath,
                    title = p.name,
                    subtitle = subtitle,
                    fsType = p.fsType,
                    sizeLabel = if (p.sizeBytes > 0L) formatBytes(p.sizeBytes) else "",
                    iconRes = R.drawable.ic_storage,
                    isMounted = mnt.isNotEmpty(),
                )
            }
            .take(12)
            .toList()
    }

    val selectedOption = remember(target, externalTargets, mountTargets, partitionTargets) {
        val clean = target.trim()
        if (clean.isEmpty()) {
            null
        } else {
            externalTargets.firstOrNull { it.path == clean }
                ?: mountTargets.firstOrNull { it.path == clean }
                ?: partitionTargets.firstOrNull { it.path == clean }
        }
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
                    .padding(bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                // Header
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(ExpressiveShapes.ThumbShape)
                            .background(MaterialTheme.colorScheme.primaryContainer),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_build),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.tools_fs_repair_title),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = stringResource(R.string.tools_fs_repair_subtitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                // Target input + Pick Image File / Unmount First buttons
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = target,
                        onValueChange = {
                            target = it
                            pickedViaSafTempCopy = false
                        },
                        enabled = !isRunning,
                        label = { Text(stringResource(R.string.tools_fs_target_label)) },
                        placeholder = { Text("/dev/block/sda1 or /storage/.../disk.img") },
                        singleLine = true,
                        shape = RoundedCornerShape(16.dp),
                        trailingIcon = {
                            if (target.isNotEmpty() && !isRunning) {
                                IconButton(
                                    onClick = {
                                        target = ""
                                        pickedViaSafTempCopy = false
                                    },
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_close),
                                        contentDescription = stringResource(R.string.action_clear),
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FilledTonalButton(
                            onClick = { imagePickerLauncher.launch(arrayOf("*/*")) },
                            enabled = !isRunning && !isResolvingPickedFile,
                            shape = RoundedCornerShape(14.dp),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                        ) {
                            if (isResolvingPickedFile) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                )
                            } else {
                                Icon(
                                    painter = painterResource(R.drawable.ic_folder_open),
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = stringResource(R.string.tools_fs_pick_image),
                                style = MaterialTheme.typography.labelLarge,
                            )
                        }

                        if (selectedOption?.isMounted == true && onUnmountTarget != null) {
                            OutlinedButton(
                                onClick = { onUnmountTarget(selectedOption.path) },
                                enabled = !isRunning,
                                shape = RoundedCornerShape(14.dp),
                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_eject),
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    text = stringResource(R.string.tools_fs_unmount_first),
                                    style = MaterialTheme.typography.labelLarge,
                                )
                            }
                        }
                    }

                    if (pickedViaSafTempCopy) {
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = MaterialTheme.colorScheme.tertiaryContainer,
                            contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.Top,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_info),
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                                Text(
                                    text = stringResource(R.string.tools_fs_saf_temp_warning),
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                    }

                    if (isSparseTarget && onConvertSimgToRaw != null) {
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = MaterialTheme.colorScheme.tertiaryContainer,
                            contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_info),
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp),
                                    )
                                    Text(
                                        text = stringResource(R.string.tools_fs_simg_notice_title),
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                }
                                Text(
                                    text = stringResource(R.string.tools_fs_simg_notice_body),
                                    style = MaterialTheme.typography.bodySmall,
                                )
                                Button(
                                    onClick = {
                                        onConvertSimgToRaw(target.trim()) { newRawPath ->
                                            target = newRawPath
                                            fsType = "auto"
                                            pickedViaSafTempCopy = false
                                        }
                                    },
                                    enabled = !isRunning,
                                    shape = RoundedCornerShape(14.dp),
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = MaterialTheme.colorScheme.tertiary,
                                        contentColor = MaterialTheme.colorScheme.onTertiary,
                                    ),
                                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_save),
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        text = stringResource(R.string.mount_quick_convert_simg),
                                        style = MaterialTheme.typography.labelLarge,
                                    )
                                }
                            }
                        }
                    }
                }

                // Grouped Quick-Pick Targets
                if (externalTargets.isNotEmpty()) {
                    QuickTargetGroup(
                        title = stringResource(R.string.tools_fs_quick_external),
                        options = externalTargets,
                        contentTypeTag = "quick_external",
                        selectedPath = target,
                        enabled = !isRunning,
                        onSelect = { opt ->
                            target = opt.path
                            fsType = normalizeSupportedFsType(opt.fsType)
                            pickedViaSafTempCopy = false
                            if (opt.isMounted) mode = FsRepairMode.CHECK_ONLY
                        },
                    )
                }

                if (mountTargets.isNotEmpty()) {
                    QuickTargetGroup(
                        title = stringResource(R.string.tools_fs_quick_mounts),
                        options = mountTargets,
                        contentTypeTag = "quick_mount",
                        selectedPath = target,
                        enabled = !isRunning,
                        onSelect = { opt ->
                            target = opt.path
                            fsType = normalizeSupportedFsType(opt.fsType)
                            pickedViaSafTempCopy = false
                            if (opt.isMounted) mode = FsRepairMode.CHECK_ONLY
                        },
                    )
                }

                if (partitionTargets.isNotEmpty()) {
                    QuickTargetGroup(
                        title = stringResource(R.string.tools_fs_quick_partitions),
                        options = partitionTargets,
                        contentTypeTag = "quick_partition",
                        selectedPath = target,
                        enabled = !isRunning,
                        onSelect = { opt ->
                            target = opt.path
                            fsType = normalizeSupportedFsType(opt.fsType)
                            pickedViaSafTempCopy = false
                            if (opt.isMounted) mode = FsRepairMode.CHECK_ONLY
                        },
                    )
                }

                // Filesystem Type Chips
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = stringResource(R.string.tools_fs_type_label),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        SUPPORTED_FS_TYPES.forEach { ft ->
                            val selected = fsType == ft
                            FilterChip(
                                selected = selected,
                                onClick = { fsType = ft },
                                enabled = !isRunning,
                                leadingIcon = if (selected) {
                                    {
                                        Icon(
                                            painter = painterResource(R.drawable.ic_check),
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp),
                                        )
                                    }
                                } else {
                                    null
                                },
                                label = { Text(ft.uppercase(Locale.ROOT)) },
                            )
                        }
                    }
                }

                // Mode Selection Cards
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = stringResource(R.string.tools_fs_mode_label),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        FsRepairModeCard(
                            title = stringResource(R.string.tools_fs_mode_check),
                            description = stringResource(R.string.tools_fs_mode_check_desc),
                            iconRes = R.drawable.ic_shield,
                            selected = mode == FsRepairMode.CHECK_ONLY,
                            enabled = !isRunning,
                            shape = groupedItemShape(0, 3),
                            selectedContainer = MaterialTheme.colorScheme.primaryContainer,
                            selectedContent = MaterialTheme.colorScheme.onPrimaryContainer,
                            unselectedContainer = MaterialTheme.colorScheme.surfaceContainer,
                            accentColor = MaterialTheme.colorScheme.primary,
                            onClick = { mode = FsRepairMode.CHECK_ONLY },
                        )
                        FsRepairModeCard(
                            title = stringResource(R.string.tools_fs_mode_auto),
                            description = stringResource(R.string.tools_fs_mode_auto_desc),
                            iconRes = R.drawable.ic_build,
                            selected = mode == FsRepairMode.AUTO_REPAIR,
                            enabled = !isRunning,
                            shape = groupedItemShape(1, 3),
                            selectedContainer = MaterialTheme.colorScheme.secondaryContainer,
                            selectedContent = MaterialTheme.colorScheme.onSecondaryContainer,
                            unselectedContainer = MaterialTheme.colorScheme.surfaceContainer,
                            accentColor = MaterialTheme.colorScheme.secondary,
                            onClick = { mode = FsRepairMode.AUTO_REPAIR },
                        )
                        FsRepairModeCard(
                            title = stringResource(R.string.tools_fs_mode_deep),
                            description = stringResource(R.string.tools_fs_mode_deep_desc),
                            iconRes = R.drawable.ic_info,
                            selected = mode == FsRepairMode.DEEP_REPAIR,
                            enabled = !isRunning,
                            shape = groupedItemShape(2, 3),
                            selectedContainer = MaterialTheme.colorScheme.errorContainer,
                            selectedContent = MaterialTheme.colorScheme.onErrorContainer,
                            unselectedContainer = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.25f),
                            accentColor = MaterialTheme.colorScheme.error,
                            onClick = { mode = FsRepairMode.DEEP_REPAIR },
                        )
                    }
                }

                // Running Progress Banner
                if (isRunning) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(18.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.65f),
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_terminal),
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                    modifier = Modifier.size(18.dp),
                                )
                                Text(
                                    text = stringResource(R.string.tools_fs_running),
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                )
                            }
                            LinearProgressIndicator(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(6.dp)
                                    .clip(ExpressiveShapes.PillShape),
                            )
                        }
                    }
                }

                // Verdict & Log Result Card
                lastResult?.let { res ->
                    FsRepairResultCard(
                        result = res,
                        isRunning = isRunning,
                        onSwitchToAutoRepair = {
                            if (target.isBlank() && res.target.isNotBlank()) {
                                target = res.target
                            }
                            mode = FsRepairMode.AUTO_REPAIR
                        },
                        onCopyLog = {
                            val logText = res.output.ifBlank {
                                "${res.target} (${res.fsType}) exit=${res.exitCode}"
                            }
                            val cm = context.getSystemService(ClipboardManager::class.java)
                            cm?.setPrimaryClip(ClipData.newPlainText("fsck_log", logText))
                            Toast.makeText(
                                context,
                                context.getString(R.string.tools_fs_log_copied),
                                Toast.LENGTH_SHORT,
                            ).show()
                        },
                        onClearResult = onClearResult,
                    )
                }
            }

            // Sticky Bottom Action Bar
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedButton(
                    onClick = onDismiss,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(16.dp),
                ) {
                    Text(stringResource(R.string.action_close))
                }
                Button(
                    onClick = { onRun(target.trim(), fsType, mode) },
                    enabled = !isRunning && target.trim().isNotEmpty(),
                    modifier = Modifier.weight(1.4f),
                    shape = RoundedCornerShape(16.dp),
                    colors = when (mode) {
                        FsRepairMode.DEEP_REPAIR -> ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError,
                        )
                        FsRepairMode.AUTO_REPAIR -> ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.secondary,
                            contentColor = MaterialTheme.colorScheme.onSecondary,
                        )
                        FsRepairMode.CHECK_ONLY -> ButtonDefaults.buttonColors()
                    },
                ) {
                    Text(stringResource(R.string.tools_fs_run_btn))
                }
            }
        }
    }
}

@Composable
private fun QuickTargetGroup(
    title: String,
    options: List<QuickTargetOption>,
    contentTypeTag: String,
    selectedPath: String,
    enabled: Boolean,
    onSelect: (QuickTargetOption) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        LazyRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(
                items = options,
                key = { it.key },
                contentType = { contentTypeTag },
            ) { option ->
                val isSelected = selectedPath.trim() == option.path
                Surface(
                    onClick = { onSelect(option) },
                    enabled = enabled,
                    shape = RoundedCornerShape(16.dp),
                    color = if (isSelected) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHigh
                    },
                    border = if (isSelected) {
                        BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary)
                    } else {
                        null
                    },
                    modifier = Modifier.widthIn(min = 136.dp, max = 220.dp),
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(
                                painter = painterResource(option.iconRes),
                                contentDescription = null,
                                tint = if (isSelected) {
                                    MaterialTheme.colorScheme.onPrimaryContainer
                                } else {
                                    MaterialTheme.colorScheme.primary
                                },
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                text = option.title,
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                color = if (isSelected) {
                                    MaterialTheme.colorScheme.onPrimaryContainer
                                } else {
                                    MaterialTheme.colorScheme.onSurface
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                        }

                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            if (option.fsType.isNotBlank()) {
                                Surface(
                                    shape = ExpressiveShapes.PillShape,
                                    color = if (isSelected) {
                                        MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
                                    } else {
                                        MaterialTheme.colorScheme.secondaryContainer
                                    },
                                ) {
                                    Text(
                                        text = option.fsType.uppercase(Locale.ROOT),
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = if (isSelected) {
                                            MaterialTheme.colorScheme.onPrimaryContainer
                                        } else {
                                            MaterialTheme.colorScheme.onSecondaryContainer
                                        },
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                    )
                                }
                            }
                            if (option.sizeLabel.isNotBlank()) {
                                Text(
                                    text = option.sizeLabel,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (isSelected) {
                                        MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.85f)
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    maxLines = 1,
                                )
                            }
                        }

                        Text(
                            text = option.subtitle,
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color = if (isSelected) {
                                MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f)
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun FsRepairModeCard(
    title: String,
    description: String,
    @DrawableRes iconRes: Int,
    selected: Boolean,
    enabled: Boolean,
    shape: RoundedCornerShape,
    selectedContainer: Color,
    selectedContent: Color,
    unselectedContainer: Color,
    accentColor: Color,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = shape,
        color = if (selected) selectedContainer else unselectedContainer,
        border = if (selected) BorderStroke(1.5.dp, accentColor) else null,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(
                        if (selected) {
                            accentColor.copy(alpha = 0.16f)
                        } else {
                            accentColor.copy(alpha = 0.10f)
                        },
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painter = painterResource(iconRes),
                    contentDescription = null,
                    tint = if (selected) selectedContent else accentColor,
                    modifier = Modifier.size(18.dp),
                )
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = if (selected) selectedContent else MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (selected) {
                        selectedContent.copy(alpha = 0.85f)
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
            if (selected) {
                Box(
                    modifier = Modifier
                        .size(24.dp)
                        .clip(CircleShape)
                        .background(accentColor),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_check),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.surface,
                        modifier = Modifier.size(14.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun FsRepairResultCard(
    result: FsRepairResult,
    isRunning: Boolean,
    onSwitchToAutoRepair: () -> Unit,
    onCopyLog: () -> Unit,
    onClearResult: () -> Unit,
) {
    val verdict = evaluateFsRepairVerdict(result)
    var expandedLog by remember(result) { mutableStateOf(false) }

    val borderColor = when (verdict) {
        FsRepairVerdict.HEALTHY, FsRepairVerdict.REPAIRED -> MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)
        FsRepairVerdict.ERRORS_FOUND -> MaterialTheme.colorScheme.tertiary.copy(alpha = 0.45f)
        FsRepairVerdict.TOOL_MISSING, FsRepairVerdict.FAILED -> MaterialTheme.colorScheme.error.copy(alpha = 0.45f)
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(1.dp, borderColor),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            FsRepairVerdictPill(result = result)

            // Target path + detected FS badge
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Surface(
                    shape = ExpressiveShapes.PillShape,
                    color = MaterialTheme.colorScheme.secondaryContainer,
                ) {
                    Text(
                        text = result.fsType.ifBlank { "auto" }.uppercase(Locale.ROOT),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
                Text(
                    text = result.target,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }

            if (verdict == FsRepairVerdict.ERRORS_FOUND) {
                FilledTonalButton(
                    onClick = onSwitchToAutoRepair,
                    enabled = !isRunning,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_build),
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.tools_fs_mode_auto))
                }
            }

            // Scrollable monospace log output
            val logBody = result.output.ifBlank { "exit=${result.exitCode}" }
            Surface(
                onClick = { expandedLog = !expandedLog },
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLowest,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 80.dp, max = if (expandedLog) 360.dp else 220.dp),
            ) {
                SelectionContainer {
                    Text(
                        text = logBody,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                            .padding(12.dp),
                    )
                }
            }

            // Copy log & Clear actions
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FilledTonalButton(
                    onClick = onCopyLog,
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_copy),
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.tools_fs_copy_log),
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
                TextButton(
                    onClick = onClearResult,
                    enabled = !isRunning,
                ) {
                    Text(stringResource(R.string.action_clear))
                }
            }
        }
    }
}

internal data class PickedImageResolution(
    val path: String,
    val isSafTempCopy: Boolean,
)

internal fun resolvePickedImagePath(context: Context, uri: Uri): PickedImageResolution? {
    if (uri.scheme.equals("file", ignoreCase = true)) {
        val p = uri.path ?: return null
        return PickedImageResolution(path = p, isSafTempCopy = false)
    }

    if (DocumentsContract.isDocumentUri(context, uri)) {
        val docId = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull().orEmpty()
        when (uri.authority) {
            "com.android.externalstorage.documents" -> {
                val splitIdx = docId.indexOf(':')
                if (splitIdx > 0) {
                    val volumeType = docId.substring(0, splitIdx)
                    val relPath = docId.substring(splitIdx + 1).trimStart('/')
                    val resolved = if (volumeType.equals("primary", ignoreCase = true)) {
                        val root = Environment.getExternalStorageDirectory().absolutePath
                        if (relPath.isEmpty()) root else "$root/$relPath"
                    } else {
                        if (relPath.isEmpty()) "/storage/$volumeType" else "/storage/$volumeType/$relPath"
                    }
                    return PickedImageResolution(path = resolved, isSafTempCopy = false)
                }
            }
            "com.android.providers.downloads.documents" -> {
                if (docId.startsWith("raw:")) {
                    return PickedImageResolution(path = docId.removePrefix("raw:"), isSafTempCopy = false)
                }
            }
        }
    }

    // Fallback: copy non-direct content:// stream to cacheDir/fsck_temp/
    return runCatching {
        val tempDir = File(context.cacheDir, "fsck_temp").apply { mkdirs() }
        val displayName = queryUriDisplayName(context, uri)
            ?.substringAfterLast('/')
            ?.replace(Regex("[^A-Za-z0-9._-]"), "_")
            ?.ifBlank { null }
            ?: "picked_image.img"
        val destFile = File(tempDir, displayName)
        context.contentResolver.openInputStream(uri)?.use { input ->
            destFile.outputStream().use { output ->
                input.copyTo(output)
            }
        } ?: return null
        PickedImageResolution(path = destFile.absolutePath, isSafTempCopy = true)
    }.getOrNull()
}

private fun queryUriDisplayName(context: Context, uri: Uri): String? {
    return runCatching {
        context.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME),
            null,
            null,
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) cursor.getString(idx) else null
            } else {
                null
            }
        }
    }.getOrNull()
}

