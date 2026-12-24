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

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FloatingToolbarDefaults
import androidx.compose.material3.HorizontalFloatingToolbar
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.avium.files.R
import org.avium.files.data.ClipboardOp
import org.avium.files.data.ClipboardState
import org.avium.files.data.FileItem
import org.avium.files.data.ThumbnailLoader
import org.avium.files.ui.theme.ExpressiveShapes
import org.avium.files.ui.theme.fileIconRes
import org.avium.files.ui.theme.fileToneColors
import org.avium.files.ui.theme.formatBytes
import org.avium.files.ui.theme.formatDate
import org.avium.files.ui.theme.isApkItem
import org.avium.files.ui.theme.isImageItem
import org.avium.files.ui.theme.isVideoItem
import org.avium.files.ui.theme.safeFormatString

private val GridThumbShape = RoundedCornerShape(16.dp)
private val ClipboardBannerShape = RoundedCornerShape(24.dp)

private fun supportsThumbnail(item: FileItem): Boolean =
    !item.isDirectory && (isImageItem(item) || isVideoItem(item) || isApkItem(item))

@Composable
private fun rememberItemThumbnail(item: FileItem, targetPx: Int): ImageBitmap? {
    val context = LocalContext.current
    val canThumb = supportsThumbnail(item)
    if (!canThumb) return null
    val cached = remember(item.path, item.lastModifiedMillis, targetPx) {
        ThumbnailLoader.getCached(context, item, targetPx)
    }
    val thumb by produceState<ImageBitmap?>(
        initialValue = cached,
        key1 = item.path,
        key2 = item.lastModifiedMillis,
        key3 = targetPx,
    ) {
        if (value != null && cached != null) return@produceState
        val hit = ThumbnailLoader.getCached(context, item, targetPx)
        if (hit != null) {
            value = hit
            return@produceState
        }
        value = null
        value = runCatching { ThumbnailLoader.loadThumbnail(context, item, targetPx) }.getOrNull()
    }
    return cached ?: thumb
}

@Composable
private fun itemSubtitle(item: FileItem): String {
    val context = LocalContext.current
    return remember(item.isDirectory, item.sizeBytes, item.lastModifiedMillis, item.childCount) {
        val date = formatDate(item.lastModifiedMillis)
        val detail = if (item.isDirectory) {
            if (item.childCount >= 0) {
                try {
                    context.getString(R.string.items_count, item.childCount)
                } catch (_: Exception) {
                    "${item.childCount} items"
                }
            } else {
                ""
            }
        } else {
            formatBytes(item.sizeBytes)
        }
        when {
            date.isNotEmpty() && detail.isNotEmpty() -> "$date · $detail"
            date.isNotEmpty() -> date
            else -> detail
        }
    }
}

@Composable
fun FileListRow(
    item: FileItem,
    selected: Boolean,
    selectionMode: Boolean,
    shape: Shape,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onMoreClick: () -> Unit,
    modifier: Modifier = Modifier,
    pathSubtitle: String? = null,
) {
    val containerColor = if (selectionMode || selected) {
        animateColorAsState(
            targetValue = if (selected) {
                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f)
            } else {
                MaterialTheme.colorScheme.surfaceContainerLow
            },
            label = "rowContainerColor",
        ).value
    } else {
        MaterialTheme.colorScheme.surfaceContainerLow
    }
    val (toneBg, toneFg) = fileToneColors(item)
    val thumbPx = with(LocalDensity.current) { 44.dp.roundToPx() }
    val thumb = rememberItemThumbnail(item, thumbPx)
    val contentAlpha = if (item.isHidden) 0.65f else 1f
    val subtitleText = itemSubtitle(item)

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = shape,
        color = containerColor,
        border = if (selected) {
            BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.65f))
        } else {
            null
        },
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .combinedClickable(
                    onClick = onClick,
                    onLongClick = onLongClick,
                )
                .padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 8.dp)
                .alpha(contentAlpha),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Leading squircle thumbnail / icon + animated selection badge
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(ExpressiveShapes.ThumbShape)
                    .background(toneBg),
                contentAlignment = Alignment.Center,
            ) {
                if (thumb != null) {
                    Image(
                        bitmap = thumb,
                        contentDescription = null,
                        contentScale = if (isApkItem(item)) ContentScale.Fit else ContentScale.Crop,
                        modifier = Modifier
                            .fillMaxSize()
                            .let { if (isApkItem(item)) it.padding(5.dp) else it },
                    )
                    if (isVideoItem(item)) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .padding(3.dp)
                                .size(16.dp)
                                .clip(CircleShape)
                                .background(Color.Black.copy(alpha = 0.62f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_video),
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(10.dp),
                            )
                        }
                    }
                } else {
                    Icon(
                        painter = painterResource(fileIconRes(item)),
                        contentDescription = null,
                        tint = toneFg,
                        modifier = Modifier.size(22.dp),
                    )
                }

                if (selectionMode || selected) {
                    androidx.compose.animation.AnimatedVisibility(
                        visible = selected,
                        enter = fadeIn() + scaleIn(
                            animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy),
                        ),
                        exit = fadeOut() + scaleOut(),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.9f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_check),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onPrimary,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.name,
                    style = MaterialTheme.typography.bodyLarge.copy(
                        fontWeight = if (item.isDirectory) FontWeight.SemiBold else FontWeight.Medium,
                    ),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(1.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = subtitleText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (item.isSymlink) {
                        Surface(
                            shape = ExpressiveShapes.PillShape,
                            color = MaterialTheme.colorScheme.surfaceContainerHighest,
                        ) {
                            Text(
                                text = "LINK",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                            )
                        }
                    }
                }
                if (!pathSubtitle.isNullOrBlank()) {
                    Text(
                        text = pathSubtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.85f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            if (selectionMode) {
                Box(
                    modifier = Modifier
                        .padding(end = 10.dp)
                        .size(24.dp)
                        .clip(CircleShape)
                        .background(
                            if (selected) MaterialTheme.colorScheme.primary else Color.Transparent,
                        )
                        .border(
                            width = 2.dp,
                            color = if (selected) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.outline
                            },
                            shape = CircleShape,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    if (selected) {
                        Icon(
                            painter = painterResource(R.drawable.ic_check),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimary,
                            modifier = Modifier.size(15.dp),
                        )
                    }
                }
            } else {
                IconButton(
                    onClick = onMoreClick,
                    modifier = Modifier.size(40.dp),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_more_vert),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
fun FileGridCard(
    item: FileItem,
    selected: Boolean,
    selectionMode: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onMoreClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val containerColor = if (selectionMode || selected) {
        animateColorAsState(
            targetValue = if (selected) {
                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f)
            } else {
                MaterialTheme.colorScheme.surfaceContainerLow
            },
            label = "gridCardColor",
        ).value
    } else {
        MaterialTheme.colorScheme.surfaceContainerLow
    }
    val (toneBg, toneFg) = fileToneColors(item)
    val thumbPx = with(LocalDensity.current) { 180.dp.roundToPx() }
    val thumb = rememberItemThumbnail(item, thumbPx)
    val contentAlpha = if (item.isHidden) 0.65f else 1f
    val context = LocalContext.current
    val gridSubtitle = remember(item.isDirectory, item.sizeBytes, item.lastModifiedMillis, item.childCount) {
        if (item.isDirectory) {
            if (item.childCount >= 0) {
                try {
                    context.getString(R.string.items_count, item.childCount)
                } catch (_: Exception) {
                    "${item.childCount} items"
                }
            } else {
                formatDate(item.lastModifiedMillis)
            }
        } else {
            formatBytes(item.sizeBytes)
        }
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = ExpressiveShapes.GridCardShape,
        color = containerColor,
        border = if (selected) {
            BorderStroke(2.dp, MaterialTheme.colorScheme.primary)
        } else {
            BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .combinedClickable(
                    onClick = onClick,
                    onLongClick = onLongClick,
                )
                .alpha(contentAlpha),
        ) {
            // Media preview banner or expressive icon tile
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 8.dp, end = 8.dp, top = 8.dp)
                    .aspectRatio(1.22f)
                    .clip(GridThumbShape)
                    .background(toneBg),
                contentAlignment = Alignment.Center,
            ) {
                if (thumb != null) {
                    Image(
                        bitmap = thumb,
                        contentDescription = null,
                        contentScale = if (isApkItem(item)) ContentScale.Fit else ContentScale.Crop,
                        modifier = Modifier
                            .fillMaxSize()
                            .let { if (isApkItem(item)) it.padding(16.dp) else it },
                    )
                    if (isVideoItem(item)) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomStart)
                                .padding(8.dp)
                                .clip(ExpressiveShapes.PillShape)
                                .background(Color.Black.copy(alpha = 0.62f))
                                .padding(horizontal = 7.dp, vertical = 3.dp),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_video),
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(13.dp),
                            )
                        }
                    }
                } else {
                    Icon(
                        painter = painterResource(fileIconRes(item)),
                        contentDescription = null,
                        tint = toneFg,
                        modifier = Modifier.size(40.dp),
                    )
                }

                // Selection checkmark pill or overflow button
                if (selectionMode || selected) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(8.dp)
                            .size(26.dp)
                            .clip(CircleShape)
                            .background(
                                if (selected) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.surface.copy(alpha = 0.85f)
                                },
                            )
                            .border(
                                width = 2.dp,
                                color = if (selected) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.outline
                                },
                                shape = CircleShape,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (selected) {
                            Icon(
                                painter = painterResource(R.drawable.ic_check),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onPrimary,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                } else {
                    Surface(
                        onClick = onMoreClick,
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(6.dp)
                            .size(30.dp),
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.78f),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                painter = painterResource(R.drawable.ic_more_vert),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
            ) {
                Text(
                    text = item.name,
                    style = MaterialTheme.typography.bodyMedium.copy(
                        fontWeight = if (item.isDirectory) FontWeight.SemiBold else FontWeight.Medium,
                    ),
                    color = MaterialTheme.colorScheme.onSurface,
                    minLines = 2,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(3.dp))
                Text(
                    text = gridSubtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun SelectionFloatingToolbar(
    selectedCount: Int,
    canExtract: Boolean,
    onCopy: () -> Unit,
    onMove: () -> Unit,
    onCompress: () -> Unit,
    onShare: () -> Unit,
    onDelete: () -> Unit,
    onSelectAll: () -> Unit,
    onClear: () -> Unit,
    modifier: Modifier = Modifier,
    onExtract: (() -> Unit)? = null,
    allSelected: Boolean = false,
    onInvertSelection: (() -> Unit)? = null,
    onBatchRename: (() -> Unit)? = null,
    canShare: Boolean = true,
) {
    AnimatedVisibility(
        visible = selectedCount > 0,
        modifier = modifier,
        enter = slideInVertically(
            animationSpec = spring(
                dampingRatio = Spring.DampingRatioMediumBouncy,
                stiffness = Spring.StiffnessMediumLow,
            ),
            initialOffsetY = { it },
        ) + fadeIn(),
        exit = slideOutVertically(targetOffsetY = { it }) + fadeOut(),
    ) {
        HorizontalFloatingToolbar(
            expanded = true,
            colors = FloatingToolbarDefaults.vibrantFloatingToolbarColors(),
            leadingContent = {
                IconButton(
                    onClick = onClear,
                    modifier = Modifier.size(38.dp),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_close),
                        contentDescription = stringResource(R.string.action_clear),
                    )
                }
                Surface(
                    shape = ExpressiveShapes.PillShape,
                    color = MaterialTheme.colorScheme.primaryContainer,
                ) {
                    Text(
                        text = "$selectedCount",
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                    )
                }
            },
        ) {
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(
                    onClick = onCopy,
                    modifier = Modifier.size(38.dp),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_copy),
                        contentDescription = stringResource(R.string.action_copy),
                    )
                }
                IconButton(
                    onClick = onMove,
                    modifier = Modifier.size(38.dp),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_cut),
                        contentDescription = stringResource(R.string.action_move),
                    )
                }
                if (canExtract && onExtract != null) {
                    IconButton(
                        onClick = onExtract,
                        modifier = Modifier.size(38.dp),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_unarchive),
                            contentDescription = stringResource(R.string.action_extract),
                        )
                    }
                } else {
                    IconButton(
                        onClick = onCompress,
                        modifier = Modifier.size(38.dp),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_archive),
                            contentDescription = stringResource(R.string.action_compress),
                        )
                    }
                }
                if (selectedCount >= 2 && onBatchRename != null) {
                    IconButton(
                        onClick = onBatchRename,
                        modifier = Modifier.size(38.dp),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_rename),
                            contentDescription = stringResource(R.string.action_batch_rename),
                        )
                    }
                }
                IconButton(
                    onClick = onShare,
                    enabled = canShare,
                    modifier = Modifier
                        .size(38.dp)
                        .alpha(if (canShare) 1f else 0.38f),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_share),
                        contentDescription = stringResource(R.string.action_share),
                    )
                }
                IconButton(
                    onClick = if (allSelected) onClear else onSelectAll,
                    modifier = Modifier
                        .size(38.dp)
                        .clip(CircleShape)
                        .background(
                            if (allSelected) {
                                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                            } else {
                                Color.Transparent
                            },
                        ),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_select_all),
                        contentDescription = stringResource(
                            if (allSelected) {
                                R.string.action_deselect_all
                            } else {
                                R.string.action_select_all
                            },
                        ),
                    )
                }
                if (onInvertSelection != null) {
                    IconButton(
                        onClick = onInvertSelection,
                        modifier = Modifier.size(38.dp),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_layers),
                            contentDescription = stringResource(R.string.action_invert_selection),
                        )
                    }
                }
                IconButton(
                    onClick = onDelete,
                    modifier = Modifier.size(38.dp),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_delete),
                        contentDescription = stringResource(R.string.action_delete),
                    )
                }
            }
        }
    }
}

@Composable
fun ClipboardBanner(
    clipboard: ClipboardState,
    onPaste: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val count = clipboard.paths.size
    val isMove = clipboard.op == ClipboardOp.MOVE
    val label = if (isMove) {
        safeFormatString(
            resId = R.string.clipboard_move_banner,
            fallback = "Move $count item(s)",
            count,
        )
    } else {
        safeFormatString(
            resId = R.string.clipboard_copy_banner,
            fallback = "Copy $count item(s)",
            count,
        )
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp),
        shape = ClipboardBannerShape,
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        tonalElevation = 4.dp,
        shadowElevation = 6.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                painter = painterResource(if (isMove) R.drawable.ic_cut else R.drawable.ic_copy),
                contentDescription = null,
                modifier = Modifier.size(20.dp),
            )
            Spacer(Modifier.width(10.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            Button(
                onClick = onPaste,
                shape = ExpressiveShapes.PillShape,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                ),
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_paste),
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text(text = stringResource(R.string.action_paste))
            }
            IconButton(onClick = onCancel) {
                Icon(
                    painter = painterResource(R.drawable.ic_close),
                    contentDescription = stringResource(R.string.action_cancel),
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ExpressiveLoadingView(
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        ContainedLoadingIndicator()
    }
}
