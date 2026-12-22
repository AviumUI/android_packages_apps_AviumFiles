// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0

package org.avium.files.data

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.drawable.BitmapDrawable
import android.media.ExifInterface
import android.media.ThumbnailUtils
import android.os.Build
import android.os.CancellationSignal
import android.util.LruCache
import android.util.Size
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.coroutineContext

class ThumbnailLoader(private val context: Context) {

    companion object {
        @Volatile
        private var sharedInstance: ThumbnailLoader? = null

        private fun shared(context: Context): ThumbnailLoader {
            return sharedInstance ?: synchronized(this) {
                sharedInstance ?: ThumbnailLoader(context.applicationContext).also { sharedInstance = it }
            }
        }

        suspend fun loadThumbnail(context: Context, item: FileItem, targetPx: Int = 256): ImageBitmap? {
            return shared(context).loadThumbnail(item, targetPx)
        }
    }

    // 48 MB thread-safe in-memory LRU cache (keyed in kilobytes)
    private val cache = object : LruCache<String, ImageBitmap>(48 * 1024) {
        override fun sizeOf(key: String, value: ImageBitmap): Int {
            val bytes = value.width.toLong() * value.height.toLong() * 4L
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

        val bitmap: Bitmap? = withContext(Dispatchers.IO) {
            val resolvedPath = resolveReadableThumbnailPath(item.path)
            when {
                FileRepository.isImageFile(item) -> decodeImageThumbnail(resolvedPath, sizePx)
                FileRepository.isVideoFile(item) -> decodeVideoThumbnail(resolvedPath, sizePx)
                FileRepository.isApkFile(item) -> decodeApkIcon(resolvedPath, sizePx)
                else -> null
            }
        }

        val imageBitmap = bitmap?.asImageBitmap()
        if (imageBitmap != null) {
            cache.put(key, imageBitmap)
        }
        return imageBitmap
    }

    fun clearCache() {
        cache.evictAll()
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

    private fun decodeImageThumbnail(path: String, sizePx: Int): Bitmap? {
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            var sampleSize = 1
            while (bounds.outWidth / (sampleSize * 2) >= sizePx &&
                bounds.outHeight / (sampleSize * 2) >= sizePx
            ) {
                sampleSize *= 2
            }

            val opts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val decoded = BitmapFactory.decodeFile(path, opts) ?: return null
            applyExifOrientation(path, decoded)
        }.getOrNull()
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
            runCatching {
                ThumbnailUtils.createVideoThumbnail(File(path), Size(sizePx, sizePx), signal)
            }.getOrNull()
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
            if (drawable is BitmapDrawable && drawable.bitmap != null) {
                return drawable.bitmap
            }
            val w = drawable.intrinsicWidth.takeIf { it > 0 }?.coerceAtMost(sizePx) ?: sizePx
            val h = drawable.intrinsicHeight.takeIf { it > 0 }?.coerceAtMost(sizePx) ?: sizePx
            val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(out)
            drawable.setBounds(0, 0, canvas.width, canvas.height)
            drawable.draw(canvas)
            out
        }.getOrNull()
    }
}
