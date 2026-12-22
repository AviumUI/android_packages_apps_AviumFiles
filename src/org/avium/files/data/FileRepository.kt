// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0

package org.avium.files.data

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.webkit.MimeTypeMap
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.ArrayDeque
import java.util.Locale
import kotlin.coroutines.coroutineContext

class FileRepository(private val context: Context) {

    fun hasAllFilesAccess(): Boolean = Companion.hasAllFilesAccess(context)

    fun isApkPackage(item: FileItem): Boolean = Companion.isApkPackage(item)
    fun isSplitApkBundle(item: FileItem): Boolean = Companion.isSplitApkBundle(item)
    fun isApkFile(item: FileItem): Boolean = Companion.isApkFile(item)
    fun isAudioFile(item: FileItem): Boolean = Companion.isAudioFile(item)
    fun isMountableImage(item: FileItem): Boolean = Companion.isMountableImage(item)
    fun isOtaBlockOrBrFile(item: FileItem): Boolean = Companion.isOtaBlockOrBrFile(item)

    suspend fun listDirectory(
        dirPath: String,
        showHidden: Boolean = false,
        sortField: SortField = SortField.NAME,
        sortOrder: SortOrder = SortOrder.ASC,
        foldersFirst: Boolean = true,
    ): Result<List<FileItem>> = withContext(Dispatchers.IO) {
        runCatching {
            val dir = File(dirPath)
            if (!dir.exists()) {
                throw IllegalArgumentException("Directory does not exist: $dirPath")
            }
            if (!dir.isDirectory) {
                throw IllegalArgumentException("Not a directory: $dirPath")
            }
            val rawNames = dir.list() ?: emptyArray()
            val normalizedParent = dir.absolutePath.trimEnd('/').ifEmpty { "/" }
            val items = ArrayList<FileItem>(rawNames.size)
            for (name in rawNames) {
                coroutineContext.ensureActive()
                if (!showHidden && name.startsWith(".")) continue
                items.add(toFileItemFast(normalizedParent, name))
            }
            sortFileItems(items, sortField, sortOrder, foldersFirst)
        }
    }

    suspend fun listDirectoryProgressive(
        dirPath: String,
        showHidden: Boolean,
        sortField: SortField,
        sortOrder: SortOrder,
        foldersFirst: Boolean,
        onBatch: (items: List<FileItem>, isFinal: Boolean) -> Unit,
    ): List<FileItem> = withContext(Dispatchers.IO) {
        val dir = File(dirPath)
        if (!dir.exists()) {
            throw IllegalArgumentException("Directory does not exist: $dirPath")
        }
        if (!dir.isDirectory) {
            throw IllegalArgumentException("Not a directory: $dirPath")
        }

        val rawNames = dir.list() ?: emptyArray()
        val names = ArrayList<String>(rawNames.size)
        for (name in rawNames) {
            if (!showHidden && name.startsWith(".")) continue
            names.add(name)
        }

        val normalizedParent = dir.absolutePath.trimEnd('/').ifEmpty { "/" }

        // Fast path for normal-sized directories: single lstat per entry, one-shot emit
        if (names.size <= 150) {
            val items = ArrayList<FileItem>(names.size)
            for (name in names) {
                coroutineContext.ensureActive()
                items.add(toFileItemFast(normalizedParent, name))
            }
            val sorted = sortFileItems(items, sortField, sortOrder, foldersFirst)
            onBatch(sorted, true)
            return@withContext sorted
        }

        // Large directory progressive path (>150 entries):
        // Sort raw filenames first (zero syscalls), immediately stat & emit first 80 items.
        if (sortField == SortField.NAME && sortOrder == SortOrder.DESC) {
            names.sortWith(Comparator { a, b -> b.compareTo(a, ignoreCase = true) })
        } else {
            names.sortWith(String.CASE_INSENSITIVE_ORDER)
        }

        val allItems = ArrayList<FileItem>(names.size)
        val firstBatchSize = minOf(80, names.size)
        for (i in 0 until firstBatchSize) {
            coroutineContext.ensureActive()
            allItems.add(toFileItemFast(normalizedParent, names[i]))
        }
        val firstSnapshot = sortFileItems(ArrayList(allItems), sortField, sortOrder, foldersFirst)
        onBatch(firstSnapshot, false)

        // Continue stat-ing remaining entries in chunks of 400 with instant cancellation checks
        val chunkSize = 400
        var sinceLastEmit = 0
        var index = firstBatchSize
        while (index < names.size) {
            coroutineContext.ensureActive()
            val end = minOf(index + chunkSize, names.size)
            var innerCount = 0
            while (index < end) {
                if ((innerCount and 63) == 0) {
                    coroutineContext.ensureActive()
                }
                allItems.add(toFileItemFast(normalizedParent, names[index]))
                index++
                innerCount++
                sinceLastEmit++
            }
            if (sortField == SortField.NAME && sinceLastEmit >= 800 && index < names.size) {
                val intermediate = sortFileItems(ArrayList(allItems), sortField, sortOrder, foldersFirst)
                onBatch(intermediate, false)
                sinceLastEmit = 0
            }
        }

        val finalSorted = sortFileItems(allItems, sortField, sortOrder, foldersFirst)
        onBatch(finalSorted, true)
        finalSorted
    }

    suspend fun searchFiles(
        rootPath: String,
        query: String,
        showHidden: Boolean = false,
        maxResults: Int = 200,
    ): List<FileItem> = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return@withContext emptyList()
        val lowerQuery = trimmed.lowercase(Locale.ROOT)
        val root = File(rootPath)
        if (!root.exists() || !root.isDirectory) return@withContext emptyList()

        val results = ArrayList<FileItem>()
        val queue = ArrayDeque<File>()
        queue.add(root)

        while (queue.isNotEmpty() && results.size < maxResults) {
            coroutineContext.ensureActive()
            val current = queue.removeFirst()
            val children = current.listFiles() ?: continue
            for (child in children) {
                coroutineContext.ensureActive()
                val name = child.name
                if (!showHidden && name.startsWith(".")) continue
                if (name.lowercase(Locale.ROOT).contains(lowerQuery)) {
                    results.add(toFileItem(child, includeChildCount = false))
                    if (results.size >= maxResults) break
                }
                if (child.isDirectory && !isSymlink(child) && !isRestrictedAndroidDir(child)) {
                    queue.addLast(child)
                }
            }
        }
        results
    }

    suspend fun createFolder(parentPath: String, name: String): Result<FileItem> =
        withContext(Dispatchers.IO) {
            runCatching {
                val cleanName = validateEntryName(name)
                val parent = File(parentPath)
                if (!parent.exists() || !parent.isDirectory) {
                    throw IllegalArgumentException("Parent folder not found")
                }
                val target = File(parent, cleanName)
                if (target.exists()) {
                    throw IllegalStateException("A file or folder named \"$cleanName\" already exists")
                }
                if (!target.mkdir()) {
                    throw IllegalStateException("Failed to create folder \"$cleanName\"")
                }
                scanMedia(listOf(target.absolutePath))
                toFileItem(target, includeChildCount = false)
            }
        }

    suspend fun createFile(parentPath: String, name: String): Result<FileItem> =
        withContext(Dispatchers.IO) {
            runCatching {
                val cleanName = validateEntryName(name)
                val parent = File(parentPath)
                if (!parent.exists() || !parent.isDirectory) {
                    throw IllegalArgumentException("Parent folder not found")
                }
                val target = File(parent, cleanName)
                if (target.exists()) {
                    throw IllegalStateException("A file or folder named \"$cleanName\" already exists")
                }
                if (!target.createNewFile()) {
                    throw IllegalStateException("Failed to create file \"$cleanName\"")
                }
                scanMedia(listOf(target.absolutePath))
                toFileItem(target, includeChildCount = false)
            }
        }

    suspend fun rename(path: String, newName: String): Result<FileItem> =
        withContext(Dispatchers.IO) {
            runCatching {
                val cleanName = validateEntryName(newName)
                val source = File(path)
                if (!source.exists()) {
                    throw IllegalArgumentException("File does not exist")
                }
                val parent = source.parentFile
                    ?: throw IllegalArgumentException("Cannot rename root directory")
                val target = File(parent, cleanName)
                if (target.exists() && target.absolutePath != source.absolutePath) {
                    throw IllegalStateException("A file or folder named \"$cleanName\" already exists")
                }
                if (!source.renameTo(target)) {
                    throw IllegalStateException("Failed to rename \"${source.name}\"")
                }
                scanMedia(listOf(source.absolutePath, target.absolutePath))
                toFileItem(target, includeChildCount = false)
            }
        }

    suspend fun deleteAll(
        paths: List<String>,
        onProgress: (OperationProgress) -> Unit = {},
    ): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            val total = paths.size
            var deleted = 0
            val affected = ArrayList<String>()
            for ((index, path) in paths.withIndex()) {
                coroutineContext.ensureActive()
                val target = File(path)
                onProgress(
                    OperationProgress(
                        label = "delete",
                        current = index,
                        total = total,
                        currentFileName = target.name,
                    ),
                )
                if (deleteRecursivelySafe(target)) {
                    deleted++
                    affected.add(path)
                }
            }
            onProgress(OperationProgress(label = "delete", current = total, total = total))
            if (affected.isNotEmpty()) {
                scanMedia(affected)
            }
            deleted
        }
    }

    suspend fun copyOrMoveAll(
        sourcePaths: List<String>,
        destDirPath: String,
        op: ClipboardOp,
        onProgress: (OperationProgress) -> Unit = {},
    ): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            val destDir = File(destDirPath)
            if (!destDir.exists() || !destDir.isDirectory) {
                throw IllegalArgumentException("Destination folder does not exist")
            }
            val destCanonical = destDir.canonicalPath
            val total = sourcePaths.size
            var processed = 0
            val scannedPaths = ArrayList<String>()

            for ((index, sourcePath) in sourcePaths.withIndex()) {
                coroutineContext.ensureActive()
                val src = File(sourcePath)
                if (!src.exists()) continue

                onProgress(
                    OperationProgress(
                        label = if (op == ClipboardOp.COPY) "copy" else "move",
                        current = index,
                        total = total,
                        currentFileName = src.name,
                    ),
                )

                val srcCanonical = src.canonicalPath
                if (src.isDirectory &&
                    (destCanonical == srcCanonical ||
                        destCanonical.startsWith(srcCanonical + File.separator))
                ) {
                    throw IllegalArgumentException(
                        "Cannot ${op.name.lowercase(Locale.ROOT)} \"${src.name}\" into itself",
                    )
                }

                // Moving into the exact same parent directory is a no-op
                val srcParentCanonical = src.parentFile?.canonicalPath
                if (op == ClipboardOp.MOVE && srcParentCanonical == destCanonical) {
                    processed++
                    continue
                }

                val target = resolveConflictTarget(destDir, src.name, src.isDirectory)
                when (op) {
                    ClipboardOp.COPY -> {
                        copyRecursivelySafe(src, target)
                        scannedPaths.add(target.absolutePath)
                    }
                    ClipboardOp.MOVE -> {
                        if (!src.renameTo(target)) {
                            copyRecursivelySafe(src, target)
                            if (!deleteRecursivelySafe(src)) {
                                throw IllegalStateException(
                                    "Copied \"${src.name}\" but failed to remove original",
                                )
                            }
                        }
                        scannedPaths.add(src.absolutePath)
                        scannedPaths.add(target.absolutePath)
                    }
                }
                processed++
            }

            onProgress(
                OperationProgress(
                    label = if (op == ClipboardOp.COPY) "copy" else "move",
                    current = total,
                    total = total,
                ),
            )
            if (scannedPaths.isNotEmpty()) {
                scanMedia(scannedPaths)
            }
            processed
        }
    }

    suspend fun computeDirectorySize(path: String): Pair<Long, Int> =
        withContext(Dispatchers.IO) {
            val root = File(path)
            if (!root.exists()) return@withContext 0L to 0
            if (!root.isDirectory) return@withContext root.length() to 1

            var totalBytes = 0L
            var itemCount = 0
            val queue = ArrayDeque<File>()
            queue.add(root)
            while (queue.isNotEmpty()) {
                coroutineContext.ensureActive()
                val current = queue.removeFirst()
                val children = current.listFiles() ?: continue
                for (child in children) {
                    coroutineContext.ensureActive()
                    itemCount++
                    if (isSymlink(child)) continue
                    if (child.isDirectory) {
                        queue.addLast(child)
                    } else {
                        totalBytes += child.length()
                    }
                }
            }
            totalBytes to itemCount
        }

    suspend fun computeHashes(path: String): Result<Pair<String, String>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val file = File(path)
                if (!file.exists() || !file.isFile) {
                    throw IllegalArgumentException("Not a readable file")
                }
                val md5 = MessageDigest.getInstance("MD5")
                val sha256 = MessageDigest.getInstance("SHA-256")
                val buffer = ByteArray(64 * 1024)
                FileInputStream(file).use { input ->
                    while (true) {
                        coroutineContext.ensureActive()
                        val read = input.read(buffer)
                        if (read <= 0) break
                        md5.update(buffer, 0, read)
                        sha256.update(buffer, 0, read)
                    }
                }
                md5.digest().toHexString() to sha256.digest().toHexString()
            }
        }

    suspend fun readTextFile(
        path: String,
        maxBytes: Int = 512 * 1024,
    ): Result<Pair<String, Boolean>> = withContext(Dispatchers.IO) {
        runCatching {
            val file = File(path)
            if (!file.exists() || !file.isFile) {
                throw IllegalArgumentException("File does not exist")
            }
            val fileLen = file.length()
            val truncated = fileLen > maxBytes.toLong()
            val toRead = if (truncated) maxBytes else fileLen.toInt().coerceAtLeast(0)
            val bytes = ByteArray(toRead)
            var offset = 0
            FileInputStream(file).use { input ->
                while (offset < toRead) {
                    coroutineContext.ensureActive()
                    val n = input.read(bytes, offset, toRead - offset)
                    if (n <= 0) break
                    offset += n
                }
            }
            String(bytes, 0, offset, Charsets.UTF_8) to truncated
        }
    }

    suspend fun writeTextFile(path: String, content: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val file = File(path)
                FileOutputStream(file, false).use { out ->
                    out.write(content.toByteArray(Charsets.UTF_8))
                    out.flush()
                }
                scanMedia(listOf(file.absolutePath))
            }
        }

    fun openFileExternally(item: FileItem, chooser: Boolean = false): Boolean =
        openFileExternally(item.path, chooser).isSuccess

    fun openFileExternally(path: String, chooser: Boolean = false): Result<Unit> = runCatching {
        val file = File(path)
        if (!file.exists()) {
            throw IllegalArgumentException("File does not exist")
        }
        val uri: Uri = FileProvider.getUriForFile(context, FILE_PROVIDER_AUTHORITY, file)
        val mime = resolveMimeType(file.name, file.isDirectory)
        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (context !is Activity) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        val chooserIntent = Intent.createChooser(viewIntent, file.name).apply {
            if (context !is Activity) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        if (chooser) {
            context.startActivity(chooserIntent)
        } else {
            try {
                context.startActivity(viewIntent)
            } catch (_: ActivityNotFoundException) {
                context.startActivity(chooserIntent)
            }
        }
    }

    fun shareFiles(paths: List<String>): Result<Unit> = runCatching {
        val uris = ArrayList<Uri>()
        val mimeTypes = HashSet<String>()
        for (path in paths) {
            val file = File(path)
            if (!file.exists() || file.isDirectory) continue
            uris.add(FileProvider.getUriForFile(context, FILE_PROVIDER_AUTHORITY, file))
            mimeTypes.add(resolveMimeType(file.name, false))
        }
        if (uris.isEmpty()) {
            throw IllegalArgumentException("No shareable files selected")
        }
        val commonMime = if (mimeTypes.size == 1) mimeTypes.first() else "*/*"
        val shareIntent = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).apply {
                type = commonMime
                putExtra(Intent.EXTRA_STREAM, uris.first())
                clipData = ClipData.newRawUri(null, uris.first())
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = commonMime
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                val clip = ClipData.newRawUri(null, uris.first())
                for (i in 1 until uris.size) {
                    clip.addItem(ClipData.Item(uris[i]))
                }
                clipData = clip
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
        val chooser = Intent.createChooser(shareIntent, null).apply {
            if (context !is Activity) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        context.startActivity(chooser)
    }

    private fun scanMedia(paths: List<String>) {
        if (paths.isEmpty()) return
        try {
            MediaScannerConnection.scanFile(context, paths.toTypedArray(), null, null)
        } catch (_: Throwable) {
            // Best-effort MediaStore notification
        }
    }

    private suspend fun deleteRecursivelySafe(target: File): Boolean {
        coroutineContext.ensureActive()
        if (!target.exists() && !isSymlink(target)) return false
        if (isSymlink(target) || !target.isDirectory) {
            return target.delete()
        }
        val children = target.listFiles()
        if (children != null) {
            for (child in children) {
                deleteRecursivelySafe(child)
            }
        }
        return target.delete()
    }

    private suspend fun copyRecursivelySafe(src: File, dst: File) {
        coroutineContext.ensureActive()
        if (src.isDirectory) {
            if (!dst.exists() && !dst.mkdirs()) {
                throw IllegalStateException("Failed to create directory \"${dst.name}\"")
            }
            val children = src.listFiles() ?: return
            for (child in children) {
                if (isSymlink(child)) continue
                copyRecursivelySafe(child, File(dst, child.name))
            }
        } else {
            dst.parentFile?.mkdirs()
            val buffer = ByteArray(64 * 1024)
            FileInputStream(src).use { input ->
                FileOutputStream(dst).use { output ->
                    while (true) {
                        coroutineContext.ensureActive()
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                    }
                    output.flush()
                }
            }
            dst.setLastModified(src.lastModified())
        }
    }

    private fun resolveConflictTarget(destDir: File, originalName: String, isDir: Boolean): File {
        var candidate = File(destDir, originalName)
        if (!candidate.exists()) return candidate

        val dotIdx = if (!isDir) originalName.lastIndexOf('.') else -1
        val stem = if (dotIdx > 0) originalName.substring(0, dotIdx) else originalName
        val ext = if (dotIdx > 0) originalName.substring(dotIdx) else ""

        var counter = 1
        while (candidate.exists()) {
            candidate = File(destDir, "$stem ($counter)$ext")
            counter++
        }
        return candidate
    }

    private fun validateEntryName(rawName: String): String {
        val name = rawName.trim()
        if (name.isEmpty()) throw IllegalArgumentException("Name cannot be empty")
        if (name == "." || name == "..") throw IllegalArgumentException("Invalid name")
        if (name.contains('/') || name.contains('\u0000')) {
            throw IllegalArgumentException("Name cannot contain '/'")
        }
        return name
    }

    private fun ByteArray.toHexString(): String {
        val sb = StringBuilder(size * 2)
        for (b in this) {
            val v = b.toInt() and 0xFF
            sb.append(HEX_CHARS[v ushr 4])
            sb.append(HEX_CHARS[v and 0x0F])
        }
        return sb.toString()
    }

    companion object {
        const val FILE_PROVIDER_AUTHORITY = "org.avium.files.fileprovider"

        private val HEX_CHARS = "0123456789abcdef".toCharArray()

        private val IMAGE_EXTENSIONS = setOf(
            "jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif", "avif", "dng", "ico", "svg",
        )
        private val VIDEO_EXTENSIONS = setOf(
            "mp4", "mkv", "webm", "avi", "mov", "3gp", "m4v", "ts", "flv", "wmv", "mpeg", "mpg",
        )
        private val AUDIO_EXTENSIONS = setOf(
            "mp3", "flac", "wav", "ogg", "opus", "m4a", "aac", "amr", "wma", "aiff", "mid", "midi",
        )
        private val TEXT_EXTENSIONS = setOf(
            "txt", "md", "markdown", "log", "json", "xml", "yaml", "yml", "toml", "ini", "cfg",
            "conf", "properties", "prop", "csv", "tsv", "sh", "bash", "zsh", "kt", "kts", "java",
            "py", "c", "cc", "cpp", "h", "hpp", "rs", "go", "js", "ts", "jsx", "tsx", "html",
            "htm", "css", "scss", "sql", "gradle", "bp", "mk", "rc", "gitignore", "env",
        )
        private val SUPPORTED_ARCHIVE_EXTENSIONS = setOf(
            "zip", "jar", "cbz",
            "7z", "rar", "cbr",
            "tar", "tgz", "tbz2", "txz", "tzst", "tlz",
            "gz", "bz2", "xz", "lzma", "lz4", "zst",
            "iso", "udf", "wim", "esd", "swm", "cab", "cpio",
        )
        private val APK_PACKAGE_EXTENSIONS = setOf("apk")
        private val SPLIT_APK_EXTENSIONS = setOf("apks", "xapk", "apkm")
        private val APK_EXTENSIONS = APK_PACKAGE_EXTENSIONS + SPLIT_APK_EXTENSIONS
        private val MOUNTABLE_IMAGE_EXTENSIONS = setOf("img", "simg", "iso", "raw")

        fun hasAllFilesAccess(context: Context): Boolean {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Environment.isExternalStorageManager()
            } else {
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE,
                ) == PackageManager.PERMISSION_GRANTED
            }
        }

        fun formatFileSize(bytes: Long): String {
            if (bytes < 0L) return "0 B"
            if (bytes < 1024L) return "$bytes B"
            val units = arrayOf("KB", "MB", "GB", "TB", "PB")
            var value = bytes.toDouble() / 1024.0
            var unitIndex = 0
            while (value >= 1024.0 && unitIndex < units.lastIndex) {
                value /= 1024.0
                unitIndex++
            }
            return if (value >= 100.0) {
                String.format(Locale.US, "%.0f %s", value, units[unitIndex])
            } else if (value >= 10.0) {
                String.format(Locale.US, "%.1f %s", value, units[unitIndex])
            } else {
                String.format(Locale.US, "%.2f %s", value, units[unitIndex])
            }
        }

        fun getExtension(name: String): String {
            val dot = name.lastIndexOf('.')
            return if (dot > 0 && dot < name.lastIndex) {
                name.substring(dot + 1).lowercase(Locale.ROOT)
            } else {
                ""
            }
        }

        fun resolveMimeType(name: String, isDirectory: Boolean = false): String {
            if (isDirectory) return "resource/folder"
            val lower = name.lowercase(Locale.ROOT)
            when {
                lower.endsWith(".tar.gz") -> return "application/gzip"
                lower.endsWith(".tar.bz2") -> return "application/x-bzip2"
                lower.endsWith(".tar.xz") -> return "application/x-xz"
                lower.endsWith(".tar.zst") -> return "application/zstd"
            }
            val ext = getExtension(lower)
            if (ext.isEmpty()) return "application/octet-stream"
            return when (ext) {
                // Packages
                "apk" -> "application/vnd.android.package-archive"
                "apks", "xapk", "apkm" -> "application/zip"

                // Video
                "mp4", "m4v" -> "video/mp4"
                "mkv" -> "video/x-matroska"
                "webm" -> "video/webm"
                "avi" -> "video/x-msvideo"
                "mov" -> "video/quicktime"
                "3gp" -> "video/3gpp"
                "ts" -> "video/mp2t"
                "flv" -> "video/x-flv"
                "wmv" -> "video/x-ms-wmv"
                "mpeg", "mpg" -> "video/mpeg"

                // Audio
                "mp3" -> "audio/mpeg"
                "flac" -> "audio/flac"
                "wav" -> "audio/wav"
                "ogg" -> "audio/ogg"
                "opus" -> "audio/opus"
                "m4a" -> "audio/mp4"
                "aac" -> "audio/aac"
                "amr" -> "audio/amr"
                "wma" -> "audio/x-ms-wma"
                "aiff" -> "audio/aiff"
                "mid", "midi" -> "audio/midi"

                // Images
                "jpg", "jpeg" -> "image/jpeg"
                "png" -> "image/png"
                "gif" -> "image/gif"
                "webp" -> "image/webp"
                "bmp" -> "image/bmp"
                "heic" -> "image/heic"
                "heif" -> "image/heif"
                "avif" -> "image/avif"
                "svg" -> "image/svg+xml"
                "ico" -> "image/x-icon"
                "dng" -> "image/x-adobe-dng"

                // Documents
                "pdf" -> "application/pdf"
                "doc" -> "application/msword"
                "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
                "xls" -> "application/vnd.ms-excel"
                "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
                "ppt" -> "application/vnd.ms-powerpoint"
                "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
                "epub" -> "application/epub+zip"
                "rtf" -> "application/rtf"
                "csv" -> "text/csv"
                "txt" -> "text/plain"
                "html", "htm" -> "text/html"
                "xml" -> "application/xml"
                "css" -> "text/css"

                // Code & Config
                "md", "markdown" -> "text/markdown"
                "json" -> "application/json"
                "yaml", "yml" -> "application/x-yaml"
                "toml" -> "application/toml"
                "sh", "bash", "zsh" -> "text/x-shellscript"
                "ini", "cfg", "conf", "prop", "properties", "log", "kt", "kts", "java",
                "py", "c", "cc", "cpp", "h", "hpp", "rs", "go", "js", "jsx", "tsx", "sql",
                "gradle", "bp", "mk", "rc" -> "text/plain"

                // Archives & Disk Images
                "zip", "jar", "cbz" -> "application/zip"
                "7z" -> "application/x-7z-compressed"
                "rar", "cbr" -> "application/vnd.rar"
                "tar" -> "application/x-tar"
                "gz", "tgz" -> "application/gzip"
                "bz2", "tbz2" -> "application/x-bzip2"
                "xz", "txz" -> "application/x-xz"
                "lzma", "tlz" -> "application/x-lzma"
                "lz4" -> "application/x-lz4"
                "zst", "tzst" -> "application/zstd"
                "iso", "udf" -> "application/x-iso9660-image"
                "wim", "esd", "swm" -> "application/x-ms-wim"
                "img", "simg", "raw" -> "application/octet-stream"
                "br" -> "application/x-brotli"
                "dat" -> "application/octet-stream"
                "cab" -> "application/vnd.ms-cab-compressed"
                "cpio" -> "application/x-cpio"

                else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
                    ?: "application/octet-stream"
            }
        }

        fun getMimeType(name: String, isDirectory: Boolean = false): String =
            resolveMimeType(name, isDirectory)

        fun isImageFile(item: FileItem): Boolean = !item.isDirectory && isImageFile(item.name)
        fun isImageFile(name: String): Boolean = getExtension(name) in IMAGE_EXTENSIONS

        fun isVideoFile(item: FileItem): Boolean = !item.isDirectory && isVideoFile(item.name)
        fun isVideoFile(name: String): Boolean = getExtension(name) in VIDEO_EXTENSIONS

        fun isAudioFile(item: FileItem): Boolean = !item.isDirectory && isAudioFile(item.name)
        fun isAudioFile(name: String): Boolean = getExtension(name) in AUDIO_EXTENSIONS

        fun isTextEditable(item: FileItem): Boolean = !item.isDirectory && isTextEditable(item.name)
        fun isTextEditable(name: String): Boolean {
            val ext = getExtension(name)
            if (ext in TEXT_EXTENSIONS) return true
            val lower = name.lowercase(Locale.ROOT)
            return lower == "makefile" || lower == "dockerfile" || lower == "readme" ||
                lower == "license" || lower == "changelog"
        }

        fun isSupportedArchive(item: FileItem): Boolean =
            !item.isDirectory && isSupportedArchive(item.name)

        fun isSupportedArchive(name: String): Boolean {
            val lower = name.lowercase(Locale.ROOT)
            if (lower == "payload.bin") return true
            val ext = getExtension(lower)
            return ext in SUPPORTED_ARCHIVE_EXTENSIONS
        }

        fun isZipArchive(item: FileItem): Boolean = isSupportedArchive(item)
        fun isZipArchive(name: String): Boolean = isSupportedArchive(name)

        fun isApkPackage(item: FileItem): Boolean = !item.isDirectory && isApkPackage(item.name)
        fun isApkPackage(name: String): Boolean = getExtension(name) in APK_PACKAGE_EXTENSIONS

        fun isSplitApkBundle(item: FileItem): Boolean = !item.isDirectory && isSplitApkBundle(item.name)
        fun isSplitApkBundle(name: String): Boolean = getExtension(name) in SPLIT_APK_EXTENSIONS

        fun isApkFile(item: FileItem): Boolean = isApkPackage(item) || isSplitApkBundle(item)
        fun isApkFile(name: String): Boolean = getExtension(name) in APK_EXTENSIONS

        fun isMountableImage(item: FileItem): Boolean = !item.isDirectory && isMountableImage(item.name)
        fun isMountableImage(name: String): Boolean = getExtension(name) in MOUNTABLE_IMAGE_EXTENSIONS

        fun isOtaBlockOrBrFile(item: FileItem): Boolean =
            !item.isDirectory && OtaBlockImageEngine.isOtaBlockOrBrFile(item.name)
        fun isOtaBlockOrBrFile(name: String): Boolean =
            OtaBlockImageEngine.isOtaBlockOrBrFile(name)

        fun isSymlink(file: File): Boolean = try {
            val st = Os.lstat(file.path)
            OsConstants.S_ISLNK(st.st_mode)
        } catch (_: ErrnoException) {
            false
        }

        fun formatPosixPermissions(mode: Int): String {
            val chars = CharArray(9)
            chars[0] = if ((mode and OsConstants.S_IRUSR) != 0) 'r' else '-'
            chars[1] = if ((mode and OsConstants.S_IWUSR) != 0) 'w' else '-'
            chars[2] = if ((mode and OsConstants.S_IXUSR) != 0) 'x' else '-'
            chars[3] = if ((mode and OsConstants.S_IRGRP) != 0) 'r' else '-'
            chars[4] = if ((mode and OsConstants.S_IWGRP) != 0) 'w' else '-'
            chars[5] = if ((mode and OsConstants.S_IXGRP) != 0) 'x' else '-'
            chars[6] = if ((mode and OsConstants.S_IROTH) != 0) 'r' else '-'
            chars[7] = if ((mode and OsConstants.S_IWOTH) != 0) 'w' else '-'
            chars[8] = if ((mode and OsConstants.S_IXOTH) != 0) 'x' else '-'
            return String(chars)
        }

        private fun toFileItemFast(parentPath: String, name: String): FileItem {
            val fullPath = if (parentPath == "/") "/$name" else "$parentPath/$name"
            return statToFileItem(fullPath, name, includeChildCount = false)
        }

        private fun statToFileItem(
            fullPath: String,
            name: String,
            includeChildCount: Boolean,
        ): FileItem {
            var isDir = false
            var symlink = false
            var sizeBytes = 0L
            var lastModifiedMillis = 0L
            var perms = ""
            var canRead = true
            var canWrite = true

            try {
                val lst = Os.lstat(fullPath)
                val lmode = lst.st_mode
                symlink = OsConstants.S_ISLNK(lmode)
                if (symlink) {
                    val target = try {
                        Os.stat(fullPath)
                    } catch (_: ErrnoException) {
                        null
                    }
                    if (target != null) {
                        val tmode = target.st_mode
                        isDir = OsConstants.S_ISDIR(tmode)
                        sizeBytes = if (isDir) 0L else target.st_size
                        lastModifiedMillis = target.st_mtim.tv_sec * 1000L + target.st_mtim.tv_nsec / 1_000_000L
                        perms = formatPosixPermissions(tmode)
                        canRead = (tmode and 0b100_100_100) != 0
                        canWrite = (tmode and 0b010_010_010) != 0
                    } else {
                        isDir = false
                        sizeBytes = lst.st_size
                        lastModifiedMillis = lst.st_mtim.tv_sec * 1000L + lst.st_mtim.tv_nsec / 1_000_000L
                        perms = formatPosixPermissions(lmode)
                    }
                } else {
                    isDir = OsConstants.S_ISDIR(lmode)
                    sizeBytes = if (isDir) 0L else lst.st_size
                    lastModifiedMillis = lst.st_mtim.tv_sec * 1000L + lst.st_mtim.tv_nsec / 1_000_000L
                    perms = formatPosixPermissions(lmode)
                    canRead = (lmode and 0b100_100_100) != 0
                    canWrite = (lmode and 0b010_010_010) != 0
                }
            } catch (_: ErrnoException) {
                val file = File(fullPath)
                isDir = file.isDirectory
                sizeBytes = if (isDir) 0L else file.length()
                lastModifiedMillis = file.lastModified()
                canRead = file.canRead()
                canWrite = file.canWrite()
            }

            val ext = if (isDir) "" else getExtension(name)
            val children = if (isDir && includeChildCount) {
                File(fullPath).list()?.size ?: -1
            } else {
                -1
            }

            return FileItem(
                path = fullPath,
                name = name,
                isDirectory = isDir,
                sizeBytes = sizeBytes,
                lastModifiedMillis = lastModifiedMillis,
                extension = ext,
                mimeType = resolveMimeType(name, isDir),
                isHidden = name.startsWith("."),
                isSymlink = symlink,
                childCount = children,
                permissions = perms,
                canRead = canRead,
                canWrite = canWrite,
            )
        }

        fun toFileItem(file: File, includeChildCount: Boolean = false): FileItem {
            val fullPath = file.absolutePath
            val name = file.name.ifEmpty { fullPath }
            return statToFileItem(fullPath, name, includeChildCount = includeChildCount)
        }

        fun sortFileItems(
            items: List<FileItem>,
            sortField: SortField,
            sortOrder: SortOrder,
            foldersFirst: Boolean,
        ): List<FileItem> {
            val baseComparator = Comparator<FileItem> { a, b ->
                val cmp = when (sortField) {
                    SortField.NAME -> a.name.compareTo(b.name, ignoreCase = true)
                    SortField.DATE -> a.lastModifiedMillis.compareTo(b.lastModifiedMillis)
                    SortField.SIZE -> a.sizeBytes.compareTo(b.sizeBytes)
                    SortField.TYPE -> {
                        val extCmp = a.extension.compareTo(b.extension, ignoreCase = true)
                        if (extCmp != 0) extCmp else a.name.compareTo(b.name, ignoreCase = true)
                    }
                }
                val ordered = if (sortOrder == SortOrder.ASC) cmp else -cmp
                if (ordered != 0) ordered else a.name.compareTo(b.name, ignoreCase = true)
            }

            return if (foldersFirst) {
                items.sortedWith(
                    compareByDescending<FileItem> { it.isDirectory }.then(baseComparator),
                )
            } else {
                items.sortedWith(baseComparator)
            }
        }

        internal fun isRestrictedAndroidDir(dir: File): Boolean {
            val normalized = dir.absolutePath.replace('\\', '/')
            return normalized.endsWith("/Android/data") ||
                normalized.endsWith("/Android/obb") ||
                normalized.contains("/Android/data/") ||
                normalized.contains("/Android/obb/")
        }
    }
}
