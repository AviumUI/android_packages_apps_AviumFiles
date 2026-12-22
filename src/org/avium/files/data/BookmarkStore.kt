// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0

package org.avium.files.data

import android.content.Context
import android.content.SharedPreferences
import android.os.Environment
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class BookmarkStore(context: Context) {

    private val appContext: Context = context.applicationContext

    private val prefs: SharedPreferences by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    @Volatile
    private var defaultsEnsured: Boolean = false

    fun getBookmarks(): List<BookmarkItem> {
        ensureDefaultBookmarks()
        val raw = prefs.getString(KEY_BOOKMARKS, null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            val list = ArrayList<BookmarkItem>(array.length())
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val path = obj.optString("path", "")
                val label = obj.optString("label", "")
                if (path.isNotBlank()) {
                    list.add(
                        BookmarkItem(
                            path = path,
                            label = label.ifBlank { File(path).name.ifBlank { path } },
                        ),
                    )
                }
            }
            list
        }.getOrDefault(emptyList())
    }

    fun isBookmarked(path: String): Boolean {
        return getBookmarks().any { it.path == path }
    }

    fun addBookmark(path: String, label: String = File(path).name): List<BookmarkItem> {
        val current = getBookmarks().toMutableList()
        if (current.none { it.path == path }) {
            val resolvedLabel = label.ifBlank { File(path).name.ifBlank { path } }
            current.add(BookmarkItem(path = path, label = resolvedLabel))
            saveBookmarks(current)
        }
        return current
    }

    fun removeBookmark(path: String): List<BookmarkItem> {
        val updated = getBookmarks().filterNot { it.path == path }
        saveBookmarks(updated)
        return updated
    }

    fun toggleBookmark(
        path: String,
        label: String = File(path).name,
    ): Pair<Boolean, List<BookmarkItem>> {
        return if (isBookmarked(path)) {
            false to removeBookmark(path)
        } else {
            true to addBookmark(path, label)
        }
    }

    private fun ensureDefaultBookmarks() {
        if (defaultsEnsured) return
        synchronized(this) {
            if (defaultsEnsured) return
            if (!prefs.getBoolean(KEY_INITIALIZED, false)) {
                val root = Environment.getExternalStorageDirectory()
                val defaults = listOf(
                    Environment.DIRECTORY_DOWNLOADS,
                    Environment.DIRECTORY_DCIM,
                    Environment.DIRECTORY_DOCUMENTS,
                ).mapNotNull { dirName ->
                    val dir = File(root, dirName)
                    if (dir.exists() && dir.isDirectory) {
                        BookmarkItem(path = dir.absolutePath, label = dir.name)
                    } else {
                        null
                    }
                }
                saveBookmarks(defaults)
                prefs.edit().putBoolean(KEY_INITIALIZED, true).apply()
            }
            defaultsEnsured = true
        }
    }

    private fun saveBookmarks(items: List<BookmarkItem>) {
        val array = JSONArray()
        for (item in items) {
            array.put(
                JSONObject().apply {
                    put("path", item.path)
                    put("label", item.label)
                },
            )
        }
        prefs.edit().putString(KEY_BOOKMARKS, array.toString()).apply()
    }

    companion object {
        private const val PREFS_NAME = "avium_files_bookmarks"
        private const val KEY_BOOKMARKS = "bookmarks_json"
        private const val KEY_INITIALIZED = "defaults_initialized"
    }
}
