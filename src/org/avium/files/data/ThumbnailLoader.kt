// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0

package org.avium.files.data

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Point
import android.graphics.drawable.BitmapDrawable
import android.media.ExifInterface
import android.media.ThumbnailUtils
import android.os.Build
import android.os.CancellationSignal
import android.provider.DocumentsContract
import android.util.LruCache
import android.util.Size
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageBitmapConfig
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.coroutineContext

class ThumbnailLoader(private val context: Context) {

    companion object {
        private const val MAX_CONCURRENT_DECODES = 4
        private const val MAX_SAF_VIDEO_FALLBACK_BYTES = 16L * 1024L * 1024L

        @Volatile
        private var sharedInstance: ThumbnailLoader? = null

        private fun shared(context: Context): ThumbnailLoader {
            return sharedInstance ?: synchronized(this) {
                sharedInstance ?: ThumbnailLoader(context.applicationContext).also { sharedInstance = it }
            }
        }

        fun getCached(context: Context, item: FileItem, targetPx: Int = 256): ImageBitmap? {
            if (item.isDirectory) return null
            return shared(context).getCached(item.path, item.lastModifiedMillis, targetPx)
        }

        suspend fun loadThumbnail(context: Context, item: FileItem, targetPx: Int = 256): ImageBitmap? {
            return shared(context).loadThumbnail(item, targetPx)
        }
    }

    private val decodeSemaphore = Semaphore(permits = MAX_CONCURRENT_DECODES)
    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<ImageBitmap?>>()

    // Dynamically sized thread-safe in-memory LRU cache (16 MB - 48 MB, keyed in kilobytes)
    private val cacheSizeKb =
        (Runtime.getRuntime().maxMemory() / 8L / 1024L).toInt().coerceIn(16 * 1024, 48 * 1024)

    private val cache = object : LruCache<String, ImageBitmap>(cacheSizeKb) {
        override fun sizeOf(key: String, value: ImageBitmap): Int {
            val bytesPerPixel = if (value.config == ImageBitmapConfig.Rgb565) 2L else 4L
            val bytes = value.width.toLong() * value.height.toLong() * bytesPerPixel
            return (bytes / 1024L).toInt().coerceAtLeast(1)
        }
    }

    fun getCached(path: String, lastModifiedMillis: Long = 0L, sizePx: Int = 256): ImageBitmap? {
        return cache.get(cacheKey(path, lastModifiedMillis, sizePx))
    }

    suspend fun loadThumbnail(item: FileItem, sizePx: Int = 256): ImageBitmap? {
        if (item.isDirectory) return null
        val key = cacheKey(item.path, item.lastModifiedMillis, sizePx)
        cache.get(key)?.let { return it }

        while (true) {
            coroutineContext.ensureActive()
            cache.get(key)?.let { return it }

            val existing = inFlight[key]
            if (existing != null) {
                val joined = try {
                    existing.await()
                } catch (_: CancellationException) {
                    coroutineContext.ensureActive()
                    continue
                }
                return joined
            }

            val deferred = CompletableDeferred<ImageBitmap?>()
            if (inFlight.putIfAbsent(key, deferred) != null) {
                continue
            }

            try {
                val imageBitmap = decodeSemaphore.withPermit {
                    coroutineContext.ensureActive()
                    cache.get(key)?.let { return@withPermit it }
                    withContext(Dispatchers.IO) {
                        coroutineContext.ensureActive()
                        decodeThumbnailBitmap(item, sizePx)?.asImageBitmap()
                    }
                }
                if (imageBitmap != null) {
                    cache.put(key, imageBitmap)
                }
                inFlight.remove(key, deferred)
                deferred.complete(imageBitmap)
                return imageBitmap
            } catch (ce: CancellationException) {
                inFlight.remove(key, deferred)
                deferred.cancel(ce)
                throw ce
            } catch (_: Throwable) {
                inFlight.remove(key, deferred)
                deferred.complete(null)
                return null
            } finally {
                inFlight.remove(key, deferred)
            }
        }
    }

    fun clearCache() {
        cache.evictAll()
    }

    private suspend fun decodeThumbnailBitmap(item: FileItem, sizePx: Int): Bitmap? {
        val isImage = FileRepository.isImageFile(item)
        val isVideo = !isImage && FileRepository.isVideoFile(item)
        val isApk = !isImage && !isVideo && FileRepository.isApkFile(item)
        if (!isImage && !isVideo && !isApk) return null

        val directFile = File(item.path)
        val directlyReadable = directFile.exists() && directFile.canRead()

        if (!directlyReadable && SafAccessHelper.isRestrictedAndroidDataPath(item.path)) {
            if (isImage || isVideo) {
                val safThumb = decodeSafDocumentThumbnail(item.path, sizePx)
                if (safThumb != null) return safThumb
                // Avoid copying multi-hundred-MB videos into saf_cache just for a thumbnail
                if (isVideo && (item.sizeBytes <= 0L || item.sizeBytes > MAX_SAF_VIDEO_FALLBACK_BYTES)) {
                    return null
                }
            }
            val resolvedPath = resolveReadableThumbnailPath(item.path)
            return when {
                isImage -> decodeImageThumbnail(resolvedPath, item.extension, sizePx)
                isVideo -> decodeVideoThumbnail(resolvedPath, sizePx)
                isApk -> decodeApkIcon(resolvedPath, sizePx)
                else -> null
            }
        }

        return when {
            isImage -> decodeImageThumbnail(item.path, item.extension, sizePx)
            isVideo -> decodeVideoThumbnail(item.path, sizePx)
            isApk -> decodeApkIcon(item.path, sizePx)
            else -> null
        }
    }

    private suspend fun decodeSafDocumentThumbnail(path: String, sizePx: Int): Bitmap? {
        val tree = SafAccessHelper.findPersistedTreeForPath(context, path) ?: return null
        val docId = SafAccessHelper.toExternalStorageDocId(path) ?: return null
        val docUri = runCatching {
            DocumentsContract.buildDocumentUriUsingTree(tree, docId)
        }.getOrNull() ?: return null

        val signal = CancellationSignal()
        val handle = coroutineContext[Job]?.invokeOnCompletion { cause ->
            if (cause != null) signal.cancel()
        }
        return try {
            coroutineContext.ensureActive()
            try {
                DocumentsContract.getDocumentThumbnail(
                    context.contentResolver,
                    docUri,
                    Point(sizePx, sizePx),
                    signal,
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            }
        } finally {
            handle?.dispose()
        }
    }

    private fun resolveReadableThumbnailPath(path: String): String {
        val file = File(path)
        if (file.exists() && file.canRead()) return path
        if (SafAccessHelper.isRestrictedAndroidDataPath(path)) {
            val tree = SafAccessHelper.findPersistedTreeForPath(context, path)
            if (tree != null) {
                val cached = SafAccessHelper.copySafFileToCache(context, tree, path)
                if (cached != null) return cached.absolutePath
            }
        }
        return path
    }

    private fun cacheKey(path: String, lastModifiedMillis: Long, sizePx: Int): String {
        return "$path:$lastModifiedMillis:$sizePx"
    }

    private suspend fun decodeImageThumbnail(path: String, extension: String, sizePx: Int): Bitmap? {
        return try {
            coroutineContext.ensureActive()
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            var sampleSize = 1
            while (bounds.outWidth / (sampleSize * 2) >= sizePx &&
                bounds.outHeight / (sampleSize * 2) >= sizePx
            ) {
                sampleSize *= 2
            }

            coroutineContext.ensureActive()
            val isJpeg = extension.equals("jpg", ignoreCase = true) ||
                extension.equals("jpeg", ignoreCase = true) ||
                path.endsWith(".jpg", ignoreCase = true) ||
                path.endsWith(".jpeg", ignoreCase = true)
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = if (isJpeg) Bitmap.Config.RGB_565 else Bitmap.Config.ARGB_8888
            }
            val decoded = BitmapFactory.decodeFile(path, opts) ?: return null
            try {
                coroutineContext.ensureActive()
                applyExifOrientation(path, decoded)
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

    private fun applyExifOrientation(path: String, bitmap: Bitmap): Bitmap {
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
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.preScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.preScale(1f, -1f)
            else -> return bitmap
        }
        val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        if (rotated !== bitmap) {
            bitmap.recycle()
        }
        return rotated
    }

    private suspend fun decodeVideoThumbnail(path: String, sizePx: Int): Bitmap? {
        val signal = CancellationSignal()
        val handle = coroutineContext[Job]?.invokeOnCompletion { cause ->
            if (cause != null) signal.cancel()
        }
        return try {
            coroutineContext.ensureActive()
            try {
                ThumbnailUtils.createVideoThumbnail(File(path), Size(sizePx, sizePx), signal)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            }
        } finally {
            handle?.dispose()
        }
    }

    private fun decodeApkIcon(path: String, sizePx: Int): Bitmap? {
        return runCatching {
            val pm = context.packageManager
            val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageArchiveInfo(
                    path,
                    PackageManager.PackageInfoFlags.of(0L),
                )
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageArchiveInfo(path, 0)
            } ?: return null
            val appInfo = pkgInfo.applicationInfo ?: return null
            appInfo.sourceDir = path
            appInfo.publicSourceDir = path
            val drawable = appInfo.loadIcon(pm) ?: return null
            if (drawable is BitmapDrawable) {
                val src = drawable.bitmap
                if (src != null && !src.isRecycled) {
                    if (src.width <= sizePx && src.height <= sizePx) {
                        return src
                    }
                    val scale = sizePx.toFloat() / maxOf(src.width, src.height).toFloat()
                    val dstW = (src.width * scale).toInt().coerceAtLeast(1)
                    val dstH = (src.height * scale).toInt().coerceAtLeast(1)
                    return Bitmap.createScaledBitmap(src, dstW, dstH, true)
                }
            }
            val iw = drawable.intrinsicWidth
            val ih = drawable.intrinsicHeight
            val (w, h) = if (iw > 0 && ih > 0) {
                if (iw <= sizePx && ih <= sizePx) {
                    iw to ih
                } else {
                    val scale = sizePx.toFloat() / maxOf(iw, ih).toFloat()
                    (iw * scale).toInt().coerceAtLeast(1) to (ih * scale).toInt().coerceAtLeast(1)
                }
            } else {
                sizePx to sizePx
            }
            val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(out)
            drawable.setBounds(0, 0, canvas.width, canvas.height)
            drawable.draw(canvas)
            out
        }.getOrNull()
    }
}
