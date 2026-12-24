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

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.avium.files.R
import org.avium.files.data.BookmarkItem
import org.avium.files.data.FileCategory
import org.avium.files.data.FileItem
import org.avium.files.data.StorageBreakdown
import org.avium.files.data.StorageVolumeItem
import org.avium.files.ui.FilesUiState
import org.avium.files.ui.components.ExpressiveLoadingView
import org.avium.files.ui.components.FileListRow
import org.avium.files.ui.components.StorageHeroCard
import org.avium.files.ui.theme.ExpressiveShapes
import org.avium.files.ui.theme.categoryIconRes
import org.avium.files.ui.theme.categoryToneColors
import org.avium.files.ui.theme.formatBytes
import org.avium.files.ui.theme.groupedItemShape

private val QuickCategories = listOf(
    FileCategory.IMAGES,
    FileCategory.VIDEOS,
    FileCategory.AUDIO,
    FileCategory.DOCUMENTS,
    FileCategory.APKS,
    FileCategory.ARCHIVES,
    FileCategory.DOWNLOADS,
    FileCategory.LARGE_FILES,
)

private val QuickCategoryRows = QuickCategories.chunked(2)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    state: FilesUiState,
    onRefresh: () -> Unit,
    onRequestAllFilesAccess: () -> Unit,
    onOpenVolume: (StorageVolumeItem) -> Unit,
    onOpenRootDirectory: () -> Unit = {},
    onOpenCategory: (FileCategory) -> Unit,
    onOpenBookmark: (BookmarkItem) -> Unit,
    onOpenFile: (FileItem, List<FileItem>) -> Unit,
    onFileMoreClick: (FileItem) -> Unit,
    onGlobalSearch: ((String) -> Unit)? = null,
    onRemoveBookmark: ((String) -> Unit)? = null,
    onOpenAppBackup: (() -> Unit)? = null,
    onOpenKernelMounts: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    var globalSearchQuery by remember { mutableStateOf("") }

    PullToRefreshBox(
        isRefreshing = state.isLoading && state.volumes.isNotEmpty(),
        onRefresh = onRefresh,
        modifier = modifier.fillMaxSize(),
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(top = 8.dp, bottom = 104.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            if (onGlobalSearch != null) {
                item(key = "global_search", contentType = "global_search") {
                    GlobalSearchBar(
                        query = globalSearchQuery,
                        onQueryChange = { globalSearchQuery = it },
                        onSubmit = {
                            val trimmed = globalSearchQuery.trim()
                            onGlobalSearch(trimmed)
                        },
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                }
            }

            if (!state.hasAllFilesAccess) {
                item(key = "permission_banner", contentType = "permission_banner") {
                    PermissionOnboardingCard(
                        onGrantClick = onRequestAllFilesAccess,
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                }
            }

            // Storage Volumes Carousel
            item(key = "storage_header", contentType = "section_header") {
                SectionHeader(
                    title = stringResource(R.string.storage_volumes),
                    trailing = if (state.volumes.size > 1) "${state.volumes.size}" else null,
                    modifier = Modifier.padding(horizontal = 20.dp),
                )
            }

            item(key = "storage_carousel", contentType = "storage_carousel") {
                when {
                    state.volumes.isEmpty() && state.isLoading -> {
                        ExpressiveLoadingView(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(180.dp),
                        )
                    }

                    state.volumes.isEmpty() && !state.isLoading -> {
                        EmptyVolumesCard(
                            hasPermission = state.hasAllFilesAccess,
                            onGrantClick = onRequestAllFilesAccess,
                            onRefreshClick = onRefresh,
                            modifier = Modifier.padding(horizontal = 16.dp),
                        )
                    }

                    state.volumes.size == 1 -> {
                        val vol = state.volumes.first()
                        StorageHeroCard(
                            volume = vol,
                            breakdown = if (vol.isPrimary) state.breakdown else null,
                            onClick = { onOpenVolume(vol) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp),
                        )
                    }

                    state.volumes.size > 1 -> {
                        val pagerState = rememberPagerState(pageCount = { state.volumes.size })
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            HorizontalPager(
                                state = pagerState,
                                contentPadding = PaddingValues(start = 16.dp, end = 36.dp),
                                pageSpacing = 12.dp,
                                modifier = Modifier.fillMaxWidth(),
                            ) { page ->
                                val vol = state.volumes[page]
                                StorageHeroCard(
                                    volume = vol,
                                    breakdown = if (vol.isPrimary) state.breakdown else null,
                                    onClick = { onOpenVolume(vol) },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                repeat(state.volumes.size) { index ->
                                    val active = pagerState.currentPage == index
                                    val dotColor by animateColorAsState(
                                        targetValue = if (active) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.outlineVariant
                                        },
                                        label = "pagerDot",
                                    )
                                    Box(
                                        modifier = Modifier
                                            .padding(horizontal = 3.dp)
                                            .height(6.dp)
                                            .width(if (active) 20.dp else 6.dp)
                                            .clip(CircleShape)
                                            .background(dotColor),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (state.capabilities.canBrowseRoot) {
                item(key = "root_fs_card", contentType = "root_fs_card") {
                    RootDirectoryShortcutCard(
                        onClick = onOpenRootDirectory,
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                }
            }

            val showAppBackup = onOpenAppBackup != null
            val showKernelMounts = state.capabilities.hasRoot && onOpenKernelMounts != null
            if (showAppBackup || showKernelMounts) {
                item(key = "quick_utilities", contentType = "quick_utilities") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        if (showAppBackup) {
                            QuickUtilityCard(
                                title = stringResource(R.string.apps_backup_title),
                                subtitle = stringResource(R.string.apps_backup_subtitle),
                                iconRes = R.drawable.ic_android_apk,
                                onClick = { onOpenAppBackup?.invoke() },
                                modifier = Modifier.weight(1f),
                            )
                        }
                        if (showKernelMounts) {
                            QuickUtilityCard(
                                title = stringResource(R.string.kernel_mounts_title),
                                subtitle = "/proc/mounts",
                                iconRes = R.drawable.ic_layers,
                                onClick = { onOpenKernelMounts?.invoke() },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }

            // Quick Categories 2-Column Expressive Grid
            item(key = "categories_header", contentType = "section_header") {
                SectionHeader(
                    title = stringResource(R.string.quick_categories),
                    modifier = Modifier.padding(horizontal = 20.dp),
                )
            }

            item(key = "categories_grid", contentType = "categories_grid") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    QuickCategoryRows.forEach { rowItems ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            rowItems.forEach { category ->
                                QuickCategoryTile(
                                    category = category,
                                    breakdown = state.breakdown,
                                    onClick = { onOpenCategory(category) },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            if (rowItems.size == 1) {
                                Spacer(modifier = Modifier.weight(1f))
                            }
                        }
                    }
                }
            }

            // Favorites / Bookmarks Pill Strip
            item(key = "favorites_header", contentType = "section_header") {
                SectionHeader(
                    title = stringResource(R.string.favorites),
                    trailing = if (state.bookmarks.isNotEmpty()) "${state.bookmarks.size}" else null,
                    modifier = Modifier.padding(horizontal = 20.dp),
                )
            }

            item(key = "favorites_strip", contentType = "favorites_strip") {
                if (state.bookmarks.isEmpty()) {
                    EmptyHintCard(
                        iconRes = R.drawable.ic_bookmark,
                        text = stringResource(R.string.no_favorites),
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                } else {
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        items(
                            items = state.bookmarks,
                            key = { it.path },
                            contentType = { "bookmark_pill" },
                        ) { bookmark ->
                            BookmarkPill(
                                bookmark = bookmark,
                                onClick = { onOpenBookmark(bookmark) },
                                onRemove = onRemoveBookmark?.let { removeCb ->
                                    { removeCb(bookmark.path) }
                                },
                            )
                        }
                    }
                }
            }

            // Recent Files Grouped List
            item(key = "recent_header", contentType = "section_header") {
                SectionHeader(
                    title = stringResource(R.string.recent_files),
                    trailing = if (state.recentFiles.isNotEmpty()) "${state.recentFiles.size}" else null,
                    modifier = Modifier.padding(horizontal = 20.dp),
                )
            }

            if (state.recentFiles.isEmpty()) {
                item(key = "recent_empty", contentType = "empty_hint") {
                    EmptyHintCard(
                        iconRes = R.drawable.ic_history,
                        text = stringResource(R.string.no_recent_files),
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                }
            } else {
                itemsIndexed(
                    items = state.recentFiles,
                    key = { _, item -> "recent_${item.path}" },
                    contentType = { _, item -> if (item.isDirectory) "dir_row" else "file_row" },
                ) { index, item ->
                    val topGap = if (index == 0) 0.dp else 2.dp
                    Box(
                        modifier = Modifier
                            .padding(horizontal = 16.dp)
                            .padding(top = topGap),
                    ) {
                        FileListRow(
                            item = item,
                            selected = false,
                            selectionMode = false,
                            shape = groupedItemShape(index, state.recentFiles.size),
                            onClick = { onOpenFile(item, state.recentFiles) },
                            onLongClick = { onFileMoreClick(item) },
                            onMoreClick = { onFileMoreClick(item) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionHeader(
    title: String,
    trailing: String? = null,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
        )
        if (!trailing.isNullOrBlank()) {
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.secondaryContainer,
                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
            ) {
                Text(
                    text = trailing,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 2.dp),
                )
            }
        }
    }
}

@Composable
private fun PermissionOnboardingCard(
    onGrantClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = ExpressiveShapes.HeroCardShape,
        color = MaterialTheme.colorScheme.primaryContainer,
        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        tonalElevation = 2.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier.size(48.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            painter = painterResource(R.drawable.ic_storage),
                            contentDescription = null,
                            modifier = Modifier.size(26.dp),
                        )
                    }
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = stringResource(R.string.grant_storage_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = stringResource(R.string.grant_storage_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.85f),
                    )
                }
            }
            Button(
                onClick = onGrantClick,
                shape = CircleShape,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                ),
                modifier = Modifier.align(Alignment.End),
            ) {
                Text(
                    text = stringResource(R.string.grant_storage_action),
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

@Composable
private fun QuickCategoryTile(
    category: FileCategory,
    breakdown: StorageBreakdown,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val (containerTone, contentTone) = categoryToneColors(category)
    val label = stringResource(categoryLabelRes(category))
    val subtitle = categorySubtitle(category, breakdown)

    Surface(
        modifier = modifier
            .clip(RoundedCornerShape(24.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        tonalElevation = 1.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = containerTone,
                contentColor = contentTone,
                modifier = Modifier.size(44.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        painter = painterResource(categoryIconRes(category)),
                        contentDescription = null,
                        modifier = Modifier.size(22.dp),
                    )
                }
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (subtitle.isNotEmpty()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun BookmarkPill(
    bookmark: BookmarkItem,
    onClick: () -> Unit,
    onRemove: (() -> Unit)? = null,
) {
    Surface(
        modifier = Modifier
            .clip(RoundedCornerShape(20.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
    ) {
        Row(
            modifier = Modifier.padding(
                start = 14.dp,
                end = if (onRemove != null) 6.dp else 14.dp,
                top = 8.dp,
                bottom = 8.dp,
            ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_bookmark_filled),
                contentDescription = null,
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = bookmark.label,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (onRemove != null) {
                IconButton(
                    onClick = onRemove,
                    modifier = Modifier.size(24.dp),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_close),
                        contentDescription = stringResource(R.string.action_unbookmark),
                        modifier = Modifier.size(15.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun GlobalSearchBar(
    query: String,
    onQueryChange: (String) -> Unit,
    onSubmit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    OutlinedTextField(
        value = query,
        onValueChange = onQueryChange,
        placeholder = {
            Text(
                text = stringResource(R.string.search_global_hint),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        singleLine = true,
        shape = RoundedCornerShape(28.dp),
        colors = OutlinedTextFieldDefaults.colors(
            focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            unfocusedBorderColor = Color.Transparent,
            focusedBorderColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.6f),
        ),
        leadingIcon = {
            Icon(
                painter = painterResource(R.drawable.ic_search),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
        },
        trailingIcon = {
            if (query.isNotEmpty()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { onQueryChange("") }) {
                        Icon(
                            painter = painterResource(R.drawable.ic_close),
                            contentDescription = stringResource(R.string.action_clear),
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    IconButton(onClick = onSubmit) {
                        Icon(
                            painter = painterResource(R.drawable.ic_chevron_right),
                            contentDescription = stringResource(R.string.search_global_hint),
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            } else {
                IconButton(onClick = onSubmit) {
                    Icon(
                        painter = painterResource(R.drawable.ic_chevron_right),
                        contentDescription = stringResource(R.string.search_global_hint),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        },
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { onSubmit() }),
        modifier = modifier.fillMaxWidth(),
    )
}

@Composable
private fun QuickUtilityCard(
    title: String,
    subtitle: String,
    iconRes: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier
            .clip(RoundedCornerShape(22.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(22.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        tonalElevation = 1.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.secondaryContainer,
                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.size(40.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        painter = painterResource(iconRes),
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (subtitle.isNotBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun EmptyVolumesCard(
    hasPermission: Boolean,
    onGrantClick: () -> Unit,
    onRefreshClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = ExpressiveShapes.HeroCardShape,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 18.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.size(44.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        painter = painterResource(R.drawable.ic_storage),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(22.dp),
                    )
                }
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = stringResource(
                        if (hasPermission) R.string.storage_volumes else R.string.grant_storage_title,
                    ),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = stringResource(
                        if (hasPermission) R.string.action_refresh else R.string.grant_storage_desc,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            OutlinedButton(
                onClick = if (hasPermission) onRefreshClick else onGrantClick,
                shape = CircleShape,
            ) {
                Text(
                    text = stringResource(
                        if (hasPermission) R.string.action_refresh else R.string.grant_storage_action,
                    ),
                )
            }
        }
    }
}

@Composable
private fun EmptyHintCard(
    iconRes: Int,
    text: String,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
            Text(
                text = text,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

fun categoryLabelRes(category: FileCategory): Int = when (category) {
    FileCategory.IMAGES -> R.string.cat_images
    FileCategory.VIDEOS -> R.string.cat_videos
    FileCategory.AUDIO -> R.string.cat_audio
    FileCategory.DOCUMENTS -> R.string.cat_documents
    FileCategory.APKS -> R.string.cat_apks
    FileCategory.ARCHIVES -> R.string.cat_archives
    FileCategory.DOWNLOADS -> R.string.cat_downloads
    FileCategory.LARGE_FILES -> R.string.cat_large_files
    FileCategory.RECENT -> R.string.cat_recent
    FileCategory.EMPTY_FOLDERS -> R.string.cat_empty_folders
}

@Composable
private fun categorySubtitle(category: FileCategory, breakdown: StorageBreakdown): String {
    val pair: Pair<Int, Long>? = when (category) {
        FileCategory.IMAGES -> breakdown.imagesCount to breakdown.imagesBytes
        FileCategory.VIDEOS -> breakdown.videosCount to breakdown.videosBytes
        FileCategory.AUDIO -> breakdown.audioCount to breakdown.audioBytes
        FileCategory.DOCUMENTS -> breakdown.documentsCount to breakdown.documentsBytes
        FileCategory.APKS -> breakdown.apksCount to breakdown.apksBytes
        FileCategory.ARCHIVES -> breakdown.archivesCount to breakdown.archivesBytes
        FileCategory.DOWNLOADS -> breakdown.downloadsCount to breakdown.downloadsBytes
        FileCategory.LARGE_FILES -> return "> 50 MB"
        FileCategory.RECENT, FileCategory.EMPTY_FOLDERS -> null
    }
    if (pair == null) return ""
    val (count, bytes) = pair
    return when {
        count > 0 && bytes > 0L -> "${stringResource(R.string.items_count, count)} · ${formatBytes(bytes)}"
        count > 0 -> stringResource(R.string.items_count, count)
        bytes > 0L -> formatBytes(bytes)
        else -> ""
    }
}

@Composable
private fun RootDirectoryShortcutCard(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(24.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.tertiaryContainer,
        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
        tonalElevation = 1.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.tertiary,
                contentColor = MaterialTheme.colorScheme.onTertiary,
                modifier = Modifier.size(44.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        painter = painterResource(R.drawable.ic_terminal),
                        contentDescription = null,
                        modifier = Modifier.size(22.dp),
                    )
                }
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.root_filesystem),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = stringResource(R.string.root_filesystem_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onTertiaryContainer.copy(alpha = 0.85f),
                )
            }
            Icon(
                painter = painterResource(R.drawable.ic_chevron_right),
                contentDescription = null,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}
