// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0

package org.avium.files.data

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Locale
import kotlin.coroutines.coroutineContext

object SafAccessHelper {

    const val EXTERNAL_STORAGE_AUTHORITY = "com.android.externalstorage.documents"
    private const val FALLBACK_PRIMARY_ROOT = "/storage/emulated/0"
    private const val PRIMARY_DOC_PREFIX = "primary:"
    private val EMULATED_STORAGE_REGEX = Regex("^/storage/emulated/(\\d+)(/.*)?$")
    private val EXTERNAL_UUID_STORAGE_REGEX = Regex("^/storage/([A-Za-z0-9._-]+)(/.*)?$")
    private val DATA_MEDIA_REGEX = Regex("^/data/media/(\\d+)(/.*)?$")
    private val ANDROID_RESTRICTED_REGEX = Regex("^(/storage/emulated/\\d+|/storage/(?!emulated(?:/|$)|self(?:/|$))[A-Za-z0-9._-]+)/Android/(data|obb)(/.*)?$")

    private val DOCUMENTS_UI_PACKAGES = listOf(
        "com.android.documentsui",
        "com.google.android.documentsui",
    )

    private fun primaryStorageRoot(): String {
        val extRoot = runCatching {
            @Suppress("DEPRECATION")
            Environment.getExternalStorageDirectory().absolutePath.trimEnd('/')
        }.getOrNull()
        return if (!extRoot.isNullOrBlank()) extRoot else FALLBACK_PRIMARY_ROOT
    }

    fun normalizePath(path: String): String {
        var clean = path.replace('\\', '/').trim()
        if (clean.length > 1) {
            clean = clean.trimEnd('/')
        }
        val primary = primaryStorageRoot()
        if (clean == "/sdcard" || clean == "/storage/self/primary") {
            return primary
        }
        if (clean.startsWith("/sdcard/")) {
            return primary + clean.removePrefix("/sdcard")
        }
        if (clean.startsWith("/storage/self/primary/")) {
            return primary + clean.removePrefix("/storage/self/primary")
        }
        return clean
    }

    fun isRestrictedAndroidDataPath(path: String): Boolean {
        val norm = normalizePath(path)
        return ANDROID_RESTRICTED_REGEX.matches(norm)
    }

    fun isExactAndroidDataOrObbRoot(path: String): Boolean {
        val norm = normalizePath(path)
        val match = ANDROID_RESTRICTED_REGEX.matchEntire(norm) ?: return false
        return match.groupValues[3].isEmpty()
    }

    fun androidDataBaseDirFor(path: String): String {
        val norm = normalizePath(path)
        val match = ANDROID_RESTRICTED_REGEX.matchEntire(norm)
        if (match != null) {
            val volRoot = match.groupValues[1]
            val kind = match.groupValues[2]
            return "$volRoot/Android/$kind"
        }
        return "${primaryStorageRoot()}/Android/data"
    }

    fun extractPackageSegment(path: String): String? {
        val norm = normalizePath(path)
        val match = ANDROID_RESTRICTED_REGEX.matchEntire(norm) ?: return null
        val tail = match.groupValues[3].trimStart('/')
        return tail.substringBefore('/').takeIf { it.isNotBlank() }
    }

    fun toExternalStorageDocId(path: String): String? {
        val norm = normalizePath(path)
        val primary = primaryStorageRoot()
        if (norm == primary) return PRIMARY_DOC_PREFIX
        if (norm.startsWith("$primary/")) {
            val rel = norm.removePrefix("$primary/")
            return "$PRIMARY_DOC_PREFIX$rel"
        }
        val emuMatch = EMULATED_STORAGE_REGEX.matchEntire(norm)
        if (emuMatch != null) {
            val rel = emuMatch.groupValues[2].trimStart('/')
            return "$PRIMARY_DOC_PREFIX$rel"
        }
        val uuidMatch = EXTERNAL_UUID_STORAGE_REGEX.matchEntire(norm)
        if (uuidMatch != null) {
            val volId = uuidMatch.groupValues[1]
            if (volId != "emulated" && volId != "self") {
                val rel = uuidMatch.groupValues[2].trimStart('/')
                return "$volId:$rel"
            }
        }
        return null
    }

    fun toRealPathFromDocId(docId: String): String? {
        if (docId.startsWith("raw:")) {
            val rawPath = docId.removePrefix("raw:").trim()
            return rawPath.takeIf { it.startsWith("/") }?.let { normalizePath(it) }
        }
        val colon = docId.indexOf(':')
        if (colon <= 0) return null
        val volId = docId.substring(0, colon)
        val rel = docId.substring(colon + 1).trim('/')
        return if (volId.equals("primary", ignoreCase = true)) {
            val primary = primaryStorageRoot()
            if (rel.isEmpty()) primary else "$primary/$rel"
        } else {
            if (rel.isEmpty()) "/storage/$volId" else "/storage/$volId/$rel"
        }
    }

    fun resolveContentFolderPath(context: Context, uri: Uri): String? {
        if (uri.scheme.equals("file", ignoreCase = true)) {
            return uri.path?.takeIf { it.isNotBlank() }?.let { normalizePath(it) }
        }
        val docId = runCatching {
            when {
                DocumentsContract.isDocumentUri(context, uri) -> DocumentsContract.getDocumentId(uri)
                DocumentsContract.isTreeUri(uri) -> DocumentsContract.getTreeDocumentId(uri)
                else -> null
            }
        }.getOrNull()
        if (!docId.isNullOrBlank()) {
            toRealPathFromDocId(docId)?.let { return it }
        }
        if (uri.authority == EXTERNAL_STORAGE_AUTHORITY) {
            val fallbackId = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull()
                ?: uri.lastPathSegment
            if (!fallbackId.isNullOrBlank()) {
                toRealPathFromDocId(fallbackId)?.let { return it }
            }
        }
        return null
    }

    fun toRootDataMediaPath(path: String): String? {
        val norm = normalizePath(path)
        val emuMatch = EMULATED_STORAGE_REGEX.matchEntire(norm)
        if (emuMatch != null) {
            val userId = emuMatch.groupValues[1]
            val tail = emuMatch.groupValues[2]
            return "/data/media/$userId$tail"
        }
        return null
    }

    fun fromRootDataMediaPath(path: String): String {
        val clean = if (path.length > 1) path.trimEnd('/') else path
        val match = DATA_MEDIA_REGEX.matchEntire(clean)
        if (match != null) {
            val userId = match.groupValues[1]
            val tail = match.groupValues[2]
            return "/storage/emulated/$userId$tail"
        }
        return clean
    }

    fun findPersistedTreeForPath(context: Context, targetPath: String): Uri? {
        val targetDocId = toExternalStorageDocId(targetPath) ?: return null
        val perms = runCatching { context.contentResolver.persistedUriPermissions }
            .getOrDefault(emptyList())

        var bestUri: Uri? = null
        var bestLength = -1
        var bestWritable = false

        for (perm in perms) {
            if (!perm.isReadPermission) continue
            val uri = perm.uri
            if (uri.authority != EXTERNAL_STORAGE_AUTHORITY) continue
            val treeDocId = runCatching { DocumentsContract.getTreeDocumentId(uri) }
                .getOrNull()
                ?.trimEnd('/')
                ?: continue

            val matches = when {
                treeDocId.endsWith(":") -> targetDocId.startsWith(treeDocId)
                targetDocId == treeDocId -> true
                targetDocId.startsWith("$treeDocId/") -> true
                else -> false
            }
            if (!matches) continue

            val len = treeDocId.length
            val writable = perm.isWritePermission
            if (len > bestLength || (len == bestLength && writable && !bestWritable)) {
                bestUri = uri
                bestLength = len
                bestWritable = writable
            }
        }
        return bestUri
    }

    fun listPersistedSubdirPaths(context: Context, parentPath: String): List<String> {
        val parentNorm = normalizePath(parentPath)
        val prefix = "$parentNorm/"
        val perms = runCatching { context.contentResolver.persistedUriPermissions }
            .getOrDefault(emptyList())

        val paths = LinkedHashSet<String>()
        for (perm in perms) {
            if (!perm.isReadPermission) continue
            val uri = perm.uri
            if (uri.authority != EXTERNAL_STORAGE_AUTHORITY) continue
            val treeDocId = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull()
                ?: continue
            val realPath = toRealPathFromDocId(treeDocId) ?: continue
            if (realPath.startsWith(prefix)) {
                paths.add(realPath)
            }
        }
        return paths.sortedBy { it.lowercase(Locale.ROOT) }
    }

    fun buildOpenTreeIntent(targetPath: String): Intent {
        val docId = toExternalStorageDocId(targetPath) ?: "${PRIMARY_DOC_PREFIX}Android/data"
        val initialUri = DocumentsContract.buildDocumentUri(EXTERNAL_STORAGE_AUTHORITY, docId)
        return Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            putExtra(DocumentsContract.EXTRA_INITIAL_URI, initialUri)
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PREFIX_URI_PERMISSION,
            )
        }
    }

    fun buildOpenSystemFilesIntent(context: Context, targetPath: String): Intent? {
        val pm = context.packageManager
        val docId = toExternalStorageDocId(targetPath) ?: "${PRIMARY_DOC_PREFIX}Android/data"
        val rootId = docId.substringBefore(':').ifBlank { "primary" }
        val docUri = DocumentsContract.buildDocumentUri(EXTERNAL_STORAGE_AUTHORITY, docId)
        val rootUri = DocumentsContract.buildRootUri(EXTERNAL_STORAGE_AUTHORITY, rootId)

        val candidates = ArrayList<Intent>()
        for (pkg in DOCUMENTS_UI_PACKAGES) {
            candidates.add(
                Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(docUri, DocumentsContract.Document.MIME_TYPE_DIR)
                    setPackage(pkg)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                },
            )
            candidates.add(
                Intent(Intent.ACTION_VIEW, docUri).apply {
                    setPackage(pkg)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                },
            )
            candidates.add(
                Intent(Intent.ACTION_VIEW, rootUri).apply {
                    setPackage(pkg)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                },
            )
            pm.getLaunchIntentForPackage(pkg)?.let { candidates.add(it) }
        }

        candidates.add(
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(docUri, DocumentsContract.Document.MIME_TYPE_DIR)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            },
        )
        candidates.add(
            Intent(Intent.ACTION_VIEW, rootUri).apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            },
        )

        for (candidate in candidates) {
            val resolved = resolveActivityCompat(pm, candidate)
            if (resolved) {
                return candidate
            }
        }
        return null
    }

    fun persistTreeGrant(context: Context, uri: Uri): String? {
        val rwFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        runCatching {
            context.contentResolver.takePersistableUriPermission(uri, rwFlags)
        }.onFailure {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
        }
        val treeDocId = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull()
        return treeDocId?.let { toRealPathFromDocId(it) }
    }

    fun listSafDirectory(
        context: Context,
        treeUri: Uri,
        targetPath: String,
        showHidden: Boolean,
        sortField: SortField = SortField.NAME,
        sortOrder: SortOrder = SortOrder.ASC,
        foldersFirst: Boolean = true,
    ): Result<List<FileItem>> = runCatching {
        val docId = toExternalStorageDocId(targetPath)
            ?: throw IllegalArgumentException("Unsupported SAF path: $targetPath")
        val parentNorm = normalizePath(targetPath)
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            DocumentsContract.Document.COLUMN_FLAGS,
        )

        val items = ArrayList<FileItem>()
        val cursor = context.contentResolver.query(childrenUri, projection, null, null, null)
            ?: throw IllegalStateException("SAF query returned null for $targetPath")

        cursor.use { c ->
            val idIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            val sizeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
            val modIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
            val flagsIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_FLAGS)

            while (c.moveToNext()) {
                val childDocId = if (idIdx >= 0) c.getString(idIdx) else null
                val displayName = if (nameIdx >= 0) c.getString(nameIdx) else null
                if (displayName.isNullOrBlank()) continue
                val hidden = displayName.startsWith(".")
                if (!showHidden && hidden) continue

                val rawMime = if (mimeIdx >= 0) c.getString(mimeIdx).orEmpty() else ""
                val isDir = rawMime == DocumentsContract.Document.MIME_TYPE_DIR
                val sizeBytes = if (isDir || sizeIdx < 0 || c.isNull(sizeIdx)) {
                    0L
                } else {
                    c.getLong(sizeIdx).coerceAtLeast(0L)
                }
                val lastMod = if (modIdx < 0 || c.isNull(modIdx)) {
                    0L
                } else {
                    c.getLong(modIdx).coerceAtLeast(0L)
                }
                val flags = if (flagsIdx >= 0 && !c.isNull(flagsIdx)) c.getInt(flagsIdx) else 0
                val writable = (flags and (
                    DocumentsContract.Document.FLAG_SUPPORTS_WRITE or
                        DocumentsContract.Document.FLAG_SUPPORTS_DELETE or
                        DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE
                    )) != 0

                val realPath = childDocId?.let { toRealPathFromDocId(it) }
                    ?: "$parentNorm/$displayName"
                val ext = if (isDir) "" else FileRepository.getExtension(displayName)
                val mime = if (isDir) {
                    "resource/folder"
                } else {
                    rawMime.takeIf { it.isNotBlank() && it != "application/octet-stream" }
                        ?: FileRepository.getMimeType(displayName, false)
                }

                items.add(
                    FileItem(
                        path = realPath,
                        name = displayName,
                        isDirectory = isDir,
                        sizeBytes = sizeBytes,
                        lastModifiedMillis = lastMod,
                        extension = ext,
                        mimeType = mime,
                        isHidden = hidden,
                        isSymlink = false,
                        childCount = -1,
                        permissions = "SAF",
                        canRead = true,
                        canWrite = writable,
                    ),
                )
            }
        }

        FileRepository.sortFileItems(items, sortField, sortOrder, foldersFirst)
    }

    fun copySafFileToCache(context: Context, treeUri: Uri, filePath: String): File? {
        return runCatching {
            val docUri = buildDocumentUri(treeUri, filePath) ?: return null
            val fileName = filePath.trimEnd('/').substringAfterLast('/').ifBlank { "file" }
            val keyDir = File(File(context.cacheDir, "saf_cache"), shortPathHash(filePath))
            if (!keyDir.exists()) keyDir.mkdirs()
            val outFile = File(keyDir, fileName)
            context.contentResolver.openInputStream(docUri)?.use { input ->
                outFile.outputStream().use { output ->
                    input.copyTo(output, bufferSize = 64 * 1024)
                    output.flush()
                }
            } ?: return null
            outFile
        }.getOrNull()
    }

    fun readSafTextFile(
        context: Context,
        treeUri: Uri,
        filePath: String,
        maxBytes: Int = 512 * 1024,
    ): Result<Pair<String, Boolean>> = runCatching {
        val docUri = buildDocumentUri(treeUri, filePath)
            ?: throw IllegalArgumentException("Cannot resolve SAF URI for $filePath")
        val limit = maxBytes.coerceAtLeast(1)
        val buffer = ByteArray(limit + 1)
        var totalRead = 0
        context.contentResolver.openInputStream(docUri)?.use { input ->
            while (totalRead < buffer.size) {
                val n = input.read(buffer, totalRead, buffer.size - totalRead)
                if (n <= 0) break
                totalRead += n
            }
        } ?: throw IllegalStateException("Unable to open SAF input stream")
        val truncated = totalRead > limit
        val count = if (truncated) limit else totalRead
        String(buffer, 0, count, Charsets.UTF_8) to truncated
    }

    fun writeSafTextFile(
        context: Context,
        treeUri: Uri,
        filePath: String,
        content: String,
    ): Result<Unit> = runCatching {
        val docUri = buildDocumentUri(treeUri, filePath)
            ?: throw IllegalArgumentException("Cannot resolve SAF URI for $filePath")
        context.contentResolver.openOutputStream(docUri, "wt")?.use { out ->
            out.write(content.toByteArray(Charsets.UTF_8))
            out.flush()
        } ?: throw IllegalStateException("Unable to open SAF output stream")
    }

    fun deleteSafItem(context: Context, treeUri: Uri, targetPath: String): Boolean {
        val docUri = buildDocumentUri(treeUri, targetPath) ?: return false
        return runCatching {
            DocumentsContract.deleteDocument(context.contentResolver, docUri)
        }.getOrDefault(false)
    }

    fun renameSafItem(context: Context, treeUri: Uri, targetPath: String, newName: String): Boolean {
        val docUri = buildDocumentUri(treeUri, targetPath) ?: return false
        return runCatching {
            DocumentsContract.renameDocument(context.contentResolver, docUri, newName) != null
        }.getOrDefault(false)
    }

    fun createSafFolder(context: Context, treeUri: Uri, parentPath: String, name: String): Boolean {
        val parentDocUri = buildDocumentUri(treeUri, parentPath) ?: return false
        return runCatching {
            DocumentsContract.createDocument(
                context.contentResolver,
                parentDocUri,
                DocumentsContract.Document.MIME_TYPE_DIR,
                name,
            ) != null
        }.getOrDefault(false)
    }

    fun createSafFile(context: Context, treeUri: Uri, parentPath: String, name: String): Boolean {
        val parentDocUri = buildDocumentUri(treeUri, parentPath) ?: return false
        val mime = FileRepository.getMimeType(name, isDirectory = false)
        return runCatching {
            DocumentsContract.createDocument(
                context.contentResolver,
                parentDocUri,
                mime,
                name,
            ) != null
        }.getOrDefault(false)
    }

    suspend fun copyFromSafToLocal(
        context: Context,
        srcPath: String,
        destDir: File,
        isMove: Boolean = false,
        conflictResolution: ConflictResolution = ConflictResolution.RENAME,
        isCancelled: () -> Boolean = { false },
        onProgress: (OperationProgress) -> Unit = {},
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            checkSafNotCancelled(isCancelled)
            val normSrc = normalizePath(srcPath)
            val treeUri = findPersistedTreeForPath(context, normSrc)
                ?: throw SecurityException("No persisted SAF permission for $normSrc")
            val srcDocId = toExternalStorageDocId(normSrc)
                ?: throw IllegalArgumentException("Unsupported SAF path: $normSrc")
            val srcDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, srcDocId)

            val meta = querySafDocMeta(context, srcDocUri)
                ?: throw IllegalArgumentException("SAF source not found: $normSrc")

            if (!destDir.exists() && !destDir.mkdirs()) {
                throw IllegalStateException("Cannot create destination directory: ${destDir.absolutePath}")
            }

            val label = if (isMove) "move" else "copy"
            val targetName = meta.displayName.ifBlank { normSrc.substringAfterLast('/') }
            val existing = File(destDir, targetName)
            val targetFile: File = when {
                !existing.exists() -> existing
                conflictResolution == ConflictResolution.SKIP -> return@runCatching existing
                conflictResolution == ConflictResolution.RENAME -> resolveUniqueLocalTarget(destDir, targetName, meta.isDirectory)
                conflictResolution == ConflictResolution.REPLACE -> {
                    existing.deleteRecursively()
                    existing
                }
                conflictResolution == ConflictResolution.MERGE -> {
                    if (meta.isDirectory && existing.isDirectory) {
                        existing
                    } else {
                        existing.deleteRecursively()
                        existing
                    }
                }
                else -> resolveUniqueLocalTarget(destDir, targetName, meta.isDirectory)
            }

            val totalBytes = if (meta.isDirectory) {
                computeSafTreeBytes(context, treeUri, srcDocId, isCancelled)
            } else {
                meta.sizeBytes
            }
            var bytesProcessed = 0L
            val tracker = TransferSpeedTracker()
            var lastEmitNs = 0L

            fun emit(name: String, done: Int, total: Int, force: Boolean = false) {
                val now = System.nanoTime()
                if (!force && lastEmitNs != 0L && (now - lastEmitNs) < 80_000_000L) return
                lastEmitNs = now
                val (speed, eta) = tracker.record(bytesProcessed, totalBytes)
                onProgress(
                    OperationProgress(
                        label = label,
                        current = done,
                        total = total,
                        currentFileName = name,
                        bytesProcessed = bytesProcessed,
                        totalBytes = totalBytes,
                        speedBytesPerSec = speed,
                        etaSeconds = eta,
                        cancellable = true,
                    ),
                )
            }

            emit(targetName, 0, 1, force = true)
            copySafDocToLocalRecursive(
                context = context,
                treeUri = treeUri,
                docId = srcDocId,
                isDirectory = meta.isDirectory,
                destTarget = targetFile,
                conflictResolution = conflictResolution,
                isCancelled = isCancelled,
            ) { delta, activeName ->
                bytesProcessed += delta
                emit(activeName, 0, 1)
            }

            if (isMove) {
                val deleted = runCatching {
                    DocumentsContract.deleteDocument(context.contentResolver, srcDocUri)
                }.getOrDefault(false)
                if (!deleted) {
                    throw IllegalStateException("Copied \"$targetName\" from SAF but failed to remove original")
                }
            }

            val finalBytes = maxOf(bytesProcessed, totalBytes)
            val (finalSpeed, _) = tracker.record(finalBytes, finalBytes)
            onProgress(
                OperationProgress(
                    label = label,
                    current = 1,
                    total = 1,
                    currentFileName = targetFile.name,
                    bytesProcessed = finalBytes,
                    totalBytes = finalBytes,
                    speedBytesPerSec = finalSpeed,
                    etaSeconds = 0L,
                    cancellable = true,
                ),
            )
            targetFile
        }
    }

    suspend fun copyFromLocalToSaf(
        context: Context,
        srcFile: File,
        destSafDir: String,
        isMove: Boolean = false,
        conflictResolution: ConflictResolution = ConflictResolution.RENAME,
        isCancelled: () -> Boolean = { false },
        onProgress: (OperationProgress) -> Unit = {},
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            checkSafNotCancelled(isCancelled)
            if (!srcFile.exists()) {
                throw IllegalArgumentException("Source file not found: ${srcFile.absolutePath}")
            }
            val normDestDir = normalizePath(destSafDir)
            val treeUri = findPersistedTreeForPath(context, normDestDir)
                ?: throw SecurityException("No persisted SAF permission for $normDestDir")
            val destDirDocId = toExternalStorageDocId(normDestDir)
                ?: throw IllegalArgumentException("Unsupported SAF destination path: $normDestDir")

            val label = if (isMove) "move" else "copy"
            val totalBytes = computeLocalTreeBytes(srcFile, isCancelled)
            var bytesProcessed = 0L
            val tracker = TransferSpeedTracker()
            var lastEmitNs = 0L

            fun emit(name: String, done: Int, total: Int, force: Boolean = false) {
                val now = System.nanoTime()
                if (!force && lastEmitNs != 0L && (now - lastEmitNs) < 80_000_000L) return
                lastEmitNs = now
                val (speed, eta) = tracker.record(bytesProcessed, totalBytes)
                onProgress(
                    OperationProgress(
                        label = label,
                        current = done,
                        total = total,
                        currentFileName = name,
                        bytesProcessed = bytesProcessed,
                        totalBytes = totalBytes,
                        speedBytesPerSec = speed,
                        etaSeconds = eta,
                        cancellable = true,
                    ),
                )
            }

            emit(srcFile.name, 0, 1, force = true)
            val createdPath = copyLocalFileToSafRecursive(
                context = context,
                treeUri = treeUri,
                parentDocId = destDirDocId,
                parentRealPath = normDestDir,
                src = srcFile,
                conflictResolution = conflictResolution,
                isCancelled = isCancelled,
            ) { delta, activeName ->
                bytesProcessed += delta
                emit(activeName, 0, 1)
            }

            if (isMove) {
                val deleted = srcFile.deleteRecursively()
                if (!deleted) {
                    throw IllegalStateException("Copied \"${srcFile.name}\" to SAF but failed to remove original")
                }
            }

            val finalBytes = maxOf(bytesProcessed, totalBytes)
            val (finalSpeed, _) = tracker.record(finalBytes, finalBytes)
            onProgress(
                OperationProgress(
                    label = label,
                    current = 1,
                    total = 1,
                    currentFileName = srcFile.name,
                    bytesProcessed = finalBytes,
                    totalBytes = finalBytes,
                    speedBytesPerSec = finalSpeed,
                    etaSeconds = 0L,
                    cancellable = true,
                ),
            )
            createdPath
        }
    }

    private data class SafDocMeta(
        val docId: String,
        val displayName: String,
        val isDirectory: Boolean,
        val sizeBytes: Long,
    )

    private suspend fun checkSafNotCancelled(isCancelled: () -> Boolean) {
        coroutineContext.ensureActive()
        if (isCancelled()) throw CancellationException("SAF operation cancelled")
    }

    private fun querySafDocMeta(context: Context, docUri: Uri): SafDocMeta? {
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
        )
        return runCatching {
            context.contentResolver.query(docUri, projection, null, null, null)?.use { c ->
                if (!c.moveToFirst()) return@use null
                val idIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val sizeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                val id = if (idIdx >= 0) c.getString(idIdx).orEmpty() else ""
                val name = if (nameIdx >= 0) c.getString(nameIdx).orEmpty() else ""
                val mime = if (mimeIdx >= 0) c.getString(mimeIdx).orEmpty() else ""
                val isDir = mime == DocumentsContract.Document.MIME_TYPE_DIR
                val sz = if (isDir || sizeIdx < 0 || c.isNull(sizeIdx)) 0L else c.getLong(sizeIdx).coerceAtLeast(0L)
                SafDocMeta(id, name, isDir, sz)
            }
        }.getOrNull()
    }

    private fun listSafChildrenMeta(context: Context, treeUri: Uri, parentDocId: String): List<SafDocMeta> {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
        )
        val list = ArrayList<SafDocMeta>()
        context.contentResolver.query(childrenUri, projection, null, null, null)?.use { c ->
            val idIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            val sizeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
            while (c.moveToNext()) {
                val id = if (idIdx >= 0) c.getString(idIdx) else null
                val name = if (nameIdx >= 0) c.getString(nameIdx) else null
                if (id.isNullOrBlank() || name.isNullOrBlank()) continue
                val mime = if (mimeIdx >= 0) c.getString(mimeIdx).orEmpty() else ""
                val isDir = mime == DocumentsContract.Document.MIME_TYPE_DIR
                val sz = if (isDir || sizeIdx < 0 || c.isNull(sizeIdx)) 0L else c.getLong(sizeIdx).coerceAtLeast(0L)
                list.add(SafDocMeta(id, name, isDir, sz))
            }
        }
        return list
    }

    private suspend fun computeSafTreeBytes(
        context: Context,
        treeUri: Uri,
        dirDocId: String,
        isCancelled: () -> Boolean,
    ): Long {
        checkSafNotCancelled(isCancelled)
        var total = 0L
        for (child in listSafChildrenMeta(context, treeUri, dirDocId)) {
            checkSafNotCancelled(isCancelled)
            total += if (child.isDirectory) {
                computeSafTreeBytes(context, treeUri, child.docId, isCancelled)
            } else {
                child.sizeBytes
            }
        }
        return total
    }

    private suspend fun computeLocalTreeBytes(root: File, isCancelled: () -> Boolean): Long {
        checkSafNotCancelled(isCancelled)
        if (FileRepository.isSymlink(root)) return 0L
        if (!root.isDirectory) return root.length().coerceAtLeast(0L)
        var sum = 0L
        val children = root.listFiles() ?: return 0L
        for (child in children) {
            sum += computeLocalTreeBytes(child, isCancelled)
        }
        return sum
    }

    private suspend fun copySafDocToLocalRecursive(
        context: Context,
        treeUri: Uri,
        docId: String,
        isDirectory: Boolean,
        destTarget: File,
        conflictResolution: ConflictResolution,
        isCancelled: () -> Boolean,
        onBytes: (Long, String) -> Unit,
    ) {
        checkSafNotCancelled(isCancelled)
        if (isDirectory) {
            if (!destTarget.exists() && !destTarget.mkdirs()) {
                throw IllegalStateException("Failed to create folder: ${destTarget.absolutePath}")
            }
            for (child in listSafChildrenMeta(context, treeUri, docId)) {
                checkSafNotCancelled(isCancelled)
                val childDest = File(destTarget, child.displayName)
                val resolvedChildDest = when {
                    !childDest.exists() -> childDest
                    conflictResolution == ConflictResolution.SKIP -> continue
                    conflictResolution == ConflictResolution.RENAME ->
                        resolveUniqueLocalTarget(destTarget, child.displayName, child.isDirectory)
                    conflictResolution == ConflictResolution.MERGE && child.isDirectory && childDest.isDirectory ->
                        childDest
                    else -> {
                        childDest.deleteRecursively()
                        childDest
                    }
                }
                copySafDocToLocalRecursive(
                    context = context,
                    treeUri = treeUri,
                    docId = child.docId,
                    isDirectory = child.isDirectory,
                    destTarget = resolvedChildDest,
                    conflictResolution = conflictResolution,
                    isCancelled = isCancelled,
                    onBytes = onBytes,
                )
            }
        } else {
            destTarget.parentFile?.mkdirs()
            val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
            val temp = File(destTarget.parentFile ?: File("."), "${destTarget.name}.aviumtmp")
            val buffer = ByteArray(64 * 1024)
            try {
                context.contentResolver.openInputStream(docUri)?.use { input ->
                    BufferedOutputStream(FileOutputStream(temp), buffer.size).use { output ->
                        while (true) {
                            checkSafNotCancelled(isCancelled)
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            onBytes(read.toLong(), destTarget.name)
                        }
                        output.flush()
                    }
                } ?: throw IllegalStateException("Unable to open SAF input stream for ${destTarget.name}")
                if (destTarget.exists()) destTarget.delete()
                if (!temp.renameTo(destTarget)) {
                    FileInputStream(temp).use { ins ->
                        FileOutputStream(destTarget).use { outs ->
                            ins.copyTo(outs, buffer.size)
                            outs.flush()
                        }
                    }
                    runCatching { temp.delete() }
                }
            } catch (t: Throwable) {
                runCatching { temp.delete() }
                throw t
            }
        }
    }

    private suspend fun copyLocalFileToSafRecursive(
        context: Context,
        treeUri: Uri,
        parentDocId: String,
        parentRealPath: String,
        src: File,
        conflictResolution: ConflictResolution,
        isCancelled: () -> Boolean,
        onBytes: (Long, String) -> Unit,
    ): String {
        checkSafNotCancelled(isCancelled)
        val existingChildren = listSafChildrenMeta(context, treeUri, parentDocId)
        val existingByName = existingChildren.associateBy { it.displayName }
        val existingMatch = existingByName[src.name]
        val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId)

        var targetName = src.name
        var reuseDirDocId: String? = null
        if (existingMatch != null) {
            when (conflictResolution) {
                ConflictResolution.SKIP -> {
                    return toRealPathFromDocId(existingMatch.docId) ?: "$parentRealPath/${existingMatch.displayName}"
                }
                ConflictResolution.RENAME -> {
                    targetName = resolveUniqueSafName(existingByName.keys, src.name, src.isDirectory)
                }
                ConflictResolution.REPLACE -> {
                    val existUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, existingMatch.docId)
                    DocumentsContract.deleteDocument(context.contentResolver, existUri)
                }
                ConflictResolution.MERGE -> {
                    if (src.isDirectory && existingMatch.isDirectory) {
                        reuseDirDocId = existingMatch.docId
                    } else {
                        val existUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, existingMatch.docId)
                        DocumentsContract.deleteDocument(context.contentResolver, existUri)
                    }
                }
            }
        }

        if (src.isDirectory) {
            val dirDocId = reuseDirDocId ?: run {
                val createdDirUri = DocumentsContract.createDocument(
                    context.contentResolver,
                    parentDocUri,
                    DocumentsContract.Document.MIME_TYPE_DIR,
                    targetName,
                ) ?: throw IllegalStateException("Failed to create SAF folder \"$targetName\"")
                DocumentsContract.getDocumentId(createdDirUri)
            }
            val dirRealPath = toRealPathFromDocId(dirDocId) ?: "$parentRealPath/$targetName"
            val children = src.listFiles() ?: emptyArray()
            for (child in children) {
                checkSafNotCancelled(isCancelled)
                if (FileRepository.isSymlink(child)) continue
                copyLocalFileToSafRecursive(
                    context = context,
                    treeUri = treeUri,
                    parentDocId = dirDocId,
                    parentRealPath = dirRealPath,
                    src = child,
                    conflictResolution = conflictResolution,
                    isCancelled = isCancelled,
                    onBytes = onBytes,
                )
            }
            return dirRealPath
        } else {
            val mime = FileRepository.getMimeType(targetName, isDirectory = false)
            val createdUri = DocumentsContract.createDocument(
                context.contentResolver,
                parentDocUri,
                mime,
                targetName,
            ) ?: throw IllegalStateException("Failed to create SAF file \"$targetName\"")
            val buffer = ByteArray(64 * 1024)
            try {
                BufferedInputStream(FileInputStream(src), buffer.size).use { input ->
                    context.contentResolver.openOutputStream(createdUri, "wt")?.use { out ->
                        while (true) {
                            checkSafNotCancelled(isCancelled)
                            val read = input.read(buffer)
                            if (read <= 0) break
                            out.write(buffer, 0, read)
                            onBytes(read.toLong(), src.name)
                        }
                        out.flush()
                    } ?: throw IllegalStateException("Unable to open SAF output stream for $targetName")
                }
            } catch (t: Throwable) {
                runCatching { DocumentsContract.deleteDocument(context.contentResolver, createdUri) }
                throw t
            }
            val createdDocId = runCatching { DocumentsContract.getDocumentId(createdUri) }.getOrNull()
            return createdDocId?.let { toRealPathFromDocId(it) } ?: "$parentRealPath/$targetName"
        }
    }

    private fun resolveUniqueLocalTarget(destDir: File, originalName: String, isDir: Boolean): File {
        var candidate = File(destDir, originalName)
        if (!candidate.exists()) return candidate
        val (stem, ext) = FileRepository.splitNameAndExtension(originalName, isDir)
        var counter = 1
        while (candidate.exists()) {
            candidate = File(destDir, "$stem ($counter)$ext")
            counter++
        }
        return candidate
    }

    private fun resolveUniqueSafName(existingNames: Set<String>, originalName: String, isDir: Boolean): String {
        if (originalName !in existingNames) return originalName
        val (stem, ext) = FileRepository.splitNameAndExtension(originalName, isDir)
        var counter = 1
        var candidate = "$stem ($counter)$ext"
        while (candidate in existingNames) {
            counter++
            candidate = "$stem ($counter)$ext"
        }
        return candidate
    }

    fun listInstalledPackagesForAndroidData(context: Context): List<Pair<String, String>> {
        val pm = context.packageManager
        val entries = LinkedHashMap<String, Triple<String, String, Boolean>>()

        val installedApps: List<ApplicationInfo> = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getInstalledApplications(0)
            }
        }.getOrDefault(emptyList())

        for (app in installedApps) {
            val pkg = app.packageName ?: continue
            val label = runCatching { pm.getApplicationLabel(app).toString() }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?: pkg
            val isSystem = (app.flags and ApplicationInfo.FLAG_SYSTEM) != 0 &&
                (app.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0
            entries[pkg] = Triple(pkg, label, isSystem)
        }

        // Also merge launcher activities for standalone installs without QUERY_ALL_PACKAGES
        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val launchable = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(launcherIntent, PackageManager.ResolveInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(launcherIntent, 0)
            }
        }.getOrDefault(emptyList())

        for (ri in launchable) {
            val appInfo = ri.activityInfo?.applicationInfo ?: continue
            val pkg = appInfo.packageName ?: continue
            if (entries.containsKey(pkg)) continue
            val label = runCatching { ri.loadLabel(pm).toString() }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?: pkg
            val isSystem = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0 &&
                (appInfo.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0
            entries[pkg] = Triple(pkg, label, isSystem)
        }

        return entries.values
            .sortedWith(
                compareBy<Triple<String, String, Boolean>>(
                    { it.third }, // user apps first
                    { it.second.lowercase(Locale.getDefault()) },
                    { it.first.lowercase(Locale.ROOT) },
                ),
            )
            .map { it.first to it.second }
    }

    private fun buildDocumentUri(treeUri: Uri, targetPath: String): Uri? {
        val docId = toExternalStorageDocId(targetPath) ?: return null
        return runCatching {
            DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
        }.getOrNull()
    }

    private fun resolveActivityCompat(pm: PackageManager, intent: Intent): Boolean {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.resolveActivity(intent, PackageManager.ResolveInfoFlags.of(0L)) != null
            } else {
                @Suppress("DEPRECATION")
                pm.resolveActivity(intent, 0) != null
            }
        }.getOrDefault(false)
    }

    private fun shortPathHash(path: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(path.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(16)
        for (i in 0 until 8) {
            val v = digest[i].toInt() and 0xFF
            sb.append("0123456789abcdef"[v ushr 4])
            sb.append("0123456789abcdef"[v and 0x0F])
        }
        return sb.toString()
    }
}
