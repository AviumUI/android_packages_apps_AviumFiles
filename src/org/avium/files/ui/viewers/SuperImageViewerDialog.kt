// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0

package org.avium.files.ui.viewers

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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import org.avium.files.R
import org.avium.files.data.LpGroupInfo
import org.avium.files.data.LpPartitionInfo
import org.avium.files.data.OperationProgress
import org.avium.files.data.SuperImageFormat
import org.avium.files.data.SuperImageInfo
import org.avium.files.ui.components.TaskProgressDetailSheet
import org.avium.files.ui.components.TaskProgressDockBanner
import org.avium.files.ui.theme.ExpressiveShapes
import org.avium.files.ui.theme.formatBytes
import org.avium.files.ui.theme.safeFormatString
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SuperImageViewerDialog(
    sourcePath: String,
    isLiveSuper: Boolean,
    canMount: Boolean,
    loadSuperInfo: suspend (path: String, isLive: Boolean, slot: Int) -> Result<SuperImageInfo>,
    onExtractPartition: (SuperImageInfo, LpPartitionInfo) -> Unit,
    onMountPartition: (SuperImageInfo, LpPartitionInfo) -> Unit,
    onDismiss: () -> Unit,
    activeProgress: OperationProgress? = null,
    onCancelTask: () -> Unit = {},
) {
    var requestedSlot by remember(sourcePath, isLiveSuper) {
        mutableIntStateOf(if (isLiveSuper) -1 else 0)
    }
    var selectedSlot by remember(sourcePath, isLiveSuper) {
        mutableIntStateOf(if (isLiveSuper) -1 else 0)
    }
    var isLoading by remember { mutableStateOf(true) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var superInfo by remember { mutableStateOf<SuperImageInfo?>(null) }
    var searchQuery by remember { mutableStateOf("") }
    var showProgressDetail by remember { mutableStateOf(false) }

    LaunchedEffect(sourcePath, isLiveSuper, requestedSlot) {
        isLoading = true
        errorMsg = null
        loadSuperInfo(sourcePath, isLiveSuper, requestedSlot)
            .onSuccess { info ->
                superInfo = info
                if (selectedSlot < 0 || selectedSlot != info.selectedSlot) {
                    selectedSlot = info.selectedSlot
                }
                isLoading = false
            }
            .onFailure { err ->
                errorMsg = err.message ?: err.javaClass.simpleName
                isLoading = false
            }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = MaterialTheme.colorScheme.surface,
            topBar = {
                TopAppBar(
                    title = {
                        Column {
                            Text(
                                text = superInfo?.displayName ?: stringResource(R.string.super_viewer_title),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = superInfo?.sourcePath ?: sourcePath,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    },
                    navigationIcon = {
                        IconButton(onClick = onDismiss) {
                            Icon(
                                painter = painterResource(R.drawable.ic_close),
                                contentDescription = stringResource(R.string.action_close),
                            )
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    ),
                )
            },
            bottomBar = {
                if (activeProgress != null) {
                    TaskProgressDockBanner(
                        progress = activeProgress,
                        onExpand = { showProgressDetail = true },
                        onCancel = onCancelTask,
                        modifier = Modifier.navigationBarsPadding(),
                    )
                }
            },
        ) { innerPadding ->
            when {
                isLoading -> {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(innerPadding),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            CircularProgressIndicator()
                            Text(
                                text = stringResource(R.string.super_loading),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                errorMsg != null -> {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(innerPadding)
                            .padding(24.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Surface(
                            shape = ExpressiveShapes.HeroCardShape,
                            color = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        ) {
                            Column(
                                modifier = Modifier.padding(20.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.super_parse_failed),
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                )
                                Text(
                                    text = errorMsg.orEmpty(),
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                )
                            }
                        }
                    }
                }

                superInfo != null -> {
                    val info = superInfo!!
                    val filteredPartitions = remember(info.partitions, searchQuery) {
                        val q = searchQuery.trim().lowercase(Locale.ROOT)
                        if (q.isEmpty()) info.partitions
                        else info.partitions.filter {
                            it.name.lowercase(Locale.ROOT).contains(q) ||
                                it.groupName.lowercase(Locale.ROOT).contains(q) ||
                                it.detectedFs.lowercase(Locale.ROOT).contains(q) ||
                                it.currentMountPoint.lowercase(Locale.ROOT).contains(q)
                        }
                    }

                    LazyColumn(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(innerPadding),
                        contentPadding = PaddingValues(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        // Metadata Summary Hero Card
                        item(key = "super_summary", contentType = "super_summary") {
                            SuperSummaryCard(
                                info = info,
                                selectedSlot = selectedSlot,
                                onSelectSlot = { slot ->
                                    if (slot != selectedSlot) {
                                        selectedSlot = slot
                                        requestedSlot = slot
                                    }
                                },
                            )
                        }

                        // Slot Fallback Tonal Info Banner
                        if (info.fallbackFromSlot >= 0) {
                            item(key = "super_slot_fallback", contentType = "super_notice") {
                                Surface(
                                    shape = RoundedCornerShape(16.dp),
                                    color = MaterialTheme.colorScheme.secondaryContainer,
                                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    ) {
                                        Icon(
                                            painter = painterResource(R.drawable.ic_info),
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp),
                                        )
                                        Text(
                                            text = safeFormatString(
                                                resId = R.string.super_slot_fallback_notice,
                                                fallback = "Slot ${info.fallbackFromSlot} fallback",
                                                info.fallbackFromSlot,
                                            ),
                                            style = MaterialTheme.typography.bodySmall,
                                        )
                                    }
                                }
                            }
                        }

                        // Partition Groups Capacity Card
                        if (info.groups.isNotEmpty()) {
                            item(key = "super_groups", contentType = "super_groups") {
                                SuperGroupsCard(groups = info.groups)
                            }
                        }

                        // Search filter
                        item(key = "super_search", contentType = "super_search") {
                            OutlinedTextField(
                                value = searchQuery,
                                onValueChange = { searchQuery = it },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true,
                                shape = RoundedCornerShape(18.dp),
                                placeholder = {
                                    Text(stringResource(R.string.super_search_partitions))
                                },
                                leadingIcon = {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_search),
                                        contentDescription = null,
                                        modifier = Modifier.size(20.dp),
                                    )
                                },
                            )
                        }

                        // Logical Partitions List
                        items(filteredPartitions, key = { it.name }, contentType = { "super_partition" }) { part ->
                            SuperPartitionCard(
                                partition = part,
                                isSparse = info.format == SuperImageFormat.SPARSE,
                                canMount = canMount,
                                onExtract = { onExtractPartition(info, part) },
                                onMount = { onMountPartition(info, part) },
                            )
                        }

                        item(key = "bottom_spacer", contentType = "bottom_spacer") {
                            Spacer(modifier = Modifier.height(24.dp))
                        }
                    }
                }
            }
        }
    }

    if (showProgressDetail && activeProgress != null) {
        TaskProgressDetailSheet(
            progress = activeProgress,
            onCancel = onCancelTask,
            onDismiss = { showProgressDetail = false },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SuperSummaryCard(
    info: SuperImageInfo,
    selectedSlot: Int,
    onSelectSlot: (Int) -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = ExpressiveShapes.HeroCardShape,
        color = MaterialTheme.colorScheme.primaryContainer,
        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        tonalElevation = 2.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier.size(44.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            painter = painterResource(R.drawable.ic_layers),
                            contentDescription = null,
                            modifier = Modifier.size(24.dp),
                        )
                    }
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.super_viewer_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = stringResource(
                            R.string.super_summary_meta,
                            formatBytes(info.totalSizeBytes),
                            info.partitions.size,
                            info.majorVersion,
                            info.minorVersion,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.85f),
                    )
                }
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                val formatLabel = when (info.format) {
                    SuperImageFormat.RAW -> stringResource(R.string.super_format_raw)
                    SuperImageFormat.SPARSE -> stringResource(R.string.super_format_sparse)
                    SuperImageFormat.LIVE_BLOCK -> stringResource(R.string.super_format_live)
                }
                SuperBadge(label = formatLabel)
                SuperBadge(label = stringResource(R.string.super_slots_count, info.slotCount))
                if (info.isVirtualAb) {
                    SuperBadge(label = "Virtual A/B")
                }
                if (info.format == SuperImageFormat.SPARSE && info.fileSizeBytes > 0L) {
                    SuperBadge(label = "Sparse: ${formatBytes(info.fileSizeBytes)}")
                }
                if (info.hasActiveSnapshot) {
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    ) {
                        Text(
                            text = stringResource(R.string.super_snapshot_warning),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
                        )
                    }
                }
            }

            if (info.slotCount > 1) {
                val activeDisplaySlot = if (selectedSlot >= 0) selectedSlot else info.selectedSlot
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    for (s in 0 until info.slotCount) {
                        val baseLabel = when (s) {
                            0 -> "Slot A"
                            1 -> "Slot B"
                            else -> "Slot $s"
                        }
                        val chipLabel = if (info.activeSlotIndex == s) {
                            "$baseLabel (Active)"
                        } else {
                            baseLabel
                        }
                        FilterChip(
                            selected = activeDisplaySlot == s,
                            onClick = { onSelectSlot(s) },
                            label = { Text(chipLabel) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SuperGroupsCard(groups: List<LpGroupInfo>) {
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
            Text(
                text = stringResource(R.string.super_groups_title),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            groups.forEach { grp ->
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = grp.name,
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = if (grp.maximumSizeBytes > 0L) {
                                "${formatBytes(grp.usedSizeBytes)} / ${formatBytes(grp.maximumSizeBytes)}"
                            } else {
                                formatBytes(grp.usedSizeBytes)
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (grp.maximumSizeBytes > 0L) {
                        LinearProgressIndicator(
                            progress = { grp.usedFraction },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(CircleShape),
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SuperPartitionCard(
    partition: LpPartitionInfo,
    isSparse: Boolean,
    canMount: Boolean,
    onExtract: () -> Unit,
    onMount: () -> Unit,
) {
    val isLiveMounted = partition.currentMountPoint.isNotBlank()
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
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
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = partition.name,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "${partition.groupName} · ${formatBytes(partition.sizeBytes)} · ${
                            stringResource(R.string.super_extents_count, partition.extents.size)
                        }",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Surface(
                    shape = CircleShape,
                    color = when (partition.detectedFs) {
                        "EROFS", "EXT4", "F2FS", "SQUASHFS" -> MaterialTheme.colorScheme.secondaryContainer
                        "EMPTY" -> MaterialTheme.colorScheme.surfaceContainerHighest
                        else -> MaterialTheme.colorScheme.tertiaryContainer
                    },
                    contentColor = when (partition.detectedFs) {
                        "EROFS", "EXT4", "F2FS", "SQUASHFS" -> MaterialTheme.colorScheme.onSecondaryContainer
                        "EMPTY" -> MaterialTheme.colorScheme.onSurfaceVariant
                        else -> MaterialTheme.colorScheme.onTertiaryContainer
                    },
                ) {
                    Text(
                        text = partition.detectedFs,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                    )
                }
            }

            if (isLiveMounted || partition.isReadOnly || partition.isUpdated || partition.isDisabled) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (isLiveMounted) {
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.primaryContainer,
                            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        ) {
                            Text(
                                text = "Mounted: ${partition.currentMountPoint}",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
                            )
                        }
                    }
                    if (partition.isReadOnly) SuperBadge(label = "RO")
                    if (partition.isUpdated) SuperBadge(label = "UPDATED")
                    if (partition.isDisabled) SuperBadge(label = "DISABLED")
                }
            }

            if (!partition.isEmpty) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = onExtract,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(14.dp),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_download),
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.size(6.dp))
                        Text(
                            text = stringResource(R.string.super_action_extract_img),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (canMount || isLiveMounted) {
                        FilledTonalButton(
                            onClick = onMount,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(14.dp),
                        ) {
                            Icon(
                                painter = painterResource(
                                    if (isLiveMounted) R.drawable.ic_folder_open else R.drawable.ic_disc,
                                ),
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(modifier = Modifier.size(6.dp))
                            Text(
                                text = stringResource(
                                    if (isLiveMounted) R.string.tools_action_browse else R.string.super_action_mount_browse,
                                ),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                if (isSparse && canMount) {
                    Text(
                        text = stringResource(R.string.super_sparse_mount_hint),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun SuperBadge(label: String) {
    Surface(
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.72f),
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
        )
    }
}
