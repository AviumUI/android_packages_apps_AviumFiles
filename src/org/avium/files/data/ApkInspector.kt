// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0

package org.avium.files.data

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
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
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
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
                val apkEntries = collectApkZipEntries(zip)
                if (apkEntries.isEmpty()) {
                    return ApkInstallOutcome.Failed("No .apk entries found inside ${bundleFile.name}")
                }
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

        val (installedVerName, installedVerCode, relation) =
            resolveInstallRelation(pm, packageName, versionCode)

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
                        return parsed.copy(
                            appLabel = parsed.appLabel.ifBlank { fallbackLabel.ifBlank { bundleFile.nameWithoutExtension } },
                            icon = parsed.icon ?: xapkIcon,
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

    private fun getInstalledPackageInfoCompat(pm: PackageManager, packageName: String): PackageInfo? {
        if (packageName.isBlank()) return null
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(packageName, 0)
            }
        } catch (_: PackageManager.NameNotFoundException) {
            null
        } catch (_: Throwable) {
            null
        }
    }

    private fun resolveInstallRelation(
        pm: PackageManager,
        packageName: String,
        targetVersionCode: Long,
    ): Triple<String?, Long?, ApkInstallRelation> {
        val installed = getInstalledPackageInfoCompat(pm, packageName)
            ?: return Triple(null, null, ApkInstallRelation.NOT_INSTALLED)
        val installedCode = installed.longVersionCode
        val relation = when {
            targetVersionCode > installedCode -> ApkInstallRelation.UPGRADE
            targetVersionCode == installedCode -> ApkInstallRelation.SAME_VERSION
            else -> ApkInstallRelation.DOWNGRADE
        }
        return Triple(installed.versionName, installedCode, relation)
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
                Log.i("ApkInstallReceiver", "Split APK install succeeded")
            }
            PackageInstaller.STATUS_FAILURE_ABORTED -> {
                Log.i("ApkInstallReceiver", "Split APK install cancelled by user")
            }
            else -> {
                Log.w("ApkInstallReceiver", "Split APK install failed ($status): $statusMessage")
                if (!statusMessage.isNullOrBlank()) {
                    runCatching {
                        Toast.makeText(context.applicationContext, statusMessage, Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }
}
