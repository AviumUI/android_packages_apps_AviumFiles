// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0

package org.avium.files.data

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Environment
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.system.Os
import android.util.Log
import android.widget.Toast
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.coroutines.coroutineContext

enum class ApkInstallRelation { NOT_INSTALLED, UPGRADE, SAME_VERSION, DOWNGRADE }

data class ApkMetadata(
    val filePath: String,
    val fileSizeBytes: Long,
    val isSplitBundle: Boolean,
    val appLabel: String,
    val packageName: String,
    val versionName: String,
    val versionCode: Long,
    val minSdk: Int,
    val targetSdk: Int,
    val installedVersionName: String?,
    val installedVersionCode: Long?,
    val installRelation: ApkInstallRelation,
    val permissions: List<String>,
    val signatureSha256: String,
    val splitEntries: List<String>,
    val icon: ImageBitmap?,
    val nativeAbis: List<String> = emptyList(),
    val signatureMismatch: Boolean = false,
)

sealed class ApkInstallOutcome {
    object Launched : ApkInstallOutcome()
    object NeedsUnknownSourcesPermission : ApkInstallOutcome()
    data class Failed(val message: String) : ApkInstallOutcome()
}

object ApkInspector {
    private const val TAG = "ApkInspector"
    internal const val ACTION_INSTALL_RESULT = "org.avium.files.action.APK_INSTALL_RESULT"
    internal const val EXTRA_SESSION_ID = "org.avium.files.extra.SESSION_ID"
    private const val ICON_MAX_PX = 192
    private val HEX_UPPER = "0123456789ABCDEF".toCharArray()

    suspend fun inspect(context: Context, filePath: String): Result<ApkMetadata> =
        withContext(Dispatchers.IO) {
            runCatching {
                val file = File(filePath)
                if (!file.exists() || !file.isFile) {
                    throw IllegalArgumentException("APK file not found: $filePath")
                }
                val splitByContent = detectIsSplitBundleByContent(file)
                if (splitByContent) {
                    inspectSplitBundle(context, file)
                } else {
                    val staged = ensureApkExtensionForParser(context, file)
                    try {
                        inspectSingleApk(
                            context = context,
                            apkFile = staged.first,
                            displayPath = file.absolutePath,
                            displaySizeBytes = file.length(),
                            isSplitBundle = false,
                            splitEntries = emptyList(),
                        )
                    } finally {
                        if (staged.second) {
                            runCatching { staged.first.delete() }
                        }
                    }
                }
            }
        }

    fun canInstallPackages(context: Context): Boolean {
        return runCatching {
            context.packageManager.canRequestPackageInstalls()
        }.getOrDefault(false)
    }

    fun buildUnknownSourcesIntent(context: Context): Intent {
        return Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}"),
        ).apply {
            if (context !is Activity) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
    }

    suspend fun install(
        context: Context,
        filePath: String,
        onProgress: (Int, Int, String) -> Unit = { _, _, _ -> },
    ): ApkInstallOutcome = withContext(Dispatchers.IO) {
        if (!canInstallPackages(context)) {
            return@withContext ApkInstallOutcome.NeedsUnknownSourcesPermission
        }
        val file = File(filePath)
        if (!file.exists() || !file.isFile) {
            return@withContext ApkInstallOutcome.Failed("APK file not found")
        }
        if (detectIsSplitBundleByContent(file)) {
            installSplitBundle(context, file, onProgress)
        } else {
            installSingleApk(context, file, onProgress)
        }
    }

    private fun installSingleApk(
        context: Context,
        file: File,
        onProgress: (Int, Int, String) -> Unit,
    ): ApkInstallOutcome {
        return try {
            onProgress(0, 1, file.name)
            val installableFile = ensureApkExtensionForInstall(context, file)
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                installableFile,
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            onProgress(1, 1, file.name)
            context.startActivity(intent)
            ApkInstallOutcome.Launched
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to launch single APK install for ${file.name}", t)
            ApkInstallOutcome.Failed(t.message ?: t.javaClass.simpleName)
        }
    }

    /**
     * Sniffs ZIP contents so renamed files like `app.apk.1` or `bundle.apks.1`
     * are accurately classified without relying solely on filename extensions.
     */
    private fun detectIsSplitBundleByContent(file: File): Boolean {
        val byName = FileRepository.isSplitApkBundle(file.name)
        return runCatching {
            ZipFile(file).use { zip ->
                val hasManifest = zip.getEntry("AndroidManifest.xml") != null
                if (hasManifest) return@use false
                val apkEntries = collectApkZipEntries(zip)
                apkEntries.isNotEmpty() || byName
            }
        }.getOrDefault(byName)
    }

    /**
     * Some Android PackageParser/PackageInstaller implementations reject paths
     * that do not end with `.apk` (such as QQ/Chrome `app.apk.1`). Stage a
     * hardlink (0-copy) or cached copy ending in `.apk` when needed.
     */
    private fun ensureApkExtensionForParser(context: Context, file: File): Pair<File, Boolean> {
        if (file.name.lowercase(Locale.ROOT).endsWith(".apk")) {
            return file to false
        }
        val stageDir = File(context.cacheDir, "apk_inspect_stage").apply { mkdirs() }
        val base = file.name.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val staged = File(stageDir, "${base}_${file.length()}.apk")
        if (staged.exists()) staged.delete()
        val linked = runCatching {
            Os.link(file.absolutePath, staged.absolutePath)
            true
        }.getOrDefault(false)
        if (!linked) {
            file.inputStream().use { input ->
                staged.outputStream().use { output -> input.copyTo(output, 65536) }
            }
        }
        return staged to true
    }

    private fun ensureApkExtensionForInstall(context: Context, file: File): File {
        if (file.name.lowercase(Locale.ROOT).endsWith(".apk")) {
            return file
        }
        val stageDir = File(context.cacheDir, "apk_install_stage").apply { mkdirs() }
        // Prune stale staged APKs older than 1 hour
        val cutoff = System.currentTimeMillis() - 3_600_000L
        stageDir.listFiles()?.forEach { old ->
            if (old.lastModified() < cutoff) runCatching { old.delete() }
        }
        val cleanBase = file.name
            .replace(Regex("""\.apk(\.\d+)+$""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("[^a-zA-Z0-9._-]"), "_")
            .ifBlank { "package" }
        val staged = File(stageDir, "${cleanBase}.apk")
        if (staged.exists() && staged.length() == file.length() && staged.lastModified() >= file.lastModified()) {
            return staged
        }
        if (staged.exists()) staged.delete()
        val linked = runCatching {
            Os.link(file.absolutePath, staged.absolutePath)
            true
        }.getOrDefault(false)
        if (!linked) {
            file.inputStream().use { input ->
                staged.outputStream().use { output -> input.copyTo(output, 65536) }
            }
        }
        return staged
    }

    private suspend fun installSplitBundle(
        context: Context,
        bundleFile: File,
        onProgress: (Int, Int, String) -> Unit,
    ): ApkInstallOutcome {
        val installer = context.packageManager.packageInstaller
        var sessionId = -1
        var session: PackageInstaller.Session? = null
        return try {
            ZipFile(bundleFile).use { zip ->
                val allApkEntries = collectApkZipEntries(zip)
                if (allApkEntries.isEmpty()) {
                    return ApkInstallOutcome.Failed("No .apk entries found inside ${bundleFile.name}")
                }
                val xapkManifest = readJsonEntry(zip, "manifest.json")
                val apkEntries = filterCompatibleSplitEntries(allApkEntries, xapkManifest)
                if (apkEntries.isEmpty()) {
                    return ApkInstallOutcome.Failed(
                        "No compatible ABI splits found for ${Build.SUPPORTED_ABIS.joinToString()}",
                    )
                }

                // Best-effort copy of .xapk Android/obb/<pkg>/*.obb assets when writable
                runCatching { copyXapkObbEntriesIfWritable(zip) }

                val params = PackageInstaller.SessionParams(
                    PackageInstaller.SessionParams.MODE_FULL_INSTALL,
                )
                var totalSize = 0L
                var allKnown = true
                for (entry in apkEntries) {
                    if (entry.size > 0L) {
                        totalSize += entry.size
                    } else {
                        allKnown = false
                        break
                    }
                }
                if (allKnown && totalSize > 0L) {
                    params.setSize(totalSize)
                }

                sessionId = installer.createSession(params)
                session = installer.openSession(sessionId)
                val activeSession = session!!
                val buffer = ByteArray(64 * 1024)

                for ((index, entry) in apkEntries.withIndex()) {
                    coroutineContext.ensureActive()
                    val displayName = entry.name.substringAfterLast('/')
                    onProgress(index, apkEntries.size, displayName)
                    val safeName = buildSafeSplitName(index, displayName)
                    val entrySize = if (entry.size >= 0L) entry.size else -1L
                    zip.getInputStream(entry).use { input ->
                        activeSession.openWrite(safeName, 0L, entrySize).use { out ->
                            while (true) {
                                coroutineContext.ensureActive()
                                val read = input.read(buffer)
                                if (read <= 0) break
                                out.write(buffer, 0, read)
                            }
                            activeSession.fsync(out)
                        }
                    }
                }

                onProgress(apkEntries.size, apkEntries.size, bundleFile.name)
                val callbackIntent = Intent(context, ApkInstallResultReceiver::class.java).apply {
                    action = ACTION_INSTALL_RESULT
                    putExtra(EXTRA_SESSION_ID, sessionId)
                }
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        PendingIntent.FLAG_MUTABLE
                    } else {
                        0
                    }
                val statusPendingIntent = PendingIntent.getBroadcast(
                    context,
                    sessionId,
                    callbackIntent,
                    flags,
                )
                activeSession.commit(statusPendingIntent.intentSender)
                activeSession.close()
                session = null
                ApkInstallOutcome.Launched
            }
        } catch (ce: CancellationException) {
            runCatching { session?.abandon() }
            runCatching { session?.close() }
            if (sessionId >= 0) runCatching { installer.abandonSession(sessionId) }
            throw ce
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to install split APK bundle ${bundleFile.name}", t)
            runCatching { session?.abandon() }
            runCatching { session?.close() }
            if (sessionId >= 0) runCatching { installer.abandonSession(sessionId) }
            ApkInstallOutcome.Failed(t.message ?: t.javaClass.simpleName)
        }
    }

    private fun inspectSingleApk(
        context: Context,
        apkFile: File,
        displayPath: String,
        displaySizeBytes: Long,
        isSplitBundle: Boolean,
        splitEntries: List<String>,
    ): ApkMetadata {
        val pm = context.packageManager
        val pkgInfo = getPackageArchiveInfoCompat(pm, apkFile.absolutePath)
            ?: throw IllegalArgumentException("Unable to parse APK package metadata")
        val appInfo = pkgInfo.applicationInfo
        if (appInfo != null) {
            appInfo.sourceDir = apkFile.absolutePath
            appInfo.publicSourceDir = apkFile.absolutePath
        }

        val packageName = pkgInfo.packageName.orEmpty()
        val appLabel = runCatching {
            appInfo?.loadLabel(pm)?.toString()?.trim()
        }.getOrNull().orEmpty().ifEmpty {
            packageName.ifEmpty { File(displayPath).nameWithoutExtension }
        }
        val icon = runCatching {
            appInfo?.loadIcon(pm)?.let { drawableToBitmap(it, ICON_MAX_PX)?.asImageBitmap() }
        }.getOrNull()

        val versionName = pkgInfo.versionName?.trim().orEmpty()
        val versionCode = pkgInfo.longVersionCode
        val minSdk = appInfo?.minSdkVersion ?: 0
        val targetSdk = appInfo?.targetSdkVersion ?: 0
        val permissions = pkgInfo.requestedPermissions
            ?.filterNotNull()
            ?.distinct()
            ?.sorted()
            ?: emptyList()
        val signatureSha256 = extractSignatureSha256(pkgInfo)
        val nativeAbis = scanApkNativeAbis(apkFile)

        val (installedVerName, installedVerCode, relation, installedSigs) =
            resolveInstallRelationWithSignatures(pm, packageName, versionCode)
        val signatureMismatch = relation != ApkInstallRelation.NOT_INSTALLED &&
            signatureSha256.isNotEmpty() &&
            installedSigs.isNotEmpty() &&
            signatureSha256 !in installedSigs

        return ApkMetadata(
            filePath = displayPath,
            fileSizeBytes = displaySizeBytes,
            isSplitBundle = isSplitBundle,
            appLabel = appLabel,
            packageName = packageName,
            versionName = versionName,
            versionCode = versionCode,
            minSdk = minSdk,
            targetSdk = targetSdk,
            installedVersionName = installedVerName,
            installedVersionCode = installedVerCode,
            installRelation = relation,
            permissions = permissions,
            signatureSha256 = signatureSha256,
            splitEntries = splitEntries,
            icon = icon,
            nativeAbis = nativeAbis,
            signatureMismatch = signatureMismatch,
        )
    }

    private fun inspectSplitBundle(context: Context, bundleFile: File): ApkMetadata {
        ZipFile(bundleFile).use { zip ->
            val apkEntries = collectApkZipEntries(zip)
            val splitNames = apkEntries.map { it.name }
            val xapkManifest = readJsonEntry(zip, "manifest.json")
            val xapkIcon = decodeZipImageEntry(zip, "icon.png")

            val preferredBase = selectBaseApkEntry(apkEntries, xapkManifest)
            if (preferredBase != null) {
                val tempFile = File.createTempFile("avium_apk_inspect_", ".apk", context.cacheDir)
                try {
                    zip.getInputStream(preferredBase).use { input ->
                        FileOutputStream(tempFile).use { out ->
                            input.copyTo(out, 64 * 1024)
                            out.flush()
                        }
                    }
                    val parsed = runCatching {
                        inspectSingleApk(
                            context = context,
                            apkFile = tempFile,
                            displayPath = bundleFile.absolutePath,
                            displaySizeBytes = bundleFile.length(),
                            isSplitBundle = true,
                            splitEntries = splitNames,
                        )
                    }.getOrNull()
                    if (parsed != null) {
                        val fallbackLabel = xapkManifest?.optString("name")?.trim().orEmpty()
                        val splitAbis = splitNames.mapNotNull { detectAbiFromSplitName(it) }
                        val mergedAbis = (parsed.nativeAbis + splitAbis).distinct().sorted()
                        return parsed.copy(
                            appLabel = parsed.appLabel.ifBlank { fallbackLabel.ifBlank { bundleFile.nameWithoutExtension } },
                            icon = parsed.icon ?: xapkIcon,
                            nativeAbis = mergedAbis,
                        )
                    }
                } finally {
                    tempFile.delete()
                }
            }

            if (xapkManifest != null) {
                return buildMetadataFromXapkManifest(
                    context = context,
                    bundleFile = bundleFile,
                    manifest = xapkManifest,
                    splitNames = splitNames,
                    icon = xapkIcon,
                )
            }

            throw IllegalArgumentException("No valid APK or manifest.json found in ${bundleFile.name}")
        }
    }

    private fun buildMetadataFromXapkManifest(
        context: Context,
        bundleFile: File,
        manifest: JSONObject,
        splitNames: List<String>,
        icon: ImageBitmap?,
    ): ApkMetadata {
        val packageName = manifest.optString("package_name", "").trim()
        val appLabel = manifest.optString("name", "").trim()
            .ifEmpty { packageName.ifEmpty { bundleFile.nameWithoutExtension } }
        val versionName = manifest.optString("version_name", "").trim()
        val versionCode = manifest.optString("version_code", "").toLongOrNull()
            ?: manifest.optLong("version_code", 0L)
        val minSdk = manifest.optString("min_sdk_version", "").toIntOrNull()
            ?: manifest.optInt("min_sdk_version", 0)
        val targetSdk = manifest.optString("target_sdk_version", "").toIntOrNull()
            ?: manifest.optInt("target_sdk_version", 0)

        val permissions = ArrayList<String>()
        manifest.optJSONArray("permissions")?.let { arr ->
            for (i in 0 until arr.length()) {
                val perm = arr.optString(i).trim()
                if (perm.isNotEmpty()) permissions.add(perm)
            }
        }

        val resolvedSplits = if (splitNames.isNotEmpty()) {
            splitNames
        } else {
            val fromManifest = ArrayList<String>()
            manifest.optJSONArray("split_apks")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i)
                    val fileName = obj?.optString("file")?.trim().orEmpty()
                    if (fileName.isNotEmpty()) fromManifest.add(fileName)
                }
            }
            fromManifest
        }

        val (installedVerName, installedVerCode, relation) =
            resolveInstallRelation(context.packageManager, packageName, versionCode)

        return ApkMetadata(
            filePath = bundleFile.absolutePath,
            fileSizeBytes = bundleFile.length(),
            isSplitBundle = true,
            appLabel = appLabel,
            packageName = packageName,
            versionName = versionName,
            versionCode = versionCode,
            minSdk = minSdk,
            targetSdk = targetSdk,
            installedVersionName = installedVerName,
            installedVersionCode = installedVerCode,
            installRelation = relation,
            permissions = permissions.distinct().sorted(),
            signatureSha256 = "",
            splitEntries = resolvedSplits,
            icon = icon,
            nativeAbis = resolvedSplits.mapNotNull { detectAbiFromSplitName(it) }.distinct().sorted(),
            signatureMismatch = false,
        )
    }

    private fun collectApkZipEntries(zip: ZipFile): List<ZipEntry> {
        val entries = ArrayList<ZipEntry>()
        val enumEntries = zip.entries()
        while (enumEntries.hasMoreElements()) {
            val entry = enumEntries.nextElement()
            if (!entry.isDirectory && entry.name.lowercase(Locale.ROOT).endsWith(".apk")) {
                entries.add(entry)
            }
        }
        return entries.sortedWith(
            compareByDescending<ZipEntry> { isLikelyBaseApkName(it.name) }
                .thenBy { it.name.lowercase(Locale.ROOT) },
        )
    }

    private fun selectBaseApkEntry(entries: List<ZipEntry>, manifest: JSONObject?): ZipEntry? {
        if (entries.isEmpty()) return null
        entries.firstOrNull { isLikelyBaseApkName(it.name) }?.let { return it }
        val pkgName = manifest?.optString("package_name", "")?.trim().orEmpty()
        if (pkgName.isNotEmpty()) {
            entries.firstOrNull {
                it.name.substringAfterLast('/').equals("$pkgName.apk", ignoreCase = true)
            }?.let { return it }
        }
        return entries.first()
    }

    private fun isLikelyBaseApkName(entryName: String): Boolean {
        val fileName = entryName.substringAfterLast('/').lowercase(Locale.ROOT)
        return fileName == "base.apk" || fileName == "base-master.apk"
    }

    private fun readJsonEntry(zip: ZipFile, entryName: String): JSONObject? {
        val entry = zip.getEntry(entryName) ?: return null
        return runCatching {
            zip.getInputStream(entry).bufferedReader(Charsets.UTF_8).use { reader ->
                JSONObject(reader.readText())
            }
        }.getOrNull()
    }

    private fun decodeZipImageEntry(zip: ZipFile, entryName: String): ImageBitmap? {
        val entry = zip.getEntry(entryName) ?: return null
        return runCatching {
            zip.getInputStream(entry).use { input ->
                BitmapFactory.decodeStream(input)?.asImageBitmap()
            }
        }.getOrNull()
    }

    private fun buildSafeSplitName(index: Int, rawName: String): String {
        val cleaned = rawName
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .trim('_')
            .ifEmpty { "split_$index.apk" }
        return "${index}_$cleaned"
    }

    private fun getPackageArchiveInfoCompat(pm: PackageManager, archivePath: String): PackageInfo? {
        val fullFlags = PackageManager.GET_PERMISSIONS or PackageManager.GET_SIGNING_CERTIFICATES
        val primary = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageArchiveInfo(archivePath, PackageManager.PackageInfoFlags.of(fullFlags.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageArchiveInfo(archivePath, fullFlags)
        }
        if (primary != null) return primary

        // Fallback without signing certs in case of unsigned or quirky APK
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageArchiveInfo(
                archivePath,
                PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong()),
            )
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageArchiveInfo(archivePath, PackageManager.GET_PERMISSIONS)
        }
    }

    private data class InstalledRelationInfo(
        val versionName: String?,
        val versionCode: Long?,
        val relation: ApkInstallRelation,
        val signatureSha256Set: Set<String>,
    )

    private fun getInstalledPackageInfoCompat(
        pm: PackageManager,
        packageName: String,
        includeSigning: Boolean = false,
    ): PackageInfo? {
        if (packageName.isBlank()) return null
        val flags = if (includeSigning) PackageManager.GET_SIGNING_CERTIFICATES else 0
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(flags.toLong()))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(packageName, flags)
            }
        } catch (_: PackageManager.NameNotFoundException) {
            null
        } catch (_: Throwable) {
            if (includeSigning) getInstalledPackageInfoCompat(pm, packageName, includeSigning = false) else null
        }
    }

    private fun resolveInstallRelation(
        pm: PackageManager,
        packageName: String,
        targetVersionCode: Long,
    ): Triple<String?, Long?, ApkInstallRelation> {
        val info = resolveInstallRelationWithSignatures(pm, packageName, targetVersionCode)
        return Triple(info.versionName, info.versionCode, info.relation)
    }

    private fun resolveInstallRelationWithSignatures(
        pm: PackageManager,
        packageName: String,
        targetVersionCode: Long,
    ): InstalledRelationInfo {
        val installed = getInstalledPackageInfoCompat(pm, packageName, includeSigning = true)
            ?: return InstalledRelationInfo(null, null, ApkInstallRelation.NOT_INSTALLED, emptySet())
        val installedCode = installed.longVersionCode
        val relation = when {
            targetVersionCode > installedCode -> ApkInstallRelation.UPGRADE
            targetVersionCode == installedCode -> ApkInstallRelation.SAME_VERSION
            else -> ApkInstallRelation.DOWNGRADE
        }
        val sigs = extractAllSignatureSha256(installed)
        return InstalledRelationInfo(installed.versionName, installedCode, relation, sigs)
    }

    private fun extractAllSignatureSha256(pkgInfo: PackageInfo): Set<String> {
        val result = LinkedHashSet<String>()
        val signingInfo = pkgInfo.signingInfo
        val allSigners = buildList {
            signingInfo?.apkContentsSigners?.forEach { add(it) }
            signingInfo?.signingCertificateHistory?.forEach { add(it) }
            if (isEmpty()) {
                @Suppress("DEPRECATION")
                pkgInfo.signatures?.forEach { add(it) }
            }
        }
        for (sig in allSigners) {
            val bytes = sig.toByteArray()
            if (bytes.isNotEmpty()) {
                runCatching {
                    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
                    result.add(formatColonHex(digest))
                }
            }
        }
        return result
    }

    private fun scanApkNativeAbis(apkFile: File): List<String> {
        return runCatching {
            val abis = LinkedHashSet<String>()
            ZipFile(apkFile).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val name = entries.nextElement().name
                    if (name.startsWith("lib/") && name.endsWith(".so")) {
                        val rest = name.removePrefix("lib/")
                        val slash = rest.indexOf('/')
                        if (slash > 0) {
                            val abi = rest.substring(0, slash).trim()
                            if (abi.isNotEmpty()) abis.add(abi)
                        }
                    }
                }
            }
            abis.sorted()
        }.getOrDefault(emptyList())
    }

    private fun detectAbiFromSplitName(entryName: String): String? {
        val lower = entryName.substringAfterLast('/').lowercase(Locale.ROOT)
        if (!lower.endsWith(".apk")) return null
        val stem = lower.removeSuffix(".apk")
        return when {
            stem.contains("arm64_v8a") || stem.contains("arm64-v8a") -> "arm64-v8a"
            stem.contains("armeabi_v7a") || stem.contains("armeabi-v7a") -> "armeabi-v7a"
            Regex("(^|[._-])armeabi([._-]|$)").containsMatchIn(stem) -> "armeabi"
            stem.contains("x86_64") || stem.contains("x86-64") -> "x86_64"
            Regex("(^|[._-])x86([._-]|$)").containsMatchIn(stem) -> "x86"
            stem.contains("riscv64") -> "riscv64"
            else -> null
        }
    }

    private fun filterCompatibleSplitEntries(
        entries: List<ZipEntry>,
        xapkManifest: JSONObject?,
    ): List<ZipEntry> {
        val baseEntry = selectBaseApkEntry(entries, xapkManifest)
        val nonAbiEntries = ArrayList<ZipEntry>()
        val abiGroups = LinkedHashMap<String, MutableList<ZipEntry>>()

        for (entry in entries) {
            if (entry === baseEntry || isLikelyBaseApkName(entry.name)) {
                nonAbiEntries.add(entry)
                continue
            }
            val abi = detectAbiFromSplitName(entry.name)
            if (abi != null) {
                abiGroups.getOrPut(abi) { ArrayList() }.add(entry)
            } else {
                nonAbiEntries.add(entry)
            }
        }

        if (abiGroups.isEmpty()) {
            return entries
        }

        val supportedAbis = Build.SUPPORTED_ABIS?.toList().orEmpty()
        val chosenAbi = supportedAbis.firstOrNull { abi -> abiGroups.containsKey(abi) }
        val result = ArrayList<ZipEntry>(nonAbiEntries.size + 4)
        result.addAll(nonAbiEntries)
        if (chosenAbi != null) {
            result.addAll(abiGroups[chosenAbi].orEmpty())
        }
        return result.sortedWith(
            compareByDescending<ZipEntry> { it === baseEntry || isLikelyBaseApkName(it.name) }
                .thenBy { it.name.lowercase(Locale.ROOT) },
        )
    }

    private suspend fun copyXapkObbEntriesIfWritable(zip: ZipFile) {
        val extRoot = runCatching {
            @Suppress("DEPRECATION")
            Environment.getExternalStorageDirectory()
        }.getOrNull() ?: return
        val obbRootCanonical = File(extRoot, "Android/obb").canonicalPath
        val entries = zip.entries()
        val buffer = ByteArray(64 * 1024)
        while (entries.hasMoreElements()) {
            coroutineContext.ensureActive()
            val entry = entries.nextElement()
            if (entry.isDirectory) continue
            val norm = entry.name.replace('\\', '/').trimStart('/')
            if (!norm.startsWith("Android/obb/", ignoreCase = true) || !norm.lowercase(Locale.ROOT).endsWith(".obb")) {
                continue
            }
            val rel = norm.substring("Android/obb/".length)
            val destFile = File(File(extRoot, "Android/obb"), rel)
            val destCanonical = runCatching { destFile.canonicalPath }.getOrNull() ?: continue
            if (!destCanonical.startsWith("$obbRootCanonical/")) continue
            val parent = destFile.parentFile ?: continue
            if (!parent.exists()) parent.mkdirs()
            if (!parent.canWrite()) continue
            runCatching {
                val temp = File(parent, "${destFile.name}.aviumtmp")
                try {
                    zip.getInputStream(entry).use { input ->
                        BufferedOutputStream(FileOutputStream(temp)).use { output ->
                            while (true) {
                                coroutineContext.ensureActive()
                                val n = input.read(buffer)
                                if (n <= 0) break
                                output.write(buffer, 0, n)
                            }
                            output.flush()
                        }
                    }
                    if (destFile.exists()) destFile.delete()
                    temp.renameTo(destFile)
                } finally {
                    if (temp.exists()) runCatching { temp.delete() }
                }
            }
        }
    }

    suspend fun listInstalledApps(
        context: Context,
        includeSystem: Boolean = false,
    ): List<InstalledAppItem> = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        val packages: List<PackageInfo> = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getInstalledPackages(0)
            }
        }.getOrDefault(emptyList())

        val result = ArrayList<InstalledAppItem>(packages.size)
        for (pkgInfo in packages) {
            coroutineContext.ensureActive()
            val appInfo = pkgInfo.applicationInfo ?: continue
            val pkgName = pkgInfo.packageName ?: continue
            val isSystem = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0 &&
                (appInfo.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0
            if (!includeSystem && isSystem) continue

            val sourceDir = appInfo.publicSourceDir?.takeIf { it.isNotBlank() }
                ?: appInfo.sourceDir?.takeIf { it.isNotBlank() }
                ?: continue
            val splits = (appInfo.splitPublicSourceDirs ?: appInfo.splitSourceDirs)
                ?.filterNotNull()
                ?.filter { it.isNotBlank() }
                ?: emptyList()

            val baseLen = runCatching { File(sourceDir).length().coerceAtLeast(0L) }.getOrDefault(0L)
            val splitsLen = splits.sumOf { s -> runCatching { File(s).length().coerceAtLeast(0L) }.getOrDefault(0L) }
            val appName = runCatching { pm.getApplicationLabel(appInfo).toString().trim() }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?: pkgName

            result.add(
                InstalledAppItem(
                    packageName = pkgName,
                    appName = appName,
                    versionName = pkgInfo.versionName?.trim().orEmpty(),
                    versionCode = pkgInfo.longVersionCode,
                    isSystemApp = isSystem,
                    sourceDir = sourceDir,
                    splitSourceDirs = splits,
                    totalSizeBytes = baseLen + splitsLen,
                ),
            )
        }

        result.sortedWith(
            compareBy<InstalledAppItem>(
                { it.isSystemApp },
                { it.appName.lowercase(Locale.getDefault()) },
                { it.packageName.lowercase(Locale.ROOT) },
            ),
        )
    }

    suspend fun backupInstalledApp(
        context: Context,
        app: InstalledAppItem,
        destDir: File,
        onProgress: (OperationProgress) -> Unit = {},
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val baseFile = File(app.sourceDir)
            if (!baseFile.exists() || !baseFile.isFile) {
                throw IllegalArgumentException("Base APK not readable: ${app.sourceDir}")
            }
            if (!destDir.exists() && !destDir.mkdirs()) {
                throw IllegalStateException("Cannot create backup directory: ${destDir.absolutePath}")
            }

            val safeName = app.appName
                .replace(Regex("[\\\\/:*?\"<>|]"), "_")
                .trim()
                .ifBlank { app.packageName }
            val safeVer = app.versionName
                .replace(Regex("[\\\\/:*?\"<>|]"), "_")
                .trim()
                .ifBlank { app.versionCode.toString() }

            val splitFiles = app.splitSourceDirs.map { File(it) }.filter { it.exists() && it.isFile }
            val isSplit = splitFiles.isNotEmpty()
            val desiredFile = File(destDir, if (isSplit) "${safeName}_${safeVer}.apks" else "${safeName}_${safeVer}.apk")
            val tempFile = makeTempBackupFile(desiredFile)
            val totalBytes = (baseFile.length().coerceAtLeast(0L) +
                splitFiles.sumOf { it.length().coerceAtLeast(0L) }).coerceAtLeast(1L)
            val totalFiles = 1 + splitFiles.size
            val buffer = ByteArray(64 * 1024)
            var bytesDone = 0L

            try {
                onProgress(
                    OperationProgress(
                        label = "backup_apk",
                        current = 0,
                        total = totalFiles,
                        currentFileName = desiredFile.name,
                        bytesProcessed = 0L,
                        totalBytes = totalBytes,
                        cancellable = true,
                    ),
                )

                if (!isSplit) {
                    BufferedInputStream(FileInputStream(baseFile)).use { input ->
                        BufferedOutputStream(FileOutputStream(tempFile)).use { output ->
                            while (true) {
                                coroutineContext.ensureActive()
                                val n = input.read(buffer)
                                if (n <= 0) break
                                output.write(buffer, 0, n)
                                bytesDone += n
                                onProgress(
                                    OperationProgress(
                                        label = "backup_apk",
                                        current = 0,
                                        total = 1,
                                        currentFileName = desiredFile.name,
                                        bytesProcessed = bytesDone,
                                        totalBytes = totalBytes,
                                        cancellable = true,
                                    ),
                                )
                            }
                            output.flush()
                        }
                    }
                } else {
                    val allEntries = ArrayList<Pair<File, String>>(totalFiles)
                    allEntries.add(baseFile to "base.apk")
                    val usedNames = HashSet<String>().apply { add("base.apk") }
                    for ((idx, split) in splitFiles.withIndex()) {
                        var entryName = split.name.ifBlank { "split_$idx.apk" }
                        if (!entryName.lowercase(Locale.ROOT).endsWith(".apk")) {
                            entryName = "$entryName.apk"
                        }
                        if (!usedNames.add(entryName)) {
                            entryName = "split_${idx}_$entryName"
                            usedNames.add(entryName)
                        }
                        allEntries.add(split to entryName)
                    }

                    ZipOutputStream(BufferedOutputStream(FileOutputStream(tempFile))).use { zos ->
                        zos.setLevel(Deflater.NO_COMPRESSION)
                        for ((idx, pair) in allEntries.withIndex()) {
                            coroutineContext.ensureActive()
                            val (srcApk, entryName) = pair
                            zos.putNextEntry(ZipEntry(entryName).apply { time = srcApk.lastModified() })
                            BufferedInputStream(FileInputStream(srcApk)).use { input ->
                                while (true) {
                                    coroutineContext.ensureActive()
                                    val n = input.read(buffer)
                                    if (n <= 0) break
                                    zos.write(buffer, 0, n)
                                    bytesDone += n
                                    onProgress(
                                        OperationProgress(
                                            label = "backup_apk",
                                            current = idx,
                                            total = totalFiles,
                                            currentFileName = entryName,
                                            bytesProcessed = bytesDone,
                                            totalBytes = totalBytes,
                                            cancellable = true,
                                        ),
                                    )
                                }
                            }
                            zos.closeEntry()
                        }
                    }
                }

                val committed = commitBackupTempFile(tempFile, desiredFile)
                onProgress(
                    OperationProgress(
                        label = "backup_apk",
                        current = totalFiles,
                        total = totalFiles,
                        currentFileName = committed.name,
                        bytesProcessed = totalBytes,
                        totalBytes = totalBytes,
                        etaSeconds = 0L,
                        cancellable = true,
                    ),
                )
                committed
            } catch (t: Throwable) {
                runCatching { tempFile.delete() }
                throw t
            }
        }
    }

    private fun makeTempBackupFile(destFile: File): File {
        val parent = destFile.parentFile ?: File(".")
        var candidate = File(parent, "${destFile.name}.aviumtmp")
        var idx = 1
        while (candidate.exists()) {
            candidate = File(parent, "${destFile.name}.aviumtmp.$idx")
            idx++
        }
        return candidate
    }

    private fun commitBackupTempFile(tempFile: File, desiredDest: File): File {
        var finalDest = desiredDest
        if (finalDest.exists()) {
            val parent = desiredDest.parentFile ?: File(".")
            val name = desiredDest.name
            val dot = name.lastIndexOf('.')
            val stem = if (dot > 0) name.substring(0, dot) else name
            val ext = if (dot > 0) name.substring(dot) else ""
            var counter = 1
            while (finalDest.exists()) {
                finalDest = File(parent, "$stem ($counter)$ext")
                counter++
            }
        }
        if (tempFile.renameTo(finalDest)) return finalDest
        FileInputStream(tempFile).use { input ->
            FileOutputStream(finalDest).use { output ->
                input.copyTo(output, 64 * 1024)
                output.flush()
            }
        }
        runCatching { tempFile.delete() }
        return finalDest
    }

    private fun extractSignatureSha256(pkgInfo: PackageInfo): String {
        val signingInfo = pkgInfo.signingInfo
        val certBytes: ByteArray? = signingInfo?.apkContentsSigners?.firstOrNull()?.toByteArray()
            ?: signingInfo?.signingCertificateHistory?.firstOrNull()?.toByteArray()
            ?: run {
                @Suppress("DEPRECATION")
                pkgInfo.signatures?.firstOrNull()?.toByteArray()
            }
        if (certBytes == null || certBytes.isEmpty()) return ""
        return runCatching {
            val digest = MessageDigest.getInstance("SHA-256").digest(certBytes)
            formatColonHex(digest)
        }.getOrDefault("")
    }

    private fun formatColonHex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 3)
        for (i in bytes.indices) {
            if (i > 0) sb.append(':')
            val v = bytes[i].toInt() and 0xFF
            sb.append(HEX_UPPER[v ushr 4])
            sb.append(HEX_UPPER[v and 0x0F])
        }
        return sb.toString()
    }

    private fun drawableToBitmap(drawable: Drawable, maxPx: Int): Bitmap? {
        if (drawable is BitmapDrawable) {
            val existing = drawable.bitmap
            if (existing != null && !existing.isRecycled) {
                if (existing.width <= maxPx && existing.height <= maxPx) {
                    return existing
                }
                val scale = maxPx.toFloat() / maxOf(existing.width, existing.height).toFloat()
                val w = (existing.width * scale).toInt().coerceAtLeast(1)
                val h = (existing.height * scale).toInt().coerceAtLeast(1)
                return Bitmap.createScaledBitmap(existing, w, h, true)
            }
        }
        val intrinsicW = drawable.intrinsicWidth.takeIf { it > 0 } ?: maxPx
        val intrinsicH = drawable.intrinsicHeight.takeIf { it > 0 } ?: maxPx
        val w = intrinsicW.coerceAtMost(maxPx).coerceAtLeast(1)
        val h = intrinsicH.coerceAtMost(maxPx).coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, w, h)
        drawable.draw(canvas)
        return bitmap
    }
}

class ApkInstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(
            PackageInstaller.EXTRA_STATUS,
            PackageInstaller.STATUS_FAILURE,
        )
        val statusMessage = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirmIntent: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                }
                if (confirmIntent != null) {
                    confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    runCatching {
                        context.startActivity(confirmIntent)
                    }.onFailure { err ->
                        Log.e("ApkInstallReceiver", "Failed to launch user confirmation", err)
                    }
                }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                val pkg = intent.getStringExtra(PackageInstaller.EXTRA_PACKAGE_NAME)
                Log.i("ApkInstallReceiver", "Split APK install succeeded: $pkg")
                val msg = if (!pkg.isNullOrBlank()) {
                    "Installed $pkg"
                } else {
                    "Installation succeeded"
                }
                runCatching {
                    Toast.makeText(context.applicationContext, msg, Toast.LENGTH_SHORT).show()
                }
            }
            PackageInstaller.STATUS_FAILURE_ABORTED -> {
                Log.i("ApkInstallReceiver", "Split APK install cancelled by user")
                runCatching {
                    Toast.makeText(context.applicationContext, "Installation cancelled", Toast.LENGTH_SHORT).show()
                }
            }
            else -> {
                Log.w("ApkInstallReceiver", "Split APK install failed ($status): $statusMessage")
                val reason = statusMessage?.takeIf { it.isNotBlank() } ?: when (status) {
                    PackageInstaller.STATUS_FAILURE_BLOCKED -> "Installation blocked"
                    PackageInstaller.STATUS_FAILURE_CONFLICT -> "Package conflict or signature mismatch"
                    PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "Incompatible package or ABI"
                    PackageInstaller.STATUS_FAILURE_INVALID -> "Invalid APK package"
                    PackageInstaller.STATUS_FAILURE_STORAGE -> "Insufficient storage space"
                    else -> "Installation failed (code $status)"
                }
                runCatching {
                    Toast.makeText(context.applicationContext, reason, Toast.LENGTH_LONG).show()
                }
            }
        }
    }
}
