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

package org.avium.files.ui.theme

import android.os.Build
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.avium.files.R
import org.avium.files.data.FileCategory
import org.avium.files.data.FileItem
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

val LocalAviumDarkTheme = staticCompositionLocalOf { false }

private val ExpressiveLightColors = lightColorScheme(
    primary = Color(0xFF3E56C4),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFDEE2FF),
    onPrimaryContainer = Color(0xFF001453),
    secondary = Color(0xFF006B5E),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFA2F2E2),
    onSecondaryContainer = Color(0xFF00201B),
    tertiary = Color(0xFF984061),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFFFD9E2),
    onTertiaryContainer = Color(0xFF3E001D),
    error = Color(0xFFBA1A1A),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002),
    background = Color(0xFFFBF8FF),
    onBackground = Color(0xFF1A1B22),
    surface = Color(0xFFFBF8FF),
    onSurface = Color(0xFF1A1B22),
    surfaceVariant = Color(0xFFE3E1EE),
    onSurfaceVariant = Color(0xFF454652),
    outline = Color(0xFF767684),
    outlineVariant = Color(0xFFC6C5D4),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF4F2FC),
    surfaceContainer = Color(0xFFEEECF7),
    surfaceContainerHigh = Color(0xFFE8E6F1),
    surfaceContainerHighest = Color(0xFFE2E0EC),
)

private val ExpressiveDarkColors = darkColorScheme(
    primary = Color(0xFFBAC3FF),
    onPrimary = Color(0xFF002382),
    primaryContainer = Color(0xFF233CAC),
    onPrimaryContainer = Color(0xFFDEE2FF),
    secondary = Color(0xFF86D5C6),
    onSecondary = Color(0xFF003730),
    secondaryContainer = Color(0xFF005046),
    onSecondaryContainer = Color(0xFFA2F2E2),
    tertiary = Color(0xFFFFB0C8),
    onTertiary = Color(0xFF5E1133),
    tertiaryContainer = Color(0xFF7B2949),
    onTertiaryContainer = Color(0xFFFFD9E2),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A),
    onErrorContainer = Color(0xFFFFDAD6),
    background = Color(0xFF121319),
    onBackground = Color(0xFFE3E1EB),
    surface = Color(0xFF121319),
    onSurface = Color(0xFFE3E1EB),
    surfaceVariant = Color(0xFF454652),
    onSurfaceVariant = Color(0xFFC6C5D4),
    outline = Color(0xFF90909D),
    outlineVariant = Color(0xFF454652),
    surfaceContainerLowest = Color(0xFF0C0D14),
    surfaceContainerLow = Color(0xFF1A1B22),
    surfaceContainer = Color(0xFF1E1F27),
    surfaceContainerHigh = Color(0xFF292A32),
    surfaceContainerHighest = Color(0xFF34353D),
)

object ExpressiveShapes {
    val HeroCardShape = RoundedCornerShape(28.dp)
    val GridCardShape = RoundedCornerShape(22.dp)
    val TileShape = RoundedCornerShape(20.dp)
    val ThumbShape = RoundedCornerShape(14.dp)
    val PillShape = RoundedCornerShape(50)
    val SheetShape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
    val DialogShape = RoundedCornerShape(28.dp)

    val MaterialShapes = Shapes(
        extraSmall = RoundedCornerShape(8.dp),
        small = RoundedCornerShape(14.dp),
        medium = RoundedCornerShape(20.dp),
        large = RoundedCornerShape(28.dp),
        extraLarge = RoundedCornerShape(32.dp),
    )
}

private val GroupedSingle = RoundedCornerShape(24.dp)
private val GroupedTop = RoundedCornerShape(
    topStart = 24.dp,
    topEnd = 24.dp,
    bottomStart = 6.dp,
    bottomEnd = 6.dp,
)
private val GroupedMiddle = RoundedCornerShape(6.dp)
private val GroupedBottom = RoundedCornerShape(
    topStart = 6.dp,
    topEnd = 6.dp,
    bottomStart = 24.dp,
    bottomEnd = 24.dp,
)

/**
 * Material 3 Expressive grouped card corner geometry:
 * 24dp outer corners, 6dp inner seams between adjacent grouped items.
 */
fun groupedItemShape(index: Int, count: Int): RoundedCornerShape = when {
    count <= 1 -> GroupedSingle
    index == 0 -> GroupedTop
    index == count - 1 -> GroupedBottom
    else -> GroupedMiddle
}

private val ExpressiveTypography = Typography(
    displaySmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 34.sp,
        lineHeight = 40.sp,
        letterSpacing = (-0.5).sp,
    ),
    headlineLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 30.sp,
        lineHeight = 36.sp,
        letterSpacing = (-0.4).sp,
    ),
    headlineMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 26.sp,
        lineHeight = 32.sp,
        letterSpacing = (-0.25).sp,
    ),
    headlineSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 22.sp,
        lineHeight = 28.sp,
        letterSpacing = (-0.15).sp,
    ),
    titleLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 20.sp,
        lineHeight = 26.sp,
        letterSpacing = (-0.1).sp,
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
        lineHeight = 22.sp,
        letterSpacing = 0.05.sp,
    ),
    titleSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        letterSpacing = 0.1.sp,
    ),
    bodyLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 15.sp,
        lineHeight = 22.sp,
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp,
    ),
    bodySmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 16.sp,
    ),
    labelLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        letterSpacing = 0.1.sp,
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.3.sp,
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
        lineHeight = 14.sp,
        letterSpacing = 0.3.sp,
    ),
)

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun AviumFilesTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = true,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        darkTheme -> ExpressiveDarkColors
        else -> ExpressiveLightColors
    }

    CompositionLocalProvider(LocalAviumDarkTheme provides darkTheme) {
        MaterialExpressiveTheme(
            colorScheme = colorScheme,
            motionScheme = MotionScheme.expressive(),
            shapes = ExpressiveShapes.MaterialShapes,
            typography = ExpressiveTypography,
            content = content,
        )
    }
}

@Immutable
data class CategoryTone(
    val container: Color,
    val content: Color,
    val accent: Color,
) {
    val colorsPair: Pair<Color, Color> = container to content
}

object CategoryPalette {
    val ImagesAccentLight = Color(0xFF00897B)
    val ImagesAccentDark = Color(0xFF4DB6AC)
    val VideosAccentLight = Color(0xFFE65100)
    val VideosAccentDark = Color(0xFFFFB74D)
    val AudioAccentLight = Color(0xFF8E24AA)
    val AudioAccentDark = Color(0xFFCE93D8)
    val DocsAccentLight = Color(0xFF1E88E5)
    val DocsAccentDark = Color(0xFF64B5F6)
    val ApksAccentLight = Color(0xFF43A047)
    val ApksAccentDark = Color(0xFF81C784)
    val ArchivesAccentLight = Color(0xFF6D4C41)
    val ArchivesAccentDark = Color(0xFFBCAAA4)
    val OtherAccentLight = Color(0xFF5C6BC0)
    val OtherAccentDark = Color(0xFF9FA8DA)

    private val FolderDark = CategoryTone(Color(0xFF3D3112), Color(0xFFFFD570), Color(0xFFFFCA28))
    private val FolderLight = CategoryTone(Color(0xFFFFF0C2), Color(0xFF6B4F00), Color(0xFFE6A700))

    private val ImagesDark = CategoryTone(Color(0xFF0A3832), Color(0xFF80CBC4), ImagesAccentDark)
    private val ImagesLight = CategoryTone(Color(0xFFD6F5F0), Color(0xFF004D40), ImagesAccentLight)

    private val VideosDark = CategoryTone(Color(0xFF462308), Color(0xFFFFCC80), VideosAccentDark)
    private val VideosLight = CategoryTone(Color(0xFFFFE5CC), Color(0xFF7A2D00), VideosAccentLight)

    private val AudioDark = CategoryTone(Color(0xFF391645), Color(0xFFE1BEE7), AudioAccentDark)
    private val AudioLight = CategoryTone(Color(0xFFF3DBFA), Color(0xFF5E1075), AudioAccentLight)

    private val DocumentsDark = CategoryTone(Color(0xFF0F2D4A), Color(0xFF90CAF9), DocsAccentDark)
    private val DocumentsLight = CategoryTone(Color(0xFFD8ECFF), Color(0xFF0B4A82), DocsAccentLight)

    private val ApksDark = CategoryTone(Color(0xFF14381A), Color(0xFFA5D6A7), ApksAccentDark)
    private val ApksLight = CategoryTone(Color(0xFFD9F5DC), Color(0xFF185B20), ApksAccentLight)

    private val ArchivesDark = CategoryTone(Color(0xFF382722), Color(0xFFD7CCC8), ArchivesAccentDark)
    private val ArchivesLight = CategoryTone(Color(0xFFEFE2DC), Color(0xFF4E342E), ArchivesAccentLight)

    private val DownloadsDark = CategoryTone(Color(0xFF192852), Color(0xFFB5C4FF), Color(0xFF7986CB))
    private val DownloadsLight = CategoryTone(Color(0xFFDFE6FF), Color(0xFF21367A), Color(0xFF3949AB))

    private val LargeFilesDark = CategoryTone(Color(0xFF4A1826), Color(0xFFFFB2C1), Color(0xFFEF5350))
    private val LargeFilesLight = CategoryTone(Color(0xFFFFDCE3), Color(0xFF7E122B), Color(0xFFD32F2F))

    private val RecentDark = CategoryTone(Color(0xFF1A3340), Color(0xFF81D4FA), Color(0xFF29B6F6))
    private val RecentLight = CategoryTone(Color(0xFFD9F2FF), Color(0xFF004F70), Color(0xFF0288D1))

    private val GenericDark = CategoryTone(Color(0xFF2B2D38), Color(0xFFC5C7D6), Color(0xFF9094A6))
    private val GenericLight = CategoryTone(Color(0xFFE9EBF5), Color(0xFF434759), Color(0xFF5E637A))

    fun folder(dark: Boolean): CategoryTone = if (dark) FolderDark else FolderLight
    fun images(dark: Boolean): CategoryTone = if (dark) ImagesDark else ImagesLight
    fun videos(dark: Boolean): CategoryTone = if (dark) VideosDark else VideosLight
    fun audio(dark: Boolean): CategoryTone = if (dark) AudioDark else AudioLight
    fun documents(dark: Boolean): CategoryTone = if (dark) DocumentsDark else DocumentsLight
    fun apks(dark: Boolean): CategoryTone = if (dark) ApksDark else ApksLight
    fun archives(dark: Boolean): CategoryTone = if (dark) ArchivesDark else ArchivesLight
    fun downloads(dark: Boolean): CategoryTone = if (dark) DownloadsDark else DownloadsLight
    fun largeFiles(dark: Boolean): CategoryTone = if (dark) LargeFilesDark else LargeFilesLight
    fun recent(dark: Boolean): CategoryTone = if (dark) RecentDark else RecentLight
    fun generic(dark: Boolean): CategoryTone = if (dark) GenericDark else GenericLight

    fun forCategory(category: FileCategory, dark: Boolean): CategoryTone = when (category) {
        FileCategory.IMAGES -> images(dark)
        FileCategory.VIDEOS -> videos(dark)
        FileCategory.AUDIO -> audio(dark)
        FileCategory.DOCUMENTS -> documents(dark)
        FileCategory.APKS -> apks(dark)
        FileCategory.ARCHIVES -> archives(dark)
        FileCategory.DOWNLOADS -> downloads(dark)
        FileCategory.LARGE_FILES -> largeFiles(dark)
        FileCategory.RECENT -> recent(dark)
        FileCategory.EMPTY_FOLDERS -> folder(dark)
    }
}

private val IMAGE_EXTS = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif", "avif", "svg", "ico", "dng")
private val VIDEO_EXTS = setOf("mp4", "mkv", "webm", "mov", "avi", "3gp", "m4v", "ts", "flv", "wmv")
private val AUDIO_EXTS = setOf("mp3", "flac", "wav", "ogg", "oga", "opus", "m4a", "aac", "wma", "mid", "midi")
private val DOC_EXTS = setOf(
    "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "odt", "ods", "odp",
    "txt", "md", "markdown", "json", "xml", "yaml", "yml", "csv", "rtf",
    "log", "ini", "cfg", "conf", "prop", "properties", "sh", "kt", "java",
    "py", "js", "ts", "html", "htm", "css", "c", "cpp", "h", "rs", "go", "gradle", "bp",
)
private val TEXT_EXTS = setOf(
    "txt", "md", "markdown", "json", "xml", "yaml", "yml", "csv", "log",
    "ini", "cfg", "conf", "prop", "properties", "sh", "bash", "zsh",
    "kt", "kts", "java", "py", "js", "jsx", "ts", "tsx", "html", "htm",
    "css", "scss", "c", "cc", "cpp", "h", "hpp", "rs", "go", "rb", "php",
    "sql", "toml", "gradle", "bp", "mk", "rc", "gitignore", "env",
)
private val ARCHIVE_EXTS = setOf(
    "zip", "tar", "gz", "tgz", "bz2", "tbz2", "xz", "txz", "lz4", "zst", "tzst",
    "7z", "rar", "jar", "wim", "swm", "esd", "iso", "cpio", "deb", "rpm", "cab",
)

private fun normalizedExt(item: FileItem): String =
    item.extension.orEmpty().lowercase(Locale.ROOT)

private fun normalizedMime(item: FileItem): String =
    item.mimeType.orEmpty().lowercase(Locale.ROOT)

fun isImageItem(item: FileItem): Boolean =
    !item.isDirectory && (normalizedExt(item) in IMAGE_EXTS || normalizedMime(item).startsWith("image/"))

fun isVideoItem(item: FileItem): Boolean =
    !item.isDirectory && (normalizedExt(item) in VIDEO_EXTS || normalizedMime(item).startsWith("video/"))

fun isAudioItem(item: FileItem): Boolean =
    !item.isDirectory && (normalizedExt(item) in AUDIO_EXTS || normalizedMime(item).startsWith("audio/"))

fun isApkItem(item: FileItem): Boolean =
    !item.isDirectory && (normalizedExt(item) == "apk" || normalizedMime(item) == "application/vnd.android.package-archive")

fun isArchiveItem(item: FileItem): Boolean {
    if (item.isDirectory) return false
    val lowerName = item.name.lowercase(Locale.ROOT)
    if (lowerName == "payload.bin") return true
    if (lowerName.contains(".tar.")) return true
    val ext = normalizedExt(item)
    if (ext in ARCHIVE_EXTS) return true
    val mime = normalizedMime(item)
    return mime.contains("zip") || mime.contains("tar") || mime.contains("compressed") ||
        mime.contains("archive") || mime.contains("iso9660") || mime.contains("x-ms-wim")
}

fun isZipItem(item: FileItem): Boolean =
    !item.isDirectory && (normalizedExt(item) == "zip" || normalizedExt(item) == "jar" || normalizedMime(item) == "application/zip")

fun isDocumentItem(item: FileItem): Boolean =
    !item.isDirectory && (normalizedExt(item) in DOC_EXTS || normalizedMime(item).startsWith("text/") || normalizedMime(item) == "application/pdf")

fun isTextItem(item: FileItem): Boolean =
    !item.isDirectory && (normalizedExt(item) in TEXT_EXTS || normalizedMime(item).startsWith("text/") || normalizedMime(item) == "application/json")

@DrawableRes
fun fileIconRes(item: FileItem): Int = when {
    item.isDirectory -> R.drawable.ic_folder
    isImageItem(item) -> R.drawable.ic_image
    isVideoItem(item) -> R.drawable.ic_video
    isAudioItem(item) -> R.drawable.ic_audio
    isApkItem(item) -> R.drawable.ic_android_apk
    isArchiveItem(item) -> R.drawable.ic_archive
    isDocumentItem(item) -> R.drawable.ic_description
    else -> R.drawable.ic_file_generic
}

@DrawableRes
fun categoryIconRes(category: FileCategory): Int = when (category) {
    FileCategory.IMAGES -> R.drawable.ic_image
    FileCategory.VIDEOS -> R.drawable.ic_video
    FileCategory.AUDIO -> R.drawable.ic_audio
    FileCategory.DOCUMENTS -> R.drawable.ic_description
    FileCategory.APKS -> R.drawable.ic_android_apk
    FileCategory.ARCHIVES -> R.drawable.ic_archive
    FileCategory.DOWNLOADS -> R.drawable.ic_download
    FileCategory.LARGE_FILES -> R.drawable.ic_cleaning
    FileCategory.RECENT -> R.drawable.ic_history
    FileCategory.EMPTY_FOLDERS -> R.drawable.ic_cleaning
}

@Composable
fun fileToneColors(item: FileItem): Pair<Color, Color> {
    val dark = LocalAviumDarkTheme.current
    val tone = when {
        item.isDirectory -> CategoryPalette.folder(dark)
        isImageItem(item) -> CategoryPalette.images(dark)
        isVideoItem(item) -> CategoryPalette.videos(dark)
        isAudioItem(item) -> CategoryPalette.audio(dark)
        isApkItem(item) -> CategoryPalette.apks(dark)
        isArchiveItem(item) -> CategoryPalette.archives(dark)
        isDocumentItem(item) -> CategoryPalette.documents(dark)
        else -> CategoryPalette.generic(dark)
    }
    return tone.colorsPair
}

@Composable
fun categoryToneColors(category: FileCategory): Pair<Color, Color> {
    val dark = LocalAviumDarkTheme.current
    return CategoryPalette.forCategory(category, dark).colorsPair
}

private val SIZE_UNITS = arrayOf("B", "KB", "MB", "GB", "TB")

fun formatBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    if (bytes < 1024L) return "$bytes B"
    var value = bytes.toDouble()
    var unitIdx = 0
    while (value >= 1024.0 && unitIdx < SIZE_UNITS.lastIndex) {
        value /= 1024.0
        unitIdx++
    }
    val unit = SIZE_UNITS[unitIdx]
    return when {
        value >= 100.0 -> {
            val rounded = (value + 0.5).toLong()
            "$rounded $unit"
        }
        value >= 10.0 -> {
            val tenths = (value * 10.0 + 0.5).toLong()
            val whole = tenths / 10L
            val frac = tenths % 10L
            "$whole.$frac $unit"
        }
        else -> {
            val hundredths = (value * 100.0 + 0.5).toLong()
            val whole = hundredths / 100L
            val frac = hundredths % 100L
            if (frac < 10L) "$whole.0$frac $unit" else "$whole.$frac $unit"
        }
    }
}

private val TIME_FMT_HH_MM: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
private val FULL_DATE_TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

private class DateFormatCache(
    val zone: ZoneId,
    val locale: Locale,
    val startOfTodayMillis: Long,
    val startOfTomorrowMillis: Long,
    val startOfYearMillis: Long,
    val startOfNextYearMillis: Long,
    val sameYearFmt: DateTimeFormatter,
    val otherYearFmt: DateTimeFormatter,
)

@Volatile
private var cachedDateBounds: DateFormatCache? = null

private fun currentDateFormatCache(): DateFormatCache {
    val nowMillis = System.currentTimeMillis()
    val zone = ZoneId.systemDefault()
    val locale = Locale.getDefault()
    val existing = cachedDateBounds
    if (existing != null &&
        nowMillis >= existing.startOfTodayMillis &&
        nowMillis < existing.startOfTomorrowMillis &&
        existing.zone == zone &&
        existing.locale == locale
    ) {
        return existing
    }
    val today = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
    val startOfToday = today.atStartOfDay(zone).toInstant().toEpochMilli()
    val startOfTomorrow = today.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
    val firstOfYear = today.withDayOfYear(1)
    val startOfYear = firstOfYear.atStartOfDay(zone).toInstant().toEpochMilli()
    val startOfNextYear = firstOfYear.plusYears(1).atStartOfDay(zone).toInstant().toEpochMilli()
    return DateFormatCache(
        zone = zone,
        locale = locale,
        startOfTodayMillis = startOfToday,
        startOfTomorrowMillis = startOfTomorrow,
        startOfYearMillis = startOfYear,
        startOfNextYearMillis = startOfNextYear,
        sameYearFmt = DateTimeFormatter.ofPattern("MMM d", locale),
        otherYearFmt = DateTimeFormatter.ofPattern("MMM d, yyyy", locale),
    ).also { cachedDateBounds = it }
}

fun formatDate(millis: Long): String {
    if (millis <= 0L) return ""
    val cache = currentDateFormatCache()
    val zdt = Instant.ofEpochMilli(millis).atZone(cache.zone)
    val fmt = when {
        millis >= cache.startOfTodayMillis && millis < cache.startOfTomorrowMillis -> TIME_FMT_HH_MM
        millis >= cache.startOfYearMillis && millis < cache.startOfNextYearMillis -> cache.sameYearFmt
        else -> cache.otherYearFmt
    }
    return fmt.format(zdt)
}

fun formatFullDateTime(millis: Long): String {
    if (millis <= 0L) return "—"
    val zdt = Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault())
    return FULL_DATE_TIME_FMT.format(zdt)
}

@Composable
fun safeFormatString(
    @StringRes resId: Int,
    fallback: String,
    vararg args: Any,
): String {
    val context = LocalContext.current
    return try {
        context.getString(resId, *args)
    } catch (_: Exception) {
        fallback
    }
}
