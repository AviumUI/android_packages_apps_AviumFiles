// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0

package org.avium.files.data

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Immutable
data class UserPrefs(
    val sortField: SortField = SortField.NAME,
    val sortOrder: SortOrder = SortOrder.ASC,
    val viewMode: ViewMode = ViewMode.LIST,
    val showHidden: Boolean = false,
    val foldersFirst: Boolean = true,
    val zipCharset: String = "UTF-8",
    val keepClipboardOnCopy: Boolean = false,
)

class UserPrefsStore(context: Context) {

    private val appContext: Context = context.applicationContext

    private val prefs: SharedPreferences by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    suspend fun loadAsync(): UserPrefs = withContext(Dispatchers.IO) {
        load()
    }

    fun load(): UserPrefs {
        return UserPrefs(
            sortField = getSortField(),
            sortOrder = getSortOrder(),
            viewMode = getViewMode(),
            showHidden = getShowHidden(),
            foldersFirst = getFoldersFirst(),
            zipCharset = getZipCharset(),
            keepClipboardOnCopy = getKeepClipboardOnCopy(),
        )
    }

    fun save(snapshot: UserPrefs) {
        prefs.edit()
            .putString(KEY_SORT_FIELD, snapshot.sortField.name)
            .putString(KEY_SORT_ORDER, snapshot.sortOrder.name)
            .putString(KEY_VIEW_MODE, snapshot.viewMode.name)
            .putBoolean(KEY_SHOW_HIDDEN, snapshot.showHidden)
            .putBoolean(KEY_FOLDERS_FIRST, snapshot.foldersFirst)
            .putString(KEY_ZIP_CHARSET, snapshot.zipCharset.ifBlank { DEFAULT_ZIP_CHARSET })
            .putBoolean(KEY_KEEP_CLIPBOARD_ON_COPY, snapshot.keepClipboardOnCopy)
            .apply()
    }

    fun getSortField(): SortField {
        val raw = prefs.getString(KEY_SORT_FIELD, null) ?: return SortField.NAME
        return runCatching { SortField.valueOf(raw) }.getOrDefault(SortField.NAME)
    }

    fun setSortField(value: SortField) {
        prefs.edit().putString(KEY_SORT_FIELD, value.name).apply()
    }

    fun getSortOrder(): SortOrder {
        val raw = prefs.getString(KEY_SORT_ORDER, null) ?: return SortOrder.ASC
        return runCatching { SortOrder.valueOf(raw) }.getOrDefault(SortOrder.ASC)
    }

    fun setSortOrder(value: SortOrder) {
        prefs.edit().putString(KEY_SORT_ORDER, value.name).apply()
    }

    fun getViewMode(): ViewMode {
        val raw = prefs.getString(KEY_VIEW_MODE, null) ?: return ViewMode.LIST
        return runCatching { ViewMode.valueOf(raw) }.getOrDefault(ViewMode.LIST)
    }

    fun setViewMode(value: ViewMode) {
        prefs.edit().putString(KEY_VIEW_MODE, value.name).apply()
    }

    fun getShowHidden(): Boolean = prefs.getBoolean(KEY_SHOW_HIDDEN, false)

    fun setShowHidden(value: Boolean) {
        prefs.edit().putBoolean(KEY_SHOW_HIDDEN, value).apply()
    }

    fun getFoldersFirst(): Boolean = prefs.getBoolean(KEY_FOLDERS_FIRST, true)

    fun setFoldersFirst(value: Boolean) {
        prefs.edit().putBoolean(KEY_FOLDERS_FIRST, value).apply()
    }

    fun getZipCharset(): String =
        prefs.getString(KEY_ZIP_CHARSET, DEFAULT_ZIP_CHARSET)?.takeIf { it.isNotBlank() }
            ?: DEFAULT_ZIP_CHARSET

    fun setZipCharset(value: String) {
        prefs.edit().putString(KEY_ZIP_CHARSET, value.ifBlank { DEFAULT_ZIP_CHARSET }).apply()
    }

    fun getKeepClipboardOnCopy(): Boolean = prefs.getBoolean(KEY_KEEP_CLIPBOARD_ON_COPY, false)

    fun setKeepClipboardOnCopy(value: Boolean) {
        prefs.edit().putBoolean(KEY_KEEP_CLIPBOARD_ON_COPY, value).apply()
    }

    companion object {
        private const val PREFS_NAME = "avium_files_prefs"
        private const val KEY_SORT_FIELD = "sort_field"
        private const val KEY_SORT_ORDER = "sort_order"
        private const val KEY_VIEW_MODE = "view_mode"
        private const val KEY_SHOW_HIDDEN = "show_hidden"
        private const val KEY_FOLDERS_FIRST = "folders_first"
        private const val KEY_ZIP_CHARSET = "zip_charset"
        private const val KEY_KEEP_CLIPBOARD_ON_COPY = "keep_clipboard_on_copy"
        private const val DEFAULT_ZIP_CHARSET = "UTF-8"
    }
}
