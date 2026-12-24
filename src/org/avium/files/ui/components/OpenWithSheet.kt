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

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.avium.files.R
import org.avium.files.data.FileItem
import org.avium.files.data.FileRepository
import org.avium.files.ui.theme.ExpressiveShapes
import org.avium.files.ui.theme.fileIconRes
import org.avium.files.ui.theme.fileToneColors
import org.avium.files.ui.theme.formatBytes
import org.avium.files.ui.theme.groupedItemShape
import java.io.File
import java.io.RandomAccessFile
import java.util.zip.ZipFile

enum class BuiltInOpenMode {
    TEXT,
    ARCHIVE,
    IMAGE,
    AUDIO,
    APK,
    SUPER_IMAGE,
    MOUNT_IMAGE,
}

private data class BuiltInViewerRowData(
    val mode: BuiltInOpenMode,
    val titleRes: Int,
    val descRes: Int,
    @DrawableRes val iconRes: Int,
    val badge: String? = null,
    val recommended: Boolean = false,
)

private data class SniffedHint(
    val primaryModes: List<BuiltInOpenMode>,
    val badgesByMode: Map<BuiltInOpenMode, String>,
    val sniffedMime: String? = null,
)

private data class ExternalAppEntry(
    val resolveInfo: ResolveInfo,
    val label: String,
    val packageName: String,
    val icon: ImageBitmap?,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OpenWithBottomSheet(
    item: FileItem,
    hasPrivilegedMount: Boolean,
    isUnknownFile: Boolean = false,
    resolveReadablePath: (suspend (String) -> String)? = null,
    onBuiltInSelected: (BuiltInOpenMode) -> Unit,
    onExternalAppSelected: (ResolveInfo) -> Unit,
    onSystemChooser: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val context = LocalContext.current
    val density = LocalDensity.current
    val iconSizePx = with(density) { 40.dp.roundToPx() }.coerceAtLeast(48)
    val (toneBg, toneFg) = fileToneColors(item)

    var externalApps by remember(item.path) { mutableStateOf<List<ExternalAppEntry>?>(null) }
    var sniffedHint by remember(item.path) { mutableStateOf<SniffedHint?>(null) }

    LaunchedEffect(item.path) {
        withContext(Dispatchers.IO) {
            val readable = if (resolveReadablePath != null) {
                runCatching { resolveReadablePath(item.path) }.getOrDefault(item.path)
            } else {
                item.path
            }
            val detected = runCatching { sniffBuiltInHint(File(readable), item.name) }.getOrNull()
            sniffedHint = detected
            externalApps = queryCompatibleExternalApps(
                context = context,
                filePath = readable,
                displayName = item.name,
                iconSizePx = iconSizePx,
                sniffedMime = detected?.sniffedMime,
            )
        }
    }

    val builtInRows = remember(hasPrivilegedMount, sniffedHint) {
        val base = buildList {
            add(
                BuiltInViewerRowData(
                    mode = BuiltInOpenMode.TEXT,
                    titleRes = R.string.open_with_mode_text,
                    descRes = R.string.open_with_mode_text_desc,
                    iconRes = R.drawable.ic_description,
                ),
            )
            add(
                BuiltInViewerRowData(
                    mode = BuiltInOpenMode.ARCHIVE,
                    titleRes = R.string.open_with_mode_archive,
                    descRes = R.string.open_with_mode_archive_desc,
                    iconRes = R.drawable.ic_archive,
                ),
            )
            add(
                BuiltInViewerRowData(
                    mode = BuiltInOpenMode.IMAGE,
                    titleRes = R.string.open_with_mode_image,
                    descRes = R.string.open_with_mode_image_desc,
                    iconRes = R.drawable.ic_image,
                ),
            )
            add(
                BuiltInViewerRowData(
                    mode = BuiltInOpenMode.AUDIO,
                    titleRes = R.string.open_with_mode_audio,
                    descRes = R.string.open_with_mode_audio_desc,
                    iconRes = R.drawable.ic_audio,
                ),
            )
            add(
                BuiltInViewerRowData(
                    mode = BuiltInOpenMode.APK,
                    titleRes = R.string.open_with_mode_apk,
                    descRes = R.string.open_with_mode_apk_desc,
                    iconRes = R.drawable.ic_android_apk,
                ),
            )
            add(
                BuiltInViewerRowData(
                    mode = BuiltInOpenMode.SUPER_IMAGE,
                    titleRes = R.string.open_with_mode_super,
                    descRes = R.string.open_with_mode_super_desc,
                    iconRes = R.drawable.ic_layers,
                ),
            )
            if (hasPrivilegedMount) {
                add(
                    BuiltInViewerRowData(
                        mode = BuiltInOpenMode.MOUNT_IMAGE,
                        titleRes = R.string.open_with_mode_mount,
                        descRes = R.string.open_with_mode_mount_desc,
                        iconRes = R.drawable.ic_disc,
                    ),
                )
            }
        }
        val hint = sniffedHint
        if (hint == null || hint.primaryModes.isEmpty()) {
            base
        } else {
            val byMode = base.associateBy { it.mode }
            val prioritized = ArrayList<BuiltInViewerRowData>(base.size)
            val added = HashSet<BuiltInOpenMode>()
            for (m in hint.primaryModes) {
                val row = byMode[m] ?: continue
                prioritized.add(
                    row.copy(
                        badge = hint.badgesByMode[m],
                        recommended = true,
                    ),
                )
                added.add(m)
            }
            for (row in base) {
                if (row.mode !in added) {
                    prioritized.add(row)
                }
            }
            prioritized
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
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // File header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(46.dp)
                        .clip(ExpressiveShapes.ThumbShape)
                        .background(toneBg),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painter = painterResource(fileIconRes(item)),
                        contentDescription = null,
                        tint = toneFg,
                        modifier = Modifier.size(22.dp),
                    )
                }
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.open_with_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = "${item.name} · ${formatBytes(item.sizeBytes)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            if (isUnknownFile) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer,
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
                            tint = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = stringResource(R.string.open_with_unknown_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                        )
                    }
                }
            }

            // Section 1 (FIRST): Built-in Viewers
            Text(
                text = stringResource(R.string.open_with_builtin_section),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(horizontal = 4.dp),
            )

            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                builtInRows.forEachIndexed { index, row ->
                    val shape = groupedItemShape(index, builtInRows.size)
                    val rowBg = if (row.recommended) {
                        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHigh
                    }
                    Surface(
                        onClick = { onBuiltInSelected(row.mode) },
                        shape = shape,
                        color = rowBg,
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
                                    .size(38.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(
                                        if (row.recommended) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.primaryContainer
                                        },
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    painter = painterResource(row.iconRes),
                                    contentDescription = null,
                                    tint = if (row.recommended) {
                                        MaterialTheme.colorScheme.onPrimary
                                    } else {
                                        MaterialTheme.colorScheme.onPrimaryContainer
                                    },
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        text = stringResource(row.titleRes),
                                        style = MaterialTheme.typography.bodyLarge,
                                        fontWeight = if (row.recommended) FontWeight.SemiBold else FontWeight.Medium,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false),
                                    )
                                    if (!row.badge.isNullOrBlank()) {
                                        Surface(
                                            shape = ExpressiveShapes.PillShape,
                                            color = MaterialTheme.colorScheme.primary,
                                        ) {
                                            Text(
                                                text = row.badge,
                                                style = MaterialTheme.typography.labelSmall,
                                                fontWeight = FontWeight.Bold,
                                                color = MaterialTheme.colorScheme.onPrimary,
                                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                                            )
                                        }
                                    }
                                }
                                Text(
                                    text = stringResource(row.descRes),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Icon(
                                painter = painterResource(R.drawable.ic_chevron_right),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }
            }

            // Section 2 (SECOND): Installed Apps on Phone
            Text(
                text = stringResource(R.string.open_with_apps_section),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
            )

            val apps = externalApps
            when {
                apps == null -> {
                    Surface(
                        shape = RoundedCornerShape(18.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            CircularProgressIndicator(
                                strokeWidth = 2.dp,
                                modifier = Modifier.size(18.dp),
                            )
                            Text(
                                text = stringResource(R.string.open_with_loading_apps),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                else -> {
                    val totalRows = apps.size + 1
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        if (apps.isEmpty()) {
                            Surface(
                                shape = groupedItemShape(0, 2),
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = stringResource(R.string.open_with_no_external_apps),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                                )
                            }
                        } else {
                            apps.forEachIndexed { index, app ->
                                val shape = groupedItemShape(index, totalRows)
                                Surface(
                                    onClick = { onExternalAppSelected(app.resolveInfo) },
                                    shape = shape,
                                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 14.dp, vertical = 11.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    ) {
                                        if (app.icon != null) {
                                            Image(
                                                bitmap = app.icon,
                                                contentDescription = null,
                                                modifier = Modifier
                                                    .size(38.dp)
                                                    .clip(RoundedCornerShape(10.dp)),
                                            )
                                        } else {
                                            Box(
                                                modifier = Modifier
                                                    .size(38.dp)
                                                    .clip(RoundedCornerShape(10.dp))
                                                    .background(MaterialTheme.colorScheme.secondaryContainer),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                Icon(
                                                    painter = painterResource(R.drawable.ic_open_in_new),
                                                    contentDescription = null,
                                                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                                    modifier = Modifier.size(20.dp),
                                                )
                                            }
                                        }
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = app.label,
                                                style = MaterialTheme.typography.bodyLarge,
                                                fontWeight = FontWeight.Medium,
                                                color = MaterialTheme.colorScheme.onSurface,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            Text(
                                                text = app.packageName,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        val chooserIndex = if (apps.isEmpty()) 1 else apps.size
                        val chooserCount = if (apps.isEmpty()) 2 else totalRows
                        Surface(
                            onClick = onSystemChooser,
                            shape = groupedItemShape(chooserIndex, chooserCount),
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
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
                                        .size(38.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(MaterialTheme.colorScheme.secondaryContainer),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_open_in_new),
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                                Text(
                                    text = stringResource(R.string.open_with_system_chooser),
                                    style = MaterialTheme.typography.bodyLarge,
                                    fontWeight = FontWeight.Medium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun sniffBuiltInHint(file: File, displayName: String): SniffedHint? {
    if (!file.exists() || !file.isFile || file.length() <= 0L) return null
    val buf = ByteArray(4096)
    val n = runCatching {
        file.inputStream().use { it.read(buf) }
    }.getOrDefault(0)
    if (n <= 0) return null

    fun b(i: Int): Int = if (i < n) buf[i].toInt() and 0xFF else -1

    // 1. ZIP / APK / Split APK Bundle (PK\x03\x04)
    if (n >= 4 && b(0) == 0x50 && b(1) == 0x4B &&
        (b(2) == 0x03 || b(2) == 0x05 || b(2) == 0x07) &&
        (b(3) == 0x04 || b(3) == 0x06 || b(3) == 0x08)
    ) {
        val apkCheck = runCatching {
            ZipFile(file).use { zf ->
                val hasManifestXml = zf.getEntry("AndroidManifest.xml") != null
                if (hasManifestXml) return@use "APK"
                var hasSplitManifest = false
                var hasNestedApk = false
                var scanned = 0
                val en = zf.entries()
                while (en.hasMoreElements() && scanned < 64) {
                    val eName = en.nextElement().name
                    scanned++
                    if (eName.equals("manifest.json", ignoreCase = true) ||
                        eName.equals("info.json", ignoreCase = true)
                    ) {
                        hasSplitManifest = true
                    }
                    if (eName.endsWith(".apk", ignoreCase = true)) {
                        hasNestedApk = true
                    }
                    if (hasSplitManifest && hasNestedApk) break
                }
                if (hasNestedApk) "APKS" else null
            }
        }.getOrNull()
        if (apkCheck != null) {
            val apkMime = if (apkCheck == "APK") {
                "application/vnd.android.package-archive"
            } else {
                "application/zip"
            }
            return SniffedHint(
                primaryModes = listOf(BuiltInOpenMode.APK, BuiltInOpenMode.ARCHIVE),
                badgesByMode = mapOf(
                    BuiltInOpenMode.APK to apkCheck,
                    BuiltInOpenMode.ARCHIVE to "ZIP",
                ),
                sniffedMime = apkMime,
            )
        }
        return SniffedHint(
            primaryModes = listOf(BuiltInOpenMode.ARCHIVE),
            badgesByMode = mapOf(BuiltInOpenMode.ARCHIVE to "ZIP"),
            sniffedMime = "application/zip",
        )
    }

    // 2. Other archives: 7z, RAR, GZIP, XZ, BZ2, ZSTD, WIM, TAR, ISO
    val archiveBadge = when {
        n >= 6 && b(0) == 0x37 && b(1) == 0x7A && b(2) == 0xBC && b(3) == 0xAF && b(4) == 0x27 && b(5) == 0x1C -> "7Z"
        n >= 7 && b(0) == 0x52 && b(1) == 0x61 && b(2) == 0x72 && b(3) == 0x21 && b(4) == 0x1A && b(5) == 0x07 -> "RAR"
        n >= 2 && b(0) == 0x1F && b(1) == 0x8B -> "GZIP"
        n >= 6 && b(0) == 0xFD && b(1) == 0x37 && b(2) == 0x7A && b(3) == 0x58 && b(4) == 0x5A && b(5) == 0x00 -> "XZ"
        n >= 3 && b(0) == 0x42 && b(1) == 0x5A && b(2) == 0x68 -> "BZ2"
        n >= 4 && b(0) == 0x28 && b(1) == 0xB5 && b(2) == 0x2F && b(3) == 0xFD -> "ZSTD"
        n >= 8 && b(0) == 0x4D && b(1) == 0x53 && b(2) == 0x57 && b(3) == 0x49 && b(4) == 0x4D && b(5) == 0x00 -> "WIM"
        n >= 263 && buf[257] == 'u'.code.toByte() && buf[258] == 's'.code.toByte() &&
            buf[259] == 't'.code.toByte() && buf[260] == 'a'.code.toByte() && buf[261] == 'r'.code.toByte() -> "TAR"
        else -> {
            val hasIso = if (file.length() > 32774L) {
                runCatching {
                    RandomAccessFile(file, "r").use { raf ->
                        raf.seek(32769L)
                        val isoMagic = ByteArray(5)
                        raf.readFully(isoMagic)
                        String(isoMagic, Charsets.US_ASCII) == "CD001"
                    }
                }.getOrDefault(false)
            } else {
                false
            }
            if (hasIso) "ISO" else null
        }
    }
    if (archiveBadge != null) {
        val archiveMime = when (archiveBadge) {
            "7Z" -> "application/x-7z-compressed"
            "RAR" -> "application/vnd.rar"
            "GZIP" -> "application/gzip"
            "XZ" -> "application/x-xz"
            "BZ2" -> "application/x-bzip2"
            "ZSTD" -> "application/zstd"
            "TAR" -> "application/x-tar"
            "ISO" -> "application/x-iso9660-image"
            else -> "application/zip"
        }
        return SniffedHint(
            primaryModes = listOf(BuiltInOpenMode.ARCHIVE),
            badgesByMode = mapOf(BuiltInOpenMode.ARCHIVE to archiveBadge),
            sniffedMime = archiveMime,
        )
    }

    // 3. Images: PNG, JPEG, WebP, GIF, BMP
    val imageBadge = when {
        n >= 8 && b(0) == 0x89 && b(1) == 0x50 && b(2) == 0x4E && b(3) == 0x47 -> "PNG"
        n >= 3 && b(0) == 0xFF && b(1) == 0xD8 && b(2) == 0xFF -> "JPEG"
        n >= 12 && b(0) == 0x52 && b(1) == 0x49 && b(2) == 0x46 && b(3) == 0x46 &&
            b(8) == 0x57 && b(9) == 0x45 && b(10) == 0x42 && b(11) == 0x50 -> "WEBP"
        n >= 6 && b(0) == 0x47 && b(1) == 0x49 && b(2) == 0x46 && b(3) == 0x38 -> "GIF"
        n >= 2 && b(0) == 0x42 && b(1) == 0x4D -> "BMP"
        else -> null
    }
    if (imageBadge != null) {
        val imageMime = when (imageBadge) {
            "PNG" -> "image/png"
            "JPEG" -> "image/jpeg"
            "WEBP" -> "image/webp"
            "GIF" -> "image/gif"
            "BMP" -> "image/bmp"
            else -> "image/*"
        }
        return SniffedHint(
            primaryModes = listOf(BuiltInOpenMode.IMAGE),
            badgesByMode = mapOf(BuiltInOpenMode.IMAGE to imageBadge),
            sniffedMime = imageMime,
        )
    }

    // 4. Audio: MP3 (ID3 / MPEG sync), OGG, FLAC, WAV, M4A (ftyp)
    val audioBadge = when {
        n >= 3 && b(0) == 0x49 && b(1) == 0x44 && b(2) == 0x33 -> "MP3"
        n >= 2 && b(0) == 0xFF && (b(1) and 0xE0) == 0xE0 && (b(1) and 0x06) != 0 -> "MP3"
        n >= 4 && b(0) == 0x4F && b(1) == 0x67 && b(2) == 0x67 && b(3) == 0x53 -> "OGG"
        n >= 4 && b(0) == 0x66 && b(1) == 0x4C && b(2) == 0x61 && b(3) == 0x43 -> "FLAC"
        n >= 12 && b(0) == 0x52 && b(1) == 0x49 && b(2) == 0x46 && b(3) == 0x46 &&
            b(8) == 0x57 && b(9) == 0x41 && b(10) == 0x56 && b(11) == 0x45 -> "WAV"
        n >= 12 && b(4) == 0x66 && b(5) == 0x74 && b(6) == 0x79 && b(7) == 0x70 &&
            (String(buf, 8, 4, Charsets.US_ASCII).startsWith("M4A")) -> "M4A"
        else -> null
    }
    if (audioBadge != null) {
        val audioMime = when (audioBadge) {
            "MP3" -> "audio/mpeg"
            "OGG" -> "audio/ogg"
            "FLAC" -> "audio/flac"
            "WAV" -> "audio/wav"
            "M4A" -> "audio/mp4"
            else -> "audio/*"
        }
        return SniffedHint(
            primaryModes = listOf(BuiltInOpenMode.AUDIO),
            badgesByMode = mapOf(BuiltInOpenMode.AUDIO to audioBadge),
            sniffedMime = audioMime,
        )
    }

    // 5. Android Sparse Image (3A FF 26 ED little-endian ED 26 FF 3A) / ext4 / erofs / f2fs
    val isAndroidSparse = n >= 4 && b(0) == 0x3A && b(1) == 0xFF && b(2) == 0x26 && b(3) == 0xED
    val isExt4 = n >= 1082 && b(1080) == 0x53 && b(1081) == 0xEF
    val isErofs = n >= 1028 && b(1024) == 0xE2 && b(1025) == 0xE1 && b(1026) == 0xF5 && b(1027) == 0xE0
    val isF2fs = n >= 1028 && b(1024) == 0x10 && b(1025) == 0x20 && b(1026) == 0xF5 && b(1027) == 0xF2
    if (isAndroidSparse || isExt4 || isErofs || isF2fs) {
        val badge = when {
            isAndroidSparse -> "SIMG"
            isExt4 -> "EXT4"
            isErofs -> "EROFS"
            else -> "F2FS"
        }
        val lower = displayName.lowercase()
        return if (lower.startsWith("super") || isAndroidSparse) {
            SniffedHint(
                primaryModes = listOf(BuiltInOpenMode.MOUNT_IMAGE, BuiltInOpenMode.SUPER_IMAGE),
                badgesByMode = mapOf(
                    BuiltInOpenMode.MOUNT_IMAGE to badge,
                    BuiltInOpenMode.SUPER_IMAGE to badge,
                ),
            )
        } else {
            SniffedHint(
                primaryModes = listOf(BuiltInOpenMode.MOUNT_IMAGE),
                badgesByMode = mapOf(BuiltInOpenMode.MOUNT_IMAGE to badge),
            )
        }
    }

    // 6. Plain UTF-8 text heuristic (no NUL bytes, low control-byte ratio)
    var controlCount = 0
    for (i in 0 until n) {
        val c = buf[i].toInt() and 0xFF
        if (c == 0) return null
        if (c < 0x09 || (c in 0x0E..0x1F && c != 0x1B)) {
            controlCount++
        }
    }
    if (controlCount * 100 / n <= 3) {
        return SniffedHint(
            primaryModes = listOf(BuiltInOpenMode.TEXT),
            badgesByMode = mapOf(BuiltInOpenMode.TEXT to "TEXT"),
            sniffedMime = "text/plain",
        )
    }

    return null
}

private fun queryCompatibleExternalApps(
    context: Context,
    filePath: String,
    displayName: String,
    iconSizePx: Int,
    sniffedMime: String? = null,
): List<ExternalAppEntry> {
    val pm = context.packageManager
    val selfPkg = context.packageName
    val file = File(filePath)
    val contentUri = if (file.exists() && file.isFile) {
        runCatching {
            FileProvider.getUriForFile(context, FileRepository.FILE_PROVIDER_AUTHORITY, file)
        }.getOrNull()
    } else {
        null
    }
    val primaryMime = FileRepository.resolveMimeType(displayName, false).ifBlank { "application/octet-stream" }
    val concreteSniffed = sniffedMime?.takeIf { it.isNotBlank() && it != "application/octet-stream" && it != "*/*" }
    val mimesToQuery = buildList {
        if (concreteSniffed != null) {
            add(concreteSniffed)
            if (concreteSniffed == "application/vnd.android.package-archive") {
                add("application/zip")
            }
        }
        if (primaryMime != "application/octet-stream" && primaryMime != "*/*") {
            add(primaryMime)
        } else if (concreteSniffed == null) {
            add(primaryMime)
            add("text/plain")
            add("*/*")
        }
    }.distinct()

    val seen = LinkedHashSet<String>()
    val results = ArrayList<ExternalAppEntry>()

    for (mime in mimesToQuery) {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            if (contentUri != null) {
                setDataAndType(contentUri, mime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } else {
                type = mime
            }
        }
        val resolved = queryActivitiesCompat(pm, intent)
        for (ri in resolved) {
            val ai = ri.activityInfo ?: continue
            if (!ai.exported) continue
            if (ai.packageName == selfPkg) continue
            val key = "${ai.packageName}/${ai.name}"
            if (!seen.add(key)) continue
            val label = runCatching { ri.loadLabel(pm).toString() }.getOrDefault(ai.packageName)
            val icon = runCatching {
                drawableToImageBitmap(ri.loadIcon(pm), iconSizePx)
            }.getOrNull()
            results.add(
                ExternalAppEntry(
                    resolveInfo = ri,
                    label = label.ifBlank { ai.packageName },
                    packageName = ai.packageName,
                    icon = icon,
                ),
            )
        }
    }
    return results.sortedBy { it.label.lowercase() }
}

@Suppress("DEPRECATION")
private fun queryActivitiesCompat(pm: PackageManager, intent: Intent): List<ResolveInfo> {
    return runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(
                intent,
                PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()),
            )
        } else {
            pm.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
        }
    }.getOrDefault(emptyList())
}

private fun drawableToImageBitmap(drawable: Drawable, sizePx: Int): ImageBitmap {
    if (drawable is BitmapDrawable && drawable.bitmap != null) {
        val bmp = drawable.bitmap
        if (bmp.width == sizePx && bmp.height == sizePx) {
            return bmp.asImageBitmap()
        }
        return Bitmap.createScaledBitmap(bmp, sizePx, sizePx, true).asImageBitmap()
    }
    val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bmp)
    drawable.setBounds(0, 0, sizePx, sizePx)
    drawable.draw(canvas)
    return bmp.asImageBitmap()
}
