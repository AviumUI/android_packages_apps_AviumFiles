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

import android.Manifest
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.OpenableColumns
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.Crossfade
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.avium.files.R
import org.avium.files.data.ApkInspector
import org.avium.files.data.ClipboardOp
import org.avium.files.data.ErofsCompression
import org.avium.files.data.FileItem
import org.avium.files.data.FileRepository
import org.avium.files.data.FsRepairMode
import org.avium.files.data.SafAccessHelper
import org.avium.files.data.SuperImageEngine
import org.avium.files.data.ViewMode
import org.avium.files.ui.components.ArchivePasswordDialog
import org.avium.files.ui.components.BatchRenameDialog
import org.avium.files.ui.components.BuiltInOpenMode
import org.avium.files.ui.components.ChmodChownDialog
import org.avium.files.ui.components.CompressArchiveBottomSheet
import org.avium.files.ui.components.ConfirmDecompressOtaDialog
import org.avium.files.ui.components.ConfirmDeleteDialog
import org.avium.files.ui.components.CreateSymlinkDialog
import org.avium.files.ui.components.ExtractDestinationDialog
import org.avium.files.ui.components.FileItemMenuSheet
import org.avium.files.ui.components.FilePropertiesSheet
import org.avium.files.ui.components.FsRepairBottomSheet
import org.avium.files.ui.components.InstalledAppsBackupSheet
import org.avium.files.ui.components.KernelMountsSheet
import org.avium.files.ui.components.MountImageQuickBottomSheet
import org.avium.files.ui.components.OpenWithBottomSheet
import org.avium.files.ui.components.PasteConflictDialog
import org.avium.files.ui.components.RenameFileDialog
import org.avium.files.ui.components.SortAndViewSheet
import org.avium.files.ui.components.TaskProgressDetailSheet
import org.avium.files.ui.components.TaskProgressDockBanner
import org.avium.files.ui.components.TextInputDialog
import org.avium.files.ui.screens.BrowserScreen
import org.avium.files.ui.screens.CategoriesScreen
import org.avium.files.ui.screens.HomeScreen
import org.avium.files.ui.screens.ToolsScreen
import org.avium.files.ui.theme.AviumFilesTheme
import org.avium.files.ui.theme.ExpressiveShapes
import org.avium.files.ui.viewers.ApkInspectDialog
import org.avium.files.ui.viewers.AudioPlayerDialog
import org.avium.files.ui.viewers.ImageViewerDialog
import org.avium.files.ui.viewers.SuperImageViewerDialog
import org.avium.files.ui.viewers.TextEditorDialog
import java.io.File

private enum class FilesTab {
    HOME,
    FILES,
    CATEGORIES,
    TOOLS,
}

private sealed interface IncomingAction {
    data class OpenFolder(val path: String) : IncomingAction
    data class OpenFile(val item: FileItem, val isCachedContent: Boolean = false) : IncomingAction
}

private data class SuperViewerTarget(
    val sourcePath: String,
    val isLiveSuper: Boolean,
)

class FilesActivity : ComponentActivity() {

    private val viewModel: FilesViewModel by viewModels()
    private val pendingIntentAction = MutableStateFlow<IncomingAction?>(null)
    private var mediaReceiverRegistered = false
    private var mediaVolumeDebounceJob: Job? = null

    private var notifPermissionRequested = false
    private var pendingCustomExtractDirCallback: ((String) -> Unit)? = null

    private val postNotificationsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { _ -> }

    private val legacyStoragePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        viewModel.refreshPermission()
    }

    private val safTreeLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val treeUri = result.data?.data
            if (treeUri != null) {
                viewModel.onSafTreeGranted(treeUri)
            }
        }
    }

    private val customExtractDirLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { treeUri ->
        val callback = pendingCustomExtractDirCallback
        pendingCustomExtractDirCallback = null
        if (treeUri == null || callback == null) return@registerForActivityResult
        val resolved = SafAccessHelper.resolveContentFolderPath(this, treeUri)
        if (!resolved.isNullOrBlank()) {
            callback(resolved)
        } else {
            viewModel.emitUserMessage(getString(R.string.msg_saf_picker_unavailable))
        }
    }

    private val mediaVolumeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            mediaVolumeDebounceJob?.cancel()
            mediaVolumeDebounceJob = lifecycleScope.launch {
                delay(300L)
                viewModel.refreshAll()
                viewModel.refreshToolsData()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handleIncomingIntent(intent)

        setContent {
            AviumFilesTheme {
                FilesAppRoot(
                    viewModel = viewModel,
                    incomingActionFlow = pendingIntentAction,
                    onConsumeIncomingAction = { pendingIntentAction.value = null },
                    onRequestAllFilesAccess = ::openAllFilesAccessSettings,
                    onRequestSafTree = ::launchSafTreePicker,
                    onPickCustomExtractDir = ::launchCustomExtractDirPicker,
                    onOpenSystemFiles = ::openInSystemFilesApp,
                    onOpenUnknownSourcesSettings = ::openUnknownSourcesSettings,
                    onCopyPath = ::copyPathToClipboard,
                    onEnsureNotificationPermission = ::ensureNotificationPermissionIfNeeded,
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        if (!mediaReceiverRegistered) {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_MEDIA_MOUNTED)
                addAction(Intent.ACTION_MEDIA_UNMOUNTED)
                addAction(Intent.ACTION_MEDIA_REMOVED)
                addAction(Intent.ACTION_MEDIA_EJECT)
                addDataScheme("file")
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(mediaVolumeReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                registerReceiver(mediaVolumeReceiver, filter)
            }
            mediaReceiverRegistered = true
        }
    }

    override fun onStop() {
        super.onStop()
        mediaVolumeDebounceJob?.cancel()
        mediaVolumeDebounceJob = null
        if (mediaReceiverRegistered) {
            runCatching { unregisterReceiver(mediaVolumeReceiver) }
            mediaReceiverRegistered = false
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshPermission()
    }

    private fun openAllFilesAccessSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val packageUri = Uri.parse("package:$packageName")
            val appIntent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, packageUri)
            val fallbackIntent = Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
            runCatching { startActivity(appIntent) }
                .onFailure { runCatching { startActivity(fallbackIntent) } }
        } else {
            legacyStoragePermissionLauncher.launch(
                arrayOf(
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE,
                ),
            )
        }
    }

    private fun launchSafTreePicker(targetPath: String) {
        val intent = SafAccessHelper.buildOpenTreeIntent(targetPath)
        runCatching {
            safTreeLauncher.launch(intent)
        }.onFailure {
            viewModel.emitUserMessage(getString(R.string.msg_saf_picker_unavailable))
        }
    }

    private fun launchCustomExtractDirPicker(onPicked: (String) -> Unit) {
        pendingCustomExtractDirCallback = onPicked
        runCatching {
            customExtractDirLauncher.launch(null)
        }.onFailure {
            pendingCustomExtractDirCallback = null
            viewModel.emitUserMessage(getString(R.string.msg_saf_picker_unavailable))
        }
    }

    private fun openInSystemFilesApp(targetPath: String) {
        val intent = SafAccessHelper.buildOpenSystemFilesIntent(this, targetPath)
        if (intent == null) {
            viewModel.emitUserMessage(getString(R.string.msg_system_files_unavailable))
            return
        }
        runCatching {
            startActivity(intent)
        }.onFailure {
            viewModel.emitUserMessage(getString(R.string.msg_system_files_unavailable))
        }
    }

    private fun openUnknownSourcesSettings() {
        runCatching {
            startActivity(ApkInspector.buildUnknownSourcesIntent(this))
        }
    }

    private fun copyPathToClipboard(path: String) {
        val cm = getSystemService(ClipboardManager::class.java)
        cm?.setPrimaryClip(ClipData.newPlainText("path", path))
        viewModel.emitUserMessage(getString(R.string.msg_path_copied))
    }

    private fun ensureNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !notifPermissionRequested) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                notifPermissionRequested = true
                postNotificationsLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null || intent.action != Intent.ACTION_VIEW) return
        val uri = intent.data ?: return
        val mime = intent.type.orEmpty()

        lifecycleScope.launch(Dispatchers.IO) {
            if (uri.scheme == "content") {
                val resolvedContentFolder = SafAccessHelper.resolveContentFolderPath(this@FilesActivity, uri)
                if (!resolvedContentFolder.isNullOrBlank()) {
                    val folderFile = File(resolvedContentFolder)
                    if (folderFile.isDirectory || mime == "resource/folder") {
                        pendingIntentAction.value = IncomingAction.OpenFolder(resolvedContentFolder)
                        return@launch
                    }
                    if (folderFile.isFile) {
                        pendingIntentAction.value = IncomingAction.OpenFile(
                            item = fileToItem(folderFile, mime),
                            isCachedContent = false,
                        )
                        return@launch
                    }
                }
            }

            val directFile = resolveDirectFile(uri)
            if (directFile != null) {
                if (directFile.isDirectory || mime == "resource/folder") {
                    pendingIntentAction.value = IncomingAction.OpenFolder(directFile.absolutePath)
                    return@launch
                }
                if (directFile.isFile) {
                    pendingIntentAction.value = IncomingAction.OpenFile(
                        item = fileToItem(directFile, mime),
                        isCachedContent = false,
                    )
                    return@launch
                }
            }

            if (uri.scheme == "content") {
                val copied = copyContentUriToCache(uri)
                if (copied != null) {
                    pendingIntentAction.value = IncomingAction.OpenFile(
                        item = fileToItem(copied, mime),
                        isCachedContent = true,
                    )
                }
            }
        }
    }

    private fun resolveDirectFile(uri: Uri): File? {
        if (uri.scheme == "file") {
            return uri.path?.let { File(it) }
        }
        val path = uri.path ?: return null
        val candidate = File(path)
        if (candidate.exists()) return candidate
        return null
    }

    private fun copyContentUriToCache(uri: Uri): File? {
        return runCatching {
            var displayName = "archive.zip"
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val name = c.getString(0)
                    if (!name.isNullOrBlank()) displayName = name.substringAfterLast('/')
                }
            }
            val dir = File(cacheDir, "incoming_archives").apply { mkdirs() }
            val outFile = File(dir, displayName)
            contentResolver.openInputStream(uri)?.use { input ->
                outFile.outputStream().use { output -> input.copyTo(output) }
            }
            outFile
        }.getOrNull()
    }

    private fun fileToItem(file: File, mime: String): FileItem {
        val name = file.name
        val ext = name.substringAfterLast('.', "").lowercase()
        return FileItem(
            path = file.absolutePath,
            name = name,
            isDirectory = file.isDirectory,
            sizeBytes = if (file.isDirectory) 0L else file.length(),
            lastModifiedMillis = file.lastModified(),
            extension = ext,
            mimeType = mime,
            isHidden = name.startsWith("."),
            isSymlink = false,
            childCount = 0,
            permissions = "",
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FilesAppRoot(
    viewModel: FilesViewModel,
    incomingActionFlow: MutableStateFlow<IncomingAction?>,
    onConsumeIncomingAction: () -> Unit,
    onRequestAllFilesAccess: () -> Unit,
    onRequestSafTree: (String) -> Unit,
    onPickCustomExtractDir: ((String) -> Unit) -> Unit,
    onOpenSystemFiles: (String) -> Unit,
    onOpenUnknownSourcesSettings: () -> Unit,
    onCopyPath: (String) -> Unit,
    onEnsureNotificationPermission: () -> Unit,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val incomingAction by incomingActionFlow.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val coroutineScope = rememberCoroutineScope()

    var currentTab by rememberSaveable { mutableStateOf(FilesTab.HOME) }

    // Modal sheets, dialogs, and viewers state
    var menuItem by remember { mutableStateOf<FileItem?>(null) }
    var propertiesItem by remember { mutableStateOf<FileItem?>(null) }
    var permissionsTarget by remember { mutableStateOf<FileItem?>(null) }
    var showSortSheet by remember { mutableStateOf(false) }
    var showNewFolderDialog by remember { mutableStateOf(false) }
    var showNewFileDialog by remember { mutableStateOf(false) }
    var showCreateSymlinkDialog by remember { mutableStateOf(false) }
    var batchRenameTargets by remember { mutableStateOf<List<FileItem>?>(null) }
    var showAppBackupSheet by remember { mutableStateOf(false) }
    var showKernelMountsSheet by remember { mutableStateOf(false) }
    var renameTarget by remember { mutableStateOf<FileItem?>(null) }
    var compressTargetPaths by remember { mutableStateOf<List<String>?>(null) }
    var deleteTargets by remember { mutableStateOf<List<FileItem>?>(null) }
    var showJumpToPathDialog by remember { mutableStateOf(false) }
    var extractTargetItem by remember { mutableStateOf<FileItem?>(null) }
    var decompressOtaTarget by remember { mutableStateOf<FileItem?>(null) }
    var apkViewerItem by remember { mutableStateOf<FileItem?>(null) }
    var audioViewerState by remember { mutableStateOf<Pair<List<FileItem>, Int>?>(null) }
    var imageViewerState by remember { mutableStateOf<Pair<List<FileItem>, Int>?>(null) }
    var textEditorItem by remember { mutableStateOf<FileItem?>(null) }
    var superViewerTarget by remember { mutableStateOf<SuperViewerTarget?>(null) }
    var mountImageTarget by remember { mutableStateOf<FileItem?>(null) }
    var quickFsRepairTarget by remember { mutableStateOf<String?>(null) }
    var openWithTarget by remember { mutableStateOf<Pair<FileItem, Boolean>?>(null) }
    var showTaskDetailSheet by remember { mutableStateOf(false) }
    var showArchiveExtractConfirm by remember { mutableStateOf(false) }
    var showLocationPicker by remember { mutableStateOf(false) }
    var browserSearchExpanded by rememberSaveable { mutableStateOf(false) }
    var browserFabExpanded by remember { mutableStateOf(false) }
    var closeFabSignal by remember { mutableIntStateOf(0) }

    LaunchedEffect(state.progress == null) {
        if (state.progress == null) {
            showTaskDetailSheet = false
        }
    }

    LaunchedEffect(viewModel) {
        viewModel.events.collect { message ->
            snackbarHostState.showSnackbar(message)
        }
    }

    fun openRealFile(item: FileItem, contextList: List<FileItem>) {
        val isNumericDuplicateExt = item.extension.isNotEmpty() && item.extension.all { it.isDigit() }
        val needsRootStaging = !item.isDirectory &&
            !FilesViewModel.isArchiveVirtualPath(item.path) &&
            !File(item.path).canRead() &&
            state.capabilities.hasRoot

        when {
            item.isDirectory -> {
                currentTab = FilesTab.FILES
                viewModel.navigateTo(item.path)
            }

            isNumericDuplicateExt -> {
                // E.g. foo.apk.1 / foo.zip.1 from chat/browser downloads:
                // OpenWithBottomSheet sniffs magic bytes & highlights APK/Archive at the top!
                openWithTarget = item to true
            }

            viewModel.isImgFile(item) || viewModel.isMountableDiskImage(item) -> {
                mountImageTarget = item
            }

            viewModel.isApkFile(item) -> {
                if (needsRootStaging) {
                    coroutineScope.launch {
                        val resolved = viewModel.resolveReadablePath(item.path)
                        apkViewerItem = if (resolved != item.path) item.copy(path = resolved) else item
                    }
                } else {
                    apkViewerItem = item
                }
            }

            viewModel.isImageFile(item) -> {
                coroutineScope.launch {
                    val stagedPath = if (needsRootStaging) viewModel.resolveReadablePath(item.path) else item.path
                    val resolved = withContext(Dispatchers.Default) {
                        val siblingImages = contextList.filter { viewModel.isImageFile(it) }
                        val images = siblingImages.ifEmpty { listOf(item) }
                        val index = images.indexOfFirst { it.path == item.path }.coerceAtLeast(0)
                        val adjusted = if (stagedPath != item.path) {
                            images.mapIndexed { idx, img -> if (idx == index) img.copy(path = stagedPath) else img }
                        } else {
                            images
                        }
                        adjusted to index
                    }
                    imageViewerState = resolved
                }
            }

            viewModel.isAudioFile(item) -> {
                coroutineScope.launch {
                    val stagedPath = if (needsRootStaging) viewModel.resolveReadablePath(item.path) else item.path
                    val resolved = withContext(Dispatchers.Default) {
                        val siblingAudio = contextList.filter { viewModel.isAudioFile(it) }
                        val playlist = siblingAudio.ifEmpty { listOf(item) }
                        val index = playlist.indexOfFirst { it.path == item.path }.coerceAtLeast(0)
                        val adjusted = if (stagedPath != item.path) {
                            playlist.mapIndexed { idx, track -> if (idx == index) track.copy(path = stagedPath) else track }
                        } else {
                            playlist
                        }
                        adjusted to index
                    }
                    audioViewerState = resolved
                }
            }

            viewModel.isOtaOrBrotliFile(item) -> {
                decompressOtaTarget = item
            }

            viewModel.isSupportedArchive(item) -> {
                if (needsRootStaging) {
                    coroutineScope.launch {
                        val resolved = viewModel.resolveReadablePath(item.path)
                        val target = if (resolved != item.path) item.copy(path = resolved) else item
                        viewModel.enterArchive(
                            item = target,
                            parentDirOverride = File(item.path).parent,
                        ) { currentTab = FilesTab.FILES }
                    }
                } else {
                    viewModel.enterArchive(item) { currentTab = FilesTab.FILES }
                }
            }

            viewModel.isTextEditable(item) -> {
                textEditorItem = item
            }

            viewModel.isUnknownOrExtensionless(item) -> {
                openWithTarget = item to true
            }

            else -> {
                viewModel.openExternally(item)
            }
        }
    }

    LaunchedEffect(incomingAction) {
        when (val action = incomingAction) {
            is IncomingAction.OpenFolder -> {
                currentTab = FilesTab.FILES
                viewModel.navigateTo(action.path)
                onConsumeIncomingAction()
            }

            is IncomingAction.OpenFile -> {
                if (action.isCachedContent && viewModel.isSupportedArchive(action.item)) {
                    val downloadsDir = Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DOWNLOADS,
                    ).absolutePath
                    viewModel.enterArchive(
                        item = action.item,
                        parentDirOverride = downloadsDir,
                    ) { currentTab = FilesTab.FILES }
                } else {
                    openRealFile(action.item, listOf(action.item))
                }
                onConsumeIncomingAction()
            }

            null -> Unit
        }
    }

    val canHandleBack = browserFabExpanded ||
        state.selectedPaths.isNotEmpty() ||
        (currentTab == FilesTab.FILES && (state.searchQuery.isNotBlank() || browserSearchExpanded)) ||
        (currentTab == FilesTab.FILES && state.archiveSession != null) ||
        (currentTab == FilesTab.FILES && isInsideSubfolder(state)) ||
        currentTab != FilesTab.HOME

    BackHandler(enabled = canHandleBack) {
        when {
            browserFabExpanded -> {
                closeFabSignal++
                browserFabExpanded = false
            }
            state.selectedPaths.isNotEmpty() -> viewModel.clearSelection()
            currentTab == FilesTab.FILES && (state.searchQuery.isNotBlank() || browserSearchExpanded) -> {
                if (state.searchQuery.isNotBlank()) viewModel.setSearchQuery("")
                browserSearchExpanded = false
            }
            currentTab == FilesTab.FILES && viewModel.navigateUp() -> Unit
            currentTab != FilesTab.HOME -> {
                viewModel.clearSelection()
                currentTab = FilesTab.HOME
            }
        }
    }

    fun handleOpenItem(item: FileItem, contextList: List<FileItem>) {
        val archiveRef = FilesViewModel.parseArchiveVirtualPath(item.path)
        if (archiveRef != null) {
            val (archivePath, innerPath) = archiveRef
            if (item.isDirectory) {
                viewModel.navigateArchiveInner(innerPath)
            } else {
                viewModel.extractSingleArchiveEntryToCache(archivePath, innerPath) { extractedFile ->
                    val realItem = FileItem(
                        path = extractedFile.absolutePath,
                        name = item.name,
                        isDirectory = false,
                        sizeBytes = extractedFile.length(),
                        lastModifiedMillis = extractedFile.lastModified(),
                        extension = FileRepository.getExtension(item.name),
                        mimeType = FileRepository.resolveMimeType(item.name, false),
                        isHidden = item.isHidden,
                        canRead = true,
                        canWrite = false,
                    )
                    openRealFile(realItem, listOf(realItem))
                }
            }
            return
        }
        openRealFile(item, contextList)
    }

    val isCurrentBookmarked = remember(state.bookmarks, state.currentPath) {
        state.bookmarks.any { it.path == state.currentPath }
    }

    val toggleBrowserViewMode: () -> Unit = {
        val next = if (state.viewMode == ViewMode.LIST) {
            ViewMode.GRID
        } else {
            ViewMode.LIST
        }
        viewModel.setViewMode(next)
    }

    val toggleCurrentFolderBookmark: () -> Unit = {
        val currentPath = state.currentPath
        if (currentPath.isNotBlank()) {
            val label = if (currentPath == state.activeVolume?.path) {
                state.activeVolume?.label ?: File(currentPath).name
            } else {
                File(currentPath).name.ifBlank { currentPath }
            }
            viewModel.toggleBookmark(currentPath, label)
        }
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        topBar = {
            val isBrowserNormal = currentTab == FilesTab.FILES && state.selectedPaths.isEmpty()
            TopAppBar(
                title = {
                    if (isBrowserNormal) {
                        val locationLabel = state.archiveSession?.archiveName
                            ?: state.activeVolume?.label
                            ?: stringResource(R.string.nav_files)
                        Surface(
                            onClick = { showLocationPicker = true },
                            shape = ExpressiveShapes.PillShape,
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Icon(
                                    painter = painterResource(
                                        if (state.archiveSession != null) {
                                            R.drawable.ic_archive
                                        } else {
                                            R.drawable.ic_storage
                                        },
                                    ),
                                    contentDescription = stringResource(R.string.location_picker_title),
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(18.dp),
                                )
                                Text(
                                    text = locationLabel,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                Icon(
                                    painter = painterResource(R.drawable.ic_chevron_right),
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier
                                        .size(16.dp)
                                        .rotate(90f),
                                )
                            }
                        }
                    } else {
                        val titleText = when {
                            state.selectedPaths.isNotEmpty() ->
                                stringResource(R.string.selected_count, state.selectedPaths.size)
                            currentTab == FilesTab.HOME -> stringResource(R.string.app_name)
                            currentTab == FilesTab.CATEGORIES -> stringResource(R.string.nav_categories)
                            else -> stringResource(R.string.nav_tools)
                        }
                        Text(
                            text = titleText,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                },
                navigationIcon = {
                    if (state.selectedPaths.isNotEmpty()) {
                        IconButton(onClick = { viewModel.clearSelection() }) {
                            Icon(
                                painter = painterResource(R.drawable.ic_close),
                                contentDescription = stringResource(R.string.action_clear),
                            )
                        }
                    } else if (currentTab == FilesTab.FILES && (state.archiveSession != null || isInsideSubfolder(state))) {
                        IconButton(onClick = { viewModel.navigateUp() }) {
                            Icon(
                                painter = painterResource(R.drawable.ic_arrow_back),
                                contentDescription = stringResource(R.string.action_close),
                            )
                        }
                    }
                },
                actions = {
                    if (isBrowserNormal) {
                        val searchActive = browserSearchExpanded || state.searchQuery.isNotEmpty()
                        IconButton(
                            onClick = {
                                if (searchActive) {
                                    if (state.searchQuery.isNotEmpty()) {
                                        viewModel.setSearchQuery("")
                                    }
                                    browserSearchExpanded = false
                                } else {
                                    browserSearchExpanded = true
                                }
                            },
                            modifier = Modifier.size(40.dp),
                        ) {
                            Icon(
                                painter = painterResource(
                                    if (searchActive) R.drawable.ic_close else R.drawable.ic_search,
                                ),
                                contentDescription = stringResource(
                                    if (searchActive) R.string.action_close else R.string.search_hint,
                                ),
                                tint = if (searchActive) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                        }
                        IconButton(
                            onClick = { showSortSheet = true },
                            modifier = Modifier.size(40.dp),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_sort),
                                contentDescription = stringResource(R.string.sort_by),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        IconButton(
                            onClick = toggleBrowserViewMode,
                            modifier = Modifier.size(40.dp),
                        ) {
                            Icon(
                                painter = painterResource(
                                    if (state.viewMode == ViewMode.LIST) {
                                        R.drawable.ic_grid_view
                                    } else {
                                        R.drawable.ic_list_view
                                    },
                                ),
                                contentDescription = stringResource(
                                    if (state.viewMode == ViewMode.LIST) {
                                        R.string.view_grid
                                    } else {
                                        R.string.view_list
                                    },
                                ),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (state.archiveSession == null) {
                            IconButton(
                                onClick = toggleCurrentFolderBookmark,
                                modifier = Modifier.size(40.dp),
                            ) {
                                Icon(
                                    painter = painterResource(
                                        if (isCurrentBookmarked) {
                                            R.drawable.ic_bookmark_filled
                                        } else {
                                            R.drawable.ic_bookmark
                                        },
                                    ),
                                    contentDescription = stringResource(
                                        if (isCurrentBookmarked) {
                                            R.string.action_unbookmark
                                        } else {
                                            R.string.action_bookmark
                                        },
                                    ),
                                    tint = if (isCurrentBookmarked) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                )
                            }
                        }
                    } else {
                        IconButton(
                            onClick = {
                                if (currentTab == FilesTab.TOOLS) {
                                    viewModel.detectCapabilitiesAndRefreshTools()
                                } else {
                                    viewModel.refreshAll()
                                }
                            },
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_refresh),
                                contentDescription = stringResource(R.string.action_refresh),
                            )
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                    scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                ),
            )
        },
        bottomBar = {
            Column {
                TaskProgressDockBanner(
                    progress = state.progress,
                    onExpand = { showTaskDetailSheet = true },
                    onCancel = { viewModel.cancelActiveTask() },
                )
                NavigationBar(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                ) {
                NavigationBarItem(
                    selected = currentTab == FilesTab.HOME,
                    onClick = {
                        viewModel.clearSelection()
                        currentTab = FilesTab.HOME
                    },
                    icon = {
                        Icon(
                            painter = painterResource(R.drawable.ic_home),
                            contentDescription = stringResource(R.string.nav_home),
                            modifier = Modifier.size(24.dp),
                        )
                    },
                    label = { Text(stringResource(R.string.nav_home)) },
                )
                NavigationBarItem(
                    selected = currentTab == FilesTab.FILES,
                    onClick = {
                        viewModel.clearSelection()
                        currentTab = FilesTab.FILES
                    },
                    icon = {
                        Icon(
                            painter = painterResource(R.drawable.ic_folder),
                            contentDescription = stringResource(R.string.nav_files),
                            modifier = Modifier.size(24.dp),
                        )
                    },
                    label = { Text(stringResource(R.string.nav_files)) },
                )
                NavigationBarItem(
                    selected = currentTab == FilesTab.CATEGORIES,
                    onClick = {
                        viewModel.clearSelection()
                        currentTab = FilesTab.CATEGORIES
                    },
                    icon = {
                        Icon(
                            painter = painterResource(R.drawable.ic_category),
                            contentDescription = stringResource(R.string.nav_categories),
                            modifier = Modifier.size(24.dp),
                        )
                    },
                    label = { Text(stringResource(R.string.nav_categories)) },
                )
                NavigationBarItem(
                    selected = currentTab == FilesTab.TOOLS,
                    onClick = {
                        viewModel.clearSelection()
                        currentTab = FilesTab.TOOLS
                        viewModel.ensureToolsLoaded(force = false)
                    },
                    icon = {
                        Icon(
                            painter = painterResource(R.drawable.ic_build),
                            contentDescription = stringResource(R.string.nav_tools),
                            modifier = Modifier.size(24.dp),
                        )
                    },
                    label = { Text(stringResource(R.string.nav_tools)) },
                )
                }
            }
        },
        snackbarHost = {
            val snackbarBottomPadding = when {
                state.selectedPaths.isNotEmpty() -> 88.dp
                currentTab == FilesTab.FILES && state.clipboard != null -> 88.dp
                currentTab == FilesTab.FILES && state.archiveSession == null -> 76.dp
                else -> 0.dp
            }
            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier.padding(bottom = snackbarBottomPadding),
            )
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            Crossfade(
                targetState = currentTab,
                label = "mainTab",
            ) { tab ->
                when (tab) {
                    FilesTab.HOME -> {
                        HomeScreen(
                            state = state,
                            onRefresh = { viewModel.refreshAll() },
                            onRequestAllFilesAccess = onRequestAllFilesAccess,
                            onOpenVolume = { vol ->
                                viewModel.openVolume(vol)
                                currentTab = FilesTab.FILES
                            },
                            onOpenRootDirectory = {
                                viewModel.openRootDirectory()
                                currentTab = FilesTab.FILES
                            },
                            onOpenCategory = { cat ->
                                viewModel.openCategory(cat)
                                currentTab = FilesTab.CATEGORIES
                            },
                            onOpenBookmark = { bookmark ->
                                viewModel.navigateTo(bookmark.path)
                                currentTab = FilesTab.FILES
                            },
                            onOpenFile = { item, list -> handleOpenItem(item, list) },
                            onFileMoreClick = { item -> menuItem = item },
                            onGlobalSearch = { query ->
                                currentTab = FilesTab.FILES
                                browserSearchExpanded = true
                                viewModel.globalSearch(query)
                            },
                            onRemoveBookmark = { path -> viewModel.removeBookmark(path) },
                            onOpenAppBackup = { showAppBackupSheet = true },
                            onOpenKernelMounts = { showKernelMountsSheet = true },
                        )
                    }

                    FilesTab.FILES -> {
                        BrowserScreen(
                            state = state,
                            isCurrentFolderBookmarked = isCurrentBookmarked,
                            onRefresh = { viewModel.refreshAll() },
                            onSelectVolume = { vol -> viewModel.openVolume(vol) },
                            onNavigateTo = { path -> viewModel.navigateTo(path) },
                            onSearchQueryChange = { q -> viewModel.setSearchQuery(q) },
                            onOpenSortSheet = { showSortSheet = true },
                            onToggleViewMode = toggleBrowserViewMode,
                            onToggleCurrentBookmark = toggleCurrentFolderBookmark,
                            onOpenItem = { item, list -> handleOpenItem(item, list) },
                            onToggleSelection = { path -> viewModel.toggleSelection(path) },
                            onSelectAll = { paths -> viewModel.selectAll(paths) },
                            onClearSelection = { viewModel.clearSelection() },
                            onMoreClick = { item -> menuItem = item },
                            onCopySelected = { paths -> viewModel.stageClipboard(paths, ClipboardOp.COPY) },
                            onMoveSelected = { paths -> viewModel.stageClipboard(paths, ClipboardOp.MOVE) },
                            onCompressSelected = { paths -> compressTargetPaths = paths },
                            onExtractSelected = { archive -> extractTargetItem = archive },
                            onShareSelected = { items -> viewModel.shareItems(items) },
                            onDeleteSelected = { items -> deleteTargets = items },
                            onPasteClipboard = { viewModel.pasteClipboard() },
                            onCancelClipboard = { viewModel.clearClipboard() },
                            onRequestNewFolder = { showNewFolderDialog = true },
                            onRequestNewFile = { showNewFileDialog = true },
                            onRequestSafTree = onRequestSafTree,
                            onOpenSystemFiles = onOpenSystemFiles,
                            loadInstalledApps = { viewModel.listInstalledPackagesForAndroidData() },
                            onRequestJumpToPath = { showJumpToPathDialog = true },
                            onNavigateArchiveInner = { inner -> viewModel.navigateArchiveInner(inner) },
                            onExitArchiveTo = { realPath -> viewModel.exitArchive(realPath) },
                            onExtractArchiveAll = { showArchiveExtractConfirm = true },
                            onExtractArchiveSelected = {
                                onEnsureNotificationPermission()
                                viewModel.extractArchiveSelection(intoSubfolder = false)
                            },
                            showLocationPicker = showLocationPicker,
                            onShowLocationPickerChange = { showLocationPicker = it },
                            searchExpanded = browserSearchExpanded,
                            onSearchExpandedChange = { browserSearchExpanded = it },
                            onRefreshLocations = { viewModel.ensureToolsLoaded(force = false) },
                            dsuSlots = state.dsuSlots,
                            savedListScrollPositions = viewModel.savedListScrollPositions,
                            savedGridScrollPositions = viewModel.savedGridScrollPositions,
                            onChangeArchiveCharset = { charset -> viewModel.changeArchiveCharset(charset) },
                            onRemoveBookmark = { path -> viewModel.removeBookmark(path) },
                            onBatchRename = { items -> batchRenameTargets = items },
                            onInvertSelection = { viewModel.invertSelection() },
                            onCreateSymlink = { showCreateSymlinkDialog = true },
                            onFabExpandedChange = { browserFabExpanded = it },
                            externalCloseFabSignal = closeFabSignal,
                        )
                    }

                    FilesTab.CATEGORIES -> {
                        CategoriesScreen(
                            state = state,
                            onSelectCategory = { cat -> viewModel.openCategory(cat) },
                            onSelectEmptyFolders = { viewModel.openEmptyFolders() },
                            onRefresh = {
                                if (state.showingEmptyFolders) {
                                    viewModel.openEmptyFolders()
                                } else {
                                    state.activeCategory?.let { viewModel.openCategory(it) }
                                        ?: viewModel.refreshAll()
                                }
                            },
                            onToggleViewMode = {
                                val next = if (state.viewMode == ViewMode.LIST) {
                                    ViewMode.GRID
                                } else {
                                    ViewMode.LIST
                                }
                                viewModel.setViewMode(next)
                            },
                            onOpenItem = { item, list -> handleOpenItem(item, list) },
                            onToggleSelection = { path -> viewModel.toggleSelection(path) },
                            onSelectAll = { paths -> viewModel.selectAll(paths) },
                            onClearSelection = { viewModel.clearSelection() },
                            onMoreClick = { item -> menuItem = item },
                            onCopySelected = { paths ->
                                viewModel.stageClipboard(paths, ClipboardOp.COPY)
                                currentTab = FilesTab.FILES
                            },
                            onMoveSelected = { paths ->
                                viewModel.stageClipboard(paths, ClipboardOp.MOVE)
                                currentTab = FilesTab.FILES
                            },
                            onCompressSelected = { paths -> compressTargetPaths = paths },
                            onExtractSelected = { archive -> extractTargetItem = archive },
                            onShareSelected = { items -> viewModel.shareItems(items) },
                            onDeleteSelected = { items -> deleteTargets = items },
                            onCleanAllEmptyFolders = { folders -> deleteTargets = folders },
                            onOpenSortSheet = { showSortSheet = true },
                        )
                    }

                    FilesTab.TOOLS -> {
                        ToolsScreen(
                            state = state,
                            onRefreshTools = { viewModel.refreshToolsData() },
                            onRedetectCapabilities = { viewModel.detectCapabilitiesAndRefreshTools() },
                            onStartBlockdAsRoot = { viewModel.startBlockdAsRoot() },
                            onOpenRootDirectory = {
                                viewModel.openRootDirectory()
                                currentTab = FilesTab.FILES
                            },
                            onBrowsePath = { path ->
                                viewModel.navigateTo(path)
                                currentTab = FilesTab.FILES
                            },
                            onMountImagePath = { path, ro ->
                                viewModel.mountImageFile(
                                    path = path,
                                    readOnly = ro,
                                    onSparseSuperDetected = { superPath ->
                                        superViewerTarget = SuperViewerTarget(superPath, isLiveSuper = false)
                                    },
                                ) { mnt ->
                                    viewModel.navigateTo(mnt)
                                    currentTab = FilesTab.FILES
                                }
                            },
                            onUnmountImage = { viewModel.unmountImage(it) },
                            onInspectLiveSuper = {
                                superViewerTarget = SuperViewerTarget(
                                    sourcePath = SuperImageEngine.LIVE_SUPER_BLOCK_DEV,
                                    isLiveSuper = true,
                                )
                            },
                            onMountExternalVolume = { viewModel.mountExternalVolume(it) },
                            onUnmountExternalVolume = { viewModel.unmountExternalVolume(it) },
                            onFormatExternalVolume = { viewModel.formatExternalVolume(it) },
                            onPartitionPublic = { viewModel.partitionPublic(it) },
                            onPartitionPrivate = { viewModel.partitionPrivate(it) },
                            onPartitionMixed = { id, ratio -> viewModel.partitionMixed(id, ratio) },
                            onReadPartitionTable = { viewModel.readPartitionTable(it) },
                            onCreateExternalPartition = { dev, sz, code ->
                                viewModel.createExternalPartition(dev, sz, code)
                            },
                            onDeleteExternalPartition = { dev, num ->
                                viewModel.deleteExternalPartition(dev, num)
                            },
                            onZapAndInitGpt = { viewModel.zapAndInitGpt(it) },
                            onRunFsRepair = { target, fs, mode -> viewModel.runFsRepair(target, fs, mode) },
                            onClearFsRepairResult = { viewModel.clearFsRepairResult() },
                            onConvertSimgToRaw = { srcPath, onConverted ->
                                onEnsureNotificationPermission()
                                viewModel.convertSparseImageToRaw(srcPath, onConverted)
                            },
                            onMapDsuPartition = { slot, name, verity, ro ->
                                viewModel.mapDsuPartition(slot, name, verity, ro)
                            },
                            onUnmapDsuPartition = { slot, name -> viewModel.unmapDsuPartition(slot, name) },
                            onMountDsuPartition = { slot, name, fs, ro ->
                                viewModel.mountDsuPartition(slot, name, fs, ro)
                            },
                            onUnmountDsuPartition = { slot, name, path ->
                                viewModel.unmountDsuPartition(slot, name, path)
                            },
                            onMountDsuUserdataExternal = { slot, uid, secret, ro, fromDialog ->
                                viewModel.mountDsuUserdataExternal(slot, uid, secret, ro, fromDialog)
                            },
                            onUnmountDsuUserdataExternal = { viewModel.unmountDsuUserdataExternal(it) },
                            onDismissDsuFbePrompt = { viewModel.dismissDsuFbePrompt() },
                            onRefreshPartitions = { viewModel.refreshDevicePartitions() },
                            onDumpPartition = { viewModel.dumpPartition(it) },
                            onRestartRootDaemon = { viewModel.restartRootDaemon() },
                            onStopRootDaemon = { viewModel.stopRootDaemon() },
                            onOpenKernelMounts = { showKernelMountsSheet = true },
                            onOpenAppBackup = { showAppBackupSheet = true },
                            onFormatExternalPartition = { dev, fs, label ->
                                onEnsureNotificationPermission()
                                viewModel.formatExternalPartition(dev, fs, label)
                            },
                            onUnmountTarget = { mp -> viewModel.unmountTargetPath(mp) },
                        )
                    }
                }
            }
        }
    }

    // ---- Modal Sheets ----

    if (showSortSheet) {
        SortAndViewSheet(
            sortField = state.sortField,
            sortOrder = state.sortOrder,
            viewMode = state.viewMode,
            showHidden = state.showHidden,
            foldersFirst = state.foldersFirst,
            onSortField = { viewModel.setSortField(it) },
            onSortOrder = { viewModel.setSortOrder(it) },
            onViewMode = { viewModel.setViewMode(it) },
            onShowHidden = { viewModel.setShowHidden(it) },
            onFoldersFirst = { viewModel.setFoldersFirst(it) },
            onDismiss = { showSortSheet = false },
        )
    }

    menuItem?.let { item ->
        val contextList = when (currentTab) {
            FilesTab.HOME -> state.recentFiles
            FilesTab.FILES -> if (state.searchQuery.isNotBlank()) state.searchResults else state.entries
            FilesTab.CATEGORIES -> state.categoryEntries
            FilesTab.TOOLS -> emptyList()
        }
        val archiveEntryRef = FilesViewModel.parseArchiveVirtualPath(item.path)
        val isArchiveEntry = archiveEntryRef != null
        val canMount = !isArchiveEntry && state.capabilities.canMountImages && viewModel.isMountableDiskImage(item)
        val canSuper = !isArchiveEntry && viewModel.isImgFile(item)
        val canRepair = !isArchiveEntry && state.capabilities.canRepairFilesystems && viewModel.isImgFile(item)
        FileItemMenuSheet(
            item = item,
            isBookmarked = state.bookmarks.any { it.path == item.path },
            isZip = !isArchiveEntry && viewModel.isSupportedArchive(item),
            isText = viewModel.isTextEditable(item),
            canMountImage = canMount,
            canInspectSuper = canSuper,
            canFsRepair = canRepair,
            isArchiveEntry = isArchiveEntry,
            onOpen = {
                menuItem = null
                handleOpenItem(item, contextList)
            },
            onOpenWith = {
                menuItem = null
                if (archiveEntryRef != null) {
                    val (archPath, innerPath) = archiveEntryRef
                    viewModel.extractSingleArchiveEntryToCache(archPath, innerPath) { extracted ->
                        val realItem = FileItem(
                            path = extracted.absolutePath,
                            name = item.name,
                            isDirectory = false,
                            sizeBytes = extracted.length(),
                            lastModifiedMillis = extracted.lastModified(),
                            extension = FileRepository.getExtension(item.name),
                            mimeType = FileRepository.resolveMimeType(item.name, false),
                            isHidden = item.isHidden,
                            canRead = true,
                            canWrite = false,
                        )
                        openWithTarget = realItem to false
                    }
                } else {
                    openWithTarget = item to viewModel.isUnknownOrExtensionless(item)
                }
            },
            onOpenAsArchive = {
                menuItem = null
                viewModel.enterArchive(item) { currentTab = FilesTab.FILES }
            },
            onMountImage = {
                menuItem = null
                viewModel.mountImageFile(
                    path = item.path,
                    readOnly = true,
                    onSparseSuperDetected = { superPath ->
                        superViewerTarget = SuperViewerTarget(superPath, isLiveSuper = false)
                    },
                ) { mnt ->
                    viewModel.navigateTo(mnt)
                    currentTab = FilesTab.FILES
                }
            },
            onInspectSuper = {
                menuItem = null
                superViewerTarget = SuperViewerTarget(item.path, isLiveSuper = false)
            },
            onFsRepair = {
                menuItem = null
                quickFsRepairTarget = item.path
            },
            onRename = {
                menuItem = null
                renameTarget = item
            },
            onCopy = {
                menuItem = null
                viewModel.stageClipboard(listOf(item.path), ClipboardOp.COPY)
                if (currentTab != FilesTab.FILES) currentTab = FilesTab.FILES
            },
            onMove = {
                menuItem = null
                viewModel.stageClipboard(listOf(item.path), ClipboardOp.MOVE)
                if (currentTab != FilesTab.FILES) currentTab = FilesTab.FILES
            },
            onShare = {
                menuItem = null
                viewModel.shareItems(listOf(item))
            },
            onCompress = {
                menuItem = null
                compressTargetPaths = listOf(item.path)
            },
            onExtract = {
                menuItem = null
                if (archiveEntryRef != null) {
                    onEnsureNotificationPermission()
                    viewModel.extractArchiveSelection(
                        intoSubfolder = false,
                        explicitInnerPaths = setOf(archiveEntryRef.second),
                    )
                } else if (viewModel.isOtaOrBrotliFile(item)) {
                    onEnsureNotificationPermission()
                    viewModel.decompressOtaOrBrotli(item)
                } else {
                    extractTargetItem = item
                }
            },
            onToggleBookmark = {
                menuItem = null
                viewModel.toggleBookmark(item.path, item.name)
            },
            onCopyPath = {
                menuItem = null
                onCopyPath(archiveEntryRef?.second ?: item.path)
            },
            onProperties = {
                menuItem = null
                propertiesItem = item
            },
            onDelete = {
                menuItem = null
                deleteTargets = listOf(item)
            },
            onShowInFolder = if (!isArchiveEntry && (currentTab != FilesTab.FILES || state.searchQuery.isNotBlank())) {
                {
                    menuItem = null
                    val parent = File(item.path).parent
                    if (!parent.isNullOrBlank()) {
                        browserSearchExpanded = false
                        currentTab = FilesTab.FILES
                        viewModel.navigateTo(parent)
                    }
                }
            } else {
                null
            },
            onPermissions = if (!isArchiveEntry) {
                {
                    menuItem = null
                    permissionsTarget = item
                }
            } else {
                null
            },
            onDismiss = { menuItem = null },
        )
    }

    propertiesItem?.let { item ->
        val isArchiveVirtual = FilesViewModel.isArchiveVirtualPath(item.path)
        FilePropertiesSheet(
            item = item,
            computeDirSize = viewModel::computeDirectorySize,
            computeHashes = viewModel::computeHashes,
            computeChecksumsMap = { target -> viewModel.computeChecksumsMap(target) },
            loadSelinuxContext = { p -> viewModel.getSelinuxContext(p) },
            onOpenPermissions = if (!isArchiveVirtual) {
                {
                    propertiesItem = null
                    permissionsTarget = item
                }
            } else {
                null
            },
            onDismiss = { propertiesItem = null },
        )
    }

    // ---- Dialogs ----

    if (showNewFolderDialog) {
        TextInputDialog(
            title = stringResource(R.string.dialog_new_folder_title),
            label = stringResource(R.string.dialog_name_hint),
            initialValue = "",
            confirmText = stringResource(R.string.action_create),
            onConfirm = { name ->
                showNewFolderDialog = false
                viewModel.createFolder(name)
            },
            onDismiss = { showNewFolderDialog = false },
        )
    }

    if (showNewFileDialog) {
        TextInputDialog(
            title = stringResource(R.string.dialog_new_file_title),
            label = stringResource(R.string.dialog_name_hint),
            initialValue = "",
            confirmText = stringResource(R.string.action_create),
            onConfirm = { name ->
                showNewFileDialog = false
                viewModel.createFile(name)
            },
            onDismiss = { showNewFileDialog = false },
        )
    }

    renameTarget?.let { item ->
        RenameFileDialog(
            item = item,
            onConfirm = { newName ->
                renameTarget = null
                viewModel.renameItem(item, newName)
            },
            onDismiss = { renameTarget = null },
        )
    }

    compressTargetPaths?.let { paths ->
        val singleFile = if (paths.size == 1) File(paths.first()) else null
        val singleItem = if (paths.size == 1) {
            val targetPath = paths.first()
            state.entries.firstOrNull { it.path == targetPath }
                ?: state.categoryEntries.firstOrNull { it.path == targetPath }
                ?: state.recentFiles.firstOrNull { it.path == targetPath }
        } else {
            null
        }
        val singleSourceIsDir = singleItem?.isDirectory ?: (singleFile?.isDirectory == true)
        val singleSourceIsFile = singleFile != null && !singleSourceIsDir
        val singleSourceFullName = singleItem?.name ?: singleFile?.name.orEmpty()
        val singleExt = FileRepository.getExtension(singleSourceFullName)
        val singleSourceIsImage = singleSourceIsFile && singleExt in setOf("img", "simg", "raw")
        val defaultName = if (paths.size == 1) {
            val f = File(paths.first())
            if (singleSourceIsDir) f.name else f.nameWithoutExtension.ifBlank { f.name }
        } else {
            "Archive"
        }
        var supportedErofsAlgorithms by remember(paths) { mutableStateOf<Set<ErofsCompression>?>(null) }
        var sourceDirEstimateBytes by remember(paths, singleSourceIsDir) { mutableStateOf(-1L) }
        LaunchedEffect(paths, singleSourceIsDir) {
            if (singleSourceIsDir && paths.size == 1) {
                supportedErofsAlgorithms = viewModel.probeErofsAlgorithms()
                sourceDirEstimateBytes = viewModel.estimateDirectorySize(paths.first())
            }
        }
        CompressArchiveBottomSheet(
            itemCount = paths.size,
            defaultBaseName = defaultName,
            singleSourceIsDir = singleSourceIsDir,
            singleSourceIsImage = singleSourceIsImage,
            singleSourceIsFile = singleSourceIsFile,
            singleSourceFullName = singleSourceFullName,
            supportedErofsAlgorithms = supportedErofsAlgorithms,
            sourceDirEstimateBytes = sourceDirEstimateBytes,
            onConfirmRequest = { req ->
                compressTargetPaths = null
                onEnsureNotificationPermission()
                viewModel.executeCompressRequest(
                    paths = paths,
                    request = req,
                    fromNonBrowserTab = currentTab != FilesTab.FILES,
                )
            },
            onDismiss = { compressTargetPaths = null },
        )
    }

    deleteTargets?.let { targets ->
        ConfirmDeleteDialog(
            count = targets.size,
            firstName = targets.firstOrNull()?.name,
            onConfirm = {
                deleteTargets = null
                viewModel.deleteItems(targets.map { it.path })
            },
            onDismiss = { deleteTargets = null },
        )
    }

    if (showJumpToPathDialog) {
        TextInputDialog(
            title = stringResource(R.string.dialog_go_to_path_title),
            label = stringResource(R.string.dialog_go_to_path_hint),
            initialValue = state.currentPath.ifBlank { "/storage/emulated/0" },
            confirmText = stringResource(R.string.action_confirm),
            allowSlash = true,
            onConfirm = { targetPath ->
                showJumpToPathDialog = false
                viewModel.navigateTo(targetPath)
            },
            onDismiss = { showJumpToPathDialog = false },
        )
    }

    extractTargetItem?.let { item ->
        ExtractDestinationDialog(
            item = item,
            subfolderName = viewModel.suggestedExtractSubfolderName(item.name),
            onExtractSubfolder = {
                extractTargetItem = null
                onEnsureNotificationPermission()
                viewModel.extractArchive(item, singleEntryName = null, intoSubfolder = true)
            },
            onExtractHere = {
                extractTargetItem = null
                onEnsureNotificationPermission()
                viewModel.extractArchive(item, singleEntryName = null, intoSubfolder = false)
            },
            onChooseCustomDir = {
                val target = item
                extractTargetItem = null
                onPickCustomExtractDir { customDir ->
                    onEnsureNotificationPermission()
                    viewModel.extractArchive(
                        item = target,
                        singleEntryName = null,
                        intoSubfolder = true,
                        customDestDir = customDir,
                    )
                }
            },
            onDismiss = { extractTargetItem = null },
        )
    }

    decompressOtaTarget?.let { item ->
        ConfirmDecompressOtaDialog(
            item = item,
            onConfirm = {
                decompressOtaTarget = null
                onEnsureNotificationPermission()
                viewModel.decompressOtaOrBrotli(item)
            },
            onDismiss = { decompressOtaTarget = null },
        )
    }

    if (showArchiveExtractConfirm) {
        val activeSession = state.archiveSession
        if (activeSession != null) {
            val archivePseudoItem = FileItem(
                path = activeSession.archivePath,
                name = activeSession.archiveName,
                isDirectory = false,
                sizeBytes = activeSession.totalUncompressedBytes,
                lastModifiedMillis = 0L,
                extension = FileRepository.getExtension(activeSession.archiveName),
                mimeType = FileRepository.resolveMimeType(activeSession.archiveName, false),
                isHidden = false,
            )
            ExtractDestinationDialog(
                item = archivePseudoItem,
                subfolderName = viewModel.suggestedExtractSubfolderName(activeSession.archiveName),
                onExtractSubfolder = {
                    showArchiveExtractConfirm = false
                    onEnsureNotificationPermission()
                    viewModel.extractArchiveSelection(intoSubfolder = true, explicitInnerPaths = emptySet())
                },
                onExtractHere = {
                    showArchiveExtractConfirm = false
                    onEnsureNotificationPermission()
                    viewModel.extractArchiveSelection(intoSubfolder = false, explicitInnerPaths = emptySet())
                },
                onChooseCustomDir = {
                    showArchiveExtractConfirm = false
                    onPickCustomExtractDir { customDir ->
                        onEnsureNotificationPermission()
                        viewModel.extractArchiveSelection(
                            intoSubfolder = true,
                            explicitInnerPaths = emptySet(),
                            customDestDir = customDir,
                        )
                    }
                },
                onDismiss = { showArchiveExtractConfirm = false },
            )
        } else {
            showArchiveExtractConfirm = false
        }
    }

    // ---- Wave 2 Power-User Dialogs & Sheets ----

    state.archivePasswordPrompt?.let { prompt ->
        ArchivePasswordDialog(
            archiveName = prompt.archiveName,
            wrongPassword = prompt.wrongPassword,
            onConfirm = { pwd -> viewModel.submitArchivePassword(pwd) },
            onDismiss = { viewModel.dismissArchivePasswordPrompt() },
        )
    }

    state.pasteConflict?.let { conflictPrompt ->
        PasteConflictDialog(
            prompt = conflictPrompt,
            onResolve = { resolution, applyAll ->
                viewModel.resolvePasteConflict(resolution, applyAll)
            },
            onCancel = { viewModel.cancelPasteConflict() },
        )
    }

    permissionsTarget?.let { item ->
        var selinuxCtx by remember(item.path) { mutableStateOf("") }
        LaunchedEffect(item.path) {
            selinuxCtx = viewModel.getSelinuxContext(item.path)
        }
        ChmodChownDialog(
            item = item,
            initialSelinuxContext = selinuxCtx,
            onApplyChmod = { modeInt, recursive ->
                permissionsTarget = null
                viewModel.chmodItem(item, modeInt, recursive)
            },
            onApplyChown = { uid, gid, recursive ->
                permissionsTarget = null
                viewModel.chownItem(item, uid, gid, recursive)
            },
            onApplySelinux = { ctx ->
                permissionsTarget = null
                viewModel.setSelinuxContext(item, ctx)
            },
            onDismiss = { permissionsTarget = null },
        )
    }

    if (showCreateSymlinkDialog) {
        CreateSymlinkDialog(
            currentDir = state.currentPath,
            onConfirm = { target, linkName ->
                showCreateSymlinkDialog = false
                viewModel.createSymlink(target, linkName)
            },
            onDismiss = { showCreateSymlinkDialog = false },
        )
    }

    batchRenameTargets?.let { items ->
        BatchRenameDialog(
            items = items,
            onConfirm = { prefix, suffix, findText, replaceText, startNum ->
                batchRenameTargets = null
                viewModel.batchRenameItems(items, prefix, suffix, findText, replaceText, startNum)
            },
            onDismiss = { batchRenameTargets = null },
        )
    }

    if (showAppBackupSheet) {
        LaunchedEffect(Unit) {
            viewModel.loadInstalledApps(state.includeSystemApps)
        }
        InstalledAppsBackupSheet(
            apps = state.installedApps,
            isLoading = state.isLoadingInstalledApps,
            includeSystem = state.includeSystemApps,
            onToggleIncludeSystem = { inc -> viewModel.loadInstalledApps(inc) },
            onBackupApp = { app ->
                onEnsureNotificationPermission()
                viewModel.backupInstalledApp(app)
            },
            onDismiss = { showAppBackupSheet = false },
        )
    }

    if (showKernelMountsSheet) {
        LaunchedEffect(Unit) {
            viewModel.loadKernelMounts()
        }
        KernelMountsSheet(
            mounts = state.kernelMounts,
            isLoading = state.isLoadingKernelMounts,
            onRefresh = { viewModel.loadKernelMounts() },
            onRemount = { mp, ro -> viewModel.remountKernelMount(mp, ro) },
            onUnmount = { mp -> viewModel.unmountKernelMount(mp) },
            onBrowse = { mp ->
                showKernelMountsSheet = false
                viewModel.navigateTo(mp)
                currentTab = FilesTab.FILES
            },
            onDismiss = { showKernelMountsSheet = false },
        )
    }

    if (showTaskDetailSheet) {
        state.progress?.let { progress ->
            TaskProgressDetailSheet(
                progress = progress,
                onCancel = { viewModel.cancelActiveTask() },
                onDismiss = { showTaskDetailSheet = false },
            )
        }
    }

    openWithTarget?.let { (targetItem, isUnknown) ->
        OpenWithBottomSheet(
            item = targetItem,
            hasPrivilegedMount = state.capabilities.canMountImages,
            isUnknownFile = isUnknown,
            resolveReadablePath = { viewModel.resolveReadablePath(it) },
            onBuiltInSelected = { mode ->
                openWithTarget = null
                when (mode) {
                    BuiltInOpenMode.TEXT -> textEditorItem = targetItem
                    BuiltInOpenMode.ARCHIVE -> viewModel.enterArchive(targetItem) { currentTab = FilesTab.FILES }
                    BuiltInOpenMode.IMAGE -> imageViewerState = listOf(targetItem) to 0
                    BuiltInOpenMode.AUDIO -> audioViewerState = listOf(targetItem) to 0
                    BuiltInOpenMode.APK -> apkViewerItem = targetItem
                    BuiltInOpenMode.SUPER_IMAGE -> {
                        superViewerTarget = SuperViewerTarget(targetItem.path, isLiveSuper = false)
                    }
                    BuiltInOpenMode.MOUNT_IMAGE -> {
                        viewModel.mountImageFile(
                            path = targetItem.path,
                            readOnly = true,
                            onSparseSuperDetected = { superPath ->
                                superViewerTarget = SuperViewerTarget(superPath, isLiveSuper = false)
                            },
                        ) { mnt ->
                            viewModel.navigateTo(mnt)
                            currentTab = FilesTab.FILES
                        }
                    }
                }
            },
            onExternalAppSelected = { ri ->
                openWithTarget = null
                val ai = ri.activityInfo
                viewModel.openWithSpecificApp(targetItem, ai.packageName, ai.name)
            },
            onSystemChooser = {
                openWithTarget = null
                viewModel.openExternally(targetItem, chooser = true)
            },
            onDismiss = { openWithTarget = null },
        )
    }

    // ---- Built-in Viewers ----

    imageViewerState?.let { (images, initialIndex) ->
        ImageViewerDialog(
            images = images,
            initialIndex = initialIndex,
            onShare = { viewModel.shareItems(listOf(it)) },
            onOpenWith = { viewModel.openExternally(it, chooser = true) },
            onDismiss = { imageViewerState = null },
            resolveReadablePath = { viewModel.resolveReadablePath(it) },
            onDelete = { img ->
                imageViewerState = null
                deleteTargets = listOf(img)
            },
        )
    }

    textEditorItem?.let { item ->
        val savedMessage = stringResource(R.string.viewer_text_saved)
        TextEditorDialog(
            item = item,
            loadText = { path -> viewModel.readTextFile(path) },
            saveText = { path, content -> viewModel.writeTextFile(path, content) },
            onSaved = {
                coroutineScope.launch { snackbarHostState.showSnackbar(savedMessage) }
                viewModel.refreshAll()
            },
            onDismiss = { textEditorItem = null },
        )
    }

    apkViewerItem?.let { item ->
        ApkInspectDialog(
            item = item,
            resolveReadablePath = { viewModel.resolveReadablePath(it) },
            onInstall = { path ->
                viewModel.installApk(
                    readablePath = path,
                    onLaunched = { apkViewerItem = null },
                    onNeedUnknownSources = { onOpenUnknownSourcesSettings() },
                )
            },
            onOpenAsArchive = {
                val cur = apkViewerItem
                apkViewerItem = null
                if (cur != null) {
                    viewModel.enterArchive(cur) { currentTab = FilesTab.FILES }
                }
            },
            onShare = { viewModel.shareItems(listOf(item)) },
            onDismiss = { apkViewerItem = null },
        )
    }

    audioViewerState?.let { (playlist, initialIndex) ->
        val safeIdx = initialIndex.coerceIn(0, (playlist.size - 1).coerceAtLeast(0))
        val activeTrack = playlist.getOrNull(safeIdx)
        if (activeTrack != null) {
            AudioPlayerDialog(
                item = activeTrack,
                resolveReadablePath = { viewModel.resolveReadablePath(it) },
                onOpenExternal = {
                    audioViewerState = null
                    viewModel.openExternally(activeTrack, chooser = true)
                },
                onShare = { viewModel.shareItems(listOf(activeTrack)) },
                onDismiss = { audioViewerState = null },
                playlist = playlist,
                initialIndex = safeIdx,
            )
        } else {
            audioViewerState = null
        }
    }

    superViewerTarget?.let { target ->
        SuperImageViewerDialog(
            sourcePath = target.sourcePath,
            isLiveSuper = target.isLiveSuper,
            canMount = state.capabilities.canMountImages,
            loadSuperInfo = { path, isLive, slot -> viewModel.loadSuperImageInfo(path, isLive, slot) },
            onExtractPartition = { info, part -> viewModel.extractSuperPartition(info, part) },
            onMountPartition = { info, part ->
                superViewerTarget = null
                viewModel.mountSuperPartition(info, part) { mnt ->
                    viewModel.navigateTo(mnt)
                    currentTab = FilesTab.FILES
                }
            },
            onDismiss = { superViewerTarget = null },
            activeProgress = state.progress,
            onCancelTask = { viewModel.cancelActiveTask() },
        )
    }

    mountImageTarget?.let { item ->
        val existingMount = state.activeImageMounts.firstOrNull { it.sourcePath == item.path }
        MountImageQuickBottomSheet(
            item = item,
            existingMount = existingMount,
            canMount = state.capabilities.canMountImages,
            onMountAndBrowse = { readOnly, fsType ->
                mountImageTarget = null
                onEnsureNotificationPermission()
                viewModel.mountImageFile(
                    path = item.path,
                    readOnly = readOnly,
                    fsTypeHint = fsType,
                    onSparseSuperDetected = { superPath ->
                        superViewerTarget = SuperViewerTarget(superPath, isLiveSuper = false)
                    },
                ) { mnt ->
                    viewModel.navigateTo(mnt)
                    currentTab = FilesTab.FILES
                }
            },
            onBrowseExisting = { mnt ->
                mountImageTarget = null
                viewModel.navigateTo(mnt)
                currentTab = FilesTab.FILES
            },
            onUnmountExisting = { mnt ->
                mountImageTarget = null
                viewModel.unmountImage(mnt)
            },
            onOpenAsArchive = {
                mountImageTarget = null
                viewModel.enterArchive(item) { currentTab = FilesTab.FILES }
            },
            onInspectSuper = {
                mountImageTarget = null
                superViewerTarget = SuperViewerTarget(item.path, isLiveSuper = false)
            },
            onCheckFs = {
                mountImageTarget = null
                quickFsRepairTarget = item.path
            },
            onConvertSimgToRaw = {
                mountImageTarget = null
                onEnsureNotificationPermission()
                viewModel.convertSparseImageToRaw(item.path)
            },
            onDismiss = { mountImageTarget = null },
            readHeaderBytes = { path, maxBytes -> viewModel.readHeaderBytes(path, maxBytes) },
        )
    }

    quickFsRepairTarget?.let { targetPath ->
        FsRepairBottomSheet(
            initialTarget = targetPath,
            externalDisks = state.externalDisks,
            activeMounts = state.activeImageMounts,
            devicePartitions = state.devicePartitions,
            isRunning = state.isFsRepairRunning,
            lastResult = state.lastFsRepairResult,
            onRun = { target, fs, mode -> viewModel.runFsRepair(target, fs, mode) },
            onClearResult = { viewModel.clearFsRepairResult() },
            onConvertSimgToRaw = { srcPath, onConverted ->
                onEnsureNotificationPermission()
                viewModel.convertSparseImageToRaw(srcPath, onConverted)
            },
            onDismiss = { quickFsRepairTarget = null },
        )
    }
}

private fun isInsideSubfolder(state: FilesUiState): Boolean {
    val rawRoot = state.activeVolume?.path ?: return false
    val root = if (rawRoot == "/") "/" else rawRoot.trimEnd('/')
    val current = if (state.currentPath == "/") "/" else state.currentPath.trimEnd('/')
    if (current.isBlank() || current == root) return false
    return if (root == "/") true else current.startsWith("$root/")
}
