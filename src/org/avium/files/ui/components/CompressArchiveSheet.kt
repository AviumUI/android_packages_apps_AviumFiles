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

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.avium.files.R
import org.avium.files.data.CompressFormat
import org.avium.files.data.CompressOptions
import org.avium.files.data.ErofsCompression
import org.avium.files.data.ErofsPackOptions
import org.avium.files.data.Ext4PackOptions
import org.avium.files.ui.theme.ExpressiveShapes
import org.avium.files.ui.theme.formatBytes
import java.util.Locale

sealed class CompressRequest {
    data class Archive(val archiveName: String, val options: CompressOptions) : CompressRequest()
    data class Brotli(val fileName: String, val quality: Int) : CompressRequest()
    data class NewDat(val baseName: String, val brotli: Boolean, val brotliQuality: Int) : CompressRequest()
    data class Erofs(val fileName: String, val options: ErofsPackOptions) : CompressRequest()
    data class Ext4(val fileName: String, val options: Ext4PackOptions) : CompressRequest()
}

private sealed class CompressOutputMode {
    data class ArchiveFormat(val format: CompressFormat) : CompressOutputMode()
    data object ErofsImage : CompressOutputMode()
    data object Ext4Image : CompressOutputMode()
    data object BrotliFile : CompressOutputMode()
    data object NewDatOta : CompressOutputMode()
    data object NewDatBrOta : CompressOutputMode()
}

private val KNOWN_ARCHIVE_EXTENSIONS = listOf(
    ".new.dat.br",
    ".new.dat",
    ".tar.gz",
    ".tar.bz2",
    ".tar.xz",
    ".tgz",
    ".tbz2",
    ".txz",
    ".7z",
    ".zip",
    ".tar",
    ".wim",
    ".simg",
    ".img",
    ".raw",
    ".br",
)

private fun stripKnownArchiveExtension(raw: String): String {
    var trimmed = raw.trim()
    val lower = trimmed.lowercase(Locale.ROOT)
    for (ext in KNOWN_ARCHIVE_EXTENSIONS) {
        if (lower.endsWith(ext) && trimmed.length > ext.length) {
            trimmed = trimmed.substring(0, trimmed.length - ext.length)
            break
        }
    }
    return trimmed.trim()
}

private fun stripTrailingBrotliExtension(raw: String): String {
    val trimmed = raw.trim()
    return if (trimmed.lowercase(Locale.ROOT).endsWith(".br") && trimmed.length > 3) {
        trimmed.dropLast(3).trim()
    } else {
        trimmed
    }
}

private data class CompressionLevelChoice(
    val level: Int,
    val labelRes: Int,
)

private val COMPRESSION_LEVEL_CHOICES = listOf(
    CompressionLevelChoice(0, R.string.compress_level_store),
    CompressionLevelChoice(1, R.string.compress_level_fastest),
    CompressionLevelChoice(3, R.string.compress_level_fast),
    CompressionLevelChoice(5, R.string.compress_level_normal),
    CompressionLevelChoice(7, R.string.compress_level_maximum),
    CompressionLevelChoice(9, R.string.compress_level_ultra),
)

private val BROTLI_QUALITY_CHOICES = listOf(1, 4, 6, 9, 11)

private val EROFS_CLUSTER_CHOICES = listOf(
    4096 to "4 KiB",
    8192 to "8 KiB",
    16384 to "16 KiB",
    32768 to "32 KiB",
    65536 to "64 KiB",
)

private fun erofsLevelChoices(compression: ErofsCompression): List<Int> = when (compression) {
    ErofsCompression.LZ4HC -> listOf(1, 3, 6, 9, 12)
    ErofsCompression.LZMA, ErofsCompression.DEFLATE -> listOf(1, 3, 6, 9)
    ErofsCompression.ZSTD -> listOf(1, 3, 6, 9, 15, 22)
    ErofsCompression.NONE, ErofsCompression.LZ4 -> emptyList()
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun CompressArchiveBottomSheet(
    itemCount: Int,
    defaultBaseName: String,
    singleSourceIsDir: Boolean = false,
    singleSourceIsImage: Boolean = false,
    singleSourceIsFile: Boolean = false,
    singleSourceFullName: String = "",
    supportedErofsAlgorithms: Set<ErofsCompression>? = null,
    sourceDirEstimateBytes: Long = -1L,
    onConfirm: (archiveName: String, options: CompressOptions) -> Unit = { _, _ -> },
    onConfirmRequest: ((CompressRequest) -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    val initialStem = remember(defaultBaseName) {
        stripKnownArchiveExtension(defaultBaseName).ifBlank { "Archive" }
    }
    var nameValue by remember(initialStem) {
        mutableStateOf(
            TextFieldValue(
                text = initialStem,
                selection = TextRange(0, initialStem.length),
            ),
        )
    }

    var selectedMode by remember {
        mutableStateOf<CompressOutputMode>(CompressOutputMode.ArchiveFormat(CompressFormat.SEVEN_Z))
    }

    // Standard archive state
    var selectedLevel by remember { mutableIntStateOf(5) }
    var selectedMethod by remember { mutableStateOf(CompressFormat.SEVEN_Z.methods.firstOrNull().orEmpty()) }
    var selectedThreads by remember { mutableIntStateOf(0) }
    var solidArchive by remember { mutableStateOf(true) }
    var password by remember { mutableStateOf("") }
    var confirmPassword by remember { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }
    var encryptHeaders by remember { mutableStateOf(false) }

    // Brotli / .new.dat.br state
    var brotliQuality by remember { mutableIntStateOf(6) }

    // EROFS state
    var erofsCompression by remember { mutableStateOf(ErofsCompression.LZ4HC) }
    var erofsLevel by remember { mutableIntStateOf(ErofsCompression.LZ4HC.defaultLevel) }
    var erofsThreads by remember { mutableIntStateOf(0) }
    var erofsClusterSize by remember { mutableIntStateOf(4096) }
    var erofsVolumeLabel by remember { mutableStateOf("") }
    var erofsLegacyCompress by remember { mutableStateOf(false) }
    var erofsForceRootUidGid by remember { mutableStateOf(true) }

    LaunchedEffect(supportedErofsAlgorithms) {
        val allowed = supportedErofsAlgorithms ?: return@LaunchedEffect
        if (erofsCompression != ErofsCompression.NONE && erofsCompression !in allowed) {
            val fallback = listOf(
                ErofsCompression.LZ4HC,
                ErofsCompression.LZ4,
                ErofsCompression.DEFLATE,
                ErofsCompression.LZMA,
                ErofsCompression.ZSTD,
                ErofsCompression.NONE,
            ).firstOrNull { it == ErofsCompression.NONE || it in allowed } ?: ErofsCompression.NONE
            erofsCompression = fallback
            erofsLevel = fallback.defaultLevel
        }
    }

    // EXT4 state
    var ext4SizeMbText by remember { mutableStateOf("") }
    var ext4VolumeLabel by remember { mutableStateOf("") }
    var ext4EnableJournal by remember { mutableStateOf(false) }
    var ext4ConvertToSparse by remember { mutableStateOf(false) }

    val availableCores = remember {
        Runtime.getRuntime().availableProcessors().coerceAtLeast(2)
    }
    val threadChoices = remember(availableCores) {
        listOf(0) + listOf(1, 2, 4, 8).filter { it <= availableCores }
    }

    val activeSuffix = when (val mode = selectedMode) {
        is CompressOutputMode.ArchiveFormat -> ".${mode.format.extension}"
        CompressOutputMode.ErofsImage -> ".img"
        CompressOutputMode.Ext4Image -> if (ext4ConvertToSparse) ".simg" else ".img"
        CompressOutputMode.BrotliFile -> ".br"
        CompressOutputMode.NewDatOta -> ".new.dat"
        CompressOutputMode.NewDatBrOta -> ".new.dat.br"
    }

    val cleanBase = when (selectedMode) {
        CompressOutputMode.BrotliFile -> stripTrailingBrotliExtension(nameValue.text)
        else -> stripKnownArchiveExtension(nameValue.text)
    }

    val finalName = if (cleanBase.isNotEmpty()) "$cleanBase$activeSuffix" else ""

    val ext4SizeValid = ext4SizeMbText.isBlank() ||
        ext4SizeMbText.trim().toLongOrNull()?.let { it >= 0L } == true

    val activeArchiveSupportsPassword = (selectedMode as? CompressOutputMode.ArchiveFormat)
        ?.format?.supportsPassword == true
    val passwordMismatch = activeArchiveSupportsPassword &&
        password.isNotBlank() &&
        confirmPassword != password

    val isValid = cleanBase.isNotEmpty() &&
        !cleanBase.contains('/') &&
        cleanBase != "." &&
        cleanBase != ".." &&
        !passwordMismatch &&
        (selectedMode != CompressOutputMode.Ext4Image || ext4SizeValid)

    fun switchMode(newMode: CompressOutputMode) {
        val prevMode = selectedMode
        selectedMode = newMode
        if (newMode is CompressOutputMode.ArchiveFormat) {
            selectedMethod = newMode.format.methods.firstOrNull().orEmpty()
        }
        val currentText = nameValue.text.trim()
        if (newMode == CompressOutputMode.BrotliFile) {
            if (singleSourceFullName.isNotBlank() &&
                (currentText == initialStem || currentText.isEmpty())
            ) {
                val brStem = stripTrailingBrotliExtension(singleSourceFullName)
                nameValue = TextFieldValue(text = brStem, selection = TextRange(brStem.length))
            }
        } else {
            val targetText = if (prevMode == CompressOutputMode.BrotliFile &&
                singleSourceFullName.isNotBlank() &&
                currentText == stripTrailingBrotliExtension(singleSourceFullName)
            ) {
                initialStem
            } else {
                stripKnownArchiveExtension(nameValue.text)
            }
            if (targetText != nameValue.text) {
                nameValue = TextFieldValue(
                    text = targetText,
                    selection = TextRange(targetText.length),
                )
            }
        }
    }

    fun submit() {
        if (!isValid) return
        val req: CompressRequest = when (val mode = selectedMode) {
            is CompressOutputMode.ArchiveFormat -> {
                val fmt = mode.format
                val effectivePassword = if (fmt.supportsPassword) password else ""
                val effectiveEncryptHeaders = fmt == CompressFormat.SEVEN_Z &&
                    effectivePassword.isNotBlank() &&
                    encryptHeaders
                CompressRequest.Archive(
                    archiveName = finalName,
                    options = CompressOptions(
                        format = fmt,
                        level = if (fmt.supportsLevel) selectedLevel else 0,
                        threads = if (fmt.supportsThreads) selectedThreads else 1,
                        method = if (fmt.methods.isNotEmpty()) selectedMethod else "",
                        solid = fmt.supportsSolid && solidArchive,
                        password = effectivePassword,
                        encryptHeaders = effectiveEncryptHeaders,
                    ),
                )
            }

            CompressOutputMode.BrotliFile -> CompressRequest.Brotli(
                fileName = finalName,
                quality = brotliQuality,
            )

            CompressOutputMode.NewDatOta -> CompressRequest.NewDat(
                baseName = cleanBase,
                brotli = false,
                brotliQuality = brotliQuality,
            )

            CompressOutputMode.NewDatBrOta -> CompressRequest.NewDat(
                baseName = cleanBase,
                brotli = true,
                brotliQuality = brotliQuality,
            )

            CompressOutputMode.ErofsImage -> CompressRequest.Erofs(
                fileName = finalName,
                options = ErofsPackOptions(
                    compression = erofsCompression,
                    compressionLevel = if (erofsCompression.maxLevel > 0) erofsLevel else 0,
                    threads = erofsThreads,
                    clusterSizeBytes = erofsClusterSize,
                    volumeLabel = erofsVolumeLabel.trim(),
                    legacyCompress = erofsLegacyCompress,
                    forceRootUidGid = erofsForceRootUidGid,
                ),
            )

            CompressOutputMode.Ext4Image -> CompressRequest.Ext4(
                fileName = finalName,
                options = Ext4PackOptions(
                    sizeMb = ext4SizeMbText.trim().toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
                    volumeLabel = ext4VolumeLabel.trim(),
                    enableJournal = ext4EnableJournal,
                    convertToSparse = ext4ConvertToSparse,
                ),
            )
        }
        if (onConfirmRequest != null) {
            onConfirmRequest(req)
        } else if (req is CompressRequest.Archive) {
            onConfirm(req.archiveName, req.options)
        }
    }

    val hasExtraImageOrOtaModes = singleSourceIsDir || singleSourceIsFile || singleSourceIsImage
    val isImagePackMode = selectedMode == CompressOutputMode.ErofsImage ||
        selectedMode == CompressOutputMode.Ext4Image

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = ExpressiveShapes.SheetShape,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                // Header
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.size(44.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                painter = painterResource(
                                    if (isImagePackMode) R.drawable.ic_disc else R.drawable.ic_archive,
                                ),
                                contentDescription = null,
                                modifier = Modifier.size(22.dp),
                            )
                        }
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.dialog_compress_title),
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = stringResource(R.string.compress_subtitle_items, itemCount),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                // Output Name + Live Output Filename Preview
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(
                        value = nameValue,
                        onValueChange = { nameValue = it },
                        label = { Text(stringResource(R.string.dialog_name_hint)) },
                        singleLine = true,
                        shape = RoundedCornerShape(16.dp),
                        suffix = {
                            Text(
                                text = activeSuffix,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.Medium,
                            )
                        },
                        trailingIcon = {
                            if (nameValue.text.isNotEmpty()) {
                                IconButton(onClick = { nameValue = TextFieldValue("") }) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_close),
                                        contentDescription = stringResource(R.string.action_clear),
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                        },
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { submit() }),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (finalName.isNotEmpty()) {
                        Text(
                            text = stringResource(R.string.compress_filename_preview, finalName),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 4.dp),
                        )
                    }
                }

                // Standard Archive Format Picker
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = stringResource(R.string.compress_format_label),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontWeight = FontWeight.SemiBold,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        CompressFormat.entries.forEach { fmt ->
                            ModeChoiceChip(
                                label = fmt.displayName,
                                selected = selectedMode == CompressOutputMode.ArchiveFormat(fmt),
                                onClick = { switchMode(CompressOutputMode.ArchiveFormat(fmt)) },
                            )
                        }
                    }
                }

                // Filesystem Image & OTA / Brotli Format Picker
                if (hasExtraImageOrOtaModes) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = stringResource(R.string.compress_image_ota_label),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontWeight = FontWeight.SemiBold,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            if (singleSourceIsDir) {
                                ModeChoiceChip(
                                    label = stringResource(R.string.compress_format_erofs),
                                    selected = selectedMode == CompressOutputMode.ErofsImage,
                                    onClick = { switchMode(CompressOutputMode.ErofsImage) },
                                )
                                ModeChoiceChip(
                                    label = stringResource(R.string.compress_format_ext4),
                                    selected = selectedMode == CompressOutputMode.Ext4Image,
                                    onClick = { switchMode(CompressOutputMode.Ext4Image) },
                                )
                            }
                            if (singleSourceIsFile) {
                                ModeChoiceChip(
                                    label = stringResource(R.string.compress_format_brotli),
                                    selected = selectedMode == CompressOutputMode.BrotliFile,
                                    onClick = { switchMode(CompressOutputMode.BrotliFile) },
                                )
                            }
                            if (singleSourceIsImage) {
                                ModeChoiceChip(
                                    label = stringResource(R.string.compress_format_new_dat),
                                    selected = selectedMode == CompressOutputMode.NewDatOta,
                                    onClick = { switchMode(CompressOutputMode.NewDatOta) },
                                )
                                ModeChoiceChip(
                                    label = stringResource(R.string.compress_format_new_dat_br),
                                    selected = selectedMode == CompressOutputMode.NewDatBrOta,
                                    onClick = { switchMode(CompressOutputMode.NewDatBrOta) },
                                )
                            }
                        }
                    }
                }

                // Mode-specific options
                when (val mode = selectedMode) {
                    is CompressOutputMode.ArchiveFormat -> {
                        val selectedFormat = mode.format

                        if (selectedFormat.supportsLevel) {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(
                                    text = stringResource(R.string.compress_level_label),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    COMPRESSION_LEVEL_CHOICES.forEach { choice ->
                                        ModeChoiceChip(
                                            label = "${stringResource(choice.labelRes)} (${choice.level})",
                                            selected = selectedLevel == choice.level,
                                            onClick = { selectedLevel = choice.level },
                                        )
                                    }
                                }
                            }
                        }

                        if (selectedFormat.methods.isNotEmpty()) {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(
                                    text = stringResource(R.string.compress_method_label),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    selectedFormat.methods.forEach { method ->
                                        ModeChoiceChip(
                                            label = method,
                                            selected = selectedMethod.equals(method, ignoreCase = true),
                                            onClick = { selectedMethod = method },
                                        )
                                    }
                                }
                            }
                        }

                        if (selectedFormat.supportsThreads) {
                            ThreadSelectorSection(
                                threadChoices = threadChoices,
                                availableCores = availableCores,
                                selectedThreads = selectedThreads,
                                onSelectThreads = { selectedThreads = it },
                            )
                        }

                        if (selectedFormat.supportsSolid) {
                            ToggleOptionCard(
                                title = stringResource(R.string.compress_solid_title),
                                description = stringResource(R.string.compress_solid_desc),
                                checked = solidArchive,
                                onCheckedChange = { solidArchive = it },
                            )
                        }

                        if (selectedFormat.supportsPassword) {
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                OutlinedTextField(
                                    value = password,
                                    onValueChange = {
                                        password = it
                                        if (it.isBlank()) confirmPassword = ""
                                    },
                                    label = { Text(stringResource(R.string.compress_password_label)) },
                                    singleLine = true,
                                    shape = RoundedCornerShape(16.dp),
                                    visualTransformation = if (showPassword) {
                                        VisualTransformation.None
                                    } else {
                                        PasswordVisualTransformation()
                                    },
                                    keyboardOptions = KeyboardOptions(
                                        keyboardType = KeyboardType.Password,
                                        imeAction = if (password.isNotBlank()) ImeAction.Next else ImeAction.Done,
                                    ),
                                    keyboardActions = KeyboardActions(onDone = { submit() }),
                                    trailingIcon = {
                                        IconButton(onClick = { showPassword = !showPassword }) {
                                            Icon(
                                                painter = painterResource(
                                                    if (showPassword) R.drawable.ic_visibility_off else R.drawable.ic_visibility,
                                                ),
                                                contentDescription = null,
                                                modifier = Modifier.size(20.dp),
                                            )
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                )

                                if (password.isNotBlank()) {
                                    OutlinedTextField(
                                        value = confirmPassword,
                                        onValueChange = { confirmPassword = it },
                                        label = { Text(stringResource(R.string.archive_password_confirm_hint)) },
                                        singleLine = true,
                                        isError = passwordMismatch,
                                        supportingText = if (passwordMismatch) {
                                            { Text(stringResource(R.string.archive_password_mismatch)) }
                                        } else {
                                            null
                                        },
                                        shape = RoundedCornerShape(16.dp),
                                        visualTransformation = if (showPassword) {
                                            VisualTransformation.None
                                        } else {
                                            PasswordVisualTransformation()
                                        },
                                        keyboardOptions = KeyboardOptions(
                                            keyboardType = KeyboardType.Password,
                                            imeAction = ImeAction.Done,
                                        ),
                                        keyboardActions = KeyboardActions(onDone = { submit() }),
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }

                                if (selectedFormat == CompressFormat.SEVEN_Z && password.isNotBlank()) {
                                    ToggleOptionCard(
                                        title = stringResource(R.string.compress_encrypt_headers_title),
                                        description = stringResource(R.string.compress_encrypt_headers_desc),
                                        checked = encryptHeaders,
                                        onCheckedChange = { encryptHeaders = it },
                                    )
                                }
                            }
                        }
                    }

                    CompressOutputMode.BrotliFile -> {
                        BrotliQualitySection(
                            selectedQuality = brotliQuality,
                            onSelectQuality = { brotliQuality = it },
                        )
                    }

                    CompressOutputMode.NewDatOta -> {
                        NewDatOutputsPreviewCard(
                            baseName = cleanBase.ifBlank { "output" },
                            brotli = false,
                        )
                    }

                    CompressOutputMode.NewDatBrOta -> {
                        BrotliQualitySection(
                            selectedQuality = brotliQuality,
                            onSelectQuality = { brotliQuality = it },
                        )
                        NewDatOutputsPreviewCard(
                            baseName = cleanBase.ifBlank { "output" },
                            brotli = true,
                        )
                    }

                    CompressOutputMode.ErofsImage -> {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                text = stringResource(R.string.compress_erofs_algo_label),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                fontWeight = FontWeight.SemiBold,
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                ErofsCompression.entries.forEach { comp ->
                                    val isSupported = supportedErofsAlgorithms == null ||
                                        comp == ErofsCompression.NONE ||
                                        comp in supportedErofsAlgorithms
                                    val label = if (comp == ErofsCompression.NONE) {
                                        stringResource(R.string.compress_erofs_algo_none)
                                    } else {
                                        comp.displayName
                                    }
                                    ModeChoiceChip(
                                        label = label,
                                        selected = erofsCompression == comp,
                                        enabled = isSupported,
                                        onClick = {
                                            erofsCompression = comp
                                            erofsLevel = comp.defaultLevel
                                        },
                                    )
                                }
                            }
                        }

                        val levelChoices = erofsLevelChoices(erofsCompression)
                        if (erofsCompression.maxLevel > 0 && levelChoices.isNotEmpty()) {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(
                                    text = stringResource(R.string.compress_level_label),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    levelChoices.forEach { lvl ->
                                        ModeChoiceChip(
                                            label = "$lvl",
                                            selected = erofsLevel == lvl,
                                            onClick = { erofsLevel = lvl },
                                        )
                                    }
                                }
                            }
                        }

                        ThreadSelectorSection(
                            threadChoices = threadChoices,
                            availableCores = availableCores,
                            selectedThreads = erofsThreads,
                            onSelectThreads = { erofsThreads = it },
                        )

                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                text = stringResource(R.string.compress_erofs_cluster_label),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                fontWeight = FontWeight.SemiBold,
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                EROFS_CLUSTER_CHOICES.forEach { (bytes, label) ->
                                    ModeChoiceChip(
                                        label = label,
                                        selected = erofsClusterSize == bytes,
                                        onClick = { erofsClusterSize = bytes },
                                    )
                                }
                            }
                        }

                        OutlinedTextField(
                            value = erofsVolumeLabel,
                            onValueChange = { erofsVolumeLabel = it },
                            label = { Text(stringResource(R.string.compress_volume_label_hint)) },
                            singleLine = true,
                            shape = RoundedCornerShape(16.dp),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                            keyboardActions = KeyboardActions(onDone = { submit() }),
                            modifier = Modifier.fillMaxWidth(),
                        )

                        ToggleOptionCard(
                            title = stringResource(R.string.compress_erofs_legacy_title),
                            description = stringResource(R.string.compress_erofs_legacy_desc),
                            checked = erofsLegacyCompress,
                            onCheckedChange = { erofsLegacyCompress = it },
                        )

                        ToggleOptionCard(
                            title = stringResource(R.string.compress_erofs_root_uid_title),
                            description = stringResource(R.string.compress_erofs_root_uid_desc),
                            checked = erofsForceRootUidGid,
                            onCheckedChange = { erofsForceRootUidGid = it },
                        )
                    }

                    CompressOutputMode.Ext4Image -> {
                        OutlinedTextField(
                            value = ext4SizeMbText,
                            onValueChange = { input ->
                                if (input.all { it.isDigit() }) {
                                    ext4SizeMbText = input
                                }
                            },
                            label = { Text(stringResource(R.string.compress_ext4_size_label)) },
                            placeholder = { Text(stringResource(R.string.compress_ext4_size_hint)) },
                            supportingText = if (sourceDirEstimateBytes > 0L) {
                                {
                                    Text(
                                        text = "~${formatBytes(sourceDirEstimateBytes)}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            } else {
                                null
                            },
                            singleLine = true,
                            isError = !ext4SizeValid,
                            shape = RoundedCornerShape(16.dp),
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Number,
                                imeAction = ImeAction.Next,
                            ),
                            modifier = Modifier.fillMaxWidth(),
                        )

                        OutlinedTextField(
                            value = ext4VolumeLabel,
                            onValueChange = { ext4VolumeLabel = it },
                            label = { Text(stringResource(R.string.compress_volume_label_hint)) },
                            singleLine = true,
                            shape = RoundedCornerShape(16.dp),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                            keyboardActions = KeyboardActions(onDone = { submit() }),
                            modifier = Modifier.fillMaxWidth(),
                        )

                        ToggleOptionCard(
                            title = stringResource(R.string.compress_ext4_journal_title),
                            description = stringResource(R.string.compress_ext4_journal_desc),
                            checked = ext4EnableJournal,
                            onCheckedChange = { ext4EnableJournal = it },
                        )

                        ToggleOptionCard(
                            title = stringResource(R.string.compress_ext4_sparse_title),
                            description = stringResource(R.string.compress_ext4_sparse_desc),
                            checked = ext4ConvertToSparse,
                            onCheckedChange = { ext4ConvertToSparse = it },
                        )
                    }
                }
            }

            // Sticky Bottom Action Bar
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedButton(
                    onClick = onDismiss,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(16.dp),
                ) {
                    Text(stringResource(R.string.action_cancel))
                }
                Button(
                    onClick = { submit() },
                    enabled = isValid,
                    modifier = Modifier.weight(1.4f),
                    shape = RoundedCornerShape(16.dp),
                ) {
                    Icon(
                        painter = painterResource(
                            if (isImagePackMode) R.drawable.ic_disc else R.drawable.ic_archive,
                        ),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        stringResource(
                            if (isImagePackMode) R.string.compress_pack_image_btn else R.string.compress_confirm_btn,
                        ),
                    )
                }
            }
        }
    }
}

@Composable
private fun ModeChoiceChip(
    label: String,
    selected: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        enabled = enabled,
        modifier = if (enabled) Modifier else Modifier.alpha(0.45f),
        shape = ExpressiveShapes.PillShape,
        leadingIcon = if (selected) {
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
        label = {
            Text(
                text = label,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            )
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ThreadSelectorSection(
    threadChoices: List<Int>,
    availableCores: Int,
    selectedThreads: Int,
    onSelectThreads: (Int) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = stringResource(R.string.compress_threads_label),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontWeight = FontWeight.SemiBold,
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            threadChoices.forEach { threads ->
                ModeChoiceChip(
                    label = if (threads == 0) {
                        stringResource(R.string.compress_threads_auto, availableCores)
                    } else {
                        "$threads"
                    },
                    selected = selectedThreads == threads,
                    onClick = { onSelectThreads(threads) },
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BrotliQualitySection(
    selectedQuality: Int,
    onSelectQuality: (Int) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = stringResource(R.string.compress_brotli_quality_label),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontWeight = FontWeight.SemiBold,
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            BROTLI_QUALITY_CHOICES.forEach { q ->
                ModeChoiceChip(
                    label = "$q",
                    selected = selectedQuality == q,
                    onClick = { onSelectQuality(q) },
                )
            }
        }
    }
}

@Composable
private fun NewDatOutputsPreviewCard(
    baseName: String,
    brotli: Boolean,
) {
    val primaryFile = if (brotli) "$baseName.new.dat.br" else "$baseName.new.dat"
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = stringResource(R.string.compress_new_dat_outputs_title),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = "\u2022 $primaryFile",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "\u2022 $baseName.transfer.list",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "\u2022 $baseName.patch.dat",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun ToggleOptionCard(
    title: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = checked,
                onCheckedChange = onCheckedChange,
            )
        }
    }
}
