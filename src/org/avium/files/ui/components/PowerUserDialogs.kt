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

package org.avium.files.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.avium.files.R
import org.avium.files.data.ConflictResolution
import org.avium.files.data.FileItem
import org.avium.files.data.InstalledAppItem
import org.avium.files.data.KernelMountEntry
import org.avium.files.data.PasteConflictPrompt
import org.avium.files.ui.theme.ExpressiveShapes
import org.avium.files.ui.theme.formatBytes
import org.avium.files.ui.theme.safeFormatString
import java.util.Locale

// =============================================================================
// 1. Archive Password Dialog
// =============================================================================

@Composable
fun ArchivePasswordDialog(
    archiveName: String,
    wrongPassword: Boolean,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var password by remember(archiveName, wrongPassword) { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }
    val focusRequester = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        focusRequester.requestFocus()
    }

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
                    painter = painterResource(R.drawable.ic_shield),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.size(24.dp),
                )
            }
        },
        title = {
            Text(
                text = stringResource(R.string.archive_password_title),
                style = MaterialTheme.typography.headlineSmall,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = archiveName,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (wrongPassword) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.errorContainer,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = stringResource(R.string.archive_password_wrong),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        )
                    }
                }
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text(stringResource(R.string.archive_password_hint)) },
                    singleLine = true,
                    isError = wrongPassword && password.isEmpty(),
                    visualTransformation = if (showPassword) {
                        VisualTransformation.None
                    } else {
                        PasswordVisualTransformation()
                    },
                    trailingIcon = {
                        IconButton(onClick = { showPassword = !showPassword }) {
                            Icon(
                                painter = painterResource(
                                    if (showPassword) R.drawable.ic_visibility_off else R.drawable.ic_visibility,
                                ),
                                contentDescription = null,
                            )
                        }
                    },
                    shape = RoundedCornerShape(16.dp),
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Password,
                        imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(
                        onDone = {
                            if (password.isNotEmpty()) onConfirm(password)
                        },
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(focusRequester),
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { if (password.isNotEmpty()) onConfirm(password) },
                enabled = password.isNotEmpty(),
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

// =============================================================================
// 2. Paste Conflict Resolution Dialog
// =============================================================================

@Composable
fun PasteConflictDialog(
    prompt: PasteConflictPrompt,
    onResolve: (ConflictResolution, applyAll: Boolean) -> Unit,
    onCancel: () -> Unit,
) {
    var applyAll by remember(prompt.destPath) { mutableStateOf(false) }

    val message = safeFormatString(
        resId = R.string.conflict_message,
        fallback = "\"${prompt.itemName}\" already exists in the destination folder.",
        prompt.itemName,
    )

    AlertDialog(
        onDismissRequest = onCancel,
        shape = ExpressiveShapes.DialogShape,
        icon = {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(MaterialTheme.colorScheme.tertiaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painter = painterResource(
                        if (prompt.isDirectory) R.drawable.ic_folder else R.drawable.ic_copy,
                    ),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onTertiaryContainer,
                    modifier = Modifier.size(24.dp),
                )
            }
        },
        title = {
            Text(
                text = stringResource(R.string.conflict_title),
                style = MaterialTheme.typography.headlineSmall,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (prompt.isDirectory) {
                        ConflictOptionButton(
                            label = stringResource(R.string.conflict_merge),
                            iconRes = R.drawable.ic_folder_open,
                            primary = true,
                            onClick = { onResolve(ConflictResolution.MERGE, applyAll) },
                        )
                    }
                    ConflictOptionButton(
                        label = stringResource(R.string.conflict_replace),
                        iconRes = R.drawable.ic_refresh,
                        primary = !prompt.isDirectory,
                        onClick = { onResolve(ConflictResolution.REPLACE, applyAll) },
                    )
                    ConflictOptionButton(
                        label = stringResource(R.string.conflict_rename),
                        iconRes = R.drawable.ic_rename,
                        primary = false,
                        onClick = { onResolve(ConflictResolution.RENAME, applyAll) },
                    )
                    ConflictOptionButton(
                        label = stringResource(R.string.conflict_skip),
                        iconRes = R.drawable.ic_chevron_right,
                        primary = false,
                        onClick = { onResolve(ConflictResolution.SKIP, applyAll) },
                    )
                }

                if (prompt.remainingCount > 1) {
                    Surface(
                        onClick = { applyAll = !applyAll },
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(
                                checked = applyAll,
                                onCheckedChange = { applyAll = it },
                            )
                            Text(
                                text = stringResource(R.string.conflict_apply_all),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onCancel) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )
}

@Composable
private fun ConflictOptionButton(
    label: String,
    iconRes: Int,
    primary: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(14.dp),
        color = if (primary) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh
        },
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = null,
                tint = if (primary) {
                    MaterialTheme.colorScheme.onPrimaryContainer
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (primary) FontWeight.SemiBold else FontWeight.Medium,
                color = if (primary) {
                    MaterialTheme.colorScheme.onPrimaryContainer
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
            )
        }
    }
}

// =============================================================================
// 3. Chmod / Chown / SELinux Dialog
// =============================================================================

private fun parseInitialOctalMode(item: FileItem): Int {
    val clean = item.permissions.trim()
    if (clean.length in 3..4 && clean.all { it in '0'..'7' }) {
        return clean.toIntOrNull(8)?.and(0x0FFF) ?: if (item.isDirectory) 0x1ED else 0x1A4
    }
    val nine = when {
        clean.length == 10 && clean[0] in charArrayOf('-', 'd', 'l', 'b', 'c', 'p', 's') -> clean.substring(1)
        clean.length == 9 -> clean
        else -> return if (item.isDirectory) 0x1ED else 0x1A4 // 0755 / 0644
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
    return mode
}

@Composable
fun ChmodChownDialog(
    item: FileItem,
    initialSelinuxContext: String = "",
    onApplyChmod: (modeInt: Int, recursive: Boolean) -> Unit,
    onApplyChown: (uid: Int, gid: Int, recursive: Boolean) -> Unit,
    onApplySelinux: (context: String) -> Unit,
    onDismiss: () -> Unit,
) {
    val initialMode = remember(item.path, item.permissions) { parseInitialOctalMode(item) }
    var modeBits by remember(item.path) { mutableIntStateOf(initialMode) }
    var octalText by remember(item.path) {
        mutableStateOf(String.format(Locale.US, "%04o", initialMode))
    }
    var recursive by remember(item.path) { mutableStateOf(false) }

    var uidText by remember(item.path, item.uid) {
        mutableStateOf(if (item.uid >= 0) item.uid.toString() else "0")
    }
    var gidText by remember(item.path, item.gid) {
        mutableStateOf(if (item.gid >= 0) item.gid.toString() else "0")
    }
    var selinuxText by remember(item.path, initialSelinuxContext) {
        mutableStateOf(initialSelinuxContext)
    }

    LaunchedEffect(initialSelinuxContext) {
        if (selinuxText.isBlank() && initialSelinuxContext.isNotBlank()) {
            selinuxText = initialSelinuxContext
        }
    }

    fun toggleBit(mask: Int) {
        val next = modeBits xor mask
        modeBits = next
        octalText = String.format(Locale.US, "%04o", next)
    }

    val parsedOctal = octalText.trim().takeIf { it.length in 3..4 && it.all { c -> c in '0'..'7' } }
        ?.toIntOrNull(8)
    val parsedUid = uidText.trim().toIntOrNull()?.takeIf { it >= 0 }
    val parsedGid = gidText.trim().toIntOrNull()?.takeIf { it >= 0 }

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = ExpressiveShapes.DialogShape,
        title = {
            Column {
                Text(
                    text = stringResource(R.string.chmod_title),
                    style = MaterialTheme.typography.headlineSmall,
                )
                Text(
                    text = item.name,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // 3x3 Permission Matrix + Special Bits
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Spacer(Modifier.weight(1.2f))
                            Text("R", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                            Text("W", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                            Text("X", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                        }
                        PermissionBitRow(
                            label = "Owner",
                            rChecked = (modeBits and 0x100) != 0,
                            wChecked = (modeBits and 0x080) != 0,
                            xChecked = (modeBits and 0x040) != 0,
                            onToggleR = { toggleBit(0x100) },
                            onToggleW = { toggleBit(0x080) },
                            onToggleX = { toggleBit(0x040) },
                        )
                        PermissionBitRow(
                            label = "Group",
                            rChecked = (modeBits and 0x020) != 0,
                            wChecked = (modeBits and 0x010) != 0,
                            xChecked = (modeBits and 0x008) != 0,
                            onToggleR = { toggleBit(0x020) },
                            onToggleW = { toggleBit(0x010) },
                            onToggleX = { toggleBit(0x008) },
                        )
                        PermissionBitRow(
                            label = "Other",
                            rChecked = (modeBits and 0x004) != 0,
                            wChecked = (modeBits and 0x002) != 0,
                            xChecked = (modeBits and 0x001) != 0,
                            onToggleR = { toggleBit(0x004) },
                            onToggleW = { toggleBit(0x002) },
                            onToggleX = { toggleBit(0x001) },
                        )
                        // Special bits: SUID / SGID / Sticky
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            SpecialBitCheck(
                                label = "SUID",
                                checked = (modeBits and 0x800) != 0,
                                onToggle = { toggleBit(0x800) },
                            )
                            SpecialBitCheck(
                                label = "SGID",
                                checked = (modeBits and 0x400) != 0,
                                onToggle = { toggleBit(0x400) },
                            )
                            SpecialBitCheck(
                                label = "Sticky",
                                checked = (modeBits and 0x200) != 0,
                                onToggle = { toggleBit(0x200) },
                            )
                        }
                    }
                }

                // Octal Mode Input
                OutlinedTextField(
                    value = octalText,
                    onValueChange = { raw ->
                        val cleaned = raw.filter { it in '0'..'7' }.take(4)
                        octalText = cleaned
                        if (cleaned.length in 3..4) {
                            cleaned.toIntOrNull(8)?.let { modeBits = it and 0x0FFF }
                        }
                    },
                    label = { Text(stringResource(R.string.chmod_octal_label)) },
                    singleLine = true,
                    isError = parsedOctal == null,
                    textStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth(),
                )

                if (item.isDirectory) {
                    Surface(
                        onClick = { recursive = !recursive },
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = stringResource(R.string.chmod_recursive),
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.weight(1f),
                            )
                            Switch(
                                checked = recursive,
                                onCheckedChange = { recursive = it },
                            )
                        }
                    }
                }

                // Owner UID / GID Section
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedTextField(
                                value = uidText,
                                onValueChange = { uidText = it.filter { c -> c.isDigit() } },
                                label = { Text(stringResource(R.string.chown_uid_label)) },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.weight(1f),
                            )
                            OutlinedTextField(
                                value = gidText,
                                onValueChange = { gidText = it.filter { c -> c.isDigit() } },
                                label = { Text(stringResource(R.string.chown_gid_label)) },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.weight(1f),
                            )
                        }
                        FilledTonalButton(
                            onClick = {
                                if (parsedUid != null && parsedGid != null) {
                                    onApplyChown(parsedUid, parsedGid, recursive)
                                }
                            },
                            enabled = parsedUid != null && parsedGid != null,
                            shape = ExpressiveShapes.PillShape,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("chown ${uidText.ifBlank { "-" }}:${gidText.ifBlank { "-" }}")
                        }
                    }
                }

                // SELinux Context Section
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedTextField(
                            value = selinuxText,
                            onValueChange = { selinuxText = it },
                            label = { Text(stringResource(R.string.selinux_context_label)) },
                            singleLine = true,
                            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        FilledTonalButton(
                            onClick = {
                                val trimmed = selinuxText.trim()
                                if (trimmed.isNotEmpty()) {
                                    onApplySelinux(trimmed)
                                }
                            },
                            enabled = selinuxText.trim().isNotEmpty(),
                            shape = ExpressiveShapes.PillShape,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("chcon")
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val m = parsedOctal ?: modeBits
                    onApplyChmod(m, recursive)
                },
                enabled = parsedOctal != null,
                shape = ExpressiveShapes.PillShape,
            ) {
                Text("chmod ${octalText.padStart(4, '0')}")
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
private fun PermissionBitRow(
    label: String,
    rChecked: Boolean,
    wChecked: Boolean,
    xChecked: Boolean,
    onToggleR: () -> Unit,
    onToggleW: () -> Unit,
    onToggleX: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.weight(1.2f),
        )
        Box(modifier = Modifier.weight(1f)) {
            Checkbox(checked = rChecked, onCheckedChange = { onToggleR() })
        }
        Box(modifier = Modifier.weight(1f)) {
            Checkbox(checked = wChecked, onCheckedChange = { onToggleW() })
        }
        Box(modifier = Modifier.weight(1f)) {
            Checkbox(checked = xChecked, onCheckedChange = { onToggleX() })
        }
    }
}

@Composable
private fun SpecialBitCheck(
    label: String,
    checked: Boolean,
    onToggle: () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onToggle)
            .padding(end = 4.dp),
    ) {
        Checkbox(checked = checked, onCheckedChange = { onToggle() })
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
        )
    }
}

// =============================================================================
// 4. Create Symlink Dialog
// =============================================================================

@Composable
fun CreateSymlinkDialog(
    currentDir: String,
    onConfirm: (target: String, linkName: String) -> Unit,
    onDismiss: () -> Unit,
) {
    var targetPath by remember { mutableStateOf("") }
    var linkName by remember { mutableStateOf("") }
    val focusRequester = remember { FocusRequester() }

    val cleanTarget = targetPath.trim()
    val cleanName = linkName.trim()
    val isValid = cleanTarget.isNotEmpty() &&
        cleanName.isNotEmpty() &&
        !cleanName.contains('/') &&
        cleanName != "." &&
        cleanName != ".."

    LaunchedEffect(Unit) {
        focusRequester.requestFocus()
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = ExpressiveShapes.DialogShape,
        title = {
            Text(
                text = stringResource(R.string.action_create_symlink),
                style = MaterialTheme.typography.headlineSmall,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = currentDir,
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    )
                }
                OutlinedTextField(
                    value = targetPath,
                    onValueChange = { targetPath = it },
                    label = { Text(stringResource(R.string.symlink_target_hint)) },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(focusRequester),
                )
                OutlinedTextField(
                    value = linkName,
                    onValueChange = { linkName = it },
                    label = { Text(stringResource(R.string.symlink_name_hint)) },
                    singleLine = true,
                    isError = cleanName.contains('/'),
                    shape = RoundedCornerShape(14.dp),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(
                        onDone = {
                            if (isValid) onConfirm(cleanTarget, cleanName)
                        },
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { if (isValid) onConfirm(cleanTarget, cleanName) },
                enabled = isValid,
                shape = ExpressiveShapes.PillShape,
            ) {
                Text(stringResource(R.string.action_create))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )
}

// =============================================================================
// 5. Batch Rename Dialog
// =============================================================================

private fun previewBatchRenamedName(
    item: FileItem,
    index: Int,
    prefix: String,
    suffix: String,
    findText: String,
    replaceText: String,
    startNumber: Int?,
): String {
    val (stem, ext) = if (item.isDirectory) {
        item.name to ""
    } else {
        val (s, e) = splitFilenameStemAndExt(item.name)
        s to if (e.isNotEmpty()) ".$e" else ""
    }
    val replacedStem = if (findText.isNotEmpty()) {
        stem.replace(findText, replaceText)
    } else {
        stem
    }
    val numPart = if (startNumber != null) {
        val seq = startNumber + index
        val baseBuilt = "$prefix$replacedStem$suffix"
        if (baseBuilt.isEmpty() || baseBuilt.endsWith('_') || baseBuilt.endsWith('-') || baseBuilt.endsWith(' ')) {
            "$seq"
        } else {
            "_$seq"
        }
    } else {
        ""
    }
    return "$prefix$replacedStem$suffix$numPart$ext"
}

@Composable
fun BatchRenameDialog(
    items: List<FileItem>,
    onConfirm: (prefix: String, suffix: String, findText: String, replaceText: String, startNumber: Int?) -> Unit,
    onDismiss: () -> Unit,
) {
    var prefix by remember { mutableStateOf("") }
    var suffix by remember { mutableStateOf("") }
    var findText by remember { mutableStateOf("") }
    var replaceText by remember { mutableStateOf("") }
    var enableNumbering by remember { mutableStateOf(false) }
    var startNumberText by remember { mutableStateOf("1") }

    val startNumber = if (enableNumbering) startNumberText.trim().toIntOrNull() ?: 1 else null
    val previewPairs = remember(items, prefix, suffix, findText, replaceText, startNumber) {
        items.take(3).mapIndexed { idx, item ->
            item.name to previewBatchRenamedName(item, idx, prefix, suffix, findText, replaceText, startNumber)
        }
    }
    val hasAnyRule = prefix.isNotEmpty() || suffix.isNotEmpty() || findText.isNotEmpty() || enableNumbering
    val hasInvalidChar = listOf(prefix, suffix, replaceText).any { s ->
        s.indexOfAny(charArrayOf('/', '\\', '*', '?', '"', '<', '>', '|', ':')) >= 0
    }
    val isValid = items.isNotEmpty() && hasAnyRule && !hasInvalidChar

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = ExpressiveShapes.DialogShape,
        title = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(R.string.action_batch_rename),
                    style = MaterialTheme.typography.headlineSmall,
                    modifier = Modifier.weight(1f),
                )
                Surface(
                    shape = ExpressiveShapes.PillShape,
                    color = MaterialTheme.colorScheme.primaryContainer,
                ) {
                    Text(
                        text = "${items.size}",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
                    )
                }
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = prefix,
                        onValueChange = { prefix = it },
                        label = { Text(stringResource(R.string.batch_rename_prefix)) },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = suffix,
                        onValueChange = { suffix = it },
                        label = { Text(stringResource(R.string.batch_rename_suffix)) },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.weight(1f),
                    )
                }

                OutlinedTextField(
                    value = findText,
                    onValueChange = { findText = it },
                    label = { Text(stringResource(R.string.batch_rename_find)) },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth(),
                )

                OutlinedTextField(
                    value = replaceText,
                    onValueChange = { replaceText = it },
                    label = { Text(stringResource(R.string.batch_rename_replace)) },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth(),
                )

                Surface(
                    onClick = { enableNumbering = !enableNumbering },
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.batch_rename_numbering),
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f),
                        )
                        Switch(
                            checked = enableNumbering,
                            onCheckedChange = { enableNumbering = it },
                        )
                    }
                }

                if (enableNumbering) {
                    OutlinedTextField(
                        value = startNumberText,
                        onValueChange = { startNumberText = it.filter { c -> c.isDigit() }.take(6) },
                        label = { Text("#") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                // Live Preview Card (first 3 renamed items)
                if (previewPairs.isNotEmpty()) {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.batch_rename_preview),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            previewPairs.forEach { (oldName, newName) ->
                                Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                                    Text(
                                        text = oldName,
                                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = "→ $newName",
                                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    if (isValid) {
                        onConfirm(prefix, suffix, findText, replaceText, startNumber)
                    }
                },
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

// =============================================================================
// 6. Installed Apps Backup Sheet
// =============================================================================

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun InstalledAppsBackupSheet(
    apps: List<InstalledAppItem>,
    isLoading: Boolean,
    includeSystem: Boolean,
    onToggleIncludeSystem: (Boolean) -> Unit,
    onBackupApp: (InstalledAppItem) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var query by remember { mutableStateOf("") }

    val filtered = remember(apps, query) {
        val q = query.trim().lowercase(Locale.ROOT)
        if (q.isEmpty()) {
            apps
        } else {
            apps.filter { app ->
                app.appName.lowercase(Locale.ROOT).contains(q) ||
                    app.packageName.lowercase(Locale.ROOT).contains(q)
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
                .fillMaxHeight(0.86f)
                .navigationBarsPadding()
                .padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = stringResource(R.string.apps_backup_title),
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = stringResource(R.string.apps_backup_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                singleLine = true,
                shape = RoundedCornerShape(16.dp),
                placeholder = { Text(stringResource(R.string.search_hint)) },
                leadingIcon = {
                    Icon(
                        painter = painterResource(R.drawable.ic_search),
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                    )
                },
                trailingIcon = if (query.isNotEmpty()) {
                    {
                        IconButton(onClick = { query = "" }) {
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

            Surface(
                onClick = { onToggleIncludeSystem(!includeSystem) },
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.apps_backup_include_system),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f),
                    )
                    Switch(
                        checked = includeSystem,
                        onCheckedChange = onToggleIncludeSystem,
                    )
                }
            }

            when {
                isLoading -> {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                        contentAlignment = Alignment.Center,
                    ) {
                        ExpressiveLoadingView()
                    }
                }

                filtered.isEmpty() -> {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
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
                            .weight(1f)
                            .fillMaxWidth(),
                        contentPadding = PaddingValues(bottom = 24.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(
                            items = filtered,
                            key = { it.packageName },
                            contentType = { "installed_app" },
                        ) { app ->
                            val isSplit = app.splitSourceDirs.isNotEmpty()
                            Surface(
                                shape = RoundedCornerShape(18.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 14.dp, vertical = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(40.dp)
                                            .clip(RoundedCornerShape(12.dp))
                                            .background(MaterialTheme.colorScheme.primaryContainer),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(
                                            painter = painterResource(R.drawable.ic_android_apk),
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                            modifier = Modifier.size(22.dp),
                                        )
                                    }
                                    Column(
                                        modifier = Modifier.weight(1f),
                                        verticalArrangement = Arrangement.spacedBy(2.dp),
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            Text(
                                                text = app.appName,
                                                style = MaterialTheme.typography.bodyLarge,
                                                fontWeight = FontWeight.SemiBold,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f, fill = false),
                                            )
                                            Surface(
                                                shape = ExpressiveShapes.PillShape,
                                                color = if (isSplit) {
                                                    MaterialTheme.colorScheme.tertiaryContainer
                                                } else {
                                                    MaterialTheme.colorScheme.secondaryContainer
                                                },
                                            ) {
                                                Text(
                                                    text = if (isSplit) "APKS" else "APK",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    fontWeight = FontWeight.Bold,
                                                    color = if (isSplit) {
                                                        MaterialTheme.colorScheme.onTertiaryContainer
                                                    } else {
                                                        MaterialTheme.colorScheme.onSecondaryContainer
                                                    },
                                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                                                )
                                            }
                                        }
                                        Text(
                                            text = app.packageName,
                                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        val meta = buildString {
                                            if (app.versionName.isNotBlank()) {
                                                append("v${app.versionName} · ")
                                            }
                                            append(formatBytes(app.totalSizeBytes))
                                        }
                                        Text(
                                            text = meta,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    FilledTonalButton(
                                        onClick = { onBackupApp(app) },
                                        shape = ExpressiveShapes.PillShape,
                                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                                    ) {
                                        Text(
                                            text = stringResource(R.string.apps_backup_btn),
                                            style = MaterialTheme.typography.labelMedium,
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
}

// =============================================================================
// 7. Kernel Mounts Sheet (/proc/mounts)
// =============================================================================

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun KernelMountsSheet(
    mounts: List<KernelMountEntry>,
    isLoading: Boolean,
    onRefresh: () -> Unit,
    onRemount: (mountPoint: String, readOnly: Boolean) -> Unit,
    onUnmount: (mountPoint: String) -> Unit,
    onBrowse: (mountPoint: String) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var query by remember { mutableStateOf("") }

    val filtered = remember(mounts, query) {
        val q = query.trim().lowercase(Locale.ROOT)
        if (q.isEmpty()) {
            mounts
        } else {
            mounts.filter { m ->
                m.mountPoint.lowercase(Locale.ROOT).contains(q) ||
                    m.source.lowercase(Locale.ROOT).contains(q) ||
                    m.fsType.lowercase(Locale.ROOT).contains(q) ||
                    m.loopBackingFile.lowercase(Locale.ROOT).contains(q)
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
                .fillMaxHeight(0.88f)
                .navigationBarsPadding()
                .padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = stringResource(R.string.kernel_mounts_title),
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = onRefresh) {
                    Icon(
                        painter = painterResource(R.drawable.ic_refresh),
                        contentDescription = null,
                    )
                }
            }

            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                singleLine = true,
                shape = RoundedCornerShape(16.dp),
                placeholder = { Text(stringResource(R.string.search_hint)) },
                leadingIcon = {
                    Icon(
                        painter = painterResource(R.drawable.ic_search),
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                    )
                },
                trailingIcon = if (query.isNotEmpty()) {
                    {
                        IconButton(onClick = { query = "" }) {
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

            when {
                isLoading -> {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                        contentAlignment = Alignment.Center,
                    ) {
                        ExpressiveLoadingView()
                    }
                }

                filtered.isEmpty() -> {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = stringResource(R.string.no_search_results),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                else -> {
                    LazyColumn(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                        contentPadding = PaddingValues(bottom = 24.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        itemsIndexed(
                            items = filtered,
                            key = { idx, m -> "${idx}_${m.mountPoint}_${m.source}" },
                            contentType = { _, _ -> "kernel_mount" },
                        ) { _, mount ->
                            Surface(
                                shape = RoundedCornerShape(18.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(14.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Text(
                                            text = mount.mountPoint,
                                            style = MaterialTheme.typography.titleSmall.copy(
                                                fontFamily = FontFamily.Monospace,
                                            ),
                                            fontWeight = FontWeight.Bold,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f),
                                        )
                                        Surface(
                                            shape = ExpressiveShapes.PillShape,
                                            color = if (mount.readOnly) {
                                                MaterialTheme.colorScheme.secondaryContainer
                                            } else {
                                                MaterialTheme.colorScheme.primaryContainer
                                            },
                                        ) {
                                            Text(
                                                text = if (mount.readOnly) "RO" else "RW",
                                                style = MaterialTheme.typography.labelSmall,
                                                fontWeight = FontWeight.Bold,
                                                color = if (mount.readOnly) {
                                                    MaterialTheme.colorScheme.onSecondaryContainer
                                                } else {
                                                    MaterialTheme.colorScheme.onPrimaryContainer
                                                },
                                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                            )
                                        }
                                        if (mount.fsType.isNotBlank()) {
                                            Surface(
                                                shape = ExpressiveShapes.PillShape,
                                                color = MaterialTheme.colorScheme.surfaceContainerHighest,
                                            ) {
                                                Text(
                                                    text = mount.fsType,
                                                    style = MaterialTheme.typography.labelSmall.copy(
                                                        fontFamily = FontFamily.Monospace,
                                                    ),
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                                )
                                            }
                                        }
                                    }

                                    Text(
                                        text = mount.source,
                                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )

                                    if (mount.loopBackingFile.isNotBlank()) {
                                        Surface(
                                            shape = RoundedCornerShape(10.dp),
                                            color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.65f),
                                            modifier = Modifier.fillMaxWidth(),
                                        ) {
                                            Text(
                                                text = "loop → ${mount.loopBackingFile}",
                                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                                color = MaterialTheme.colorScheme.onTertiaryContainer,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                            )
                                        }
                                    }

                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        FilledTonalButton(
                                            onClick = { onRemount(mount.mountPoint, !mount.readOnly) },
                                            shape = ExpressiveShapes.PillShape,
                                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                        ) {
                                            Text(
                                                text = stringResource(
                                                    if (mount.readOnly) {
                                                        R.string.kernel_mounts_remount_rw
                                                    } else {
                                                        R.string.kernel_mounts_remount_ro
                                                    },
                                                ),
                                                style = MaterialTheme.typography.labelMedium,
                                            )
                                        }
                                        OutlinedButton(
                                            onClick = { onBrowse(mount.mountPoint) },
                                            shape = ExpressiveShapes.PillShape,
                                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                        ) {
                                            Text(
                                                text = stringResource(R.string.tools_action_browse),
                                                style = MaterialTheme.typography.labelMedium,
                                            )
                                        }
                                        OutlinedButton(
                                            onClick = { onUnmount(mount.mountPoint) },
                                            shape = ExpressiveShapes.PillShape,
                                            colors = ButtonDefaults.outlinedButtonColors(
                                                contentColor = MaterialTheme.colorScheme.error,
                                            ),
                                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                        ) {
                                            Text(
                                                text = stringResource(R.string.kernel_mounts_unmount),
                                                style = MaterialTheme.typography.labelMedium,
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
    }
}
