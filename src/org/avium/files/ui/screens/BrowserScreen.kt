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

package org.avium.files.ui.screens

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.delay
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.navigationBarsPadding
import org.avium.files.R
import org.avium.files.data.ArchiveBrowseSession
import org.avium.files.data.ArchiveEngine
import org.avium.files.data.DsuSlotUi
import org.avium.files.data.FileItem
import org.avium.files.data.SafAccessHelper
import org.avium.files.data.StorageVolumeItem
import org.avium.files.data.ViewMode
import org.avium.files.data.VolumeKind
import org.avium.files.ui.FilesUiState
import org.avium.files.ui.components.ClipboardBanner
import org.avium.files.ui.components.ExpressiveBreadcrumbBar
import org.avium.files.ui.components.ExpressiveLoadingView
import org.avium.files.ui.components.FileGridCard
import org.avium.files.ui.components.FileListRow
import org.avium.files.ui.components.SelectionFloatingToolbar
import org.avium.files.ui.theme.ExpressiveShapes
import org.avium.files.ui.theme.formatBytes
import org.avium.files.ui.theme.groupedItemShape
import org.avium.files.ui.theme.isArchiveItem
import org.avium.files.ui.theme.safeFormatString
import java.io.File

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BrowserScreen(
    state: FilesUiState,
    isCurrentFolderBookmarked: Boolean,
    onRefresh: () -> Unit,
    onSelectVolume: (StorageVolumeItem) -> Unit,
    onNavigateTo: (String) -> Unit,
    onSearchQueryChange: (String) -> Unit,
    onOpenSortSheet: () -> Unit,
    onToggleViewMode: () -> Unit,
    onToggleCurrentBookmark: () -> Unit,
    onOpenItem: (FileItem, List<FileItem>) -> Unit,
    onToggleSelection: (String) -> Unit,
    onSelectAll: (List<String>) -> Unit,
    onClearSelection: () -> Unit,
    onMoreClick: (FileItem) -> Unit,
    onCopySelected: (List<String>) -> Unit,
    onMoveSelected: (List<String>) -> Unit,
    onCompressSelected: (List<String>) -> Unit,
    onExtractSelected: (FileItem) -> Unit,
    onShareSelected: (List<FileItem>) -> Unit,
    onDeleteSelected: (List<FileItem>) -> Unit,
    onPasteClipboard: () -> Unit,
    onCancelClipboard: () -> Unit,
    onRequestNewFolder: () -> Unit,
    onRequestNewFile: () -> Unit,
    onRequestSafTree: (String) -> Unit,
    onOpenSystemFiles: (String) -> Unit,
    loadInstalledApps: suspend () -> List<Pair<String, String>>,
    onRequestJumpToPath: () -> Unit = {},
    onNavigateArchiveInner: (String) -> Unit = {},
    onExitArchiveTo: (String?) -> Unit = {},
    onExtractArchiveAll: () -> Unit = {},
    onExtractArchiveSelected: () -> Unit = {},
    showLocationPicker: Boolean = false,
    onShowLocationPickerChange: ((Boolean) -> Unit)? = null,
    searchExpanded: Boolean = false,
    onSearchExpandedChange: ((Boolean) -> Unit)? = null,
    onRefreshLocations: () -> Unit = {},
    dsuSlots: List<DsuSlotUi> = state.dsuSlots,
    savedListScrollPositions: MutableMap<String, Pair<Int, Int>>? = null,
    savedGridScrollPositions: MutableMap<String, Pair<Int, Int>>? = null,
    onChangeArchiveCharset: ((String) -> Unit)? = null,
    onRemoveBookmark: ((String) -> Unit)? = null,
    onBatchRename: ((List<FileItem>) -> Unit)? = null,
    onInvertSelection: (() -> Unit)? = null,
    onCreateSymlink: (() -> Unit)? = null,
    onFabExpandedChange: ((Boolean) -> Unit)? = null,
    externalCloseFabSignal: Int = 0,
    modifier: Modifier = Modifier,
) {
    var localSearchExpanded by rememberSaveable { mutableStateOf(false) }
    var fabExpanded by remember { mutableStateOf(false) }
    var localShowLocationPicker by remember { mutableStateOf(false) }
    var showSafAppPicker by remember { mutableStateOf(false) }

    val effectiveSearchExpanded = if (onSearchExpandedChange != null) searchExpanded else localSearchExpanded
    val setSearchExpanded: (Boolean) -> Unit = onSearchExpandedChange ?: { localSearchExpanded = it }
    val effectiveShowLocationPicker = if (onShowLocationPickerChange != null) showLocationPicker else localShowLocationPicker
    val setShowLocationPicker: (Boolean) -> Unit = onShowLocationPickerChange ?: { localShowLocationPicker = it }

    val searchFocusRequester = remember { FocusRequester() }
    LaunchedEffect(effectiveSearchExpanded) {
        if (effectiveSearchExpanded) {
            delay(60L)
            runCatching { searchFocusRequester.requestFocus() }
        }
    }

    LaunchedEffect(fabExpanded) {
        onFabExpandedChange?.invoke(fabExpanded)
    }

    LaunchedEffect(externalCloseFabSignal) {
        if (externalCloseFabSignal > 0 && fabExpanded) {
            fabExpanded = false
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            onFabExpandedChange?.invoke(false)
        }
    }

    val isSearchActive = state.searchQuery.isNotBlank()
    val displayedItems = if (isSearchActive) state.searchResults else state.entries
    val selectionMode = state.selectedPaths.isNotEmpty()
    val selectedItems = remember(displayedItems, state.selectedPaths) {
        displayedItems.filter { it.path in state.selectedPaths }
    }
    val allSelected = displayedItems.isNotEmpty() && displayedItems.all { it.path in state.selectedPaths }
    val canShareSelected = remember(selectedItems) {
        selectedItems.any { !it.isDirectory }
    }
    val singleArchiveSelected = remember(selectedItems) {
        selectedItems.singleOrNull()?.takeIf { isArchiveItem(it) }
    }

    val listScrollPositions = savedListScrollPositions ?: remember { mutableMapOf() }
    val gridScrollPositions = savedGridScrollPositions ?: remember { mutableMapOf() }
    val listState = rememberLazyListState()
    val gridState = rememberLazyGridState()
    val archiveSession = state.archiveSession
    val inArchive = archiveSession != null

    LaunchedEffect(selectionMode, inArchive, state.clipboard != null) {
        if ((selectionMode || inArchive || state.clipboard != null) && fabExpanded) {
            fabExpanded = false
        }
    }

    val scrollKey = when {
        isSearchActive -> "__search__"
        archiveSession != null -> "${archiveSession.archivePath}::${archiveSession.innerPath}"
        else -> state.currentPath
    }
    var restoredListKey by remember { mutableStateOf<String?>(null) }
    var restoredGridKey by remember { mutableStateOf<String?>(null) }
    var lastSyncedViewMode by remember { mutableStateOf(state.viewMode) }

    DisposableEffect(scrollKey) {
        onDispose {
            if (scrollKey.isNotBlank() && scrollKey != "__search__") {
                if (restoredListKey == scrollKey) {
                    listScrollPositions[scrollKey] =
                        listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset
                }
                if (restoredGridKey == scrollKey) {
                    gridScrollPositions[scrollKey] =
                        gridState.firstVisibleItemIndex to gridState.firstVisibleItemScrollOffset
                }
            }
        }
    }

    LaunchedEffect(scrollKey, state.viewMode, displayedItems.isNotEmpty()) {
        if (displayedItems.isEmpty()) return@LaunchedEffect
        val modeChanged = lastSyncedViewMode != state.viewMode
        if (modeChanged) {
            if (scrollKey.isNotBlank() && scrollKey != "__search__") {
                if (state.viewMode == ViewMode.GRID) {
                    val idx = listState.firstVisibleItemIndex
                    listScrollPositions[scrollKey] = idx to listState.firstVisibleItemScrollOffset
                    gridScrollPositions[scrollKey] = idx to 0
                    restoredGridKey = null
                } else {
                    val idx = gridState.firstVisibleItemIndex
                    gridScrollPositions[scrollKey] = idx to gridState.firstVisibleItemScrollOffset
                    listScrollPositions[scrollKey] = idx to 0
                    restoredListKey = null
                }
            }
            lastSyncedViewMode = state.viewMode
        }
        when (state.viewMode) {
            ViewMode.LIST -> {
                if (restoredListKey != scrollKey) {
                    val (savedIdx, savedOff) = listScrollPositions[scrollKey] ?: (0 to 0)
                    val clampedIdx = savedIdx.coerceIn(0, (displayedItems.size - 1).coerceAtLeast(0))
                    listState.scrollToItem(clampedIdx, if (clampedIdx == savedIdx) savedOff else 0)
                    restoredListKey = scrollKey
                }
            }

            ViewMode.GRID -> {
                if (restoredGridKey != scrollKey) {
                    val (savedIdx, savedOff) = gridScrollPositions[scrollKey] ?: (0 to 0)
                    val clampedIdx = savedIdx.coerceIn(0, (displayedItems.size - 1).coerceAtLeast(0))
                    gridState.scrollToItem(clampedIdx, if (clampedIdx == savedIdx) savedOff else 0)
                    restoredGridKey = scrollKey
                }
            }
        }
    }

    LaunchedEffect(scrollKey, state.viewMode, restoredListKey, restoredGridKey) {
        if (scrollKey.isBlank() || scrollKey == "__search__") return@LaunchedEffect
        if (state.viewMode == ViewMode.LIST && restoredListKey == scrollKey) {
            snapshotFlow { listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset }
                .collect { pos -> listScrollPositions[scrollKey] = pos }
        } else if (state.viewMode == ViewMode.GRID && restoredGridKey == scrollKey) {
            snapshotFlow { gridState.firstVisibleItemIndex to gridState.firstVisibleItemScrollOffset }
                .collect { pos -> gridScrollPositions[scrollKey] = pos }
        }
    }

    var showDelayedSpinner by remember { mutableStateOf(false) }
    val isWaitingEmpty = (state.isLoading || state.isSearching) && displayedItems.isEmpty()
    LaunchedEffect(isWaitingEmpty) {
        if (isWaitingEmpty) {
            delay(180L)
            showDelayedSpinner = true
        } else {
            showDelayedSpinner = false
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Slim Expressive Breadcrumb Bar (seamlessly combines real folders + archive path)
            ExpressiveBreadcrumbBar(
                volumeLabel = state.activeVolume?.label ?: stringResource(R.string.internal_storage),
                volumeRoot = state.activeVolume?.path ?: "/storage/emulated/0",
                currentPath = state.currentPath,
                onNavigate = onNavigateTo,
                onVolumePicker = { setShowLocationPicker(true) },
                onJumpToPath = onRequestJumpToPath,
                archiveSession = archiveSession,
                onNavigateArchiveInner = onNavigateArchiveInner,
                onExitArchiveTo = { targetPath -> onExitArchiveTo(targetPath) },
                showStorageChip = false,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 2.dp),
            )

            // Collapsible inline compact search field (0dp when closed)
            AnimatedVisibility(
                visible = effectiveSearchExpanded || state.searchQuery.isNotEmpty(),
                enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut(),
            ) {
                OutlinedTextField(
                    value = state.searchQuery,
                    onValueChange = onSearchQueryChange,
                    placeholder = { Text(stringResource(R.string.search_hint)) },
                    singleLine = true,
                    shape = RoundedCornerShape(22.dp),
                    leadingIcon = {
                        Icon(
                            painter = painterResource(R.drawable.ic_search),
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                    },
                    trailingIcon = {
                        IconButton(
                            onClick = {
                                if (state.searchQuery.isNotEmpty()) {
                                    onSearchQueryChange("")
                                } else {
                                    setSearchExpanded(false)
                                }
                            },
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_close),
                                contentDescription = stringResource(R.string.action_clear),
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 2.dp)
                        .focusRequester(searchFocusRequester),
                )
            }

            // Compact tonal Archive Strip when browsing inside an archive (0dp otherwise)
            AnimatedVisibility(
                visible = archiveSession != null,
                enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut(),
            ) {
                if (archiveSession != null) {
                    ArchiveContextStrip(
                        session = archiveSession,
                        selectedCount = state.selectedPaths.size,
                        onExtractAll = onExtractArchiveAll,
                        onExtractSelected = onExtractArchiveSelected,
                        onChangeCharset = onChangeArchiveCharset,
                        onExit = { onExitArchiveTo(null) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 2.dp),
                    )
                }
            }

            // Subtle non-blocking streaming / loading progress bar (0dp when idle)
            AnimatedVisibility(
                visible = state.isStreamingMore ||
                    ((state.isLoading || state.isRefreshingSubtle) && displayedItems.isNotEmpty()),
                enter = fadeIn(),
                exit = fadeOut(),
            ) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(2.dp),
                )
            }

            // Directory / Search Content inside PullToRefreshBox
            PullToRefreshBox(
                isRefreshing = (state.isLoading || state.isSearching) &&
                    displayedItems.isNotEmpty() &&
                    !state.isRefreshingSubtle &&
                    !state.isStreamingMore,
                onRefresh = onRefresh,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            ) {
                when {
                    (state.isLoading || state.isSearching) && displayedItems.isEmpty() -> {
                        if (showDelayedSpinner) {
                            ExpressiveLoadingView(modifier = Modifier.fillMaxSize())
                        } else {
                            Box(modifier = Modifier.fillMaxSize())
                        }
                    }

                    state.needsAndroidDataSafAccess && state.searchQuery.isBlank() -> {
                        AndroidDataSafAccessCard(
                            currentPath = state.currentPath,
                            authorizedSubdirs = state.authorizedAndroidDataSubdirs,
                            onAuthorizeCurrentFolder = { onRequestSafTree(state.currentPath) },
                            onPickAppSubfolder = { showSafAppPicker = true },
                            onOpenSystemFiles = { onOpenSystemFiles(state.currentPath) },
                            onOpenAuthorizedSubdir = onNavigateTo,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }

                    displayedItems.isEmpty() -> {
                        BrowserEmptyState(
                            isSearch = state.searchQuery.isNotBlank(),
                            modifier = Modifier.fillMaxSize(),
                        )
                    }

                    else -> {
                        AnimatedContent(
                            targetState = state.viewMode,
                            transitionSpec = { fadeIn() togetherWith fadeOut() },
                            label = "browserViewMode",
                        ) { mode ->
                            when (mode) {
                                ViewMode.LIST -> {
                                    LazyColumn(
                                        state = listState,
                                        modifier = Modifier.fillMaxSize(),
                                        contentPadding = PaddingValues(
                                            start = 12.dp,
                                            end = 12.dp,
                                            top = 2.dp,
                                            bottom = 96.dp,
                                        ),
                                        verticalArrangement = Arrangement.spacedBy(2.dp),
                                    ) {
                                        itemsIndexed(
                                            items = displayedItems,
                                            key = { _, item -> item.path },
                                            contentType = { _, item -> if (item.isDirectory) "dir_row" else "file_row" },
                                        ) { index, item ->
                                            val isSelected = item.path in state.selectedPaths
                                            val searchParentSubtitle = if (isSearchActive) {
                                                remember(item.path, state.currentPath, state.activeVolume?.path) {
                                                    formatCompactParentSubtitle(
                                                        itemPath = item.path,
                                                        currentRoot = state.currentPath,
                                                        volumeRoot = state.activeVolume?.path.orEmpty(),
                                                    )
                                                }
                                            } else {
                                                null
                                            }
                                            FileListRow(
                                                item = item,
                                                selected = isSelected,
                                                selectionMode = selectionMode,
                                                shape = groupedItemShape(index, displayedItems.size),
                                                onClick = {
                                                    if (selectionMode) {
                                                        onToggleSelection(item.path)
                                                    } else {
                                                        if (isSearchActive && item.isDirectory) {
                                                            setSearchExpanded(false)
                                                        }
                                                        onOpenItem(item, displayedItems)
                                                    }
                                                },
                                                onLongClick = { onToggleSelection(item.path) },
                                                onMoreClick = { onMoreClick(item) },
                                                pathSubtitle = searchParentSubtitle,
                                            )
                                        }
                                    }
                                }

                                ViewMode.GRID -> {
                                    LazyVerticalGrid(
                                        state = gridState,
                                        columns = GridCells.Adaptive(minSize = 148.dp),
                                        modifier = Modifier.fillMaxSize(),
                                        contentPadding = PaddingValues(
                                            start = 12.dp,
                                            end = 12.dp,
                                            top = 4.dp,
                                            bottom = 96.dp,
                                        ),
                                        verticalArrangement = Arrangement.spacedBy(8.dp),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        items(
                                            items = displayedItems,
                                            key = { it.path },
                                            contentType = { item -> if (item.isDirectory) "dir_grid" else "file_grid" },
                                        ) { item ->
                                            val isSelected = item.path in state.selectedPaths
                                            FileGridCard(
                                                item = item,
                                                selected = isSelected,
                                                selectionMode = selectionMode,
                                                onClick = {
                                                    if (selectionMode) {
                                                        onToggleSelection(item.path)
                                                    } else {
                                                        if (isSearchActive && item.isDirectory) {
                                                            setSearchExpanded(false)
                                                        }
                                                        onOpenItem(item, displayedItems)
                                                    }
                                                },
                                                onLongClick = { onToggleSelection(item.path) },
                                                onMoreClick = { onMoreClick(item) },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // Floating Clipboard Banner (hidden inside read-only archives)
        AnimatedVisibility(
            visible = !inArchive && state.clipboard != null && !selectionMode,
            enter = slideInVertically { it } + fadeIn(),
            exit = slideOutVertically { it } + fadeOut(),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(horizontal = 16.dp, vertical = 14.dp),
        ) {
            state.clipboard?.let { clip ->
                ClipboardBanner(
                    clipboard = clip,
                    onPaste = onPasteClipboard,
                    onCancel = onCancelClipboard,
                )
            }
        }

        // Floating Selection Toolbar (normal vs read-only archive selection bar)
        AnimatedVisibility(
            visible = selectionMode && !inArchive,
            enter = slideInVertically { it } + fadeIn(),
            exit = slideOutVertically { it } + fadeOut(),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(horizontal = 12.dp, vertical = 14.dp),
        ) {
            SelectionFloatingToolbar(
                selectedCount = state.selectedPaths.size,
                canExtract = singleArchiveSelected != null,
                onCopy = { onCopySelected(state.selectedPaths.toList()) },
                onMove = { onMoveSelected(state.selectedPaths.toList()) },
                onCompress = { onCompressSelected(state.selectedPaths.toList()) },
                onShare = { onShareSelected(selectedItems) },
                onDelete = { onDeleteSelected(selectedItems) },
                onSelectAll = { onSelectAll(displayedItems.map { it.path }) },
                onClear = onClearSelection,
                onExtract = singleArchiveSelected?.let { archive ->
                    { onExtractSelected(archive) }
                },
                allSelected = allSelected,
                onInvertSelection = onInvertSelection,
                onBatchRename = onBatchRename?.let { cb ->
                    { cb(selectedItems) }
                },
                canShare = canShareSelected,
            )
        }

        AnimatedVisibility(
            visible = selectionMode && inArchive,
            enter = slideInVertically { it } + fadeIn(),
            exit = slideOutVertically { it } + fadeOut(),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(horizontal = 16.dp, vertical = 14.dp),
        ) {
            ArchiveSelectionFloatingBar(
                selectedCount = state.selectedPaths.size,
                onSelectAll = { onSelectAll(displayedItems.map { it.path }) },
                onExtractSelected = onExtractArchiveSelected,
                onClear = onClearSelection,
            )
        }

        // Archive Extract FAB when browsing inside an archive without selection
        AnimatedVisibility(
            visible = inArchive && !selectionMode,
            enter = scaleIn() + fadeIn(),
            exit = scaleOut() + fadeOut(),
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = 18.dp, bottom = 18.dp),
        ) {
            ExtendedFloatingActionButton(
                onClick = onExtractArchiveAll,
                shape = RoundedCornerShape(20.dp),
                containerColor = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                icon = {
                    Icon(
                        painter = painterResource(R.drawable.ic_unarchive),
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                    )
                },
                text = {
                    Text(
                        text = stringResource(R.string.archive_extract_all),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                },
            )
        }

        // Expressive Expandable Create FAB (New Folder / New File / Symlink — hidden inside archives)
        AnimatedVisibility(
            visible = !inArchive && !selectionMode && state.clipboard == null && state.currentPath.isNotBlank() && !state.needsAndroidDataSafAccess,
            enter = scaleIn() + fadeIn(),
            exit = scaleOut() + fadeOut(),
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = 18.dp, bottom = 18.dp),
        ) {
            Column(
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                AnimatedVisibility(
                    visible = fabExpanded,
                    enter = fadeIn() + slideInVertically { it / 2 },
                    exit = fadeOut() + slideOutVertically { it / 2 },
                ) {
                    Column(
                        horizontalAlignment = Alignment.End,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        if (state.capabilities.hasRoot && state.currentPath.startsWith("/") && onCreateSymlink != null) {
                            FabMenuPill(
                                label = stringResource(R.string.action_create_symlink),
                                iconRes = R.drawable.ic_open_in_new,
                                onClick = {
                                    fabExpanded = false
                                    onCreateSymlink()
                                },
                            )
                        }
                        FabMenuPill(
                            label = stringResource(R.string.action_new_file),
                            iconRes = R.drawable.ic_note_add,
                            onClick = {
                                fabExpanded = false
                                onRequestNewFile()
                            },
                        )
                        FabMenuPill(
                            label = stringResource(R.string.action_new_folder),
                            iconRes = R.drawable.ic_create_new_folder,
                            onClick = {
                                fabExpanded = false
                                onRequestNewFolder()
                            },
                        )
                    }
                }

                FloatingActionButton(
                    onClick = { fabExpanded = !fabExpanded },
                    shape = RoundedCornerShape(20.dp),
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                ) {
                    Icon(
                        painter = painterResource(
                            if (fabExpanded) R.drawable.ic_close else R.drawable.ic_create_new_folder,
                        ),
                        contentDescription = stringResource(R.string.action_new_folder),
                    )
                }
            }
        }
    }

    // Rich Location Picker Modal Sheet (Storage + DSU Mounts + Quick Places + Bookmarks + Custom Path)
    if (effectiveShowLocationPicker) {
        LocationPickerBottomSheet(
            state = state,
            dsuSlots = dsuSlots,
            onRefreshLocations = onRefreshLocations,
            onSelectVolume = { vol ->
                setShowLocationPicker(false)
                onSelectVolume(vol)
            },
            onNavigatePath = { target ->
                setShowLocationPicker(false)
                onNavigateTo(target)
            },
            onJumpToCustomPath = {
                setShowLocationPicker(false)
                onRequestJumpToPath()
            },
            onRemoveBookmark = onRemoveBookmark,
            onDismiss = { setShowLocationPicker(false) },
        )
    }

    if (showSafAppPicker) {
        val baseDir = SafAccessHelper.androidDataBaseDirFor(state.currentPath)
        AndroidDataAppPickerDialog(
            loadInstalledApps = loadInstalledApps,
            onSelectPackage = { pkg ->
                showSafAppPicker = false
                onRequestSafTree("$baseDir/$pkg")
            },
            onDismiss = { showSafAppPicker = false },
        )
    }
}

@Composable
private fun AndroidDataSafAccessCard(
    currentPath: String,
    authorizedSubdirs: List<String>,
    onAuthorizeCurrentFolder: () -> Unit,
    onPickAppSubfolder: () -> Unit,
    onOpenSystemFiles: () -> Unit,
    onOpenAuthorizedSubdir: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "saf_card", contentType = "saf_card") {
            Surface(
                shape = RoundedCornerShape(28.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        Surface(
                            shape = RoundedCornerShape(18.dp),
                            color = MaterialTheme.colorScheme.primaryContainer,
                            modifier = Modifier.size(52.dp),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_shield),
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.size(26.dp),
                                )
                            }
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.saf_android_data_title),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = currentPath,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }

                    Text(
                        text = stringResource(R.string.saf_android_data_desc),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Button(
                            onClick = onAuthorizeCurrentFolder,
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_folder_open),
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.saf_action_grant_current))
                        }

                        FilledTonalButton(
                            onClick = onPickAppSubfolder,
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_android_apk),
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.saf_action_pick_app))
                        }

                        OutlinedButton(
                            onClick = onOpenSystemFiles,
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_open_in_new),
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.saf_action_open_system_files))
                        }
                    }
                }
            }
        }

        if (authorizedSubdirs.isNotEmpty()) {
            item(key = "saf_authorized_header", contentType = "saf_header") {
                Text(
                    text = stringResource(R.string.saf_authorized_subdirs),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                )
            }
            itemsIndexed(
                items = authorizedSubdirs,
                key = { _, p -> p },
                contentType = { _, _ -> "saf_subdir" },
            ) { index, subdirPath ->
                val shape = groupedItemShape(index, authorizedSubdirs.size)
                val folderName = subdirPath.substringAfterLast('/')
                Surface(
                    shape = shape,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(shape)
                        .clickable { onOpenAuthorizedSubdir(subdirPath) },
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_folder),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(22.dp),
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = folderName,
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = subdirPath,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Icon(
                            painter = painterResource(R.drawable.ic_chevron_right),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AndroidDataAppPickerDialog(
    loadInstalledApps: suspend () -> List<Pair<String, String>>,
    onSelectPackage: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    var apps by remember { mutableStateOf<List<Pair<String, String>>?>(null) }

    LaunchedEffect(Unit) {
        apps = loadInstalledApps()
    }

    val filtered = remember(apps, query) {
        val list = apps ?: emptyList()
        val q = query.trim().lowercase()
        if (q.isEmpty()) {
            list
        } else {
            list.filter { (pkg, label) ->
                label.lowercase().contains(q) || pkg.lowercase().contains(q)
            }
        }
    }

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = stringResource(R.string.saf_app_picker_title),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                )

                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = { Text(stringResource(R.string.saf_app_picker_search_hint)) },
                    singleLine = true,
                    shape = RoundedCornerShape(20.dp),
                    leadingIcon = {
                        Icon(
                            painter = painterResource(R.drawable.ic_search),
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                        )
                    },
                    trailingIcon = {
                        if (query.isNotEmpty()) {
                            IconButton(onClick = { query = "" }) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_close),
                                    contentDescription = stringResource(R.string.action_clear),
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )

                when {
                    apps == null -> {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(220.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            ExpressiveLoadingView()
                        }
                    }

                    filtered.isEmpty() -> {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(160.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = stringResource(R.string.saf_app_picker_empty),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    else -> {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 360.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            itemsIndexed(
                                items = filtered,
                                key = { _, pair -> pair.first },
                                contentType = { _, _ -> "app_row" },
                            ) { idx, (pkg, label) ->
                                val itemShape = groupedItemShape(idx, filtered.size)
                                Surface(
                                    shape = itemShape,
                                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(itemShape)
                                        .clickable { onSelectPackage(pkg) },
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 14.dp, vertical = 12.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    ) {
                                        Icon(
                                            painter = painterResource(R.drawable.ic_android_apk),
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(22.dp),
                                        )
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = label,
                                                style = MaterialTheme.typography.bodyMedium,
                                                fontWeight = FontWeight.SemiBold,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            Text(
                                                text = pkg,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(onClick = onDismiss) {
                        Text(stringResource(R.string.action_cancel))
                    }
                }
            }
        }
    }
}

@Composable
private fun FabMenuPill(
    label: String,
    iconRes: Int,
    onClick: () -> Unit,
) {
    ExtendedFloatingActionButton(
        onClick = onClick,
        shape = RoundedCornerShape(18.dp),
        containerColor = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        icon = {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = null,
                modifier = Modifier.size(20.dp),
            )
        },
        text = {
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
            )
        },
    )
}

@Composable
private fun BrowserEmptyState(
    isSearch: Boolean,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier,
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.padding(32.dp),
        ) {
            Surface(
                shape = RoundedCornerShape(24.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.size(68.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        painter = painterResource(
                            if (isSearch) R.drawable.ic_search else R.drawable.ic_folder_open,
                        ),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(32.dp),
                    )
                }
            }
            Text(
                text = stringResource(
                    if (isSearch) R.string.no_search_results else R.string.empty_folder,
                ),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private fun formatCompactParentSubtitle(
    itemPath: String,
    currentRoot: String,
    volumeRoot: String,
): String? {
    val parent = File(itemPath).parent?.trimEnd('/') ?: return null
    val cleanVol = volumeRoot.trimEnd('/')
    val cleanCur = currentRoot.trimEnd('/')
    val relative = when {
        cleanVol.isNotEmpty() && cleanVol != "/" && parent.startsWith("$cleanVol/") ->
            parent.removePrefix("$cleanVol/")
        cleanVol.isNotEmpty() && parent == cleanVol ->
            "/"
        cleanCur.isNotEmpty() && cleanCur != "/" && parent.startsWith("$cleanCur/") ->
            parent.removePrefix("$cleanCur/")
        else -> parent
    }
    return relative.ifBlank { null }
}

@Composable
private fun ArchiveContextStrip(
    session: ArchiveBrowseSession,
    selectedCount: Int,
    onExtractAll: () -> Unit,
    onExtractSelected: () -> Unit,
    onChangeCharset: ((String) -> Unit)? = null,
    onExit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var charsetMenuExpanded by remember { mutableStateOf(false) }
    val infoText = safeFormatString(
        resId = R.string.archive_bar_info,
        fallback = "${session.formatLabel} · ${session.totalEntryCount} items · ${formatBytes(session.totalUncompressedBytes)}",
        session.formatLabel,
        session.totalEntryCount,
        formatBytes(session.totalUncompressedBytes),
    )
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.72f),
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 12.dp, end = 6.dp, top = 6.dp, bottom = if (session.truncated) 4.dp else 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_archive),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = infoText,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (onChangeCharset != null) {
                    Box {
                        Surface(
                            onClick = { charsetMenuExpanded = true },
                            shape = ExpressiveShapes.PillShape,
                            color = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.85f),
                            contentColor = MaterialTheme.colorScheme.onSurface,
                        ) {
                            Text(
                                text = "${session.charsetName} \u25BE",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            )
                        }
                        DropdownMenu(
                            expanded = charsetMenuExpanded,
                            onDismissRequest = { charsetMenuExpanded = false },
                        ) {
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = stringResource(R.string.archive_charset_label),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                },
                                onClick = {},
                                enabled = false,
                            )
                            ArchiveEngine.SUPPORTED_CHARSETS.forEach { (charsetName, _) ->
                                val isSelected = session.charsetName.equals(charsetName, ignoreCase = true)
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            text = charsetName,
                                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                        )
                                    },
                                    trailingIcon = if (isSelected) {
                                        {
                                            Icon(
                                                painter = painterResource(R.drawable.ic_check),
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.primary,
                                                modifier = Modifier.size(16.dp),
                                            )
                                        }
                                    } else {
                                        null
                                    },
                                    onClick = {
                                        charsetMenuExpanded = false
                                        if (!isSelected) {
                                            onChangeCharset(charsetName)
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
                FilledTonalButton(
                    onClick = if (selectedCount > 0) onExtractSelected else onExtractAll,
                    shape = ExpressiveShapes.PillShape,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    modifier = Modifier.height(32.dp),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_unarchive),
                        contentDescription = null,
                        modifier = Modifier.size(15.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = if (selectedCount > 0) {
                            safeFormatString(
                                resId = R.string.archive_extract_selected,
                                fallback = "Extract ($selectedCount)",
                                selectedCount,
                            )
                        } else {
                            stringResource(R.string.archive_extract_all)
                        },
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                    )
                }
                IconButton(
                    onClick = onExit,
                    modifier = Modifier.size(32.dp),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_close),
                        contentDescription = stringResource(R.string.archive_exit),
                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
            if (session.truncated) {
                val shownCount = session.allEntries.size.takeIf { it > 0 } ?: session.totalEntryCount
                Surface(
                    shape = ExpressiveShapes.PillShape,
                    color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.85f),
                    contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                    modifier = Modifier.padding(start = 12.dp, end = 12.dp, bottom = 6.dp),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_info),
                            contentDescription = null,
                            modifier = Modifier.size(13.dp),
                        )
                        Text(
                            text = safeFormatString(
                                resId = R.string.archive_truncated_notice,
                                fallback = "Showing first $shownCount entries",
                                shownCount,
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ArchiveSelectionFloatingBar(
    selectedCount: Int,
    onSelectAll: () -> Unit,
    onExtractSelected: () -> Unit,
    onClear: () -> Unit,
) {
    Surface(
        shape = ExpressiveShapes.PillShape,
        color = MaterialTheme.colorScheme.primaryContainer,
        tonalElevation = 6.dp,
        shadowElevation = 4.dp,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            IconButton(
                onClick = onClear,
                modifier = Modifier.size(36.dp),
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_close),
                    contentDescription = stringResource(R.string.action_clear),
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.size(20.dp),
                )
            }
            IconButton(
                onClick = onSelectAll,
                modifier = Modifier.size(36.dp),
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_select_all),
                    contentDescription = stringResource(R.string.action_select_all),
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.size(20.dp),
                )
            }
            Button(
                onClick = onExtractSelected,
                shape = ExpressiveShapes.PillShape,
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_unarchive),
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = safeFormatString(
                        resId = R.string.archive_extract_selected,
                        fallback = "Extract ($selectedCount)",
                        selectedCount,
                    ),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

private data class QuickPlaceEntry(
    val label: String,
    val path: String,
    val iconRes: Int,
    val isRoot: Boolean = false,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LocationPickerBottomSheet(
    state: FilesUiState,
    dsuSlots: List<DsuSlotUi>,
    onRefreshLocations: () -> Unit,
    onSelectVolume: (StorageVolumeItem) -> Unit,
    onNavigatePath: (String) -> Unit,
    onJumpToCustomPath: () -> Unit,
    onRemoveBookmark: ((String) -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val rootLabel = stringResource(R.string.root_filesystem)

    LaunchedEffect(Unit) {
        if (dsuSlots.isEmpty() && state.capabilities.canManageDsu) {
            onRefreshLocations()
        }
    }

    val storageVolumes = remember(state.volumes, state.activeImageMounts, dsuSlots) {
        buildList {
            val seenPaths = HashSet<String>()
            state.volumes.forEach { vol ->
                add(vol)
                seenPaths.add(vol.path.trimEnd('/'))
            }
            state.activeImageMounts.forEach { m ->
                val cleanMount = m.mountPoint.trimEnd('/')
                if (cleanMount.isNotBlank() && seenPaths.add(cleanMount)) {
                    add(
                        StorageVolumeItem(
                            id = "img_${m.id}",
                            label = m.displayName,
                            path = m.mountPoint,
                            totalBytes = 0L,
                            freeBytes = 0L,
                            usedBytes = 0L,
                            isPrimary = false,
                            isRemovable = true,
                            isExternallyManaged = true,
                            uuid = m.id,
                            kind = VolumeKind.MOUNTED_IMAGE,
                            fsType = m.fsType,
                        ),
                    )
                }
            }
            dsuSlots.forEach { slot ->
                if (slot.userdataExternalMounted && slot.userdataExternalPath.isNotBlank()) {
                    val cleanUd = slot.userdataExternalPath.trimEnd('/')
                    if (seenPaths.add(cleanUd)) {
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
                }
                slot.partitions.forEach { part ->
                    if (part.mountPath.isNotBlank()) {
                        val cleanPart = part.mountPath.trimEnd('/')
                        if (seenPaths.add(cleanPart)) {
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
            }
        }
    }

    val primaryRoot = remember(state.volumes) {
        state.volumes.firstOrNull { it.isPrimary }?.path?.trimEnd('/') ?: "/storage/emulated/0"
    }
    val canAccessRoot = state.capabilities.hasRoot || state.capabilities.mountManagerAvailable
    val quickPlaces = remember(primaryRoot, canAccessRoot, rootLabel) {
        buildList {
            if (File(primaryRoot).exists()) {
                add(QuickPlaceEntry("Download", "$primaryRoot/Download", R.drawable.ic_download))
                add(QuickPlaceEntry("DCIM", "$primaryRoot/DCIM", R.drawable.ic_image))
                add(QuickPlaceEntry("Documents", "$primaryRoot/Documents", R.drawable.ic_description))
                add(QuickPlaceEntry("Pictures", "$primaryRoot/Pictures", R.drawable.ic_image))
                add(QuickPlaceEntry("Android/data", "$primaryRoot/Android/data", R.drawable.ic_shield))
                add(QuickPlaceEntry("Android/obb", "$primaryRoot/Android/obb", R.drawable.ic_shield))
            }
            if (canAccessRoot) {
                add(QuickPlaceEntry(rootLabel, "/", R.drawable.ic_terminal, isRoot = true))
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = ExpressiveShapes.SheetShape,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = stringResource(R.string.location_picker_title),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
            )

            // Section 1: Storage Volumes & Mounted Images
            if (storageVolumes.isNotEmpty()) {
                Text(
                    text = stringResource(R.string.location_section_storage),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    storageVolumes.forEachIndexed { idx, vol ->
                        val selected = state.archiveSession == null && (
                            vol.id == state.activeVolume?.id ||
                                state.activeVolume?.path?.trimEnd('/') == vol.path.trimEnd('/')
                            )
                        val shape = groupedItemShape(idx, storageVolumes.size)
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(shape)
                                .clickable { onSelectVolume(vol) },
                            shape = shape,
                            color = if (selected) {
                                MaterialTheme.colorScheme.primaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceContainerHigh
                            },
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Icon(
                                    painter = painterResource(
                                        when {
                                            vol.kind == VolumeKind.ROOT_FS -> R.drawable.ic_terminal
                                            vol.kind == VolumeKind.MOUNTED_IMAGE -> R.drawable.ic_disc
                                            vol.kind == VolumeKind.DSU_EXTERNAL -> R.drawable.ic_shield
                                            vol.isPrimary -> R.drawable.ic_storage
                                            vol.kind == VolumeKind.USB -> R.drawable.ic_usb
                                            vol.isRemovable -> R.drawable.ic_sd_storage
                                            else -> R.drawable.ic_storage
                                        },
                                    ),
                                    contentDescription = null,
                                    tint = if (selected) {
                                        MaterialTheme.colorScheme.onPrimaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.primary
                                    },
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = vol.label,
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    val sub = if (vol.totalBytes > 0L) {
                                        val usedOf = stringResource(
                                            R.string.storage_used_of,
                                            formatBytes(vol.usedBytes),
                                            formatBytes(vol.totalBytes),
                                        )
                                        val freeStr = stringResource(R.string.storage_free, formatBytes(vol.freeBytes))
                                        "$usedOf · $freeStr"
                                    } else {
                                        vol.path
                                    }
                                    Text(
                                        text = sub,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                if (selected) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_check),
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Section 2: Quick Places & System
            if (quickPlaces.isNotEmpty()) {
                Text(
                    text = stringResource(R.string.location_section_quick),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                )
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    quickPlaces.forEachIndexed { idx, place ->
                        val shape = groupedItemShape(idx, quickPlaces.size)
                        val isCurrent = state.archiveSession == null &&
                            state.currentPath.trimEnd('/') == place.path.trimEnd('/')
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(shape)
                                .clickable { onNavigatePath(place.path) },
                            shape = shape,
                            color = if (isCurrent) {
                                MaterialTheme.colorScheme.primaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceContainerHigh
                            },
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 11.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Icon(
                                    painter = painterResource(place.iconRes),
                                    contentDescription = null,
                                    tint = if (isCurrent) {
                                        MaterialTheme.colorScheme.onPrimaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.primary
                                    },
                                    modifier = Modifier.size(20.dp),
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = place.label,
                                        style = MaterialTheme.typography.bodyLarge,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = place.path,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Icon(
                                    painter = painterResource(R.drawable.ic_chevron_right),
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    }
                }
            }

            // Section 3: Bookmarks
            if (state.bookmarks.isNotEmpty()) {
                Text(
                    text = stringResource(R.string.location_section_bookmarks),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                )
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    state.bookmarks.forEachIndexed { idx, bm ->
                        val shape = groupedItemShape(idx, state.bookmarks.size)
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(shape)
                                .clickable { onNavigatePath(bm.path) },
                            shape = shape,
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 11.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_bookmark_filled),
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(20.dp),
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = bm.label,
                                        style = MaterialTheme.typography.bodyLarge,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = bm.path,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                if (onRemoveBookmark != null) {
                                    IconButton(
                                        onClick = { onRemoveBookmark(bm.path) },
                                        modifier = Modifier.size(32.dp),
                                    ) {
                                        Icon(
                                            painter = painterResource(R.drawable.ic_close),
                                            contentDescription = stringResource(R.string.action_unbookmark),
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.size(18.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Section 4: Go to custom path...
            OutlinedButton(
                onClick = onJumpToCustomPath,
                shape = ExpressiveShapes.PillShape,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp),
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_rename),
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.location_custom_path))
            }
        }
    }
}
