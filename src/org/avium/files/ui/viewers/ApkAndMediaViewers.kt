/*
 * Copyright (C) 2026 The AviumUI Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.avium.files.ui.viewers

import android.content.ClipData
import android.content.ClipboardManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.avium.files.R
import org.avium.files.data.ApkInstallRelation
import org.avium.files.data.ApkInspector
import org.avium.files.data.ApkMetadata
import org.avium.files.data.FileItem
import org.avium.files.ui.components.ExpressiveLoadingView
import org.avium.files.ui.theme.CategoryPalette
import org.avium.files.ui.theme.ExpressiveShapes
import org.avium.files.ui.theme.LocalAviumDarkTheme
import org.avium.files.ui.theme.formatBytes
import java.util.Locale

private val PLAYBACK_SPEEDS = listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ApkInspectDialog(
    item: FileItem,
    resolveReadablePath: suspend (FileItem) -> String?,
    onInstall: (String) -> Unit,
    onOpenAsArchive: () -> Unit,
    onShare: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val dark = LocalAviumDarkTheme.current
    val apkTone = remember(dark) { CategoryPalette.apks(dark) }

    var readablePath by remember(item.path) { mutableStateOf<String?>(null) }
    var metadata by remember(item.path) { mutableStateOf<ApkMetadata?>(null) }
    var loading by remember(item.path) { mutableStateOf(true) }
    var errorMsg by remember(item.path) { mutableStateOf<String?>(null) }
    var permissionsExpanded by remember(item.path) { mutableStateOf(false) }
    var splitsExpanded by remember(item.path) { mutableStateOf(false) }

    fun copyValueWithToast(label: String, value: String) {
        val cm = context.getSystemService(ClipboardManager::class.java)
        cm?.setPrimaryClip(ClipData.newPlainText(label, value))
        val msg = runCatching { context.getString(R.string.msg_checksum_copied, label) }
            .getOrDefault("$label copied")
        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
    }

    LaunchedEffect(item.path) {
        loading = true
        errorMsg = null
        metadata = null
        val path = resolveReadablePath(item) ?: item.path
        readablePath = path
        val result = ApkInspector.inspect(context, path)
        result.fold(
            onSuccess = { meta ->
                metadata = meta
                loading = false
            },
            onFailure = { err ->
                errorMsg = err.message ?: err.javaClass.simpleName
                loading = false
            },
        )
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 24.dp)
                .widthIn(max = 520.dp)
                .heightIn(max = 680.dp),
            shape = ExpressiveShapes.DialogShape,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = 6.dp,
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
            ) {
                // Header bar
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 22.dp, end = 12.dp, top = 16.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.apk_title),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(onClick = onDismiss) {
                        Icon(
                            painter = painterResource(R.drawable.ic_close),
                            contentDescription = stringResource(R.string.action_close),
                        )
                    }
                }

                // Body
                when {
                    loading -> {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(220.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            ExpressiveLoadingView()
                        }
                    }

                    errorMsg != null -> {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 20.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Surface(
                                shape = ExpressiveShapes.TileShape,
                                color = MaterialTheme.colorScheme.errorContainer,
                                contentColor = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    modifier = Modifier.padding(16.dp),
                                    verticalAlignment = Alignment.Top,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_info),
                                        contentDescription = null,
                                        modifier = Modifier.size(22.dp),
                                    )
                                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Text(
                                            text = item.name,
                                            style = MaterialTheme.typography.titleSmall,
                                            fontWeight = FontWeight.SemiBold,
                                        )
                                        Text(
                                            text = errorMsg.orEmpty(),
                                            style = MaterialTheme.typography.bodySmall,
                                        )
                                    }
                                }
                            }
                        }
                    }

                    metadata != null -> {
                        val meta = metadata!!
                        Column(
                            modifier = Modifier
                                .weight(1f, fill = false)
                                .fillMaxWidth()
                                .verticalScroll(rememberScrollState())
                                .padding(horizontal = 20.dp, vertical = 6.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            // App Identity Hero Card
                            Surface(
                                shape = RoundedCornerShape(22.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerLowest,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(
                                    modifier = Modifier.padding(16.dp),
                                    verticalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(56.dp)
                                                .clip(RoundedCornerShape(16.dp))
                                                .background(apkTone.container),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            val bmp = meta.icon
                                            if (bmp != null) {
                                                Image(
                                                    bitmap = bmp,
                                                    contentDescription = meta.appLabel,
                                                    contentScale = ContentScale.Crop,
                                                    modifier = Modifier
                                                        .size(56.dp)
                                                        .clip(RoundedCornerShape(16.dp)),
                                                )
                                            } else {
                                                Icon(
                                                    painter = painterResource(R.drawable.ic_android_apk),
                                                    contentDescription = null,
                                                    tint = apkTone.content,
                                                    modifier = Modifier.size(30.dp),
                                                )
                                            }
                                        }

                                        Column(
                                            modifier = Modifier.weight(1f),
                                            verticalArrangement = Arrangement.spacedBy(3.dp),
                                        ) {
                                            Text(
                                                text = meta.appLabel,
                                                style = MaterialTheme.typography.titleMedium,
                                                fontWeight = FontWeight.Bold,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            if (meta.packageName.isNotEmpty()) {
                                                Text(
                                                    text = meta.packageName,
                                                    style = MaterialTheme.typography.bodySmall.copy(
                                                        fontFamily = FontFamily.Monospace,
                                                    ),
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    maxLines = 2,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                        }
                                    }

                                    // Status & Split-Bundle Pills
                                    val installedVerLabel = meta.installedVersionName
                                        ?.takeIf { it.isNotBlank() }
                                        ?: meta.installedVersionCode?.toString()
                                        ?: ""

                                    FlowRow(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        ApkRelationPill(
                                            relation = meta.installRelation,
                                            installedVersion = installedVerLabel,
                                        )
                                        if (meta.isSplitBundle) {
                                            Surface(
                                                shape = ExpressiveShapes.PillShape,
                                                color = MaterialTheme.colorScheme.tertiaryContainer,
                                                contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                                            ) {
                                                Text(
                                                    text = stringResource(R.string.apk_split_bundle_badge),
                                                    style = MaterialTheme.typography.labelMedium,
                                                    fontWeight = FontWeight.SemiBold,
                                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                                                )
                                            }
                                        }
                                    }

                                    if (meta.installedVersionCode != null) {
                                        val installedLabel = buildString {
                                            if (!meta.installedVersionName.isNullOrBlank()) {
                                                append("v")
                                                append(meta.installedVersionName)
                                                append(" ")
                                            }
                                            append("(${meta.installedVersionCode})")
                                        }
                                        val targetLabel = buildString {
                                            if (meta.versionName.isNotBlank()) {
                                                append("v")
                                                append(meta.versionName)
                                                append(" ")
                                            }
                                            append("(${meta.versionCode})")
                                        }
                                        Text(
                                            text = "$installedLabel → $targetLabel",
                                            style = MaterialTheme.typography.labelMedium.copy(
                                                fontFamily = FontFamily.Monospace,
                                            ),
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }

                            // Signature mismatch prominent warning banner
                            if (meta.signatureMismatch) {
                                Surface(
                                    shape = RoundedCornerShape(18.dp),
                                    color = MaterialTheme.colorScheme.errorContainer,
                                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    ) {
                                        Icon(
                                            painter = painterResource(R.drawable.ic_shield),
                                            contentDescription = null,
                                            modifier = Modifier.size(20.dp),
                                        )
                                        Text(
                                            text = stringResource(R.string.apk_signature_mismatch_warning),
                                            style = MaterialTheme.typography.bodySmall,
                                            fontWeight = FontWeight.SemiBold,
                                        )
                                    }
                                }
                            }

                            // Metric Chips Row: Version | SDK Range | File Size
                            val versionText = if (meta.versionName.isNotBlank()) {
                                "${meta.versionName} (${meta.versionCode})"
                            } else {
                                meta.versionCode.toString()
                            }
                            val sdkFormatted = if (meta.minSdk > 0 || meta.targetSdk > 0) {
                                stringResource(R.string.apk_sdk_range, meta.minSdk, meta.targetSdk)
                            } else {
                                "SDK: —"
                            }
                            val sdkSplitIdx = sdkFormatted.indexOfFirst { it == ':' || it == '：' }
                            val sdkChipLabel = if (sdkSplitIdx > 0) {
                                sdkFormatted.substring(0, sdkSplitIdx).trim()
                            } else {
                                "SDK"
                            }
                            val sdkChipValue = if (sdkSplitIdx > 0) {
                                sdkFormatted.substring(sdkSplitIdx + 1).trim()
                            } else {
                                sdkFormatted
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                MetricChipCard(
                                    label = stringResource(R.string.apk_version),
                                    value = versionText,
                                    modifier = Modifier.weight(1f),
                                )
                                MetricChipCard(
                                    label = sdkChipLabel,
                                    value = sdkChipValue,
                                    modifier = Modifier.weight(1f),
                                )
                                MetricChipCard(
                                    label = stringResource(R.string.prop_size),
                                    value = formatBytes(meta.fileSizeBytes),
                                    modifier = Modifier.weight(1f),
                                )
                            }

                            // Native ABIs Chips
                            if (meta.nativeAbis.isNotEmpty()) {
                                Surface(
                                    shape = RoundedCornerShape(18.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Column(
                                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 11.dp),
                                        verticalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Text(
                                            text = stringResource(R.string.apk_abi_label),
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                        FlowRow(
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            verticalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            meta.nativeAbis.forEach { abi ->
                                                Surface(
                                                    shape = ExpressiveShapes.PillShape,
                                                    color = MaterialTheme.colorScheme.secondaryContainer,
                                                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                                ) {
                                                    Text(
                                                        text = abi,
                                                        style = MaterialTheme.typography.labelSmall.copy(
                                                            fontFamily = FontFamily.Monospace,
                                                            fontWeight = FontWeight.SemiBold,
                                                        ),
                                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }

                            // Package Name block (selectable + 1-tap copy)
                            if (meta.packageName.isNotEmpty()) {
                                val pkgLabel = stringResource(R.string.apk_package_name)
                                Surface(
                                    shape = RoundedCornerShape(18.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(start = 14.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Column(
                                            modifier = Modifier.weight(1f),
                                            verticalArrangement = Arrangement.spacedBy(3.dp),
                                        ) {
                                            Text(
                                                text = pkgLabel,
                                                style = MaterialTheme.typography.labelMedium,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                            SelectionContainer {
                                                Text(
                                                    text = meta.packageName,
                                                    style = MaterialTheme.typography.bodySmall.copy(
                                                        fontFamily = FontFamily.Monospace,
                                                    ),
                                                )
                                            }
                                        }
                                        IconButton(
                                            onClick = { copyValueWithToast(pkgLabel, meta.packageName) },
                                        ) {
                                            Icon(
                                                painter = painterResource(R.drawable.ic_copy),
                                                contentDescription = stringResource(R.string.action_copy),
                                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.size(18.dp),
                                            )
                                        }
                                    }
                                }
                            }

                            // Expandable Permissions Section
                            val permChevronRotation by animateFloatAsState(
                                targetValue = if (permissionsExpanded) 90f else 0f,
                                label = "permChevron",
                            )
                            Surface(
                                shape = RoundedCornerShape(18.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(18.dp))
                                    .clickable(enabled = meta.permissions.isNotEmpty()) {
                                        permissionsExpanded = !permissionsExpanded
                                    },
                            ) {
                                Column(modifier = Modifier.fillMaxWidth()) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 14.dp, vertical = 12.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    ) {
                                        Icon(
                                            painter = painterResource(R.drawable.ic_shield),
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(20.dp),
                                        )
                                        Text(
                                            text = formatCountLabel(
                                                R.string.apk_permissions_count,
                                                meta.permissions.size,
                                            ),
                                            style = MaterialTheme.typography.titleSmall,
                                            fontWeight = FontWeight.SemiBold,
                                            modifier = Modifier.weight(1f),
                                        )
                                        if (meta.permissions.isNotEmpty()) {
                                            Icon(
                                                painter = painterResource(R.drawable.ic_chevron_right),
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier
                                                    .size(18.dp)
                                                    .rotate(permChevronRotation),
                                            )
                                        }
                                    }
                                    AnimatedVisibility(
                                        visible = permissionsExpanded && meta.permissions.isNotEmpty(),
                                        enter = expandVertically() + fadeIn(),
                                        exit = shrinkVertically() + fadeOut(),
                                    ) {
                                        Column(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(start = 14.dp, end = 14.dp, bottom = 12.dp),
                                            verticalArrangement = Arrangement.spacedBy(4.dp),
                                        ) {
                                            HorizontalDivider(
                                                modifier = Modifier.padding(bottom = 6.dp),
                                                color = MaterialTheme.colorScheme.outlineVariant,
                                            )
                                            for (perm in meta.permissions) {
                                                Text(
                                                    text = perm,
                                                    style = MaterialTheme.typography.labelSmall.copy(
                                                        fontFamily = FontFamily.Monospace,
                                                    ),
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                )
                                            }
                                        }
                                    }
                                }
                            }

                            // SHA-256 Signature Block (selectable + 1-tap copy)
                            if (meta.signatureSha256.isNotEmpty()) {
                                val sigLabel = stringResource(R.string.apk_signature_sha256)
                                Surface(
                                    shape = RoundedCornerShape(18.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(start = 14.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Column(
                                            modifier = Modifier.weight(1f),
                                            verticalArrangement = Arrangement.spacedBy(4.dp),
                                        ) {
                                            Text(
                                                text = sigLabel,
                                                style = MaterialTheme.typography.labelMedium,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                            SelectionContainer {
                                                Text(
                                                    text = meta.signatureSha256,
                                                    style = MaterialTheme.typography.labelSmall.copy(
                                                        fontFamily = FontFamily.Monospace,
                                                    ),
                                                    color = MaterialTheme.colorScheme.onSurface,
                                                )
                                            }
                                        }
                                        IconButton(
                                            onClick = { copyValueWithToast("SHA-256", meta.signatureSha256) },
                                        ) {
                                            Icon(
                                                painter = painterResource(R.drawable.ic_copy),
                                                contentDescription = stringResource(R.string.action_copy),
                                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.size(18.dp),
                                            )
                                        }
                                    }
                                }
                            }

                            // Split APK Entries Section
                            if (meta.isSplitBundle && meta.splitEntries.isNotEmpty()) {
                                val splitChevronRotation by animateFloatAsState(
                                    targetValue = if (splitsExpanded) 90f else 0f,
                                    label = "splitChevron",
                                )
                                Surface(
                                    shape = RoundedCornerShape(18.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(18.dp))
                                        .clickable { splitsExpanded = !splitsExpanded },
                                ) {
                                    Column(modifier = Modifier.fillMaxWidth()) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = 14.dp, vertical = 12.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                                        ) {
                                            Icon(
                                                painter = painterResource(R.drawable.ic_archive),
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.tertiary,
                                                modifier = Modifier.size(20.dp),
                                            )
                                            Text(
                                                text = formatCountLabel(
                                                    R.string.apk_split_entries,
                                                    meta.splitEntries.size,
                                                ),
                                                style = MaterialTheme.typography.titleSmall,
                                                fontWeight = FontWeight.SemiBold,
                                                modifier = Modifier.weight(1f),
                                            )
                                            Icon(
                                                painter = painterResource(R.drawable.ic_chevron_right),
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier
                                                    .size(18.dp)
                                                    .rotate(splitChevronRotation),
                                            )
                                        }
                                        AnimatedVisibility(
                                            visible = splitsExpanded,
                                            enter = expandVertically() + fadeIn(),
                                            exit = shrinkVertically() + fadeOut(),
                                        ) {
                                            Column(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(start = 14.dp, end = 14.dp, bottom = 12.dp),
                                                verticalArrangement = Arrangement.spacedBy(4.dp),
                                            ) {
                                                HorizontalDivider(
                                                    modifier = Modifier.padding(bottom = 6.dp),
                                                    color = MaterialTheme.colorScheme.outlineVariant,
                                                )
                                                for (split in meta.splitEntries) {
                                                    Text(
                                                        text = split,
                                                        style = MaterialTheme.typography.labelSmall.copy(
                                                            fontFamily = FontFamily.Monospace,
                                                        ),
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // Bottom Action Bar
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Button(
                            onClick = {
                                val target = readablePath
                                if (target != null) {
                                    onInstall(target)
                                }
                            },
                            enabled = !loading && readablePath != null && errorMsg == null,
                            shape = ExpressiveShapes.PillShape,
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_android_apk),
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = stringResource(R.string.apk_install),
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }

                        FilledTonalIconButton(
                            onClick = onShare,
                            modifier = Modifier.size(48.dp),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_share),
                                contentDescription = stringResource(R.string.action_share),
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }

                    FilledTonalButton(
                        onClick = onOpenAsArchive,
                        shape = ExpressiveShapes.PillShape,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(44.dp),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_archive),
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.apk_open_as_archive),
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
fun AudioPlayerDialog(
    item: FileItem,
    resolveReadablePath: suspend (FileItem) -> String?,
    onOpenExternal: () -> Unit,
    onShare: () -> Unit,
    onDismiss: () -> Unit,
    playlist: List<FileItem> = emptyList(),
    initialIndex: Int = 0,
) {
    val context = LocalContext.current
    val dark = LocalAviumDarkTheme.current
    val audioTone = remember(dark) { CategoryPalette.audio(dark) }
    val audioManager = remember(context) { context.getSystemService(AudioManager::class.java) }
    val audioAttributes = remember {
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
    }

    val tracks = remember(playlist, item.path) {
        if (playlist.isNotEmpty()) playlist else listOf(item)
    }
    var currentIndex by remember(playlist, initialIndex, item.path) {
        mutableIntStateOf(
            if (playlist.isNotEmpty()) initialIndex.coerceIn(0, playlist.lastIndex) else 0,
        )
    }
    val currentItem = tracks[currentIndex.coerceIn(0, tracks.lastIndex)]

    var mediaPlayer by remember(currentItem.path) { mutableStateOf<MediaPlayer?>(null) }
    var loading by remember(currentItem.path) { mutableStateOf(true) }
    var errorMsg by remember(currentItem.path) { mutableStateOf<String?>(null) }
    var isPlaying by remember(currentItem.path) { mutableStateOf(false) }
    var durationMs by remember(currentItem.path) { mutableIntStateOf(0) }
    var positionMs by remember(currentItem.path) { mutableIntStateOf(0) }
    var isSeeking by remember(currentItem.path) { mutableStateOf(false) }
    var sliderPos by remember(currentItem.path) { mutableFloatStateOf(0f) }

    var isLooping by remember { mutableStateOf(false) }
    var speedIdx by remember { mutableIntStateOf(1) } // 1.0x
    val playbackSpeed = PLAYBACK_SPEEDS[speedIdx]
    var focusRequest by remember { mutableStateOf<AudioFocusRequest?>(null) }

    val latestPlayer by rememberUpdatedState(mediaPlayer)
    val latestLooping by rememberUpdatedState(isLooping)
    val latestSpeed by rememberUpdatedState(playbackSpeed)

    fun abandonAudioFocus() {
        val req = focusRequest
        focusRequest = null
        if (req != null) {
            runCatching { audioManager?.abandonAudioFocusRequest(req) }
        }
    }

    fun requestAudioFocus(): Boolean {
        val am = audioManager ?: return true
        val existing = focusRequest
        val req = existing ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(audioAttributes)
            .setAcceptsDelayedFocusGain(false)
            .setOnAudioFocusChangeListener { focusChange ->
                when (focusChange) {
                    AudioManager.AUDIOFOCUS_LOSS,
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
                    -> {
                        runCatching { latestPlayer?.pause() }
                        isPlaying = false
                        if (focusChange == AudioManager.AUDIOFOCUS_LOSS) {
                            abandonAudioFocus()
                        }
                    }
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                        runCatching { latestPlayer?.setVolume(0.25f, 0.25f) }
                    }
                    AudioManager.AUDIOFOCUS_GAIN -> {
                        runCatching { latestPlayer?.setVolume(1.0f, 1.0f) }
                    }
                }
            }
            .build()
        focusRequest = req
        val res = runCatching { am.requestAudioFocus(req) }
            .getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        return res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    fun applyPlaybackSpeed(mp: MediaPlayer, speed: Float, shouldKeepPlaying: Boolean) {
        runCatching {
            mp.playbackParams = mp.playbackParams.setSpeed(speed)
            if (!shouldKeepPlaying && mp.isPlaying) {
                mp.pause()
            }
        }
    }

    fun seekByDelta(deltaMs: Int) {
        val mp = mediaPlayer ?: return
        if (durationMs <= 0) return
        val target = (positionMs + deltaMs).coerceIn(0, durationMs)
        runCatching {
            mp.seekTo(target)
            positionMs = target
            sliderPos = target.toFloat()
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            abandonAudioFocus()
        }
    }

    LaunchedEffect(currentItem.path) {
        loading = true
        errorMsg = null
        isPlaying = false
        durationMs = 0
        positionMs = 0
        sliderPos = 0f

        val path = resolveReadablePath(currentItem) ?: currentItem.path
        var created: MediaPlayer? = null
        try {
            val prepared = withContext(Dispatchers.IO) {
                val mp = MediaPlayer().apply {
                    setAudioAttributes(audioAttributes)
                    setDataSource(path)
                    prepare()
                }
                created = mp
                mp
            }
            if (!isActive) {
                runCatching { prepared.release() }
                return@LaunchedEffect
            }
            prepared.isLooping = latestLooping
            prepared.setOnCompletionListener {
                if (latestLooping) {
                    return@setOnCompletionListener
                }
                if (tracks.size > 1 && currentIndex < tracks.lastIndex) {
                    currentIndex += 1
                } else {
                    isPlaying = false
                    positionMs = durationMs
                    sliderPos = durationMs.toFloat()
                    abandonAudioFocus()
                }
            }
            prepared.setOnErrorListener { _, what, extra ->
                isPlaying = false
                abandonAudioFocus()
                errorMsg = "MediaPlayer error ($what/$extra)"
                true
            }
            mediaPlayer = prepared
            durationMs = prepared.duration.coerceAtLeast(0)
            loading = false
            if (requestAudioFocus()) {
                runCatching {
                    prepared.start()
                    if (latestSpeed != 1.0f) {
                        applyPlaybackSpeed(prepared, latestSpeed, shouldKeepPlaying = true)
                    }
                    isPlaying = true
                }
            }
        } catch (ce: CancellationException) {
            runCatching { created?.release() }
            throw ce
        } catch (t: Throwable) {
            runCatching { created?.release() }
            errorMsg = t.message ?: t.javaClass.simpleName
            loading = false
        }
    }

    DisposableEffect(currentItem.path) {
        onDispose {
            val mp = mediaPlayer
            mediaPlayer = null
            if (mp != null) {
                runCatching { if (mp.isPlaying) mp.stop() }
                runCatching { mp.release() }
            }
        }
    }

    LaunchedEffect(isPlaying, mediaPlayer) {
        while (isPlaying && mediaPlayer != null) {
            if (!isSeeking) {
                val current = runCatching { mediaPlayer?.currentPosition ?: 0 }.getOrDefault(0)
                positionMs = current.coerceAtLeast(0)
                sliderPos = positionMs.toFloat()
            }
            delay(250L)
        }
    }

    Dialog(
        onDismissRequest = {
            abandonAudioFocus()
            onDismiss()
        },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 24.dp)
                .widthIn(max = 440.dp),
            shape = ExpressiveShapes.DialogShape,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = 6.dp,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                // Header
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 22.dp, end = 12.dp, top = 14.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.audio_player_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (tracks.size > 1) {
                        Surface(
                            shape = ExpressiveShapes.PillShape,
                            color = MaterialTheme.colorScheme.secondaryContainer,
                        ) {
                            Text(
                                text = "${currentIndex + 1} / ${tracks.size}",
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.SemiBold,
                                ),
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp),
                            )
                        }
                    }
                    IconButton(
                        onClick = {
                            abandonAudioFocus()
                            onDismiss()
                        },
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_close),
                            contentDescription = stringResource(R.string.action_close),
                        )
                    }
                }

                // Tonal Artwork Badge
                Surface(
                    shape = RoundedCornerShape(28.dp),
                    color = audioTone.container,
                    contentColor = audioTone.content,
                    modifier = Modifier
                        .padding(top = 8.dp)
                        .size(88.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            painter = painterResource(R.drawable.ic_audio),
                            contentDescription = null,
                            modifier = Modifier.size(44.dp),
                        )
                    }
                }

                Spacer(Modifier.height(14.dp))

                // Filename & Meta
                Text(
                    text = currentItem.name,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 22.dp),
                )
                Spacer(Modifier.height(4.dp))
                val subtitle = buildString {
                    append(formatBytes(currentItem.sizeBytes))
                    if (currentItem.extension.isNotBlank()) {
                        append(" · ")
                        append(currentItem.extension.uppercase(Locale.ROOT))
                    }
                }
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Spacer(Modifier.height(16.dp))

                when {
                    loading -> {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(110.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            ExpressiveLoadingView()
                        }
                    }

                    errorMsg != null -> {
                        Surface(
                            shape = ExpressiveShapes.TileShape,
                            color = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 20.dp),
                        ) {
                            Text(
                                text = errorMsg.orEmpty(),
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(14.dp),
                            )
                        }
                        Spacer(Modifier.height(16.dp))
                    }

                    else -> {
                        val safeMax = durationMs.coerceAtLeast(1).toFloat()
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 22.dp),
                        ) {
                            Slider(
                                value = sliderPos.coerceIn(0f, safeMax),
                                onValueChange = { newVal ->
                                    isSeeking = true
                                    sliderPos = newVal
                                    positionMs = newVal.toInt()
                                },
                                onValueChangeFinished = {
                                    val targetMs = sliderPos.toInt().coerceIn(0, durationMs.coerceAtLeast(0))
                                    runCatching { mediaPlayer?.seekTo(targetMs) }
                                    isSeeking = false
                                },
                                valueRange = 0f..safeMax,
                                enabled = durationMs > 0,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = formatDurationMs(positionMs),
                                    style = MaterialTheme.typography.labelSmall.copy(
                                        fontFamily = FontFamily.Monospace,
                                    ),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Text(
                                    text = formatDurationMs(durationMs),
                                    style = MaterialTheme.typography.labelSmall.copy(
                                        fontFamily = FontFamily.Monospace,
                                    ),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }

                        Spacer(Modifier.height(12.dp))

                        // Transport Controls Row: [Prev] [-10s] [Play/Pause] [+10s] [Next]
                        val toggleDesc = stringResource(
                            if (isPlaying) R.string.audio_pause else R.string.audio_play,
                        )
                        val iconTint = MaterialTheme.colorScheme.onPrimaryContainer
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (tracks.size > 1) {
                                IconButton(
                                    enabled = currentIndex > 0,
                                    onClick = { if (currentIndex > 0) currentIndex -= 1 },
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_chevron_right),
                                        contentDescription = null,
                                        modifier = Modifier
                                            .size(24.dp)
                                            .rotate(180f),
                                    )
                                }
                            }

                            FilledTonalIconButton(
                                onClick = { seekByDelta(-10_000) },
                                enabled = durationMs > 0,
                                modifier = Modifier.size(44.dp),
                            ) {
                                Text(
                                    text = "-10",
                                    style = MaterialTheme.typography.labelSmall.copy(
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.Bold,
                                    ),
                                )
                            }

                            Spacer(Modifier.width(12.dp))

                            FilledTonalIconButton(
                                onClick = {
                                    val mp = mediaPlayer ?: return@FilledTonalIconButton
                                    if (isPlaying) {
                                        runCatching { mp.pause() }
                                        isPlaying = false
                                        abandonAudioFocus()
                                    } else {
                                        if (requestAudioFocus()) {
                                            runCatching {
                                                if (durationMs > 0 && positionMs >= durationMs - 200) {
                                                    mp.seekTo(0)
                                                    positionMs = 0
                                                    sliderPos = 0f
                                                }
                                                mp.start()
                                                if (playbackSpeed != 1.0f) {
                                                    applyPlaybackSpeed(mp, playbackSpeed, shouldKeepPlaying = true)
                                                }
                                                isPlaying = true
                                            }
                                        }
                                    }
                                },
                                shape = RoundedCornerShape(22.dp),
                                colors = IconButtonDefaults.filledTonalIconButtonColors(
                                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                                    contentColor = iconTint,
                                ),
                                modifier = Modifier
                                    .size(64.dp)
                                    .semantics { contentDescription = toggleDesc },
                            ) {
                                PlayPauseGlyph(
                                    isPlaying = isPlaying,
                                    color = iconTint,
                                    modifier = Modifier.size(28.dp),
                                )
                            }

                            Spacer(Modifier.width(12.dp))

                            FilledTonalIconButton(
                                onClick = { seekByDelta(10_000) },
                                enabled = durationMs > 0,
                                modifier = Modifier.size(44.dp),
                            ) {
                                Text(
                                    text = "+10",
                                    style = MaterialTheme.typography.labelSmall.copy(
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.Bold,
                                    ),
                                )
                            }

                            if (tracks.size > 1) {
                                IconButton(
                                    enabled = currentIndex < tracks.lastIndex,
                                    onClick = { if (currentIndex < tracks.lastIndex) currentIndex += 1 },
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_chevron_right),
                                        contentDescription = null,
                                        modifier = Modifier.size(24.dp),
                                    )
                                }
                            }
                        }

                        Spacer(Modifier.height(10.dp))

                        // Loop & Playback Speed Chips
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            FilterChip(
                                selected = isLooping,
                                onClick = {
                                    val next = !isLooping
                                    isLooping = next
                                    runCatching { mediaPlayer?.isLooping = next }
                                },
                                shape = ExpressiveShapes.PillShape,
                                label = {
                                    Text(
                                        text = stringResource(R.string.audio_loop),
                                        style = MaterialTheme.typography.labelMedium,
                                    )
                                },
                            )
                            val speedFormatted = formatSpeedLabel(playbackSpeed)
                            FilterChip(
                                selected = playbackSpeed != 1.0f,
                                onClick = {
                                    val nextIdx = (speedIdx + 1) % PLAYBACK_SPEEDS.size
                                    speedIdx = nextIdx
                                    val nextSpeed = PLAYBACK_SPEEDS[nextIdx]
                                    mediaPlayer?.let { mp ->
                                        applyPlaybackSpeed(mp, nextSpeed, shouldKeepPlaying = isPlaying)
                                    }
                                },
                                shape = ExpressiveShapes.PillShape,
                                label = {
                                    Text(
                                        text = "${stringResource(R.string.audio_speed)} $speedFormatted",
                                        style = MaterialTheme.typography.labelMedium.copy(
                                            fontFamily = FontFamily.Monospace,
                                        ),
                                    )
                                },
                            )
                        }

                        Spacer(Modifier.height(14.dp))
                    }
                }

                // Bottom Actions: Open External & Share
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    FilledTonalButton(
                        onClick = {
                            runCatching { mediaPlayer?.pause() }
                            isPlaying = false
                            abandonAudioFocus()
                            onOpenExternal()
                        },
                        shape = ExpressiveShapes.PillShape,
                        modifier = Modifier
                            .weight(1f)
                            .height(44.dp),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_open_in_new),
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.audio_open_external),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    FilledTonalIconButton(
                        onClick = onShare,
                        modifier = Modifier.size(44.dp),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_share),
                            contentDescription = stringResource(R.string.action_share),
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }
        }
    }
}

private fun formatSpeedLabel(speed: Float): String {
    return if (speed == speed.toInt().toFloat()) {
        "${speed.toInt()}.0x"
    } else {
        "${speed}x"
    }
}

@Composable
private fun ApkRelationPill(
    relation: ApkInstallRelation,
    installedVersion: String,
) {
    val (bg, fg, labelText) = when (relation) {
        ApkInstallRelation.NOT_INSTALLED -> Triple(
            MaterialTheme.colorScheme.secondaryContainer,
            MaterialTheme.colorScheme.onSecondaryContainer,
            stringResource(R.string.apk_status_not_installed),
        )
        ApkInstallRelation.UPGRADE -> Triple(
            MaterialTheme.colorScheme.primaryContainer,
            MaterialTheme.colorScheme.onPrimaryContainer,
            stringResource(R.string.apk_status_upgrade, installedVersion),
        )
        ApkInstallRelation.SAME_VERSION -> Triple(
            MaterialTheme.colorScheme.surfaceContainerHighest,
            MaterialTheme.colorScheme.onSurfaceVariant,
            stringResource(R.string.apk_status_same),
        )
        ApkInstallRelation.DOWNGRADE -> Triple(
            MaterialTheme.colorScheme.errorContainer,
            MaterialTheme.colorScheme.onErrorContainer,
            stringResource(R.string.apk_status_downgrade, installedVersion),
        )
    }
    Surface(
        shape = ExpressiveShapes.PillShape,
        color = bg,
        contentColor = fg,
    ) {
        Text(
            text = labelText,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
        )
    }
}

@Composable
private fun MetricChipCard(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = value,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun PlayPauseGlyph(
    isPlaying: Boolean,
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        if (isPlaying) {
            val barWidth = w * 0.24f
            val barHeight = h * 0.72f
            val top = (h - barHeight) / 2f
            val gap = w * 0.16f
            val left1 = (w - barWidth * 2f - gap) / 2f
            val left2 = left1 + barWidth + gap
            val radius = CornerRadius(barWidth * 0.35f, barWidth * 0.35f)
            drawRoundRect(
                color = color,
                topLeft = Offset(left1, top),
                size = Size(barWidth, barHeight),
                cornerRadius = radius,
            )
            drawRoundRect(
                color = color,
                topLeft = Offset(left2, top),
                size = Size(barWidth, barHeight),
                cornerRadius = radius,
            )
        } else {
            val path = Path().apply {
                moveTo(w * 0.26f, h * 0.16f)
                lineTo(w * 0.84f, h * 0.50f)
                lineTo(w * 0.26f, h * 0.84f)
                close()
            }
            drawPath(path = path, color = color)
        }
    }
}

@Composable
private fun formatCountLabel(@StringRes resId: Int, count: Int): String {
    val context = LocalContext.current
    return remember(resId, count) {
        val raw = runCatching { context.getString(resId) }.getOrDefault("")
        if (raw.contains("%")) {
            runCatching { context.getString(resId, count) }.getOrDefault("$raw ($count)")
        } else {
            "$raw ($count)"
        }
    }
}

private fun formatDurationMs(ms: Int): String {
    val totalSec = (ms.coerceAtLeast(0)) / 1000
    val hours = totalSec / 3600
    val minutes = (totalSec % 3600) / 60
    val seconds = totalSec % 60
    return if (hours > 0) {
        String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.US, "%02d:%02d", minutes, seconds)
    }
}
