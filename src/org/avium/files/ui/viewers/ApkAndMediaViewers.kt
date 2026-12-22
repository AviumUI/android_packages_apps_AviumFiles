/*
 * Copyright (C) 2026 The AviumUI Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.avium.files.ui.viewers

import android.media.AudioAttributes
import android.media.MediaPlayer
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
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
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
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

                            // Package Name block
                            if (meta.packageName.isNotEmpty()) {
                                Surface(
                                    shape = RoundedCornerShape(18.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Column(
                                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 11.dp),
                                        verticalArrangement = Arrangement.spacedBy(3.dp),
                                    ) {
                                        Text(
                                            text = stringResource(R.string.apk_package_name),
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                        Text(
                                            text = meta.packageName,
                                            style = MaterialTheme.typography.bodySmall.copy(
                                                fontFamily = FontFamily.Monospace,
                                            ),
                                        )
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

                            // SHA-256 Signature Block
                            if (meta.signatureSha256.isNotEmpty()) {
                                Surface(
                                    shape = RoundedCornerShape(18.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Column(
                                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        Text(
                                            text = stringResource(R.string.apk_signature_sha256),
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                        Text(
                                            text = meta.signatureSha256,
                                            style = MaterialTheme.typography.labelSmall.copy(
                                                fontFamily = FontFamily.Monospace,
                                            ),
                                            color = MaterialTheme.colorScheme.onSurface,
                                        )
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
) {
    val dark = LocalAviumDarkTheme.current
    val audioTone = remember(dark) { CategoryPalette.audio(dark) }

    var mediaPlayer by remember(item.path) { mutableStateOf<MediaPlayer?>(null) }
    var loading by remember(item.path) { mutableStateOf(true) }
    var errorMsg by remember(item.path) { mutableStateOf<String?>(null) }
    var isPlaying by remember(item.path) { mutableStateOf(false) }
    var durationMs by remember(item.path) { mutableIntStateOf(0) }
    var positionMs by remember(item.path) { mutableIntStateOf(0) }
    var isSeeking by remember(item.path) { mutableStateOf(false) }
    var sliderPos by remember(item.path) { mutableFloatStateOf(0f) }

    LaunchedEffect(item.path) {
        loading = true
        errorMsg = null
        isPlaying = false
        durationMs = 0
        positionMs = 0
        sliderPos = 0f

        val path = resolveReadablePath(item) ?: item.path
        var created: MediaPlayer? = null
        try {
            val prepared = withContext(Dispatchers.IO) {
                val mp = MediaPlayer().apply {
                    setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build(),
                    )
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
            prepared.setOnCompletionListener {
                isPlaying = false
                positionMs = durationMs
                sliderPos = durationMs.toFloat()
            }
            prepared.setOnErrorListener { _, what, extra ->
                isPlaying = false
                errorMsg = "MediaPlayer error ($what/$extra)"
                true
            }
            mediaPlayer = prepared
            durationMs = prepared.duration.coerceAtLeast(0)
            loading = false
            runCatching {
                prepared.start()
                isPlaying = true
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

    DisposableEffect(item.path) {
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
        onDismissRequest = onDismiss,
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
                    IconButton(onClick = onDismiss) {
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
                    text = item.name,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 22.dp),
                )
                Spacer(Modifier.height(4.dp))
                val subtitle = buildString {
                    append(formatBytes(item.sizeBytes))
                    if (item.extension.isNotBlank()) {
                        append(" · ")
                        append(item.extension.uppercase(Locale.ROOT))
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

                        // Big Play/Pause Tonal FAB
                        val toggleDesc = stringResource(
                            if (isPlaying) R.string.audio_pause else R.string.audio_play,
                        )
                        val iconTint = MaterialTheme.colorScheme.onPrimaryContainer
                        FilledTonalIconButton(
                            onClick = {
                                val mp = mediaPlayer ?: return@FilledTonalIconButton
                                if (isPlaying) {
                                    runCatching { mp.pause() }
                                    isPlaying = false
                                } else {
                                    runCatching {
                                        if (durationMs > 0 && positionMs >= durationMs - 200) {
                                            mp.seekTo(0)
                                            positionMs = 0
                                            sliderPos = 0f
                                        }
                                        mp.start()
                                        isPlaying = true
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

                        Spacer(Modifier.height(18.dp))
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
