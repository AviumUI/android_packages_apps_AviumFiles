/*
 * Copyright (C) 2026 AviumUI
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

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.avium.files.R
import org.avium.files.data.ArchiveBrowseSession
import org.avium.files.ui.theme.ExpressiveShapes

private enum class CrumbKind {
    REAL_PATH,
    ARCHIVE_ROOT,
    ARCHIVE_INNER,
}

private data class BreadcrumbCrumb(
    val label: String,
    val fullPath: String,
    val isRoot: Boolean = false,
    val kind: CrumbKind = CrumbKind.REAL_PATH,
)

private fun buildBreadcrumbs(
    volumeLabel: String,
    volumeRoot: String,
    currentPath: String,
    archiveSession: ArchiveBrowseSession?,
): List<BreadcrumbCrumb> {
    val cleanRoot = volumeRoot.trimEnd('/').ifEmpty { "/" }
    val realBasePath = (archiveSession?.parentDirPath?.takeIf { it.isNotBlank() } ?: currentPath)
        .trimEnd('/')
        .ifEmpty { "/" }

    val crumbs = mutableListOf<BreadcrumbCrumb>()
    if (realBasePath == cleanRoot || realBasePath.startsWith("$cleanRoot/")) {
        crumbs.add(BreadcrumbCrumb(label = volumeLabel, fullPath = cleanRoot, isRoot = true))
        val relative = realBasePath.removePrefix(cleanRoot).trimStart('/')
        if (relative.isNotEmpty()) {
            var acc = cleanRoot
            relative.split('/').filter { it.isNotEmpty() }.forEach { part ->
                acc = if (acc == "/") "/$part" else "$acc/$part"
                crumbs.add(BreadcrumbCrumb(label = part, fullPath = acc, isRoot = false))
            }
        }
    } else {
        crumbs.add(BreadcrumbCrumb(label = "/", fullPath = "/", isRoot = true))
        var acc = ""
        realBasePath.trimStart('/').split('/').filter { it.isNotEmpty() }.forEach { part ->
            acc = "$acc/$part"
            crumbs.add(BreadcrumbCrumb(label = part, fullPath = acc, isRoot = false))
        }
    }

    if (archiveSession != null) {
        crumbs.add(
            BreadcrumbCrumb(
                label = archiveSession.archiveName,
                fullPath = "",
                isRoot = false,
                kind = CrumbKind.ARCHIVE_ROOT,
            ),
        )
        val cleanInner = archiveSession.innerPath.trim('/')
        if (cleanInner.isNotEmpty()) {
            var innerAcc = ""
            cleanInner.split('/').filter { it.isNotEmpty() }.forEach { part ->
                innerAcc = if (innerAcc.isEmpty()) part else "$innerAcc/$part"
                crumbs.add(
                    BreadcrumbCrumb(
                        label = part,
                        fullPath = innerAcc,
                        isRoot = false,
                        kind = CrumbKind.ARCHIVE_INNER,
                    ),
                )
            }
        }
    }

    return crumbs
}

@Composable
fun ExpressiveBreadcrumbBar(
    volumeLabel: String,
    volumeRoot: String,
    currentPath: String,
    onNavigate: (String) -> Unit,
    onVolumePicker: () -> Unit,
    onJumpToPath: (() -> Unit)? = null,
    archiveSession: ArchiveBrowseSession? = null,
    onNavigateArchiveInner: ((String) -> Unit)? = null,
    onExitArchiveTo: ((String) -> Unit)? = null,
    showStorageChip: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val crumbs = remember(
        volumeLabel,
        volumeRoot,
        currentPath,
        archiveSession?.archivePath,
        archiveSession?.parentDirPath,
        archiveSession?.innerPath,
    ) {
        buildBreadcrumbs(volumeLabel, volumeRoot, currentPath, archiveSession)
    }
    val listState = rememberLazyListState()

    LaunchedEffect(
        crumbs.size,
        currentPath,
        archiveSession?.archivePath,
        archiveSession?.innerPath,
        showStorageChip,
    ) {
        val targetIndex = if (showStorageChip) crumbs.size else crumbs.lastIndex
        if (targetIndex >= 0) {
            listState.animateScrollToItem(targetIndex)
        }
    }

    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(if (showStorageChip) 6.dp else 4.dp),
    ) {
        LazyRow(
            state = listState,
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(vertical = if (showStorageChip) 6.dp else 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (showStorageChip) 4.dp else 2.dp),
        ) {
            if (showStorageChip) {
                item(key = "__volume_picker__", contentType = "storage_chip") {
                    Surface(
                        onClick = onVolumePicker,
                        shape = ExpressiveShapes.PillShape,
                        color = MaterialTheme.colorScheme.secondaryContainer,
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_storage),
                                contentDescription = stringResource(R.string.location_picker_title),
                                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                }
            }

            itemsIndexed(
                items = crumbs,
                key = { index, crumb -> "${index}_${crumb.kind}_${crumb.fullPath}_${crumb.label}" },
                contentType = { _, _ -> "crumb" },
            ) { index, crumb ->
                val isCurrent = index == crumbs.lastIndex
                val isArchiveRoot = crumb.kind == CrumbKind.ARCHIVE_ROOT
                val bgColor by animateColorAsState(
                    targetValue = when {
                        isCurrent -> MaterialTheme.colorScheme.primaryContainer
                        isArchiveRoot -> MaterialTheme.colorScheme.tertiaryContainer
                        else -> MaterialTheme.colorScheme.surfaceContainerHigh
                    },
                    label = "crumbBg",
                )
                val fgColor by animateColorAsState(
                    targetValue = when {
                        isCurrent -> MaterialTheme.colorScheme.onPrimaryContainer
                        isArchiveRoot -> MaterialTheme.colorScheme.onTertiaryContainer
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    label = "crumbFg",
                )

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(if (showStorageChip) 4.dp else 2.dp),
                ) {
                    if (index > 0) {
                        Icon(
                            painter = painterResource(R.drawable.ic_chevron_right),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.outline,
                            modifier = Modifier.size(if (showStorageChip) 16.dp else 14.dp),
                        )
                    }

                    Surface(
                        modifier = if (showStorageChip) Modifier else Modifier.defaultMinSize(minHeight = 28.dp),
                        onClick = {
                            when (crumb.kind) {
                                CrumbKind.REAL_PATH -> {
                                    if (archiveSession != null) {
                                        if (onExitArchiveTo != null) {
                                            onExitArchiveTo(crumb.fullPath)
                                        } else {
                                            onNavigate(crumb.fullPath)
                                        }
                                    } else if (!isCurrent) {
                                        onNavigate(crumb.fullPath)
                                    } else if (crumb.isRoot) {
                                        onVolumePicker()
                                    } else {
                                        onJumpToPath?.invoke()
                                    }
                                }

                                CrumbKind.ARCHIVE_ROOT -> {
                                    if (!isCurrent) {
                                        onNavigateArchiveInner?.invoke("")
                                    }
                                }

                                CrumbKind.ARCHIVE_INNER -> {
                                    if (!isCurrent) {
                                        onNavigateArchiveInner?.invoke(crumb.fullPath)
                                    }
                                }
                            }
                        },
                        shape = ExpressiveShapes.PillShape,
                        color = bgColor,
                    ) {
                        Row(
                            modifier = Modifier.padding(
                                horizontal = if (showStorageChip) 12.dp else 8.dp,
                                vertical = if (showStorageChip) 7.dp else 4.dp,
                            ),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            if (isArchiveRoot) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_archive),
                                    contentDescription = null,
                                    tint = fgColor,
                                    modifier = Modifier.size(14.dp),
                                )
                            }
                            Text(
                                text = crumb.label,
                                style = (if (showStorageChip) {
                                    MaterialTheme.typography.labelLarge
                                } else {
                                    MaterialTheme.typography.labelMedium
                                }).copy(
                                    fontWeight = if (isCurrent || isArchiveRoot) FontWeight.Bold else FontWeight.Medium,
                                ),
                                color = fgColor,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }

        if (onJumpToPath != null) {
            Surface(
                onClick = onJumpToPath,
                shape = ExpressiveShapes.PillShape,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = if (showStorageChip) Modifier else Modifier.defaultMinSize(minHeight = 28.dp),
            ) {
                Row(
                    modifier = Modifier.padding(
                        horizontal = if (showStorageChip) 10.dp else 8.dp,
                        vertical = if (showStorageChip) 7.dp else 5.dp,
                    ),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_rename),
                        contentDescription = stringResource(R.string.dialog_go_to_path_title),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(if (showStorageChip) 16.dp else 14.dp),
                    )
                }
            }
        }
    }
}
