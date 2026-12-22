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
import org.avium.files.ui.theme.ExpressiveShapes

private data class BreadcrumbCrumb(
    val label: String,
    val fullPath: String,
    val isRoot: Boolean = false,
)

private fun buildBreadcrumbs(
    volumeLabel: String,
    volumeRoot: String,
    currentPath: String,
): List<BreadcrumbCrumb> {
    val cleanRoot = volumeRoot.trimEnd('/').ifEmpty { "/" }
    val cleanCurrent = currentPath.trimEnd('/').ifEmpty { "/" }

    val crumbs = mutableListOf<BreadcrumbCrumb>()
    if (cleanCurrent == cleanRoot || cleanCurrent.startsWith("$cleanRoot/")) {
        crumbs.add(BreadcrumbCrumb(label = volumeLabel, fullPath = cleanRoot, isRoot = true))
        val relative = cleanCurrent.removePrefix(cleanRoot).trimStart('/')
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
        cleanCurrent.trimStart('/').split('/').filter { it.isNotEmpty() }.forEach { part ->
            acc = "$acc/$part"
            crumbs.add(BreadcrumbCrumb(label = part, fullPath = acc, isRoot = false))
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
    modifier: Modifier = Modifier,
) {
    val crumbs = remember(volumeLabel, volumeRoot, currentPath) {
        buildBreadcrumbs(volumeLabel, volumeRoot, currentPath)
    }
    val listState = rememberLazyListState()

    LaunchedEffect(crumbs.size, currentPath) {
        if (crumbs.isNotEmpty()) {
            listState.animateScrollToItem(crumbs.size)
        }
    }

    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        LazyRow(
            state = listState,
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            item(key = "__volume_picker__") {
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
                            contentDescription = stringResource(R.string.storage_volumes),
                            tint = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }

            itemsIndexed(
                items = crumbs,
                key = { index, crumb -> "${index}_${crumb.fullPath}" },
            ) { index, crumb ->
                val isCurrent = index == crumbs.lastIndex
                val bgColor by animateColorAsState(
                    targetValue = if (isCurrent) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHigh
                    },
                    label = "crumbBg",
                )
                val fgColor by animateColorAsState(
                    targetValue = if (isCurrent) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    label = "crumbFg",
                )

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (index > 0) {
                        Icon(
                            painter = painterResource(R.drawable.ic_chevron_right),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.outline,
                            modifier = Modifier.size(16.dp),
                        )
                    }

                    Surface(
                        onClick = {
                            if (!isCurrent) {
                                onNavigate(crumb.fullPath)
                            } else if (crumb.isRoot) {
                                onVolumePicker()
                            } else {
                                onJumpToPath?.invoke()
                            }
                        },
                        shape = ExpressiveShapes.PillShape,
                        color = bgColor,
                    ) {
                        Text(
                            text = crumb.label,
                            style = MaterialTheme.typography.labelLarge.copy(
                                fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Medium,
                            ),
                            color = fgColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                        )
                    }
                }
            }
        }

        if (onJumpToPath != null) {
            Surface(
                onClick = onJumpToPath,
                shape = ExpressiveShapes.PillShape,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_rename),
                        contentDescription = stringResource(R.string.dialog_go_to_path_title),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
    }
}
