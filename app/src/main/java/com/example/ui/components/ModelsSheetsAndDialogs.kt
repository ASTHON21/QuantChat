package com.example.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.data.FileInspectionUiState
import com.example.data.HubModelItem
import com.example.data.LocalWeightFile
import com.example.data.ModelFileArtifact
import com.example.ui.theme.QuantTextStyles
import com.example.ui.theme.QuantTheme
import com.quantchat.model.StorageSpaceChecker
import com.quantchat.model.StorageSpaceSnapshot

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FileInspectionBottomSheet(
    fileInspectionState: FileInspectionUiState,
    storageSnapshot: StorageSpaceSnapshot?,
    onCloseFileInspection: () -> Unit,
    onOpenTokenDialog: () -> Unit,
    onUseOpenMirror: (HubModelItem) -> Unit,
    onSelectArtifactToDownload: (HubModelItem, ModelFileArtifact) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val semantic = QuantTheme.colors

    ModalBottomSheet(
        onDismissRequest = onCloseFileInspection,
        containerColor = colors.surfaceContainerLow,
        contentColor = colors.onSurface,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
    ) {
        when (fileInspectionState) {
            is FileInspectionUiState.Loading -> {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    CircularProgressIndicator(color = semantic.emerald, strokeWidth = 2.dp)
                    Text(
                        text = "Resolving GGUF artifacts in ${fileInspectionState.model.repoId}...",
                        style = QuantTextStyles.LabelMd,
                        color = colors.onSurfaceVariant
                    )
                }
            }
            is FileInspectionUiState.Error -> {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp)
                        .padding(bottom = 28.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        text = if (fileInspectionState.authRequired) "Gated Repository Authorization"
                        else "Unable to Resolve Files",
                        style = QuantTextStyles.HeadlineMd,
                        color = semantic.rose
                    )
                    Text(
                        text = fileInspectionState.message,
                        style = QuantTextStyles.BodySm,
                        color = colors.onSurfaceVariant
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        if (fileInspectionState.authRequired) {
                            Button(
                                onClick = {
                                    onCloseFileInspection()
                                    onOpenTokenDialog()
                                },
                                modifier = Modifier.weight(1f).height(48.dp),
                                shape = RoundedCornerShape(16.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = semantic.emerald,
                                    contentColor = semantic.onEmerald
                                )
                            ) {
                                Text("Enter HF Token", style = QuantTextStyles.LabelMd)
                            }
                        }
                        val fallbackRepo = fileInspectionState.model.fallbackOpenRepoId
                        if (!fallbackRepo.isNullOrBlank()) {
                            OutlinedButton(
                                onClick = { onUseOpenMirror(fileInspectionState.model) },
                                modifier = Modifier.weight(1f).height(48.dp),
                                shape = RoundedCornerShape(16.dp)
                            ) {
                                Text("Use Open GGUF Mirror", style = QuantTextStyles.LabelSm, color = semantic.emerald)
                            }
                        }
                    }
                }
            }
            is FileInspectionUiState.Ready -> {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp)
                        .padding(bottom = 28.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "SELECT QUANTIZED GGUF FILE",
                        style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                        color = semantic.emerald
                    )
                    Text(
                        text = fileInspectionState.model.repoId,
                        style = QuantTextStyles.HeadlineMd,
                        color = colors.onSurface
                    )
                    HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.45f), thickness = 0.8.dp)

                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(320.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(fileInspectionState.files, key = { it.rfilename }) { artifact ->
                            val requiredWithBuffer = if (artifact.sizeBytes > 0L) {
                                artifact.sizeBytes + StorageSpaceChecker.calculateSafetyBufferBytes(artifact.sizeBytes)
                            } else 0L
                            val insufficientSpace = storageSnapshot != null &&
                                requiredWithBuffer > 0L &&
                                storageSnapshot.availableBytes < requiredWithBuffer
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(16.dp))
                                    .background(colors.surfaceContainer)
                                    .border(
                                        1.dp,
                                        if (insufficientSpace) semantic.rose.copy(alpha = 0.55f)
                                        else colors.outlineVariant.copy(alpha = 0.5f),
                                        RoundedCornerShape(16.dp)
                                    )
                                    .clickable {
                                        onSelectArtifactToDownload(fileInspectionState.model, artifact)
                                    }
                                    .padding(14.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = artifact.quantTag,
                                            style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                                            color = semantic.onEmeraldContainer,
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(50))
                                                .background(semantic.emeraldContainer)
                                                .padding(horizontal = 8.dp, vertical = 2.dp)
                                        )
                                        Text(
                                            text = formatModelBytes(artifact.sizeBytes),
                                            style = QuantTextStyles.DataTabular,
                                            color = colors.onSurface
                                        )
                                        if (insufficientSpace) {
                                            Text(
                                                text = "LOW DISK",
                                                style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                                                color = semantic.onRoseContainer,
                                                modifier = Modifier
                                                    .clip(RoundedCornerShape(50))
                                                    .background(semantic.roseContainer)
                                                    .padding(horizontal = 8.dp, vertical = 2.dp)
                                            )
                                        }
                                    }
                                    Text(
                                        text = artifact.rfilename,
                                        style = QuantTextStyles.BodySm,
                                        color = colors.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.padding(top = 4.dp)
                                    )
                                    if (insufficientSpace) {
                                        Text(
                                            text = "Needs ~${formatModelBytes(requiredWithBuffer)} incl. safety buffer (${formatModelBytes(storageSnapshot.availableBytes)} free)",
                                            style = QuantTextStyles.LabelSm,
                                            color = semantic.rose,
                                            modifier = Modifier.padding(top = 2.dp)
                                        )
                                    }
                                }
                                Icon(
                                    imageVector = Icons.Filled.Download,
                                    contentDescription = "Download ${artifact.rfilename}",
                                    tint = if (insufficientSpace) semantic.rose else semantic.emerald,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        }
                    }
                }
            }
            FileInspectionUiState.Closed -> Unit
        }
    }
}

@Composable
fun ActiveMmapDeleteConfirmDialog(
    file: LocalWeightFile,
    onDismiss: () -> Unit,
    onConfirmUnloadAndDelete: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val semantic = QuantTheme.colors

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(24.dp),
        containerColor = colors.surfaceContainerLow,
        titleContentColor = colors.onSurface,
        textContentColor = colors.onSurfaceVariant,
        modifier = Modifier.testTag("confirm_unmap_delete_dialog"),
        icon = {
            Icon(
                imageVector = Icons.Filled.Warning,
                contentDescription = null,
                tint = semantic.rose
            )
        },
        title = {
            Text(
                text = "Release Active mmap Mapping?",
                style = QuantTextStyles.HeadlineMd
            )
        },
        text = {
            Text(
                text = "\"${file.displayFileName}\" currently holds an active ParcelFileDescriptor + mmap FileLock lease in memory. Stop inference, release the mapping, and delete the file?",
                style = QuantTextStyles.BodySm,
                color = colors.onSurfaceVariant
            )
        },
        confirmButton = {
            Button(
                onClick = onConfirmUnloadAndDelete,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .testTag("confirm_unmap_delete_button"),
                colors = ButtonDefaults.buttonColors(
                    containerColor = semantic.roseContainer,
                    contentColor = semantic.onRoseContainer
                )
            ) {
                Text("Unload & Delete", style = QuantTextStyles.LabelMd.copy(fontWeight = FontWeight.SemiBold))
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .testTag("cancel_unmap_delete_button")
            ) {
                Text("Cancel", style = QuantTextStyles.LabelMd, color = colors.onSurfaceVariant)
            }
        }
    )
}

@Composable
fun HfTokenDialog(
    currentToken: String,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val semantic = QuantTheme.colors
    var input by remember(currentToken) { mutableStateOf(currentToken) }

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(24.dp),
        containerColor = colors.surfaceContainerLow,
        titleContentColor = colors.onSurface,
        textContentColor = colors.onSurfaceVariant,
        title = { Text("Hugging Face Access Token", style = QuantTextStyles.HeadlineMd) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "Optional for public GGUF models. Required for official gated repositories such as google/gemma-3-4b-it-qat-q4_0-gguf after accepting the license on huggingface.co.",
                    style = QuantTextStyles.BodySm,
                    color = colors.onSurfaceVariant
                )
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    label = { Text("Bearer Token (hf_...)", style = QuantTextStyles.LabelSm) },
                    singleLine = true,
                    shape = RoundedCornerShape(16.dp),
                    visualTransformation = PasswordVisualTransformation(),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = semantic.emerald,
                        unfocusedBorderColor = colors.outlineVariant,
                        focusedTextColor = colors.onSurface,
                        unfocusedTextColor = colors.onSurface
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("hf_token_input")
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onSave(input) },
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = semantic.emerald,
                    contentColor = semantic.onEmerald
                )
            ) {
                Text("Save Locally", style = QuantTextStyles.LabelMd.copy(fontWeight = FontWeight.SemiBold))
            }
        },
        dismissButton = {
            Row {
                if (currentToken.isNotBlank()) {
                    TextButton(onClick = { onSave("") }) {
                        Text("Clear", style = QuantTextStyles.LabelMd, color = semantic.rose)
                    }
                }
                TextButton(onClick = onDismiss) {
                    Text("Cancel", style = QuantTextStyles.LabelMd, color = colors.onSurfaceVariant)
                }
            }
        }
    )
}
