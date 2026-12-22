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
import android.os.Process
import android.os.SystemClock
import android.provider.DocumentsContract
import androidx.compose.runtime.Immutable
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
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
import org.avium.files.data.CompressOptions
import org.avium.files.data.CompressFormat
import org.avium.files.data.BookmarkItem
import org.avium.files.data.BookmarkStore
import org.avium.files.data.ClipboardOp
import org.avium.files.data.ClipboardState
import org.avium.files.data.DevicePartitionInfo
import org.avium.files.data.DsuSlotUi
import org.avium.files.data.ExternalDiskInfo
import org.avium.files.data.FileCategory
import org.avium.files.data.FileItem
import org.avium.files.data.FileRepository
import org.avium.files.data.FsImagePacker
import org.avium.files.data.FsRepairMode
import org.avium.files.data.OtaBlockImageEngine
import org.avium.files.ui.components.CompressRequest
import org.avium.files.data.FsRepairResult
import org.avium.files.data.LpPartitionInfo
import org.avium.files.data.OperationProgress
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
    val searchResults: List<FileItem> = emptyList(),
    val sortField: SortField = SortField.NAME,
    val sortOrder: SortOrder = SortOrder.ASC,
    val viewMode: ViewMode = ViewMode.LIST,
    val showHidden: Boolean = false,
    val foldersFirst: Boolean = true,
    val selectedPaths: Set<String> = emptySet(),
    val clipboard: ClipboardState? = null,
    val progress: OperationProgress? = null,
    val activeCategory: FileCategory? = null,
    val categoryEntries: List<FileItem> = emptyList(),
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
    private val privilegedBackend = PrivilegedBackend(appContext)
    val taskNotifications = TaskNotificationManager(appContext)

    private val _uiState = MutableStateFlow(FilesUiState())
    val uiState: StateFlow<FilesUiState> = _uiState.asStateFlow()

    private val _events = MutableSharedFlow<String>(extraBufferCapacity = 24)
    val events: SharedFlow<String> = _events.asSharedFlow()

    companion object {
        private const val TOOLS_CACHE_TTL_MS = 30_000L
        private const val CACHE_CLEANUP_DELAY_MS = 5_000L
        private const val CACHE_MAX_AGE_MS = 24L * 60L * 60L * 1000L
        private const val CACHE_MAX_BYTES = 100L * 1024L * 1024L
        private const val PRIMARY_DOC_PREFIX = "primary:"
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
    private var loadDirJob: Job? = null
    private var sortJob: Job? = null
    private var searchJob: Job? = null
    private var categoryJob: Job? = null
    private var toolsJob: Job? = null
    private var capabilitiesJob: Job? = null
    private var archiveEnterJob: Job? = null
    private var archivePreviewJob: Job? = null

    private var activeTaskJob: Job? = null
    private val activeTaskCancelled = AtomicBoolean(false)
    private var activeTaskId: String = "active"

    private val archiveTreeLock = Any()
    private var archiveTreeCache: Map<String, List<FileItem>> = emptyMap()
    private var archiveAllFlatItems: List<FileItem> = emptyList()

    private var lastKnownPermission: Boolean? = null
    private var lastToolsRefreshMs: Long = 0L
    private var toolsLoadedOnce: Boolean = false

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
        TaskNotificationManager.onCancelRequested = { cancelActiveTask() }
        refreshAll()
        detectCapabilitiesLightweight()
        scheduleBackgroundCacheCleanup()
    }

    fun cancelActiveTask() {
        activeTaskCancelled.set(true)
        activeTaskJob?.cancel()
        activeTaskJob = null
        val tid = activeTaskId
        _uiState.update { it.copy(progress = null) }
        taskNotifications.cancelNotification(tid)
        emitMessage(appContext.getString(R.string.task_cancelled))
    }

    private fun beginTask(taskId: String, initialProgress: OperationProgress) {
        activeTaskCancelled.set(false)
        activeTaskId = taskId
        val tagged = initialProgress.copy(id = taskId)
        _uiState.update { it.copy(progress = tagged) }
        taskNotifications.showOrUpdateProgress(tagged)
    }

    private fun updateTaskProgress(progress: OperationProgress) {
        if (activeTaskCancelled.get()) return
        val tagged = if (progress.id.isBlank()) progress.copy(id = activeTaskId) else progress
        _uiState.update { it.copy(progress = tagged) }
        taskNotifications.showOrUpdateProgress(tagged)
    }

    private fun finishTask(taskId: String, title: String, message: String?, isError: Boolean = false) {
        _uiState.update { it.copy(progress = null) }
        activeTaskJob = null
        if (activeTaskCancelled.get()) {
            taskNotifications.cancelNotification(taskId)
        } else if (message != null) {
            taskNotifications.showCompleted(taskId, title, message, isError = isError)
        } else {
            taskNotifications.cancelNotification(taskId)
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

    private fun pruneAppCaches() {
        runCatching {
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
            )
            val survivingFiles = ArrayList<File>()
            var totalBytes = 0L

            for (dir in managedDirs) {
                if (!dir.exists() || !dir.isDirectory) continue
                val isSuperMounts = dir.name == "super_mounts"
                dir.walkBottomUp().forEach { entry ->
                    if (entry == dir) return@forEach
                    if (entry.isDirectory) {
                        val children = entry.list()
                        if (children != null && children.isEmpty()) {
                            runCatching { entry.delete() }
                        }
                        return@forEach
                    }
                    if (isSuperMounts && entry.absolutePath in activeMountPaths) {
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
        TaskNotificationManager.onCancelRequested = null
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

    fun navigateTo(path: String) {
        if (path.isBlank()) return
        searchJob?.cancel()
        archiveEnterJob?.cancel()
        clearArchiveCacheLocked()
        val state = _uiState.value
        val cleanTarget = if (path == "/") "/" else path.trimEnd('/')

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

        val cached = getCachedDir(cleanTarget)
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

    fun enterArchive(item: FileItem, onEntered: () -> Unit = {}) {
        archiveEnterJob?.cancel()
        loadDirJob?.cancel()
        searchJob?.cancel()
        val stateBefore = _uiState.value
        val parentDir = File(item.path).parent?.takeIf { it.isNotBlank() }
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
                    searchResults = emptyList(),
                )
            }
            val listResult = withContext(Dispatchers.IO) {
                val readable = resolveReadablePath(item.path)
                ArchiveEngine.listArchiveEntries(readable).map { pair ->
                    Triple(readable, pair.first, pair.second)
                }
            }
            listResult.onSuccess { (readablePath, formatLabel, rawEntries) ->
                val curState = _uiState.value
                val (treeMap, flatItems, totalFiles, totalUncompressed) = withContext(Dispatchers.Default) {
                    buildArchiveVirtualTree(
                        archivePath = readablePath,
                        rawEntries = rawEntries,
                        sortField = curState.sortField,
                        sortOrder = curState.sortOrder,
                        foldersFirst = curState.foldersFirst,
                    )
                }
                val session = ArchiveBrowseSession(
                    archivePath = readablePath,
                    archiveName = item.name,
                    formatLabel = formatLabel,
                    allEntries = rawEntries,
                    innerPath = "",
                    parentDirPath = parentDir,
                    totalEntryCount = totalFiles,
                    totalUncompressedBytes = totalUncompressed,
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
                        searchResults = emptyList(),
                        needsAndroidDataSafAccess = false,
                    )
                }
                onEntered()
            }.onFailure { err ->
                _uiState.update { it.copy(isLoading = false) }
                emitError(err)
            }
        }
    }

    fun openZipPreview(item: FileItem, onEntered: () -> Unit = {}) {
        enterArchive(item, onEntered)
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
                searchResults = emptyList(),
            )
        }
        if (fallbackPath.isNotBlank()) {
            navigateTo(fallbackPath)
        }
    }

    fun extractSingleArchiveEntryToCache(
        archivePath: String,
        innerEntryPath: String,
        onReady: (File) -> Unit,
    ) {
        archivePreviewJob?.cancel()
        archivePreviewJob = viewModelScope.launch {
            val cleanInner = innerEntryPath.trim('/').replace('\\', '/')
            val leafName = cleanInner.substringAfterLast('/').ifBlank { "entry" }
            val cacheRoot = File(appContext.cacheDir, "archive_preview")
            val keyHash = sha256Short("$archivePath::$cleanInner")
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
            activeTaskCancelled.set(false)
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
                        archiveFile = File(archivePath),
                        destDir = entryCacheDir,
                        singleEntryName = cleanInner,
                        isCancelled = { activeTaskCancelled.get() },
                    ).getOrThrow()
                    when {
                        directCached.exists() && directCached.isFile -> directCached
                        leafCached.exists() && leafCached.isFile -> leafCached
                        else -> entryCacheDir.walkTopDown().firstOrNull { it.isFile }
                            ?: throw IllegalStateException("Extracted file not found: $leafName")
                    }
                }
            }
            _uiState.update { it.copy(progress = null) }
            extractedRes.onSuccess { file ->
                onReady(file)
            }.onFailure { err ->
                if (err !is CancellationException) emitError(err)
            }
        }
    }

    fun extractArchiveSelection(
        intoSubfolder: Boolean = true,
        explicitInnerPaths: Set<String>? = null,
    ) {
        val session = _uiState.value.archiveSession ?: return
        val parentDir = session.parentDirPath.ifBlank { _uiState.value.currentPath }
        if (parentDir.isBlank()) return

        val rawSelectedInner = explicitInnerPaths ?: _uiState.value.selectedPaths
            .mapNotNull { parseArchiveVirtualPath(it)?.second }
            .filter { it.isNotBlank() }
            .toSet()

        val taskId = "extract_archive_${SystemClock.elapsedRealtime()}"
        val label = appContext.getString(R.string.action_extract)
        val baseName = suggestedExtractSubfolderName(session.archiveName)

        activeTaskJob?.cancel()
        activeTaskJob = viewModelScope.launch {
            _uiState.update { it.copy(selectedPaths = emptySet()) }
            beginTask(
                taskId = taskId,
                initialProgress = OperationProgress(
                    label = label,
                    current = 0,
                    total = if (rawSelectedInner.isNotEmpty()) rawSelectedInner.size else session.totalEntryCount.coerceAtLeast(1),
                    currentFileName = session.archiveName,
                    totalBytes = if (rawSelectedInner.isEmpty()) session.totalUncompressedBytes else 0L,
                    cancellable = true,
                    id = taskId,
                ),
            )
            val result = withContext(Dispatchers.IO) {
                val destDirPath = if (!intoSubfolder) {
                    parentDir
                } else {
                    uniqueDestinationDir(parentDir, baseName)
                }
                val targetDestDirPath = if (SafAccessHelper.isRestrictedAndroidDataPath(destDirPath) &&
                    !File(parentDir).canWrite()
                ) {
                    val fallbackRoot = File(
                        PrivilegedBackend.defaultDumpDirectory().parentFile ?: File("/storage/emulated/0/Download"),
                        "AviumExtracted",
                    ).apply { mkdirs() }
                    uniqueDestinationDir(fallbackRoot.absolutePath, baseName)
                } else {
                    destDirPath
                }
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
                        isCancelled = { activeTaskCancelled.get() },
                        onProgress = { p -> updateTaskProgress(p.copy(label = label, id = taskId)) },
                    )
                } else {
                    ArchiveEngine.extractArchive(
                        archiveFile = archiveFile,
                        destDir = destFile,
                        singleEntryName = null,
                        selectedEntries = null,
                        isCancelled = { activeTaskCancelled.get() },
                        onProgress = { p -> updateTaskProgress(p.copy(label = label, id = taskId)) },
                    )
                }
            }

            if (activeTaskCancelled.get()) {
                finishTask(taskId, label, null)
                return@launch
            }
            result.onSuccess { count ->
                val doneMsg = appContext.getString(R.string.task_completed_extract, count)
                finishTask(taskId, label, doneMsg, isError = false)
                emitMessage(doneMsg)
                invalidateDirCache(parentDir)
            }.onFailure { err ->
                if (err is CancellationException) {
                    finishTask(taskId, label, null)
                } else {
                    val detail = err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName
                    finishTask(taskId, label, detail, isError = true)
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
                        (pkg == appContext.packageName) || rawFiles.isNotEmpty()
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
                                cur.copy(
                                    entries = batchItems,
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
                                cur.copy(
                                    entries = finalList,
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
                    cur.copy(
                        entries = outcome.items,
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
        path
    }

    suspend fun resolveReadablePath(item: FileItem): String? =
        runCatching { resolveReadablePath(item.path) }.getOrNull()

    fun installApk(readablePath: String, onNeedUnknownSources: () -> Unit) {
        viewModelScope.launch {
            val label = appContext.getString(R.string.apk_install)
            val fallbackName = File(readablePath).name
            val outcome = try {
                ApkInspector.install(appContext, readablePath) { current, total, currentName ->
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
                _uiState.update { it.copy(progress = null) }
            }
            when (outcome) {
                is ApkInstallOutcome.Launched -> {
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
        activeTaskJob?.cancel()
        activeTaskJob = viewModelScope.launch {
            beginTask(
                taskId = taskId,
                initialProgress = OperationProgress(
                    label = label,
                    current = 0,
                    total = 0,
                    currentFileName = fileName,
                    cancellable = false,
                    id = taskId,
                ),
            )
            val result = privilegedBackend.mountImageFile(
                filePath = path,
                readOnly = readOnly,
                fsTypeHint = fsTypeHint,
                onProgress = { bytesDone, totalBytes, speedBps ->
                    val pct = if (totalBytes > 0L) ((bytesDone * 100L) / totalBytes).toInt().coerceIn(0, 100) else 0
                    updateTaskProgress(
                        OperationProgress(
                            label = unsparseLabel,
                            current = pct,
                            total = if (totalBytes > 0L) 100 else 0,
                            currentFileName = fileName,
                            bytesProcessed = bytesDone,
                            totalBytes = totalBytes,
                            speedBytesPerSec = speedBps,
                            etaSeconds = estimateEtaSeconds(bytesDone, totalBytes, speedBps),
                            cancellable = false,
                            id = taskId,
                        ),
                    )
                },
            )
            result.onSuccess { mount ->
                val msg = appContext.getString(R.string.msg_image_mounted, mount.mountPoint)
                finishTask(taskId, label, msg, isError = false)
                emitMessage(msg)
                onMountedNavigate?.invoke(mount.mountPoint)
            }.onFailure { err ->
                if (err is SparseSuperImageException) {
                    finishTask(taskId, label, null)
                    emitMessage(appContext.getString(R.string.msg_simg_opened_as_super))
                    onSparseSuperDetected?.invoke(err.imagePath)
                } else {
                    val detail = err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName
                    finishTask(taskId, label, detail, isError = true)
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
        activeTaskJob?.cancel()
        activeTaskJob = viewModelScope.launch {
            val startedMs = SystemClock.elapsedRealtime()
            var lastEmitMs = 0L
            beginTask(
                taskId = taskId,
                initialProgress = OperationProgress(
                    label = label,
                    current = 0,
                    total = 100,
                    currentFileName = outName,
                    cancellable = true,
                    id = taskId,
                ),
            )

            fun emitConvertProgress(bytesDone: Long, totalBytes: Long, force: Boolean = false) {
                val now = SystemClock.elapsedRealtime()
                if (!force && now - lastEmitMs < 120L) return
                lastEmitMs = now
                val elapsedSec = ((now - startedMs).coerceAtLeast(1L)) / 1000.0
                val speed = if (elapsedSec > 0.05) (bytesDone / elapsedSec).toLong() else 0L
                val pct = if (totalBytes > 0L) ((bytesDone * 100L) / totalBytes).toInt().coerceIn(0, 100) else 0
                updateTaskProgress(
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
                                if (!activeTaskCancelled.get()) {
                                    emitConvertProgress(written, total)
                                }
                            },
                        )
                        if (rpc.isSuccess) {
                            daemonSucceeded = true
                        } else {
                            val err = rpc.exceptionOrNull()
                            runCatching { destFile.delete() }
                            if (err is CancellationException || activeTaskCancelled.get()) {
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
                            isCancelled = { activeTaskCancelled.get() },
                            onProgress = { written, total -> emitConvertProgress(written, total) },
                        )
                    }

                    if (activeTaskCancelled.get()) {
                        runCatching { destFile.delete() }
                        throw CancellationException("Cancelled")
                    }
                    destFile
                }
            }

            if (activeTaskCancelled.get()) {
                withContext(Dispatchers.IO) { runCatching { destFile.delete() } }
                finishTask(taskId, label, null)
                return@launch
            }

            result.onSuccess { rawFile ->
                val msg = appContext.getString(R.string.msg_simg_converted, rawFile.name)
                finishTask(taskId, label, msg, isError = false)
                emitMessage(msg)
                refreshAfterMutation()
                onDone(rawFile.absolutePath)
            }.onFailure { err ->
                withContext(Dispatchers.IO) { runCatching { destFile.delete() } }
                if (err is CancellationException) {
                    finishTask(taskId, label, null)
                } else {
                    val detail = err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName
                    finishTask(taskId, label, detail, isError = true)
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
            SuperImageEngine.inspectSuperImage(path, slotIndex = slot)
        }
    }

    suspend fun checkIsSuperImage(path: String): Boolean = withContext(Dispatchers.IO) {
        SuperImageEngine.isSuperImageFile(path)
    }

    fun extractSuperPartition(superInfo: SuperImageInfo, partition: LpPartitionInfo) {
        val taskId = "extract_super_${SystemClock.elapsedRealtime()}"
        val label = appContext.getString(R.string.super_action_extract_img)
        val outName = "${partition.name}.img"
        activeTaskJob?.cancel()
        activeTaskJob = viewModelScope.launch {
            val destDir = withContext(Dispatchers.IO) {
                PrivilegedBackend.defaultDumpDirectory().apply { mkdirs() }
            }
            val destFile = File(destDir, outName)
            val startedMs = SystemClock.elapsedRealtime()
            beginTask(
                taskId = taskId,
                initialProgress = OperationProgress(
                    label = label,
                    current = 0,
                    total = 100,
                    currentFileName = outName,
                    cancellable = true,
                    id = taskId,
                ),
            )
            val res = SuperImageEngine.extractLogicalPartition(
                superInfo = superInfo,
                partition = partition,
                destFile = destFile,
                backend = privilegedBackend,
            ) { written, total ->
                val elapsedMs = (SystemClock.elapsedRealtime() - startedMs).coerceAtLeast(1L)
                val speed = (written * 1000L) / elapsedMs
                val pct = if (total > 0L) ((written * 100L) / total).toInt().coerceIn(0, 100) else 0
                updateTaskProgress(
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
            res.onSuccess { out ->
                val msg = appContext.getString(R.string.msg_super_extracted, out.absolutePath)
                finishTask(taskId, label, msg, isError = false)
                emitMessage(msg)
            }.onFailure { err ->
                if (err is CancellationException) {
                    finishTask(taskId, label, null)
                } else {
                    val detail = err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName
                    finishTask(taskId, label, detail, isError = true)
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
        activeTaskJob?.cancel()
        activeTaskJob = viewModelScope.launch {
            val startedMs = SystemClock.elapsedRealtime()
            beginTask(
                taskId = taskId,
                initialProgress = OperationProgress(
                    label = label,
                    current = 0,
                    total = 100,
                    currentFileName = partition.name,
                    cancellable = true,
                    id = taskId,
                ),
            )
            val res = SuperImageEngine.mountLogicalPartition(
                context = appContext,
                superInfo = superInfo,
                partition = partition,
                backend = privilegedBackend,
            ) { written, total ->
                val elapsedMs = (SystemClock.elapsedRealtime() - startedMs).coerceAtLeast(1L)
                val speed = (written * 1000L) / elapsedMs
                val pct = if (total > 0L) ((written * 100L) / total).toInt().coerceIn(0, 100) else 0
                updateTaskProgress(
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
            res.onSuccess { mount ->
                val msg = appContext.getString(R.string.msg_image_mounted, mount.mountPoint)
                finishTask(taskId, label, msg, isError = false)
                emitMessage(msg)
                onMountedNavigate(mount.mountPoint)
            }.onFailure { err ->
                if (err is CancellationException) {
                    finishTask(taskId, label, null)
                } else {
                    val detail = err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName
                    finishTask(taskId, label, detail, isError = true)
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
        val outName = "${part.name}.img"
        activeTaskJob?.cancel()
        activeTaskJob = viewModelScope.launch {
            val outDir = withContext(Dispatchers.IO) {
                PrivilegedBackend.defaultDumpDirectory().apply { mkdirs() }
            }
            val outFile = File(outDir, outName)
            val startedMs = SystemClock.elapsedRealtime()
            beginTask(
                taskId = taskId,
                initialProgress = OperationProgress(
                    label = label,
                    current = 0,
                    total = 100,
                    currentFileName = outName,
                    cancellable = true,
                    id = taskId,
                ),
            )
            val res = privilegedBackend.dumpPartition(part, outFile) { written, total ->
                val elapsedMs = (SystemClock.elapsedRealtime() - startedMs).coerceAtLeast(1L)
                val speed = (written * 1000L) / elapsedMs
                val pct = if (total > 0L) ((written * 100L) / total).toInt().coerceIn(0, 100) else 0
                updateTaskProgress(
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
            res.onSuccess { f ->
                val msg = appContext.getString(R.string.msg_partition_dumped, f.absolutePath)
                finishTask(taskId, label, msg, isError = false)
                emitMessage(msg)
            }.onFailure { err ->
                if (err is CancellationException) {
                    finishTask(taskId, label, null)
                } else {
                    val detail = err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName
                    finishTask(taskId, label, detail, isError = true)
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
            )
        }
        categoryJob = viewModelScope.launch {
            val items = withContext(Dispatchers.IO) {
                volumeRepo.queryCategoryFiles(category, limit = 500)
            }
            _uiState.update {
                it.copy(
                    categoryEntries = items,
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
                    searchResults = emptyList(),
                )
            }
            return
        }
        _uiState.update { it.copy(searchQuery = q, isSearching = true) }
        searchJob = viewModelScope.launch {
            delay(180L)
            val state = _uiState.value
            val results = if (state.archiveSession != null) {
                val needle = q.trim().lowercase(Locale.ROOT)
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
                    fileRepo.searchFiles(
                        rootPath = root,
                        query = q.trim(),
                        showHidden = state.showHidden,
                        maxResults = 250,
                    )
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

    fun setSortField(field: SortField) {
        val state = _uiState.value
        if (state.sortField == field) return
        _uiState.update { it.copy(sortField = field) }
        resortCurrentEntriesInMemory(field, state.sortOrder, state.foldersFirst)
    }

    fun setSortOrder(order: SortOrder) {
        val state = _uiState.value
        if (state.sortOrder == order) return
        _uiState.update { it.copy(sortOrder = order) }
        resortCurrentEntriesInMemory(state.sortField, order, state.foldersFirst)
    }

    fun setViewMode(mode: ViewMode) {
        _uiState.update { it.copy(viewMode = mode) }
    }

    fun setShowHidden(show: Boolean) {
        if (_uiState.value.showHidden == show) return
        invalidateDirCache()
        _uiState.update { it.copy(showHidden = show) }
        loadDirectory(_uiState.value.currentPath)
        val q = _uiState.value.searchQuery
        if (q.isNotBlank()) {
            setSearchQuery(q)
        }
    }

    fun setFoldersFirst(foldersFirst: Boolean) {
        val state = _uiState.value
        if (state.foldersFirst == foldersFirst) return
        _uiState.update { it.copy(foldersFirst = foldersFirst) }
        resortCurrentEntriesInMemory(state.sortField, state.sortOrder, foldersFirst)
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
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                val direct = fileRepo.createFolder(parent, trimmed)
                if (direct.isSuccess) {
                    Result.success(Unit)
                } else if (SafAccessHelper.isRestrictedAndroidDataPath(parent)) {
                    val tree = SafAccessHelper.findPersistedTreeForPath(appContext, parent)
                    if (tree != null && SafAccessHelper.createSafFolder(appContext, tree, parent, trimmed)) {
                        Result.success(Unit)
                    } else {
                        direct.map { Unit }
                    }
                } else {
                    direct.map { Unit }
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
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                val direct = fileRepo.createFile(parent, trimmed)
                if (direct.isSuccess) {
                    Result.success(Unit)
                } else if (SafAccessHelper.isRestrictedAndroidDataPath(parent)) {
                    val tree = SafAccessHelper.findPersistedTreeForPath(appContext, parent)
                    if (tree != null && SafAccessHelper.createSafFile(appContext, tree, parent, trimmed)) {
                        Result.success(Unit)
                    } else {
                        direct.map { Unit }
                    }
                } else {
                    direct.map { Unit }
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
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                val direct = fileRepo.rename(item.path, trimmed)
                if (direct.isSuccess) {
                    Result.success(Unit)
                } else if (SafAccessHelper.isRestrictedAndroidDataPath(item.path)) {
                    val tree = SafAccessHelper.findPersistedTreeForPath(appContext, item.path)
                    if (tree != null && SafAccessHelper.renameSafItem(appContext, tree, item.path, trimmed)) {
                        Result.success(Unit)
                    } else {
                        direct.map { Unit }
                    }
                } else {
                    direct.map { Unit }
                }
            }
            result.onSuccess {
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

    fun pasteClipboard() {
        val clip = _uiState.value.clipboard ?: return
        val destDir = _uiState.value.currentPath
        if (destDir.isBlank()) return
        val taskId = "clipboard_${SystemClock.elapsedRealtime()}"
        val isMove = clip.op == ClipboardOp.MOVE
        val title = appContext.getString(if (isMove) R.string.action_move else R.string.action_copy)
        activeTaskJob?.cancel()
        activeTaskJob = viewModelScope.launch {
            beginTask(
                taskId = taskId,
                initialProgress = OperationProgress(
                    label = title,
                    current = 0,
                    total = clip.paths.size,
                    currentFileName = "",
                    cancellable = true,
                    id = taskId,
                ),
            )
            val result = withContext(Dispatchers.IO) {
                fileRepo.copyOrMoveAll(
                    sourcePaths = clip.paths,
                    destDirPath = destDir,
                    op = clip.op,
                ) { progress ->
                    updateTaskProgress(progress.copy(label = title, id = taskId))
                }
            }
            _uiState.update { it.copy(clipboard = null) }
            result.onSuccess {
                val msg = appContext.getString(if (isMove) R.string.msg_moved else R.string.msg_copied)
                finishTask(taskId, title, msg, isError = false)
                emitMessage(msg)
                refreshAfterMutation()
            }.onFailure { err ->
                if (err is CancellationException) {
                    finishTask(taskId, title, null)
                } else {
                    val detail = err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName
                    finishTask(taskId, title, detail, isError = true)
                    emitError(err)
                }
            }
        }
    }

    fun deleteItems(paths: List<String>) {
        if (paths.isEmpty()) return
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    selectedPaths = emptySet(),
                    progress = OperationProgress(
                        label = appContext.getString(R.string.action_delete),
                        current = 0,
                        total = paths.size,
                        currentFileName = "",
                    ),
                )
            }
            val result = withContext(Dispatchers.IO) {
                val persistedPerms = runCatching { appContext.contentResolver.persistedUriPermissions }
                    .getOrDefault(emptyList())
                val parsedTrees = parsePersistedSafTrees(persistedPerms)
                val directPaths = ArrayList<String>()
                val safTargets = ArrayList<Pair<String, Uri>>()
                for (path in paths) {
                    val tree = if (SafAccessHelper.isRestrictedAndroidDataPath(path) && !File(path).canWrite()) {
                        findPersistedTreeInParsed(parsedTrees, path)
                    } else {
                        null
                    }
                    if (tree != null) {
                        safTargets.add(path to tree)
                    } else {
                        directPaths.add(path)
                    }
                }
                var deletedCount = 0
                if (directPaths.isNotEmpty()) {
                    val directRes = fileRepo.deleteAll(directPaths) { progress ->
                        _uiState.update { it.copy(progress = progress) }
                    }
                    if (directRes.isFailure) return@withContext directRes
                    deletedCount += directRes.getOrDefault(0)
                }
                if (safTargets.isNotEmpty()) {
                    val deleteLabel = appContext.getString(R.string.action_delete)
                    for ((idx, target) in safTargets.withIndex()) {
                        val (path, tree) = target
                        _uiState.update {
                            it.copy(
                                progress = OperationProgress(
                                    label = deleteLabel,
                                    current = directPaths.size + idx,
                                    total = paths.size,
                                    currentFileName = File(path).name,
                                ),
                            )
                        }
                        if (SafAccessHelper.deleteSafItem(appContext, tree, path)) {
                            deletedCount++
                        }
                    }
                }
                if (deletedCount > 0) {
                    Result.success(deletedCount)
                } else {
                    Result.failure(IllegalStateException("Failed to delete selected item(s)"))
                }
            }
            _uiState.update { it.copy(progress = null) }
            result.onSuccess {
                emitMessage(appContext.getString(R.string.msg_deleted))
                refreshAfterMutation()
            }.onFailure { err ->
                emitError(err)
            }
        }
    }

    fun compressItemsWithOptions(
        paths: List<String>,
        archiveName: String,
        options: CompressOptions,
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
        val destDir = _uiState.value.currentPath.ifBlank {
            File(paths.first()).parent ?: "/storage/emulated/0"
        }
        val destArchiveFile = File(destDir, finalName)
        val taskId = "compress_${options.format.name.lowercase(Locale.ROOT)}_${SystemClock.elapsedRealtime()}"
        val label = appContext.getString(R.string.action_compress)
        activeTaskJob?.cancel()
        activeTaskJob = viewModelScope.launch {
            _uiState.update { it.copy(selectedPaths = emptySet()) }
            beginTask(
                taskId = taskId,
                initialProgress = OperationProgress(
                    label = label,
                    current = 0,
                    total = paths.size,
                    currentFileName = finalName,
                    cancellable = true,
                    id = taskId,
                ),
            )
            val result = withContext(Dispatchers.IO) {
                ArchiveEngine.compressWithOptions(
                    sources = paths.map { File(it) },
                    destFile = destArchiveFile,
                    options = options,
                    isCancelled = { activeTaskCancelled.get() },
                    onProgress = { progress ->
                        updateTaskProgress(progress.copy(label = label, id = taskId))
                    },
                )
            }
            if (activeTaskCancelled.get()) {
                finishTask(taskId, label, null)
                return@launch
            }
            result.onSuccess {
                val msg = appContext.getString(R.string.task_completed_compress, finalName)
                finishTask(taskId, label, msg, isError = false)
                emitMessage(msg)
                refreshAfterMutation()
            }.onFailure { err ->
                if (err is CancellationException) {
                    finishTask(taskId, label, null)
                } else {
                    val detail = err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName
                    finishTask(taskId, label, detail, isError = true)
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

    fun executeCompressRequest(paths: List<String>, request: CompressRequest) {
        if (paths.isEmpty()) return
        when (request) {
            is CompressRequest.Archive -> {
                compressItemsWithOptions(paths, request.archiveName, request.options)
            }

            is CompressRequest.Brotli -> {
                val srcPath = paths.firstOrNull() ?: return
                val trimmed = request.fileName.trim()
                if (trimmed.isEmpty()) return
                val finalName = if (trimmed.lowercase(Locale.ROOT).endsWith(".br")) trimmed else "$trimmed.br"
                val destDir = _uiState.value.currentPath.ifBlank {
                    File(srcPath).parent ?: "/storage/emulated/0"
                }
                val destFile = File(destDir, finalName)
                val taskId = "compress_br_${SystemClock.elapsedRealtime()}"
                val label = appContext.getString(R.string.action_compress)
                activeTaskJob?.cancel()
                activeTaskJob = viewModelScope.launch {
                    _uiState.update { it.copy(selectedPaths = emptySet()) }
                    beginTask(
                        taskId = taskId,
                        initialProgress = OperationProgress(
                            label = label,
                            current = 0,
                            total = 1,
                            currentFileName = finalName,
                            cancellable = true,
                            id = taskId,
                        ),
                    )
                    val result = withContext(Dispatchers.IO) {
                        val readable = resolveReadablePath(srcPath)
                        OtaBlockImageEngine.compressBrotli(
                            srcFile = File(readable),
                            destFile = destFile,
                            quality = request.quality,
                            isCancelled = { activeTaskCancelled.get() },
                            onProgress = { progress ->
                                updateTaskProgress(progress.copy(label = label, id = taskId))
                            },
                        )
                    }
                    if (activeTaskCancelled.get()) {
                        finishTask(taskId, label, null)
                        return@launch
                    }
                    result.onSuccess { out ->
                        val msg = appContext.getString(R.string.task_completed_compress, out.name)
                        finishTask(taskId, label, msg, isError = false)
                        emitMessage(msg)
                        refreshAfterMutation()
                    }.onFailure { err ->
                        if (err is CancellationException) {
                            finishTask(taskId, label, null)
                        } else {
                            val detail = err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName
                            finishTask(taskId, label, detail, isError = true)
                            emitError(err)
                        }
                    }
                }
            }

            is CompressRequest.NewDat -> {
                val srcPath = paths.firstOrNull() ?: return
                val baseName = request.baseName.trim()
                if (baseName.isEmpty()) return
                val destDir = File(
                    _uiState.value.currentPath.ifBlank {
                        File(srcPath).parent ?: "/storage/emulated/0"
                    },
                )
                val primaryOut = if (request.brotli) "$baseName.new.dat.br" else "$baseName.new.dat"
                val taskId = "compress_newdat_${SystemClock.elapsedRealtime()}"
                val label = appContext.getString(R.string.task_pack_new_dat)
                activeTaskJob?.cancel()
                activeTaskJob = viewModelScope.launch {
                    _uiState.update { it.copy(selectedPaths = emptySet()) }
                    beginTask(
                        taskId = taskId,
                        initialProgress = OperationProgress(
                            label = label,
                            current = 0,
                            total = if (request.brotli) 2 else 1,
                            currentFileName = primaryOut,
                            cancellable = true,
                            id = taskId,
                        ),
                    )
                    val result = withContext(Dispatchers.IO) {
                        val readable = resolveReadablePath(srcPath)
                        OtaBlockImageEngine.compressImgToNewDat(
                            srcImgFile = File(readable),
                            destDir = destDir,
                            outputBaseName = baseName,
                            brotliCompress = request.brotli,
                            brotliQuality = request.brotliQuality,
                            isCancelled = { activeTaskCancelled.get() },
                            onProgress = { progress ->
                                updateTaskProgress(progress.copy(label = label, id = taskId))
                            },
                        )
                    }
                    if (activeTaskCancelled.get()) {
                        finishTask(taskId, label, null)
                        return@launch
                    }
                    result.onSuccess {
                        val msg = appContext.getString(R.string.task_completed_compress, primaryOut)
                        finishTask(taskId, label, msg, isError = false)
                        emitMessage(msg)
                        refreshAfterMutation()
                    }.onFailure { err ->
                        if (err is CancellationException) {
                            finishTask(taskId, label, null)
                        } else {
                            val detail = err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName
                            finishTask(taskId, label, detail, isError = true)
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
                val destDir = _uiState.value.currentPath.ifBlank {
                    File(srcPath).parent ?: "/storage/emulated/0"
                }
                val destFile = File(destDir, finalName)
                val taskId = "pack_erofs_${SystemClock.elapsedRealtime()}"
                val label = appContext.getString(R.string.task_pack_erofs)
                activeTaskJob?.cancel()
                activeTaskJob = viewModelScope.launch {
                    _uiState.update { it.copy(selectedPaths = emptySet()) }
                    beginTask(
                        taskId = taskId,
                        initialProgress = OperationProgress(
                            label = label,
                            current = 0,
                            total = 1,
                            currentFileName = finalName,
                            cancellable = true,
                            id = taskId,
                        ),
                    )
                    val result = withContext(Dispatchers.IO) {
                        FsImagePacker.packDirectoryToErofs(
                            sourceDir = File(srcPath),
                            destImg = destFile,
                            options = request.options,
                            backend = privilegedBackend,
                            isCancelled = { activeTaskCancelled.get() },
                            onProgress = { progress ->
                                updateTaskProgress(progress.copy(label = label, id = taskId))
                            },
                        )
                    }
                    if (activeTaskCancelled.get()) {
                        finishTask(taskId, label, null)
                        return@launch
                    }
                    result.onSuccess { out ->
                        val msg = appContext.getString(R.string.task_completed_pack_image, out.name)
                        finishTask(taskId, label, msg, isError = false)
                        emitMessage(msg)
                        refreshAfterMutation()
                    }.onFailure { err ->
                        if (err is CancellationException) {
                            finishTask(taskId, label, null)
                        } else {
                            val detail = err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName
                            finishTask(taskId, label, detail, isError = true)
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
                val destDir = _uiState.value.currentPath.ifBlank {
                    File(srcPath).parent ?: "/storage/emulated/0"
                }
                val destFile = File(destDir, finalName)
                val taskId = "pack_ext4_${SystemClock.elapsedRealtime()}"
                val label = appContext.getString(R.string.task_pack_ext4)
                activeTaskJob?.cancel()
                activeTaskJob = viewModelScope.launch {
                    _uiState.update { it.copy(selectedPaths = emptySet()) }
                    beginTask(
                        taskId = taskId,
                        initialProgress = OperationProgress(
                            label = label,
                            current = 0,
                            total = if (request.options.convertToSparse) 2 else 1,
                            currentFileName = finalName,
                            cancellable = true,
                            id = taskId,
                        ),
                    )
                    val result = withContext(Dispatchers.IO) {
                        FsImagePacker.packDirectoryToExt4(
                            sourceDir = File(srcPath),
                            destImg = destFile,
                            options = request.options,
                            backend = privilegedBackend,
                            isCancelled = { activeTaskCancelled.get() },
                            onProgress = { progress ->
                                updateTaskProgress(progress.copy(label = label, id = taskId))
                            },
                        )
                    }
                    if (activeTaskCancelled.get()) {
                        finishTask(taskId, label, null)
                        return@launch
                    }
                    result.onSuccess { out ->
                        val msg = appContext.getString(R.string.task_completed_pack_image, out.name)
                        finishTask(taskId, label, msg, isError = false)
                        emitMessage(msg)
                        refreshAfterMutation()
                    }.onFailure { err ->
                        if (err is CancellationException) {
                            finishTask(taskId, label, null)
                        } else {
                            val detail = err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName
                            finishTask(taskId, label, detail, isError = true)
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
        activeTaskJob?.cancel()
        activeTaskJob = viewModelScope.launch {
            _uiState.update { it.copy(selectedPaths = emptySet()) }
            beginTask(
                taskId = taskId,
                initialProgress = OperationProgress(
                    label = label,
                    current = 0,
                    total = if (OtaBlockImageEngine.isNewDatBrFile(item.name)) 2 else 1,
                    currentFileName = item.name,
                    cancellable = true,
                    id = taskId,
                ),
            )
            val result: Result<File> = withContext(Dispatchers.IO) {
                val readablePath = resolveReadablePath(item.path)
                val srcFile = File(readablePath)
                val destDir = if (SafAccessHelper.isRestrictedAndroidDataPath(parentDirPath) &&
                    !File(parentDirPath).canWrite()
                ) {
                    File(
                        PrivilegedBackend.defaultDumpDirectory().parentFile ?: File("/storage/emulated/0/Download"),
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
                            isCancelled = { activeTaskCancelled.get() },
                            onProgress = { progress ->
                                updateTaskProgress(progress.copy(label = label, id = taskId))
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
                                isCancelled = { activeTaskCancelled.get() },
                                onProgress = { progress ->
                                    updateTaskProgress(progress.copy(label = label, id = taskId))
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
                            isCancelled = { activeTaskCancelled.get() },
                            onProgress = { progress ->
                                updateTaskProgress(progress.copy(label = label, id = taskId))
                            },
                        )
                    }
                }
            }
            if (activeTaskCancelled.get()) {
                finishTask(taskId, label, null)
                return@launch
            }
            result.onSuccess { outFile ->
                val msg = appContext.getString(R.string.task_completed_decompress_file, outFile.name)
                finishTask(taskId, label, msg, isError = false)
                emitMessage(msg)
                refreshAfterMutation()
            }.onFailure { err ->
                if (err is CancellationException) {
                    finishTask(taskId, label, null)
                } else {
                    val detail = err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName
                    finishTask(taskId, label, detail, isError = true)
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
    ) {
        val parentDir = File(item.path).parent ?: _uiState.value.currentPath
        if (parentDir.isBlank()) return
        val baseName = suggestedExtractSubfolderName(item.name)
        val taskId = "extract_${SystemClock.elapsedRealtime()}"
        val label = appContext.getString(R.string.action_extract)
        activeTaskJob?.cancel()
        activeTaskJob = viewModelScope.launch {
            _uiState.update { it.copy(selectedPaths = emptySet()) }
            beginTask(
                taskId = taskId,
                initialProgress = OperationProgress(
                    label = label,
                    current = 0,
                    total = 0,
                    currentFileName = singleEntryName ?: item.name,
                    cancellable = true,
                    id = taskId,
                ),
            )
            val result = withContext(Dispatchers.IO) {
                val readableArchivePath = resolveReadablePath(item.path)
                val destDir = if (singleEntryName != null || !intoSubfolder) {
                    parentDir
                } else {
                    uniqueDestinationDir(parentDir, baseName)
                }
                val targetDestDir = if (SafAccessHelper.isRestrictedAndroidDataPath(destDir) &&
                    !File(parentDir).canWrite()
                ) {
                    val fallbackRoot = File(
                        PrivilegedBackend.defaultDumpDirectory().parentFile ?: File("/storage/emulated/0/Download"),
                        "AviumExtracted",
                    ).apply { mkdirs() }
                    uniqueDestinationDir(fallbackRoot.absolutePath, baseName)
                } else {
                    destDir
                }
                val targetFile = File(targetDestDir).apply { mkdirs() }
                ArchiveEngine.extractArchive(
                    archiveFile = File(readableArchivePath),
                    destDir = targetFile,
                    singleEntryName = singleEntryName,
                    selectedEntries = null,
                    isCancelled = { activeTaskCancelled.get() },
                    onProgress = { progress ->
                        updateTaskProgress(progress.copy(label = label, id = taskId))
                    },
                )
            }
            if (activeTaskCancelled.get()) {
                finishTask(taskId, label, null)
                return@launch
            }
            result.onSuccess { count ->
                val msg = appContext.getString(R.string.task_completed_extract, count)
                finishTask(taskId, label, msg, isError = false)
                emitMessage(msg)
                refreshAfterMutation()
            }.onFailure { err ->
                if (err is CancellationException) {
                    finishTask(taskId, label, null)
                } else {
                    val detail = err.message?.takeIf { it.isNotBlank() } ?: err.javaClass.simpleName
                    finishTask(taskId, label, detail, isError = true)
                    emitError(err)
                }
            }
        }
    }

    fun toggleBookmark(path: String, label: String) {
        viewModelScope.launch {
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

    suspend fun computeDirectorySize(path: String): Pair<Long, Int> =
        withContext(Dispatchers.IO) { fileRepo.computeDirectorySize(path) }

    suspend fun computeHashes(path: String): Pair<String, String> =
        withContext(Dispatchers.IO) {
            val readable = resolveReadablePath(path)
            fileRepo.computeHashes(readable).getOrThrow()
        }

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
            val rootPath = if (SafAccessHelper.isRestrictedAndroidDataPath(path)) {
                SafAccessHelper.toRootDataMediaPath(path) ?: path
            } else {
                path
            }
            return privilegedBackend.readRootTextFile(rootPath, maxBytes)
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
                    return@withContext SafAccessHelper.writeSafTextFile(appContext, tree, path, content)
                }
            }
            direct
        }

    suspend fun listZipEntries(path: String): Result<List<ZipEntryItem>> =
        withContext(Dispatchers.IO) {
            val readable = resolveReadablePath(path)
            ArchiveEngine.listZipEntries(readable)
        }

    suspend fun listArchiveEntries(path: String): Result<Pair<String, List<ZipEntryItem>>> =
        withContext(Dispatchers.IO) {
            val readable = resolveReadablePath(path)
            ArchiveEngine.listArchiveEntries(readable)
        }

    private fun refreshAfterMutation() {
        invalidateDirCache()
        val state = _uiState.value
        if (state.archiveSession == null && state.currentPath.isNotBlank()) {
            loadDirectory(state.currentPath)
        }
        if (state.searchQuery.isNotBlank()) {
            setSearchQuery(state.searchQuery)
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

    private fun emitMessage(message: String) {
        _events.tryEmit(message)
    }

    private fun emitError(throwable: Throwable) {
        val detail = throwable.message?.takeIf { it.isNotBlank() } ?: throwable.javaClass.simpleName
        _events.tryEmit(appContext.getString(R.string.msg_error, detail))
    }
}
