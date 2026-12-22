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
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.avium.files.R
import org.avium.files.data.StorageBreakdown
import org.avium.files.data.StorageVolumeItem
import org.avium.files.ui.theme.CategoryPalette
import org.avium.files.ui.theme.ExpressiveShapes
import org.avium.files.ui.theme.LocalAviumDarkTheme
import org.avium.files.ui.theme.formatBytes
import org.avium.files.ui.theme.safeFormatString
import kotlin.math.roundToInt

@Immutable
private data class StorageSegment(
    val label: String,
    val bytes: Long,
    val color: Color,
)

private val StorageBadgeIconShape = RoundedCornerShape(16.dp)
private val VolumeChipShape = RoundedCornerShape(18.dp)

@Composable
private fun volumeIconRes(volume: StorageVolumeItem): Int = when {
    volume.isPrimary -> R.drawable.ic_storage
    volume.isDsuOrStub -> R.drawable.ic_storage
    volume.id.contains("usb", ignoreCase = true) ||
        volume.label.contains("usb", ignoreCase = true) -> R.drawable.ic_usb
    volume.isRemovable -> R.drawable.ic_sd_storage
    else -> R.drawable.ic_storage
}

@Composable
private fun volumeBadgeLabel(volume: StorageVolumeItem): String = when {
    volume.isDsuOrStub -> stringResource(R.string.dsu_storage)
    volume.isPrimary -> stringResource(R.string.internal_storage)
    volume.id.contains("usb", ignoreCase = true) ||
        volume.label.contains("usb", ignoreCase = true) -> stringResource(R.string.usb_storage)
    volume.isRemovable -> stringResource(R.string.sd_card)
    else -> stringResource(R.string.external_storage)
}

@Composable
private fun StorageUsageProgressBar(
    segments: List<StorageSegment>,
    totalBytes: Long,
    rawRatio: Float,
    isNearlyFull: Boolean,
    modifier: Modifier = Modifier,
) {
    val trackColor = MaterialTheme.colorScheme.surfaceContainerHighest
    val fallbackBarColor = if (isNearlyFull) {
        MaterialTheme.colorScheme.error
    } else {
        MaterialTheme.colorScheme.primary
    }

    var revealed by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { revealed = true }

    val hasSegments = segments.isNotEmpty() && totalBytes > 0L
    val targetProgress = when {
        !revealed -> 0f
        hasSegments -> 1f
        rawRatio > 0f -> rawRatio.coerceAtLeast(0.02f)
        else -> 0f
    }
    val progressAnim = animateFloatAsState(
        targetValue = targetProgress,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioNoBouncy,
            stiffness = Spring.StiffnessLow,
        ),
        label = "storageUsageProgress",
    )

    val segmentFractions = remember(segments, totalBytes) {
        if (totalBytes <= 0L || segments.isEmpty()) {
            emptyList()
        } else {
            val totalF = totalBytes.toFloat()
            segments.map { seg ->
                (seg.bytes.toFloat() / totalF).coerceIn(0f, 1f) to seg.color
            }
        }
    }

    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(14.dp)
            .clip(CircleShape),
    ) {
        drawRect(color = trackColor)
        val progress = progressAnim.value
        val w = size.width
        val h = size.height
        if (progress <= 0f || w <= 0f || h <= 0f) return@Canvas

        if (segmentFractions.isNotEmpty()) {
            val gapPx = 2.dp.toPx()
            val cornerRadius = CornerRadius(4.dp.toPx(), 4.dp.toPx())
            val minSegPx = (w * 0.015f).coerceAtLeast(2.dp.toPx())
            var x = 0f
            for (i in segmentFractions.indices) {
                val (frac, color) = segmentFractions[i]
                val rawSegW = (w * frac).coerceAtLeast(minSegPx) * progress
                val clampedW = rawSegW.coerceAtMost((w - x).coerceAtLeast(0f))
                if (clampedW > 0.5f) {
                    drawRoundRect(
                        color = color,
                        topLeft = Offset(x, 0f),
                        size = Size(clampedW, h),
                        cornerRadius = cornerRadius,
                    )
                    x += clampedW + gapPx
                    if (x >= w) break
                }
            }
        } else {
            val barW = (w * progress).coerceIn(0f, w)
            if (barW > 0.5f) {
                drawRoundRect(
                    color = fallbackBarColor,
                    topLeft = Offset.Zero,
                    size = Size(barW, h),
                    cornerRadius = CornerRadius(h / 2f, h / 2f),
                )
            }
        }
    }
}

@Composable
fun StorageHeroCard(
    volume: StorageVolumeItem,
    breakdown: StorageBreakdown?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val dark = LocalAviumDarkTheme.current
    val context = LocalContext.current
    val rawRatio = if (volume.totalBytes > 0L) {
        (volume.usedBytes.toFloat() / volume.totalBytes.toFloat()).coerceIn(0f, 1f)
    } else {
        0f
    }
    val usagePercent = (rawRatio * 100f).roundToInt()
    val isNearlyFull = rawRatio >= 0.90f

    val badgeContainer = when {
        volume.isDsuOrStub -> MaterialTheme.colorScheme.tertiaryContainer
        volume.isPrimary -> MaterialTheme.colorScheme.primaryContainer
        else -> MaterialTheme.colorScheme.secondaryContainer
    }
    val badgeContent = when {
        volume.isDsuOrStub -> MaterialTheme.colorScheme.onTertiaryContainer
        volume.isPrimary -> MaterialTheme.colorScheme.onPrimaryContainer
        else -> MaterialTheme.colorScheme.onSecondaryContainer
    }

    val segments = remember(breakdown, volume.totalBytes, volume.usedBytes, dark) {
        buildList {
            if (breakdown != null && volume.totalBytes > 0L) {
                if (breakdown.imagesBytes > 0L) {
                    add(
                        StorageSegment(
                            label = context.getString(R.string.cat_images),
                            bytes = breakdown.imagesBytes,
                            color = if (dark) CategoryPalette.ImagesAccentDark else CategoryPalette.ImagesAccentLight,
                        )
                    )
                }
                if (breakdown.videosBytes > 0L) {
                    add(
                        StorageSegment(
                            label = context.getString(R.string.cat_videos),
                            bytes = breakdown.videosBytes,
                            color = if (dark) CategoryPalette.VideosAccentDark else CategoryPalette.VideosAccentLight,
                        )
                    )
                }
                if (breakdown.audioBytes > 0L) {
                    add(
                        StorageSegment(
                            label = context.getString(R.string.cat_audio),
                            bytes = breakdown.audioBytes,
                            color = if (dark) CategoryPalette.AudioAccentDark else CategoryPalette.AudioAccentLight,
                        )
                    )
                }
                if (breakdown.docsBytes > 0L) {
                    add(
                        StorageSegment(
                            label = context.getString(R.string.cat_documents),
                            bytes = breakdown.docsBytes,
                            color = if (dark) CategoryPalette.DocsAccentDark else CategoryPalette.DocsAccentLight,
                        )
                    )
                }
                if (breakdown.apksBytes > 0L) {
                    add(
                        StorageSegment(
                            label = context.getString(R.string.cat_apks),
                            bytes = breakdown.apksBytes,
                            color = if (dark) CategoryPalette.ApksAccentDark else CategoryPalette.ApksAccentLight,
                        )
                    )
                }
                if (breakdown.archivesBytes > 0L) {
                    add(
                        StorageSegment(
                            label = context.getString(R.string.cat_archives),
                            bytes = breakdown.archivesBytes,
                            color = if (dark) CategoryPalette.ArchivesAccentDark else CategoryPalette.ArchivesAccentLight,
                        )
                    )
                }
                val knownSum = breakdown.imagesBytes + breakdown.videosBytes + breakdown.audioBytes +
                    breakdown.docsBytes + breakdown.apksBytes + breakdown.archivesBytes
                val otherBytes = (volume.usedBytes - knownSum).coerceAtLeast(0L)
                if (otherBytes > 0L) {
                    add(
                        StorageSegment(
                            label = "Other",
                            bytes = otherBytes,
                            color = if (dark) CategoryPalette.OtherAccentDark else CategoryPalette.OtherAccentLight,
                        )
                    )
                }
            }
        }
    }

    Surface(
        onClick = onClick,
        modifier = modifier.fillMaxWidth(),
        shape = ExpressiveShapes.HeroCardShape,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(
            width = 1.dp,
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(20.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(StorageBadgeIconShape)
                        .background(badgeContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painter = painterResource(volumeIconRes(volume)),
                        contentDescription = null,
                        tint = badgeContent,
                        modifier = Modifier.size(24.dp),
                    )
                }

                Spacer(Modifier.width(14.dp))

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = volume.label,
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(3.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Surface(
                            shape = ExpressiveShapes.PillShape,
                            color = badgeContainer.copy(alpha = 0.7f),
                        ) {
                            Text(
                                text = volumeBadgeLabel(volume),
                                style = MaterialTheme.typography.labelSmall,
                                color = badgeContent,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                            )
                        }
                        val fs = volume.fsType.orEmpty().trim()
                        if (fs.isNotEmpty()) {
                            Surface(
                                shape = ExpressiveShapes.PillShape,
                                color = MaterialTheme.colorScheme.surfaceContainerHighest,
                            ) {
                                Text(
                                    text = fs.uppercase(),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                                )
                            }
                        }
                    }
                }

                Spacer(Modifier.width(10.dp))

                Surface(
                    shape = ExpressiveShapes.PillShape,
                    color = if (isNearlyFull) {
                        MaterialTheme.colorScheme.errorContainer
                    } else {
                        MaterialTheme.colorScheme.primaryContainer
                    },
                ) {
                    Text(
                        text = "$usagePercent%",
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                        color = if (isNearlyFull) {
                            MaterialTheme.colorScheme.onErrorContainer
                        } else {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        },
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                }
            }

            Spacer(Modifier.height(18.dp))

            StorageUsageProgressBar(
                segments = segments,
                totalBytes = volume.totalBytes,
                rawRatio = rawRatio,
                isNearlyFull = isNearlyFull,
            )

            Spacer(Modifier.height(12.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val usedStr = remember(volume.usedBytes) { formatBytes(volume.usedBytes) }
                val totalStr = remember(volume.totalBytes) { formatBytes(volume.totalBytes) }
                Text(
                    text = safeFormatString(
                        resId = R.string.storage_used_of,
                        fallback = "$usedStr / $totalStr",
                        usedStr,
                        totalStr,
                    ),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )

                val freeStr = remember(volume.freeBytes) { formatBytes(volume.freeBytes) }
                Text(
                    text = safeFormatString(
                        resId = R.string.storage_free,
                        fallback = "$freeStr free",
                        freeStr,
                    ),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (segments.isNotEmpty()) {
                Spacer(Modifier.height(12.dp))
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    segments.forEach { seg ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(seg.color),
                            )
                            Text(
                                text = "${seg.label} ${formatBytes(seg.bytes)}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun CompactVolumeChip(
    volume: StorageVolumeItem,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val containerColor by animateColorAsState(
        targetValue = if (selected) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh
        },
        label = "volumeChipContainer",
    )
    val contentColor by animateColorAsState(
        targetValue = if (selected) {
            MaterialTheme.colorScheme.onPrimaryContainer
        } else {
            MaterialTheme.colorScheme.onSurface
        },
        label = "volumeChipContent",
    )

    Surface(
        onClick = onClick,
        modifier = modifier,
        shape = VolumeChipShape,
        color = containerColor,
        border = if (selected) {
            BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary)
        } else {
            BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
        },
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                painter = painterResource(volumeIconRes(volume)),
                contentDescription = null,
                tint = contentColor,
                modifier = Modifier.size(20.dp),
            )
            Column {
                Text(
                    text = volume.label,
                    style = MaterialTheme.typography.labelLarge,
                    color = contentColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val freeStr = remember(volume.freeBytes) { formatBytes(volume.freeBytes) }
                Text(
                    text = safeFormatString(
                        resId = R.string.storage_free,
                        fallback = "$freeStr free",
                        freeStr,
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = contentColor.copy(alpha = 0.78f),
                    maxLines = 1,
                )
            }
        }
    }
}
