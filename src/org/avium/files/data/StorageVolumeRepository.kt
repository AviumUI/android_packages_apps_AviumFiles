// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0

package org.avium.files.data

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.StatFs
import android.os.storage.StorageManager
import android.os.storage.StorageVolume
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.util.ArrayDeque
import java.util.Locale
import kotlin.coroutines.coroutineContext

class StorageVolumeRepository(private val context: Context) {

    suspend fun getStorageVolumes(): List<StorageVolumeItem> = withContext(Dispatchers.IO) {
        val result = ArrayList<StorageVolumeItem>()
        val seenPaths = HashSet<String>()
        val storageManager = context.getSystemService(StorageManager::class.java)

        if (storageManager != null) {
            for (volume in storageManager.storageVolumes) {
                val state = volume.state
                if (state != Environment.MEDIA_MOUNTED &&
                    state != Environment.MEDIA_MOUNTED_READ_ONLY
                ) {
                    continue
                }
                val dir = getVolumeDirectory(volume) ?: continue
                if (!dir.exists()) continue
                val path = dir.absolutePath
                if (!seenPaths.add(path)) continue

                val (total, free, used) = readStatFs(path)
                val description = runCatching { volume.getDescription(context) }
                    .getOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?: dir.name

                val lowerDesc = description.lowercase(Locale.ROOT)
                val volId = getVolumeId(volume, path)
                val lowerId = volId.lowercase(Locale.ROOT)
                val kind = when {
                    volume.isPrimary -> VolumeKind.INTERNAL
                    isVolumeExternallyManaged(volume) ||
                        lowerDesc.contains("dsu") ||
                        lowerId.startsWith("stub:") -> VolumeKind.DSU_EXTERNAL
                    lowerDesc.contains("usb") || lowerDesc.contains("otg") -> VolumeKind.USB
                    volume.isRemovable -> VolumeKind.SD_CARD
                    else -> VolumeKind.EXTERNAL_OTHER
                }

                result.add(
                    StorageVolumeItem(
                        id = volId,
                        label = description,
                        path = path,
                        totalBytes = total,
                        freeBytes = free,
                        usedBytes = used,
                        isPrimary = volume.isPrimary,
                        isRemovable = volume.isRemovable,
                        isExternallyManaged = isVolumeExternallyManaged(volume),
                        uuid = volume.uuid,
                        kind = kind,
                    ),
                )
            }
        }

        if (result.none { it.isPrimary }) {
            val primaryDir = Environment.getExternalStorageDirectory()
            if (primaryDir.exists() && seenPaths.add(primaryDir.absolutePath)) {
                val (total, free, used) = readStatFs(primaryDir.absolutePath)
                result.add(
                    0,
                    StorageVolumeItem(
                        id = "primary",
                        label = "Internal storage",
                        path = primaryDir.absolutePath,
                        totalBytes = total,
                        freeBytes = free,
                        usedBytes = used,
                        isPrimary = true,
                        isRemovable = false,
                        isExternallyManaged = false,
                        uuid = null,
                        kind = VolumeKind.INTERNAL,
                    ),
                )
            }
        }

        result.sortedWith(
            compareBy<StorageVolumeItem>(
                { !it.isPrimary },
                { it.kind.ordinal },
                { it.label.lowercase(Locale.ROOT) },
            ),
        )
    }

    @Suppress("DEPRECATION")
    suspend fun queryStorageBreakdown(): StorageBreakdown = withContext(Dispatchers.IO) {
        var imagesBytes = 0L
        var imagesCount = 0
        var videosBytes = 0L
        var videosCount = 0
        var audioBytes = 0L
        var audioCount = 0
        var documentsBytes = 0L
        var documentsCount = 0
        var apksBytes = 0L
        var apksCount = 0
        var archivesBytes = 0L
        var archivesCount = 0
        var otherBytes = 0L
        var largeFilesCount = 0

        val uri = MediaStore.Files.getContentUri("external")
        val projection = arrayOf(
            MediaStore.Files.FileColumns.MEDIA_TYPE,
            MediaStore.Files.FileColumns.SIZE,
            MediaStore.Files.FileColumns.DISPLAY_NAME,
            MediaStore.Files.FileColumns.MIME_TYPE,
            MediaStore.Files.FileColumns.RELATIVE_PATH,
        )
        val selection = "${MediaStore.Files.FileColumns.SIZE} > 0"

        runCatching {
            val cursor = runCatching {
                context.contentResolver.query(uri, projection, selection, null, null)
            }.getOrNull() ?: context.contentResolver.query(
                uri,
                arrayOf(
                    MediaStore.Files.FileColumns.MEDIA_TYPE,
                    MediaStore.Files.FileColumns.SIZE,
                    MediaStore.Files.FileColumns.DATA,
                    MediaStore.Files.FileColumns.MIME_TYPE,
                ),
                selection,
                null,
                null,
            )
            cursor?.use { c ->
                val typeCol = c.getColumnIndex(MediaStore.Files.FileColumns.MEDIA_TYPE)
                val sizeCol = c.getColumnIndex(MediaStore.Files.FileColumns.SIZE)
                val nameCol = c.getColumnIndex(MediaStore.Files.FileColumns.DISPLAY_NAME)
                val dataCol = c.getColumnIndex(MediaStore.Files.FileColumns.DATA)
                val mimeCol = c.getColumnIndex(MediaStore.Files.FileColumns.MIME_TYPE)
                while (c.moveToNext()) {
                    coroutineContext.ensureActive()
                    val size = if (sizeCol >= 0) c.getLong(sizeCol) else 0L
                    if (size <= 0L) continue
                    if (size >= LARGE_FILE_THRESHOLD_BYTES) {
                        largeFilesCount++
                    }

                    val mediaType = if (typeCol >= 0) c.getInt(typeCol) else 0
                    val fileName = when {
                        nameCol >= 0 -> c.getString(nameCol).orEmpty()
                        dataCol >= 0 -> c.getString(dataCol)?.substringAfterLast('/').orEmpty()
                        else -> ""
                    }
                    val mime = if (mimeCol >= 0) c.getString(mimeCol).orEmpty() else ""
                    val ext = FileRepository.getExtension(fileName)
                    when {
                        mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE -> {
                            imagesBytes += size
                            imagesCount++
                        }
                        mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO -> {
                            videosBytes += size
                            videosCount++
                        }
                        mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_AUDIO -> {
                            audioBytes += size
                            audioCount++
                        }
                        ext in APK_EXTS || mime == "application/vnd.android.package-archive" -> {
                            apksBytes += size
                            apksCount++
                        }
                        ext in ARCHIVE_EXTS || fileName.equals("payload.bin", ignoreCase = true) -> {
                            archivesBytes += size
                            archivesCount++
                        }
                        ext in DOCUMENT_EXTS -> {
                            documentsBytes += size
                            documentsCount++
                        }
                        else -> {
                            otherBytes += size
                        }
                    }
                }
            }
        }

        var downloadsCount = 0
        var downloadsBytes = 0L
        val downloadDir = Environment.getExternalStoragePublicDirectory(
            Environment.DIRECTORY_DOWNLOADS,
        )
        if (downloadDir.exists() && downloadDir.isDirectory) {
            downloadDir.listFiles()?.forEach { child ->
                if (!child.name.startsWith(".")) {
                    downloadsCount++
                    if (child.isFile) downloadsBytes += child.length()
                }
            }
        }

        StorageBreakdown(
            imagesBytes = imagesBytes,
            imagesCount = imagesCount,
            videosBytes = videosBytes,
            videosCount = videosCount,
            audioBytes = audioBytes,
            audioCount = audioCount,
            documentsBytes = documentsBytes,
            documentsCount = documentsCount,
            apksBytes = apksBytes,
            apksCount = apksCount,
            archivesBytes = archivesBytes,
            archivesCount = archivesCount,
            downloadsBytes = downloadsBytes,
            downloadsCount = downloadsCount,
            otherBytes = otherBytes,
            largeFilesCount = largeFilesCount,
        )
    }

    @Suppress("DEPRECATION")
    suspend fun queryCategoryFiles(
        category: FileCategory,
        limit: Int = 500,
    ): List<FileItem> = withContext(Dispatchers.IO) {
        when (category) {
            FileCategory.IMAGES -> queryMediaStoreUri(
                uri = MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                selection = null,
                selectionArgs = null,
                sortColumn = MediaStore.MediaColumns.DATE_MODIFIED,
                limit = limit,
            )
            FileCategory.VIDEOS -> queryMediaStoreUri(
                uri = MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                selection = null,
                selectionArgs = null,
                sortColumn = MediaStore.MediaColumns.DATE_MODIFIED,
                limit = limit,
            )
            FileCategory.AUDIO -> queryMediaStoreUri(
                uri = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                selection = null,
                selectionArgs = null,
                sortColumn = MediaStore.MediaColumns.DATE_MODIFIED,
                limit = limit,
            )
            FileCategory.DOCUMENTS -> queryFilesByExtensions(DOCUMENT_EXTS, limit)
            FileCategory.APKS -> queryFilesByExtensions(APK_EXTS, limit)
            FileCategory.ARCHIVES -> queryFilesByExtensions(ARCHIVE_EXTS, limit, includePayloadBin = true)
            FileCategory.DOWNLOADS -> {
                val downloadDir = Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS,
                )
                if (!downloadDir.exists() || !downloadDir.isDirectory) {
                    emptyList()
                } else {
                    downloadDir.listFiles()
                        ?.filter { !it.name.startsWith(".") }
                        ?.sortedByDescending { it.lastModified() }
                        ?.take(limit)
                        ?.map { FileRepository.toFileItem(it, includeChildCount = true) }
                        ?: emptyList()
                }
            }
            FileCategory.LARGE_FILES -> queryMediaStoreUri(
                uri = MediaStore.Files.getContentUri("external"),
                selection = "${MediaStore.Files.FileColumns.SIZE} >= ?",
                selectionArgs = arrayOf(LARGE_FILE_THRESHOLD_BYTES.toString()),
                sortColumn = MediaStore.Files.FileColumns.SIZE,
                limit = limit,
            )
            FileCategory.RECENT -> queryMediaStoreUri(
                uri = MediaStore.Files.getContentUri("external"),
                selection = "${MediaStore.Files.FileColumns.SIZE} > 0",
                selectionArgs = null,
                sortColumn = MediaStore.Files.FileColumns.DATE_MODIFIED,
                limit = limit,
            )
            FileCategory.EMPTY_FOLDERS -> findEmptyFolders(
                rootPath = Environment.getExternalStorageDirectory().absolutePath,
                maxResults = limit,
            )
        }
    }

    suspend fun findEmptyFolders(
        rootPath: String,
        maxResults: Int = 200,
        maxDepth: Int = 10,
    ): List<FileItem> = withContext(Dispatchers.IO) {
        val root = File(rootPath)
        if (!root.exists() || !root.isDirectory) return@withContext emptyList()

        val emptyFolders = ArrayList<FileItem>()
        val queue = ArrayDeque<Pair<File, Int>>()
        if (maxDepth >= 1) {
            root.listFiles()?.forEach { child ->
                if (child.isDirectory &&
                    !child.name.startsWith(".") &&
                    !FileRepository.isSymlink(child) &&
                    !FileRepository.isRestrictedAndroidDir(child)
                ) {
                    queue.addLast(child to 1)
                }
            }
        }

        while (queue.isNotEmpty() && emptyFolders.size < maxResults) {
            coroutineContext.ensureActive()
            val (dir, depth) = queue.removeFirst()
            val children = dir.listFiles() ?: continue
            if (children.isEmpty()) {
                val name = dir.name
                emptyFolders.add(
                    FileItem(
                        path = dir.absolutePath,
                        name = name,
                        isDirectory = true,
                        sizeBytes = 0L,
                        lastModifiedMillis = dir.lastModified(),
                        extension = "",
                        mimeType = "vnd.android.document/directory",
                        isHidden = name.startsWith("."),
                        isSymlink = false,
                        childCount = 0,
                        permissions = "",
                        canRead = true,
                        canWrite = dir.canWrite(),
                    ),
                )
            } else if (depth < maxDepth) {
                val nextDepth = depth + 1
                for (child in children) {
                    coroutineContext.ensureActive()
                    if (child.isDirectory &&
                        !child.name.startsWith(".") &&
                        !FileRepository.isSymlink(child) &&
                        !FileRepository.isRestrictedAndroidDir(child)
                    ) {
                        queue.addLast(child to nextDepth)
                    }
                }
            }
        }
        emptyFolders
    }

    @Suppress("DEPRECATION")
    private suspend fun queryFilesByExtensions(
        extensions: Set<String>,
        limit: Int,
        includePayloadBin: Boolean = false,
    ): List<FileItem> {
        val uri = MediaStore.Files.getContentUri("external")
        val clausesList = extensions.map {
            "LOWER(${MediaStore.Files.FileColumns.DATA}) LIKE ?"
        }.toMutableList()
        val argsList = extensions.map { "%.$it" }.toMutableList()
        if (includePayloadBin) {
            clausesList.add("LOWER(${MediaStore.Files.FileColumns.DATA}) LIKE ?")
            argsList.add("%/payload.bin")
        }
        val clauses = clausesList.joinToString(" OR ")
        return queryMediaStoreUri(
            uri = uri,
            selection = "${MediaStore.Files.FileColumns.SIZE} > 0 AND ($clauses)",
            selectionArgs = argsList.toTypedArray(),
            sortColumn = MediaStore.Files.FileColumns.DATE_MODIFIED,
            limit = limit,
        )
    }

    @Suppress("DEPRECATION")
    private suspend fun queryMediaStoreUri(
        uri: Uri,
        selection: String?,
        selectionArgs: Array<String>?,
        sortColumn: String = MediaStore.MediaColumns.DATE_MODIFIED,
        sortDirection: Int = ContentResolver.QUERY_SORT_DIRECTION_DESCENDING,
        limit: Int,
    ): List<FileItem> {
        val items = ArrayList<FileItem>(limit.coerceIn(0, 512))
        val projection = arrayOf(
            MediaStore.MediaColumns.DATA,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_MODIFIED,
            MediaStore.MediaColumns.MIME_TYPE,
        )
        val queryArgs = Bundle().apply {
            if (!selection.isNullOrBlank()) {
                putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection)
            }
            if (!selectionArgs.isNullOrEmpty()) {
                putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, selectionArgs)
            }
            putStringArray(ContentResolver.QUERY_ARG_SORT_COLUMNS, arrayOf(sortColumn))
            putInt(ContentResolver.QUERY_ARG_SORT_DIRECTION, sortDirection)
            if (limit > 0) {
                putInt(ContentResolver.QUERY_ARG_LIMIT, limit)
            }
        }
        val mimeMap = MimeTypeMap.getSingleton()
        runCatching {
            context.contentResolver.query(uri, projection, queryArgs, null)
                ?.use { cursor ->
                    val dataCol = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)
                    val nameCol = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                    val sizeCol = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
                    val modCol = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
                    val mimeCol = cursor.getColumnIndex(MediaStore.MediaColumns.MIME_TYPE)
                    if (dataCol < 0) return@use
                    while (cursor.moveToNext() && items.size < limit) {
                        coroutineContext.ensureActive()
                        val path = cursor.getString(dataCol)
                        if (path.isNullOrBlank()) continue
                        val name = (if (nameCol >= 0) cursor.getString(nameCol) else null)
                            ?.takeIf { it.isNotBlank() }
                            ?: path.substringAfterLast('/')
                        if (name.isEmpty() || name.startsWith(".")) continue
                        val size = if (sizeCol >= 0) cursor.getLong(sizeCol).coerceAtLeast(0L) else 0L
                        val rawMod = if (modCol >= 0) cursor.getLong(modCol).coerceAtLeast(0L) else 0L
                        val modMillis = if (rawMod > 100_000_000_000L) rawMod else rawMod * 1000L
                        val ext = FileRepository.getExtension(name)
                        val mime = (if (mimeCol >= 0) cursor.getString(mimeCol) else null)
                            ?.takeIf { it.isNotBlank() }
                            ?: mimeMap.getMimeTypeFromExtension(ext)
                            ?: "application/octet-stream"
                        items.add(
                            FileItem(
                                path = path,
                                name = name,
                                isDirectory = false,
                                sizeBytes = size,
                                lastModifiedMillis = modMillis,
                                extension = ext,
                                mimeType = mime,
                                isHidden = false,
                                isSymlink = false,
                                childCount = -1,
                                permissions = "",
                                canRead = true,
                                canWrite = true,
                            ),
                        )
                    }
                }
        }
        return items
    }

    private fun readStatFs(path: String): Triple<Long, Long, Long> = try {
        val stat = StatFs(path)
        val total = stat.totalBytes
        val free = stat.availableBytes
        val used = (total - free).coerceAtLeast(0L)
        Triple(total, free, used)
    } catch (_: Throwable) {
        Triple(0L, 0L, 0L)
    }

    companion object {
        const val LARGE_FILE_THRESHOLD_BYTES = 50L * 1024L * 1024L

        fun getVolumeDirectory(volume: StorageVolume): File? {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                return volume.directory
            }
            runCatching {
                val method = volume.javaClass.getMethod("getPathFile")
                val file = method.invoke(volume) as? File
                if (file != null) return file
            }
            runCatching {
                val method = volume.javaClass.getMethod("getPath")
                val path = method.invoke(volume) as? String
                if (!path.isNullOrBlank()) return File(path)
            }
            return if (volume.isPrimary) {
                @Suppress("DEPRECATION")
                Environment.getExternalStorageDirectory()
            } else {
                null
            }
        }

        private val DOCUMENT_EXTS = setOf(
            "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "md", "rtf",
            "csv", "odt", "ods", "odp", "epub", "json", "xml", "html", "htm", "log",
        )
        private val APK_EXTS = setOf("apk", "apks", "xapk")
        private val ARCHIVE_EXTS = setOf(
            "zip", "rar", "7z", "tar", "tgz", "tbz2", "txz", "tzst", "tlz",
            "gz", "bz2", "xz", "lzma", "lz4", "zst", "jar", "iso", "wim", "cpio",
        )
    }

    private fun isVolumeExternallyManaged(volume: android.os.storage.StorageVolume): Boolean {
        return runCatching {
            val m = volume.javaClass.getMethod("isExternallyManaged")
            (m.invoke(volume) as? Boolean) == true
        }.getOrDefault(false)
    }

    private fun getVolumeId(volume: android.os.storage.StorageVolume, fallbackPath: String): String {
        val reflected = runCatching {
            volume.javaClass.getMethod("getId").invoke(volume) as? String
        }.getOrNull()
        if (!reflected.isNullOrBlank()) return reflected
        return volume.uuid?.takeIf { it.isNotBlank() } ?: if (volume.isPrimary) "emulated;0" else fallbackPath
    }
}
