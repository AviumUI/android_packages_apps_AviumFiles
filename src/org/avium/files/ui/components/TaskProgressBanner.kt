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
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.avium.files.R
import org.avium.files.data.OperationProgress
import org.avium.files.ui.theme.ExpressiveShapes
import org.avium.files.ui.theme.formatBytes
import org.avium.files.ui.theme.safeFormatString

@Composable
fun TaskProgressDockBanner(
    progress: OperationProgress?,
    onExpand: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    AnimatedVisibility(
        visible = progress != null,
        enter = slideInVertically { it } + fadeIn(),
        exit = slideOutVertically { it } + fadeOut(),
        modifier = modifier,
    ) {
        if (progress != null) {
            TaskProgressDockBannerCard(
                progress = progress,
                onExpand = onExpand,
                onCancel = onCancel,
            )
        }
    }
}

@Composable
private fun TaskProgressDockBannerCard(
    progress: OperationProgress,
    onExpand: () -> Unit,
    onCancel: () -> Unit,
) {
    val animatedFraction by animateFloatAsState(
        targetValue = progress.fraction.coerceIn(0f, 1f),
        label = "dockProgressFraction",
    )
    val percentInt = (progress.fraction.coerceIn(0f, 1f) * 100f).toInt()
    val speedText = if (progress.speedBytesPerSec > 0L) {
        safeFormatString(
            resId = R.string.task_speed_format,
            fallback = "${formatBytes(progress.speedBytesPerSec)}/s",
            formatBytes(progress.speedBytesPerSec),
        )
    } else {
        null
    }
    val etaText = formatEtaText(progress.etaSeconds)
    val metricsSummary = buildMetricsSummary(progress)

    Surface(
        shape = RoundedCornerShape(22.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = 4.dp,
        shadowElevation = 3.dp,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .clip(RoundedCornerShape(22.dp))
            .clickable(onClick = onExpand),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(MaterialTheme.colorScheme.primaryContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painter = painterResource(taskIconRes(progress.label)),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.size(18.dp),
                    )
                }

                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = progress.label.ifBlank { stringResource(R.string.progress_working) },
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (!progress.isIndeterminate) {
                            Text(
                                text = "$percentInt%",
                                style = MaterialTheme.typography.labelMedium.copy(
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Bold,
                                ),
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        if (speedText != null) {
                            Surface(
                                shape = ExpressiveShapes.PillShape,
                                color = MaterialTheme.colorScheme.secondaryContainer,
                            ) {
                                Text(
                                    text = speedText,
                                    style = MaterialTheme.typography.labelSmall.copy(
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.Medium,
                                    ),
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    maxLines = 1,
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                                )
                            }
                        }
                    }

                    val subLine = buildString {
                        if (metricsSummary.isNotEmpty()) {
                            append(metricsSummary)
                        }
                        if (etaText != null) {
                            if (isNotEmpty()) append(" · ")
                            append(etaText)
                        }
                        if (progress.currentFileName.isNotBlank()) {
                            if (isNotEmpty()) append(" · ")
                            append(progress.currentFileName)
                        }
                    }
                    if (subLine.isNotEmpty()) {
                        Text(
                            text = subLine,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                if (progress.cancellable) {
                    IconButton(
                        onClick = onCancel,
                        modifier = Modifier.size(34.dp),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_close),
                            contentDescription = stringResource(R.string.action_cancel),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }

            if (progress.isIndeterminate) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(5.dp)
                        .clip(ExpressiveShapes.PillShape),
                )
            } else {
                LinearProgressIndicator(
                    progress = { animatedFraction },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(5.dp)
                        .clip(ExpressiveShapes.PillShape),
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TaskProgressDetailSheet(
    progress: OperationProgress,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val animatedFraction by animateFloatAsState(
        targetValue = progress.fraction.coerceIn(0f, 1f),
        label = "detailProgressFraction",
    )
    val percentInt = (progress.fraction.coerceIn(0f, 1f) * 100f).toInt()
    val speedText = if (progress.speedBytesPerSec > 0L) {
        safeFormatString(
            resId = R.string.task_speed_format,
            fallback = "${formatBytes(progress.speedBytesPerSec)}/s",
            formatBytes(progress.speedBytesPerSec),
        )
    } else {
        "—"
    }
    val etaText = formatEtaText(progress.etaSeconds) ?: "—"
    val bytesText = when {
        progress.totalBytes > 0L -> "${formatBytes(progress.bytesProcessed)} / ${formatBytes(progress.totalBytes)}"
        progress.bytesProcessed > 0L -> formatBytes(progress.bytesProcessed)
        else -> null
    }
    val countText = if (progress.total > 0) {
        safeFormatString(
            resId = R.string.task_items_progress,
            fallback = "${progress.current} / ${progress.total}",
            progress.current,
            progress.total,
        )
    } else {
        null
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
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = progress.label.ifBlank { stringResource(R.string.task_details_title) },
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (progress.currentFileName.isNotBlank()) {
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = progress.currentFileName,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (!progress.isIndeterminate) {
                    Spacer(Modifier.width(12.dp))
                    Text(
                        text = "$percentInt%",
                        style = MaterialTheme.typography.headlineSmall.copy(
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                        ),
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }

            if (progress.isIndeterminate) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(8.dp)
                        .clip(ExpressiveShapes.PillShape),
                )
            } else {
                LinearProgressIndicator(
                    progress = { animatedFraction },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(8.dp)
                        .clip(ExpressiveShapes.PillShape),
                )
            }

            // Metrics card grid
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (bytesText != null) {
                        MetricRow(
                            label = stringResource(R.string.prop_size),
                            value = bytesText,
                        )
                    }
                    if (countText != null) {
                        MetricRow(
                            label = stringResource(R.string.prop_items),
                            value = countText,
                        )
                    }
                    MetricRow(
                        label = stringResource(R.string.task_speed_label),
                        value = speedText,
                    )
                    MetricRow(
                        label = stringResource(R.string.task_eta_label),
                        value = etaText,
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                FilledTonalButton(
                    onClick = onDismiss,
                    shape = ExpressiveShapes.PillShape,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(stringResource(R.string.task_minimize))
                }
                if (progress.cancellable) {
                    OutlinedButton(
                        onClick = {
                            onCancel()
                            onDismiss()
                        },
                        shape = ExpressiveShapes.PillShape,
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = MaterialTheme.colorScheme.error,
                        ),
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(stringResource(R.string.action_cancel))
                    }
                }
            }
        }
    }
}

@Composable
private fun MetricRow(
    label: String,
    value: String,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium.copy(
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Medium,
            ),
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

@Composable
private fun formatEtaText(etaSeconds: Long): String? {
    if (etaSeconds < 0L) return null
    return if (etaSeconds < 60L) {
        safeFormatString(
            resId = R.string.task_eta_seconds,
            fallback = "~${etaSeconds}s",
            etaSeconds,
        )
    } else {
        val mins = etaSeconds / 60L
        val secs = etaSeconds % 60L
        safeFormatString(
            resId = R.string.task_eta_minutes,
            fallback = "~${mins}m ${secs}s",
            mins,
            secs,
        )
    }
}

private fun buildMetricsSummary(progress: OperationProgress): String {
    return when {
        progress.totalBytes > 0L ->
            "${formatBytes(progress.bytesProcessed)} / ${formatBytes(progress.totalBytes)}"
        progress.bytesProcessed > 0L ->
            formatBytes(progress.bytesProcessed)
        progress.total > 0 ->
            "${progress.current}/${progress.total}"
        else -> ""
    }
}

@DrawableRes
private fun taskIconRes(label: String): Int {
    val lower = label.lowercase()
    return when {
        "compress" in lower || "pack" in lower || "压缩" in lower || "打包" in lower ||
            "壓縮" in lower || "圧縮" in lower -> R.drawable.ic_archive
        "extract" in lower || "decompress" in lower || "unpack" in lower ||
            "解压" in lower || "解壓" in lower || "展開" in lower || "解凍" in lower -> R.drawable.ic_unarchive
        "delete" in lower || "remove" in lower || "wipe" in lower ||
            "删除" in lower || "刪除" in lower || "削除" in lower -> R.drawable.ic_delete
        "copy" in lower || "move" in lower || "paste" in lower || "backup" in lower ||
            "复制" in lower || "移动" in lower || "複製" in lower || "移動" in lower ||
            "コピー" in lower || "备份" in lower || "備份" in lower || "バックアップ" in lower -> R.drawable.ic_copy
        "dump" in lower || "partition" in lower || "分区" in lower || "分區" in lower -> R.drawable.ic_storage
        "mount" in lower || "super" in lower || "simg" in lower || "sparse" in lower ||
            "repair" in lower || "check" in lower || "image" in lower ||
            "挂载" in lower || "掛載" in lower || "マウント" in lower ||
            "镜像" in lower || "映像" in lower -> R.drawable.ic_disc
        else -> R.drawable.ic_unarchive
    }
}
