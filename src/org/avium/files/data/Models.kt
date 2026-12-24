// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0

package org.avium.files.data

import androidx.compose.runtime.Immutable

enum class FileCategory {
    IMAGES,
    VIDEOS,
    AUDIO,
    DOCUMENTS,
    APKS,
    ARCHIVES,
    DOWNLOADS,
    LARGE_FILES,
    RECENT,
    EMPTY_FOLDERS,
}

enum class SortField {
    NAME,
    DATE,
    SIZE,
    TYPE,
}

enum class SortOrder {
    ASC,
    DESC,
}

enum class ViewMode {
    LIST,
    GRID,
}

enum class ClipboardOp {
    COPY,
    MOVE,
}

enum class ConflictResolution {
    RENAME,
    REPLACE,
    SKIP,
    MERGE,
}

enum class VolumeKind {
    INTERNAL,
    SD_CARD,
    USB,
    DSU_EXTERNAL,
    EXTERNAL_OTHER,
    ROOT_FS,
    MOUNTED_IMAGE,
}

@Immutable
data class StorageVolumeItem(
    val id: String,
    val label: String,
    val path: String,
    val totalBytes: Long,
    val freeBytes: Long,
    val usedBytes: Long,
    val isPrimary: Boolean,
    val isRemovable: Boolean,
    val isExternallyManaged: Boolean,
    val uuid: String?,
    val kind: VolumeKind,
    val fsType: String = "",
) {
    val isDsuOrStub: Boolean
        get() = kind == VolumeKind.DSU_EXTERNAL || isExternallyManaged

    val usedFraction: Float
        get() = if (totalBytes > 0L) {
            (usedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
        } else {
            0f
        }
}

@Immutable
data class StorageBreakdown(
    val imagesBytes: Long = 0L,
    val imagesCount: Int = 0,
    val videosBytes: Long = 0L,
    val videosCount: Int = 0,
    val audioBytes: Long = 0L,
    val audioCount: Int = 0,
    val documentsBytes: Long = 0L,
    val documentsCount: Int = 0,
    val apksBytes: Long = 0L,
    val apksCount: Int = 0,
    val archivesBytes: Long = 0L,
    val archivesCount: Int = 0,
    val downloadsBytes: Long = 0L,
    val downloadsCount: Int = 0,
    val otherBytes: Long = 0L,
    val largeFilesCount: Int = 0,
) {
    val docsBytes: Long get() = documentsBytes
    val docsCount: Int get() = documentsCount
}

@Immutable
data class FileItem(
    val path: String,
    val name: String,
    val isDirectory: Boolean,
    val sizeBytes: Long,
    val lastModifiedMillis: Long,
    val extension: String,
    val mimeType: String,
    val isHidden: Boolean,
    val isSymlink: Boolean = false,
    val childCount: Int = -1,
    val permissions: String = "",
    val canRead: Boolean = true,
    val canWrite: Boolean = true,
    val uid: Int = -1,
    val gid: Int = -1,
    val symlinkTarget: String = "",
) {
    val parentPath: String get() = java.io.File(path).parent ?: ""
}

@Immutable
data class ZipEntryItem(
    val name: String,
    val isDirectory: Boolean,
    val sizeBytes: Long,
    val compressedSizeBytes: Long,
    val lastModifiedMillis: Long,
) {
    val compressedBytes: Long get() = compressedSizeBytes
}

@Immutable
data class ClipboardState(
    val op: ClipboardOp,
    val paths: List<String>,
) {
    val isEmpty: Boolean get() = paths.isEmpty()
    val count: Int get() = paths.size
}

@Immutable
data class PasteConflictPrompt(
    val sourcePath: String,
    val destPath: String,
    val itemName: String,
    val isDirectory: Boolean,
    val remainingCount: Int,
)

@Immutable
data class InstalledAppItem(
    val packageName: String,
    val appName: String,
    val versionName: String,
    val versionCode: Long,
    val isSystemApp: Boolean,
    val sourceDir: String,
    val splitSourceDirs: List<String>,
    val totalSizeBytes: Long,
)

@Immutable
data class OperationProgress(
    val label: String,
    val current: Int,
    val total: Int,
    val currentFileName: String = "",
    val bytesProcessed: Long = 0L,
    val totalBytes: Long = 0L,
    val speedBytesPerSec: Long = 0L,
    val etaSeconds: Long = -1L,
    val cancellable: Boolean = true,
    val id: String = "active",
) {
    val title: String get() = label
    val completed: Int get() = current
    val currentItem: String get() = currentFileName
    val fraction: Float
        get() = when {
            totalBytes > 0L -> (bytesProcessed.toDouble() / totalBytes.toDouble()).toFloat().coerceIn(0f, 1f)
            total > 0 -> (current.toFloat() / total.toFloat()).coerceIn(0f, 1f)
            else -> 0f
        }
    val isIndeterminate: Boolean get() = totalBytes <= 0L && total <= 0
}

@Immutable
data class ArchiveBrowseSession(
    val archivePath: String,
    val archiveName: String,
    val formatLabel: String,
    val allEntries: List<ZipEntryItem>,
    val innerPath: String = "",
    val parentDirPath: String = "",
    val totalEntryCount: Int = 0,
    val totalUncompressedBytes: Long = 0L,
    val truncated: Boolean = false,
    val totalEntryCountUnclipped: Int = 0,
    val password: String? = null,
    val charsetName: String = "UTF-8",
)

@Immutable
data class BookmarkItem(
    val path: String,
    val label: String,
)
