/*
 * Copyright (C) 2026 The AviumUI Project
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

package org.avium.files.ui

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.UriPermission
import androidx.core.content.FileProvider
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Process
import android.os.SystemClock
import android.provider.DocumentsContract
import android.system.Os
import androidx.compose.runtime.Immutable
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.avium.files.R
import org.avium.files.data.ActiveImageMount
import org.avium.files.data.ApkInspector
import org.avium.files.data.ApkInstallOutcome
import org.avium.files.data.ArchiveBrowseSession
import org.avium.files.data.ArchiveEngine
import org.avium.files.data.ArchivePasswordRequiredException
import org.avium.files.data.CompressOptions
import org.avium.files.data.CompressFormat
import org.avium.files.data.ConflictResolution
import org.avium.files.data.BookmarkItem
import org.avium.files.data.BookmarkStore
import org.avium.files.data.ClipboardOp
import org.avium.files.data.ClipboardState
import org.avium.files.data.DevicePartitionInfo
import org.avium.files.data.DsuSlotUi
import org.avium.files.data.ErofsCompression
import org.avium.files.data.ExternalDiskInfo
import org.avium.files.data.FileCategory
import org.avium.files.data.FileItem
import org.avium.files.data.FileRepository
import org.avium.files.data.FileTaskService
import org.avium.files.data.FsImagePacker
import org.avium.files.data.FsRepairMode
import org.avium.files.data.InstalledAppItem
import org.avium.files.data.KernelMountEntry
import org.avium.files.data.OtaBlockImageEngine
import org.avium.files.ui.components.CompressRequest
import org.avium.files.data.FsRepairResult
import org.avium.files.data.LpPartitionInfo
import org.avium.files.data.OperationProgress
import org.avium.files.data.PasteConflictPrompt
import org.avium.files.data.PrivilegedBackend
import org.avium.files.data.PrivilegedCapabilities
import org.avium.files.data.SparseSuperImageException
import org.avium.files.data.TaskNotificationManager
import org.avium.files.data.SafAccessHelper
import org.avium.files.data.SortField
import org.avium.files.data.SortOrder
import org.avium.files.data.StorageBreakdown
import org.avium.files.data.StorageVolumeItem
import org.avium.files.data.StorageVolumeRepository
import org.avium.files.data.SuperImageEngine
import org.avium.files.data.SuperImageInfo
import org.avium.files.data.UserPrefsStore
import org.avium.files.data.ViewMode
import org.avium.files.data.VolumeKind
import org.avium.files.data.ZipEntryItem
import java.io.File
import java.io.RandomAccessFile
import java.io.FileInputStream
import java.io.BufferedInputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

@Immutable
data class DsuFbePromptState(
    val slot: String,
    val userId: Int,
    val readOnly: Boolean,
    val errorDetail: String? = null,
    val isRetry: Boolean = false,
)

@Immutable
data class ArchivePasswordPromptState(
    val archivePath: String,
    val archiveName: String,
    val wrongPassword: Boolean,
    val mode: String,
    val singleEntry: String? = null,
    val intoSubfolder: Boolean = true,
    val customDestDir: String? = null,
)

@Immutable
data class FilesUiState(
    val hasAllFilesAccess: Boolean = false,
    val volumes: List<StorageVolumeItem> = emptyList(),
    val activeVolume: StorageVolumeItem? = null,
    val breakdown: StorageBreakdown = StorageBreakdown(),
    val bookmarks: List<BookmarkItem> = emptyList(),
    val recentFiles: List<FileItem> = emptyList(),
    val currentPath: String = "",
    val entries: List<FileItem> = emptyList(),
    val isLoading: Boolean = false,
    val isStreamingMore: Boolean = false,
    val isRefreshingSubtle: Boolean = false,
    val searchQuery: String = "",
    val isSearching: Boolean = false,
    val isGlobalSearch: Boolean = false,
    val searchResults: List<FileItem> = emptyList(),
    val sortField: SortField = SortField.NAME,
    val sortOrder: SortOrder = SortOrder.ASC,
    val viewMode: ViewMode = ViewMode.LIST,
    val showHidden: Boolean = false,
    val foldersFirst: Boolean = true,
    val zipCharset: String = "UTF-8",
    val keepClipboardOnCopy: Boolean = false,
    val selectedPaths: Set<String> = emptySet(),
    val clipboard: ClipboardState? = null,
    val progress: OperationProgress? = null,
    val queuedTaskCount: Int = 0,
    val activeCategory: FileCategory? = null,
    val categoryEntries: List<FileItem> = emptyList(),
    val categoryTruncated: Boolean = false,
    val showingEmptyFolders: Boolean = false,
    // Advanced / Privileged & Tools state
    val capabilities: PrivilegedCapabilities = PrivilegedCapabilities(),
    val isToolsRefreshing: Boolean = false,
    val externalDisks: List<ExternalDiskInfo> = emptyList(),
    val activeImageMounts: List<ActiveImageMount> = emptyList(),
    val dsuSlots: List<DsuSlotUi> = emptyList(),
    val dsuFbePrompt: DsuFbePromptState? = null,
    val dsuActionSeq: Long = 0L,
    val devicePartitions: List<DevicePartitionInfo> = emptyList(),
    val isFsRepairRunning: Boolean = false,
    val lastFsRepairResult: FsRepairResult? = null,
    // Android/data & Android/obb SAF access state
    val needsAndroidDataSafAccess: Boolean = false,
    val isSafBackedDirectory: Boolean = false,
    val authorizedAndroidDataSubdirs: List<String> = emptyList(),
    // Seamless in-place archive browsing session
    val archiveSession: ArchiveBrowseSession? = null,
    // Wave 2 interactive prompts & power-user sheets
    val archivePasswordPrompt: ArchivePasswordPromptState? = null,
    val pasteConflict: PasteConflictPrompt? = null,
    val installedApps: List<InstalledAppItem> = emptyList(),
    val isLoadingInstalledApps: Boolean = false,
    val includeSystemApps: Boolean = false,
    val kernelMounts: List<KernelMountEntry> = emptyList(),
    val isLoadingKernelMounts: Boolean = false,
)

private data class DirectoryLoadOutcome(
    val items: List<FileItem>,
    val needsAndroidDataSafAccess: Boolean = false,
    val isSafBacked: Boolean = false,
    val authorizedSubdirs: List<String> = emptyList(),
    val error: Throwable? = null,
)

class FilesViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val volumeRepo = StorageVolumeRepository(appContext)
    private val fileRepo = FileRepository(appContext)
    private val bookmarkStore = BookmarkStore(appContext)
    private val userPrefsStore = UserPrefsStore(appContext)
    private val privilegedBackend = PrivilegedBackend(appContext)
    val taskNotifications = TaskNotificationManager(appContext)

    val savedListScrollPositions = mutableMapOf<String, Pair<Int, Int>>()
    val savedGridScrollPositions = mutableMapOf<String, Pair<Int, Int>>()

    private val _uiState = MutableStateFlow(FilesUiState())
    val uiState: StateFlow<FilesUiState> = _uiState.asStateFlow()

    private val _events = MutableSharedFlow<String>(extraBufferCapacity = 24)
    val events: SharedFlow<String> = _events.asSharedFlow()

    private data class TaskEntry(
        val id: String,
        val label: String,
        val initialProgress: OperationProgress,
        val cancelled: AtomicBoolean = AtomicBoolean(false),
        val block: suspend (
            isCancelled: () -> Boolean,
            onProgress: (OperationProgress) -> Unit,
        ) -> Unit,
    )

    companion object {
        private const val TOOLS_CACHE_TTL_MS = 30_000L
        private const val CACHE_CLEANUP_DELAY_MS = 5_000L
        private const val CACHE_MAX_AGE_MS = 24L * 60L * 60L * 1000L
        private const val CACHE_MAX_BYTES = 100L * 1024L * 1024L
        private const val PRIMARY_DOC_PREFIX = "primary:"
        private const val CATEGORY_QUERY_LIMIT = 500
        const val ARCHIVE_PATH_PREFIX = "archive://"

        fun isArchiveVirtualPath(path: String): Boolean = path.startsWith(ARCHIVE_PATH_PREFIX)

        fun makeArchiveVirtualPath(archivePath: String, innerPath: String): String =
            "$ARCHIVE_PATH_PREFIX$archivePath::$innerPath"

        fun parseArchiveVirtualPath(path: String): Pair<String, String>? {
            if (!path.startsWith(ARCHIVE_PATH_PREFIX)) return null
            val rest = path.removePrefix(ARCHIVE_PATH_PREFIX)
            val sep = rest.indexOf("::")
            if (sep <= 0) return null
            return rest.substring(0, sep) to rest.substring(sep + 2)
        }
    }

    private var refreshJob: Job? = null
    private var navigateJob: Job? = null
    private var loadDirJob: Job? = null
    private var sortJob: Job? = null
    private var searchJob: Job? = null
    private var categoryJob: Job? = null
    private var toolsJob: Job? = null
    private var capabilitiesJob: Job? = null
    private var archiveEnterJob: Job? = null
    private var archivePreviewJob: Job? = null
    private var installedAppsJob: Job? = null
    private var kernelMountsJob: Job? = null

    private val taskQueueLock = Any()
    private val pendingTasks = ArrayDeque<TaskEntry>()
    private var activeTaskEntry: TaskEntry? = null
    private var activeTaskJob: Job? = null
    private var taskRunnerJob: Job? = null

    private val taskCancelListener: (String) -> Unit = { taskId ->
        cancelActiveTask(taskId)
    }

    @Volatile
    private var pendingConflictDeferred: CompletableDeferred<Pair<ConflictResolution, Boolean>>? = null

    // Pending context for archive password retries
    private var pendingArchiveItem: FileItem? = null
    private var pendingArchiveEnteredCallback: (() -> Unit)? = null
    private var pendingArchiveParentOverride: String? = null
    private var pendingExplicitInnerPaths: Set<String>? = null
    private var pendingPreviewReadyCallback: ((File) -> Unit)? = null

    private val archiveTreeLock = Any()
    private var archiveTreeCache: Map<String, List<FileItem>> = emptyMap()
    private var archiveAllFlatItems: List<FileItem> = emptyList()

    private var lastKnownPermission: Boolean? = null
    private var lastToolsRefreshMs: Long = 0L
    private var toolsLoadedOnce: Boolean = false
    private var prefsLoaded: Boolean = false

    private val dirCacheLock = Any()
    private val dirCache = object : LinkedHashMap<String, List<FileItem>>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<FileItem>>?): Boolean =
            size > 24
    }

    private fun getCachedDir(path: String): List<FileItem>? = synchronized(dirCacheLock) {
        dirCache[path]
    }

    private fun putCachedDir(path: String, items: List<FileItem>) = synchronized(dirCacheLock) {
        dirCache[path] = items
    }

    private fun invalidateDirCache(path: String? = null) = synchronized(dirCacheLock) {
        if (path == null) {
            dirCache.clear()
        } else {
            dirCache.remove(path)
        }
    }

    init {
        viewModelScope.launch {
            privilegedBackend.activeMounts.collect { mounts ->
                _uiState.update { it.copy(activeImageMounts = mounts) }
            }
        }
        viewModelScope.launch {
            privilegedBackend.capabilities.collect { caps ->
                _uiState.update { it.copy(capabilities = caps) }
            }
        }
        TaskNotificationManager.registerCancelListener(taskCancelListener)
        viewModelScope.launch {
            val prefs = userPrefsStore.loadAsync()
            prefsLoaded = true
            _uiState.update {
                it.copy(
                    sortField = prefs.sortField,
                    sortOrder = prefs.sortOrder,
                    viewMode = prefs.viewMode,
                    showHidden = prefs.showHidden,
                    foldersFirst = prefs.foldersFirst,
                    zipCharset = prefs.zipCharset,
                    keepClipboardOnCopy = prefs.keepClipboardOnCopy,
                )
            }
            refreshAll()
        }
        detectCapabilitiesLightweight()
        scheduleBackgroundCacheCleanup()
    }

    fun cancelActiveTask(taskId: String? = null) {
        val cancelledEntry: TaskEntry?
        val jobToCancel: Job?
        val remainingQueued: Int
        synchronized(taskQueueLock) {
            val cur = activeTaskEntry
            if (taskId != null &&
                taskId != TaskNotificationManager.DEFAULT_TASK_ID &&
                cur?.id != taskId
            ) {
                val removed = pendingTasks.firstOrNull { it.id == taskId }
                if (removed != null) {
                    removed.cancelled.set(true)
                    pendingTasks.remove(removed)
                    remainingQueued = pendingTasks.size
                    _uiState.update { it.copy(queuedTaskCount = remainingQueued) }
                    taskNotifications.cancelNotification(removed.id)
                    emitMessage(appContext.getString(R.string.task_cancelled))
                }
                return
            }
            cancelledEntry = cur
            if (cur == null) return
            cur.cancelled.set(true)
            jobToCancel = activeTaskJob
            remainingQueued = pendingTasks.size
        }
        pendingConflictDeferred?.cancel(CancellationException("Cancelled"))
        pendingConflictDeferred = null
        _uiState.update { it.copy(pasteConflict = null, queuedTaskCount = remainingQueued) }
        jobToCancel?.cancel(CancellationException("Cancelled"))
        if (cancelledEntry != null) {
            taskNotifications.cancelNotification(cancelledEntry.id)
        }
        emitMessage(appContext.getString(R.string.task_cancelled))
    }

    private fun enqueueTask(
        id: String,
        label: String,
        initialProgress: OperationProgress,
        block: suspend (
            isCancelled: () -> Boolean,
            onProgress: (OperationProgress) -> Unit,
        ) -> Unit,
    ) {
        val entry = TaskEntry(
            id = id,
            label = label,
            initialProgress = initialProgress.copy(id = id),
            cancelled = AtomicBoolean(false),
            block = block,
        )
        var shouldStartLoop = false
        var queuedPosition = 0
        synchronized(taskQueueLock) {
            if (activeTaskEntry != null) {
                pendingTasks.addLast(entry)
                queuedPosition = pendingTasks.size
            } else {
                activeTaskEntry = entry
                shouldStartLoop = true
            }
        }
        if (queuedPosition > 0) {
            _uiState.update { it.copy(queuedTaskCount = queuedPosition) }
            emitMessage(appContext.getString(R.string.task_queued_msg))
            return
        }
        if (shouldStartLoop) {
            startTaskRunnerLoop()
        }
    }

    private fun startTaskRunnerLoop() {
        taskRunnerJob = viewModelScope.launch {
            while (true) {
                val entry = synchronized(taskQueueLock) { activeTaskEntry } ?: break
                val queuedCount = synchronized(taskQueueLock) { pendingTasks.size }
                val initial = entry.initialProgress.copy(id = entry.id)
                _uiState.update { it.copy(progress = initial, queuedTaskCount = queuedCount) }
                FileTaskService.startOrUpdate(appContext, initial)

                val childJob = launch {
                    try {
                        entry.block(
                            { entry.cancelled.get() },
                            { progress ->
                                if (!entry.cancelled.get()) {
                                    val tagged = progress.copy(id = entry.id)
                                    _uiState.update { it.copy(progress = tagged) }
                                    FileTaskService.startOrUpdate(appContext, tagged)
                                }
                            },
                        )
                    } catch (_: CancellationException) {
                        // Task cancelled cleanly; continue to next queued task
                    } catch (err: Throwable) {
                        if (!entry.cancelled.get()) {
                            val detail = err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName
                            taskNotifications.showCompleted(entry.id, entry.label, detail, isError = true)
                            emitError(err)
                        }
                    }
                }
                synchronized(taskQueueLock) {
                    activeTaskJob = childJob
                }
                childJob.join()
                synchronized(taskQueueLock) {
                    activeTaskJob = null
                }
                if (entry.cancelled.get()) {
                    taskNotifications.cancelNotification(entry.id)
                }

                val hasNext = synchronized(taskQueueLock) {
                    val next = pendingTasks.removeFirstOrNull()
                    activeTaskEntry = next
                    next != null
                }
                if (!hasNext) {
                    _uiState.update { it.copy(progress = null, queuedTaskCount = 0) }
                    FileTaskService.stopIfIdle(appContext)
                    break
                }
            }
        }
    }

    private fun finishTaskNotification(
        taskId: String,
        title: String,
        message: String?,
        isCancelled: () -> Boolean,
        isError: Boolean = false,
    ) {
        if (isCancelled() || message == null) {
            taskNotifications.cancelNotification(taskId)
        } else {
            taskNotifications.showCompleted(taskId, title, message, isError = isError)
        }
    }

    private fun estimateEtaSeconds(bytesDone: Long, totalBytes: Long, speedBps: Long): Long {
        if (totalBytes <= 0L || speedBps <= 0L || bytesDone >= totalBytes) return -1L
        return ((totalBytes - bytesDone) / speedBps).coerceAtLeast(0L)
    }

    private fun detectCapabilitiesLightweight() {
        capabilitiesJob?.cancel()
        capabilitiesJob = viewModelScope.launch {
            val caps = privilegedBackend.detectCapabilities()
            _uiState.update { it.copy(capabilities = caps) }
        }
    }

    private fun scheduleBackgroundCacheCleanup() {
        viewModelScope.launch(Dispatchers.IO) {
            delay(CACHE_CLEANUP_DELAY_MS)
            pruneAppCaches()
        }
    }

    private suspend fun pruneAppCaches() {
        runCatching {
            if (privilegedBackend.capabilities.value.hasRoot) {
                runCatching { privilegedBackend.rediscoverActiveMounts() }
            }
            val cacheRoot = appContext.cacheDir
            val now = System.currentTimeMillis()
            val activeMountPaths = buildSet {
                privilegedBackend.activeMounts.value.forEach { mount ->
                    add(mount.sourcePath)
                    add(mount.mountPoint)
                    mount.tempExtractedFile?.let { add(it) }
                }
            }
            val managedDirs = listOf(
                File(cacheRoot, "saf_cache"),
                File(cacheRoot, "incoming_archives"),
                File(cacheRoot, "super_mounts"),
                File(cacheRoot, "archive_preview"),
                File(cacheRoot, "mounted_raw"),
                File(cacheRoot, "dsu_raw"),
                File(cacheRoot, "fsck_temp"),
                File(cacheRoot, "root_preview"),
            )
            val mountSensitiveDirs = setOf("super_mounts", "mounted_raw", "dsu_raw")
            val survivingFiles = ArrayList<File>()
            var totalBytes = 0L

            for (dir in managedDirs) {
                if (!dir.exists() || !dir.isDirectory) continue
                val isMountSensitive = dir.name in mountSensitiveDirs
                dir.walkBottomUp().forEach { entry ->
                    if (entry == dir) return@forEach
                    if (entry.isDirectory) {
                        val children = entry.list()
                        if (children != null && children.isEmpty()) {
                            runCatching { entry.delete() }
                        }
                        return@forEach
                    }
                    if (isMountSensitive && entry.absolutePath in activeMountPaths) {
                        return@forEach
                    }
                    val age = now - entry.lastModified()
                    if (age > CACHE_MAX_AGE_MS) {
                        runCatching { entry.delete() }
                    } else {
                        survivingFiles.add(entry)
                        totalBytes += entry.length().coerceAtLeast(0L)
                    }
                }
            }

            if (totalBytes > CACHE_MAX_BYTES && survivingFiles.isNotEmpty()) {
                survivingFiles.sortBy { it.lastModified() }
                for (file in survivingFiles) {
                    if (totalBytes <= CACHE_MAX_BYTES) break
                    val len = file.length().coerceAtLeast(0L)
                    if (runCatching { file.delete() }.getOrDefault(false)) {
                        totalBytes -= len
                    }
                }
            }
        }
    }

    override fun onCleared() {
        TaskNotificationManager.unregisterCancelListener(taskCancelListener)
        pendingConflictDeferred?.cancel(CancellationException("ViewModel cleared"))
        pendingConflictDeferred = null
        synchronized(taskQueueLock) {
            activeTaskEntry?.cancelled?.set(true)
            pendingTasks.forEach { it.cancelled.set(true) }
            pendingTasks.clear()
        }
        activeTaskJob?.cancel()
        taskRunnerJob?.cancel()
        FileTaskService.stopIfIdle(appContext)
        privilegedBackend.unbind()
        super.onCleared()
    }

    fun rootVolumeItem(): StorageVolumeItem = StorageVolumeItem(
        id = "root_fs",
        label = appContext.getString(R.string.root_filesystem),
        path = "/",
        totalBytes = 0L,
        freeBytes = 0L,
        usedBytes = 0L,
        isPrimary = false,
        isRemovable = false,
        isExternallyManaged = false,
        uuid = null,
        kind = VolumeKind.ROOT_FS,
        fsType = "rootfs",
    )

    fun mountedImageVolumeItem(mount: ActiveImageMount): StorageVolumeItem = StorageVolumeItem(
        id = "img_${mount.id}",
        label = mount.displayName,
        path = mount.mountPoint,
        totalBytes = 0L,
        freeBytes = 0L,
        usedBytes = 0L,
        isPrimary = false,
        isRemovable = true,
        isExternallyManaged = true,
        uuid = mount.id,
        kind = VolumeKind.MOUNTED_IMAGE,
        fsType = mount.fsType,
    )

    fun refreshAll() {
        refreshJob?.cancel()
        invalidateDirCache()
        refreshJob = viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, isRefreshingSubtle = false) }
            val prev = _uiState.value
            val prevActive = prev.activeVolume

            // Fast phase: volumes, bookmarks, permission & path check run concurrently on IO
            val hasAccessDeferred = async(Dispatchers.IO) { fileRepo.hasAllFilesAccess() }
            val volumesDeferred = async(Dispatchers.IO) { volumeRepo.getStorageVolumes() }
            val bookmarksDeferred = async(Dispatchers.IO) { bookmarkStore.getBookmarks() }
            val prevPathIsDirDeferred = async(Dispatchers.IO) {
                prev.currentPath.isNotBlank() &&
                    prevActive?.kind != VolumeKind.ROOT_FS &&
                    prevActive?.kind != VolumeKind.MOUNTED_IMAGE &&
                    prevActive?.kind != VolumeKind.DSU_EXTERNAL &&
                    !SafAccessHelper.isRestrictedAndroidDataPath(prev.currentPath) &&
                    File(prev.currentPath).let { it.exists() && it.isDirectory }
            }

            // Slow MediaStore queries start concurrently in the background right away
            val breakdownDeferred = async(Dispatchers.IO) { volumeRepo.queryStorageBreakdown() }
            val recentDeferred = async(Dispatchers.IO) {
                volumeRepo.queryCategoryFiles(FileCategory.RECENT, limit = 24)
            }

            val hasAccess = hasAccessDeferred.await()
            val volumes = volumesDeferred.await()
            val bookmarks = bookmarksDeferred.await()
            val prevPathIsDir = prevPathIsDirDeferred.await()
            lastKnownPermission = hasAccess

            val resolvedVolume = when {
                prevActive?.kind == VolumeKind.ROOT_FS -> rootVolumeItem()
                prevActive?.kind == VolumeKind.MOUNTED_IMAGE -> prevActive
                prevActive?.kind == VolumeKind.DSU_EXTERNAL ->
                    volumes.firstOrNull { it.path == prevActive.path } ?: prevActive
                else -> volumes.firstOrNull { it.path == prevActive?.path }
                    ?: volumes.firstOrNull { it.isPrimary }
                    ?: volumes.firstOrNull()
            }
            val resolvedPath = when {
                prev.currentPath.isNotBlank() && (
                    prevActive?.kind == VolumeKind.ROOT_FS ||
                        prevActive?.kind == VolumeKind.MOUNTED_IMAGE ||
                        prevActive?.kind == VolumeKind.DSU_EXTERNAL ||
                        SafAccessHelper.isRestrictedAndroidDataPath(prev.currentPath) ||
                        prevPathIsDir
                    ) -> prev.currentPath
                else -> resolvedVolume?.path.orEmpty()
            }

            // Emit immediately so Home & Browser populate in < 50 ms
            val inArchive = _uiState.value.archiveSession != null
            _uiState.update {
                it.copy(
                    hasAllFilesAccess = hasAccess,
                    volumes = volumes,
                    activeVolume = resolvedVolume,
                    bookmarks = bookmarks,
                    currentPath = resolvedPath,
                    isLoading = !inArchive && resolvedPath.isNotBlank(),
                )
            }

            if (!inArchive && resolvedPath.isNotBlank()) {
                loadDirectory(resolvedPath, hasCached = false)
            }

            val after = _uiState.value
            if (after.showingEmptyFolders) {
                openEmptyFolders()
            } else if (after.activeCategory != null) {
                openCategory(after.activeCategory)
            }

            // Emit breakdown and recentFiles progressively as each completes
            val breakdownEmitJob = launch {
                val breakdown = breakdownDeferred.await()
                _uiState.update { it.copy(breakdown = breakdown) }
            }
            val recentEmitJob = launch {
                val recent = recentDeferred.await()
                _uiState.update { it.copy(recentFiles = recent) }
            }
            breakdownEmitJob.join()
            recentEmitJob.join()
        }
    }

    fun ensureToolsLoaded(force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (!force && toolsLoadedOnce && (now - lastToolsRefreshMs) < TOOLS_CACHE_TTL_MS) {
            return
        }
        if (!force && toolsJob?.isActive == true) {
            return
        }
        refreshToolsData()
    }

    fun detectCapabilitiesAndRefreshTools() {
        ensureToolsLoaded(force = true)
    }

    fun refreshToolsData() {
        toolsJob?.cancel()
        toolsJob = viewModelScope.launch {
            val myJob = coroutineContext[Job]
            _uiState.update { it.copy(isToolsRefreshing = true) }
            try {
                val caps = privilegedBackend.detectCapabilities()
                _uiState.update { it.copy(capabilities = caps) }

                val disksTask = async {
                    val disks = privilegedBackend.listExternalDisks()
                    _uiState.update { it.copy(externalDisks = disks) }
                }
                val dsuTask = async {
                    val dsu = if (caps.canManageDsu) {
                        privilegedBackend.listDsuSlots().getOrDefault(emptyList())
                    } else {
                        emptyList()
                    }
                    _uiState.update { it.copy(dsuSlots = dsu) }
                }
                val partsTask = async {
                    val parts = if (caps.canDumpPartitions) {
                        privilegedBackend.listDevicePartitions().getOrDefault(emptyList())
                    } else {
                        emptyList()
                    }
                    _uiState.update { it.copy(devicePartitions = parts) }
                }
                awaitAll(disksTask, dsuTask, partsTask)
                toolsLoadedOnce = true
                lastToolsRefreshMs = SystemClock.elapsedRealtime()
            } finally {
                if (toolsJob == myJob) {
                    _uiState.update { it.copy(isToolsRefreshing = false) }
                }
            }
        }
    }

    fun startBlockdAsRoot() {
        viewModelScope.launch {
            privilegedBackend.startBlockdAsRoot()
                .onSuccess { msg ->
                    emitMessage(msg)
                    detectCapabilitiesAndRefreshTools()
                }
                .onFailure { emitError(it) }
        }
    }

    fun restartRootDaemon() {
        viewModelScope.launch {
            privilegedBackend.restartRootDaemon()
                .onSuccess { pid ->
                    _uiState.update { it.copy(capabilities = privilegedBackend.capabilities.value) }
                    emitMessage(appContext.getString(R.string.msg_root_daemon_restarted, pid))
                }
                .onFailure { emitError(it) }
        }
    }

    fun stopRootDaemon() {
        viewModelScope.launch {
            privilegedBackend.stopRootDaemon()
                .onSuccess {
                    _uiState.update { it.copy(capabilities = privilegedBackend.capabilities.value) }
                    emitMessage(appContext.getString(R.string.msg_root_daemon_stopped))
                }
                .onFailure { emitError(it) }
        }
    }

    fun refreshPermission() {
        viewModelScope.launch {
            val hasAccess = withContext(Dispatchers.IO) { fileRepo.hasAllFilesAccess() }
            val knownPrev = lastKnownPermission
            if (knownPrev == null && refreshJob?.isActive == true) {
                // Cold-start refreshAll() is already in flight; avoid duplicate scan on initial onResume()
                return@launch
            }
            val previous = knownPrev ?: _uiState.value.hasAllFilesAccess
            lastKnownPermission = hasAccess
            _uiState.update { it.copy(hasAllFilesAccess = hasAccess) }
            if (hasAccess != previous || _uiState.value.volumes.isEmpty()) {
                refreshAll()
            }
        }
    }

    fun openVolume(volume: StorageVolumeItem) {
        searchJob?.cancel()
        archiveEnterJob?.cancel()
        clearArchiveCacheLocked()
        val cleanTarget = if (volume.path == "/") "/" else volume.path.trimEnd('/')
        val cached = getCachedDir(cleanTarget)
        _uiState.update {
            it.copy(
                activeVolume = volume,
                currentPath = cleanTarget,
                entries = cached ?: emptyList(),
                isLoading = cached == null,
                isStreamingMore = false,
                isRefreshingSubtle = cached != null,
                searchQuery = "",
                isSearching = false,
                isGlobalSearch = false,
                searchResults = emptyList(),
                selectedPaths = emptySet(),
                needsAndroidDataSafAccess = false,
                isSafBackedDirectory = false,
                authorizedAndroidDataSubdirs = emptyList(),
                archiveSession = null,
            )
        }
        loadDirectory(cleanTarget, hasCached = cached != null)
    }

    fun openRootDirectory() {
        openVolume(rootVolumeItem())
    }

    private fun canonicalizeNavPath(rawPath: String): String {
        val trimmed = rawPath.trim()
        if (trimmed.isEmpty()) return ""
        val expanded = when {
            trimmed == "/sdcard" -> "/storage/emulated/0"
            trimmed.startsWith("/sdcard/") -> "/storage/emulated/0" + trimmed.removePrefix("/sdcard")
            else -> trimmed
        }
        return if (expanded == "/") "/" else expanded.trimEnd('/')
    }

    private suspend fun verifyDirectoryExists(cleanTarget: String): Boolean = withContext(Dispatchers.IO) {
        if (cleanTarget == "/") return@withContext true
        val f = File(cleanTarget)
        if (f.exists() && f.isDirectory) return@withContext true
        if (SafAccessHelper.isRestrictedAndroidDataPath(cleanTarget)) {
            if (SafAccessHelper.isExactAndroidDataOrObbRoot(cleanTarget)) return@withContext true
            val tree = SafAccessHelper.findPersistedTreeForPath(appContext, cleanTarget)
            if (tree != null) return@withContext true
            val pkg = SafAccessHelper.extractPackageSegment(cleanTarget)
            if (pkg != null) return@withContext true
        }
        val caps = _uiState.value.capabilities
        if (caps.hasRoot || caps.canBrowseRoot) {
            val rootPath = if (SafAccessHelper.isRestrictedAndroidDataPath(cleanTarget)) {
                SafAccessHelper.toRootDataMediaPath(cleanTarget) ?: cleanTarget
            } else {
                cleanTarget
            }
            if (privilegedBackend.ensureRootDaemon()) {
                val st = privilegedBackend.rootDaemonClient.stat(rootPath).getOrNull()
                if (st != null) return@withContext st.exists && st.isDir
            }
            val res = privilegedBackend.runRoot(
                "[ -d ${PrivilegedBackend.shellQuote(rootPath)} ]",
                timeoutSec = 5L,
            )
            return@withContext res.isSuccess
        }
        false
    }

    fun navigateTo(path: String) {
        val cleanTarget = canonicalizeNavPath(path)
        if (cleanTarget.isEmpty()) return
        navigateJob?.cancel()
        searchJob?.cancel()
        archiveEnterJob?.cancel()

        val cached = getCachedDir(cleanTarget)
        val state = _uiState.value
        val knownMountOrVol = state.volumes.any { it.path.trimEnd('/') == cleanTarget } ||
            state.activeImageMounts.any { it.mountPoint.trimEnd('/') == cleanTarget }

        if (cached != null || knownMountOrVol || cleanTarget == "/") {
            applyNavigateTo(cleanTarget, cached)
            return
        }

        navigateJob = viewModelScope.launch {
            val exists = verifyDirectoryExists(cleanTarget)
            if (!exists) {
                emitError(IllegalArgumentException("Directory not found: $cleanTarget"))
                return@launch
            }
            applyNavigateTo(cleanTarget, getCachedDir(cleanTarget))
        }
    }

    private fun applyNavigateTo(cleanTarget: String, cached: List<FileItem>?) {
        clearArchiveCacheLocked()
        val state = _uiState.value

        val matchedStandard = state.volumes
            .sortedByDescending { it.path.length }
            .firstOrNull {
                val vp = it.path.trimEnd('/')
                cleanTarget == vp || cleanTarget.startsWith("$vp/")
            }
        val matchedMount = if (matchedStandard == null) {
            state.activeImageMounts
                .sortedByDescending { it.mountPoint.length }
                .firstOrNull {
                    val mp = it.mountPoint.trimEnd('/')
                    cleanTarget == mp || cleanTarget.startsWith("$mp/")
                }
        } else {
            null
        }
        val matchedDsu = if (matchedStandard == null && matchedMount == null) {
            buildList {
                state.dsuSlots.forEach { slot ->
                    if (slot.userdataExternalMounted && slot.userdataExternalPath.isNotBlank()) {
                        add(
                            StorageVolumeItem(
                                id = "dsu_ud_${slot.slot}",
                                label = "DSU ${slot.slot} · userdata",
                                path = slot.userdataExternalPath,
                                totalBytes = 0L,
                                freeBytes = 0L,
                                usedBytes = 0L,
                                isPrimary = false,
                                isRemovable = true,
                                isExternallyManaged = true,
                                uuid = "dsu_ud_${slot.slot}",
                                kind = VolumeKind.DSU_EXTERNAL,
                                fsType = "dsu",
                            ),
                        )
                    }
                    slot.partitions.forEach { part ->
                        if (part.mountPath.isNotBlank()) {
                            add(
                                StorageVolumeItem(
                                    id = "dsu_part_${slot.slot}_${part.name}",
                                    label = "DSU ${slot.slot} · ${part.name}",
                                    path = part.mountPath,
                                    totalBytes = 0L,
                                    freeBytes = 0L,
                                    usedBytes = 0L,
                                    isPrimary = false,
                                    isRemovable = true,
                                    isExternallyManaged = true,
                                    uuid = "dsu_part_${slot.slot}_${part.name}",
                                    kind = VolumeKind.DSU_EXTERNAL,
                                    fsType = part.fsType.ifBlank { "dsu" },
                                ),
                            )
                        }
                    }
                }
            }.sortedByDescending { it.path.length }
                .firstOrNull {
                    val dp = it.path.trimEnd('/')
                    cleanTarget == dp || cleanTarget.startsWith("$dp/")
                }
        } else {
            null
        }
        val targetVolume = when {
            matchedStandard != null -> matchedStandard
            matchedMount != null -> mountedImageVolumeItem(matchedMount)
            matchedDsu != null -> matchedDsu
            else -> rootVolumeItem()
        }

        _uiState.update {
            it.copy(
                activeVolume = targetVolume,
                currentPath = cleanTarget,
                entries = cached ?: emptyList(),
                isLoading = cached == null,
                isStreamingMore = false,
                isRefreshingSubtle = cached != null,
                searchQuery = "",
                isSearching = false,
                isGlobalSearch = false,
                searchResults = emptyList(),
                selectedPaths = emptySet(),
                needsAndroidDataSafAccess = false,
                isSafBackedDirectory = false,
                authorizedAndroidDataSubdirs = emptyList(),
                archiveSession = null,
            )
        }
        loadDirectory(cleanTarget, hasCached = cached != null)
    }

    fun navigateUp(): Boolean {
        if (navigateArchiveUp()) return true
        val state = _uiState.value
        val rawRoot = state.activeVolume?.path ?: return false
        val root = if (rawRoot == "/") "/" else rawRoot.trimEnd('/')
        val current = if (state.currentPath == "/") "/" else state.currentPath.trimEnd('/')
        if (current.isBlank() || current == root) {
            return false
        }
        if (root != "/" && !current.startsWith("$root/")) {
            return false
        }
        val parent = File(current).parent ?: return false
        val target = if (root != "/" && parent.length < root.length) root else parent
        navigateTo(target)
        return true
    }

    // =========================================================================
    // Seamless Folder-Like Archive Browsing
    // =========================================================================

    private fun clearArchiveCacheLocked() = synchronized(archiveTreeLock) {
        archiveTreeCache = emptyMap()
        archiveAllFlatItems = emptyList()
    }

    fun enterArchive(
        item: FileItem,
        password: String? = null,
        charsetName: String? = null,
        parentDirOverride: String? = null,
        onEntered: () -> Unit = {},
    ) {
        archiveEnterJob?.cancel()
        loadDirJob?.cancel()
        searchJob?.cancel()
        val stateBefore = _uiState.value
        val activeCharset = charsetName?.takeIf { it.isNotBlank() } ?: stateBefore.zipCharset
        val parentDir = parentDirOverride?.takeIf { it.isNotBlank() }
            ?: File(item.path).parent?.takeIf { it.isNotBlank() }
            ?: stateBefore.archiveSession?.parentDirPath?.takeIf { it.isNotBlank() }
            ?: stateBefore.currentPath
        archiveEnterJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isLoading = true,
                    isStreamingMore = false,
                    isRefreshingSubtle = false,
                    selectedPaths = emptySet(),
                    searchQuery = "",
                    isSearching = false,
                    isGlobalSearch = false,
                    searchResults = emptyList(),
                )
            }
            val listResult = withContext(Dispatchers.IO) {
                val readable = resolveReadablePath(item.path)
                ArchiveEngine.listArchiveEntriesEx(
                    archivePath = readable,
                    password = password,
                    charsetName = activeCharset,
                ).map { res ->
                    readable to res
                }
            }
            listResult.onSuccess { (readablePath, listRes) ->
                val curState = _uiState.value
                val (treeMap, flatItems, totalFiles, totalUncompressed) = withContext(Dispatchers.Default) {
                    buildArchiveVirtualTree(
                        archivePath = readablePath,
                        rawEntries = listRes.entries,
                        sortField = curState.sortField,
                        sortOrder = curState.sortOrder,
                        foldersFirst = curState.foldersFirst,
                    )
                }
                val session = ArchiveBrowseSession(
                    archivePath = readablePath,
                    archiveName = item.name,
                    formatLabel = listRes.formatLabel,
                    allEntries = listRes.entries,
                    innerPath = "",
                    parentDirPath = parentDir,
                    totalEntryCount = totalFiles,
                    totalUncompressedBytes = totalUncompressed,
                    truncated = listRes.truncated,
                    totalEntryCountUnclipped = listRes.totalCount,
                    password = password,
                    charsetName = activeCharset,
                )
                synchronized(archiveTreeLock) {
                    archiveTreeCache = treeMap
                    archiveAllFlatItems = flatItems
                }
                val rootItems = treeMap[""].orEmpty()
                _uiState.update {
                    it.copy(
                        archiveSession = session,
                        entries = rootItems,
                        isLoading = false,
                        isStreamingMore = false,
                        isRefreshingSubtle = false,
                        selectedPaths = emptySet(),
                        searchQuery = "",
                        isSearching = false,
                        isGlobalSearch = false,
                        searchResults = emptyList(),
                        needsAndroidDataSafAccess = false,
                        archivePasswordPrompt = null,
                    )
                }
                onEntered()
            }.onFailure { err ->
                if (err is ArchivePasswordRequiredException) {
                    pendingArchiveItem = item
                    pendingArchiveEnteredCallback = onEntered
                    pendingArchiveParentOverride = parentDirOverride
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            archivePasswordPrompt = ArchivePasswordPromptState(
                                archivePath = item.path,
                                archiveName = item.name,
                                wrongPassword = err.wrongPassword,
                                mode = "enter",
                            ),
                        )
                    }
                } else {
                    _uiState.update { it.copy(isLoading = false) }
                    emitError(err)
                }
            }
        }
    }

    fun changeArchiveCharset(charsetName: String) {
        val cleanCharset = charsetName.trim().ifBlank { "UTF-8" }
        _uiState.update { it.copy(zipCharset = cleanCharset) }
        viewModelScope.launch(Dispatchers.IO) {
            userPrefsStore.setZipCharset(cleanCharset)
        }
        val session = _uiState.value.archiveSession ?: return
        val archiveItem = FileItem(
            path = session.archivePath,
            name = session.archiveName,
            isDirectory = false,
            sizeBytes = File(session.archivePath).length(),
            lastModifiedMillis = File(session.archivePath).lastModified(),
            extension = FileRepository.getExtension(session.archiveName),
            mimeType = FileRepository.resolveMimeType(session.archiveName, false),
            isHidden = session.archiveName.startsWith("."),
        )
        enterArchive(
            item = archiveItem,
            password = session.password,
            charsetName = cleanCharset,
            parentDirOverride = session.parentDirPath,
        )
    }

    fun submitArchivePassword(password: String) {
        val prompt = _uiState.value.archivePasswordPrompt ?: return
        _uiState.update { it.copy(archivePasswordPrompt = null) }
        val fallbackItem = pendingArchiveItem?.takeIf { it.path == prompt.archivePath }
            ?: FileItem(
                path = prompt.archivePath,
                name = prompt.archiveName,
                isDirectory = false,
                sizeBytes = File(prompt.archivePath).length(),
                lastModifiedMillis = File(prompt.archivePath).lastModified(),
                extension = FileRepository.getExtension(prompt.archiveName),
                mimeType = FileRepository.resolveMimeType(prompt.archiveName, false),
                isHidden = prompt.archiveName.startsWith("."),
            )
        when (prompt.mode) {
            "enter" -> {
                val cb = pendingArchiveEnteredCallback ?: {}
                val parentOverride = pendingArchiveParentOverride
                enterArchive(
                    item = fallbackItem,
                    password = password,
                    parentDirOverride = parentOverride,
                    onEntered = cb,
                )
            }

            "extract_all" -> {
                extractArchive(
                    item = fallbackItem,
                    singleEntryName = prompt.singleEntry,
                    intoSubfolder = prompt.intoSubfolder,
                    customDestDir = prompt.customDestDir,
                    password = password,
                )
            }

            "extract_selection" -> {
                _uiState.update { cur ->
                    val s = cur.archiveSession
                    if (s != null && s.archivePath == prompt.archivePath) {
                        cur.copy(archiveSession = s.copy(password = password))
                    } else {
                        cur
                    }
                }
                extractArchiveSelection(
                    intoSubfolder = prompt.intoSubfolder,
                    explicitInnerPaths = pendingExplicitInnerPaths,
                    customDestDir = prompt.customDestDir,
                    password = password,
                )
            }

            "extract_single_cache" -> {
                _uiState.update { cur ->
                    val s = cur.archiveSession
                    if (s != null && s.archivePath == prompt.archivePath) {
                        cur.copy(archiveSession = s.copy(password = password))
                    } else {
                        cur
                    }
                }
                val cb = pendingPreviewReadyCallback ?: {}
                extractSingleArchiveEntryToCache(
                    archivePath = prompt.archivePath,
                    innerEntryPath = prompt.singleEntry.orEmpty(),
                    passwordOverride = password,
                    onReady = cb,
                )
            }
        }
    }

    fun dismissArchivePasswordPrompt() {
        _uiState.update { it.copy(archivePasswordPrompt = null) }
        pendingArchiveEnteredCallback = null
        pendingArchiveParentOverride = null
        pendingExplicitInnerPaths = null
        pendingPreviewReadyCallback = null
    }

    fun openZipPreview(item: FileItem, onEntered: () -> Unit = {}) {
        enterArchive(item, onEntered = onEntered)
    }

    fun closeZipPreview() {
        exitArchive()
    }

    fun navigateArchiveInner(innerPath: String) {
        val session = _uiState.value.archiveSession ?: return
        val cleanInner = innerPath.trim('/').replace('\\', '/')
        val items = synchronized(archiveTreeLock) {
            archiveTreeCache[cleanInner].orEmpty()
        }
        _uiState.update {
            it.copy(
                archiveSession = session.copy(innerPath = cleanInner),
                entries = items,
                selectedPaths = emptySet(),
                searchQuery = "",
                isSearching = false,
                isGlobalSearch = false,
                searchResults = emptyList(),
            )
        }
    }

    fun navigateArchiveUp(): Boolean {
        val session = _uiState.value.archiveSession ?: return false
        val cleanInner = session.innerPath.trim('/')
        if (cleanInner.isNotEmpty()) {
            val parentInner = cleanInner.substringBeforeLast('/', "")
            navigateArchiveInner(parentInner)
            return true
        }
        exitArchive()
        return true
    }

    fun exitArchive(targetRealPath: String? = null) {
        val session = _uiState.value.archiveSession
        val fallbackPath = targetRealPath?.takeIf { it.isNotBlank() }
            ?: session?.parentDirPath?.takeIf { it.isNotBlank() }
            ?: _uiState.value.currentPath
        clearArchiveCacheLocked()
        _uiState.update {
            it.copy(
                archiveSession = null,
                selectedPaths = emptySet(),
                searchQuery = "",
                isSearching = false,
                isGlobalSearch = false,
                searchResults = emptyList(),
            )
        }
        if (fallbackPath.isNotBlank()) {
            navigateTo(fallbackPath)
        }
    }

    private fun resolveExtractDestDir(
        parentDir: String,
        baseName: String,
        intoSubfolder: Boolean,
        singleEntryName: String?,
        customDestDir: String?,
    ): String {
        val chosenParent = customDestDir?.takeIf { it.isNotBlank() }
        if (chosenParent != null) {
            return if (singleEntryName != null || !intoSubfolder) {
                chosenParent
            } else {
                uniqueDestinationDir(chosenParent, baseName)
            }
        }
        val isReadOnlyMount = parentDir.startsWith("/data/local/tmp/avium_mounts/") ||
            parentDir.startsWith("/mnt/avium")
        val parentWritable = !isReadOnlyMount && File(parentDir).canWrite()
        if (!parentWritable) {
            val fallbackRoot = File(
                PrivilegedBackend.defaultDumpDirectory().parentFile
                    ?: Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "AviumExtracted",
            ).apply { mkdirs() }
            return if (singleEntryName != null) {
                fallbackRoot.absolutePath
            } else {
                uniqueDestinationDir(fallbackRoot.absolutePath, baseName)
            }
        }
        return if (singleEntryName != null || !intoSubfolder) {
            parentDir
        } else {
            uniqueDestinationDir(parentDir, baseName)
        }
    }

    fun extractSingleArchiveEntryToCache(
        archivePath: String,
        innerEntryPath: String,
        passwordOverride: String? = null,
        onReady: (File) -> Unit,
    ) {
        archivePreviewJob?.cancel()
        archivePreviewJob = viewModelScope.launch {
            val cleanInner = innerEntryPath.trim('/').replace('\\', '/')
            val leafName = cleanInner.substringAfterLast('/').ifBlank { "entry" }
            val session = _uiState.value.archiveSession
            val effectivePassword = passwordOverride ?: session?.password
            val effectiveCharset = session?.charsetName ?: _uiState.value.zipCharset
            val archiveFile = File(archivePath)
            val cacheRoot = File(appContext.cacheDir, "archive_preview")
            val keyHash = sha256Short(
                "$archivePath|${archiveFile.length()}|${archiveFile.lastModified()}|$cleanInner",
            )
            val entryCacheDir = File(cacheRoot, keyHash)
            val directCached = File(entryCacheDir, cleanInner)
            val leafCached = File(entryCacheDir, leafName)

            val existing = withContext(Dispatchers.IO) {
                when {
                    directCached.exists() && directCached.isFile && directCached.length() >= 0L -> directCached
                    leafCached.exists() && leafCached.isFile && leafCached.length() >= 0L -> leafCached
                    else -> null
                }
            }
            if (existing != null) {
                onReady(existing)
                return@launch
            }

            val label = appContext.getString(R.string.archive_preview_loading)
            val previewCancelled = AtomicBoolean(false)
            _uiState.update {
                it.copy(
                    progress = OperationProgress(
                        label = label,
                        current = 0,
                        total = 0,
                        currentFileName = leafName,
                        cancellable = true,
                        id = "archive_preview",
                    ),
                )
            }
            val extractedRes = withContext(Dispatchers.IO) {
                runCatching {
                    entryCacheDir.mkdirs()
                    ArchiveEngine.extractArchive(
                        archiveFile = archiveFile,
                        destDir = entryCacheDir,
                        singleEntryName = cleanInner,
                        isCancelled = { previewCancelled.get() },
                        password = effectivePassword,
                        charsetName = effectiveCharset,
                    ).getOrThrow()
                    when {
                        directCached.exists() && directCached.isFile -> directCached
                        leafCached.exists() && leafCached.isFile -> leafCached
                        else -> entryCacheDir.walkTopDown().firstOrNull { it.isFile }
                            ?: throw IllegalStateException("Extracted file not found: $leafName")
                    }
                }
            }
            _uiState.update { cur ->
                if (cur.progress?.id == "archive_preview") cur.copy(progress = null) else cur
            }
            extractedRes.onSuccess { file ->
                onReady(file)
            }.onFailure { err ->
                if (err is ArchivePasswordRequiredException) {
                    pendingPreviewReadyCallback = onReady
                    _uiState.update {
                        it.copy(
                            archivePasswordPrompt = ArchivePasswordPromptState(
                                archivePath = archivePath,
                                archiveName = session?.archiveName ?: archiveFile.name,
                                wrongPassword = err.wrongPassword,
                                mode = "extract_single_cache",
                                singleEntry = cleanInner,
                            ),
                        )
                    }
                } else if (err !is CancellationException) {
                    emitError(err)
                }
            }
        }
    }

    fun extractArchiveSelection(
        intoSubfolder: Boolean = true,
        explicitInnerPaths: Set<String>? = null,
        customDestDir: String? = null,
        password: String? = null,
    ) {
        val session = _uiState.value.archiveSession ?: return
        val parentDir = session.parentDirPath.ifBlank { _uiState.value.currentPath }
        if (parentDir.isBlank() && customDestDir.isNullOrBlank()) return

        val rawSelectedInner = explicitInnerPaths ?: _uiState.value.selectedPaths
            .mapNotNull { parseArchiveVirtualPath(it)?.second }
            .filter { it.isNotBlank() }
            .toSet()

        val effectivePassword = password ?: session.password
        val effectiveCharset = session.charsetName
        val taskId = "extract_archive_${SystemClock.elapsedRealtime()}"
        val label = appContext.getString(R.string.action_extract)
        val baseName = suggestedExtractSubfolderName(session.archiveName)

        _uiState.update { it.copy(selectedPaths = emptySet()) }
        enqueueTask(
            id = taskId,
            label = label,
            initialProgress = OperationProgress(
                label = label,
                current = 0,
                total = if (rawSelectedInner.isNotEmpty()) rawSelectedInner.size else session.totalEntryCount.coerceAtLeast(1),
                currentFileName = session.archiveName,
                totalBytes = if (rawSelectedInner.isEmpty()) session.totalUncompressedBytes else 0L,
                cancellable = true,
                id = taskId,
            ),
        ) { isCancelled, onProgress ->
            val result = withContext(Dispatchers.IO) {
                val targetDestDirPath = resolveExtractDestDir(
                    parentDir = parentDir,
                    baseName = baseName,
                    intoSubfolder = intoSubfolder,
                    singleEntryName = null,
                    customDestDir = customDestDir,
                )
                val destFile = File(targetDestDirPath).apply { mkdirs() }
                val archiveFile = File(session.archivePath)

                if (rawSelectedInner.isNotEmpty()) {
                    val expanded = LinkedHashSet<String>()
                    for (sel in rawSelectedInner) {
                        val normSel = sel.trim('/')
                        expanded.add(normSel)
                        val prefix = "$normSel/"
                        for (entry in session.allEntries) {
                            val normEntry = entry.name.replace('\\', '/').trim('/')
                            if (normEntry == normSel || normEntry.startsWith(prefix)) {
                                expanded.add(entry.name)
                            }
                        }
                    }
                    ArchiveEngine.extractSelectedEntries(
                        archiveFile = archiveFile,
                        entryPaths = expanded,
                        destDir = destFile,
                        isCancelled = isCancelled,
                        onProgress = { p -> onProgress(p.copy(label = label, id = taskId)) },
                        password = effectivePassword,
                        charsetName = effectiveCharset,
                    )
                } else {
                    ArchiveEngine.extractArchive(
                        archiveFile = archiveFile,
                        destDir = destFile,
                        singleEntryName = null,
                        selectedEntries = null,
                        isCancelled = isCancelled,
                        onProgress = { p -> onProgress(p.copy(label = label, id = taskId)) },
                        password = effectivePassword,
                        charsetName = effectiveCharset,
                    )
                }
            }

            if (isCancelled()) {
                finishTaskNotification(taskId, label, null, isCancelled)
                return@enqueueTask
            }
            result.onSuccess { count ->
                val doneMsg = appContext.getString(R.string.task_completed_extract, count)
                finishTaskNotification(taskId, label, doneMsg, isCancelled, isError = false)
                emitMessage(doneMsg)
                invalidateDirCache(parentDir)
                if (!customDestDir.isNullOrBlank()) invalidateDirCache(customDestDir)
            }.onFailure { err ->
                if (err is ArchivePasswordRequiredException) {
                    finishTaskNotification(taskId, label, null, isCancelled)
                    pendingExplicitInnerPaths = rawSelectedInner
                    _uiState.update {
                        it.copy(
                            archivePasswordPrompt = ArchivePasswordPromptState(
                                archivePath = session.archivePath,
                                archiveName = session.archiveName,
                                wrongPassword = err.wrongPassword,
                                mode = "extract_selection",
                                intoSubfolder = intoSubfolder,
                                customDestDir = customDestDir,
                            ),
                        )
                    }
                } else if (err is CancellationException) {
                    finishTaskNotification(taskId, label, null, isCancelled)
                } else {
                    val detail = err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName
                    finishTaskNotification(taskId, label, detail, isCancelled, isError = true)
                    emitError(err)
                }
            }
        }
    }

    private data class ArchiveTreeBuildResult(
        val treeMap: Map<String, List<FileItem>>,
        val flatItems: List<FileItem>,
        val totalFileCount: Int,
        val totalUncompressedBytes: Long,
    )

    private fun buildArchiveVirtualTree(
        archivePath: String,
        rawEntries: List<ZipEntryItem>,
        sortField: SortField,
        sortOrder: SortOrder,
        foldersFirst: Boolean,
    ): ArchiveTreeBuildResult {
        val explicitEntries = HashMap<String, ZipEntryItem>(rawEntries.size)
        val dirSet = LinkedHashSet<String>()
        val childrenByParent = HashMap<String, LinkedHashSet<String>>()
        val dirTimestamps = HashMap<String, Long>()
        var totalFiles = 0
        var totalBytes = 0L

        fun registerChild(parentPath: String, childPath: String) {
            childrenByParent.getOrPut(parentPath) { LinkedHashSet() }.add(childPath)
        }

        fun ensureAncestors(normPath: String, timestamp: Long) {
            var cur = normPath
            while (true) {
                val slash = cur.lastIndexOf('/')
                val parent = if (slash > 0) cur.substring(0, slash) else ""
                registerChild(parent, cur)
                if (parent.isEmpty()) break
                dirSet.add(parent)
                if (timestamp > (dirTimestamps[parent] ?: 0L)) {
                    dirTimestamps[parent] = timestamp
                }
                cur = parent
            }
        }

        for (entry in rawEntries) {
            val cleaned = entry.name
                .replace('\\', '/')
                .trim('/')
                .split('/')
                .filter { it.isNotEmpty() && it != "." && it != ".." }
                .joinToString("/")
            if (cleaned.isEmpty()) continue

            explicitEntries[cleaned] = entry
            if (entry.isDirectory) {
                dirSet.add(cleaned)
                if (entry.lastModifiedMillis > (dirTimestamps[cleaned] ?: 0L)) {
                    dirTimestamps[cleaned] = entry.lastModifiedMillis
                }
            } else {
                totalFiles++
                totalBytes += entry.sizeBytes.coerceAtLeast(0L)
            }
            ensureAncestors(cleaned, entry.lastModifiedMillis)
        }

        val treeMap = HashMap<String, List<FileItem>>(childrenByParent.size + 1)
        val flatItems = ArrayList<FileItem>(explicitEntries.size + dirSet.size)

        val allParents = LinkedHashSet<String>()
        allParents.add("")
        allParents.addAll(childrenByParent.keys)
        allParents.addAll(dirSet)

        for (parent in allParents) {
            val childPaths = childrenByParent[parent].orEmpty()
            val items = ArrayList<FileItem>(childPaths.size)
            for (childPath in childPaths) {
                val explicit = explicitEntries[childPath]
                val isDir = childPath in dirSet || (explicit?.isDirectory == true)
                val segName = childPath.substringAfterLast('/')
                val directChildCount = if (isDir) (childrenByParent[childPath]?.size ?: 0) else -1
                val item = FileItem(
                    path = makeArchiveVirtualPath(archivePath, childPath),
                    name = segName,
                    isDirectory = isDir,
                    sizeBytes = if (isDir) 0L else (explicit?.sizeBytes ?: 0L),
                    lastModifiedMillis = explicit?.lastModifiedMillis ?: dirTimestamps[childPath] ?: 0L,
                    extension = if (isDir) "" else FileRepository.getExtension(segName),
                    mimeType = FileRepository.resolveMimeType(segName, isDir),
                    isHidden = segName.startsWith("."),
                    isSymlink = false,
                    childCount = directChildCount,
                    permissions = "",
                    canRead = true,
                    canWrite = false,
                )
                items.add(item)
                flatItems.add(item)
            }
            treeMap[parent] = FileRepository.sortFileItems(items, sortField, sortOrder, foldersFirst)
        }

        return ArchiveTreeBuildResult(
            treeMap = treeMap,
            flatItems = flatItems,
            totalFileCount = totalFiles,
            totalUncompressedBytes = totalBytes,
        )
    }

    private fun sha256Short(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.take(8).joinToString("") { "%02x".format(it) }
    }

    private suspend fun listDirectoryOutcome(
        dirPath: String,
        showHidden: Boolean,
        sortField: SortField,
        sortOrder: SortOrder,
        foldersFirst: Boolean,
    ): DirectoryLoadOutcome {
        val clean = if (dirPath == "/") "/" else dirPath.trimEnd('/')

        if (SafAccessHelper.isRestrictedAndroidDataPath(clean)) {
            val normPath = SafAccessHelper.normalizePath(clean)

            // 1. Try direct POSIX File.listFiles() first (succeeds on Android 10 & privileged builds)
            val directItems = withContext(Dispatchers.IO) {
                val dir = File(normPath)
                val rawFiles = if (dir.exists() && dir.isDirectory) dir.listFiles() else null
                val directAllowed = when {
                    rawFiles == null -> false
                    Build.VERSION.SDK_INT < Build.VERSION_CODES.R -> true
                    SafAccessHelper.isExactAndroidDataOrObbRoot(normPath) ->
                        rawFiles.any { it.name != appContext.packageName }
                    else -> {
                        val pkg = SafAccessHelper.extractPackageSegment(normPath)
                        (pkg == appContext.packageName) || dir.canRead()
                    }
                }
                if (directAllowed && rawFiles != null) {
                    val items = ArrayList<FileItem>(rawFiles.size)
                    for (file in rawFiles) {
                        val hidden = file.name.startsWith(".")
                        if (!showHidden && hidden) continue
                        items.add(FileRepository.toFileItem(file, includeChildCount = true))
                    }
                    FileRepository.sortFileItems(items, sortField, sortOrder, foldersFirst)
                } else {
                    null
                }
            }
            if (directItems != null) {
                return DirectoryLoadOutcome(items = directItems)
            }

            // 2. Persisted SAF tree covering this path -> list via DocumentsContract
            val treeUri = withContext(Dispatchers.IO) {
                SafAccessHelper.findPersistedTreeForPath(appContext, normPath)
            }
            if (treeUri != null) {
                val safRes = withContext(Dispatchers.IO) {
                    SafAccessHelper.listSafDirectory(
                        context = appContext,
                        treeUri = treeUri,
                        targetPath = normPath,
                        showHidden = showHidden,
                        sortField = sortField,
                        sortOrder = sortOrder,
                        foldersFirst = foldersFirst,
                    )
                }
                if (safRes.isSuccess) {
                    return DirectoryLoadOutcome(
                        items = safRes.getOrThrow(),
                        isSafBacked = true,
                    )
                }
            }

            // 3. Root fallback (su / KernelSU) via /data/media/0/Android/...
            val caps = _uiState.value.capabilities
            if (caps.hasRoot || caps.canBrowseRoot) {
                val rootPath = SafAccessHelper.toRootDataMediaPath(normPath) ?: normPath
                val priv = privilegedBackend.listRootDirectory(
                    path = rootPath,
                    showHidden = showHidden,
                    sortField = sortField,
                    sortOrder = sortOrder,
                    foldersFirst = foldersFirst,
                )
                if (priv.isSuccess) {
                    val mapped = priv.getOrThrow().map { item ->
                        item.copy(path = SafAccessHelper.fromRootDataMediaPath(item.path))
                    }
                    return DirectoryLoadOutcome(items = mapped)
                }
            }

            // 4. Restricted and not yet authorized -> prompt user with MD3E SAF Access Card
            val authorizedSubdirs = withContext(Dispatchers.IO) {
                SafAccessHelper.listPersistedSubdirPaths(appContext, normPath)
            }
            return DirectoryLoadOutcome(
                items = emptyList(),
                needsAndroidDataSafAccess = true,
                authorizedSubdirs = authorizedSubdirs,
            )
        }

        val isStandardStorage = clean.startsWith("/storage/") || clean.startsWith("/sdcard")
        if (isStandardStorage) {
            val std = withContext(Dispatchers.IO) {
                fileRepo.listDirectory(clean, showHidden, sortField, sortOrder, foldersFirst)
            }
            if (std.isSuccess) return DirectoryLoadOutcome(items = std.getOrThrow())
        }
        val caps = _uiState.value.capabilities
        if (caps.canBrowseRoot) {
            val priv = privilegedBackend.listRootDirectory(clean, showHidden, sortField, sortOrder, foldersFirst)
            if (priv.isSuccess) return DirectoryLoadOutcome(items = priv.getOrThrow())
        }
        val fallback = withContext(Dispatchers.IO) {
            fileRepo.listDirectory(clean, showHidden, sortField, sortOrder, foldersFirst)
        }
        return fallback.fold(
            onSuccess = { DirectoryLoadOutcome(items = it) },
            onFailure = { DirectoryLoadOutcome(items = emptyList(), error = it) },
        )
    }

    private fun loadDirectory(dirPath: String, hasCached: Boolean = false) {
        if (dirPath.isBlank()) return
        val clean = if (dirPath == "/") "/" else dirPath.trimEnd('/')
        sortJob?.cancel()
        loadDirJob?.cancel()
        loadDirJob = viewModelScope.launch {
            if (!hasCached) {
                _uiState.update {
                    it.copy(
                        isLoading = it.entries.isEmpty(),
                        isStreamingMore = false,
                    )
                }
            } else {
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        isRefreshingSubtle = true,
                    )
                }
            }
            val s = _uiState.value
            val isStandardFastPath =
                (clean.startsWith("/storage/") || clean.startsWith("/sdcard")) &&
                    !SafAccessHelper.isRestrictedAndroidDataPath(clean)

            if (isStandardFastPath) {
                var receivedFinal = false
                val progressiveResult = try {
                    val items = fileRepo.listDirectoryProgressive(
                        clean,
                        s.showHidden,
                        s.sortField,
                        s.sortOrder,
                        s.foldersFirst,
                    ) { batchItems, isFinal ->
                        if (isFinal) {
                            receivedFinal = true
                            putCachedDir(clean, batchItems)
                        }
                        _uiState.update { cur ->
                            if (cur.currentPath != clean) {
                                cur
                            } else {
                                val nextSelected = if (isFinal && cur.selectedPaths.isNotEmpty()) {
                                    val valid = batchItems.mapTo(HashSet(batchItems.size)) { it.path }
                                    cur.selectedPaths.filterTo(HashSet()) { it in valid }
                                } else {
                                    cur.selectedPaths
                                }
                                cur.copy(
                                    entries = batchItems,
                                    selectedPaths = nextSelected,
                                    isLoading = false,
                                    isStreamingMore = !isFinal,
                                    isRefreshingSubtle = if (isFinal) false else cur.isRefreshingSubtle,
                                    needsAndroidDataSafAccess = false,
                                    isSafBackedDirectory = false,
                                    authorizedAndroidDataSubdirs = emptyList(),
                                )
                            }
                        }
                    }
                    Result.success(items)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Result.failure(t)
                }

                if (progressiveResult.isSuccess) {
                    if (!receivedFinal) {
                        val finalList = progressiveResult.getOrDefault(emptyList())
                        putCachedDir(clean, finalList)
                        _uiState.update { cur ->
                            if (cur.currentPath != clean) {
                                cur
                            } else {
                                val nextSelected = if (cur.selectedPaths.isNotEmpty()) {
                                    val valid = finalList.mapTo(HashSet(finalList.size)) { it.path }
                                    cur.selectedPaths.filterTo(HashSet()) { it in valid }
                                } else {
                                    cur.selectedPaths
                                }
                                cur.copy(
                                    entries = finalList,
                                    selectedPaths = nextSelected,
                                    isLoading = false,
                                    isStreamingMore = false,
                                    isRefreshingSubtle = false,
                                    needsAndroidDataSafAccess = false,
                                    isSafBackedDirectory = false,
                                    authorizedAndroidDataSubdirs = emptyList(),
                                )
                            }
                        }
                    }
                    return@launch
                }
            }

            val outcome = listDirectoryOutcome(
                dirPath = clean,
                showHidden = s.showHidden,
                sortField = s.sortField,
                sortOrder = s.sortOrder,
                foldersFirst = s.foldersFirst,
            )
            if (outcome.error == null && !outcome.needsAndroidDataSafAccess) {
                putCachedDir(clean, outcome.items)
            }
            _uiState.update { cur ->
                if (cur.currentPath != clean) {
                    cur
                } else {
                    val nextSelected = if (cur.selectedPaths.isNotEmpty()) {
                        val valid = outcome.items.mapTo(HashSet(outcome.items.size)) { it.path }
                        cur.selectedPaths.filterTo(HashSet()) { it in valid }
                    } else {
                        cur.selectedPaths
                    }
                    cur.copy(
                        entries = outcome.items,
                        selectedPaths = nextSelected,
                        needsAndroidDataSafAccess = outcome.needsAndroidDataSafAccess,
                        isSafBackedDirectory = outcome.isSafBacked,
                        authorizedAndroidDataSubdirs = outcome.authorizedSubdirs,
                        isLoading = false,
                        isStreamingMore = false,
                        isRefreshingSubtle = false,
                    )
                }
            }
            if (outcome.error != null && !outcome.needsAndroidDataSafAccess) {
                emitError(outcome.error)
            }
        }
    }

    fun onSafTreeGranted(uri: Uri) {
        viewModelScope.launch {
            val grantedPath = withContext(Dispatchers.IO) {
                SafAccessHelper.persistTreeGrant(appContext, uri)
            }
            emitMessage(appContext.getString(R.string.msg_saf_granted))
            if (!grantedPath.isNullOrBlank()) {
                navigateTo(grantedPath)
            } else {
                val cur = _uiState.value.currentPath
                if (cur.isNotBlank()) loadDirectory(cur)
            }
        }
    }

    fun emitUserMessage(message: String) {
        emitMessage(message)
    }

    suspend fun listInstalledPackagesForAndroidData(): List<Pair<String, String>> =
        withContext(Dispatchers.IO) {
            SafAccessHelper.listInstalledPackagesForAndroidData(appContext)
        }

    private fun toEffectiveRootPath(path: String): String =
        if (SafAccessHelper.isRestrictedAndroidDataPath(path)) {
            SafAccessHelper.toRootDataMediaPath(path) ?: path
        } else {
            path
        }

    suspend fun resolveReadablePath(path: String): String = withContext(Dispatchers.IO) {
        val file = File(path)
        if (file.exists() && file.canRead()) return@withContext path
        if (SafAccessHelper.isRestrictedAndroidDataPath(path)) {
            val tree = SafAccessHelper.findPersistedTreeForPath(appContext, path)
            if (tree != null) {
                val cached = SafAccessHelper.copySafFileToCache(appContext, tree, path)
                if (cached != null) return@withContext cached.absolutePath
            }
        }
        if (privilegedBackend.capabilities.value.hasRoot) {
            val staged = privilegedBackend.stageRootFileForRead(toEffectiveRootPath(path)).getOrNull()
            if (staged != null && staged.exists() && staged.canRead()) {
                return@withContext staged.absolutePath
            }
        }
        path
    }

    suspend fun resolveReadablePath(item: FileItem): String? =
        runCatching { resolveReadablePath(item.path) }.getOrNull()

    suspend fun readHeaderBytes(path: String, maxBytes: Int = 4096): ByteArray? = withContext(Dispatchers.IO) {
        runCatching {
            val limit = maxBytes.coerceIn(1, 65536)
            val file = File(path)
            if (file.exists() && file.isFile && file.canRead()) {
                FileInputStream(file).use { fis ->
                    val buf = ByteArray(limit)
                    val read = fis.read(buf)
                    if (read > 0) return@runCatching buf.copyOf(read)
                }
            }
            if (SafAccessHelper.isRestrictedAndroidDataPath(path)) {
                val tree = SafAccessHelper.findPersistedTreeForPath(appContext, path)
                if (tree != null) {
                    val cached = SafAccessHelper.copySafFileToCache(appContext, tree, path)
                    if (cached != null && cached.canRead()) {
                        FileInputStream(cached).use { fis ->
                            val buf = ByteArray(limit)
                            val read = fis.read(buf)
                            if (read > 0) return@runCatching buf.copyOf(read)
                        }
                    }
                }
            }
            if (privilegedBackend.capabilities.value.hasRoot) {
                val rootPath = toEffectiveRootPath(path)
                if (privilegedBackend.ensureRootDaemon()) {
                    val rr = privilegedBackend.rootDaemonClient.readFile(rootPath, 0L, limit).getOrNull()
                    if (rr != null && rr.data.isNotEmpty()) return@runCatching rr.data
                }
                val staged = privilegedBackend.stageRootFileForRead(rootPath).getOrNull()
                if (staged != null && staged.canRead()) {
                    FileInputStream(staged).use { fis ->
                        val buf = ByteArray(limit)
                        val read = fis.read(buf)
                        if (read > 0) return@runCatching buf.copyOf(read)
                    }
                }
            }
            null
        }.getOrNull()
    }

    fun installApk(
        readablePath: String,
        onLaunched: () -> Unit = {},
        onNeedUnknownSources: () -> Unit,
    ) {
        viewModelScope.launch {
            val label = appContext.getString(R.string.apk_install)
            val fallbackName = File(readablePath).name
            val resolvedPath = resolveReadablePath(readablePath)
            val outcome = try {
                ApkInspector.install(appContext, resolvedPath) { current, total, currentName ->
                    if (total > 1) {
                        _uiState.update {
                            it.copy(
                                progress = OperationProgress(
                                    label = label,
                                    current = current,
                                    total = total,
                                    currentFileName = currentName.ifBlank { fallbackName },
                                ),
                            )
                        }
                    }
                }
            } finally {
                _uiState.update { cur ->
                    if (cur.progress?.label == label) cur.copy(progress = null) else cur
                }
            }
            when (outcome) {
                is ApkInstallOutcome.Launched -> {
                    onLaunched()
                    emitMessage(appContext.getString(R.string.apk_install_started))
                }

                is ApkInstallOutcome.NeedsUnknownSourcesPermission -> {
                    emitMessage(appContext.getString(R.string.apk_need_unknown_sources))
                    onNeedUnknownSources()
                }

                is ApkInstallOutcome.Failed -> {
                    emitMessage(appContext.getString(R.string.apk_install_failed, outcome.message))
                }
            }
        }
    }

    // =========================================================================
    // Image Mounting, super.img, External Disks, FS Repair, DSU, Dumper
    // =========================================================================

    fun mountImageFile(
        path: String,
        readOnly: Boolean = true,
        fsTypeHint: String = "",
        onSparseSuperDetected: ((String) -> Unit)? = null,
        onMountedNavigate: ((String) -> Unit)? = null,
    ) {
        val taskId = "mount_image_${SystemClock.elapsedRealtime()}"
        val label = appContext.getString(R.string.action_mount_image)
        val unsparseLabel = appContext.getString(R.string.msg_unsparsing_image)
        val fileName = File(path).name
        enqueueTask(
            id = taskId,
            label = label,
            initialProgress = OperationProgress(
                label = label,
                current = 0,
                total = 0,
                currentFileName = fileName,
                cancellable = true,
                id = taskId,
            ),
        ) { isCancelled, onProgress ->
            val result = privilegedBackend.mountImageFile(
                filePath = path,
                readOnly = readOnly,
                fsTypeHint = fsTypeHint,
                onProgress = { bytesDone, totalBytes, speedBps ->
                    if (!isCancelled()) {
                        val pct = if (totalBytes > 0L) ((bytesDone * 100L) / totalBytes).toInt().coerceIn(0, 100) else 0
                        onProgress(
                            OperationProgress(
                                label = unsparseLabel,
                                current = pct,
                                total = if (totalBytes > 0L) 100 else 0,
                                currentFileName = fileName,
                                bytesProcessed = bytesDone,
                                totalBytes = totalBytes,
                                speedBytesPerSec = speedBps,
                                etaSeconds = estimateEtaSeconds(bytesDone, totalBytes, speedBps),
                                cancellable = true,
                                id = taskId,
                            ),
                        )
                    }
                },
            )
            if (isCancelled()) {
                result.getOrNull()?.let { m -> runCatching { privilegedBackend.unmountImage(m) } }
                finishTaskNotification(taskId, label, null, isCancelled)
                return@enqueueTask
            }
            result.onSuccess { mount ->
                val msg = appContext.getString(R.string.msg_image_mounted, mount.mountPoint)
                finishTaskNotification(taskId, label, msg, isCancelled, isError = false)
                emitMessage(msg)
                onMountedNavigate?.invoke(mount.mountPoint)
            }.onFailure { err ->
                if (err is SparseSuperImageException) {
                    finishTaskNotification(taskId, label, null, isCancelled)
                    emitMessage(appContext.getString(R.string.msg_simg_opened_as_super))
                    onSparseSuperDetected?.invoke(err.imagePath)
                } else if (err is CancellationException) {
                    finishTaskNotification(taskId, label, null, isCancelled)
                } else {
                    val detail = err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName
                    finishTaskNotification(taskId, label, detail, isCancelled, isError = true)
                    emitError(err)
                }
            }
        }
    }

    fun unmountImage(mount: ActiveImageMount) {
        viewModelScope.launch {
            val wasInside = _uiState.value.currentPath.startsWith(mount.mountPoint)
            privilegedBackend.unmountImage(mount)
                .onSuccess {
                    emitMessage(appContext.getString(R.string.msg_image_unmounted, mount.displayName))
                    if (wasInside) {
                        val primary = _uiState.value.volumes.firstOrNull { it.isPrimary }
                            ?: _uiState.value.volumes.firstOrNull()
                        if (primary != null) openVolume(primary)
                    }
                }
                .onFailure { emitError(it) }
        }
    }

    fun convertSparseImageToRaw(
        srcPath: String,
        onDone: (String) -> Unit = {},
    ) {
        val trimmed = srcPath.trim()
        if (trimmed.isEmpty()) return
        val srcFile = File(trimmed)
        val parentDir = srcFile.parentFile ?: File("/storage/emulated/0")
        val rawBase = srcFile.name.let { name ->
            val lower = name.lowercase(Locale.ROOT)
            when {
                lower.endsWith(".simg") -> name.dropLast(5)
                lower.endsWith(".img") -> name.dropLast(4)
                else -> name
            }
        }.ifBlank { "image" }

        var destFile = File(parentDir, "$rawBase.raw.img")
        var suffix = 1
        while (destFile.exists()) {
            destFile = File(parentDir, "${rawBase}_$suffix.raw.img")
            suffix++
        }

        val taskId = "convert_simg_${SystemClock.elapsedRealtime()}"
        val label = appContext.getString(R.string.action_convert_simg_raw)
        val outName = destFile.name
        enqueueTask(
            id = taskId,
            label = label,
            initialProgress = OperationProgress(
                label = label,
                current = 0,
                total = 100,
                currentFileName = outName,
                cancellable = true,
                id = taskId,
            ),
        ) { isCancelled, onProgress ->
            val startedMs = SystemClock.elapsedRealtime()
            var lastEmitMs = 0L

            fun emitConvertProgress(bytesDone: Long, totalBytes: Long, force: Boolean = false) {
                val now = SystemClock.elapsedRealtime()
                if (!force && now - lastEmitMs < 120L) return
                lastEmitMs = now
                val elapsedSec = ((now - startedMs).coerceAtLeast(1L)) / 1000.0
                val speed = if (elapsedSec > 0.05) (bytesDone / elapsedSec).toLong() else 0L
                val pct = if (totalBytes > 0L) ((bytesDone * 100L) / totalBytes).toInt().coerceIn(0, 100) else 0
                onProgress(
                    OperationProgress(
                        label = label,
                        current = pct,
                        total = if (totalBytes > 0L) 100 else 0,
                        currentFileName = outName,
                        bytesProcessed = bytesDone,
                        totalBytes = totalBytes,
                        speedBytesPerSec = speed,
                        etaSeconds = estimateEtaSeconds(bytesDone, totalBytes, speed),
                        cancellable = true,
                        id = taskId,
                    ),
                )
            }

            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val directReadable = srcFile.exists() && srcFile.isFile && srcFile.canRead()
                    var daemonSucceeded = false
                    if (privilegedBackend.ensureRootDaemon()) {
                        val myUid = Process.myUid()
                        val rpc = privilegedBackend.rootDaemonClient.unsparseImage(
                            srcPath = trimmed,
                            dstPath = destFile.absolutePath,
                            chmodMode = 0x1A4,
                            chownUid = myUid,
                            chownGid = myUid,
                            onProgress = { written, total ->
                                if (!isCancelled()) {
                                    emitConvertProgress(written, total)
                                }
                            },
                        )
                        if (rpc.isSuccess) {
                            daemonSucceeded = true
                        } else {
                            val err = rpc.exceptionOrNull()
                            runCatching { destFile.delete() }
                            if (err is CancellationException || isCancelled()) {
                                throw CancellationException("Cancelled")
                            }
                            if (!directReadable) {
                                throw err ?: IllegalStateException("Failed to convert sparse image")
                            }
                        }
                    }

                    if (!daemonSucceeded) {
                        if (!directReadable) {
                            throw SecurityException("Cannot read sparse image: $trimmed")
                        }
                        unsparseSparseImageFallback(
                            srcFile = srcFile,
                            dstFile = destFile,
                            isCancelled = isCancelled,
                            onProgress = { written, total -> emitConvertProgress(written, total) },
                        )
                    }

                    if (isCancelled()) {
                        runCatching { destFile.delete() }
                        throw CancellationException("Cancelled")
                    }
                    destFile
                }
            }

            if (isCancelled()) {
                withContext(Dispatchers.IO) { runCatching { destFile.delete() } }
                finishTaskNotification(taskId, label, null, isCancelled)
                return@enqueueTask
            }

            result.onSuccess { rawFile ->
                val msg = appContext.getString(R.string.msg_simg_converted, rawFile.name)
                finishTaskNotification(taskId, label, msg, isCancelled, isError = false)
                emitMessage(msg)
                refreshAfterMutation()
                onDone(rawFile.absolutePath)
            }.onFailure { err ->
                withContext(Dispatchers.IO) { runCatching { destFile.delete() } }
                if (err is CancellationException) {
                    finishTaskNotification(taskId, label, null, isCancelled)
                } else {
                    val detail = err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName
                    finishTaskNotification(taskId, label, detail, isCancelled, isError = true)
                    emitError(err)
                }
            }
        }
    }

    private suspend fun unsparseSparseImageFallback(
        srcFile: File,
        dstFile: File,
        isCancelled: () -> Boolean,
        onProgress: (writtenBytes: Long, totalRawBytes: Long) -> Unit,
    ) {
        fun readU16LE(b: ByteArray, o: Int): Int =
            (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)
        fun readIntLE(b: ByteArray, o: Int): Int =
            (b[o].toInt() and 0xFF) or
                ((b[o + 1].toInt() and 0xFF) shl 8) or
                ((b[o + 2].toInt() and 0xFF) shl 16) or
                ((b[o + 3].toInt() and 0xFF) shl 24)
        fun readU32LE(b: ByteArray, o: Int): Long = readIntLE(b, o).toLong() and 0xFFFFFFFFL
        fun readFully(input: BufferedInputStream, dst: ByteArray, len: Int) {
            var off = 0
            while (off < len) {
                val n = input.read(dst, off, len - off)
                if (n <= 0) throw IllegalStateException("Unexpected EOF in sparse image")
                off += n
            }
        }
        fun skipFully(input: BufferedInputStream, count: Long) {
            var rem = count
            val scratch = ByteArray(8192)
            while (rem > 0L) {
                val n = input.read(scratch, 0, minOf(rem, scratch.size.toLong()).toInt())
                if (n <= 0) throw IllegalStateException("Unexpected EOF while skipping sparse bytes")
                rem -= n
            }
        }

        dstFile.parentFile?.mkdirs()
        BufferedInputStream(FileInputStream(srcFile), 256 * 1024).use { input ->
            val hdr = ByteArray(28)
            readFully(input, hdr, 28)
            if (readIntLE(hdr, 0) != 0xED26FF3A.toInt()) {
                throw IllegalArgumentException("Not a valid Android sparse image")
            }
            val majorVersion = readU16LE(hdr, 4)
            if (majorVersion != 1) {
                throw IllegalArgumentException("Unsupported Android sparse major version: $majorVersion")
            }
            val fileHdrSz = readU16LE(hdr, 8).toLong()
            val chunkHdrSz = readU16LE(hdr, 10).toLong()
            val blkSz = readU32LE(hdr, 12)
            val totalBlks = readU32LE(hdr, 16)
            val totalChunks = readU32LE(hdr, 20)
            if (fileHdrSz < 28L || chunkHdrSz < 12L || blkSz == 0L || (blkSz and 3L) != 0L) {
                throw IllegalArgumentException("Malformed Android sparse header")
            }
            if (fileHdrSz > 28L) skipFully(input, fileHdrSz - 28L)

            val totalRawBytes = totalBlks * blkSz
            val chunkHdr = ByteArray(12)
            val ioBuf = ByteArray(256 * 1024)
            val fillPattern = ByteArray(4)

            RandomAccessFile(dstFile, "rw").use { out ->
                out.setLength(0L)
                var outPos = 0L

                for (chunkIdx in 0L until totalChunks) {
                    if (isCancelled()) throw CancellationException("Cancelled")
                    kotlin.coroutines.coroutineContext.ensureActive()
                    readFully(input, chunkHdr, 12)
                    if (chunkHdrSz > 12L) skipFully(input, chunkHdrSz - 12L)

                    val chunkType = readU16LE(chunkHdr, 0)
                    val chunkBlocks = readU32LE(chunkHdr, 4)
                    val totalSz = readU32LE(chunkHdr, 8)
                    val payloadSz = totalSz - chunkHdrSz
                    val outBytes = chunkBlocks * blkSz

                    when (chunkType) {
                        0xCAC1 -> { // RAW
                            var rem = outBytes
                            while (rem > 0L) {
                                if (isCancelled()) throw CancellationException("Cancelled")
                                val toRead = minOf(rem, ioBuf.size.toLong()).toInt()
                                readFully(input, ioBuf, toRead)
                                out.write(ioBuf, 0, toRead)
                                rem -= toRead
                                outPos += toRead
                                onProgress(outPos, totalRawBytes)
                            }
                            if (payloadSz > outBytes) skipFully(input, payloadSz - outBytes)
                        }
                        0xCAC2 -> { // FILL
                            if (payloadSz < 4L) throw IllegalArgumentException("Truncated FILL chunk")
                            readFully(input, fillPattern, 4)
                            if (payloadSz > 4L) skipFully(input, payloadSz - 4L)
                            val isZeroFill = fillPattern[0] == 0.toByte() &&
                                fillPattern[1] == 0.toByte() &&
                                fillPattern[2] == 0.toByte() &&
                                fillPattern[3] == 0.toByte()
                            if (isZeroFill) {
                                outPos += outBytes
                                out.seek(outPos)
                                onProgress(outPos, totalRawBytes)
                            } else {
                                var i = 0
                                while (i + 4 <= ioBuf.size) {
                                    ioBuf[i] = fillPattern[0]
                                    ioBuf[i + 1] = fillPattern[1]
                                    ioBuf[i + 2] = fillPattern[2]
                                    ioBuf[i + 3] = fillPattern[3]
                                    i += 4
                                }
                                var rem = outBytes
                                while (rem > 0L) {
                                    if (isCancelled()) throw CancellationException("Cancelled")
                                    val toWrite = minOf(rem, ioBuf.size.toLong()).toInt()
                                    out.write(ioBuf, 0, toWrite)
                                    rem -= toWrite
                                    outPos += toWrite
                                    onProgress(outPos, totalRawBytes)
                                }
                            }
                        }
                        0xCAC3 -> { // DONT_CARE
                            if (payloadSz > 0L) skipFully(input, payloadSz)
                            outPos += outBytes
                            out.seek(outPos)
                            onProgress(outPos, totalRawBytes)
                        }
                        0xCAC4 -> { // CRC32
                            if (payloadSz > 0L) skipFully(input, payloadSz)
                        }
                        else -> throw IllegalArgumentException("Unknown sparse chunk type: 0x${chunkType.toString(16)}")
                    }
                }
                if (totalRawBytes > 0L) {
                    out.setLength(totalRawBytes)
                }
                onProgress(totalRawBytes, totalRawBytes)
            }
        }
    }

    suspend fun loadSuperImageInfo(path: String, isLive: Boolean, slot: Int): Result<SuperImageInfo> {
        return if (isLive) {
            SuperImageEngine.inspectLiveSuperPartition(appContext, privilegedBackend, slotIndex = slot)
        } else {
            SuperImageEngine.inspectSuperImage(path, slotIndex = slot, backend = privilegedBackend)
        }
    }

    suspend fun checkIsSuperImage(path: String): Boolean = withContext(Dispatchers.IO) {
        SuperImageEngine.isSuperImageFile(path)
    }

    fun extractSuperPartition(superInfo: SuperImageInfo, partition: LpPartitionInfo) {
        val taskId = "extract_super_${SystemClock.elapsedRealtime()}"
        val label = appContext.getString(R.string.super_action_extract_img)
        val initialOutName = "${partition.name}.img"
        enqueueTask(
            id = taskId,
            label = label,
            initialProgress = OperationProgress(
                label = label,
                current = 0,
                total = 100,
                currentFileName = initialOutName,
                cancellable = true,
                id = taskId,
            ),
        ) { isCancelled, onProgress ->
            val destFile = withContext(Dispatchers.IO) {
                val destDir = PrivilegedBackend.defaultDumpDirectory().apply { mkdirs() }
                uniqueDestinationFile(destDir, partition.name, ".img")
            }
            val outName = destFile.name
            val startedMs = SystemClock.elapsedRealtime()
            val res = SuperImageEngine.extractLogicalPartition(
                superInfo = superInfo,
                partition = partition,
                destFile = destFile,
                backend = privilegedBackend,
            ) { written, total ->
                if (isCancelled()) throw CancellationException("Cancelled")
                val elapsedMs = (SystemClock.elapsedRealtime() - startedMs).coerceAtLeast(1L)
                val speed = (written * 1000L) / elapsedMs
                val pct = if (total > 0L) ((written * 100L) / total).toInt().coerceIn(0, 100) else 0
                onProgress(
                    OperationProgress(
                        label = label,
                        current = pct,
                        total = 100,
                        currentFileName = outName,
                        bytesProcessed = written,
                        totalBytes = total,
                        speedBytesPerSec = speed,
                        etaSeconds = estimateEtaSeconds(written, total, speed),
                        cancellable = true,
                        id = taskId,
                    ),
                )
            }
            if (isCancelled()) {
                withContext(Dispatchers.IO) { runCatching { destFile.delete() } }
                finishTaskNotification(taskId, label, null, isCancelled)
                return@enqueueTask
            }
            res.onSuccess { out ->
                val msg = appContext.getString(R.string.msg_super_extracted, out.absolutePath)
                finishTaskNotification(taskId, label, msg, isCancelled, isError = false)
                emitMessage(msg)
            }.onFailure { err ->
                if (err is CancellationException) {
                    withContext(Dispatchers.IO) { runCatching { destFile.delete() } }
                    finishTaskNotification(taskId, label, null, isCancelled)
                } else {
                    val detail = err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName
                    finishTaskNotification(taskId, label, detail, isCancelled, isError = true)
                    emitError(err)
                }
            }
        }
    }

    fun mountSuperPartition(
        superInfo: SuperImageInfo,
        partition: LpPartitionInfo,
        onMountedNavigate: (String) -> Unit,
    ) {
        val taskId = "mount_super_${SystemClock.elapsedRealtime()}"
        val label = appContext.getString(R.string.super_action_mount_browse)
        enqueueTask(
            id = taskId,
            label = label,
            initialProgress = OperationProgress(
                label = label,
                current = 0,
                total = 100,
                currentFileName = partition.name,
                cancellable = true,
                id = taskId,
            ),
        ) { isCancelled, onProgress ->
            val startedMs = SystemClock.elapsedRealtime()
            val res = SuperImageEngine.mountLogicalPartition(
                context = appContext,
                superInfo = superInfo,
                partition = partition,
                backend = privilegedBackend,
            ) { written, total ->
                if (isCancelled()) throw CancellationException("Cancelled")
                val elapsedMs = (SystemClock.elapsedRealtime() - startedMs).coerceAtLeast(1L)
                val speed = (written * 1000L) / elapsedMs
                val pct = if (total > 0L) ((written * 100L) / total).toInt().coerceIn(0, 100) else 0
                onProgress(
                    OperationProgress(
                        label = label,
                        current = pct,
                        total = 100,
                        currentFileName = partition.name,
                        bytesProcessed = written,
                        totalBytes = total,
                        speedBytesPerSec = speed,
                        etaSeconds = estimateEtaSeconds(written, total, speed),
                        cancellable = true,
                        id = taskId,
                    ),
                )
            }
            if (isCancelled()) {
                res.getOrNull()?.let { m -> runCatching { privilegedBackend.unmountImage(m) } }
                finishTaskNotification(taskId, label, null, isCancelled)
                return@enqueueTask
            }
            res.onSuccess { mount ->
                val msg = appContext.getString(R.string.msg_image_mounted, mount.mountPoint)
                finishTaskNotification(taskId, label, msg, isCancelled, isError = false)
                emitMessage(msg)
                onMountedNavigate(mount.mountPoint)
            }.onFailure { err ->
                if (err is CancellationException) {
                    finishTaskNotification(taskId, label, null, isCancelled)
                } else {
                    val detail = err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName
                    finishTaskNotification(taskId, label, detail, isCancelled, isError = true)
                    emitError(err)
                }
            }
        }
    }

    fun mountExternalVolume(volId: String) {
        viewModelScope.launch {
            privilegedBackend.mountVolume(volId)
                .onSuccess {
                    emitMessage(appContext.getString(R.string.msg_operation_done))
                    delay(400L)
                    refreshToolsData()
                    refreshAll()
                }
                .onFailure { emitError(it) }
        }
    }

    fun unmountExternalVolume(volId: String) {
        viewModelScope.launch {
            privilegedBackend.unmountVolume(volId)
                .onSuccess {
                    emitMessage(appContext.getString(R.string.msg_operation_done))
                    delay(400L)
                    refreshToolsData()
                    refreshAll()
                }
                .onFailure { emitError(it) }
        }
    }

    fun formatExternalVolume(volId: String) {
        viewModelScope.launch {
            privilegedBackend.formatVolume(volId)
                .onSuccess {
                    emitMessage(appContext.getString(R.string.msg_operation_done))
                    delay(600L)
                    refreshToolsData()
                    refreshAll()
                }
                .onFailure { emitError(it) }
        }
    }

    fun partitionPublic(diskId: String) {
        viewModelScope.launch {
            privilegedBackend.partitionPublic(diskId)
                .onSuccess {
                    emitMessage(appContext.getString(R.string.msg_operation_done))
                    delay(800L)
                    refreshToolsData()
                    refreshAll()
                }
                .onFailure { emitError(it) }
        }
    }

    fun partitionPrivate(diskId: String) {
        viewModelScope.launch {
            privilegedBackend.partitionPrivate(diskId)
                .onSuccess {
                    emitMessage(appContext.getString(R.string.msg_operation_done))
                    delay(800L)
                    refreshToolsData()
                    refreshAll()
                }
                .onFailure { emitError(it) }
        }
    }

    fun partitionMixed(diskId: String, ratio: Int) {
        viewModelScope.launch {
            privilegedBackend.partitionMixed(diskId, ratio)
                .onSuccess {
                    emitMessage(appContext.getString(R.string.msg_operation_done))
                    delay(800L)
                    refreshToolsData()
                    refreshAll()
                }
                .onFailure { emitError(it) }
        }
    }

    suspend fun readPartitionTable(blockDev: String): Result<String> =
        privilegedBackend.readPartitionTable(blockDev)

    suspend fun createExternalPartition(blockDev: String, sizeMb: Long, typeCode: String): Result<String> =
        privilegedBackend.createExternalPartition(blockDev, sizeMb, typeCode)

    suspend fun deleteExternalPartition(blockDev: String, partNum: Int): Result<String> =
        privilegedBackend.deleteExternalPartition(blockDev, partNum)

    suspend fun zapAndInitGpt(blockDev: String): Result<String> =
        privilegedBackend.zapAndInitGpt(blockDev)

    fun runFsRepair(targetPath: String, fsType: String, mode: FsRepairMode) {
        viewModelScope.launch {
            _uiState.update { it.copy(isFsRepairRunning = true) }
            val res = privilegedBackend.checkOrRepairFilesystem(targetPath, fsType, mode)
            res.onSuccess { report ->
                _uiState.update { it.copy(isFsRepairRunning = false, lastFsRepairResult = report) }
                emitMessage(appContext.getString(R.string.msg_fs_repair_done, report.fsType, report.exitCode))
            }.onFailure { err ->
                _uiState.update { it.copy(isFsRepairRunning = false) }
                emitError(err)
            }
        }
    }

    fun clearFsRepairResult() {
        _uiState.update { it.copy(lastFsRepairResult = null) }
    }

    private fun isDsuUserdataPartition(name: String): Boolean =
        name.equals("userdata_gsi", ignoreCase = true) ||
            name.lowercase(Locale.ROOT).startsWith("userdata")

    fun mapDsuPartition(slot: String, name: String, enableVerity: Boolean, readOnly: Boolean) {
        viewModelScope.launch {
            try {
                privilegedBackend.mapDsuPartition(slot, name, enableVerity, readOnly)
                    .onSuccess {
                        emitMessage(appContext.getString(R.string.msg_operation_done))
                        refreshToolsData()
                        val caps = privilegedBackend.capabilities.value
                        if (isDsuUserdataPartition(name) &&
                            caps.mountManagerAvailable &&
                            caps.dsuAvailable
                        ) {
                            mountDsuUserdataExternal(
                                slot = slot,
                                userId = 0,
                                secret = "",
                                readOnly = readOnly,
                                fromDialog = false,
                            )
                        }
                    }
                    .onFailure { emitError(it) }
            } finally {
                _uiState.update { it.copy(dsuActionSeq = it.dsuActionSeq + 1L) }
            }
        }
    }

    fun unmapDsuPartition(slot: String, name: String) {
        viewModelScope.launch {
            try {
                privilegedBackend.unmapDsuPartition(slot, name)
                    .onSuccess {
                        emitMessage(appContext.getString(R.string.msg_operation_done))
                        refreshToolsData()
                    }
                    .onFailure { emitError(it) }
            } finally {
                _uiState.update { it.copy(dsuActionSeq = it.dsuActionSeq + 1L) }
            }
        }
    }

    fun mountDsuPartition(slot: String, name: String, fsType: String, readOnly: Boolean) {
        val caps = privilegedBackend.capabilities.value
        if (isDsuUserdataPartition(name) &&
            caps.mountManagerAvailable &&
            caps.dsuAvailable
        ) {
            mountDsuUserdataExternal(
                slot = slot,
                userId = 0,
                secret = "",
                readOnly = readOnly,
                fromDialog = false,
            )
            return
        }
        viewModelScope.launch {
            try {
                privilegedBackend.mountDsuPartition(slot, name, fsType, readOnly)
                    .onSuccess { mnt ->
                        emitMessage(appContext.getString(R.string.msg_image_mounted, mnt))
                        refreshToolsData()
                    }
                    .onFailure { emitError(it) }
            } finally {
                _uiState.update { it.copy(dsuActionSeq = it.dsuActionSeq + 1L) }
            }
        }
    }

    fun unmountDsuPartition(slot: String, name: String, mountPath: String) {
        viewModelScope.launch {
            try {
                privilegedBackend.unmountDsuPartition(slot, name, mountPath)
                    .onSuccess {
                        emitMessage(appContext.getString(R.string.msg_operation_done))
                        refreshToolsData()
                    }
                    .onFailure { emitError(it) }
            } finally {
                _uiState.update { it.copy(dsuActionSeq = it.dsuActionSeq + 1L) }
            }
        }
    }

    fun mountDsuUserdataExternal(
        slot: String,
        userId: Int,
        secret: String,
        readOnly: Boolean,
        fromDialog: Boolean,
    ) {
        viewModelScope.launch {
            try {
                val res = privilegedBackend.mountDsuUserdataAsExternal(slot, userId, secret, readOnly)
                res.onSuccess { path ->
                    _uiState.update { it.copy(dsuFbePrompt = null) }
                    emitMessage(appContext.getString(R.string.msg_image_mounted, path))
                    refreshToolsData()
                    refreshAll()
                }.onFailure { err ->
                    val raw = err.message.orEmpty()
                    if (raw.contains("FBE_CE_LOCKED", ignoreCase = true)) {
                        val retry = fromDialog || secret.isNotEmpty()
                        _uiState.update {
                            it.copy(
                                dsuFbePrompt = DsuFbePromptState(
                                    slot = slot,
                                    userId = userId,
                                    readOnly = readOnly,
                                    errorDetail = if (retry) raw else null,
                                    isRetry = retry,
                                ),
                            )
                        }
                    } else {
                        emitError(err)
                    }
                }
            } finally {
                _uiState.update { it.copy(dsuActionSeq = it.dsuActionSeq + 1L) }
            }
        }
    }

    fun unmountDsuUserdataExternal(slot: String) {
        viewModelScope.launch {
            try {
                privilegedBackend.unmountDsuUserdataExternal(slot)
                    .onSuccess {
                        emitMessage(appContext.getString(R.string.msg_operation_done))
                        refreshToolsData()
                        refreshAll()
                    }
                    .onFailure { emitError(it) }
            } finally {
                _uiState.update { it.copy(dsuActionSeq = it.dsuActionSeq + 1L) }
            }
        }
    }

    fun dismissDsuFbePrompt() {
        _uiState.update { it.copy(dsuFbePrompt = null) }
    }

    fun refreshDevicePartitions() {
        viewModelScope.launch {
            val parts = privilegedBackend.listDevicePartitions().getOrDefault(emptyList())
            _uiState.update { it.copy(devicePartitions = parts) }
        }
    }

    fun dumpPartition(part: DevicePartitionInfo) {
        val taskId = "dump_part_${SystemClock.elapsedRealtime()}"
        val label = appContext.getString(R.string.tools_dumper_dump_btn)
        val initialOutName = "${part.name}.img"
        enqueueTask(
            id = taskId,
            label = label,
            initialProgress = OperationProgress(
                label = label,
                current = 0,
                total = 100,
                currentFileName = initialOutName,
                cancellable = true,
                id = taskId,
            ),
        ) { isCancelled, onProgress ->
            val outFile = withContext(Dispatchers.IO) {
                val outDir = PrivilegedBackend.defaultDumpDirectory().apply { mkdirs() }
                uniqueDestinationFile(outDir, part.name, ".img")
            }
            val outName = outFile.name
            val startedMs = SystemClock.elapsedRealtime()
            val res = privilegedBackend.dumpPartition(part, outFile) { written, total ->
                if (isCancelled()) throw CancellationException("Cancelled")
                val elapsedMs = (SystemClock.elapsedRealtime() - startedMs).coerceAtLeast(1L)
                val speed = (written * 1000L) / elapsedMs
                val pct = if (total > 0L) ((written * 100L) / total).toInt().coerceIn(0, 100) else 0
                onProgress(
                    OperationProgress(
                        label = label,
                        current = pct,
                        total = 100,
                        currentFileName = outName,
                        bytesProcessed = written,
                        totalBytes = total,
                        speedBytesPerSec = speed,
                        etaSeconds = estimateEtaSeconds(written, total, speed),
                        cancellable = true,
                        id = taskId,
                    ),
                )
            }
            if (isCancelled()) {
                withContext(Dispatchers.IO) { runCatching { outFile.delete() } }
                finishTaskNotification(taskId, label, null, isCancelled)
                return@enqueueTask
            }
            res.onSuccess { f ->
                val msg = appContext.getString(R.string.msg_partition_dumped, f.absolutePath)
                finishTaskNotification(taskId, label, msg, isCancelled, isError = false)
                emitMessage(msg)
            }.onFailure { err ->
                if (err is CancellationException) {
                    withContext(Dispatchers.IO) { runCatching { outFile.delete() } }
                    finishTaskNotification(taskId, label, null, isCancelled)
                } else {
                    val detail = err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName
                    finishTaskNotification(taskId, label, detail, isCancelled, isError = true)
                    emitError(err)
                }
            }
        }
    }

    // =========================================================================
    // Standard File Operations & Categories
    // =========================================================================

    fun openCategory(category: FileCategory) {
        if (category == FileCategory.EMPTY_FOLDERS) {
            openEmptyFolders()
            return
        }
        categoryJob?.cancel()
        _uiState.update {
            it.copy(
                activeCategory = category,
                showingEmptyFolders = false,
                selectedPaths = emptySet(),
                isLoading = true,
                categoryTruncated = false,
            )
        }
        categoryJob = viewModelScope.launch {
            val items = withContext(Dispatchers.IO) {
                volumeRepo.queryCategoryFiles(category, limit = CATEGORY_QUERY_LIMIT)
            }
            _uiState.update {
                it.copy(
                    categoryEntries = items,
                    categoryTruncated = items.size >= CATEGORY_QUERY_LIMIT,
                    isLoading = false,
                )
            }
        }
    }

    fun openEmptyFolders() {
        categoryJob?.cancel()
        _uiState.update {
            it.copy(
                activeCategory = null,
                showingEmptyFolders = true,
                selectedPaths = emptySet(),
                isLoading = true,
                categoryTruncated = false,
            )
        }
        categoryJob = viewModelScope.launch {
            val rootPath = _uiState.value.activeVolume?.takeIf { it.kind != VolumeKind.ROOT_FS }?.path
                ?: _uiState.value.volumes.firstOrNull()?.path
                ?: "/storage/emulated/0"
            val emptyFolders = withContext(Dispatchers.IO) {
                volumeRepo.findEmptyFolders(rootPath, maxResults = 300)
            }
            _uiState.update {
                it.copy(
                    categoryEntries = emptyFolders,
                    categoryTruncated = emptyFolders.size >= 300,
                    isLoading = false,
                )
            }
        }
    }

    fun toggleSelection(path: String) {
        _uiState.update { state ->
            val next = state.selectedPaths.toMutableSet()
            if (!next.add(path)) {
                next.remove(path)
            }
            state.copy(selectedPaths = next)
        }
    }

    fun selectAll(paths: List<String>? = null) {
        _uiState.update { state ->
            val target = paths ?: when {
                state.searchQuery.isNotBlank() -> state.searchResults.map { it.path }
                else -> state.entries.map { it.path }
            }
            state.copy(selectedPaths = target.toSet())
        }
    }

    fun invertSelection(paths: List<String>? = null) {
        _uiState.update { state ->
            val visible = (paths ?: when {
                state.searchQuery.isNotBlank() -> state.searchResults.map { it.path }
                else -> state.entries.map { it.path }
            }).toSet()
            state.copy(selectedPaths = visible - state.selectedPaths)
        }
    }

    fun clearSelection() {
        _uiState.update { it.copy(selectedPaths = emptySet()) }
    }

    fun setSearchQuery(q: String) {
        searchJob?.cancel()
        if (q.isBlank()) {
            _uiState.update {
                it.copy(
                    searchQuery = "",
                    isSearching = false,
                    isGlobalSearch = false,
                    searchResults = emptyList(),
                    selectedPaths = emptySet(),
                )
            }
            return
        }
        _uiState.update {
            it.copy(
                searchQuery = q,
                isSearching = true,
                isGlobalSearch = false,
                selectedPaths = emptySet(),
            )
        }
        searchJob = viewModelScope.launch {
            delay(180L)
            val state = _uiState.value
            val trimmed = q.trim()
            val results = if (state.archiveSession != null) {
                val needle = trimmed.lowercase(Locale.ROOT)
                val snapshot = synchronized(archiveTreeLock) { archiveAllFlatItems }
                withContext(Dispatchers.Default) {
                    snapshot.filter { item ->
                        item.name.lowercase(Locale.ROOT).contains(needle) ||
                            (parseArchiveVirtualPath(item.path)?.second?.lowercase(Locale.ROOT)?.contains(needle) == true)
                    }.take(300)
                }
            } else {
                val root = state.currentPath.ifBlank {
                    state.activeVolume?.path ?: state.volumes.firstOrNull()?.path ?: "/storage/emulated/0"
                }
                withContext(Dispatchers.IO) {
                    val rootDir = File(root)
                    val caps = _uiState.value.capabilities
                    val needsRootSearch = caps.hasRoot && (
                        root == "/" ||
                            !rootDir.canRead() ||
                            SafAccessHelper.isRestrictedAndroidDataPath(root)
                        )
                    if (needsRootSearch) {
                        val effectiveRoot = toEffectiveRootPath(root)
                        val rootFound = privilegedBackend.searchRootDirectory(
                            basePath = effectiveRoot,
                            query = trimmed,
                            maxResults = 250,
                        ).getOrNull()
                        if (rootFound != null) {
                            if (SafAccessHelper.isRestrictedAndroidDataPath(root)) {
                                rootFound.map { it.copy(path = SafAccessHelper.fromRootDataMediaPath(it.path)) }
                            } else {
                                rootFound
                            }
                        } else {
                            fileRepo.searchFiles(root, trimmed, state.showHidden, maxResults = 250)
                        }
                    } else {
                        fileRepo.searchFiles(
                            rootPath = root,
                            query = trimmed,
                            showHidden = state.showHidden,
                            maxResults = 250,
                        )
                    }
                }
            }
            _uiState.update {
                it.copy(
                    searchResults = results,
                    isSearching = false,
                )
            }
        }
    }

    fun globalSearch(query: String) {
        val trimmed = query.trim()
        searchJob?.cancel()
        if (trimmed.isEmpty()) {
            _uiState.update {
                it.copy(
                    searchQuery = "",
                    isSearching = false,
                    isGlobalSearch = false,
                    searchResults = emptyList(),
                    selectedPaths = emptySet(),
                )
            }
            return
        }
        _uiState.update {
            it.copy(
                searchQuery = trimmed,
                isSearching = true,
                isGlobalSearch = true,
                selectedPaths = emptySet(),
                archiveSession = null,
            )
        }
        searchJob = viewModelScope.launch {
            val state = _uiState.value
            val searchRoots = buildSet {
                state.volumes
                    .filter { it.kind != VolumeKind.ROOT_FS && it.path.isNotBlank() }
                    .forEach { add(it.path) }
                state.activeImageMounts
                    .filter { it.mountPoint.isNotBlank() }
                    .forEach { add(it.mountPoint) }
                if (isEmpty()) add("/storage/emulated/0")
            }.toList()

            val merged = withContext(Dispatchers.IO) {
                val perRootResults = searchRoots.map { rootPath ->
                    async {
                        val dir = File(rootPath)
                        if (dir.canRead()) {
                            fileRepo.searchFiles(
                                rootPath = rootPath,
                                query = trimmed,
                                showHidden = state.showHidden,
                                maxResults = 150,
                            )
                        } else if (state.capabilities.hasRoot) {
                            privilegedBackend.searchRootDirectory(
                                basePath = rootPath,
                                query = trimmed,
                                maxResults = 150,
                            ).getOrDefault(emptyList())
                        } else {
                            emptyList()
                        }
                    }
                }.awaitAll()
                val seen = HashSet<String>()
                val combined = ArrayList<FileItem>()
                for (list in perRootResults) {
                    for (item in list) {
                        if (seen.add(item.path)) {
                            combined.add(item)
                            if (combined.size >= 300) break
                        }
                    }
                    if (combined.size >= 300) break
                }
                combined
            }
            _uiState.update {
                it.copy(
                    searchResults = merged,
                    isSearching = false,
                    isGlobalSearch = true,
                )
            }
        }
    }

    fun setSortField(field: SortField) {
        val state = _uiState.value
        if (state.sortField == field) return
        _uiState.update { it.copy(sortField = field) }
        viewModelScope.launch(Dispatchers.IO) { userPrefsStore.setSortField(field) }
        resortCurrentEntriesInMemory(field, state.sortOrder, state.foldersFirst)
    }

    fun setSortOrder(order: SortOrder) {
        val state = _uiState.value
        if (state.sortOrder == order) return
        _uiState.update { it.copy(sortOrder = order) }
        viewModelScope.launch(Dispatchers.IO) { userPrefsStore.setSortOrder(order) }
        resortCurrentEntriesInMemory(state.sortField, order, state.foldersFirst)
    }

    fun setViewMode(mode: ViewMode) {
        if (_uiState.value.viewMode == mode) return
        _uiState.update { it.copy(viewMode = mode) }
        viewModelScope.launch(Dispatchers.IO) { userPrefsStore.setViewMode(mode) }
    }

    fun setShowHidden(show: Boolean) {
        if (_uiState.value.showHidden == show) return
        invalidateDirCache()
        _uiState.update { it.copy(showHidden = show) }
        viewModelScope.launch(Dispatchers.IO) { userPrefsStore.setShowHidden(show) }
        loadDirectory(_uiState.value.currentPath)
        val q = _uiState.value.searchQuery
        if (q.isNotBlank()) {
            if (_uiState.value.isGlobalSearch) globalSearch(q) else setSearchQuery(q)
        }
    }

    fun setFoldersFirst(foldersFirst: Boolean) {
        val state = _uiState.value
        if (state.foldersFirst == foldersFirst) return
        _uiState.update { it.copy(foldersFirst = foldersFirst) }
        viewModelScope.launch(Dispatchers.IO) { userPrefsStore.setFoldersFirst(foldersFirst) }
        resortCurrentEntriesInMemory(state.sortField, state.sortOrder, foldersFirst)
    }

    fun setKeepClipboardOnCopy(keep: Boolean) {
        if (_uiState.value.keepClipboardOnCopy == keep) return
        _uiState.update { it.copy(keepClipboardOnCopy = keep) }
        viewModelScope.launch(Dispatchers.IO) { userPrefsStore.setKeepClipboardOnCopy(keep) }
    }

    private fun resortCurrentEntriesInMemory(
        sortField: SortField,
        sortOrder: SortOrder,
        foldersFirst: Boolean,
    ) {
        sortJob?.cancel()
        val state = _uiState.value
        val activeArchive = state.archiveSession
        if (activeArchive != null) {
            sortJob = viewModelScope.launch {
                val resortedTree = withContext(Dispatchers.Default) {
                    val snapshot = synchronized(archiveTreeLock) { archiveTreeCache }
                    snapshot.mapValues { (_, list) ->
                        FileRepository.sortFileItems(list, sortField, sortOrder, foldersFirst)
                    }
                }
                synchronized(archiveTreeLock) {
                    archiveTreeCache = resortedTree
                }
                val currentInner = _uiState.value.archiveSession?.innerPath?.trim('/') ?: return@launch
                _uiState.update { cur ->
                    if (cur.archiveSession?.archivePath != activeArchive.archivePath) {
                        cur
                    } else {
                        cur.copy(entries = resortedTree[currentInner].orEmpty())
                    }
                }
            }
            return
        }
        val path = state.currentPath
        invalidateDirCache()
        if (state.isStreamingMore || (state.isLoading && state.entries.isEmpty())) {
            if (path.isNotBlank()) {
                loadDirectory(path, hasCached = false)
            }
            return
        }
        val currentEntries = state.entries
        if (currentEntries.isEmpty()) return
        sortJob = viewModelScope.launch {
            val sorted = withContext(Dispatchers.Default) {
                FileRepository.sortFileItems(currentEntries, sortField, sortOrder, foldersFirst)
            }
            if (path.isNotBlank()) {
                putCachedDir(path, sorted)
            }
            _uiState.update { cur ->
                if (cur.currentPath != path ||
                    cur.sortField != sortField ||
                    cur.sortOrder != sortOrder ||
                    cur.foldersFirst != foldersFirst
                ) {
                    cur
                } else {
                    cur.copy(entries = sorted)
                }
            }
        }
    }

    fun createFolder(name: String) {
        val trimmed = name.trim()
        val parent = _uiState.value.currentPath
        if (trimmed.isEmpty() || parent.isBlank()) return
        if (trimmed.contains('/') || trimmed == "." || trimmed == "..") {
            emitError(IllegalArgumentException("Invalid folder name: $trimmed"))
            return
        }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                val direct = fileRepo.createFolder(parent, trimmed)
                if (direct.isSuccess) {
                    Result.success(Unit)
                } else {
                    var safOk = false
                    if (SafAccessHelper.isRestrictedAndroidDataPath(parent)) {
                        val tree = SafAccessHelper.findPersistedTreeForPath(appContext, parent)
                        if (tree != null && SafAccessHelper.createSafFolder(appContext, tree, parent, trimmed)) {
                            safOk = true
                        }
                    }
                    if (safOk) {
                        Result.success(Unit)
                    } else if (!File(parent).canWrite() && privilegedBackend.capabilities.value.hasRoot) {
                        val rootParent = toEffectiveRootPath(parent).trimEnd('/')
                        val targetPath = if (rootParent.isEmpty()) "/$trimmed" else "$rootParent/$trimmed"
                        privilegedBackend.createRootFolder(targetPath)
                    } else {
                        direct.map { Unit }
                    }
                }
            }
            result.onSuccess {
                emitMessage(appContext.getString(R.string.msg_created))
                refreshAfterMutation()
            }.onFailure { err ->
                emitError(err)
            }
        }
    }

    fun createFile(name: String) {
        val trimmed = name.trim()
        val parent = _uiState.value.currentPath
        if (trimmed.isEmpty() || parent.isBlank()) return
        if (trimmed.contains('/') || trimmed == "." || trimmed == "..") {
            emitError(IllegalArgumentException("Invalid file name: $trimmed"))
            return
        }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                val direct = fileRepo.createFile(parent, trimmed)
                if (direct.isSuccess) {
                    Result.success(Unit)
                } else {
                    var safOk = false
                    if (SafAccessHelper.isRestrictedAndroidDataPath(parent)) {
                        val tree = SafAccessHelper.findPersistedTreeForPath(appContext, parent)
                        if (tree != null && SafAccessHelper.createSafFile(appContext, tree, parent, trimmed)) {
                            safOk = true
                        }
                    }
                    if (safOk) {
                        Result.success(Unit)
                    } else if (!File(parent).canWrite() && privilegedBackend.capabilities.value.hasRoot) {
                        val rootParent = toEffectiveRootPath(parent).trimEnd('/')
                        val targetPath = if (rootParent.isEmpty()) "/$trimmed" else "$rootParent/$trimmed"
                        privilegedBackend.createRootFile(targetPath)
                    } else {
                        direct.map { Unit }
                    }
                }
            }
            result.onSuccess {
                emitMessage(appContext.getString(R.string.msg_created))
                refreshAfterMutation()
            }.onFailure { err ->
                emitError(err)
            }
        }
    }

    fun renameItem(item: FileItem, newName: String) {
        val trimmed = newName.trim()
        if (trimmed.isEmpty() || trimmed == item.name) return
        if (trimmed.contains('/') || trimmed == "." || trimmed == "..") {
            emitError(IllegalArgumentException("Invalid name: $trimmed"))
            return
        }
        viewModelScope.launch {
            val oldPath = item.path
            val parentDir = File(oldPath).parent.orEmpty()
            val newPath = if (parentDir == "/") "/$trimmed" else "$parentDir/$trimmed"
            val result = withContext(Dispatchers.IO) {
                val direct = fileRepo.rename(oldPath, trimmed)
                if (direct.isSuccess) {
                    Result.success(Unit)
                } else {
                    var safOk = false
                    if (SafAccessHelper.isRestrictedAndroidDataPath(oldPath)) {
                        val tree = SafAccessHelper.findPersistedTreeForPath(appContext, oldPath)
                        if (tree != null && SafAccessHelper.renameSafItem(appContext, tree, oldPath, trimmed)) {
                            safOk = true
                        }
                    }
                    if (safOk) {
                        Result.success(Unit)
                    } else if ((!File(parentDir).canWrite() || !File(oldPath).exists()) &&
                        privilegedBackend.capabilities.value.hasRoot
                    ) {
                        val rootSrc = toEffectiveRootPath(oldPath)
                        val rootParent = File(rootSrc).parent.orEmpty().trimEnd('/')
                        val rootDst = if (rootParent.isEmpty()) "/$trimmed" else "$rootParent/$trimmed"
                        privilegedBackend.renameRootPath(rootSrc, rootDst)
                    } else {
                        direct.map { Unit }
                    }
                }
            }
            result.onSuccess {
                // Immediately update in-memory lists and bookmarks so no ghost entries linger
                val updatedBookmarks = withContext(Dispatchers.IO) {
                    var list = bookmarkStore.getBookmarks()
                    val oldPrefix = oldPath.trimEnd('/') + "/"
                    var changed = false
                    for (bm in list.toList()) {
                        if (bm.path == oldPath) {
                            bookmarkStore.removeBookmark(oldPath)
                            if (item.isDirectory) {
                                list = bookmarkStore.addBookmark(newPath, trimmed)
                            } else {
                                list = bookmarkStore.getBookmarks()
                            }
                            changed = true
                        } else if (item.isDirectory && bm.path.startsWith(oldPrefix)) {
                            val updatedChildPath = newPath.trimEnd('/') + "/" + bm.path.removePrefix(oldPrefix)
                            bookmarkStore.removeBookmark(bm.path)
                            list = bookmarkStore.addBookmark(updatedChildPath, bm.label)
                            changed = true
                        }
                    }
                    if (changed) list else null
                }
                fun remapItem(entry: FileItem): FileItem {
                    if (entry.path != oldPath) return entry
                    val newExt = if (entry.isDirectory) "" else FileRepository.getExtension(trimmed)
                    return entry.copy(
                        path = newPath,
                        name = trimmed,
                        extension = newExt,
                        mimeType = FileRepository.resolveMimeType(trimmed, entry.isDirectory),
                        isHidden = trimmed.startsWith("."),
                    )
                }
                _uiState.update { cur ->
                    cur.copy(
                        entries = cur.entries.map(::remapItem),
                        searchResults = cur.searchResults.map(::remapItem),
                        categoryEntries = cur.categoryEntries.map(::remapItem),
                        recentFiles = cur.recentFiles.map(::remapItem),
                        bookmarks = updatedBookmarks ?: cur.bookmarks,
                    )
                }
                emitMessage(appContext.getString(R.string.msg_renamed))
                refreshAfterMutation()
            }.onFailure { err ->
                emitError(err)
            }
        }
    }

    fun stageClipboard(paths: List<String>, op: ClipboardOp) {
        if (paths.isEmpty()) return
        _uiState.update {
            it.copy(
                clipboard = ClipboardState(op = op, paths = paths),
                selectedPaths = emptySet(),
            )
        }
    }

    fun clearClipboard() {
        _uiState.update { it.copy(clipboard = null) }
    }

    fun resolvePasteConflict(resolution: ConflictResolution, applyToAll: Boolean) {
        val deferred = pendingConflictDeferred
        pendingConflictDeferred = null
        _uiState.update { it.copy(pasteConflict = null) }
        deferred?.complete(resolution to applyToAll)
    }

    fun cancelPasteConflict() {
        val deferred = pendingConflictDeferred
        pendingConflictDeferred = null
        _uiState.update { it.copy(pasteConflict = null) }
        deferred?.cancel(CancellationException("Conflict cancelled by user"))
    }

    private suspend fun checkDestinationExists(destCandidate: String, hasRoot: Boolean): Boolean {
        val f = File(destCandidate)
        if (f.exists() || FileRepository.isSymlink(f)) return true
        if (SafAccessHelper.isRestrictedAndroidDataPath(destCandidate)) {
            val tree = SafAccessHelper.findPersistedTreeForPath(appContext, destCandidate)
            if (tree != null) {
                val parent = f.parent
                if (!parent.isNullOrBlank()) {
                    val listed = SafAccessHelper.listSafDirectory(
                        context = appContext,
                        treeUri = tree,
                        targetPath = parent,
                        showHidden = true,
                    ).getOrNull()
                    if (listed != null && listed.any { it.name == f.name }) return true
                }
            }
        }
        val parentDir = f.parentFile
        if (hasRoot && (parentDir == null || !parentDir.canRead() || !parentDir.canWrite())) {
            val rootDst = toEffectiveRootPath(destCandidate)
            if (privilegedBackend.ensureRootDaemon()) {
                val st = privilegedBackend.rootDaemonClient.stat(rootDst).getOrNull()
                if (st != null) return st.exists
            }
            val res = privilegedBackend.runRoot("[ -e ${PrivilegedBackend.shellQuote(rootDst)} ]", timeoutSec = 5L)
            return res.isSuccess
        }
        return false
    }

    fun pasteClipboard() {
        val clip = _uiState.value.clipboard ?: return
        val destDir = _uiState.value.currentPath
        if (destDir.isBlank()) return
        val taskId = "clipboard_${SystemClock.elapsedRealtime()}"
        val isMove = clip.op == ClipboardOp.MOVE
        val title = appContext.getString(if (isMove) R.string.action_move else R.string.action_copy)

        enqueueTask(
            id = taskId,
            label = title,
            initialProgress = OperationProgress(
                label = title,
                current = 0,
                total = clip.paths.size,
                currentFileName = "",
                cancellable = true,
                id = taskId,
            ),
        ) { isCancelled, onProgress ->
            val caps = privilegedBackend.capabilities.value
            val destFileObj = File(destDir)
            val destIsSaf = SafAccessHelper.isRestrictedAndroidDataPath(destDir) &&
                !destFileObj.canWrite() &&
                withContext(Dispatchers.IO) { SafAccessHelper.findPersistedTreeForPath(appContext, destDir) != null }
            val destNeedsRoot = !destIsSaf && !destFileObj.canWrite() && caps.hasRoot

            val result = withContext(Dispatchers.IO) {
                runCatching {
                    var applyAllResolution: ConflictResolution? = null
                    var completedItems = 0
                    val totalItems = clip.paths.size

                    for ((idx, srcPath) in clip.paths.withIndex()) {
                        if (isCancelled()) throw CancellationException("Cancelled")
                        val srcFile = File(srcPath)
                        val srcName = srcFile.name.ifBlank { "item_$idx" }
                        val destCandidatePath = if (destDir == "/") "/$srcName" else "${destDir.trimEnd('/')}/$srcName"
                        val samePath = srcPath.trimEnd('/') == destCandidatePath.trimEnd('/')

                        val srcIsSaf = SafAccessHelper.isRestrictedAndroidDataPath(srcPath) &&
                            !srcFile.canRead() &&
                            SafAccessHelper.findPersistedTreeForPath(appContext, srcPath) != null
                        val srcNeedsRoot = !srcIsSaf && (!srcFile.exists() || !srcFile.canRead() || (isMove && !srcFile.canWrite())) && caps.hasRoot
                        val srcIsDir = when {
                            srcFile.exists() -> srcFile.isDirectory
                            caps.hasRoot && privilegedBackend.ensureRootDaemon() ->
                                privilegedBackend.rootDaemonClient.stat(toEffectiveRootPath(srcPath)).getOrNull()?.isDir == true
                            else -> false
                        }

                        if (samePath && isMove) {
                            completedItems++
                            continue
                        }

                        var resolution = ConflictResolution.RENAME
                        if (!samePath) {
                            val existsAtDest = checkDestinationExists(destCandidatePath, caps.hasRoot)
                            if (existsAtDest) {
                                resolution = applyAllResolution ?: run {
                                    val deferred = CompletableDeferred<Pair<ConflictResolution, Boolean>>()
                                    pendingConflictDeferred = deferred
                                    _uiState.update {
                                        it.copy(
                                            pasteConflict = PasteConflictPrompt(
                                                sourcePath = srcPath,
                                                destPath = destCandidatePath,
                                                itemName = srcName,
                                                isDirectory = srcIsDir,
                                                remainingCount = (totalItems - idx - 1).coerceAtLeast(0),
                                            ),
                                        )
                                    }
                                    try {
                                        val (chosen, applyAll) = deferred.await()
                                        if (applyAll) applyAllResolution = chosen
                                        chosen
                                    } finally {
                                        pendingConflictDeferred = null
                                        _uiState.update { it.copy(pasteConflict = null) }
                                    }
                                }
                            }
                        }

                        if (resolution == ConflictResolution.SKIP) {
                            completedItems++
                            continue
                        }

                        val useRootBackend = (srcNeedsRoot || destNeedsRoot) && caps.hasRoot
                        when {
                            useRootBackend -> {
                                val rootSrc = toEffectiveRootPath(srcPath)
                                val rootDestParent = toEffectiveRootPath(destDir).trimEnd('/')
                                var rootDst = if (rootDestParent.isEmpty()) "/$srcName" else "$rootDestParent/$srcName"
                                if (resolution == ConflictResolution.RENAME && (samePath || checkDestinationExists(destCandidatePath, true))) {
                                    val (stem, ext) = FileRepository.splitNameAndExtension(srcName, srcIsDir)
                                    var counter = 1
                                    while (true) {
                                        val renamed = "$stem ($counter)$ext"
                                        val cand = if (rootDestParent.isEmpty()) "/$renamed" else "$rootDestParent/$renamed"
                                        if (!checkDestinationExists(SafAccessHelper.fromRootDataMediaPath(cand), true)) {
                                            rootDst = cand
                                            break
                                        }
                                        counter++
                                    }
                                } else if (resolution == ConflictResolution.REPLACE && !samePath) {
                                    privilegedBackend.deleteRootPath(rootDst)
                                }
                                val itemStartMs = SystemClock.elapsedRealtime()
                                privilegedBackend.copyOrMoveRootPath(
                                    srcPath = rootSrc,
                                    dstPath = rootDst,
                                    isMove = isMove,
                                    onProgress = { doneBytes, totBytes ->
                                        if (!isCancelled()) {
                                            val elapsedMs = (SystemClock.elapsedRealtime() - itemStartMs).coerceAtLeast(1L)
                                            val speed = (doneBytes * 1000L) / elapsedMs
                                            onProgress(
                                                OperationProgress(
                                                    label = title,
                                                    current = idx,
                                                    total = totalItems,
                                                    currentFileName = srcName,
                                                    bytesProcessed = doneBytes,
                                                    totalBytes = totBytes,
                                                    speedBytesPerSec = speed,
                                                    etaSeconds = estimateEtaSeconds(doneBytes, totBytes, speed),
                                                    cancellable = true,
                                                    id = taskId,
                                                ),
                                            )
                                        }
                                    },
                                ).getOrThrow()
                            }

                            srcIsSaf && !destIsSaf -> {
                                SafAccessHelper.copyFromSafToLocal(
                                    context = appContext,
                                    srcPath = srcPath,
                                    destDir = destFileObj,
                                    isMove = isMove,
                                    conflictResolution = resolution,
                                    isCancelled = isCancelled,
                                    onProgress = { p -> onProgress(p.copy(label = title, id = taskId)) },
                                ).getOrThrow()
                            }

                            !srcIsSaf && destIsSaf -> {
                                SafAccessHelper.copyFromLocalToSaf(
                                    context = appContext,
                                    srcFile = srcFile,
                                    destSafDir = destDir,
                                    isMove = isMove,
                                    conflictResolution = resolution,
                                    isCancelled = isCancelled,
                                    onProgress = { p -> onProgress(p.copy(label = title, id = taskId)) },
                                ).getOrThrow()
                            }

                            srcIsSaf && destIsSaf -> {
                                val stageDir = File(appContext.cacheDir, "saf_cache/stage_${SystemClock.elapsedRealtime()}").apply { mkdirs() }
                                try {
                                    val staged = SafAccessHelper.copyFromSafToLocal(
                                        context = appContext,
                                        srcPath = srcPath,
                                        destDir = stageDir,
                                        isMove = false,
                                        conflictResolution = ConflictResolution.REPLACE,
                                        isCancelled = isCancelled,
                                        onProgress = { p -> onProgress(p.copy(label = title, id = taskId)) },
                                    ).getOrThrow()
                                    SafAccessHelper.copyFromLocalToSaf(
                                        context = appContext,
                                        srcFile = staged,
                                        destSafDir = destDir,
                                        isMove = false,
                                        conflictResolution = resolution,
                                        isCancelled = isCancelled,
                                        onProgress = { p -> onProgress(p.copy(label = title, id = taskId)) },
                                    ).getOrThrow()
                                    if (isMove) {
                                        val srcTree = SafAccessHelper.findPersistedTreeForPath(appContext, srcPath)
                                        if (srcTree != null) {
                                            SafAccessHelper.deleteSafItem(appContext, srcTree, srcPath)
                                        }
                                    }
                                } finally {
                                    runCatching { stageDir.deleteRecursively() }
                                }
                            }

                            else -> {
                                fileRepo.copyOrMoveAll(
                                    sourcePaths = listOf(srcPath),
                                    destDirPath = destDir,
                                    op = clip.op,
                                    onProgress = { p ->
                                        onProgress(
                                            p.copy(
                                                label = title,
                                                current = idx,
                                                total = totalItems,
                                                id = taskId,
                                            ),
                                        )
                                    },
                                    conflictResolution = resolution,
                                    isCancelled = isCancelled,
                                    label = title,
                                ).getOrThrow()
                            }
                        }
                        completedItems++
                    }
                    completedItems
                }
            }

            if (isCancelled()) {
                finishTaskNotification(taskId, title, null, isCancelled)
                return@enqueueTask
            }
            result.onSuccess {
                val keepOnCopy = clip.op == ClipboardOp.COPY && _uiState.value.keepClipboardOnCopy
                if (!keepOnCopy) {
                    _uiState.update { it.copy(clipboard = null) }
                }
                val msg = appContext.getString(if (isMove) R.string.msg_moved else R.string.msg_copied)
                finishTaskNotification(taskId, title, msg, isCancelled, isError = false)
                emitMessage(msg)
                refreshAfterMutation()
            }.onFailure { err ->
                if (err is CancellationException) {
                    finishTaskNotification(taskId, title, null, isCancelled)
                } else {
                    val detail = err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName
                    finishTaskNotification(taskId, title, detail, isCancelled, isError = true)
                    emitError(err)
                }
            }
        }
    }

    fun deleteItems(paths: List<String>) {
        if (paths.isEmpty()) return
        val taskId = "delete_${SystemClock.elapsedRealtime()}"
        val deleteLabel = appContext.getString(R.string.action_delete)
        _uiState.update { it.copy(selectedPaths = emptySet()) }

        enqueueTask(
            id = taskId,
            label = deleteLabel,
            initialProgress = OperationProgress(
                label = deleteLabel,
                current = 0,
                total = paths.size,
                currentFileName = File(paths.first()).name,
                cancellable = true,
                id = taskId,
            ),
        ) { isCancelled, onProgress ->
            val outcome = withContext(Dispatchers.IO) {
                val persistedPerms = runCatching { appContext.contentResolver.persistedUriPermissions }
                    .getOrDefault(emptyList())
                val parsedTrees = parsePersistedSafTrees(persistedPerms)
                val hasRoot = privilegedBackend.capabilities.value.hasRoot

                val directPaths = ArrayList<String>()
                val safTargets = ArrayList<Pair<String, Uri>>()
                val rootTargets = ArrayList<String>()

                for (path in paths) {
                    val f = File(path)
                    val parentWritable = f.parentFile?.canWrite() == true
                    val tree = if (SafAccessHelper.isRestrictedAndroidDataPath(path) && !f.canWrite()) {
                        findPersistedTreeInParsed(parsedTrees, path)
                    } else {
                        null
                    }
                    when {
                        tree != null -> safTargets.add(path to tree)
                        (!f.exists() && !FileRepository.isSymlink(f) || !parentWritable) && hasRoot ->
                            rootTargets.add(path)
                        else -> directPaths.add(path)
                    }
                }

                var deletedCount = 0
                var failedCount = 0
                val deletedPathSet = HashSet<String>()

                if (directPaths.isNotEmpty() && !isCancelled()) {
                    val directRes = fileRepo.deleteAllDetailed(
                        paths = directPaths,
                        onProgress = { p ->
                            onProgress(p.copy(label = deleteLabel, total = paths.size, id = taskId))
                        },
                        isCancelled = isCancelled,
                        label = deleteLabel,
                    )
                    directRes.onSuccess { (del, fail) ->
                        deletedCount += del
                        if (fail == 0) {
                            deletedPathSet.addAll(directPaths)
                        } else {
                            // Check which actually survived; retry with root if available
                            for (p in directPaths) {
                                val f = File(p)
                                if (!f.exists() && !FileRepository.isSymlink(f)) {
                                    deletedPathSet.add(p)
                                } else if (hasRoot && !isCancelled()) {
                                    val rootRes = privilegedBackend.deleteRootPath(toEffectiveRootPath(p))
                                    if (rootRes.isSuccess) {
                                        deletedCount++
                                        deletedPathSet.add(p)
                                    } else {
                                        failedCount++
                                    }
                                } else {
                                    failedCount++
                                }
                            }
                        }
                    }.onFailure { err ->
                        if (err is CancellationException) throw err
                        failedCount += directPaths.size
                    }
                }

                val baseAfterDirect = directPaths.size
                if (safTargets.isNotEmpty() && !isCancelled()) {
                    for ((idx, target) in safTargets.withIndex()) {
                        if (isCancelled()) break
                        val (path, tree) = target
                        onProgress(
                            OperationProgress(
                                label = deleteLabel,
                                current = baseAfterDirect + idx,
                                total = paths.size,
                                currentFileName = File(path).name,
                                cancellable = true,
                                id = taskId,
                            ),
                        )
                        if (SafAccessHelper.deleteSafItem(appContext, tree, path)) {
                            deletedCount++
                            deletedPathSet.add(path)
                        } else if (hasRoot) {
                            val rootRes = privilegedBackend.deleteRootPath(toEffectiveRootPath(path))
                            if (rootRes.isSuccess) {
                                deletedCount++
                                deletedPathSet.add(path)
                            } else {
                                failedCount++
                            }
                        } else {
                            failedCount++
                        }
                    }
                }

                val baseAfterSaf = baseAfterDirect + safTargets.size
                if (rootTargets.isNotEmpty() && !isCancelled()) {
                    for ((idx, path) in rootTargets.withIndex()) {
                        if (isCancelled()) break
                        onProgress(
                            OperationProgress(
                                label = deleteLabel,
                                current = baseAfterSaf + idx,
                                total = paths.size,
                                currentFileName = File(path).name,
                                cancellable = true,
                                id = taskId,
                            ),
                        )
                        val rootRes = privilegedBackend.deleteRootPath(toEffectiveRootPath(path))
                        if (rootRes.isSuccess) {
                            deletedCount++
                            deletedPathSet.add(path)
                        } else {
                            failedCount++
                        }
                    }
                }

                Triple(deletedCount, failedCount, deletedPathSet)
            }

            val (deletedCount, failedCount, deletedPathSet) = outcome

            if (deletedPathSet.isNotEmpty()) {
                val updatedBookmarks = withContext(Dispatchers.IO) {
                    val currentBms = bookmarkStore.getBookmarks()
                    var latest = currentBms
                    var changed = false
                    for (bm in currentBms) {
                        val bmNorm = bm.path.trimEnd('/')
                        val removed = deletedPathSet.any { dp ->
                            val dNorm = dp.trimEnd('/')
                            bmNorm == dNorm || bmNorm.startsWith("$dNorm/")
                        }
                        if (removed) {
                            latest = bookmarkStore.removeBookmark(bm.path)
                            changed = true
                        }
                    }
                    if (changed) latest else null
                }
                fun isNotDeleted(item: FileItem): Boolean {
                    val norm = item.path.trimEnd('/')
                    return deletedPathSet.none { dp ->
                        val dNorm = dp.trimEnd('/')
                        norm == dNorm || norm.startsWith("$dNorm/")
                    }
                }
                _uiState.update { cur ->
                    cur.copy(
                        entries = cur.entries.filter(::isNotDeleted),
                        searchResults = cur.searchResults.filter(::isNotDeleted),
                        categoryEntries = cur.categoryEntries.filter(::isNotDeleted),
                        recentFiles = cur.recentFiles.filter(::isNotDeleted),
                        bookmarks = updatedBookmarks ?: cur.bookmarks,
                    )
                }
            }

            if (isCancelled()) {
                finishTaskNotification(taskId, deleteLabel, null, isCancelled)
                if (deletedCount > 0) refreshAfterMutation()
                return@enqueueTask
            }

            when {
                deletedCount > 0 && failedCount > 0 -> {
                    val msg = appContext.getString(R.string.msg_deleted_partial, deletedCount, failedCount)
                    finishTaskNotification(taskId, deleteLabel, msg, isCancelled, isError = true)
                    emitMessage(msg)
                    refreshAfterMutation()
                }
                deletedCount > 0 -> {
                    val msg = appContext.getString(R.string.msg_deleted)
                    finishTaskNotification(taskId, deleteLabel, msg, isCancelled, isError = false)
                    emitMessage(msg)
                    refreshAfterMutation()
                }
                else -> {
                    val err = IllegalStateException("Failed to delete selected item(s)")
                    finishTaskNotification(taskId, deleteLabel, err.message, isCancelled, isError = true)
                    emitError(err)
                }
            }
        }
    }

    private fun resolveCompressDestDir(paths: List<String>, fromNonBrowserTab: Boolean): String {
        val cur = _uiState.value.currentPath.trimEnd('/')
        val firstParent = paths.firstOrNull()?.let { File(it).parent?.trimEnd('/') }.orEmpty()
        val preferred = when {
            fromNonBrowserTab && firstParent.isNotBlank() -> firstParent
            cur.isBlank() -> firstParent.ifBlank { "/storage/emulated/0" }
            firstParent.isNotBlank() && firstParent != cur -> firstParent
            else -> cur
        }
        return if (File(preferred).canWrite()) {
            preferred
        } else {
            File(
                PrivilegedBackend.defaultDumpDirectory().parentFile
                    ?: Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "AviumExtracted",
            ).apply { mkdirs() }.absolutePath
        }
    }

    fun compressItemsWithOptions(
        paths: List<String>,
        archiveName: String,
        options: CompressOptions,
        fromNonBrowserTab: Boolean = false,
    ) {
        if (paths.isEmpty()) return
        val trimmed = archiveName.trim()
        if (trimmed.isEmpty()) return
        val expectedSuffix = ".${options.format.extension}"
        val finalName = if (trimmed.lowercase(Locale.ROOT).endsWith(expectedSuffix.lowercase(Locale.ROOT))) {
            trimmed
        } else {
            "$trimmed$expectedSuffix"
        }
        val destDir = resolveCompressDestDir(paths, fromNonBrowserTab)
        val destArchiveFile = File(destDir, finalName)
        val taskId = "compress_${options.format.name.lowercase(Locale.ROOT)}_${SystemClock.elapsedRealtime()}"
        val label = appContext.getString(R.string.action_compress)
        _uiState.update { it.copy(selectedPaths = emptySet()) }
        enqueueTask(
            id = taskId,
            label = label,
            initialProgress = OperationProgress(
                label = label,
                current = 0,
                total = paths.size,
                currentFileName = finalName,
                cancellable = true,
                id = taskId,
            ),
        ) { isCancelled, onProgress ->
            val result = withContext(Dispatchers.IO) {
                ArchiveEngine.compressWithOptions(
                    sources = paths.map { File(it) },
                    destFile = destArchiveFile,
                    options = options,
                    isCancelled = isCancelled,
                    onProgress = { progress ->
                        onProgress(progress.copy(label = label, id = taskId))
                    },
                )
            }
            if (isCancelled()) {
                finishTaskNotification(taskId, label, null, isCancelled)
                return@enqueueTask
            }
            result.onSuccess {
                val msg = appContext.getString(R.string.task_completed_compress, finalName)
                finishTaskNotification(taskId, label, msg, isCancelled, isError = false)
                emitMessage(msg)
                refreshAfterMutation()
            }.onFailure { err ->
                if (err is CancellationException) {
                    finishTaskNotification(taskId, label, null, isCancelled)
                } else {
                    val detail = err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName
                    finishTaskNotification(taskId, label, detail, isCancelled, isError = true)
                    emitError(err)
                }
            }
        }
    }

    fun compressItems(paths: List<String>, zipName: String) {
        val trimmed = zipName.trim()
        if (paths.isEmpty() || trimmed.isEmpty()) return
        val lower = trimmed.lowercase(Locale.ROOT)
        if (lower.endsWith(".tar.gz") || lower.endsWith(".tgz")) {
            compressItemsAsTarGz(paths, trimmed)
            return
        }
        compressItemsWithOptions(
            paths = paths,
            archiveName = trimmed,
            options = CompressOptions(format = CompressFormat.ZIP),
        )
    }

    fun compressItemsAsTarGz(paths: List<String>, archiveName: String) {
        val trimmed = archiveName.trim()
        if (paths.isEmpty() || trimmed.isEmpty()) return
        val lower = trimmed.lowercase(Locale.ROOT)
        val normalized = when {
            lower.endsWith(".tar.gz") -> trimmed
            lower.endsWith(".tgz") -> trimmed.dropLast(4) + ".tar.gz"
            lower.endsWith(".tar") -> "$trimmed.gz"
            else -> "$trimmed.tar.gz"
        }
        compressItemsWithOptions(
            paths = paths,
            archiveName = normalized,
            options = CompressOptions(format = CompressFormat.TAR_GZ),
        )
    }

    fun executeCompressRequest(
        paths: List<String>,
        request: CompressRequest,
        fromNonBrowserTab: Boolean = false,
    ) {
        if (paths.isEmpty()) return
        when (request) {
            is CompressRequest.Archive -> {
                compressItemsWithOptions(paths, request.archiveName, request.options, fromNonBrowserTab)
            }

            is CompressRequest.Brotli -> {
                val srcPath = paths.firstOrNull() ?: return
                val trimmed = request.fileName.trim()
                if (trimmed.isEmpty()) return
                val finalName = if (trimmed.lowercase(Locale.ROOT).endsWith(".br")) trimmed else "$trimmed.br"
                val destDir = resolveCompressDestDir(paths, fromNonBrowserTab)
                val destFile = File(destDir, finalName)
                val taskId = "compress_br_${SystemClock.elapsedRealtime()}"
                val label = appContext.getString(R.string.action_compress)
                _uiState.update { it.copy(selectedPaths = emptySet()) }
                enqueueTask(
                    id = taskId,
                    label = label,
                    initialProgress = OperationProgress(
                        label = label,
                        current = 0,
                        total = 1,
                        currentFileName = finalName,
                        cancellable = true,
                        id = taskId,
                    ),
                ) { isCancelled, onProgress ->
                    val result = withContext(Dispatchers.IO) {
                        val readable = resolveReadablePath(srcPath)
                        OtaBlockImageEngine.compressBrotli(
                            srcFile = File(readable),
                            destFile = destFile,
                            quality = request.quality,
                            isCancelled = isCancelled,
                            onProgress = { progress ->
                                onProgress(progress.copy(label = label, id = taskId))
                            },
                        )
                    }
                    if (isCancelled()) {
                        finishTaskNotification(taskId, label, null, isCancelled)
                        return@enqueueTask
                    }
                    result.onSuccess { out ->
                        val msg = appContext.getString(R.string.task_completed_compress, out.name)
                        finishTaskNotification(taskId, label, msg, isCancelled, isError = false)
                        emitMessage(msg)
                        refreshAfterMutation()
                    }.onFailure { err ->
                        if (err is CancellationException) {
                            finishTaskNotification(taskId, label, null, isCancelled)
                        } else {
                            val detail = err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName
                            finishTaskNotification(taskId, label, detail, isCancelled, isError = true)
                            emitError(err)
                        }
                    }
                }
            }

            is CompressRequest.NewDat -> {
                val srcPath = paths.firstOrNull() ?: return
                val baseName = request.baseName.trim()
                if (baseName.isEmpty()) return
                val destDir = File(resolveCompressDestDir(paths, fromNonBrowserTab))
                val primaryOut = if (request.brotli) "$baseName.new.dat.br" else "$baseName.new.dat"
                val taskId = "compress_newdat_${SystemClock.elapsedRealtime()}"
                val label = appContext.getString(R.string.task_pack_new_dat)
                _uiState.update { it.copy(selectedPaths = emptySet()) }
                enqueueTask(
                    id = taskId,
                    label = label,
                    initialProgress = OperationProgress(
                        label = label,
                        current = 0,
                        total = if (request.brotli) 2 else 1,
                        currentFileName = primaryOut,
                        cancellable = true,
                        id = taskId,
                    ),
                ) { isCancelled, onProgress ->
                    val result = withContext(Dispatchers.IO) {
                        val readable = resolveReadablePath(srcPath)
                        OtaBlockImageEngine.compressImgToNewDat(
                            srcImgFile = File(readable),
                            destDir = destDir,
                            outputBaseName = baseName,
                            brotliCompress = request.brotli,
                            brotliQuality = request.brotliQuality,
                            isCancelled = isCancelled,
                            onProgress = { progress ->
                                onProgress(progress.copy(label = label, id = taskId))
                            },
                        )
                    }
                    if (isCancelled()) {
                        finishTaskNotification(taskId, label, null, isCancelled)
                        return@enqueueTask
                    }
                    result.onSuccess {
                        val msg = appContext.getString(R.string.task_completed_compress, primaryOut)
                        finishTaskNotification(taskId, label, msg, isCancelled, isError = false)
                        emitMessage(msg)
                        refreshAfterMutation()
                    }.onFailure { err ->
                        if (err is CancellationException) {
                            finishTaskNotification(taskId, label, null, isCancelled)
                        } else {
                            val detail = err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName
                            finishTaskNotification(taskId, label, detail, isCancelled, isError = true)
                            emitError(err)
                        }
                    }
                }
            }

            is CompressRequest.Erofs -> {
                val srcPath = paths.firstOrNull() ?: return
                val trimmed = request.fileName.trim()
                if (trimmed.isEmpty()) return
                val finalName = if (trimmed.lowercase(Locale.ROOT).endsWith(".img")) trimmed else "$trimmed.img"
                val destDir = resolveCompressDestDir(paths, fromNonBrowserTab)
                val destFile = File(destDir, finalName)
                val taskId = "pack_erofs_${SystemClock.elapsedRealtime()}"
                val label = appContext.getString(R.string.task_pack_erofs)
                _uiState.update { it.copy(selectedPaths = emptySet()) }
                enqueueTask(
                    id = taskId,
                    label = label,
                    initialProgress = OperationProgress(
                        label = label,
                        current = 0,
                        total = 1,
                        currentFileName = finalName,
                        cancellable = true,
                        id = taskId,
                    ),
                ) { isCancelled, onProgress ->
                    val result = withContext(Dispatchers.IO) {
                        FsImagePacker.packDirectoryToErofs(
                            sourceDir = File(srcPath),
                            destImg = destFile,
                            options = request.options,
                            backend = privilegedBackend,
                            isCancelled = isCancelled,
                            onProgress = { progress ->
                                onProgress(progress.copy(label = label, id = taskId))
                            },
                        )
                    }
                    if (isCancelled()) {
                        finishTaskNotification(taskId, label, null, isCancelled)
                        return@enqueueTask
                    }
                    result.onSuccess { out ->
                        val msg = appContext.getString(R.string.task_completed_pack_image, out.name)
                        finishTaskNotification(taskId, label, msg, isCancelled, isError = false)
                        emitMessage(msg)
                        refreshAfterMutation()
                    }.onFailure { err ->
                        if (err is CancellationException) {
                            finishTaskNotification(taskId, label, null, isCancelled)
                        } else {
                            val detail = err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName
                            finishTaskNotification(taskId, label, detail, isCancelled, isError = true)
                            emitError(err)
                        }
                    }
                }
            }

            is CompressRequest.Ext4 -> {
                val srcPath = paths.firstOrNull() ?: return
                val trimmed = request.fileName.trim()
                if (trimmed.isEmpty()) return
                val expectedExt = if (request.options.convertToSparse) ".simg" else ".img"
                val finalName = if (trimmed.lowercase(Locale.ROOT).endsWith(expectedExt)) {
                    trimmed
                } else {
                    "$trimmed$expectedExt"
                }
                val destDir = resolveCompressDestDir(paths, fromNonBrowserTab)
                val destFile = File(destDir, finalName)
                val taskId = "pack_ext4_${SystemClock.elapsedRealtime()}"
                val label = appContext.getString(R.string.task_pack_ext4)
                _uiState.update { it.copy(selectedPaths = emptySet()) }
                enqueueTask(
                    id = taskId,
                    label = label,
                    initialProgress = OperationProgress(
                        label = label,
                        current = 0,
                        total = if (request.options.convertToSparse) 2 else 1,
                        currentFileName = finalName,
                        cancellable = true,
                        id = taskId,
                    ),
                ) { isCancelled, onProgress ->
                    val result = withContext(Dispatchers.IO) {
                        FsImagePacker.packDirectoryToExt4(
                            sourceDir = File(srcPath),
                            destImg = destFile,
                            options = request.options,
                            backend = privilegedBackend,
                            isCancelled = isCancelled,
                            onProgress = { progress ->
                                onProgress(progress.copy(label = label, id = taskId))
                            },
                        )
                    }
                    if (isCancelled()) {
                        finishTaskNotification(taskId, label, null, isCancelled)
                        return@enqueueTask
                    }
                    result.onSuccess { out ->
                        val msg = appContext.getString(R.string.task_completed_pack_image, out.name)
                        finishTaskNotification(taskId, label, msg, isCancelled, isError = false)
                        emitMessage(msg)
                        refreshAfterMutation()
                    }.onFailure { err ->
                        if (err is CancellationException) {
                            finishTaskNotification(taskId, label, null, isCancelled)
                        } else {
                            val detail = err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName
                            finishTaskNotification(taskId, label, detail, isCancelled, isError = true)
                            emitError(err)
                        }
                    }
                }
            }
        }
    }

    fun decompressOtaOrBrotli(item: FileItem) {
        val parentDirPath = File(item.path).parent ?: _uiState.value.currentPath
        if (parentDirPath.isBlank()) return
        val taskId = "decompress_ota_${SystemClock.elapsedRealtime()}"
        val label = appContext.getString(R.string.action_extract)
        _uiState.update { it.copy(selectedPaths = emptySet()) }
        enqueueTask(
            id = taskId,
            label = label,
            initialProgress = OperationProgress(
                label = label,
                current = 0,
                total = if (OtaBlockImageEngine.isNewDatBrFile(item.name)) 2 else 1,
                currentFileName = item.name,
                cancellable = true,
                id = taskId,
            ),
        ) { isCancelled, onProgress ->
            val result: Result<File> = withContext(Dispatchers.IO) {
                val readablePath = resolveReadablePath(item.path)
                val srcFile = File(readablePath)
                val destDir = if (!File(parentDirPath).canWrite()) {
                    File(
                        PrivilegedBackend.defaultDumpDirectory().parentFile
                            ?: Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                        "AviumExtracted",
                    ).apply { mkdirs() }
                } else {
                    File(parentDirPath).apply { mkdirs() }
                }
                val originalFile = File(item.path)
                val siblingRaw = OtaBlockImageEngine.findSiblingTransferList(originalFile)
                    ?: OtaBlockImageEngine.findSiblingTransferList(srcFile)
                val siblingTransferList = siblingRaw?.let { File(resolveReadablePath(it.absolutePath)) }

                when {
                    OtaBlockImageEngine.isNewDatBrFile(item.name) -> {
                        OtaBlockImageEngine.decompressNewDatBr(
                            brFile = srcFile,
                            destDir = destDir,
                            transferListOverride = siblingTransferList,
                            isCancelled = isCancelled,
                            onProgress = { progress ->
                                onProgress(progress.copy(label = label, id = taskId))
                            },
                        )
                    }

                    OtaBlockImageEngine.isNewDatFile(item.name) -> {
                        val prefix = if (item.name.length > ".new.dat".length) {
                            item.name.dropLast(".new.dat".length)
                        } else {
                            item.name
                        }.ifBlank { "output" }
                        if (siblingTransferList == null) {
                            Result.failure(
                                IllegalStateException(
                                    appContext.getString(
                                        R.string.msg_missing_transfer_list,
                                        "$prefix.transfer.list",
                                    ),
                                ),
                            )
                        } else {
                            val destImg = File(destDir, "$prefix.img")
                            OtaBlockImageEngine.decompressNewDat(
                                datFile = srcFile,
                                transferListFile = siblingTransferList,
                                destImgFile = destImg,
                                isCancelled = isCancelled,
                                onProgress = { progress ->
                                    onProgress(progress.copy(label = label, id = taskId))
                                },
                            )
                        }
                    }

                    else -> {
                        val strippedName = if (item.name.lowercase(Locale.ROOT).endsWith(".br") && item.name.length > 3) {
                            item.name.dropLast(3)
                        } else {
                            "${item.name}.out"
                        }
                        val destFile = File(destDir, strippedName)
                        OtaBlockImageEngine.decompressBrotli(
                            srcFile = srcFile,
                            destFile = destFile,
                            isCancelled = isCancelled,
                            onProgress = { progress ->
                                onProgress(progress.copy(label = label, id = taskId))
                            },
                        )
                    }
                }
            }
            if (isCancelled()) {
                finishTaskNotification(taskId, label, null, isCancelled)
                return@enqueueTask
            }
            result.onSuccess { outFile ->
                val msg = appContext.getString(R.string.task_completed_decompress_file, outFile.name)
                finishTaskNotification(taskId, label, msg, isCancelled, isError = false)
                emitMessage(msg)
                refreshAfterMutation()
            }.onFailure { err ->
                if (err is CancellationException) {
                    finishTaskNotification(taskId, label, null, isCancelled)
                } else {
                    val detail = err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName
                    finishTaskNotification(taskId, label, detail, isCancelled, isError = true)
                    emitError(err)
                }
            }
        }
    }

    fun extractZip(item: FileItem) {
        extractArchive(item, singleEntryName = null, intoSubfolder = true)
    }

    fun suggestedExtractSubfolderName(fileName: String): String =
        stripArchiveSuffix(fileName).ifBlank { "extracted" }

    fun extractArchive(
        item: FileItem,
        singleEntryName: String? = null,
        intoSubfolder: Boolean = true,
        customDestDir: String? = null,
        password: String? = null,
    ) {
        val parentDir = File(item.path).parent ?: _uiState.value.currentPath
        if (parentDir.isBlank() && customDestDir.isNullOrBlank()) return
        val baseName = suggestedExtractSubfolderName(item.name)
        val taskId = "extract_${SystemClock.elapsedRealtime()}"
        val label = appContext.getString(R.string.action_extract)
        val activeCharset = _uiState.value.zipCharset
        _uiState.update { it.copy(selectedPaths = emptySet()) }
        enqueueTask(
            id = taskId,
            label = label,
            initialProgress = OperationProgress(
                label = label,
                current = 0,
                total = 0,
                currentFileName = singleEntryName ?: item.name,
                cancellable = true,
                id = taskId,
            ),
        ) { isCancelled, onProgress ->
            val result = withContext(Dispatchers.IO) {
                val readableArchivePath = resolveReadablePath(item.path)
                val targetDestDir = resolveExtractDestDir(
                    parentDir = parentDir,
                    baseName = baseName,
                    intoSubfolder = intoSubfolder,
                    singleEntryName = singleEntryName,
                    customDestDir = customDestDir,
                )
                val targetFile = File(targetDestDir).apply { mkdirs() }
                ArchiveEngine.extractArchive(
                    archiveFile = File(readableArchivePath),
                    destDir = targetFile,
                    singleEntryName = singleEntryName,
                    selectedEntries = null,
                    isCancelled = isCancelled,
                    onProgress = { progress ->
                        onProgress(progress.copy(label = label, id = taskId))
                    },
                    password = password,
                    charsetName = activeCharset,
                )
            }
            if (isCancelled()) {
                finishTaskNotification(taskId, label, null, isCancelled)
                return@enqueueTask
            }
            result.onSuccess { count ->
                val msg = appContext.getString(R.string.task_completed_extract, count)
                finishTaskNotification(taskId, label, msg, isCancelled, isError = false)
                emitMessage(msg)
                refreshAfterMutation()
            }.onFailure { err ->
                if (err is ArchivePasswordRequiredException) {
                    finishTaskNotification(taskId, label, null, isCancelled)
                    pendingArchiveItem = item
                    _uiState.update {
                        it.copy(
                            archivePasswordPrompt = ArchivePasswordPromptState(
                                archivePath = item.path,
                                archiveName = item.name,
                                wrongPassword = err.wrongPassword,
                                mode = "extract_all",
                                singleEntry = singleEntryName,
                                intoSubfolder = intoSubfolder,
                                customDestDir = customDestDir,
                            ),
                        )
                    }
                } else if (err is CancellationException) {
                    finishTaskNotification(taskId, label, null, isCancelled)
                } else {
                    val detail = err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName
                    finishTaskNotification(taskId, label, detail, isCancelled, isError = true)
                    emitError(err)
                }
            }
        }
    }

    fun toggleBookmark(path: String, label: String) {
        viewModelScope.launch {
            val alreadyBookmarked = _uiState.value.bookmarks.any { it.path == path }
            if (!alreadyBookmarked) {
                val isDir = withContext(Dispatchers.IO) {
                    val f = File(path)
                    when {
                        f.exists() -> f.isDirectory
                        _uiState.value.entries.firstOrNull { it.path == path }?.isDirectory == true -> true
                        privilegedBackend.capabilities.value.hasRoot && privilegedBackend.ensureRootDaemon() ->
                            privilegedBackend.rootDaemonClient.stat(toEffectiveRootPath(path)).getOrNull()?.isDir == true
                        else -> false
                    }
                }
                if (!isDir) return@launch
            }
            val (nowBookmarked, updated) = withContext(Dispatchers.IO) {
                bookmarkStore.toggleBookmark(path, label)
            }
            _uiState.update { it.copy(bookmarks = updated) }
            emitMessage(
                appContext.getString(
                    if (nowBookmarked) R.string.msg_bookmarked else R.string.msg_unbookmarked,
                ),
            )
        }
    }

    fun removeBookmark(path: String) {
        viewModelScope.launch {
            val updated = withContext(Dispatchers.IO) {
                bookmarkStore.removeBookmark(path)
            }
            _uiState.update { it.copy(bookmarks = updated) }
            emitMessage(appContext.getString(R.string.msg_unbookmarked))
        }
    }

    fun isBookmarked(path: String): Boolean = _uiState.value.bookmarks.any { it.path == path }

    fun openExternally(item: FileItem, chooser: Boolean = false) {
        viewModelScope.launch {
            val readablePath = resolveReadablePath(item.path)
            val result = fileRepo.openFileExternally(readablePath, chooser = chooser)
            if (result.isFailure) {
                emitMessage(appContext.getString(R.string.msg_no_app))
            }
        }
    }

    fun openWithSpecificApp(item: FileItem, packageName: String, activityName: String) {
        viewModelScope.launch {
            val readablePath = resolveReadablePath(item.path)
            val launched = withContext(Dispatchers.IO) {
                runCatching {
                    val file = File(readablePath)
                    if (!file.exists()) throw IllegalStateException("File not found")
                    val uri = FileProvider.getUriForFile(
                        appContext,
                        FileRepository.FILE_PROVIDER_AUTHORITY,
                        file,
                    )
                    val mime = FileRepository.resolveMimeType(item.name, false)
                        .ifBlank { "application/octet-stream" }
                    val intent = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(uri, mime)
                        component = ComponentName(packageName, activityName)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    appContext.startActivity(intent)
                }
            }
            if (launched.isFailure) {
                val fallback = fileRepo.openFileExternally(readablePath, chooser = true)
                if (fallback.isFailure) {
                    emitMessage(appContext.getString(R.string.msg_no_app))
                }
            }
        }
    }

    fun shareItems(items: List<FileItem>) {
        if (items.isEmpty()) return
        viewModelScope.launch {
            val resolvedPaths = items.map { resolveReadablePath(it.path) }
            val result = fileRepo.shareFiles(resolvedPaths)
            result.onFailure { err -> emitError(err) }
        }
    }

    fun isImageFile(item: FileItem): Boolean = FileRepository.isImageFile(item)
    fun isVideoFile(item: FileItem): Boolean = FileRepository.isVideoFile(item)
    fun isAudioFile(item: FileItem): Boolean = FileRepository.isAudioFile(item)
    fun isTextEditable(item: FileItem): Boolean = FileRepository.isTextEditable(item)
    fun isZipArchive(item: FileItem): Boolean = FileRepository.isZipArchive(item)
    fun isSupportedArchive(item: FileItem): Boolean = FileRepository.isSupportedArchive(item)
    fun isOtaOrBrotliFile(item: FileItem): Boolean = FileRepository.isOtaBlockOrBrFile(item)
    fun isApkFile(item: FileItem): Boolean = FileRepository.isApkFile(item)

    fun isMountableDiskImage(item: FileItem): Boolean =
        !item.isDirectory && (
            FileRepository.isMountableImage(item) ||
                item.extension.lowercase(Locale.ROOT) in setOf("img", "simg", "iso", "raw")
            )

    fun isImgFile(item: FileItem): Boolean =
        !item.isDirectory && item.extension.lowercase(Locale.ROOT) in setOf("img", "simg")

    fun isUnknownOrExtensionless(item: FileItem): Boolean {
        if (item.isDirectory) return false
        if (isImageFile(item) || isVideoFile(item) || isAudioFile(item) ||
            isTextEditable(item) || isSupportedArchive(item) || isApkFile(item) ||
            isImgFile(item) || isMountableDiskImage(item) || isOtaOrBrotliFile(item)
        ) {
            return false
        }
        val ext = item.extension.trim()
        if (ext.isEmpty()) return true
        val mime = item.mimeType.ifBlank { FileRepository.resolveMimeType(item.name, false) }
        return mime.isBlank() || mime == "application/octet-stream"
    }

    suspend fun computeDirectorySize(path: String): Pair<Long, Int> = withContext(Dispatchers.IO) {
        if (isArchiveVirtualPath(path)) return@withContext 0L to 0
        val f = File(path)
        if (f.exists() && f.isDirectory && f.canRead()) {
            return@withContext fileRepo.computeDirectorySize(path)
        }
        if (SafAccessHelper.isRestrictedAndroidDataPath(path)) {
            val tree = SafAccessHelper.findPersistedTreeForPath(appContext, path)
            if (tree != null) {
                var totalBytes = 0L
                var count = 0
                val queue = ArrayDeque<String>()
                queue.add(path)
                var visited = 0
                while (queue.isNotEmpty() && visited < 512) {
                    val cur = queue.removeFirst()
                    visited++
                    val children = SafAccessHelper.listSafDirectory(
                        context = appContext,
                        treeUri = tree,
                        targetPath = cur,
                        showHidden = true,
                    ).getOrNull() ?: continue
                    for (child in children) {
                        count++
                        if (child.isDirectory) {
                            queue.addLast(child.path)
                        } else {
                            totalBytes += child.sizeBytes.coerceAtLeast(0L)
                        }
                    }
                }
                if (count > 0 || !privilegedBackend.capabilities.value.hasRoot) {
                    return@withContext totalBytes to count
                }
            }
        }
        if (privilegedBackend.capabilities.value.hasRoot) {
            return@withContext privilegedBackend.computeRootDirectorySize(toEffectiveRootPath(path))
        }
        fileRepo.computeDirectorySize(path)
    }

    suspend fun computeDirectorySize(item: FileItem): Pair<Long, Int> {
        if (isArchiveVirtualPath(item.path)) return 0L to 0
        return computeDirectorySize(item.path)
    }

    suspend fun computeHashes(path: String): Pair<String, String> =
        withContext(Dispatchers.IO) {
            if (isArchiveVirtualPath(path)) return@withContext "" to ""
            val readable = resolveReadablePath(path)
            fileRepo.computeHashes(readable).getOrThrow()
        }

    suspend fun computeChecksumsMap(item: FileItem): Map<String, String> = withContext(Dispatchers.IO) {
        if (item.isDirectory || isArchiveVirtualPath(item.path)) return@withContext emptyMap()
        val readable = resolveReadablePath(item.path)
        fileRepo.computeChecksums(File(readable))
    }

    // =========================================================================
    // Power-User Tools: Permissions, Symlinks, Batch Rename, Apps, Mounts
    // =========================================================================

    fun chmodItem(item: FileItem, modeInt: Int, recursive: Boolean) {
        viewModelScope.launch {
            val res = withContext(Dispatchers.IO) {
                if (privilegedBackend.capabilities.value.hasRoot) {
                    privilegedBackend.chmodRootPath(toEffectiveRootPath(item.path), modeInt, recursive)
                } else {
                    runCatching {
                        Os.chmod(item.path, modeInt)
                        if (recursive && item.isDirectory) {
                            File(item.path).walkTopDown().forEach { f ->
                                runCatching { Os.chmod(f.absolutePath, modeInt) }
                            }
                        }
                    }
                }
            }
            res.onSuccess {
                emitMessage(appContext.getString(R.string.msg_operation_done))
                refreshAfterMutation()
            }.onFailure { emitError(it) }
        }
    }

    fun chownItem(item: FileItem, uid: Int, gid: Int, recursive: Boolean) {
        viewModelScope.launch {
            val res = privilegedBackend.chownRootPath(toEffectiveRootPath(item.path), uid, gid, recursive)
            res.onSuccess {
                emitMessage(appContext.getString(R.string.msg_operation_done))
                refreshAfterMutation()
            }.onFailure { emitError(it) }
        }
    }

    fun setSelinuxContext(item: FileItem, ctx: String) {
        val trimmed = ctx.trim()
        if (trimmed.isEmpty()) return
        viewModelScope.launch {
            val res = privilegedBackend.setRootSelinuxContext(toEffectiveRootPath(item.path), trimmed)
            res.onSuccess {
                emitMessage(appContext.getString(R.string.msg_operation_done))
                refreshAfterMutation()
            }.onFailure { emitError(it) }
        }
    }

    suspend fun getSelinuxContext(path: String): String = withContext(Dispatchers.IO) {
        if (isArchiveVirtualPath(path) || !privilegedBackend.capabilities.value.hasRoot) {
            return@withContext ""
        }
        privilegedBackend.getRootSelinuxContext(toEffectiveRootPath(path))
    }

    fun createSymlink(target: String, linkName: String) {
        val cleanTarget = target.trim()
        val cleanName = linkName.trim()
        val parent = _uiState.value.currentPath
        if (cleanTarget.isEmpty() || cleanName.isEmpty() || parent.isBlank()) return
        if (cleanName.contains('/') || cleanName == "." || cleanName == "..") {
            emitError(IllegalArgumentException("Invalid symlink name: $cleanName"))
            return
        }
        viewModelScope.launch {
            val res = withContext(Dispatchers.IO) {
                val linkPath = if (parent == "/") "/$cleanName" else "${parent.trimEnd('/')}/$cleanName"
                val directRes = runCatching { Os.symlink(cleanTarget, linkPath) }
                if (directRes.isSuccess) {
                    directRes
                } else if (privilegedBackend.capabilities.value.hasRoot) {
                    privilegedBackend.createRootSymlink(cleanTarget, toEffectiveRootPath(linkPath))
                } else {
                    directRes
                }
            }
            res.onSuccess {
                emitMessage(appContext.getString(R.string.msg_created))
                refreshAfterMutation()
            }.onFailure { emitError(it) }
        }
    }

    fun batchRenameItems(
        items: List<FileItem>,
        prefix: String,
        suffix: String,
        findText: String,
        replaceText: String,
        startNum: Int?,
    ) {
        if (items.isEmpty()) return
        viewModelScope.launch {
            _uiState.update { it.copy(selectedPaths = emptySet()) }
            val res = withContext(Dispatchers.IO) {
                val direct = fileRepo.batchRename(
                    items = items,
                    prefix = prefix,
                    suffix = suffix,
                    findText = findText,
                    replaceText = replaceText,
                    startNumber = startNum,
                )
                if (direct.isSuccess) {
                    direct
                } else if (privilegedBackend.capabilities.value.hasRoot) {
                    runCatching {
                        var renamedCount = 0
                        var counter = startNum ?: 1
                        for (item in items) {
                            val (stem, ext) = FileRepository.splitNameAndExtension(item.name, item.isDirectory)
                            var newStem = if (findText.isNotEmpty()) stem.replace(findText, replaceText) else stem
                            newStem = "$prefix$newStem$suffix"
                            if (startNum != null) {
                                newStem = "${newStem}_$counter"
                                counter++
                            }
                            val newName = "$newStem$ext".trim()
                            if (newName.isEmpty() || newName == item.name || newName.contains('/')) continue
                            val rootSrc = toEffectiveRootPath(item.path)
                            val rootParent = File(rootSrc).parent.orEmpty().trimEnd('/')
                            val rootDst = if (rootParent.isEmpty()) "/$newName" else "$rootParent/$newName"
                            if (privilegedBackend.renameRootPath(rootSrc, rootDst).isSuccess) {
                                renamedCount++
                            }
                        }
                        if (renamedCount == 0) {
                            throw direct.exceptionOrNull() ?: IllegalStateException("Batch rename failed")
                        }
                        renamedCount
                    }
                } else {
                    direct
                }
            }
            res.onSuccess {
                emitMessage(appContext.getString(R.string.msg_renamed))
                refreshAfterMutation()
            }.onFailure { emitError(it) }
        }
    }

    fun loadInstalledApps(includeSystem: Boolean = _uiState.value.includeSystemApps) {
        installedAppsJob?.cancel()
        _uiState.update {
            it.copy(
                includeSystemApps = includeSystem,
                isLoadingInstalledApps = true,
            )
        }
        installedAppsJob = viewModelScope.launch {
            val apps = ApkInspector.listInstalledApps(appContext, includeSystem = includeSystem)
            _uiState.update {
                it.copy(
                    installedApps = apps,
                    isLoadingInstalledApps = false,
                )
            }
        }
    }

    fun backupInstalledApp(app: InstalledAppItem) {
        val taskId = "backup_app_${app.packageName}_${SystemClock.elapsedRealtime()}"
        val label = appContext.getString(R.string.apps_backup_title)
        enqueueTask(
            id = taskId,
            label = label,
            initialProgress = OperationProgress(
                label = label,
                current = 0,
                total = (1 + app.splitSourceDirs.size).coerceAtLeast(1),
                currentFileName = app.appName,
                totalBytes = app.totalSizeBytes,
                cancellable = true,
                id = taskId,
            ),
        ) { isCancelled, onProgress ->
            val destDir = withContext(Dispatchers.IO) {
                File(
                    PrivilegedBackend.defaultDumpDirectory().parentFile
                        ?: Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    "AviumAppBackups",
                ).apply { mkdirs() }
            }
            val res = ApkInspector.backupInstalledApp(
                context = appContext,
                app = app,
                destDir = destDir,
                onProgress = { p ->
                    if (!isCancelled()) {
                        onProgress(p.copy(label = label, id = taskId))
                    }
                },
            )
            if (isCancelled()) {
                finishTaskNotification(taskId, label, null, isCancelled)
                return@enqueueTask
            }
            res.onSuccess { outFile ->
                val msg = appContext.getString(R.string.apps_backup_done, outFile.absolutePath)
                finishTaskNotification(taskId, label, msg, isCancelled, isError = false)
                emitMessage(msg)
            }.onFailure { err ->
                if (err is CancellationException) {
                    finishTaskNotification(taskId, label, null, isCancelled)
                } else {
                    val detail = err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName
                    finishTaskNotification(taskId, label, detail, isCancelled, isError = true)
                    emitError(err)
                }
            }
        }
    }

    fun loadKernelMounts() {
        kernelMountsJob?.cancel()
        _uiState.update { it.copy(isLoadingKernelMounts = true) }
        kernelMountsJob = viewModelScope.launch {
            val res = privilegedBackend.listKernelMounts()
            res.onSuccess { mounts ->
                _uiState.update { it.copy(kernelMounts = mounts, isLoadingKernelMounts = false) }
            }.onFailure { err ->
                _uiState.update { it.copy(isLoadingKernelMounts = false) }
                emitError(err)
            }
        }
    }

    fun remountKernelMount(mountPoint: String, readOnly: Boolean) {
        viewModelScope.launch {
            privilegedBackend.remountPath(mountPoint, readOnly)
                .onSuccess {
                    emitMessage(appContext.getString(R.string.msg_operation_done))
                    loadKernelMounts()
                }
                .onFailure { emitError(it) }
        }
    }

    fun unmountKernelMount(mountPoint: String) {
        unmountTargetPath(mountPoint, refreshMountsSheet = true)
    }

    fun unmountTargetPath(mountPoint: String, refreshMountsSheet: Boolean = false) {
        viewModelScope.launch {
            val activeImg = privilegedBackend.activeMounts.value.firstOrNull {
                it.mountPoint.trimEnd('/') == mountPoint.trimEnd('/')
            }
            if (activeImg != null) {
                unmountImage(activeImg)
                if (refreshMountsSheet) {
                    delay(250L)
                    loadKernelMounts()
                }
                return@launch
            }
            val wasInside = _uiState.value.currentPath.startsWith(mountPoint)
            val res = withContext(Dispatchers.IO) {
                val q = PrivilegedBackend.shellQuote(mountPoint)
                val first = privilegedBackend.runRoot("umount $q", timeoutSec = 20L)
                if (first.isSuccess) {
                    Result.success(Unit)
                } else {
                    val lazyRes = privilegedBackend.runRoot("umount -l $q", timeoutSec = 20L)
                    if (lazyRes.isSuccess) {
                        Result.success(Unit)
                    } else {
                        Result.failure(
                            IllegalStateException(
                                lazyRes.combinedOutput.ifBlank { first.combinedOutput.ifBlank { "umount failed" } },
                            ),
                        )
                    }
                }
            }
            res.onSuccess {
                emitMessage(appContext.getString(R.string.msg_operation_done))
                runCatching { privilegedBackend.rediscoverActiveMounts() }
                if (wasInside) {
                    val primary = _uiState.value.volumes.firstOrNull { it.isPrimary }
                        ?: _uiState.value.volumes.firstOrNull()
                    if (primary != null) openVolume(primary)
                }
                if (refreshMountsSheet) loadKernelMounts()
                refreshToolsData()
            }.onFailure { emitError(it) }
        }
    }

    fun formatExternalPartition(blockDev: String, fsType: String, label: String) {
        val taskId = "format_part_${SystemClock.elapsedRealtime()}"
        val title = appContext.getString(R.string.tools_sgdisk_format_title)
        enqueueTask(
            id = taskId,
            label = title,
            initialProgress = OperationProgress(
                label = title,
                current = 0,
                total = 0,
                currentFileName = blockDev,
                cancellable = false,
                id = taskId,
            ),
        ) { isCancelled, _ ->
            val res = privilegedBackend.formatPartitionWithRoot(blockDev, fsType, label)
            res.onSuccess { out ->
                val msg = out.ifBlank { appContext.getString(R.string.msg_operation_done) }
                finishTaskNotification(taskId, title, msg, isCancelled, isError = false)
                emitMessage(msg)
                delay(400L)
                refreshToolsData()
                refreshAll()
            }.onFailure { err ->
                val detail = err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName
                finishTaskNotification(taskId, title, detail, isCancelled, isError = true)
                emitError(err)
            }
        }
    }

    suspend fun probeErofsAlgorithms(): Set<ErofsCompression> =
        FsImagePacker.probeSupportedErofsAlgorithms(privilegedBackend)

    suspend fun estimateDirectorySize(path: String): Long =
        FsImagePacker.estimateDirectorySizeBytes(File(path), privilegedBackend)

    suspend fun readTextFile(path: String, maxBytes: Int = 512 * 1024): Result<Pair<String, Boolean>> {
        val direct = withContext(Dispatchers.IO) { fileRepo.readTextFile(path, maxBytes) }
        if (direct.isSuccess) return direct
        if (SafAccessHelper.isRestrictedAndroidDataPath(path)) {
            val safRes = withContext(Dispatchers.IO) {
                val tree = SafAccessHelper.findPersistedTreeForPath(appContext, path)
                if (tree != null) SafAccessHelper.readSafTextFile(appContext, tree, path, maxBytes) else null
            }
            if (safRes != null && safRes.isSuccess) return safRes
        }
        if (_uiState.value.capabilities.hasRoot) {
            return privilegedBackend.readRootTextFile(toEffectiveRootPath(path), maxBytes)
        }
        return direct
    }

    suspend fun writeTextFile(path: String, content: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            val direct = fileRepo.writeTextFile(path, content)
            if (direct.isSuccess) return@withContext direct
            if (SafAccessHelper.isRestrictedAndroidDataPath(path)) {
                val tree = SafAccessHelper.findPersistedTreeForPath(appContext, path)
                if (tree != null) {
                    val safRes = SafAccessHelper.writeSafTextFile(appContext, tree, path, content)
                    if (safRes.isSuccess) return@withContext safRes
                }
            }
            if (privilegedBackend.capabilities.value.hasRoot) {
                return@withContext privilegedBackend.writeRootTextFile(toEffectiveRootPath(path), content)
            }
            direct
        }

    suspend fun listZipEntries(path: String): Result<List<ZipEntryItem>> =
        withContext(Dispatchers.IO) {
            val readable = resolveReadablePath(path)
            ArchiveEngine.listZipEntries(readable, charsetName = _uiState.value.zipCharset)
        }

    suspend fun listArchiveEntries(path: String): Result<Pair<String, List<ZipEntryItem>>> =
        withContext(Dispatchers.IO) {
            val readable = resolveReadablePath(path)
            ArchiveEngine.listArchiveEntries(readable, charsetName = _uiState.value.zipCharset)
        }

    private fun refreshAfterMutation() {
        invalidateDirCache()
        val state = _uiState.value
        if (state.archiveSession == null && state.currentPath.isNotBlank()) {
            loadDirectory(state.currentPath)
        }
        if (state.searchQuery.isNotBlank()) {
            if (state.isGlobalSearch) {
                globalSearch(state.searchQuery)
            } else {
                setSearchQuery(state.searchQuery)
            }
        }
        if (state.showingEmptyFolders) {
            openEmptyFolders()
        } else if (state.activeCategory != null) {
            openCategory(state.activeCategory)
        }
        viewModelScope.launch {
            val volumesTask = async(Dispatchers.IO) { volumeRepo.getStorageVolumes() }
            val bookmarksTask = async(Dispatchers.IO) { bookmarkStore.getBookmarks() }
            val breakdownTask = async(Dispatchers.IO) { volumeRepo.queryStorageBreakdown() }
            val recentTask = async(Dispatchers.IO) {
                volumeRepo.queryCategoryFiles(FileCategory.RECENT, limit = 24)
            }
            val volumes = volumesTask.await()
            val bookmarks = bookmarksTask.await()
            _uiState.update { it.copy(volumes = volumes, bookmarks = bookmarks) }
            val bJob = launch {
                val breakdown = breakdownTask.await()
                _uiState.update { it.copy(breakdown = breakdown) }
            }
            val rJob = launch {
                val recent = recentTask.await()
                _uiState.update { it.copy(recentFiles = recent) }
            }
            bJob.join()
            rJob.join()
        }
    }

    private data class ParsedSafTree(
        val uri: Uri,
        val treeDocId: String,
        val isWritable: Boolean,
    )

    private fun parsePersistedSafTrees(perms: List<UriPermission>): List<ParsedSafTree> {
        if (perms.isEmpty()) return emptyList()
        val result = ArrayList<ParsedSafTree>(perms.size)
        for (perm in perms) {
            if (!perm.isReadPermission) continue
            val uri = perm.uri
            if (uri.authority != SafAccessHelper.EXTERNAL_STORAGE_AUTHORITY) continue
            val treeDocId = runCatching { DocumentsContract.getTreeDocumentId(uri) }
                .getOrNull()
                ?.trimEnd('/')
                ?: continue
            result.add(ParsedSafTree(uri = uri, treeDocId = treeDocId, isWritable = perm.isWritePermission))
        }
        return result
    }

    private fun findPersistedTreeInParsed(
        trees: List<ParsedSafTree>,
        targetPath: String,
    ): Uri? {
        if (trees.isEmpty()) return null
        val targetDocId = SafAccessHelper.toExternalStorageDocId(targetPath) ?: return null
        var bestUri: Uri? = null
        var bestLength = -1
        var bestWritable = false
        for (entry in trees) {
            val treeDocId = entry.treeDocId
            val matches = when {
                treeDocId == PRIMARY_DOC_PREFIX -> targetDocId.startsWith(PRIMARY_DOC_PREFIX)
                targetDocId == treeDocId -> true
                targetDocId.startsWith("$treeDocId/") -> true
                else -> false
            }
            if (!matches) continue
            val len = treeDocId.length
            if (len > bestLength || (len == bestLength && entry.isWritable && !bestWritable)) {
                bestUri = entry.uri
                bestLength = len
                bestWritable = entry.isWritable
            }
        }
        return bestUri
    }

    private fun stripArchiveSuffix(fileName: String): String {
        val lower = fileName.lowercase()
        val compoundSuffixes = listOf(".tar.gz", ".tar.bz2", ".tar.xz", ".tar.zst", ".tar.lz4")
        for (suffix in compoundSuffixes) {
            if (lower.endsWith(suffix) && fileName.length > suffix.length) {
                return fileName.dropLast(suffix.length)
            }
        }
        val dot = fileName.lastIndexOf('.')
        return if (dot > 0) fileName.substring(0, dot) else fileName
    }

    private fun uniqueDestinationDir(parentDir: String, baseName: String): String {
        var candidate = File(parentDir, baseName)
        var counter = 1
        while (candidate.exists()) {
            candidate = File(parentDir, "${baseName}_$counter")
            counter++
        }
        return candidate.absolutePath
    }

    private fun uniqueDestinationFile(dir: File, baseName: String, ext: String): File {
        var candidate = File(dir, "$baseName$ext")
        var counter = 1
        while (candidate.exists()) {
            candidate = File(dir, "${baseName}_$counter$ext")
            counter++
        }
        return candidate
    }

    private fun emitMessage(message: String) {
        _events.tryEmit(message)
    }

    private fun emitError(throwable: Throwable) {
        val detail = throwable.message?.takeIf { it.isNotBlank() } ?: throwable.javaClass.simpleName
        _events.tryEmit(appContext.getString(R.string.msg_error, detail))
    }
}
