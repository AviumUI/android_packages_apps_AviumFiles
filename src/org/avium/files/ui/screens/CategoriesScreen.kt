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
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import org.avium.files.R
import org.avium.files.data.FileCategory
import org.avium.files.data.FileItem
import org.avium.files.data.ViewMode
import org.avium.files.ui.FilesUiState
import org.avium.files.ui.components.ExpressiveLoadingView
import org.avium.files.ui.components.FileGridCard
import org.avium.files.ui.components.FileListRow
import org.avium.files.ui.components.SelectionFloatingToolbar
import org.avium.files.ui.theme.categoryIconRes
import org.avium.files.ui.theme.groupedItemShape
import org.avium.files.ui.theme.isArchiveItem

private val CategoryChips = listOf(
    FileCategory.IMAGES,
    FileCategory.VIDEOS,
    FileCategory.AUDIO,
    FileCategory.DOCUMENTS,
    FileCategory.APKS,
    FileCategory.ARCHIVES,
    FileCategory.DOWNLOADS,
    FileCategory.LARGE_FILES,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CategoriesScreen(
    state: FilesUiState,
    onSelectCategory: (FileCategory) -> Unit,
    onSelectEmptyFolders: () -> Unit,
    onRefresh: () -> Unit,
    onToggleViewMode: () -> Unit,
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
    onCleanAllEmptyFolders: (List<FileItem>) -> Unit,
    modifier: Modifier = Modifier,
) {
    LaunchedEffect(Unit) {
        if (state.activeCategory == null && !state.showingEmptyFolders) {
            onSelectCategory(FileCategory.IMAGES)
        }
    }

    val items = state.categoryEntries
    val selectionMode = state.selectedPaths.isNotEmpty()
    val selectedItems = remember(items, state.selectedPaths) {
        items.filter { it.path in state.selectedPaths }
    }
    val singleArchiveSelected = remember(selectedItems) {
        selectedItems.singleOrNull()?.takeIf { isArchiveItem(it) }
    }

    Box(modifier = modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Horizontal category selector filter chips
            LazyRow(
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                items(
                    items = CategoryChips,
                    key = { it.name },
                    contentType = { "category_chip" },
                ) { category ->
                    val selected = !state.showingEmptyFolders && state.activeCategory == category
                    val label = if (category == FileCategory.LARGE_FILES) {
                        "${stringResource(categoryLabelRes(category))} > 50MB"
                    } else {
                        stringResource(categoryLabelRes(category))
                    }
                    FilterChip(
                        selected = selected,
                        onClick = { onSelectCategory(category) },
                        label = { Text(label) },
                        leadingIcon = {
                            Icon(
                                painter = painterResource(categoryIconRes(category)),
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                        },
                        shape = CircleShape,
                    )
                }

                item(key = "EMPTY_FOLDERS", contentType = "category_chip") {
                    FilterChip(
                        selected = state.showingEmptyFolders,
                        onClick = onSelectEmptyFolders,
                        label = { Text(stringResource(R.string.cat_empty_folders)) },
                        leadingIcon = {
                            Icon(
                                painter = painterResource(R.drawable.ic_cleaning),
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                        },
                        shape = CircleShape,
                    )
                }
            }

            // Summary + Clean empty folders + View toggle bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(R.string.items_count, items.size),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontWeight = FontWeight.Medium,
                )

                if (state.activeCategory == FileCategory.LARGE_FILES) {
                    Text(
                        text = "· ${stringResource(R.string.large_files_hint)}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                Spacer(modifier = Modifier.weight(1f))

                if (state.showingEmptyFolders && items.isNotEmpty()) {
                    FilledTonalButton(
                        onClick = { onCleanAllEmptyFolders(items) },
                        shape = CircleShape,
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_cleaning),
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.size(6.dp))
                        Text(
                            text = stringResource(R.string.clean_empty_folders),
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                }

                IconButton(onClick = onToggleViewMode) {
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
            }

            // Content inside PullToRefreshBox
            PullToRefreshBox(
                isRefreshing = state.isLoading && items.isNotEmpty(),
                onRefresh = onRefresh,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            ) {
                when {
                    state.isLoading && items.isEmpty() -> {
                        ExpressiveLoadingView(modifier = Modifier.fillMaxSize())
                    }

                    items.isEmpty() -> {
                        Box(
                            modifier = Modifier.fillMaxSize(),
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
                                                if (state.showingEmptyFolders) {
                                                    R.drawable.ic_cleaning
                                                } else {
                                                    state.activeCategory?.let { categoryIconRes(it) }
                                                        ?: R.drawable.ic_category
                                                },
                                            ),
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.size(32.dp),
                                        )
                                    }
                                }
                                Text(
                                    text = stringResource(R.string.no_search_results),
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }

                    else -> {
                        AnimatedContent(
                            targetState = state.viewMode,
                            transitionSpec = { fadeIn() togetherWith fadeOut() },
                            label = "categoryViewMode",
                        ) { mode ->
                            when (mode) {
                                ViewMode.LIST -> {
                                    LazyColumn(
                                        modifier = Modifier.fillMaxSize(),
                                        contentPadding = PaddingValues(
                                            start = 16.dp,
                                            end = 16.dp,
                                            top = 6.dp,
                                            bottom = 120.dp,
                                        ),
                                        verticalArrangement = Arrangement.spacedBy(2.dp),
                                    ) {
                                        itemsIndexed(
                                            items = items,
                                            key = { _, item -> item.path },
                                            contentType = { _, item -> if (item.isDirectory) "dir_row" else "file_row" },
                                        ) { index, item ->
                                            val isSelected = item.path in state.selectedPaths
                                            FileListRow(
                                                item = item,
                                                selected = isSelected,
                                                selectionMode = selectionMode,
                                                shape = groupedItemShape(index, items.size),
                                                onClick = {
                                                    if (selectionMode) {
                                                        onToggleSelection(item.path)
                                                    } else {
                                                        onOpenItem(item, items)
                                                    }
                                                },
                                                onLongClick = { onToggleSelection(item.path) },
                                                onMoreClick = { onMoreClick(item) },
                                            )
                                        }
                                    }
                                }

                                ViewMode.GRID -> {
                                    LazyVerticalGrid(
                                        columns = GridCells.Adaptive(minSize = 148.dp),
                                        modifier = Modifier.fillMaxSize(),
                                        contentPadding = PaddingValues(
                                            start = 16.dp,
                                            end = 16.dp,
                                            top = 6.dp,
                                            bottom = 120.dp,
                                        ),
                                        verticalArrangement = Arrangement.spacedBy(10.dp),
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    ) {
                                        items(
                                            items = items,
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
                                                        onOpenItem(item, items)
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

        // Floating Selection Toolbar
        AnimatedVisibility(
            visible = selectionMode,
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
                onSelectAll = { onSelectAll(items.map { it.path }) },
                onClear = onClearSelection,
                onExtract = singleArchiveSelected?.let { archive ->
                    { onExtractSelected(archive) }
                },
            )
        }
    }
}
