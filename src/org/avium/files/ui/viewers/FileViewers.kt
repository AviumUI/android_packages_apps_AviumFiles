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
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import androidx.compose.ui.draw.clip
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
import androidx.compose.ui.text.TextStyle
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
import org.avium.files.data.ZipEntryItem
import org.avium.files.ui.components.ExpressiveLoadingView
import org.avium.files.ui.theme.CategoryPalette
import org.avium.files.ui.theme.ExpressiveShapes
import org.avium.files.ui.theme.LocalAviumDarkTheme
import org.avium.files.ui.theme.formatBytes
import org.avium.files.ui.theme.formatDate
import org.avium.files.ui.theme.groupedItemShape
import org.avium.files.ui.theme.safeFormatString
import kotlin.coroutines.coroutineContext
import kotlin.math.max
import kotlin.math.roundToInt

private const val MAX_EDITABLE_TEXT_CHARS = 128 * 1024
private val ZipEntryIconShape = RoundedCornerShape(12.dp)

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

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ImageViewerDialog(
    images: List<FileItem>,
    initialIndex: Int,
    onShare: (FileItem) -> Unit,
    onOpenWith: (FileItem) -> Unit,
    onDismiss: () -> Unit,
    resolveReadablePath: suspend (String) -> String = { it },
) {
    if (images.isEmpty()) return
    val safeInitial = initialIndex.coerceIn(0, images.lastIndex)
    val pagerState = rememberPagerState(initialPage = safeInitial, pageCount = { images.size })
    var showChrome by remember { mutableStateOf(true) }
    var currentPageZoomed by remember { mutableStateOf(false) }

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
                ZoomableImagePage(
                    item = imageItem,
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
                            .padding(horizontal = 8.dp, vertical = 10.dp),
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
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ZoomableImagePage(
    item: FileItem,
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
                    onDoubleTap = {
                        if (scale > 1.05f) {
                            scale = 1f
                            offset = Offset.Zero
                        } else {
                            scale = 2.6f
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

    var loading by remember(item.path) { mutableStateOf(true) }
    var loadError by remember(item.path) { mutableStateOf<String?>(null) }
    var textContent by remember(item.path) { mutableStateOf("") }
    var lines by remember(item.path) { mutableStateOf<List<String>>(emptyList()) }
    var lineCount by remember(item.path) { mutableIntStateOf(0) }
    var truncated by remember(item.path) { mutableStateOf(false) }
    var isEditing by remember(item.path) { mutableStateOf(false) }
    var isDirty by remember(item.path) { mutableStateOf(false) }
    var saving by remember(item.path) { mutableStateOf(false) }

    val canEdit = !truncated && textContent.length <= MAX_EDITABLE_TEXT_CHARS

    LaunchedEffect(item.path) {
        loading = true
        loadError = null
        isEditing = false
        isDirty = false
        val result = loadText(item.path)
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

    Dialog(
        onDismissRequest = onDismiss,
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
                        IconButton(onClick = onDismiss) {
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
                                    if (isDirty) append(" · Edited")
                                    else if (isEditing) append(" · Editing")
                                    else if (truncated || !canEdit) append(" · Read-only")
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
                                        Text("Edit")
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
                                            contentDescription = null,
                                            tint = if (isEditing) {
                                                MaterialTheme.colorScheme.primary
                                            } else {
                                                MaterialTheme.colorScheme.onSurfaceVariant
                                            },
                                        )
                                    }
                                }
                            }
                            if ((isEditing || isDirty) && !truncated) {
                                FilledTonalButton(
                                    onClick = {
                                        if (!saving && isDirty) {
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
                                                        snackbarHostState.showSnackbar(savedMsg)
                                                    },
                                                    onFailure = { e ->
                                                        snackbarHostState.showSnackbar(e.message ?: fallbackError)
                                                    },
                                                )
                                            }
                                        }
                                    },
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
                if (truncated && !loading && loadError == null) {
                    Surface(
                        color = MaterialTheme.colorScheme.tertiaryContainer,
                        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 8.dp),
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
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            shape = RoundedCornerShape(20.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerLowest,
                        ) {
                            if (isEditing) {
                                val vScroll = rememberScrollState()
                                BasicTextField(
                                    value = textContent,
                                    onValueChange = { updated ->
                                        textContent = updated
                                        if (!isDirty) isDirty = true
                                    },
                                    textStyle = monoStyle,
                                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .verticalScroll(vScroll)
                                        .padding(16.dp),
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
                                LazyColumn(
                                    modifier = Modifier.fillMaxSize(),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 14.dp),
                                ) {
                                    itemsIndexed(
                                        items = lines,
                                        key = { index, _ -> index },
                                        contentType = { _, _ -> "line" },
                                    ) { index, line ->
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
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
                                            Text(
                                                text = line,
                                                style = monoStyle,
                                                modifier = Modifier.weight(1f),
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        // Compact status bar (zero per-keystroke newline scans)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 20.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = if (isEditing && isDirty) {
                                    "${textContent.length} chars"
                                } else {
                                    "$lineCount lines · ${textContent.length} chars"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = if (isEditing) "Editing" else "Read-only",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ZipViewerDialog(
    item: FileItem,
    loadArchive: suspend (String) -> Result<Pair<String, List<ZipEntryItem>>>,
    onExtractAll: () -> Unit,
    onExtractEntry: (ZipEntryItem) -> Unit = {},
    onDismiss: () -> Unit,
) {
    val unsupportedFallback = stringResource(R.string.archive_unsupported_format)
    var loading by remember(item.path) { mutableStateOf(true) }
    var formatLabel by remember(item.path) { mutableStateOf("") }
    var entries by remember(item.path) { mutableStateOf<List<ZipEntryItem>>(emptyList()) }
    var loadError by remember(item.path) { mutableStateOf<String?>(null) }

    LaunchedEffect(item.path) {
        loading = true
        loadError = null
        loadArchive(item.path).fold(
            onSuccess = { (fmt, list) ->
                formatLabel = fmt.ifBlank { item.extension.orEmpty().uppercase().ifBlank { "ARCHIVE" } }
                entries = list
            },
            onFailure = { e ->
                loadError = e.message?.takeIf { it.isNotBlank() } ?: unsupportedFallback
            },
        )
        loading = false
    }

    val totalUncompressed = remember(entries) { entries.sumOf { max(0L, it.sizeBytes) } }
    val totalCompressed = remember(entries) { entries.sumOf { max(0L, it.compressedBytes) } }
    val savedPercent = remember(totalUncompressed, totalCompressed) {
        if (totalUncompressed > 0L && totalCompressed in 1L until totalUncompressed) {
            (((totalUncompressed - totalCompressed).toFloat() / totalUncompressed.toFloat()) * 100f)
                .roundToInt()
                .coerceIn(0, 99)
        } else {
            0
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = MaterialTheme.colorScheme.surface,
            topBar = {
                TopAppBar(
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    ),
                    navigationIcon = {
                        IconButton(onClick = onDismiss) {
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
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                if (formatLabel.isNotEmpty() && !loading && loadError == null) {
                                    Surface(
                                        shape = ExpressiveShapes.PillShape,
                                        color = MaterialTheme.colorScheme.primaryContainer,
                                    ) {
                                        Text(
                                            text = formatLabel,
                                            style = MaterialTheme.typography.labelSmall.copy(
                                                fontWeight = FontWeight.Bold,
                                            ),
                                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 1.dp),
                                        )
                                    }
                                }
                                Text(
                                    text = safeFormatString(
                                        resId = R.string.viewer_zip_entries,
                                        fallback = "${entries.size} entries",
                                        entries.size,
                                    ),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    },
                )
            },
            bottomBar = {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    tonalElevation = 3.dp,
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .navigationBarsPadding()
                            .padding(horizontal = 20.dp, vertical = 14.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Button(
                            onClick = onExtractAll,
                            enabled = !loading && loadError == null && entries.isNotEmpty(),
                            shape = ExpressiveShapes.PillShape,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(50.dp),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_unarchive),
                                contentDescription = null,
                                modifier = Modifier.size(20.dp),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = stringResource(R.string.archive_extract_all),
                                style = MaterialTheme.typography.labelLarge,
                            )
                        }
                    }
                }
            },
        ) { innerPadding ->
            when {
                loading -> ExpressiveLoadingView(modifier = Modifier.padding(innerPadding))
                loadError != null -> {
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
                        ) {
                            Column(
                                modifier = Modifier.padding(24.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_archive),
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onErrorContainer,
                                    modifier = Modifier.size(36.dp),
                                )
                                Text(
                                    text = stringResource(R.string.archive_unsupported_format),
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                )
                                if (loadError != null && loadError != unsupportedFallback) {
                                    Text(
                                        text = loadError.orEmpty(),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.85f),
                                    )
                                }
                            }
                        }
                    }
                }
                else -> {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(innerPadding),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        item(key = "__zip_summary__", contentType = "zip_summary") {
                            Surface(
                                shape = ExpressiveShapes.TileShape,
                                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.68f),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(bottom = 12.dp),
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(16.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(
                                        modifier = Modifier.weight(1f),
                                        verticalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            if (formatLabel.isNotEmpty()) {
                                                Surface(
                                                    shape = ExpressiveShapes.PillShape,
                                                    color = MaterialTheme.colorScheme.primary,
                                                ) {
                                                    Text(
                                                        text = formatLabel,
                                                        style = MaterialTheme.typography.labelMedium.copy(
                                                            fontWeight = FontWeight.Bold,
                                                        ),
                                                        color = MaterialTheme.colorScheme.onPrimary,
                                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
                                                    )
                                                }
                                            }
                                            Text(
                                                text = safeFormatString(
                                                    resId = R.string.viewer_zip_entries,
                                                    fallback = "${entries.size} entries",
                                                    entries.size,
                                                ),
                                                style = MaterialTheme.typography.titleMedium,
                                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                            )
                                        }
                                        val sizeSummary = if (totalCompressed > 0L && totalCompressed != totalUncompressed) {
                                            "${formatBytes(totalCompressed)} → ${formatBytes(totalUncompressed)}"
                                        } else {
                                            formatBytes(totalUncompressed)
                                        }
                                        Text(
                                            text = sizeSummary,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.85f),
                                        )
                                    }
                                    if (savedPercent > 0) {
                                        Surface(
                                            shape = ExpressiveShapes.PillShape,
                                            color = MaterialTheme.colorScheme.secondary,
                                        ) {
                                            Text(
                                                text = "-$savedPercent%",
                                                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                                                color = MaterialTheme.colorScheme.onSecondary,
                                                modifier = Modifier.padding(horizontal = 11.dp, vertical = 5.dp),
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        itemsIndexed(
                            items = entries,
                            key = { idx, entry -> "${idx}_${entry.name}" },
                            contentType = { _, entry -> if (entry.isDirectory) "zip_dir" else "zip_file" },
                        ) { index, entry ->
                            ZipEntryRow(
                                entry = entry,
                                shape = groupedItemShape(index, entries.size),
                                onExtractEntry = { onExtractEntry(entry) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ZipEntryRow(
    entry: ZipEntryItem,
    shape: RoundedCornerShape,
    onExtractEntry: () -> Unit,
) {
    val dark = LocalAviumDarkTheme.current
    val tone = if (entry.isDirectory) CategoryPalette.folder(dark) else CategoryPalette.archives(dark)
    val ratio = if (!entry.isDirectory && entry.sizeBytes > 0L && entry.compressedBytes in 1L until entry.sizeBytes) {
        (((entry.sizeBytes - entry.compressedBytes).toFloat() / entry.sizeBytes.toFloat()) * 100f)
            .roundToInt()
            .coerceIn(0, 99)
    } else {
        0
    }
    val metaText = remember(entry.isDirectory, entry.sizeBytes, entry.compressedBytes, entry.lastModifiedMillis) {
        if (entry.isDirectory) {
            ""
        } else {
            buildString {
                append(formatBytes(entry.sizeBytes))
                if (entry.compressedBytes > 0L && entry.compressedBytes != entry.sizeBytes) {
                    append(" (")
                    append(formatBytes(entry.compressedBytes))
                    append(")")
                }
                if (entry.lastModifiedMillis > 0L) {
                    append(" · ")
                    append(formatDate(entry.lastModifiedMillis))
                }
            }
        }
    }

    Surface(
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, end = 6.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(ZipEntryIconShape)
                    .background(tone.container),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painter = painterResource(
                        if (entry.isDirectory) R.drawable.ic_folder else R.drawable.ic_file_generic,
                    ),
                    contentDescription = null,
                    tint = tone.content,
                    modifier = Modifier.size(20.dp),
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = entry.name.trimEnd('/'),
                    style = MaterialTheme.typography.bodyMedium.copy(
                        fontWeight = if (entry.isDirectory) FontWeight.SemiBold else FontWeight.Medium,
                    ),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!entry.isDirectory) {
                    Spacer(Modifier.height(2.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = metaText,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (ratio > 0) {
                            Surface(
                                shape = ExpressiveShapes.PillShape,
                                color = MaterialTheme.colorScheme.surfaceContainerHighest,
                            ) {
                                Text(
                                    text = "-$ratio%",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                                )
                            }
                        }
                    }
                }
            }
            if (!entry.isDirectory) {
                IconButton(onClick = onExtractEntry) {
                    Icon(
                        painter = painterResource(R.drawable.ic_unarchive),
                        contentDescription = stringResource(R.string.archive_extract_entry),
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }
    }
}
