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
import android.net.Uri
import android.os.Build
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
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
import org.avium.files.data.ArchiveEngine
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
import org.avium.files.data.FsRepairMode
import org.avium.files.data.FsRepairResult
import org.avium.files.data.LpPartitionInfo
import org.avium.files.data.OperationProgress
import org.avium.files.data.PrivilegedBackend
import org.avium.files.data.PrivilegedCapabilities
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
import java.util.Locale

data class DsuFbePromptState(
    val slot: String,
    val userId: Int,
    val readOnly: Boolean,
    val errorDetail: String? = null,
    val isRetry: Boolean = false,
)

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
    val devicePartitions: List<DevicePartitionInfo> = emptyList(),
    val isFsRepairRunning: Boolean = false,
    val lastFsRepairResult: FsRepairResult? = null,
    // Android/data & Android/obb SAF access state
    val needsAndroidDataSafAccess: Boolean = false,
    val isSafBackedDirectory: Boolean = false,
    val authorizedAndroidDataSubdirs: List<String> = emptyList(),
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

    private val _uiState = MutableStateFlow(FilesUiState())
    val uiState: StateFlow<FilesUiState> = _uiState.asStateFlow()

    private val _events = MutableSharedFlow<String>(extraBufferCapacity = 24)
    val events: SharedFlow<String> = _events.asSharedFlow()

    private var refreshJob: Job? = null
    private var directoryJob: Job? = null
    private var searchJob: Job? = null
    private var categoryJob: Job? = null
    private var toolsJob: Job? = null

    init {
        viewModelScope.launch {
            privilegedBackend.activeMounts.collect { mounts ->
                _uiState.update { it.copy(activeImageMounts = mounts) }
            }
        }
        refreshAll()
        detectCapabilitiesAndRefreshTools()
    }

    override fun onCleared() {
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
        refreshJob = viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true) }
            val hasAccess = withContext(Dispatchers.IO) { fileRepo.hasAllFilesAccess() }
            val volumes = withContext(Dispatchers.IO) { volumeRepo.getStorageVolumes() }
            val bookmarks = withContext(Dispatchers.IO) { bookmarkStore.getBookmarks() }
            val breakdown = withContext(Dispatchers.IO) { volumeRepo.queryStorageBreakdown() }
            val recent = withContext(Dispatchers.IO) {
                volumeRepo.queryCategoryFiles(FileCategory.RECENT, limit = 24)
            }

            val prev = _uiState.value
            val prevActive = prev.activeVolume
            val resolvedVolume = when {
                prevActive?.kind == VolumeKind.ROOT_FS -> rootVolumeItem()
                prevActive?.kind == VolumeKind.MOUNTED_IMAGE -> prevActive
                else -> volumes.firstOrNull { it.path == prevActive?.path }
                    ?: volumes.firstOrNull { it.isPrimary }
                    ?: volumes.firstOrNull()
            }
            val resolvedPath = when {
                prev.currentPath.isNotBlank() && (
                    prevActive?.kind == VolumeKind.ROOT_FS ||
                        prevActive?.kind == VolumeKind.MOUNTED_IMAGE ||
                        SafAccessHelper.isRestrictedAndroidDataPath(prev.currentPath) ||
                        File(prev.currentPath).let { it.exists() && it.isDirectory }
                    ) -> prev.currentPath
                else -> resolvedVolume?.path.orEmpty()
            }

            val outcome = if (resolvedPath.isNotBlank()) {
                listDirectoryOutcome(
                    dirPath = resolvedPath,
                    showHidden = prev.showHidden,
                    sortField = prev.sortField,
                    sortOrder = prev.sortOrder,
                    foldersFirst = prev.foldersFirst,
                )
            } else {
                DirectoryLoadOutcome(emptyList())
            }

            _uiState.update {
                it.copy(
                    hasAllFilesAccess = hasAccess,
                    volumes = volumes,
                    activeVolume = resolvedVolume,
                    breakdown = breakdown,
                    bookmarks = bookmarks,
                    recentFiles = recent,
                    currentPath = resolvedPath,
                    entries = outcome.items,
                    needsAndroidDataSafAccess = outcome.needsAndroidDataSafAccess,
                    isSafBackedDirectory = outcome.isSafBacked,
                    authorizedAndroidDataSubdirs = outcome.authorizedSubdirs,
                    isLoading = false,
                )
            }

            val after = _uiState.value
            if (after.showingEmptyFolders) {
                openEmptyFolders()
            } else if (after.activeCategory != null) {
                openCategory(after.activeCategory)
            }
        }
    }

    fun detectCapabilitiesAndRefreshTools() {
        toolsJob?.cancel()
        toolsJob = viewModelScope.launch {
            _uiState.update { it.copy(isToolsRefreshing = true) }
            val caps = privilegedBackend.detectCapabilities()
            val disks = privilegedBackend.listExternalDisks()
            val dsu = if (caps.canManageDsu) {
                privilegedBackend.listDsuSlots().getOrDefault(emptyList())
            } else {
                emptyList()
            }
            val parts = if (caps.canDumpPartitions) {
                privilegedBackend.listDevicePartitions().getOrDefault(emptyList())
            } else {
                emptyList()
            }
            _uiState.update {
                it.copy(
                    capabilities = caps,
                    externalDisks = disks,
                    dsuSlots = dsu,
                    devicePartitions = parts,
                    isToolsRefreshing = false,
                )
            }
        }
    }

    fun refreshToolsData() {
        toolsJob?.cancel()
        toolsJob = viewModelScope.launch {
            _uiState.update { it.copy(isToolsRefreshing = true) }
            val caps = _uiState.value.capabilities
            val disks = privilegedBackend.listExternalDisks()
            val dsu = if (caps.canManageDsu) {
                privilegedBackend.listDsuSlots().getOrDefault(emptyList())
            } else {
                emptyList()
            }
            val parts = if (caps.canDumpPartitions) {
                privilegedBackend.listDevicePartitions().getOrDefault(emptyList())
            } else {
                emptyList()
            }
            _uiState.update {
                it.copy(
                    externalDisks = disks,
                    dsuSlots = dsu,
                    devicePartitions = parts,
                    isToolsRefreshing = false,
                )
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

    fun refreshPermission() {
        viewModelScope.launch {
            val hasAccess = withContext(Dispatchers.IO) { fileRepo.hasAllFilesAccess() }
            val previous = _uiState.value.hasAllFilesAccess
            _uiState.update { it.copy(hasAllFilesAccess = hasAccess) }
            if (hasAccess != previous || hasAccess) {
                refreshAll()
            }
        }
    }

    fun openVolume(volume: StorageVolumeItem) {
        searchJob?.cancel()
        _uiState.update {
            it.copy(
                activeVolume = volume,
                currentPath = volume.path,
                searchQuery = "",
                isSearching = false,
                searchResults = emptyList(),
                selectedPaths = emptySet(),
                needsAndroidDataSafAccess = false,
                isSafBackedDirectory = false,
                authorizedAndroidDataSubdirs = emptyList(),
            )
        }
        loadDirectory(volume.path)
    }

    fun openRootDirectory() {
        openVolume(rootVolumeItem())
    }

    fun navigateTo(path: String) {
        if (path.isBlank()) return
        searchJob?.cancel()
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
        val targetVolume = when {
            matchedStandard != null -> matchedStandard
            matchedMount != null -> mountedImageVolumeItem(matchedMount)
            else -> rootVolumeItem()
        }

        _uiState.update {
            it.copy(
                activeVolume = targetVolume,
                currentPath = cleanTarget,
                searchQuery = "",
                isSearching = false,
                searchResults = emptyList(),
                selectedPaths = emptySet(),
                needsAndroidDataSafAccess = false,
                isSafBackedDirectory = false,
                authorizedAndroidDataSubdirs = emptyList(),
            )
        }
        loadDirectory(cleanTarget)
    }

    fun navigateUp(): Boolean {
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

    private fun loadDirectory(dirPath: String) {
        if (dirPath.isBlank()) return
        directoryJob?.cancel()
        directoryJob = viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true) }
            val s = _uiState.value
            val outcome = listDirectoryOutcome(
                dirPath = dirPath,
                showHidden = s.showHidden,
                sortField = s.sortField,
                sortOrder = s.sortOrder,
                foldersFirst = s.foldersFirst,
            )
            _uiState.update {
                it.copy(
                    entries = outcome.items,
                    needsAndroidDataSafAccess = outcome.needsAndroidDataSafAccess,
                    isSafBackedDirectory = outcome.isSafBacked,
                    authorizedAndroidDataSubdirs = outcome.authorizedSubdirs,
                    isLoading = false,
                )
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

    // =========================================================================
    // Image Mounting, super.img, External Disks, FS Repair, DSU, Dumper
    // =========================================================================

    fun mountImageFile(path: String, readOnly: Boolean = true, onMountedNavigate: ((String) -> Unit)? = null) {
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    progress = OperationProgress(
                        label = appContext.getString(R.string.action_mount_image),
                        current = 0,
                        total = 1,
                        currentFileName = File(path).name,
                    ),
                )
            }
            val result = privilegedBackend.mountImageFile(path, readOnly = readOnly)
            _uiState.update { it.copy(progress = null) }
            result.onSuccess { mount ->
                emitMessage(appContext.getString(R.string.msg_image_mounted, mount.mountPoint))
                onMountedNavigate?.invoke(mount.mountPoint)
            }.onFailure { emitError(it) }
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
        viewModelScope.launch {
            val destDir = PrivilegedBackend.defaultDumpDirectory().apply { mkdirs() }
            val destFile = File(destDir, "${partition.name}.img")
            val label = appContext.getString(R.string.super_action_extract_img)
            _uiState.update {
                it.copy(
                    progress = OperationProgress(
                        label = label,
                        current = 0,
                        total = 100,
                        currentFileName = "${partition.name}.img",
                    ),
                )
            }
            val res = SuperImageEngine.extractLogicalPartition(
                superInfo = superInfo,
                partition = partition,
                destFile = destFile,
                backend = privilegedBackend,
            ) { written, total ->
                val pct = if (total > 0L) ((written * 100L) / total).toInt().coerceIn(0, 100) else 0
                _uiState.update {
                    it.copy(
                        progress = OperationProgress(
                            label = label,
                            current = pct,
                            total = 100,
                            currentFileName = "${partition.name}.img ($pct%)",
                        ),
                    )
                }
            }
            _uiState.update { it.copy(progress = null) }
            res.onSuccess { out ->
                emitMessage(appContext.getString(R.string.msg_super_extracted, out.absolutePath))
            }.onFailure { emitError(it) }
        }
    }

    fun mountSuperPartition(
        superInfo: SuperImageInfo,
        partition: LpPartitionInfo,
        onMountedNavigate: (String) -> Unit,
    ) {
        viewModelScope.launch {
            val label = appContext.getString(R.string.super_action_mount_browse)
            _uiState.update {
                it.copy(
                    progress = OperationProgress(
                        label = label,
                        current = 0,
                        total = 100,
                        currentFileName = partition.name,
                    ),
                )
            }
            val res = SuperImageEngine.mountLogicalPartition(
                context = appContext,
                superInfo = superInfo,
                partition = partition,
                backend = privilegedBackend,
            ) { written, total ->
                val pct = if (total > 0L) ((written * 100L) / total).toInt().coerceIn(0, 100) else 0
                _uiState.update {
                    it.copy(
                        progress = OperationProgress(
                            label = label,
                            current = pct,
                            total = 100,
                            currentFileName = "${partition.name} ($pct%)",
                        ),
                    )
                }
            }
            _uiState.update { it.copy(progress = null) }
            res.onSuccess { mount ->
                emitMessage(appContext.getString(R.string.msg_image_mounted, mount.mountPoint))
                onMountedNavigate(mount.mountPoint)
            }.onFailure { emitError(it) }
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

    fun mapDsuPartition(slot: String, name: String, enableVerity: Boolean, readOnly: Boolean) {
        viewModelScope.launch {
            privilegedBackend.mapDsuPartition(slot, name, enableVerity, readOnly)
                .onSuccess {
                    emitMessage(appContext.getString(R.string.msg_operation_done))
                    refreshToolsData()
                }
                .onFailure { emitError(it) }
        }
    }

    fun unmapDsuPartition(slot: String, name: String) {
        viewModelScope.launch {
            privilegedBackend.unmapDsuPartition(slot, name)
                .onSuccess {
                    emitMessage(appContext.getString(R.string.msg_operation_done))
                    refreshToolsData()
                }
                .onFailure { emitError(it) }
        }
    }

    fun mountDsuPartition(slot: String, name: String, fsType: String, readOnly: Boolean) {
        viewModelScope.launch {
            privilegedBackend.mountDsuPartition(slot, name, fsType, readOnly)
                .onSuccess { mnt ->
                    emitMessage(appContext.getString(R.string.msg_image_mounted, mnt))
                    refreshToolsData()
                }
                .onFailure { emitError(it) }
        }
    }

    fun unmountDsuPartition(slot: String, name: String, mountPath: String) {
        viewModelScope.launch {
            privilegedBackend.unmountDsuPartition(slot, name, mountPath)
                .onSuccess {
                    emitMessage(appContext.getString(R.string.msg_operation_done))
                    refreshToolsData()
                }
                .onFailure { emitError(it) }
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
        }
    }

    fun unmountDsuUserdataExternal(slot: String) {
        viewModelScope.launch {
            privilegedBackend.unmountDsuUserdataExternal(slot)
                .onSuccess {
                    emitMessage(appContext.getString(R.string.msg_operation_done))
                    refreshToolsData()
                    refreshAll()
                }
                .onFailure { emitError(it) }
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
        viewModelScope.launch {
            val outDir = PrivilegedBackend.defaultDumpDirectory().apply { mkdirs() }
            val outFile = File(outDir, "${part.name}.img")
            val label = appContext.getString(R.string.tools_dumper_dump_btn)
            _uiState.update {
                it.copy(
                    progress = OperationProgress(
                        label = label,
                        current = 0,
                        total = 100,
                        currentFileName = "${part.name}.img",
                    ),
                )
            }
            val res = privilegedBackend.dumpPartition(part, outFile) { written, total ->
                val pct = if (total > 0L) ((written * 100L) / total).toInt().coerceIn(0, 100) else 0
                _uiState.update {
                    it.copy(
                        progress = OperationProgress(
                            label = label,
                            current = pct,
                            total = 100,
                            currentFileName = "${part.name}.img ($pct%)",
                        ),
                    )
                }
            }
            _uiState.update { it.copy(progress = null) }
            res.onSuccess { f ->
                emitMessage(appContext.getString(R.string.msg_partition_dumped, f.absolutePath))
            }.onFailure { emitError(it) }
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
            delay(250L)
            val state = _uiState.value
            val root = state.currentPath.ifBlank {
                state.activeVolume?.path ?: state.volumes.firstOrNull()?.path ?: "/storage/emulated/0"
            }
            val results = withContext(Dispatchers.IO) {
                fileRepo.searchFiles(
                    rootPath = root,
                    query = q.trim(),
                    showHidden = state.showHidden,
                    maxResults = 250,
                )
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
        if (_uiState.value.sortField == field) return
        _uiState.update { it.copy(sortField = field) }
        loadDirectory(_uiState.value.currentPath)
    }

    fun setSortOrder(order: SortOrder) {
        if (_uiState.value.sortOrder == order) return
        _uiState.update { it.copy(sortOrder = order) }
        loadDirectory(_uiState.value.currentPath)
    }

    fun setViewMode(mode: ViewMode) {
        _uiState.update { it.copy(viewMode = mode) }
    }

    fun setShowHidden(show: Boolean) {
        if (_uiState.value.showHidden == show) return
        _uiState.update { it.copy(showHidden = show) }
        loadDirectory(_uiState.value.currentPath)
        val q = _uiState.value.searchQuery
        if (q.isNotBlank()) {
            setSearchQuery(q)
        }
    }

    fun setFoldersFirst(foldersFirst: Boolean) {
        if (_uiState.value.foldersFirst == foldersFirst) return
        _uiState.update { it.copy(foldersFirst = foldersFirst) }
        loadDirectory(_uiState.value.currentPath)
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
        viewModelScope.launch {
            val isMove = clip.op == ClipboardOp.MOVE
            val title = appContext.getString(if (isMove) R.string.action_move else R.string.action_copy)
            _uiState.update {
                it.copy(
                    progress = OperationProgress(
                        label = title,
                        current = 0,
                        total = clip.paths.size,
                        currentFileName = "",
                    ),
                )
            }
            val result = withContext(Dispatchers.IO) {
                fileRepo.copyOrMoveAll(
                    sourcePaths = clip.paths,
                    destDirPath = destDir,
                    op = clip.op,
                ) { progress ->
                    _uiState.update { it.copy(progress = progress) }
                }
            }
            _uiState.update { it.copy(progress = null, clipboard = null) }
            result.onSuccess {
                emitMessage(
                    appContext.getString(if (isMove) R.string.msg_moved else R.string.msg_copied),
                )
                refreshAfterMutation()
            }.onFailure { err ->
                emitError(err)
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
                val directPaths = ArrayList<String>()
                val safPaths = ArrayList<String>()
                for (path in paths) {
                    if (SafAccessHelper.isRestrictedAndroidDataPath(path) &&
                        !File(path).canWrite() &&
                        SafAccessHelper.findPersistedTreeForPath(appContext, path) != null
                    ) {
                        safPaths.add(path)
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
                if (safPaths.isNotEmpty()) {
                    for ((idx, path) in safPaths.withIndex()) {
                        _uiState.update {
                            it.copy(
                                progress = OperationProgress(
                                    label = appContext.getString(R.string.action_delete),
                                    current = directPaths.size + idx,
                                    total = paths.size,
                                    currentFileName = File(path).name,
                                ),
                            )
                        }
                        val tree = SafAccessHelper.findPersistedTreeForPath(appContext, path)
                        if (tree != null && SafAccessHelper.deleteSafItem(appContext, tree, path)) {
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

    fun compressItems(paths: List<String>, zipName: String) {
        if (paths.isEmpty()) return
        val trimmed = zipName.trim()
        if (trimmed.isEmpty()) return
        val lower = trimmed.lowercase()
        if (lower.endsWith(".tar.gz") || lower.endsWith(".tgz")) {
            compressItemsAsTarGz(paths, trimmed)
            return
        }
        val finalName = if (lower.endsWith(".zip")) trimmed else "$trimmed.zip"
        val destDir = _uiState.value.currentPath.ifBlank {
            File(paths.first()).parent ?: "/storage/emulated/0"
        }
        val destZipPath = File(destDir, finalName).absolutePath
        viewModelScope.launch {
            val label = appContext.getString(R.string.action_compress)
            _uiState.update {
                it.copy(
                    selectedPaths = emptySet(),
                    progress = OperationProgress(
                        label = label,
                        current = 0,
                        total = paths.size,
                        currentFileName = finalName,
                    ),
                )
            }
            val result = withContext(Dispatchers.IO) {
                ArchiveEngine.compressToZip(paths, destZipPath) { progress ->
                    _uiState.update { it.copy(progress = progress) }
                }
            }
            _uiState.update { it.copy(progress = null) }
            result.onSuccess {
                emitMessage(appContext.getString(R.string.msg_compressed))
                refreshAfterMutation()
            }.onFailure { err ->
                emitError(err)
            }
        }
    }

    fun compressItemsAsTarGz(paths: List<String>, archiveName: String) {
        if (paths.isEmpty()) return
        val trimmed = archiveName.trim()
        if (trimmed.isEmpty()) return
        val lower = trimmed.lowercase()
        val finalName = when {
            lower.endsWith(".tar.gz") || lower.endsWith(".tgz") -> trimmed
            lower.endsWith(".tar") -> "$trimmed.gz"
            else -> "$trimmed.tar.gz"
        }
        val destDir = _uiState.value.currentPath.ifBlank {
            File(paths.first()).parent ?: "/storage/emulated/0"
        }
        val destArchivePath = File(destDir, finalName).absolutePath
        viewModelScope.launch {
            val label = appContext.getString(R.string.action_compress)
            _uiState.update {
                it.copy(
                    selectedPaths = emptySet(),
                    progress = OperationProgress(
                        label = label,
                        current = 0,
                        total = paths.size,
                        currentFileName = finalName,
                    ),
                )
            }
            val result = withContext(Dispatchers.IO) {
                ArchiveEngine.compressToTarGz(paths, destArchivePath) { current, total, currentName ->
                    _uiState.update {
                        it.copy(
                            progress = OperationProgress(
                                label = label,
                                current = current,
                                total = total,
                                currentFileName = currentName,
                            ),
                        )
                    }
                }
            }
            _uiState.update { it.copy(progress = null) }
            result.onSuccess {
                emitMessage(appContext.getString(R.string.msg_compressed))
                refreshAfterMutation()
            }.onFailure { err ->
                emitError(err)
            }
        }
    }

    fun extractZip(item: FileItem) {
        extractArchive(item, singleEntryName = null)
    }

    fun extractArchive(item: FileItem, singleEntryName: String? = null) {
        val parentDir = File(item.path).parent ?: _uiState.value.currentPath
        if (parentDir.isBlank()) return
        val baseName = stripArchiveSuffix(item.name).ifBlank { "extracted" }
        val destDir = if (singleEntryName != null) {
            parentDir
        } else {
            uniqueDestinationDir(parentDir, baseName)
        }
        viewModelScope.launch {
            val label = appContext.getString(R.string.action_extract)
            _uiState.update {
                it.copy(
                    selectedPaths = emptySet(),
                    progress = OperationProgress(
                        label = label,
                        current = 0,
                        total = 1,
                        currentFileName = singleEntryName ?: item.name,
                    ),
                )
            }
            val result = withContext(Dispatchers.IO) {
                val readableArchivePath = resolveReadablePath(item.path)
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
                ArchiveEngine.extractArchive(
                    archivePath = readableArchivePath,
                    destDir = targetDestDir,
                    singleEntryName = singleEntryName,
                ) { current, total, currentName ->
                    _uiState.update {
                        it.copy(
                            progress = OperationProgress(
                                label = label,
                                current = current,
                                total = total,
                                currentFileName = currentName,
                            ),
                        )
                    }
                }
            }
            _uiState.update { it.copy(progress = null) }
            result.onSuccess {
                emitMessage(appContext.getString(R.string.msg_extracted))
                refreshAfterMutation()
            }.onFailure { err ->
                emitError(err)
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

    fun isBookmarked(path: String): Boolean = bookmarkStore.isBookmarked(path)

    fun openExternally(item: FileItem, chooser: Boolean = false) {
        viewModelScope.launch {
            val readablePath = resolveReadablePath(item.path)
            val result = fileRepo.openFileExternally(readablePath, chooser = chooser)
            if (result.isFailure) {
                emitMessage(appContext.getString(R.string.msg_no_app))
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
    fun isApkFile(item: FileItem): Boolean = FileRepository.isApkFile(item)

    fun isMountableDiskImage(item: FileItem): Boolean =
        !item.isDirectory && item.extension.lowercase(Locale.ROOT) in setOf("img", "iso")

    fun isImgFile(item: FileItem): Boolean =
        !item.isDirectory && item.extension.lowercase(Locale.ROOT) == "img"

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
        val state = _uiState.value
        if (state.currentPath.isNotBlank()) {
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
            val volumes = withContext(Dispatchers.IO) { volumeRepo.getStorageVolumes() }
            val breakdown = withContext(Dispatchers.IO) { volumeRepo.queryStorageBreakdown() }
            val recent = withContext(Dispatchers.IO) {
                volumeRepo.queryCategoryFiles(FileCategory.RECENT, limit = 24)
            }
            val bookmarks = withContext(Dispatchers.IO) { bookmarkStore.getBookmarks() }
            _uiState.update {
                it.copy(
                    volumes = volumes,
                    breakdown = breakdown,
                    recentFiles = recent,
                    bookmarks = bookmarks,
                )
            }
        }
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
