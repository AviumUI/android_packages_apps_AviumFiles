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
import java.io.File
import java.security.MessageDigest
import java.util.Locale

object SafAccessHelper {

    const val EXTERNAL_STORAGE_AUTHORITY = "com.android.externalstorage.documents"
    private const val PRIMARY_ROOT = "/storage/emulated/0"
    private const val ROOT_DATA_MEDIA_PREFIX = "/data/media/0"
    private const val PRIMARY_DOC_PREFIX = "primary:"

    private val DOCUMENTS_UI_PACKAGES = listOf(
        "com.android.documentsui",
        "com.google.android.documentsui",
    )

    fun normalizePath(path: String): String {
        var clean = path.replace('\\', '/').trim()
        if (clean.length > 1) {
            clean = clean.trimEnd('/')
        }
        if (clean == "/sdcard") {
            return PRIMARY_ROOT
        }
        if (clean.startsWith("/sdcard/")) {
            return PRIMARY_ROOT + clean.removePrefix("/sdcard")
        }
        val extRoot = runCatching {
            @Suppress("DEPRECATION")
            Environment.getExternalStorageDirectory().absolutePath.trimEnd('/')
        }.getOrNull()
        if (!extRoot.isNullOrBlank() && extRoot != PRIMARY_ROOT) {
            if (clean == extRoot) return PRIMARY_ROOT
            if (clean.startsWith("$extRoot/")) {
                return PRIMARY_ROOT + clean.removePrefix(extRoot)
            }
        }
        return clean
    }

    fun isRestrictedAndroidDataPath(path: String): Boolean {
        val norm = normalizePath(path)
        return norm == "$PRIMARY_ROOT/Android/data" ||
            norm == "$PRIMARY_ROOT/Android/obb" ||
            norm.startsWith("$PRIMARY_ROOT/Android/data/") ||
            norm.startsWith("$PRIMARY_ROOT/Android/obb/")
    }

    fun isExactAndroidDataOrObbRoot(path: String): Boolean {
        val norm = normalizePath(path)
        return norm == "$PRIMARY_ROOT/Android/data" || norm == "$PRIMARY_ROOT/Android/obb"
    }

    fun androidDataBaseDirFor(path: String): String {
        val norm = normalizePath(path)
        return if (norm == "$PRIMARY_ROOT/Android/obb" || norm.startsWith("$PRIMARY_ROOT/Android/obb/")) {
            "$PRIMARY_ROOT/Android/obb"
        } else {
            "$PRIMARY_ROOT/Android/data"
        }
    }

    fun extractPackageSegment(path: String): String? {
        val norm = normalizePath(path)
        val remainder = when {
            norm.startsWith("$PRIMARY_ROOT/Android/data/") ->
                norm.removePrefix("$PRIMARY_ROOT/Android/data/")
            norm.startsWith("$PRIMARY_ROOT/Android/obb/") ->
                norm.removePrefix("$PRIMARY_ROOT/Android/obb/")
            else -> return null
        }
        return remainder.substringBefore('/').takeIf { it.isNotBlank() }
    }

    fun toExternalStorageDocId(path: String): String? {
        val norm = normalizePath(path)
        if (norm == PRIMARY_ROOT) return PRIMARY_DOC_PREFIX
        if (norm.startsWith("$PRIMARY_ROOT/")) {
            val rel = norm.removePrefix("$PRIMARY_ROOT/")
            return "$PRIMARY_DOC_PREFIX$rel"
        }
        return null
    }

    fun toRealPathFromDocId(docId: String): String? {
        if (!docId.startsWith(PRIMARY_DOC_PREFIX)) return null
        val rel = docId.removePrefix(PRIMARY_DOC_PREFIX).trim('/')
        return if (rel.isEmpty()) PRIMARY_ROOT else "$PRIMARY_ROOT/$rel"
    }

    fun toRootDataMediaPath(path: String): String? {
        val norm = normalizePath(path)
        if (norm == PRIMARY_ROOT) return ROOT_DATA_MEDIA_PREFIX
        if (norm.startsWith("$PRIMARY_ROOT/")) {
            return ROOT_DATA_MEDIA_PREFIX + norm.removePrefix(PRIMARY_ROOT)
        }
        return null
    }

    fun fromRootDataMediaPath(path: String): String {
        val clean = if (path.length > 1) path.trimEnd('/') else path
        if (clean == ROOT_DATA_MEDIA_PREFIX) return PRIMARY_ROOT
        if (clean.startsWith("$ROOT_DATA_MEDIA_PREFIX/")) {
            return PRIMARY_ROOT + clean.removePrefix(ROOT_DATA_MEDIA_PREFIX)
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
                treeDocId == PRIMARY_DOC_PREFIX -> targetDocId.startsWith(PRIMARY_DOC_PREFIX)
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
        val docUri = DocumentsContract.buildDocumentUri(EXTERNAL_STORAGE_AUTHORITY, docId)
        val rootUri = DocumentsContract.buildRootUri(EXTERNAL_STORAGE_AUTHORITY, "primary")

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
