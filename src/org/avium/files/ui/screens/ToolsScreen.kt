// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0

package org.avium.files.ui.screens

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import org.avium.files.R
import org.avium.files.data.ActiveImageMount
import org.avium.files.data.DevicePartitionInfo
import org.avium.files.data.DsuPartitionUi
import org.avium.files.data.DsuSlotUi
import org.avium.files.data.ExternalDiskInfo
import org.avium.files.data.ExternalVolumeEntry
import org.avium.files.data.FsRepairMode
import org.avium.files.data.FsRepairResult
import org.avium.files.data.PrivilegedCapabilities
import org.avium.files.data.RootMethod
import org.avium.files.ui.DsuFbePromptState
import org.avium.files.ui.FilesUiState
import org.avium.files.ui.FilesViewModel
import org.avium.files.ui.components.FsRepairBottomSheet
import org.avium.files.ui.components.FsRepairVerdictPill
import org.avium.files.ui.theme.ExpressiveShapes
import org.avium.files.ui.theme.formatBytes
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ToolsScreen(
    state: FilesUiState,
    onRefreshTools: () -> Unit,
    onRedetectCapabilities: () -> Unit,
    onStartBlockdAsRoot: () -> Unit,
    onOpenRootDirectory: () -> Unit,
    onBrowsePath: (String) -> Unit,
    onMountImagePath: (path: String, readOnly: Boolean) -> Unit,
    onUnmountImage: (ActiveImageMount) -> Unit,
    onInspectLiveSuper: () -> Unit,
    onMountExternalVolume: (String) -> Unit,
    onUnmountExternalVolume: (String) -> Unit,
    onFormatExternalVolume: (String) -> Unit,
    onPartitionPublic: (String) -> Unit,
    onPartitionPrivate: (String) -> Unit,
    onPartitionMixed: (String, Int) -> Unit,
    onReadPartitionTable: suspend (String) -> Result<String>,
    onCreateExternalPartition: suspend (String, Long, String) -> Result<String>,
    onDeleteExternalPartition: suspend (String, Int) -> Result<String>,
    onZapAndInitGpt: suspend (String) -> Result<String>,
    onRunFsRepair: (targetPath: String, fsType: String, mode: FsRepairMode) -> Unit,
    onClearFsRepairResult: () -> Unit,
    onConvertSimgToRaw: ((srcPath: String, onConverted: (String) -> Unit) -> Unit)? = null,
    onMapDsuPartition: (slot: String, name: String, enableVerity: Boolean, readOnly: Boolean) -> Unit,
    onUnmapDsuPartition: (slot: String, name: String) -> Unit,
    onMountDsuPartition: (slot: String, name: String, fsType: String, readOnly: Boolean) -> Unit,
    onUnmountDsuPartition: (slot: String, name: String, mountPath: String) -> Unit,
    onMountDsuUserdataExternal: (slot: String, userId: Int, secret: String, readOnly: Boolean, fromDialog: Boolean) -> Unit,
    onUnmountDsuUserdataExternal: (slot: String) -> Unit,
    onDismissDsuFbePrompt: () -> Unit,
    onRefreshPartitions: () -> Unit,
    onDumpPartition: (DevicePartitionInfo) -> Unit,
    onRestartRootDaemon: (() -> Unit)? = null,
    onStopRootDaemon: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val caps = state.capabilities
    val fallbackVm: FilesViewModel? =
        if ((onRestartRootDaemon == null || onStopRootDaemon == null) && LocalViewModelStoreOwner.current != null) {
            viewModel<FilesViewModel>()
        } else {
            null
        }
    val effectiveRestartRootDaemon: () -> Unit = onRestartRootDaemon ?: { fallbackVm?.restartRootDaemon() }
    val effectiveStopRootDaemon: () -> Unit = onStopRootDaemon ?: { fallbackVm?.stopRootDaemon() }

    var showMountPathDialog by remember { mutableStateOf(false) }
    var showFsRepairDialog by remember { mutableStateOf(false) }
    var fsRepairPrefillTarget by remember { mutableStateOf("") }
    var sgdiskDisk by remember { mutableStateOf<ExternalDiskInfo?>(null) }
    var confirmAction by remember { mutableStateOf<Pair<String, () -> Unit>?>(null) }
    var partitionSearch by remember { mutableStateOf("") }
    var partitionFilter by remember { mutableIntStateOf(0) } // 0=All, 1=by-name, 2=mapper

    val filteredPartitions = remember(state.devicePartitions, partitionSearch, partitionFilter) {
        val q = partitionSearch.trim().lowercase(Locale.ROOT)
        state.devicePartitions.filter { p ->
            val kindOk = when (partitionFilter) {
                1 -> !p.isMapper
                2 -> p.isMapper
                else -> true
            }
            val queryOk = q.isEmpty() ||
                p.name.lowercase(Locale.ROOT).contains(q) ||
                p.devPath.lowercase(Locale.ROOT).contains(q)
            kindOk && queryOk
        }
    }

    PullToRefreshBox(
        isRefreshing = state.isToolsRefreshing,
        onRefresh = onRefreshTools,
        modifier = modifier.fillMaxSize(),
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 104.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // 1. Privileged Environment Status Header
            item(key = "status_header", contentType = "status_header") {
                PrivilegedStatusCard(
                    caps = caps,
                    onRedetect = onRedetectCapabilities,
                    onStartBlockd = onStartBlockdAsRoot,
                    onOpenRoot = onOpenRootDirectory,
                    onRestartRootDaemon = effectiveRestartRootDaemon,
                    onStopRootDaemon = effectiveStopRootDaemon,
                )
            }

            // 2. External Storage Disks, Partitions & Multi-FS Check/Repair
            item(key = "external_disks_section", contentType = "section_header") {
                ToolsSectionHeader(
                    title = stringResource(R.string.tools_external_disks_title),
                    subtitle = stringResource(R.string.tools_external_disks_subtitle),
                    iconRes = R.drawable.ic_usb,
                )
            }

            if (state.externalDisks.isEmpty()) {
                item(key = "external_disks_empty", contentType = "empty_card") {
                    ToolsEmptyCard(text = stringResource(R.string.tools_no_external_disks))
                }
            } else {
                items(
                    items = state.externalDisks,
                    key = { "disk_${it.id}" },
                    contentType = { "external_disk_card" },
                ) { disk ->
                    ExternalDiskCard(
                        disk = disk,
                        hasRoot = caps.hasRoot,
                        onMountVol = onMountExternalVolume,
                        onUnmountVol = onUnmountExternalVolume,
                        onBrowseVol = onBrowsePath,
                        onFormatVol = { vol ->
                            confirmAction = Pair(
                                "Format ${vol.label} (${vol.id})? All data on this volume will be erased.",
                            ) { onFormatExternalVolume(vol.id) }
                        },
                        onPartitionPublic = {
                            confirmAction = Pair(
                                "Re-partition ${disk.description} as portable public storage? All data on the disk will be erased.",
                            ) { onPartitionPublic(disk.id) }
                        },
                        onPartitionPrivate = {
                            confirmAction = Pair(
                                "Re-partition ${disk.description} as internal adoptable storage? All data will be erased.",
                            ) { onPartitionPrivate(disk.id) }
                        },
                        onPartitionMixed = {
                            confirmAction = Pair(
                                "Split ${disk.description} into 50% portable / 50% internal storage? All data will be erased.",
                            ) { onPartitionMixed(disk.id, 50) }
                        },
                        onOpenSgdisk = { sgdiskDisk = disk },
                        onOpenFsRepair = { target ->
                            fsRepairPrefillTarget = target
                            showFsRepairDialog = true
                        },
                    )
                }
            }

            // Multi-Filesystem Check & Repair Card
            if (caps.canRepairFilesystems) {
                item(key = "fs_repair_card", contentType = "fs_repair_card") {
                    FsRepairSummaryCard(
                        lastResult = state.lastFsRepairResult,
                        isBusy = state.isFsRepairRunning,
                        onOpenDialog = {
                            fsRepairPrefillTarget = state.externalDisks
                                .firstOrNull()?.blockDevPath?.trim()?.takeIf { it.isNotEmpty() }?.let { dev ->
                                    if (dev.last().isDigit()) "${dev}p1" else "${dev}1"
                                }
                                ?: state.lastFsRepairResult?.target.orEmpty()
                            showFsRepairDialog = true
                        },
                        onClearResult = onClearFsRepairResult,
                    )
                }
            }

            // 3. Mounted Images & super.img Quick Tools
            item(key = "images_section", contentType = "section_header") {
                ToolsSectionHeader(
                    title = stringResource(R.string.tools_images_title),
                    subtitle = stringResource(R.string.tools_images_subtitle),
                    iconRes = R.drawable.ic_disc,
                )
            }

            item(key = "images_actions", contentType = "images_actions") {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(22.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (caps.canMountImages) {
                                FilledTonalButton(
                                    onClick = { showMountPathDialog = true },
                                    shape = RoundedCornerShape(14.dp),
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_disc),
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(stringResource(R.string.tools_mount_image_btn))
                                }
                            }
                            if (caps.hasRoot) {
                                OutlinedButton(
                                    onClick = onInspectLiveSuper,
                                    shape = RoundedCornerShape(14.dp),
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_layers),
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(stringResource(R.string.tools_inspect_live_super))
                                }
                            }
                        }

                        if (state.activeImageMounts.isEmpty()) {
                            Text(
                                text = stringResource(R.string.tools_no_mounted_images),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            state.activeImageMounts.forEach { mnt ->
                                ActiveMountRow(
                                    mount = mnt,
                                    onBrowse = { onBrowsePath(mnt.mountPoint) },
                                    onUnmount = { onUnmountImage(mnt) },
                                )
                            }
                        }
                    }
                }
            }

            // 4. DSU Partition Manager
            if (caps.canManageDsu) {
                item(key = "dsu_section", contentType = "section_header") {
                    ToolsSectionHeader(
                        title = stringResource(R.string.tools_dsu_title),
                        subtitle = stringResource(R.string.tools_dsu_subtitle),
                        iconRes = R.drawable.ic_layers,
                    )
                }

                if (state.dsuSlots.isEmpty()) {
                    item(key = "dsu_empty", contentType = "empty_card") {
                        ToolsEmptyCard(text = stringResource(R.string.tools_no_dsu_slots))
                    }
                } else {
                    items(
                        items = state.dsuSlots,
                        key = { "dsu_${it.slot}" },
                        contentType = { "dsu_slot_card" },
                    ) { slot ->
                        DsuSlotCard(
                            slot = slot,
                            dsuFbePrompt = state.dsuFbePrompt,
                            dsuActionSeq = state.dsuActionSeq,
                            onMap = { p -> onMapDsuPartition(slot.slot, p.name, false, true) },
                            onUnmap = { p -> onUnmapDsuPartition(slot.slot, p.name) },
                            onMount = { p -> onMountDsuPartition(slot.slot, p.name, p.fsType, true) },
                            onUnmount = { p -> onUnmountDsuPartition(slot.slot, p.name, p.mountPath) },
                            onBrowse = onBrowsePath,
                            onMountUserdata = {
                                onMountDsuUserdataExternal(slot.slot, 0, "", true, false)
                            },
                            onUnmountUserdata = { onUnmountDsuUserdataExternal(slot.slot) },
                        )
                    }
                }
            }

            // 5. Partition Dumper
            if (caps.canDumpPartitions) {
                item(key = "dumper_section", contentType = "section_header_action") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        ToolsSectionHeader(
                            title = stringResource(R.string.tools_dumper_title),
                            subtitle = stringResource(R.string.tools_dumper_subtitle),
                            iconRes = R.drawable.ic_memory,
                            modifier = Modifier.weight(1f),
                        )
                        IconButton(onClick = onRefreshPartitions) {
                            Icon(
                                painter = painterResource(R.drawable.ic_refresh),
                                contentDescription = stringResource(R.string.action_refresh),
                            )
                        }
                    }
                }

                item(key = "dumper_controls", contentType = "dumper_controls") {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = partitionSearch,
                            onValueChange = { partitionSearch = it },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            shape = RoundedCornerShape(18.dp),
                            placeholder = { Text(stringResource(R.string.tools_dumper_search_hint)) },
                            leadingIcon = {
                                Icon(
                                    painter = painterResource(R.drawable.ic_search),
                                    contentDescription = null,
                                    modifier = Modifier.size(20.dp),
                                )
                            },
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(
                                selected = partitionFilter == 0,
                                onClick = { partitionFilter = 0 },
                                label = { Text(stringResource(R.string.tools_filter_all, state.devicePartitions.size)) },
                            )
                            FilterChip(
                                selected = partitionFilter == 1,
                                onClick = { partitionFilter = 1 },
                                label = { Text("by-name") },
                            )
                            FilterChip(
                                selected = partitionFilter == 2,
                                onClick = { partitionFilter = 2 },
                                label = { Text("mapper") },
                            )
                        }
                    }
                }

                if (filteredPartitions.isEmpty()) {
                    item(key = "dumper_empty", contentType = "empty_card") {
                        ToolsEmptyCard(text = stringResource(R.string.tools_dumper_empty))
                    }
                } else {
                    items(
                        items = filteredPartitions,
                        key = { "part_${it.devPath}" },
                        contentType = { "partition_row" },
                    ) { part ->
                        DevicePartitionRow(
                            part = part,
                            canDump = caps.hasRoot,
                            onDump = { onDumpPartition(part) },
                        )
                    }
                }
            }
        }
    }

    // ---- Dialogs ----

    if (showMountPathDialog) {
        MountImagePathDialog(
            onMount = { path, ro ->
                showMountPathDialog = false
                onMountImagePath(path, ro)
            },
            onDismiss = { showMountPathDialog = false },
        )
    }

    if (showFsRepairDialog) {
        FsRepairBottomSheet(
            initialTarget = fsRepairPrefillTarget,
            externalDisks = state.externalDisks,
            activeMounts = state.activeImageMounts,
            devicePartitions = state.devicePartitions,
            isRunning = state.isFsRepairRunning,
            lastResult = state.lastFsRepairResult,
            onRun = { target, fs, mode -> onRunFsRepair(target, fs, mode) },
            onClearResult = onClearFsRepairResult,
            onConvertSimgToRaw = onConvertSimgToRaw,
            onDismiss = { showFsRepairDialog = false },
        )
    }

    sgdiskDisk?.let { disk ->
        val dev = disk.blockDevPath
        if (dev != null) {
            SgdiskPartitionTableDialog(
                disk = disk,
                blockDev = dev,
                onReadTable = { onReadPartitionTable(dev) },
                onCreatePartition = { sizeMb, typeCode -> onCreateExternalPartition(dev, sizeMb, typeCode) },
                onDeletePartition = { partNum -> onDeleteExternalPartition(dev, partNum) },
                onZapAndInitGpt = { onZapAndInitGpt(dev) },
                onDismiss = { sgdiskDisk = null },
            )
        }
    }

    state.dsuFbePrompt?.let { prompt ->
        DsuFbePasswordDialog(
            prompt = prompt,
            onSubmit = { secret ->
                onMountDsuUserdataExternal(prompt.slot, prompt.userId, secret, prompt.readOnly, true)
            },
            onDismiss = onDismissDsuFbePrompt,
        )
    }

    confirmAction?.let { (message, action) ->
        AlertDialog(
            onDismissRequest = { confirmAction = null },
            title = { Text(stringResource(R.string.tools_confirm_destructive_title)) },
            text = { Text(message) },
            confirmButton = {
                Button(
                    onClick = {
                        confirmAction = null
                        action()
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                ) {
                    Text(stringResource(R.string.action_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmAction = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PrivilegedStatusCard(
    caps: PrivilegedCapabilities,
    onRedetect: () -> Unit,
    onStartBlockd: () -> Unit,
    onOpenRoot: () -> Unit,
    onRestartRootDaemon: () -> Unit,
    onStopRootDaemon: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = ExpressiveShapes.HeroCardShape,
        color = if (caps.hasAdvancedAccess) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh
        },
        contentColor = if (caps.hasAdvancedAccess) {
            MaterialTheme.colorScheme.onPrimaryContainer
        } else {
            MaterialTheme.colorScheme.onSurface
        },
        tonalElevation = 2.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = if (caps.hasAdvancedAccess) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.secondaryContainer
                    },
                    contentColor = if (caps.hasAdvancedAccess) {
                        MaterialTheme.colorScheme.onPrimary
                    } else {
                        MaterialTheme.colorScheme.onSecondaryContainer
                    },
                    modifier = Modifier.size(44.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            painter = painterResource(R.drawable.ic_shield),
                            contentDescription = null,
                            modifier = Modifier.size(24.dp),
                        )
                    }
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.tools_env_status_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = if (caps.hasAdvancedAccess) {
                            stringResource(R.string.tools_env_advanced_ready)
                        } else {
                            stringResource(R.string.tools_env_standard_only)
                        },
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                IconButton(onClick = onRedetect) {
                    Icon(
                        painter = painterResource(R.drawable.ic_refresh),
                        contentDescription = stringResource(R.string.tools_action_redetect),
                    )
                }
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                StatusPillBadge(
                    label = if (caps.mountManagerAvailable && caps.blockdAvailable) {
                        "MountManager + BlockD"
                    } else if (caps.mountManagerAvailable) {
                        "MountManager"
                    } else {
                        "MountManager: OFF"
                    },
                    active = caps.mountManagerAvailable && caps.blockdAvailable,
                )
                val rootLabel = when (caps.rootMethod) {
                    RootMethod.KERNELSU -> "KernelSU"
                    RootMethod.MAGISK -> "Magisk"
                    RootMethod.APATCH -> "APatch"
                    RootMethod.SU -> "su (Root)"
                    RootMethod.NONE -> "Root: OFF"
                }
                StatusPillBadge(label = rootLabel, active = caps.hasRoot)
                if (caps.rootDaemonActive && caps.rootDaemonPid > 0) {
                    StatusPillBadge(
                        label = stringResource(R.string.tools_root_daemon_active, caps.rootDaemonPid),
                        active = true,
                    )
                } else if (caps.hasRoot) {
                    StatusPillBadge(
                        label = stringResource(R.string.tools_root_daemon_inactive),
                        active = false,
                    )
                }
                StatusPillBadge(label = "StorageManager", active = true)
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (caps.canBrowseRoot) {
                    Button(
                        onClick = onOpenRoot,
                        shape = CircleShape,
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_terminal),
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(stringResource(R.string.tools_browse_root_btn))
                    }
                }
                if (caps.blockdBinaryInstalled && caps.hasRoot && !caps.blockdAvailable) {
                    OutlinedButton(
                        onClick = onStartBlockd,
                        shape = CircleShape,
                    ) {
                        Text(stringResource(R.string.tools_start_blockd_root))
                    }
                }
                if (caps.hasRoot) {
                    FilledTonalButton(
                        onClick = onRestartRootDaemon,
                        shape = CircleShape,
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_refresh),
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(stringResource(R.string.tools_root_daemon_restart))
                    }
                    if (caps.rootDaemonActive) {
                        FilledTonalButton(
                            onClick = onStopRootDaemon,
                            shape = CircleShape,
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_close),
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(stringResource(R.string.tools_root_daemon_stop))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusPillBadge(label: String, active: Boolean) {
    Surface(
        shape = CircleShape,
        color = if (active) {
            MaterialTheme.colorScheme.secondaryContainer
        } else {
            MaterialTheme.colorScheme.surface.copy(alpha = 0.6f)
        },
        contentColor = if (active) {
            MaterialTheme.colorScheme.onSecondaryContainer
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        },
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
        )
    }
}

@Composable
private fun ToolsSectionHeader(
    title: String,
    subtitle: String,
    iconRes: Int,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(20.dp),
        )
        Column {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ToolsEmptyCard(text: String) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(16.dp),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ExternalDiskCard(
    disk: ExternalDiskInfo,
    hasRoot: Boolean,
    onMountVol: (String) -> Unit,
    onUnmountVol: (String) -> Unit,
    onBrowseVol: (String) -> Unit,
    onFormatVol: (ExternalVolumeEntry) -> Unit,
    onPartitionPublic: () -> Unit,
    onPartitionPrivate: () -> Unit,
    onPartitionMixed: () -> Unit,
    onOpenSgdisk: () -> Unit,
    onOpenFsRepair: (String) -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        tonalElevation = 1.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    painter = painterResource(if (disk.isSd) R.drawable.ic_sd_storage else R.drawable.ic_usb),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(24.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = disk.description,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = buildString {
                            if (disk.sizeBytes > 0L) append(formatBytes(disk.sizeBytes))
                            if (!disk.blockDevPath.isNullOrBlank()) {
                                if (isNotEmpty()) append(" · ")
                                append(disk.blockDevPath)
                            }
                        }.ifBlank { disk.id },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // Disk-level non-root & root actions
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                OutlinedButton(
                    onClick = onPartitionPublic,
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text(stringResource(R.string.tools_partition_public), style = MaterialTheme.typography.labelMedium)
                }
                if (disk.isAdoptable) {
                    OutlinedButton(
                        onClick = onPartitionPrivate,
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text(stringResource(R.string.tools_partition_private), style = MaterialTheme.typography.labelMedium)
                    }
                    OutlinedButton(
                        onClick = onPartitionMixed,
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text(stringResource(R.string.tools_partition_mixed), style = MaterialTheme.typography.labelMedium)
                    }
                }
                if (hasRoot && !disk.blockDevPath.isNullOrBlank()) {
                    FilledTonalButton(
                        onClick = onOpenSgdisk,
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text(stringResource(R.string.tools_sgdisk_manage), style = MaterialTheme.typography.labelMedium)
                    }
                }
            }

            // Child volumes
            if (disk.volumes.isNotEmpty()) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                disk.volumes.forEach { vol ->
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = vol.label,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                )
                                Text(
                                    text = buildString {
                                        append(vol.stateLabel)
                                        if (vol.fsType.isNotBlank()) append(" · ${vol.fsType.uppercase(Locale.ROOT)}")
                                        if (vol.fsUuid.isNotBlank()) append(" · ${vol.fsUuid}")
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            if (vol.isMounted) {
                                if (vol.path.isNotBlank()) {
                                    FilledTonalButton(
                                        onClick = { onBrowseVol(vol.path) },
                                        shape = RoundedCornerShape(12.dp),
                                    ) {
                                        Text(stringResource(R.string.tools_action_browse), style = MaterialTheme.typography.labelMedium)
                                    }
                                }
                                OutlinedButton(
                                    onClick = { onUnmountVol(vol.id) },
                                    shape = RoundedCornerShape(12.dp),
                                ) {
                                    Text(stringResource(R.string.tools_action_unmount), style = MaterialTheme.typography.labelMedium)
                                }
                            } else {
                                FilledTonalButton(
                                    onClick = { onMountVol(vol.id) },
                                    shape = RoundedCornerShape(12.dp),
                                ) {
                                    Text(stringResource(R.string.tools_action_mount), style = MaterialTheme.typography.labelMedium)
                                }
                            }
                            OutlinedButton(
                                onClick = { onFormatVol(vol) },
                                shape = RoundedCornerShape(12.dp),
                            ) {
                                Text(stringResource(R.string.tools_action_format), style = MaterialTheme.typography.labelMedium)
                            }
                            if (hasRoot && !disk.blockDevPath.isNullOrBlank()) {
                                OutlinedButton(
                                    onClick = { val dev = disk.blockDevPath.trim(); onOpenFsRepair(if (dev.last().isDigit()) "${dev}p1" else "${dev}1") },
                                    shape = RoundedCornerShape(12.dp),
                                ) {
                                    Text(stringResource(R.string.tools_action_fs_repair), style = MaterialTheme.typography.labelMedium)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FsRepairSummaryCard(
    lastResult: FsRepairResult?,
    isBusy: Boolean,
    onOpenDialog: () -> Unit,
    onClearResult: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.tools_fs_repair_title),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = stringResource(R.string.tools_fs_repair_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                FilledTonalButton(
                    onClick = onOpenDialog,
                    enabled = !isBusy,
                    shape = RoundedCornerShape(14.dp),
                ) {
                    if (isBusy) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    } else {
                        Text(stringResource(R.string.tools_fs_repair_open))
                    }
                }
            }

            lastResult?.let { res ->
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            FsRepairVerdictPill(
                                result = res,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            TextButton(onClick = onClearResult) {
                                Text(stringResource(R.string.action_clear))
                            }
                        }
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
                                    text = res.fsType.ifBlank { "auto" }.uppercase(Locale.ROOT),
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                )
                            }
                            Text(
                                text = res.target,
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        if (res.output.isNotBlank()) {
                            Text(
                                text = res.output.take(1500),
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                maxLines = 6,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ActiveMountRow(
    mount: ActiveImageMount,
    onBrowse: () -> Unit,
    onUnmount: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = mount.displayName,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "${mount.mountPoint} · ${mount.fsType.uppercase(Locale.ROOT)} · ${mount.backend}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(
                    onClick = onBrowse,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Text(stringResource(R.string.tools_action_browse))
                }
                OutlinedButton(
                    onClick = onUnmount,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_eject),
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(stringResource(R.string.tools_action_unmount))
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DsuSlotCard(
    slot: DsuSlotUi,
    dsuFbePrompt: DsuFbePromptState? = null,
    dsuActionSeq: Long = 0L,
    onMap: (DsuPartitionUi) -> Unit,
    onUnmap: (DsuPartitionUi) -> Unit,
    onMount: (DsuPartitionUi) -> Unit,
    onUnmount: (DsuPartitionUi) -> Unit,
    onBrowse: (String) -> Unit,
    onMountUserdata: () -> Unit,
    onUnmountUserdata: () -> Unit,
) {
    var busyPartition by remember(slot.slot) { mutableStateOf<String?>(null) }
    var busyUserdata by remember(slot.slot) { mutableStateOf(false) }
    val hasUserdataPartition = remember(slot.partitions) {
        slot.partitions.any { part ->
            part.name.equals("userdata_gsi", ignoreCase = true) ||
                part.name.lowercase(Locale.ROOT).startsWith("userdata")
        }
    }

    androidx.compose.runtime.LaunchedEffect(slot, dsuFbePrompt, dsuActionSeq) {
        busyPartition = null
        busyUserdata = false
    }
    androidx.compose.runtime.LaunchedEffect(busyPartition) {
        if (busyPartition != null) {
            kotlinx.coroutines.delay(12_000L)
            busyPartition = null
        }
    }
    androidx.compose.runtime.LaunchedEffect(busyUserdata) {
        if (busyUserdata) {
            kotlinx.coroutines.delay(8_000L)
            busyUserdata = false
        }
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        tonalElevation = 1.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "DSU: ${slot.slot}",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (slot.running) StatusPillBadge("Running", active = true)
                    if (slot.active) StatusPillBadge("Active", active = true)
                    if (slot.isRootFallback) StatusPillBadge("Root", active = true)
                }
            }

            if (!slot.running && (slot.userdataExternalMounted || hasUserdataPartition)) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (slot.userdataExternalMounted) {
                        if (slot.userdataExternalPath.isNotBlank()) {
                            FilledTonalButton(
                                onClick = { onBrowse(slot.userdataExternalPath) },
                                enabled = !busyUserdata,
                                shape = RoundedCornerShape(12.dp),
                            ) {
                                Text(stringResource(R.string.tools_dsu_browse_userdata))
                            }
                        }
                        OutlinedButton(
                            onClick = {
                                busyUserdata = true
                                onUnmountUserdata()
                            },
                            enabled = !busyUserdata,
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            if (busyUserdata) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                )
                                Spacer(Modifier.width(6.dp))
                            }
                            Text(stringResource(R.string.tools_dsu_unmount_userdata))
                        }
                    } else {
                        Button(
                            onClick = {
                                busyUserdata = true
                                onMountUserdata()
                            },
                            enabled = !busyUserdata,
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            if (busyUserdata) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                    color = MaterialTheme.colorScheme.onPrimary,
                                )
                            } else {
                                Icon(
                                    painter = painterResource(R.drawable.ic_shield),
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.tools_dsu_mount_userdata))
                        }
                    }
                }
            }

            slot.partitions.forEach { part ->
                val isBusy = busyPartition == part.name
                val isUserdataGsi = part.name.equals("userdata_gsi", ignoreCase = true) ||
                    part.name.lowercase(Locale.ROOT).startsWith("userdata")
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(
                            modifier = Modifier.weight(1f),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = part.name,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            when {
                                part.inUseByRunningDsu -> StatusPillBadge("In Use", active = true)
                                part.mountPath.isNotBlank() -> StatusPillBadge("Mounted", active = true)
                                part.mapped -> StatusPillBadge("Mapped", active = true)
                            }
                            if (isBusy) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                )
                            }
                        }
                        Text(
                            text = buildString {
                                if (part.sizeBytes > 0L) append(formatBytes(part.sizeBytes))
                                if (part.fsType.isNotBlank()) {
                                    if (isNotEmpty()) append(" · ")
                                    append(part.fsType.uppercase(Locale.ROOT))
                                }
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (part.mountPath.isNotBlank()) {
                        Text(
                            text = part.mountPath,
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (!part.inUseByRunningDsu) {
                            if (part.mountPath.isBlank()) {
                                if (isUserdataGsi && !slot.running && !slot.userdataExternalMounted) {
                                    Button(
                                        onClick = {
                                            busyUserdata = true
                                            onMountUserdata()
                                        },
                                        enabled = !isBusy && !busyUserdata,
                                        shape = RoundedCornerShape(12.dp),
                                    ) {
                                        if (busyUserdata) {
                                            CircularProgressIndicator(
                                                modifier = Modifier.size(16.dp),
                                                strokeWidth = 2.dp,
                                                color = MaterialTheme.colorScheme.onPrimary,
                                            )
                                        } else {
                                            Icon(
                                                painter = painterResource(R.drawable.ic_shield),
                                                contentDescription = null,
                                                modifier = Modifier.size(16.dp),
                                            )
                                        }
                                        Spacer(Modifier.width(6.dp))
                                        Text(stringResource(R.string.tools_dsu_mount_userdata))
                                    }
                                }
                                FilledTonalButton(
                                    onClick = {
                                        busyPartition = part.name
                                        onMount(part)
                                    },
                                    enabled = !isBusy,
                                    shape = RoundedCornerShape(12.dp),
                                ) {
                                    Text(stringResource(R.string.tools_action_mount))
                                }
                                if (!part.mapped) {
                                    OutlinedButton(
                                        onClick = {
                                            busyPartition = part.name
                                            onMap(part)
                                        },
                                        enabled = !isBusy,
                                        shape = RoundedCornerShape(12.dp),
                                    ) {
                                        Text(stringResource(R.string.tools_dsu_map))
                                    }
                                } else {
                                    OutlinedButton(
                                        onClick = {
                                            busyPartition = part.name
                                            onUnmap(part)
                                        },
                                        enabled = !isBusy,
                                        shape = RoundedCornerShape(12.dp),
                                    ) {
                                        Text(stringResource(R.string.tools_dsu_unmap))
                                    }
                                }
                            } else {
                                FilledTonalButton(
                                    onClick = { onBrowse(part.mountPath) },
                                    enabled = !isBusy,
                                    shape = RoundedCornerShape(12.dp),
                                ) {
                                    Text(stringResource(R.string.tools_action_browse))
                                }
                                OutlinedButton(
                                    onClick = {
                                        busyPartition = part.name
                                        onUnmount(part)
                                    },
                                    enabled = !isBusy,
                                    shape = RoundedCornerShape(12.dp),
                                ) {
                                    Text(stringResource(R.string.tools_action_unmount))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DevicePartitionRow(
    part: DevicePartitionInfo,
    canDump: Boolean,
    onDump: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = part.name,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = buildString {
                        append(if (part.isMapper) "mapper" else "by-name")
                        if (part.sizeBytes > 0L) append(" · ${formatBytes(part.sizeBytes)}")
                        if (part.fsType.isNotBlank()) append(" · ${part.fsType}")
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            FilledTonalButton(
                onClick = onDump,
                enabled = canDump,
                shape = RoundedCornerShape(12.dp),
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_download),
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(stringResource(R.string.tools_dumper_dump_btn))
            }
        }
    }
}

@Composable
private fun MountImagePathDialog(
    onMount: (String, Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    var path by remember { mutableStateOf("/storage/emulated/0/Download/") }
    var readOnly by remember { mutableStateOf(true) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.tools_mount_image_btn)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = path,
                    onValueChange = { path = it },
                    label = { Text(stringResource(R.string.tools_image_path_label)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(stringResource(R.string.tools_mount_read_only))
                    Switch(checked = readOnly, onCheckedChange = { readOnly = it })
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onMount(path.trim(), readOnly) },
                enabled = path.trim().isNotEmpty(),
            ) {
                Text(stringResource(R.string.tools_action_mount))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}

@Composable
private fun SgdiskPartitionTableDialog(
    disk: ExternalDiskInfo,
    blockDev: String,
    onReadTable: suspend () -> Result<String>,
    onCreatePartition: suspend (sizeMb: Long, typeCode: String) -> Result<String>,
    onDeletePartition: suspend (partNum: Int) -> Result<String>,
    onZapAndInitGpt: suspend () -> Result<String>,
    onDismiss: () -> Unit,
) {
    var output by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(true) }
    var refreshTick by remember { mutableIntStateOf(0) }
    var sizeMbInput by remember { mutableStateOf("0") }
    var typeCodeInput by remember { mutableStateOf("0700") }
    var deleteNumInput by remember { mutableStateOf("") }
    var pendingAction by remember { mutableStateOf<String?>(null) }
    var confirmZap by remember { mutableStateOf(false) }

    androidx.compose.runtime.LaunchedEffect(blockDev, refreshTick) {
        busy = true
        output = onReadTable().getOrElse { it.message ?: it.javaClass.simpleName }
        busy = false
    }

    androidx.compose.runtime.LaunchedEffect(pendingAction) {
        val act = pendingAction ?: return@LaunchedEffect
        busy = true
        val res = when (act) {
            "create" -> onCreatePartition(sizeMbInput.trim().toLongOrNull() ?: 0L, typeCodeInput.trim())
            "delete" -> onDeletePartition(deleteNumInput.trim().toIntOrNull() ?: 0)
            "zap" -> onZapAndInitGpt()
            else -> Result.success("")
        }
        output = res.getOrElse { "ERROR: ${it.message}" } + "\n\n" +
            onReadTable().getOrElse { it.message ?: "" }
        busy = false
        pendingAction = null
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("${disk.description} ($blockDev)") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 120.dp, max = 220.dp),
                ) {
                    if (busy) {
                        Box(modifier = Modifier.fillMaxWidth().padding(20.dp), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(modifier = Modifier.size(24.dp))
                        }
                    } else {
                        Text(
                            text = output,
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier
                                .padding(10.dp)
                                .horizontalScroll(rememberScrollState()),
                        )
                    }
                }

                // Create partition controls
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = sizeMbInput,
                        onValueChange = { sizeMbInput = it },
                        label = { Text(stringResource(R.string.tools_sgdisk_size_mb)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = typeCodeInput,
                        onValueChange = { typeCodeInput = it },
                        label = { Text(stringResource(R.string.tools_sgdisk_type_code)) },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                }
                FilledTonalButton(
                    onClick = { pendingAction = "create" },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.tools_sgdisk_create_part))
                }

                // Delete partition controls
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(
                        value = deleteNumInput,
                        onValueChange = { deleteNumInput = it },
                        label = { Text(stringResource(R.string.tools_sgdisk_part_num)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedButton(
                        onClick = { pendingAction = "delete" },
                        enabled = !busy && (deleteNumInput.trim().toIntOrNull() ?: 0) > 0,
                    ) {
                        Text(stringResource(R.string.tools_sgdisk_delete_part))
                    }
                }

                OutlinedButton(
                    onClick = { confirmZap = true },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = MaterialTheme.colorScheme.error,
                    ),
                ) {
                    Text(stringResource(R.string.tools_sgdisk_init_gpt))
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { refreshTick++ }, enabled = !busy) {
                Text(stringResource(R.string.action_refresh))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_close)) }
        },
    )

    if (confirmZap) {
        AlertDialog(
            onDismissRequest = { confirmZap = false },
            title = { Text(stringResource(R.string.tools_confirm_destructive_title)) },
            text = { Text(stringResource(R.string.tools_sgdisk_zap_confirm, blockDev)) },
            confirmButton = {
                Button(
                    onClick = {
                        confirmZap = false
                        pendingAction = "zap"
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                ) {
                    Text(stringResource(R.string.action_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmZap = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
}

@Composable
private fun DsuFbePasswordDialog(
    prompt: DsuFbePromptState,
    onSubmit: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var secret by remember(prompt) { mutableStateOf("") }
    var visible by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.tools_dsu_fbe_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = stringResource(R.string.tools_dsu_fbe_desc, prompt.slot),
                    style = MaterialTheme.typography.bodySmall,
                )
                if (prompt.isRetry && !prompt.errorDetail.isNullOrBlank()) {
                    Text(
                        text = prompt.errorDetail,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                OutlinedTextField(
                    value = secret,
                    onValueChange = { secret = it },
                    label = { Text(stringResource(R.string.tools_dsu_fbe_hint)) },
                    singleLine = true,
                    visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton(onClick = { visible = !visible }) {
                            Icon(
                                painter = painterResource(
                                    if (visible) R.drawable.ic_visibility_off else R.drawable.ic_visibility,
                                ),
                                contentDescription = null,
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            Button(onClick = { onSubmit(secret) }, enabled = secret.isNotEmpty()) {
                Text(stringResource(R.string.tools_action_mount))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}
