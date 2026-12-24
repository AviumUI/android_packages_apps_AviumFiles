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

package org.avium.files.ui.viewers

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.util.LruCache
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.avium.files.R
import org.avium.files.data.FileItem
import org.avium.files.ui.components.ExpressiveLoadingView
import org.avium.files.ui.theme.ExpressiveShapes
import org.avium.files.ui.theme.formatBytes
import org.avium.files.ui.theme.formatDate
import org.avium.files.ui.theme.formatFullDateTime
import org.avium.files.ui.theme.safeFormatString
import java.io.File
import java.io.FileInputStream
import java.nio.charset.Charset
import java.util.Locale
import kotlin.coroutines.coroutineContext
import kotlin.math.max

private const val MAX_EDITABLE_TEXT_CHARS = 128 * 1024
private const val MAX_DECODE_TEXT_BYTES = 512 * 1024
private val SUPPORTED_ENCODINGS = listOf("UTF-8", "GBK", "UTF-16LE")

private data class ImageExifDetails(
    val width: Int = 0,
    val height: Int = 0,
    val cameraMake: String = "",
    val cameraModel: String = "",
    val dateTaken: String = "",
    val fNumber: String = "",
    val exposureTime: String = "",
    val iso: String = "",
    val focalLength: String = "",
)

private suspend fun decodeSampledImage(path: String, maxDim: Int = 2048): ImageBitmap? {
    return try {
        coroutineContext.ensureActive()
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sampleSize = 1
        while (bounds.outWidth / sampleSize > maxDim || bounds.outHeight / sampleSize > maxDim) {
            sampleSize *= 2
        }

        coroutineContext.ensureActive()
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeFile(path, decodeOpts) ?: return null

        try {
            coroutineContext.ensureActive()
            val orientation = runCatching {
                ExifInterface(path).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL,
                )
            }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

            val matrix = Matrix()
            when (orientation) {
                ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
                ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
                ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
                ExifInterface.ORIENTATION_TRANSPOSE -> {
                    matrix.postRotate(90f)
                    matrix.postScale(-1f, 1f)
                }
                ExifInterface.ORIENTATION_TRANSVERSE -> {
                    matrix.postRotate(270f)
                    matrix.postScale(-1f, 1f)
                }
                else -> return decoded.asImageBitmap()
            }

            coroutineContext.ensureActive()
            val rotated = Bitmap.createBitmap(
                decoded,
                0,
                0,
                decoded.width,
                decoded.height,
                matrix,
                true,
            )
            if (rotated !== decoded) decoded.recycle()
            rotated.asImageBitmap()
        } catch (ce: CancellationException) {
            if (!decoded.isRecycled) decoded.recycle()
            throw ce
        }
    } catch (ce: CancellationException) {
        throw ce
    } catch (_: Throwable) {
        null
    }
}

private suspend fun readImageExifDetails(path: String): ImageExifDetails = withContext(Dispatchers.IO) {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    runCatching { BitmapFactory.decodeFile(path, bounds) }
    var w = bounds.outWidth.coerceAtLeast(0)
    var h = bounds.outHeight.coerceAtLeast(0)

    val exif = runCatching { ExifInterface(path) }.getOrNull()
    val orientation = exif?.getAttributeInt(
        ExifInterface.TAG_ORIENTATION,
        ExifInterface.ORIENTATION_NORMAL,
    ) ?: ExifInterface.ORIENTATION_NORMAL
    if (orientation == ExifInterface.ORIENTATION_ROTATE_90 ||
        orientation == ExifInterface.ORIENTATION_ROTATE_270 ||
        orientation == ExifInterface.ORIENTATION_TRANSPOSE ||
        orientation == ExifInterface.ORIENTATION_TRANSVERSE
    ) {
        val tmp = w
        w = h
        h = tmp
    }

    val rawFocal = exif?.getAttribute(ExifInterface.TAG_FOCAL_LENGTH).orEmpty()
    val formattedFocal = formatExifRational(rawFocal)?.let { "$it mm" } ?: rawFocal

    val rawF = exif?.getAttribute(ExifInterface.TAG_F_NUMBER).orEmpty()
    val formattedF = if (rawF.isNotBlank()) "f/$rawF" else ""

    val rawExposure = exif?.getAttribute(ExifInterface.TAG_EXPOSURE_TIME).orEmpty()
    val formattedExposure = formatExposureTime(rawExposure)

    val iso = exif?.getAttribute("ISOSpeedRatings").orEmpty()
        .ifBlank { exif?.getAttribute("ISOSpeedRatings").orEmpty() }

    ImageExifDetails(
        width = w,
        height = h,
        cameraMake = exif?.getAttribute(ExifInterface.TAG_MAKE).orEmpty().trim(),
        cameraModel = exif?.getAttribute(ExifInterface.TAG_MODEL).orEmpty().trim(),
        dateTaken = exif?.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL).orEmpty()
            .ifBlank { exif?.getAttribute(ExifInterface.TAG_DATETIME).orEmpty() }
            .trim(),
        fNumber = formattedF,
        exposureTime = formattedExposure,
        iso = if (iso.isNotBlank()) "ISO $iso" else "",
        focalLength = formattedFocal,
    )
}

private fun formatExifRational(raw: String): String? {
    if (raw.isBlank()) return null
    val slash = raw.indexOf('/')
    if (slash <= 0 || slash == raw.lastIndex) return raw
    val num = raw.substring(0, slash).toDoubleOrNull() ?: return raw
    val den = raw.substring(slash + 1).toDoubleOrNull() ?: return raw
    if (den == 0.0) return raw
    val value = num / den
    return if (value == value.toLong().toDouble()) {
        value.toLong().toString()
    } else {
        String.format(Locale.US, "%.1f", value)
    }
}

private fun formatExposureTime(raw: String): String {
    if (raw.isBlank()) return ""
    val value = raw.toDoubleOrNull() ?: return "${raw}s"
    return when {
        value <= 0.0 -> ""
        value >= 1.0 -> String.format(Locale.US, "%.1fs", value)
        else -> {
            val denom = (1.0 / value).toInt().coerceAtLeast(1)
            "1/${denom}s"
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ImageViewerDialog(
    images: List<FileItem>,
    initialIndex: Int,
    onShare: (FileItem) -> Unit,
    onOpenWith: (FileItem) -> Unit,
    onDismiss: () -> Unit,
    resolveReadablePath: suspend (String) -> String = { it },
    onDelete: ((FileItem) -> Unit)? = null,
) {
    if (images.isEmpty()) return
    val safeInitial = initialIndex.coerceIn(0, images.lastIndex)
    val pagerState = rememberPagerState(initialPage = safeInitial, pageCount = { images.size })
    var showChrome by remember { mutableStateOf(true) }
    var currentPageZoomed by remember { mutableStateOf(false) }
    var rotationByPath by remember(images) { mutableStateOf<Map<String, Float>>(emptyMap()) }
    var showInfoDialog by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }

    val imageCache = remember { LruCache<String, ImageBitmap>(3) }
    DisposableEffect(Unit) {
        onDispose {
            imageCache.evictAll()
        }
    }

    LaunchedEffect(pagerState.currentPage) {
        currentPageZoomed = false
    }

    val activeItem = images[pagerState.currentPage.coerceIn(0, images.lastIndex)]

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xFF0A0B0E)),
        ) {
            HorizontalPager(
                state = pagerState,
                userScrollEnabled = !currentPageZoomed,
                modifier = Modifier.fillMaxSize(),
            ) { page ->
                val imageItem = images[page]
                val pageRotation = rotationByPath[imageItem.path] ?: 0f
                ZoomableImagePage(
                    item = imageItem,
                    rotationDegrees = pageRotation,
                    imageCache = imageCache,
                    resolveReadablePath = resolveReadablePath,
                    onTap = { showChrome = !showChrome },
                    onZoomChanged = { isZoomed ->
                        if (page == pagerState.currentPage) {
                            currentPageZoomed = isZoomed
                        }
                    },
                )
            }

            // Top Chrome Bar
            AnimatedVisibility(
                visible = showChrome,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier.align(Alignment.TopCenter),
            ) {
                Surface(
                    color = Color.Black.copy(alpha = 0.62f),
                    contentColor = Color.White,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .statusBarsPadding()
                            .padding(horizontal = 6.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconButton(onClick = onDismiss) {
                            Icon(
                                painter = painterResource(R.drawable.ic_arrow_back),
                                contentDescription = stringResource(R.string.action_close),
                                tint = Color.White,
                            )
                        }
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .padding(horizontal = 6.dp),
                        ) {
                            Text(
                                text = activeItem.name,
                                style = MaterialTheme.typography.titleMedium,
                                color = Color.White,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = "${pagerState.currentPage + 1} / ${images.size}",
                                style = MaterialTheme.typography.labelSmall,
                                color = Color.White.copy(alpha = 0.74f),
                            )
                        }
                        IconButton(
                            onClick = {
                                val next = ((rotationByPath[activeItem.path] ?: 0f) + 90f) % 360f
                                rotationByPath = rotationByPath + (activeItem.path to next)
                            },
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_refresh),
                                contentDescription = stringResource(R.string.image_rotate),
                                tint = Color.White,
                            )
                        }
                        IconButton(onClick = { showInfoDialog = true }) {
                            Icon(
                                painter = painterResource(R.drawable.ic_info),
                                contentDescription = stringResource(R.string.image_info_title),
                                tint = Color.White,
                            )
                        }
                        IconButton(onClick = { onShare(activeItem) }) {
                            Icon(
                                painter = painterResource(R.drawable.ic_share),
                                contentDescription = stringResource(R.string.action_share),
                                tint = Color.White,
                            )
                        }
                        IconButton(onClick = { onOpenWith(activeItem) }) {
                            Icon(
                                painter = painterResource(R.drawable.ic_open_in_new),
                                contentDescription = stringResource(R.string.action_open_with),
                                tint = Color.White,
                            )
                        }
                        if (onDelete != null && activeItem.canWrite) {
                            IconButton(onClick = { showDeleteConfirm = true }) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_delete),
                                    contentDescription = stringResource(R.string.action_delete),
                                    tint = Color.White,
                                )
                            }
                        }
                    }
                }
            }

            // Bottom Metadata Pill
            AnimatedVisibility(
                visible = showChrome,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(bottom = 20.dp),
            ) {
                Surface(
                    shape = ExpressiveShapes.PillShape,
                    color = Color.Black.copy(alpha = 0.65f),
                    contentColor = Color.White,
                ) {
                    Text(
                        text = "${formatBytes(activeItem.sizeBytes)} · ${formatDate(activeItem.lastModifiedMillis)}",
                        style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                }
            }
        }
    }

    if (showInfoDialog) {
        ImageExifInfoDialog(
            item = activeItem,
            resolveReadablePath = resolveReadablePath,
            onDismiss = { showInfoDialog = false },
        )
    }

    if (showDeleteConfirm && onDelete != null) {
        val deleteMessage = safeFormatString(
            resId = R.string.dialog_delete_message,
            fallback = "Delete \"${activeItem.name}\" permanently?",
            1,
        )
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            shape = ExpressiveShapes.DialogShape,
            title = { Text(stringResource(R.string.dialog_delete_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(deleteMessage)
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    ) {
                        Text(
                            text = activeItem.name,
                            style = MaterialTheme.typography.labelLarge,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        showDeleteConfirm = false
                        onDelete(activeItem)
                        if (images.size <= 1) {
                            onDismiss()
                        }
                    },
                    shape = ExpressiveShapes.PillShape,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                ) {
                    Text(stringResource(R.string.action_delete))
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
}

@Composable
private fun ImageExifInfoDialog(
    item: FileItem,
    resolveReadablePath: suspend (String) -> String,
    onDismiss: () -> Unit,
) {
    var details by remember(item.path) { mutableStateOf<ImageExifDetails?>(null) }

    LaunchedEffect(item.path) {
        val readable = runCatching { resolveReadablePath(item.path) }.getOrDefault(item.path)
        details = readImageExifDetails(readable)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = ExpressiveShapes.DialogShape,
        title = { Text(stringResource(R.string.image_info_title)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ExifInfoRow(label = stringResource(R.string.prop_path), value = item.path, mono = true)
                ExifInfoRow(
                    label = stringResource(R.string.prop_size),
                    value = "${formatBytes(item.sizeBytes)} (${item.sizeBytes} B)",
                )
                ExifInfoRow(
                    label = stringResource(R.string.prop_modified),
                    value = formatFullDateTime(item.lastModifiedMillis),
                )
                val info = details
                if (info != null) {
                    if (info.width > 0 && info.height > 0) {
                        ExifInfoRow(label = "Dimensions", value = "${info.width} × ${info.height} px")
                    }
                    val camera = listOf(info.cameraMake, info.cameraModel)
                        .filter { it.isNotBlank() }
                        .distinct()
                        .joinToString(" ")
                    if (camera.isNotBlank()) {
                        ExifInfoRow(label = "Camera", value = camera)
                    }
                    if (info.dateTaken.isNotBlank()) {
                        ExifInfoRow(label = "EXIF Date", value = info.dateTaken)
                    }
                    val shotMeta = listOf(info.fNumber, info.exposureTime, info.iso, info.focalLength)
                        .filter { it.isNotBlank() }
                        .joinToString(" · ")
                    if (shotMeta.isNotBlank()) {
                        ExifInfoRow(label = "EXIF", value = shotMeta, mono = true)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_close))
            }
        },
    )
}

@Composable
private fun ExifInfoRow(
    label: String,
    value: String,
    mono: Boolean = false,
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = value,
                style = if (mono) {
                    MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
                } else {
                    MaterialTheme.typography.bodySmall
                },
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ZoomableImagePage(
    item: FileItem,
    rotationDegrees: Float,
    imageCache: LruCache<String, ImageBitmap>,
    resolveReadablePath: suspend (String) -> String,
    onTap: () -> Unit,
    onZoomChanged: (Boolean) -> Unit,
) {
    val cacheKey = "${item.path}:${item.lastModifiedMillis}"
    val cachedBitmap = remember(cacheKey) { imageCache.get(cacheKey) }
    val bitmapState by produceState<Pair<Boolean, ImageBitmap?>>(
        initialValue = if (cachedBitmap != null) false to cachedBitmap else true to null,
        key1 = cacheKey,
    ) {
        val hit = imageCache.get(cacheKey)
        if (hit != null) {
            value = false to hit
            return@produceState
        }
        value = true to null
        val loaded = withContext(Dispatchers.IO) {
            coroutineContext.ensureActive()
            val readable = resolveReadablePath(item.path)
            decodeSampledImage(readable)
        }
        if (loaded != null) {
            imageCache.put(cacheKey, loaded)
        }
        value = false to loaded
    }

    var scale by remember(item.path) { mutableFloatStateOf(1f) }
    var offset by remember(item.path) { mutableStateOf(Offset.Zero) }
    val animatedRotation by animateFloatAsState(
        targetValue = rotationDegrees,
        label = "imageRotationZ",
    )
    val latestOnZoomChanged by rememberUpdatedState(onZoomChanged)

    LaunchedEffect(item.path) {
        snapshotFlow { scale > 1.02f }
            .distinctUntilChanged()
            .collect { latestOnZoomChanged(it) }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(item.path) {
                detectTapGestures(
                    onTap = { onTap() },
                    onDoubleTap = { tapOffset ->
                        if (scale > 1.05f) {
                            scale = 1f
                            offset = Offset.Zero
                        } else {
                            val targetScale = 2.6f
                            val center = Offset(size.width / 2f, size.height / 2f)
                            val delta = center - tapOffset
                            val maxOffsetX = (size.width * (targetScale - 1f)) / 2f
                            val maxOffsetY = (size.height * (targetScale - 1f)) / 2f
                            scale = targetScale
                            offset = Offset(
                                x = (delta.x * (targetScale - 1f)).coerceIn(-maxOffsetX, maxOffsetX),
                                y = (delta.y * (targetScale - 1f)).coerceIn(-maxOffsetY, maxOffsetY),
                            )
                        }
                    },
                )
            }
            .pointerInput(item.path) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    do {
                        val event = awaitPointerEvent()
                        val pointerCount = event.changes.count { it.pressed }
                        if (pointerCount > 1 || scale > 1.02f) {
                            val zoomChange = event.calculateZoom()
                            val panChange = event.calculatePan()
                            val nextScale = (scale * zoomChange).coerceIn(1f, 5f)
                            scale = nextScale
                            if (nextScale <= 1.02f) {
                                offset = Offset.Zero
                            } else {
                                val maxOffsetX = (size.width * (nextScale - 1f)) / 2f
                                val maxOffsetY = (size.height * (nextScale - 1f)) / 2f
                                offset = Offset(
                                    x = (offset.x + panChange.x).coerceIn(-maxOffsetX, maxOffsetX),
                                    y = (offset.y + panChange.y).coerceIn(-maxOffsetY, maxOffsetY),
                                )
                            }
                            if (pointerCount > 1 || nextScale > 1.02f) {
                                event.changes.forEach { it.consume() }
                            }
                        }
                    } while (event.changes.any { it.pressed })
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        val (loading, bitmap) = bitmapState
        val resolvedBitmap = cachedBitmap ?: bitmap
        when {
            resolvedBitmap != null -> {
                Image(
                    bitmap = resolvedBitmap,
                    contentDescription = item.name,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            scaleX = scale
                            scaleY = scale
                            translationX = offset.x
                            translationY = offset.y
                            rotationZ = animatedRotation
                        },
                )
            }
            loading -> ContainedLoadingIndicator()
            else -> {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_image),
                        contentDescription = null,
                        tint = Color.White.copy(alpha = 0.5f),
                        modifier = Modifier.size(48.dp),
                    )
                    Text(
                        text = item.name,
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color.White.copy(alpha = 0.7f),
                    )
                }
            }
        }
    }
}

private suspend fun readLocalTextWithCharset(
    path: String,
    charsetName: String,
    maxBytes: Int = MAX_DECODE_TEXT_BYTES,
): Pair<String, Boolean>? = withContext(Dispatchers.IO) {
    val file = File(path)
    if (!file.exists() || !file.isFile || !file.canRead()) return@withContext null
    val fileLen = file.length()
    val truncated = fileLen > maxBytes.toLong()
    val toRead = if (truncated) maxBytes else fileLen.toInt().coerceAtLeast(0)
    val bytes = ByteArray(toRead)
    var readTotal = 0
    FileInputStream(file).use { input ->
        while (readTotal < toRead) {
            val n = input.read(bytes, readTotal, toRead - readTotal)
            if (n <= 0) break
            readTotal += n
        }
    }
    val charset = runCatching { Charset.forName(charsetName) }.getOrDefault(Charsets.UTF_8)
    val decoded = String(bytes, 0, readTotal, charset).removePrefix("\uFEFF")
    decoded to truncated
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TextEditorDialog(
    item: FileItem,
    loadText: suspend (String) -> Result<Pair<String, Boolean>>,
    saveText: suspend (String, String) -> Result<Unit>,
    onSaved: () -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val savedMsg = stringResource(R.string.viewer_text_saved)
    val fallbackError = safeFormatString(R.string.msg_error, "Error", "Unknown error")
    val editLabel = stringResource(R.string.editor_edit)
    val editingLabel = stringResource(R.string.editor_editing)
    val readonlyLabel = stringResource(R.string.editor_readonly)

    var loading by remember(item.path) { mutableStateOf(true) }
    var loadError by remember(item.path) { mutableStateOf<String?>(null) }
    var textContent by remember(item.path) { mutableStateOf("") }
    var lines by remember(item.path) { mutableStateOf<List<String>>(emptyList()) }
    var lineCount by remember(item.path) { mutableIntStateOf(0) }
    var truncated by remember(item.path) { mutableStateOf(false) }
    var isEditing by remember(item.path) { mutableStateOf(false) }
    var isDirty by remember(item.path) { mutableStateOf(false) }
    var saving by remember(item.path) { mutableStateOf(false) }
    var showUnsavedDialog by remember(item.path) { mutableStateOf(false) }

    var showSearchBar by remember(item.path) { mutableStateOf(false) }
    var searchQuery by remember(item.path) { mutableStateOf("") }
    var activeMatchIdx by remember(item.path) { mutableIntStateOf(0) }
    var wordWrap by remember(item.path) { mutableStateOf(true) }
    var selectedEncoding by remember(item.path) { mutableStateOf("UTF-8") }
    var encodingMenuOpen by remember { mutableStateOf(false) }

    val lazyListState = rememberLazyListState()
    val canEdit = item.canWrite && !truncated && textContent.length <= MAX_EDITABLE_TEXT_CHARS

    val matchLineIndices = remember(lines, searchQuery) {
        val q = searchQuery.trim()
        if (q.isEmpty()) {
            emptyList()
        } else {
            buildList {
                lines.forEachIndexed { idx, line ->
                    if (line.contains(q, ignoreCase = true)) {
                        add(idx)
                    }
                }
            }
        }
    }

    LaunchedEffect(matchLineIndices) {
        activeMatchIdx = 0
        val firstMatch = matchLineIndices.firstOrNull()
        if (firstMatch != null && !isEditing) {
            lazyListState.animateScrollToItem(firstMatch)
        }
    }

    LaunchedEffect(item.path, selectedEncoding) {
        loading = true
        loadError = null
        isEditing = false
        isDirty = false
        val result: Result<Pair<String, Boolean>> = if (selectedEncoding == "UTF-8") {
            loadText(item.path)
        } else {
            val localDecoded = runCatching {
                readLocalTextWithCharset(item.path, selectedEncoding)
            }.getOrNull()
            if (localDecoded != null) {
                Result.success(localDecoded)
            } else {
                loadText(item.path)
            }
        }
        result.fold(
            onSuccess = { (content, isTruncated) ->
                val splitLines = withContext(Dispatchers.Default) {
                    if (content.isEmpty()) emptyList() else content.split('\n')
                }
                textContent = content
                lines = splitLines
                lineCount = splitLines.size
                truncated = isTruncated
            },
            onFailure = { err ->
                loadError = err.message ?: fallbackError
            },
        )
        loading = false
    }

    fun requestClose() {
        if (isDirty) {
            showUnsavedDialog = true
        } else {
            onDismiss()
        }
    }

    fun performSave(closeAfter: Boolean = false) {
        if (saving || !isDirty) return
        saving = true
        val contentToSave = textContent
        scope.launch {
            val res = saveText(item.path, contentToSave)
            saving = false
            res.fold(
                onSuccess = {
                    isDirty = false
                    val updatedLines = withContext(Dispatchers.Default) {
                        if (contentToSave.isEmpty()) emptyList() else contentToSave.split('\n')
                    }
                    lines = updatedLines
                    lineCount = updatedLines.size
                    onSaved()
                    if (closeAfter) {
                        showUnsavedDialog = false
                        onDismiss()
                    } else {
                        snackbarHostState.showSnackbar(savedMsg)
                    }
                },
                onFailure = { e ->
                    showUnsavedDialog = false
                    snackbarHostState.showSnackbar(e.message ?: fallbackError)
                },
            )
        }
    }

    Dialog(
        onDismissRequest = { requestClose() },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = MaterialTheme.colorScheme.surface,
            snackbarHost = { SnackbarHost(snackbarHostState) },
            topBar = {
                TopAppBar(
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    ),
                    navigationIcon = {
                        IconButton(onClick = { requestClose() }) {
                            Icon(
                                painter = painterResource(R.drawable.ic_close),
                                contentDescription = stringResource(R.string.action_close),
                            )
                        }
                    },
                    title = {
                        Column {
                            Text(
                                text = item.name,
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = buildString {
                                    append(formatBytes(item.sizeBytes))
                                    when {
                                        isDirty -> append(" · $editingLabel *")
                                        isEditing -> append(" · $editingLabel")
                                        truncated || !canEdit -> append(" · $readonlyLabel")
                                    }
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = if (isDirty || isEditing) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                        }
                    },
                    actions = {
                        if (!loading && loadError == null) {
                            IconButton(
                                onClick = {
                                    showSearchBar = !showSearchBar
                                    if (showSearchBar && isEditing) {
                                        val snapshot = textContent
                                        scope.launch {
                                            val updatedLines = withContext(Dispatchers.Default) {
                                                if (snapshot.isEmpty()) emptyList() else snapshot.split('\n')
                                            }
                                            lines = updatedLines
                                            lineCount = updatedLines.size
                                        }
                                    }
                                    if (!showSearchBar) {
                                        searchQuery = ""
                                    }
                                },
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_search),
                                    contentDescription = stringResource(R.string.editor_find_hint),
                                    tint = if (showSearchBar) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                )
                            }
                            if (canEdit || isEditing) {
                                if (!isEditing && !isDirty) {
                                    FilledTonalButton(
                                        onClick = { isEditing = true },
                                        shape = ExpressiveShapes.PillShape,
                                        modifier = Modifier.padding(end = 8.dp),
                                    ) {
                                        Icon(
                                            painter = painterResource(R.drawable.ic_rename),
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp),
                                        )
                                        Spacer(Modifier.width(6.dp))
                                        Text(editLabel)
                                    }
                                } else {
                                    IconButton(
                                        onClick = {
                                            if (isEditing) {
                                                isEditing = false
                                                val snapshot = textContent
                                                scope.launch {
                                                    val updatedLines = withContext(Dispatchers.Default) {
                                                        if (snapshot.isEmpty()) emptyList() else snapshot.split('\n')
                                                    }
                                                    lines = updatedLines
                                                    lineCount = updatedLines.size
                                                }
                                            } else if (canEdit) {
                                                isEditing = true
                                            }
                                        },
                                    ) {
                                        Icon(
                                            painter = painterResource(
                                                if (isEditing) R.drawable.ic_visibility else R.drawable.ic_rename,
                                            ),
                                            contentDescription = if (isEditing) readonlyLabel else editLabel,
                                            tint = if (isEditing) {
                                                MaterialTheme.colorScheme.primary
                                            } else {
                                                MaterialTheme.colorScheme.onSurfaceVariant
                                            },
                                        )
                                    }
                                }
                            }
                            if ((isEditing || isDirty) && !truncated && item.canWrite) {
                                FilledTonalButton(
                                    onClick = { performSave(closeAfter = false) },
                                    enabled = isDirty && !saving,
                                    shape = ExpressiveShapes.PillShape,
                                    modifier = Modifier.padding(end = 8.dp),
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_save),
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Spacer(Modifier.width(6.dp))
                                    Text(stringResource(R.string.action_save))
                                }
                            }
                        }
                    },
                )
            },
        ) { innerPadding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .navigationBarsPadding(),
            ) {
                // Compact Find-in-File bar
                AnimatedVisibility(visible = showSearchBar && !loading && loadError == null) {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        shape = RoundedCornerShape(16.dp),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            OutlinedTextField(
                                value = searchQuery,
                                onValueChange = { searchQuery = it },
                                placeholder = {
                                    Text(
                                        text = stringResource(R.string.editor_find_hint),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                },
                                singleLine = true,
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.weight(1f),
                            )
                            if (searchQuery.isNotBlank()) {
                                val countLabel = if (matchLineIndices.isEmpty()) {
                                    "0/0"
                                } else {
                                    "${activeMatchIdx + 1}/${matchLineIndices.size}"
                                }
                                Text(
                                    text = countLabel,
                                    style = MaterialTheme.typography.labelMedium.copy(
                                        fontFamily = FontFamily.Monospace,
                                    ),
                                    color = if (matchLineIndices.isEmpty()) {
                                        MaterialTheme.colorScheme.error
                                    } else {
                                        MaterialTheme.colorScheme.primary
                                    },
                                )
                                IconButton(
                                    enabled = matchLineIndices.isNotEmpty(),
                                    onClick = {
                                        if (matchLineIndices.isNotEmpty()) {
                                            val prev = if (activeMatchIdx <= 0) matchLineIndices.lastIndex else activeMatchIdx - 1
                                            activeMatchIdx = prev
                                            if (isEditing) isEditing = false
                                            scope.launch {
                                                lazyListState.animateScrollToItem(matchLineIndices[prev])
                                            }
                                        }
                                    },
                                    modifier = Modifier.size(34.dp),
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_chevron_right),
                                        contentDescription = null,
                                        modifier = Modifier
                                            .size(18.dp)
                                            .rotate(-90f),
                                    )
                                }
                                IconButton(
                                    enabled = matchLineIndices.isNotEmpty(),
                                    onClick = {
                                        if (matchLineIndices.isNotEmpty()) {
                                            val next = (activeMatchIdx + 1) % matchLineIndices.size
                                            activeMatchIdx = next
                                            if (isEditing) isEditing = false
                                            scope.launch {
                                                lazyListState.animateScrollToItem(matchLineIndices[next])
                                            }
                                        }
                                    },
                                    modifier = Modifier.size(34.dp),
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_chevron_right),
                                        contentDescription = null,
                                        modifier = Modifier
                                            .size(18.dp)
                                            .rotate(90f),
                                    )
                                }
                            }
                            IconButton(
                                onClick = {
                                    searchQuery = ""
                                    showSearchBar = false
                                },
                                modifier = Modifier.size(34.dp),
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_close),
                                    contentDescription = stringResource(R.string.action_close),
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    }
                }

                // Compact Editor Options Strip: Word-Wrap + Encoding Selector
                if (!loading && loadError == null) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FilterChip(
                            selected = wordWrap,
                            onClick = { wordWrap = !wordWrap },
                            shape = ExpressiveShapes.PillShape,
                            label = {
                                Text(
                                    text = stringResource(R.string.editor_word_wrap),
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            },
                        )
                        Box {
                            FilterChip(
                                selected = selectedEncoding != "UTF-8",
                                onClick = { encodingMenuOpen = true },
                                shape = ExpressiveShapes.PillShape,
                                label = {
                                    Text(
                                        text = "${stringResource(R.string.editor_encoding)}: $selectedEncoding",
                                        style = MaterialTheme.typography.labelMedium,
                                    )
                                },
                            )
                            DropdownMenu(
                                expanded = encodingMenuOpen,
                                onDismissRequest = { encodingMenuOpen = false },
                            ) {
                                SUPPORTED_ENCODINGS.forEach { enc ->
                                    DropdownMenuItem(
                                        text = {
                                            Text(
                                                text = enc,
                                                fontWeight = if (enc == selectedEncoding) FontWeight.Bold else FontWeight.Normal,
                                            )
                                        },
                                        onClick = {
                                            encodingMenuOpen = false
                                            if (enc != selectedEncoding) {
                                                selectedEncoding = enc
                                            }
                                        },
                                    )
                                }
                            }
                        }
                    }
                }

                if (truncated && !loading && loadError == null) {
                    Surface(
                        color = MaterialTheme.colorScheme.tertiaryContainer,
                        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 6.dp),
                        shape = RoundedCornerShape(16.dp),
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
                                text = stringResource(R.string.viewer_text_truncated),
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                    }
                }

                when {
                    loading -> ExpressiveLoadingView()
                    loadError != null -> {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(24.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Surface(
                                shape = ExpressiveShapes.TileShape,
                                color = MaterialTheme.colorScheme.errorContainer,
                            ) {
                                Text(
                                    text = loadError ?: fallbackError,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                    modifier = Modifier.padding(18.dp),
                                )
                            }
                        }
                    }
                    else -> {
                        val onSurfaceColor = MaterialTheme.colorScheme.onSurface
                        val onSurfaceVariantColor = MaterialTheme.colorScheme.onSurfaceVariant
                        val matchBg = MaterialTheme.colorScheme.tertiaryContainer
                        val matchFg = MaterialTheme.colorScheme.onTertiaryContainer
                        val activeLineBg = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                        val matchLineBg = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.28f)
                        val monoStyle = remember(onSurfaceColor) {
                            TextStyle(
                                fontFamily = FontFamily.Monospace,
                                fontSize = 13.sp,
                                lineHeight = 20.sp,
                                color = onSurfaceColor,
                            )
                        }

                        Surface(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                            shape = RoundedCornerShape(20.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerLowest,
                        ) {
                            if (isEditing) {
                                val vScroll = rememberScrollState()
                                val hScroll = rememberScrollState()
                                val editModifier = if (wordWrap) {
                                    Modifier
                                        .fillMaxSize()
                                        .verticalScroll(vScroll)
                                        .padding(16.dp)
                                } else {
                                    Modifier
                                        .fillMaxSize()
                                        .verticalScroll(vScroll)
                                        .horizontalScroll(hScroll)
                                        .padding(16.dp)
                                }
                                BasicTextField(
                                    value = textContent,
                                    onValueChange = { updated ->
                                        textContent = updated
                                        if (!isDirty) isDirty = true
                                    },
                                    textStyle = monoStyle,
                                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                    modifier = editModifier,
                                )
                            } else {
                                val gutterStyle = remember(onSurfaceVariantColor) {
                                    TextStyle(
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 11.sp,
                                        lineHeight = 20.sp,
                                        color = onSurfaceVariantColor.copy(alpha = 0.65f),
                                        textAlign = TextAlign.End,
                                    )
                                }
                                val gutterWidth = remember(lines.size) {
                                    val digits = max(2, lines.size.toString().length)
                                    (digits * 8 + 14).dp
                                }
                                val activeMatchedLine = matchLineIndices.getOrNull(activeMatchIdx)
                                val trimmedQuery = searchQuery.trim()

                                LazyColumn(
                                    state = lazyListState,
                                    modifier = Modifier.fillMaxSize(),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 14.dp),
                                ) {
                                    itemsIndexed(
                                        items = lines,
                                        key = { index, _ -> index },
                                        contentType = { _, _ -> "line" },
                                    ) { index, line ->
                                        val isMatched = trimmedQuery.isNotEmpty() && line.contains(trimmedQuery, ignoreCase = true)
                                        val isActiveLine = activeMatchedLine == index
                                        val rowBg = when {
                                            isActiveLine -> activeLineBg
                                            isMatched -> matchLineBg
                                            else -> Color.Transparent
                                        }
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .background(rowBg, RoundedCornerShape(4.dp)),
                                            verticalAlignment = Alignment.Top,
                                        ) {
                                            Text(
                                                text = "${index + 1}",
                                                style = gutterStyle,
                                                maxLines = 1,
                                                modifier = Modifier
                                                    .width(gutterWidth)
                                                    .padding(end = 10.dp),
                                            )
                                            val textModifier = if (wordWrap) {
                                                Modifier.weight(1f)
                                            } else {
                                                Modifier
                                                    .weight(1f)
                                                    .horizontalScroll(rememberScrollState())
                                            }
                                            if (isMatched) {
                                                val highlighted = remember(line, trimmedQuery, matchBg, matchFg) {
                                                    buildHighlightedLine(line, trimmedQuery, matchBg, matchFg)
                                                }
                                                Text(
                                                    text = highlighted,
                                                    style = monoStyle,
                                                    softWrap = wordWrap,
                                                    modifier = textModifier,
                                                )
                                            } else {
                                                Text(
                                                    text = line,
                                                    style = monoStyle,
                                                    softWrap = wordWrap,
                                                    modifier = textModifier,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        // Localized status bar
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 20.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            val effectiveLines = if (isEditing && isDirty) {
                                textContent.count { it == '\n' } + if (textContent.isEmpty()) 0 else 1
                            } else {
                                lineCount
                            }
                            Text(
                                text = safeFormatString(
                                    resId = R.string.editor_stats,
                                    fallback = "$effectiveLines · ${textContent.length}",
                                    effectiveLines,
                                    textContent.length,
                                ),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = if (isEditing) editingLabel else readonlyLabel,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }
            }
        }
    }

    if (showUnsavedDialog) {
        AlertDialog(
            onDismissRequest = { showUnsavedDialog = false },
            shape = ExpressiveShapes.DialogShape,
            title = { Text(stringResource(R.string.editor_unsaved_title)) },
            text = { Text(stringResource(R.string.editor_unsaved_message)) },
            confirmButton = {
                Button(
                    onClick = { performSave(closeAfter = true) },
                    enabled = !saving,
                    shape = ExpressiveShapes.PillShape,
                ) {
                    Text(stringResource(R.string.action_save))
                }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(
                        onClick = {
                            showUnsavedDialog = false
                            onDismiss()
                        },
                        colors = ButtonDefaults.textButtonColors(
                            contentColor = MaterialTheme.colorScheme.error,
                        ),
                    ) {
                        Text(stringResource(R.string.editor_discard))
                    }
                    TextButton(onClick = { showUnsavedDialog = false }) {
                        Text(stringResource(R.string.action_cancel))
                    }
                }
            },
        )
    }
}

private fun buildHighlightedLine(
    line: String,
    query: String,
    highlightBg: Color,
    highlightFg: Color,
) = buildAnnotatedString {
    append(line)
    if (query.isEmpty()) return@buildAnnotatedString
    var start = 0
    while (start < line.length) {
        val idx = line.indexOf(query, startIndex = start, ignoreCase = true)
        if (idx < 0) break
        addStyle(
            style = SpanStyle(
                background = highlightBg,
                color = highlightFg,
                fontWeight = FontWeight.SemiBold,
            ),
            start = idx,
            end = idx + query.length,
        )
        start = idx + query.length
    }
}
