/*
 * Copyright (C) 2026 AviumUI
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

package org.avium.files.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.widget.Toast
import androidx.annotation.DrawableRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.avium.files.R
import org.avium.files.data.FileItem
import org.avium.files.data.FileRepository
import org.avium.files.data.OtaBlockImageEngine
import org.avium.files.data.OperationProgress
import org.avium.files.data.SortField
import org.avium.files.data.SortOrder
import org.avium.files.data.ViewMode
import org.avium.files.ui.theme.ExpressiveShapes
import org.avium.files.ui.theme.fileIconRes
import org.avium.files.ui.theme.fileToneColors
import org.avium.files.ui.theme.formatBytes
import org.avium.files.ui.theme.formatDate
import org.avium.files.ui.theme.formatFullDateTime
import org.avium.files.ui.theme.groupedItemShape
import org.avium.files.ui.theme.safeFormatString
import java.io.File
import java.util.Locale

private val ILLEGAL_FILENAME_CHARS = charArrayOf('*', '?', '"', '<', '>', '|', ':', '\\', '/')

private val ARCHIVE_LIKE_EXTRA_EXTENSIONS = setOf(
    "jar", "aar", "war", "ipa", "deb", "rpm", "cab", "wim", "bin", "raw",
    "img", "simg", "iso", "ext4", "erofs", "f2fs", "squashfs", "dat", "br",
)

private fun hasIllegalFilenameChars(name: String): Boolean {
    return name.indexOfAny(ILLEGAL_FILENAME_CHARS) >= 0
}

@Composable
fun TextInputDialog(
    title: String,
    label: String,
    initialValue: String = "",
    confirmText: String,
    allowSlash: Boolean = false,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
    rejectIllegalChars: Boolean = false,
    disallowUnchanged: Boolean = false,
) {
    val initialSelectionEnd = remember(initialValue, allowSlash) {
        if (allowSlash) {
            initialValue.length
        } else {
            val dot = initialValue.lastIndexOf('.')
            if (dot > 0) dot else initialValue.length
        }
    }
    var fieldValue by remember(initialValue) {
        mutableStateOf(
            TextFieldValue(
                text = initialValue,
                selection = TextRange(0, initialSelectionEnd),
            ),
        )
    }
    val focusRequester = remember { FocusRequester() }
    val trimmed = fieldValue.text.trim()
    val hasBadChars = if (allowSlash) false else (trimmed.contains('/') || (rejectIllegalChars && hasIllegalFilenameChars(trimmed)))
    val isUnchanged = disallowUnchanged && trimmed == initialValue
    val isValid = if (allowSlash) {
        trimmed.isNotEmpty() && !isUnchanged
    } else {
        trimmed.isNotEmpty() && !hasBadChars && trimmed != "." && trimmed != ".." && !isUnchanged
    }

    LaunchedEffect(Unit) {
        focusRequester.requestFocus()
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = ExpressiveShapes.DialogShape,
        title = {
            Text(
                text = title,
                style = MaterialTheme.typography.headlineSmall,
            )
        },
        text = {
            OutlinedTextField(
                value = fieldValue,
                onValueChange = { fieldValue = it },
                label = { Text(label) },
                isError = hasBadChars,
                singleLine = true,
                shape = RoundedCornerShape(16.dp),
                trailingIcon = {
                    if (fieldValue.text.isNotEmpty()) {
                        IconButton(onClick = { fieldValue = TextFieldValue("") }) {
                            Icon(
                                painter = painterResource(R.drawable.ic_close),
                                contentDescription = stringResource(R.string.action_clear),
                            )
                        }
                    }
                },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(
                    onDone = {
                        if (isValid) onConfirm(trimmed)
                    },
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .focusRequester(focusRequester),
            )
        },
        confirmButton = {
            Button(
                onClick = { if (isValid) onConfirm(trimmed) },
                enabled = isValid,
                shape = ExpressiveShapes.PillShape,
            ) {
                Text(confirmText)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )
}

private val COMPOUND_EXTENSIONS = listOf(
    "new.dat.br", "new.dat",
    "tar.gz", "tar.bz2", "tar.xz", "tar.zst", "tar.lz4", "tar.lz", "tar.lzma",
)

fun splitFilenameStemAndExt(name: String): Pair<String, String> {
    if (name.isEmpty()) return "" to ""
    val lower = name.lowercase(Locale.ROOT)
    for (compound in COMPOUND_EXTENSIONS) {
        val suffix = ".$compound"
        if (lower.endsWith(suffix) && name.length > suffix.length) {
            val stem = name.substring(0, name.length - suffix.length)
            val ext = name.substring(name.length - compound.length)
            return stem to ext
        }
    }
    val dot = name.lastIndexOf('.')
    // Dotfiles like ".bashrc" (dot == 0) have no separate extension
    if (dot <= 0 || dot == name.lastIndex) {
        return name to ""
    }
    return name.substring(0, dot) to name.substring(dot + 1)
}

@Composable
fun RenameFileDialog(
    item: FileItem,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    if (item.isDirectory) {
        TextInputDialog(
            title = stringResource(R.string.dialog_rename_title),
            label = stringResource(R.string.dialog_name_hint),
            initialValue = item.name,
            confirmText = stringResource(R.string.action_rename),
            onConfirm = onConfirm,
            onDismiss = onDismiss,
            rejectIllegalChars = true,
            disallowUnchanged = true,
        )
        return
    }

    val (origStem, origExt) = remember(item.name) { splitFilenameStemAndExt(item.name) }
    var stemValue by remember(item.name) {
        mutableStateOf(
            TextFieldValue(
                text = origStem,
                selection = TextRange(0, origStem.length),
            ),
        )
    }
    var extValue by remember(item.name) { mutableStateOf(origExt) }
    val focusRequester = remember { FocusRequester() }

    val cleanStem = stemValue.text.trim()
    val cleanExt = extValue.trim().trimStart('.')
    val combined = if (cleanExt.isEmpty()) cleanStem else "$cleanStem.$cleanExt"
    val extChanged = !cleanExt.equals(origExt, ignoreCase = true)
    val hasBadChars = hasIllegalFilenameChars(combined)
    val isValid = cleanStem.isNotEmpty() &&
        combined != item.name &&
        !hasBadChars &&
        combined != "." &&
        combined != ".."

    LaunchedEffect(Unit) {
        focusRequester.requestFocus()
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = ExpressiveShapes.DialogShape,
        title = {
            Text(
                text = stringResource(R.string.dialog_rename_title),
                style = MaterialTheme.typography.headlineSmall,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = stemValue,
                    onValueChange = { stemValue = it },
                    label = { Text(stringResource(R.string.rename_stem_label)) },
                    isError = hasIllegalFilenameChars(cleanStem),
                    singleLine = true,
                    shape = RoundedCornerShape(16.dp),
                    trailingIcon = {
                        if (stemValue.text.isNotEmpty()) {
                            IconButton(onClick = { stemValue = TextFieldValue("") }) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_close),
                                    contentDescription = stringResource(R.string.action_clear),
                                )
                            }
                        }
                    },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(focusRequester),
                )

                OutlinedTextField(
                    value = extValue,
                    onValueChange = { extValue = it },
                    label = { Text(stringResource(R.string.rename_ext_label)) },
                    prefix = { Text(".", fontFamily = FontFamily.Monospace) },
                    isError = hasIllegalFilenameChars(cleanExt),
                    singleLine = true,
                    shape = RoundedCornerShape(16.dp),
                    trailingIcon = {
                        if (extValue.isNotEmpty()) {
                            IconButton(onClick = { extValue = "" }) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_close),
                                    contentDescription = stringResource(R.string.action_clear),
                                )
                            }
                        }
                    },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(
                        onDone = {
                            if (isValid) onConfirm(combined)
                        },
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )

                if (combined.isNotEmpty()) {
                    val previewResolved = safeFormatString(
                        resId = R.string.rename_full_preview,
                        fallback = combined,
                        combined,
                    )
                    val previewText = if (previewResolved.contains(combined)) {
                        previewResolved
                    } else {
                        "$previewResolved: $combined"
                    }
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = previewText,
                            style = MaterialTheme.typography.labelLarge.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                        )
                    }
                }

                if (extChanged) {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.tertiaryContainer,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_info),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onTertiaryContainer,
                                modifier = Modifier.size(18.dp),
                            )
                            Text(
                                text = stringResource(R.string.rename_ext_warning),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onTertiaryContainer,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { if (isValid) onConfirm(combined) },
                enabled = isValid,
                shape = ExpressiveShapes.PillShape,
            ) {
                Text(stringResource(R.string.action_rename))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )
}

@Composable
fun CompressDialog(
    initialName: String,
    onConfirm: (archiveName: String, format: String) -> Unit,
    onDismiss: () -> Unit,
) {
    val initialStem = remember(initialName) {
        val (stem, ext) = splitFilenameStemAndExt(initialName)
        if (ext.equals("zip", ignoreCase = true) || ext.equals("tar.gz", ignoreCase = true)) {
            stem
        } else {
            initialName
        }
    }
    var nameValue by remember(initialStem) {
        mutableStateOf(
            TextFieldValue(
                text = initialStem,
                selection = TextRange(0, initialStem.length),
            ),
        )
    }
    var selectedFormat by remember { mutableStateOf("zip") }
    val focusRequester = remember { FocusRequester() }

    val cleanBase = nameValue.text.trim()
        .removeSuffix(".tar.gz")
        .removeSuffix(".tgz")
        .removeSuffix(".zip")
        .trim()
    val finalName = if (cleanBase.isNotEmpty()) "$cleanBase.$selectedFormat" else ""
    val isValid = cleanBase.isNotEmpty() && !hasIllegalFilenameChars(cleanBase) && cleanBase != "." && cleanBase != ".."

    LaunchedEffect(Unit) {
        focusRequester.requestFocus()
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = ExpressiveShapes.DialogShape,
        title = {
            Text(
                text = stringResource(R.string.dialog_compress_title),
                style = MaterialTheme.typography.headlineSmall,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = nameValue,
                    onValueChange = { nameValue = it },
                    label = { Text(stringResource(R.string.dialog_name_hint)) },
                    singleLine = true,
                    shape = RoundedCornerShape(16.dp),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(
                        onDone = {
                            if (isValid) onConfirm(finalName, selectedFormat)
                        },
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(focusRequester),
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    FilterChip(
                        selected = selectedFormat == "zip",
                        onClick = { selectedFormat = "zip" },
                        shape = ExpressiveShapes.PillShape,
                        leadingIcon = if (selectedFormat == "zip") {
                            {
                                Icon(
                                    painter = painterResource(R.drawable.ic_check),
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        } else {
                            null
                        },
                        label = { Text(stringResource(R.string.compress_format_zip)) },
                        modifier = Modifier.weight(1f),
                    )
                    FilterChip(
                        selected = selectedFormat == "tar.gz",
                        onClick = { selectedFormat = "tar.gz" },
                        shape = ExpressiveShapes.PillShape,
                        leadingIcon = if (selectedFormat == "tar.gz") {
                            {
                                Icon(
                                    painter = painterResource(R.drawable.ic_check),
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        } else {
                            null
                        },
                        label = { Text(stringResource(R.string.compress_format_targz)) },
                        modifier = Modifier.weight(1f),
                    )
                }

                if (finalName.isNotEmpty()) {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = finalName,
                            style = MaterialTheme.typography.labelLarge.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { if (isValid) onConfirm(finalName, selectedFormat) },
                enabled = isValid,
                shape = ExpressiveShapes.PillShape,
            ) {
                Text(stringResource(R.string.action_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )
}

@Composable
fun ExtractDestinationDialog(
    item: FileItem,
    subfolderName: String,
    onExtractSubfolder: () -> Unit,
    onExtractHere: () -> Unit,
    onDismiss: () -> Unit,
    onChooseCustomDir: (() -> Unit)? = null,
) {
    val subfolderLabel = safeFormatString(
        resId = R.string.extract_into_subfolder,
        fallback = "Extract to \"$subfolderName/\" (Recommended)",
        subfolderName,
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = ExpressiveShapes.DialogShape,
        icon = {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(MaterialTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_unarchive),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.size(24.dp),
                )
            }
        },
        title = {
            Text(
                text = stringResource(R.string.dialog_extract_title),
                style = MaterialTheme.typography.headlineSmall,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = item.name,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )

                Surface(
                    onClick = onExtractSubfolder,
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.primaryContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_create_new_folder),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.size(22.dp),
                        )
                        Text(
                            text = subfolderLabel,
                            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                    }
                }

                Surface(
                    onClick = onExtractHere,
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_folder_open),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(22.dp),
                        )
                        Text(
                            text = stringResource(R.string.extract_into_current),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }

                if (onChooseCustomDir != null) {
                    Surface(
                        onClick = onChooseCustomDir,
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_folder),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(22.dp),
                            )
                            Text(
                                text = stringResource(R.string.action_extract_choose_folder),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )
}

@Composable
fun ConfirmDecompressOtaDialog(
    item: FileItem,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val isNewDatBr = OtaBlockImageEngine.isNewDatBrFile(item.name)
    val isNewDat = OtaBlockImageEngine.isNewDatFile(item.name)
    var siblingTransferList by remember(item.path) { mutableStateOf<File?>(null) }
    var checkedSibling by remember(item.path) { mutableStateOf(false) }
    var localFileExists by remember(item.path) { mutableStateOf(false) }

    LaunchedEffect(item.path, isNewDatBr, isNewDat) {
        checkedSibling = false
        val (exists, found) = withContext(Dispatchers.IO) {
            val file = File(item.path)
            val ok = runCatching { file.exists() }.getOrDefault(false)
            val sibling = if (ok && (isNewDatBr || isNewDat)) {
                runCatching { OtaBlockImageEngine.findSiblingTransferList(file) }.getOrNull()
            } else {
                null
            }
            ok to sibling
        }
        localFileExists = exists
        siblingTransferList = found
        checkedSibling = true
    }

    val prefix = remember(item.name) {
        when {
            isNewDatBr && item.name.length > ".new.dat.br".length -> item.name.dropLast(".new.dat.br".length)
            isNewDat && item.name.length > ".new.dat".length -> item.name.dropLast(".new.dat".length)
            OtaBlockImageEngine.isBrotliFile(item.name) && item.name.length > 3 -> item.name.dropLast(3)
            else -> item.name
        }
    }
    val expectedTransferName = "$prefix.transfer.list"
    val outputName = when {
        isNewDatBr -> if (siblingTransferList != null || !localFileExists) "$prefix.img" else "$prefix.new.dat"
        isNewDat -> "$prefix.img"
        else -> prefix.ifBlank { "${item.name}.out" }
    }
    // Only block Extract when we verified on a directly readable local path that the sibling transfer.list is absent.
    // On SAF/Root paths where File.exists() returns false, allow proceeding so the backend can resolve via SAF/root!
    val missingRequiredTransferList = isNewDat && checkedSibling && localFileExists && siblingTransferList == null

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = ExpressiveShapes.DialogShape,
        icon = {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(MaterialTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_unarchive),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.size(24.dp),
                )
            }
        },
        title = {
            Text(
                text = stringResource(R.string.dialog_decompress_ota_title),
                style = MaterialTheme.typography.headlineSmall,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = stringResource(
                        R.string.dialog_decompress_ota_source,
                        "${item.name} (${formatBytes(item.sizeBytes)})",
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = stringResource(R.string.dialog_decompress_ota_output, outputName),
                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if ((isNewDatBr || isNewDat) && checkedSibling && localFileExists) {
                    val statusBg = when {
                        siblingTransferList != null -> MaterialTheme.colorScheme.primaryContainer
                        missingRequiredTransferList -> MaterialTheme.colorScheme.errorContainer
                        else -> MaterialTheme.colorScheme.secondaryContainer
                    }
                    val statusFg = when {
                        siblingTransferList != null -> MaterialTheme.colorScheme.onPrimaryContainer
                        missingRequiredTransferList -> MaterialTheme.colorScheme.onErrorContainer
                        else -> MaterialTheme.colorScheme.onSecondaryContainer
                    }
                    val statusText = when {
                        siblingTransferList != null -> stringResource(
                            R.string.dialog_decompress_ota_transfer_found,
                            siblingTransferList!!.name,
                        )
                        isNewDatBr -> stringResource(
                            R.string.dialog_decompress_ota_transfer_missing_br,
                            expectedTransferName,
                        )
                        else -> stringResource(
                            R.string.dialog_decompress_ota_transfer_missing_dat,
                            expectedTransferName,
                        )
                    }
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = statusBg,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = statusText,
                            style = MaterialTheme.typography.bodySmall,
                            color = statusFg,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                enabled = !missingRequiredTransferList,
                shape = RoundedCornerShape(14.dp),
            ) {
                Text(stringResource(R.string.action_extract))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )
}

@Composable
fun ConfirmDeleteDialog(
    count: Int,
    firstName: String?,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val fallbackMsg = if (count == 1 && !firstName.isNullOrBlank()) {
        "Delete \"$firstName\" permanently?"
    } else {
        "Delete $count selected items permanently?"
    }
    val message = safeFormatString(
        resId = R.string.dialog_delete_message,
        fallback = fallbackMsg,
        count,
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = ExpressiveShapes.DialogShape,
        icon = {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(MaterialTheme.colorScheme.errorContainer),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_delete),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.size(24.dp),
                )
            }
        },
        title = {
            Text(
                text = stringResource(R.string.dialog_delete_title),
                style = MaterialTheme.typography.headlineSmall,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (count == 1 && !firstName.isNullOrBlank() && !message.contains(firstName)) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    ) {
                        Text(
                            text = firstName,
                            style = MaterialTheme.typography.labelLarge,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                shape = ExpressiveShapes.PillShape,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError,
                ),
            ) {
                Text(stringResource(R.string.action_delete))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SortAndViewSheet(
    sortField: SortField,
    sortOrder: SortOrder,
    viewMode: ViewMode,
    showHidden: Boolean,
    foldersFirst: Boolean,
    onSortField: (SortField) -> Unit,
    onSortOrder: (SortOrder) -> Unit,
    onViewMode: (ViewMode) -> Unit,
    onShowHidden: (Boolean) -> Unit,
    onFoldersFirst: (Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = ExpressiveShapes.SheetShape,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            Text(
                text = stringResource(R.string.sort_by),
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )

            // View Mode selector pills
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                ViewModeOptionCard(
                    label = stringResource(R.string.view_list),
                    iconRes = R.drawable.ic_list_view,
                    selected = viewMode == ViewMode.LIST,
                    onClick = { onViewMode(ViewMode.LIST) },
                    modifier = Modifier.weight(1f),
                )
                ViewModeOptionCard(
                    label = stringResource(R.string.view_grid),
                    iconRes = R.drawable.ic_grid_view,
                    selected = viewMode == ViewMode.GRID,
                    onClick = { onViewMode(ViewMode.GRID) },
                    modifier = Modifier.weight(1f),
                )
            }

            // Sort Field chips
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.sort_by),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val fields = listOf(
                        SortField.NAME to R.string.sort_name,
                        SortField.DATE to R.string.sort_date,
                        SortField.SIZE to R.string.sort_size,
                        SortField.TYPE to R.string.sort_type,
                    )
                    fields.forEach { (field, labelRes) ->
                        FilterChip(
                            selected = sortField == field,
                            onClick = { onSortField(field) },
                            shape = ExpressiveShapes.PillShape,
                            leadingIcon = if (sortField == field) {
                                {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_check),
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                            } else {
                                null
                            },
                            label = { Text(stringResource(labelRes)) },
                        )
                    }
                }
            }

            // Sort Order chips
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                FilterChip(
                    selected = sortOrder == SortOrder.ASC,
                    onClick = { onSortOrder(SortOrder.ASC) },
                    shape = ExpressiveShapes.PillShape,
                    modifier = Modifier.weight(1f),
                    label = { Text(stringResource(R.string.sort_asc)) },
                )
                FilterChip(
                    selected = sortOrder == SortOrder.DESC,
                    onClick = { onSortOrder(SortOrder.DESC) },
                    shape = ExpressiveShapes.PillShape,
                    modifier = Modifier.weight(1f),
                    label = { Text(stringResource(R.string.sort_desc)) },
                )
            }

            // Grouped display toggles
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                SheetToggleRow(
                    title = stringResource(R.string.folders_first),
                    iconRes = R.drawable.ic_folder,
                    checked = foldersFirst,
                    onCheckedChange = onFoldersFirst,
                    shape = groupedItemShape(0, 2),
                )
                SheetToggleRow(
                    title = stringResource(R.string.show_hidden),
                    iconRes = if (showHidden) R.drawable.ic_visibility else R.drawable.ic_visibility_off,
                    checked = showHidden,
                    onCheckedChange = onShowHidden,
                    shape = groupedItemShape(1, 2),
                )
            }
        }
    }
}

@Composable
private fun ViewModeOptionCard(
    label: String,
    @DrawableRes iconRes: Int,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        onClick = onClick,
        modifier = modifier,
        shape = RoundedCornerShape(18.dp),
        color = if (selected) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh
        },
        border = if (selected) {
            BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary)
        } else {
            null
        },
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = null,
                tint = if (selected) {
                    MaterialTheme.colorScheme.onPrimaryContainer
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                modifier = Modifier.size(20.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                color = if (selected) {
                    MaterialTheme.colorScheme.onPrimaryContainer
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
            )
        }
    }
}

@Composable
private fun SheetToggleRow(
    title: String,
    @DrawableRes iconRes: Int,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    shape: RoundedCornerShape,
) {
    Surface(
        onClick = { onCheckedChange(!checked) },
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(22.dp),
            )
            Spacer(Modifier.width(14.dp))
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            Switch(
                checked = checked,
                onCheckedChange = onCheckedChange,
            )
        }
    }
}

private data class MenuActionItem(
    val label: String,
    @DrawableRes val iconRes: Int,
    val destructive: Boolean = false,
    val onClick: () -> Unit,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FileItemMenuSheet(
    item: FileItem,
    isBookmarked: Boolean,
    isZip: Boolean,
    isText: Boolean,
    onOpen: () -> Unit,
    onOpenWith: () -> Unit,
    onOpenAsArchive: () -> Unit = {},
    canMountImage: Boolean = false,
    canInspectSuper: Boolean = false,
    canFsRepair: Boolean = false,
    onMountImage: () -> Unit = {},
    onInspectSuper: () -> Unit = {},
    onFsRepair: () -> Unit = {},
    onRename: () -> Unit,
    onCopy: () -> Unit,
    onMove: () -> Unit,
    onShare: () -> Unit,
    onCompress: () -> Unit,
    onExtract: () -> Unit,
    onToggleBookmark: () -> Unit,
    onCopyPath: () -> Unit = {},
    onProperties: () -> Unit,
    onDelete: () -> Unit,
    isArchiveEntry: Boolean = false,
    onDismiss: () -> Unit,
    onShowInFolder: (() -> Unit)? = null,
    onPermissions: (() -> Unit)? = null,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val (toneBg, toneFg) = fileToneColors(item)
    val canMutate = !isArchiveEntry && item.canWrite
    val extLower = item.extension.lowercase(Locale.ROOT)
    val canShowOpenAsArchive = isZip ||
        extLower.isBlank() ||
        FileRepository.isApkFile(item) ||
        FileRepository.isMountableImage(item) ||
        FileRepository.isOtaBlockOrBrFile(item) ||
        extLower in ARCHIVE_LIKE_EXTRA_EXTENSIONS ||
        (!FileRepository.isImageFile(item) &&
            !FileRepository.isAudioFile(item) &&
            !FileRepository.isVideoFile(item) &&
            (item.mimeType.isBlank() || item.mimeType == "application/octet-stream" || item.mimeType == "*/*"))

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
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // File Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(ExpressiveShapes.ThumbShape)
                        .background(toneBg),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painter = painterResource(fileIconRes(item)),
                        contentDescription = null,
                        tint = toneFg,
                        modifier = Modifier.size(24.dp),
                    )
                }
                Spacer(Modifier.width(14.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = item.name,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(2.dp))
                    val sub = buildString {
                        if (!item.isDirectory) {
                            append(formatBytes(item.sizeBytes))
                            append(" · ")
                        }
                        append(formatDate(item.lastModifiedMillis))
                    }
                    Text(
                        text = sub,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // Quick Action Tiles Row (hidden for read-only archive entries)
            if (!isArchiveEntry) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    QuickMenuTile(
                        label = stringResource(R.string.action_copy),
                        iconRes = R.drawable.ic_copy,
                        onClick = onCopy,
                        modifier = Modifier.weight(1f),
                    )
                    if (canMutate) {
                        QuickMenuTile(
                            label = stringResource(R.string.action_move),
                            iconRes = R.drawable.ic_cut,
                            onClick = onMove,
                            modifier = Modifier.weight(1f),
                        )
                        QuickMenuTile(
                            label = stringResource(R.string.action_rename),
                            iconRes = R.drawable.ic_rename,
                            onClick = onRename,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    if (!item.isDirectory) {
                        QuickMenuTile(
                            label = stringResource(R.string.action_share),
                            iconRes = R.drawable.ic_share,
                            onClick = onShare,
                            modifier = Modifier.weight(1f),
                        )
                    } else {
                        QuickMenuTile(
                            label = stringResource(R.string.action_open),
                            iconRes = R.drawable.ic_folder_open,
                            onClick = onOpen,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }

            // Grouped Action Rows
            val actions = if (isArchiveEntry) {
                buildList {
                    add(
                        MenuActionItem(
                            label = stringResource(R.string.action_open),
                            iconRes = if (item.isDirectory) R.drawable.ic_folder_open else R.drawable.ic_open_in_new,
                            onClick = onOpen,
                        ),
                    )
                    if (!item.isDirectory) {
                        add(
                            MenuActionItem(
                                label = stringResource(R.string.action_open_with),
                                iconRes = R.drawable.ic_open_in_new,
                                onClick = onOpenWith,
                            ),
                        )
                    }
                    add(
                        MenuActionItem(
                            label = stringResource(R.string.archive_extract_entry),
                            iconRes = R.drawable.ic_unarchive,
                            onClick = onExtract,
                        ),
                    )
                    add(
                        MenuActionItem(
                            label = stringResource(R.string.action_copy_path),
                            iconRes = R.drawable.ic_copy,
                            onClick = onCopyPath,
                        ),
                    )
                    add(
                        MenuActionItem(
                            label = stringResource(R.string.action_properties),
                            iconRes = R.drawable.ic_info,
                            onClick = onProperties,
                        ),
                    )
                }
            } else buildList {
                if (onShowInFolder != null) {
                    add(
                        MenuActionItem(
                            label = stringResource(R.string.action_show_in_folder),
                            iconRes = R.drawable.ic_folder_open,
                            onClick = onShowInFolder,
                        ),
                    )
                }
                if (!item.isDirectory) {
                    add(
                        MenuActionItem(
                            label = if (isText) {
                                stringResource(R.string.viewer_text_title)
                            } else {
                                stringResource(R.string.action_open)
                            },
                            iconRes = if (isText) R.drawable.ic_description else R.drawable.ic_open_in_new,
                            onClick = onOpen,
                        ),
                    )
                    add(
                        MenuActionItem(
                            label = stringResource(R.string.action_open_with),
                            iconRes = R.drawable.ic_open_in_new,
                            onClick = onOpenWith,
                        ),
                    )
                    if (canShowOpenAsArchive) {
                        add(
                            MenuActionItem(
                                label = stringResource(R.string.action_open_as_archive),
                                iconRes = R.drawable.ic_archive,
                                onClick = onOpenAsArchive,
                            ),
                        )
                    }
                    if (canMountImage) {
                        add(
                            MenuActionItem(
                                label = stringResource(R.string.action_mount_image),
                                iconRes = R.drawable.ic_disc,
                                onClick = onMountImage,
                            ),
                        )
                    }
                    if (canInspectSuper) {
                        add(
                            MenuActionItem(
                                label = stringResource(R.string.action_open_as_super),
                                iconRes = R.drawable.ic_layers,
                                onClick = onInspectSuper,
                            ),
                        )
                    }
                    if (canFsRepair) {
                        add(
                            MenuActionItem(
                                label = stringResource(R.string.action_fs_repair),
                                iconRes = R.drawable.ic_build,
                                onClick = onFsRepair,
                            ),
                        )
                    }
                }
                if (isZip || FileRepository.isOtaBlockOrBrFile(item)) {
                    add(
                        MenuActionItem(
                            label = stringResource(R.string.action_extract),
                            iconRes = R.drawable.ic_unarchive,
                            onClick = onExtract,
                        ),
                    )
                }
                add(
                    MenuActionItem(
                        label = stringResource(R.string.action_compress),
                        iconRes = R.drawable.ic_archive,
                        onClick = onCompress,
                    ),
                )
                if (item.isDirectory) {
                    add(
                        MenuActionItem(
                            label = stringResource(
                                if (isBookmarked) R.string.action_unbookmark else R.string.action_bookmark,
                            ),
                            iconRes = if (isBookmarked) R.drawable.ic_bookmark_filled else R.drawable.ic_bookmark,
                            onClick = onToggleBookmark,
                        ),
                    )
                }
                if (onPermissions != null) {
                    add(
                        MenuActionItem(
                            label = stringResource(R.string.action_permissions),
                            iconRes = R.drawable.ic_shield,
                            onClick = onPermissions,
                        ),
                    )
                }
                add(
                    MenuActionItem(
                        label = stringResource(R.string.action_copy_path),
                        iconRes = R.drawable.ic_copy,
                        onClick = onCopyPath,
                    ),
                )
                add(
                    MenuActionItem(
                        label = stringResource(R.string.action_properties),
                        iconRes = R.drawable.ic_info,
                        onClick = onProperties,
                    ),
                )
                if (canMutate) {
                    add(
                        MenuActionItem(
                            label = stringResource(R.string.action_delete),
                            iconRes = R.drawable.ic_delete,
                            destructive = true,
                            onClick = onDelete,
                        ),
                    )
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                actions.forEachIndexed { index, action ->
                    val shape = groupedItemShape(index, actions.size)
                    val bgColor = if (action.destructive) {
                        MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.6f)
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHigh
                    }
                    val fgColor = if (action.destructive) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    }

                    Surface(
                        onClick = action.onClick,
                        shape = shape,
                        color = bgColor,
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                painter = painterResource(action.iconRes),
                                contentDescription = null,
                                tint = fgColor,
                                modifier = Modifier.size(21.dp),
                            )
                            Spacer(Modifier.width(14.dp))
                            Text(
                                text = action.label,
                                style = MaterialTheme.typography.bodyLarge.copy(
                                    fontWeight = if (action.destructive) FontWeight.SemiBold else FontWeight.Medium,
                                ),
                                color = fgColor,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun QuickMenuTile(
    label: String,
    @DrawableRes iconRes: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        onClick = onClick,
        modifier = modifier,
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.72f),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 12.dp, horizontal = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.size(22.dp),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private fun formatPermissionsWithOctal(perms: String): String {
    val clean = perms.trim()
    if (clean.isEmpty()) return "—"
    if (clean.all { it in '0'..'7' } && clean.length in 3..4) {
        return clean.padStart(4, '0')
    }
    val nine = when {
        clean.length == 10 && clean[0] in charArrayOf('-', 'd', 'l', 'b', 'c', 'p', 's') -> clean.substring(1)
        clean.length == 9 -> clean
        else -> return clean
    }
    var mode = 0
    if (nine[0] == 'r') mode = mode or 0x100
    if (nine[1] == 'w') mode = mode or 0x080
    when (nine[2]) {
        'x' -> mode = mode or 0x040
        's' -> mode = mode or 0x840
        'S' -> mode = mode or 0x800
    }
    if (nine[3] == 'r') mode = mode or 0x020
    if (nine[4] == 'w') mode = mode or 0x010
    when (nine[5]) {
        'x' -> mode = mode or 0x008
        's' -> mode = mode or 0x408
        'S' -> mode = mode or 0x400
    }
    if (nine[6] == 'r') mode = mode or 0x004
    if (nine[7] == 'w') mode = mode or 0x002
    when (nine[8]) {
        'x' -> mode = mode or 0x001
        't' -> mode = mode or 0x201
        'T' -> mode = mode or 0x200
    }
    val octal = String.format(Locale.US, "%04o", mode)
    return "$clean ($octal)"
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FilePropertiesSheet(
    item: FileItem,
    computeDirSize: suspend (String) -> Pair<Long, Int>,
    computeHashes: suspend (String) -> Pair<String, String>,
    onDismiss: () -> Unit,
    computeChecksumsMap: (suspend (FileItem) -> Map<String, String>)? = null,
    loadSelinuxContext: (suspend (String) -> String)? = null,
    onOpenPermissions: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val (toneBg, toneFg) = fileToneColors(item)
    val isArchiveVirtual = item.path.startsWith("archive://")
    val displayPath = if (isArchiveVirtual) item.path.removePrefix("archive://") else item.path

    var dirStats by remember(item.path) { mutableStateOf<Pair<Long, Int>?>(null) }
    var computingDir by remember(item.path) { mutableStateOf(item.isDirectory && !isArchiveVirtual) }

    var checksums by remember(item.path) { mutableStateOf<Map<String, String>?>(null) }
    var computingHashes by remember(item.path) { mutableStateOf(false) }
    var checksumFailed by remember(item.path) { mutableStateOf(false) }
    var verifyInput by remember(item.path) { mutableStateOf("") }

    var selinuxContext by remember(item.path) { mutableStateOf("") }

    LaunchedEffect(item.path, item.isDirectory, isArchiveVirtual) {
        if (item.isDirectory && !isArchiveVirtual) {
            computingDir = true
            dirStats = runCatching { computeDirSize(item.path) }.getOrNull()
            computingDir = false
        } else {
            computingDir = false
        }
    }

    LaunchedEffect(item.path, isArchiveVirtual, loadSelinuxContext) {
        if (!isArchiveVirtual && loadSelinuxContext != null) {
            selinuxContext = runCatching { loadSelinuxContext(item.path).trim() }.getOrDefault("")
        } else {
            selinuxContext = ""
        }
    }

    fun copyToClipboard(toastText: String, value: String) {
        val cm = context.getSystemService(ClipboardManager::class.java)
        cm?.setPrimaryClip(ClipData.newPlainText(toastText, value))
        Toast.makeText(context, toastText, Toast.LENGTH_SHORT).show()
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
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                text = stringResource(R.string.prop_title),
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )

            // Header badge
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(ExpressiveShapes.ThumbShape)
                        .background(toneBg),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painter = painterResource(fileIconRes(item)),
                        contentDescription = null,
                        tint = toneFg,
                        modifier = Modifier.size(24.dp),
                    )
                }
                Spacer(Modifier.width(14.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = item.name,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    val mime = item.mimeType.ifBlank {
                        if (item.isDirectory) "inode/directory" else "application/octet-stream"
                    }
                    Text(
                        text = mime,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // Property rows
            val permLabel = stringResource(R.string.prop_permissions)
            val selinuxLabel = stringResource(R.string.selinux_context_label)
            val rows = buildList {
                add(Triple(stringResource(R.string.prop_path), displayPath, true))
                if (item.isSymlink && item.symlinkTarget.isNotBlank()) {
                    add(Triple("Symlink", "-> ${item.symlinkTarget}", true))
                }
                val typeDesc = when {
                    item.isDirectory && item.isSymlink -> "Folder (Symlink)"
                    item.isDirectory -> "Folder"
                    item.isSymlink -> "${item.extension.uppercase(Locale.ROOT).ifBlank { "File" }} (Symlink)"
                    item.extension.isNotBlank() -> "${item.extension.uppercase(Locale.ROOT)} · ${item.mimeType}"
                    else -> item.mimeType.ifBlank { "File" }
                }
                add(Triple(stringResource(R.string.prop_type), typeDesc, false))

                if (!item.isDirectory || !isArchiveVirtual) {
                    val sizeText = if (item.isDirectory) {
                        when {
                            computingDir -> stringResource(R.string.prop_calculating)
                            dirStats != null -> "${formatBytes(dirStats!!.first)} (${dirStats!!.first} B)"
                            else -> "—"
                        }
                    } else {
                        "${formatBytes(item.sizeBytes)} (${item.sizeBytes} B)"
                    }
                    add(Triple(stringResource(R.string.prop_size), sizeText, false))
                }

                if (item.isDirectory && !isArchiveVirtual) {
                    val itemsVal = when {
                        computingDir -> stringResource(R.string.prop_calculating)
                        dirStats != null -> safeFormatString(
                            R.string.items_count,
                            "${dirStats!!.second} items",
                            dirStats!!.second,
                        )
                        item.childCount >= 0 -> safeFormatString(
                            R.string.items_count,
                            "${item.childCount} items",
                            item.childCount,
                        )
                        else -> "—"
                    }
                    add(Triple(stringResource(R.string.prop_items), itemsVal, false))
                }

                add(Triple(stringResource(R.string.prop_modified), formatFullDateTime(item.lastModifiedMillis), false))
                add(Triple(permLabel, formatPermissionsWithOctal(item.permissions), false))
                if (item.uid >= 0 || item.gid >= 0) {
                    val uidStr = if (item.uid >= 0) item.uid.toString() else "—"
                    val gidStr = if (item.gid >= 0) item.gid.toString() else "—"
                    add(Triple("UID:GID", "$uidStr:$gidStr", false))
                }
                if (selinuxContext.isNotBlank()) {
                    add(Triple(selinuxLabel, selinuxContext, false))
                }
            }

            val pathCopiedMsg = stringResource(R.string.msg_path_copied)
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                rows.forEachIndexed { index, (label, value, copyable) ->
                    val useMono = copyable || label == permLabel || label == "UID:GID" || label == selinuxLabel
                    Surface(
                        shape = groupedItemShape(index, rows.size),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        modifier = if (copyable) {
                            Modifier.clickable { copyToClipboard(pathCopiedMsg, value) }
                        } else {
                            Modifier
                        },
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = label,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                if (copyable) {
                                    Surface(
                                        onClick = { copyToClipboard(pathCopiedMsg, value) },
                                        shape = ExpressiveShapes.PillShape,
                                        color = MaterialTheme.colorScheme.secondaryContainer,
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                                        ) {
                                            Icon(
                                                painter = painterResource(R.drawable.ic_copy),
                                                contentDescription = stringResource(R.string.action_copy_path),
                                                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                                modifier = Modifier.size(13.dp),
                                            )
                                            Text(
                                                text = stringResource(R.string.action_copy_path),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                            )
                                        }
                                    }
                                }
                            }
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = value,
                                style = if (useMono) {
                                    MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace)
                                } else {
                                    MaterialTheme.typography.bodyMedium
                                },
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }
            }

            // Edit Permissions (chmod / chown / SELinux) button
            if (!isArchiveVirtual && onOpenPermissions != null) {
                FilledTonalButton(
                    onClick = onOpenPermissions,
                    shape = ExpressiveShapes.PillShape,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_shield),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.action_permissions))
                }
            }

            // On-demand MD5 / SHA-1 / SHA-256 / CRC32 checksum & verifier section for real files
            if (!item.isDirectory && !isArchiveVirtual) {
                Surface(
                    shape = ExpressiveShapes.TileShape,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.prop_checksum),
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        when {
                            checksums != null && checksums!!.isNotEmpty() -> {
                                val map = checksums!!
                                map.forEach { (algo, digest) ->
                                    val copiedLabel = safeFormatString(
                                        resId = R.string.msg_checksum_copied,
                                        fallback = "$algo copied",
                                        algo,
                                    )
                                    ChecksumCopyBlock(
                                        algorithm = algo,
                                        digest = digest,
                                        onCopy = { copyToClipboard(copiedLabel, digest) },
                                    )
                                }

                                OutlinedTextField(
                                    value = verifyInput,
                                    onValueChange = { verifyInput = it },
                                    placeholder = {
                                        Text(
                                            text = stringResource(R.string.checksum_verify_hint),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    },
                                    singleLine = true,
                                    shape = RoundedCornerShape(14.dp),
                                    trailingIcon = if (verifyInput.isNotEmpty()) {
                                        {
                                            IconButton(onClick = { verifyInput = "" }) {
                                                Icon(
                                                    painter = painterResource(R.drawable.ic_close),
                                                    contentDescription = stringResource(R.string.action_clear),
                                                    modifier = Modifier.size(18.dp),
                                                )
                                            }
                                        }
                                    } else {
                                        null
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                )

                                val normalizedInput = verifyInput.trim().lowercase(Locale.ROOT).replace(" ", "")
                                if (normalizedInput.isNotEmpty()) {
                                    val matchedAlgo = map.entries.firstOrNull { (_, v) ->
                                        v.trim().lowercase(Locale.ROOT) == normalizedInput
                                    }?.key
                                    val isMatch = matchedAlgo != null
                                    val badgeBg = if (isMatch) Color(0xFF1B7A3E).copy(alpha = 0.16f) else MaterialTheme.colorScheme.errorContainer
                                    val badgeFg = if (isMatch) Color(0xFF1B7A3E) else MaterialTheme.colorScheme.onErrorContainer
                                    Surface(
                                        shape = RoundedCornerShape(12.dp),
                                        color = badgeBg,
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            Icon(
                                                painter = painterResource(
                                                    if (isMatch) R.drawable.ic_check else R.drawable.ic_close,
                                                ),
                                                contentDescription = null,
                                                tint = badgeFg,
                                                modifier = Modifier.size(18.dp),
                                            )
                                            Text(
                                                text = if (isMatch) {
                                                    "${stringResource(R.string.checksum_match)} ($matchedAlgo)"
                                                } else {
                                                    stringResource(R.string.checksum_mismatch)
                                                },
                                                style = MaterialTheme.typography.labelLarge,
                                                fontWeight = FontWeight.SemiBold,
                                                color = badgeFg,
                                            )
                                        }
                                    }
                                }
                            }
                            computingHashes -> {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    LinearProgressIndicator(
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(6.dp)
                                            .clip(ExpressiveShapes.PillShape),
                                    )
                                    Text(
                                        text = stringResource(R.string.prop_calculating),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                            else -> {
                                if (checksumFailed) {
                                    Surface(
                                        shape = RoundedCornerShape(12.dp),
                                        color = MaterialTheme.colorScheme.errorContainer,
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Text(
                                            text = stringResource(R.string.msg_checksum_failed),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onErrorContainer,
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                                        )
                                    }
                                }
                                FilledTonalButton(
                                    onClick = {
                                        computingHashes = true
                                        checksumFailed = false
                                        scope.launch {
                                            val result = runCatching {
                                                if (computeChecksumsMap != null) {
                                                    computeChecksumsMap(item)
                                                } else {
                                                    val pair = computeHashes(item.path)
                                                    linkedMapOf(
                                                        "MD5" to pair.first,
                                                        "SHA-256" to pair.second,
                                                    )
                                                }
                                            }.getOrNull()
                                            if (result != null && result.isNotEmpty()) {
                                                checksums = result
                                            } else {
                                                checksumFailed = true
                                            }
                                            computingHashes = false
                                        }
                                    },
                                    shape = ExpressiveShapes.PillShape,
                                ) {
                                    Text(stringResource(R.string.prop_calc_checksum))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ChecksumCopyBlock(
    algorithm: String,
    digest: String,
    onCopy: () -> Unit,
) {
    Surface(
        onClick = onCopy,
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = algorithm,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = digest,
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            Spacer(Modifier.width(8.dp))
            Icon(
                painter = painterResource(R.drawable.ic_copy),
                contentDescription = stringResource(R.string.action_copy),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun OperationProgressDialog(
    progress: OperationProgress,
) {
    val fraction = if (!progress.isIndeterminate) {
        progress.fraction.coerceIn(0f, 1f)
    } else {
        null
    }

    Dialog(
        onDismissRequest = {},
        properties = DialogProperties(
            dismissOnBackPress = false,
            dismissOnClickOutside = false,
        ),
    ) {
        Surface(
            shape = ExpressiveShapes.DialogShape,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = 6.dp,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                if (fraction != null) {
                    ContainedLoadingIndicator(progress = { fraction })
                } else {
                    ContainedLoadingIndicator()
                }

                Text(
                    text = progress.title.ifBlank { stringResource(R.string.progress_working) },
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )

                if (progress.currentItem.isNotBlank()) {
                    Text(
                        text = progress.currentItem,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                if (fraction != null) {
                    LinearProgressIndicator(
                        progress = { fraction },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(8.dp)
                            .clip(ExpressiveShapes.PillShape),
                    )
                    Text(
                        text = "${progress.completed} / ${progress.total}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(8.dp)
                            .clip(ExpressiveShapes.PillShape),
                    )
                }
            }
        }
    }
}
