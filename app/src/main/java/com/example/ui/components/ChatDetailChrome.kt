package com.example.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.outlined.Cached
import androidx.compose.material.icons.outlined.DeleteSweep
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.data.LocalRuntimeState
import com.example.data.LocalWeightFile
import com.example.ui.theme.QuantTextStyles
import com.example.ui.theme.QuantTheme
import java.util.Locale

@Composable
internal fun ChatDetailTopAppBar(
    activeFileName: String,
    runtimeState: LocalRuntimeState,
    readyLocalFiles: List<LocalWeightFile>,
    isReady: Boolean,
    chatSupported: Boolean,
    hasMessages: Boolean,
    modelDropdownExpanded: Boolean,
    onSetDropdownExpanded: (Boolean) -> Unit,
    onBack: () -> Unit,
    onLoadLocalModel: (LocalWeightFile) -> Unit,
    onUnloadLocalModel: () -> Unit,
    onGoToModels: () -> Unit,
    onResetKvCache: () -> Unit,
    onClearMessages: () -> Unit,
    onOpenInferenceSettings: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val semantic = QuantTheme.colors

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(56.dp)
            .padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.weight(1f)
        ) {
            IconButton(
                onClick = onBack,
                modifier = Modifier
                    .size(48.dp)
                    .testTag("chat_detail_back_button")
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "Back to Chats",
                    tint = colors.onSurfaceVariant,
                    modifier = Modifier.size(20.dp)
                )
            }

            Box(modifier = Modifier.weight(1f, fill = false)) {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(16.dp))
                        .background(colors.surfaceContainerHigh)
                        .clickable { onSetDropdownExpanded(true) }
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(
                                when (runtimeState) {
                                    is LocalRuntimeState.Ready -> semantic.emerald
                                    is LocalRuntimeState.Error -> semantic.rose
                                    else -> colors.outline
                                }
                            )
                    )
                    Text(
                        text = activeFileName,
                        style = QuantTextStyles.LabelMd.copy(fontWeight = FontWeight.SemiBold),
                        color = colors.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    Icon(
                        imageVector = Icons.Filled.ExpandMore,
                        contentDescription = "Select GGUF Model",
                        tint = colors.onSurfaceVariant,
                        modifier = Modifier.size(15.dp)
                    )
                }

                DropdownMenu(
                    expanded = modelDropdownExpanded,
                    onDismissRequest = { onSetDropdownExpanded(false) },
                    modifier = Modifier.background(colors.surfaceContainerLow)
                ) {
                    if (readyLocalFiles.isEmpty()) {
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = "No downloaded GGUF files",
                                    style = QuantTextStyles.BodySm,
                                    color = colors.onSurfaceVariant
                                )
                            },
                            onClick = {
                                onSetDropdownExpanded(false)
                                onGoToModels()
                            }
                        )
                    } else {
                        readyLocalFiles.forEach { file ->
                            val isActive = (runtimeState as? LocalRuntimeState.Ready)?.file?.diskFileName == file.diskFileName
                            DropdownMenuItem(
                                text = {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = file.displayFileName,
                                                style = QuantTextStyles.LabelMd,
                                                color = if (isActive) semantic.emerald else colors.onSurface,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Text(
                                                text = "${file.quantTag} · ${formatChatWeightSize(file.sizeBytes)}",
                                                style = QuantTextStyles.LabelSm,
                                                color = colors.onSurfaceVariant
                                            )
                                        }
                                        if (isActive) {
                                            Icon(
                                                imageVector = Icons.Filled.Check,
                                                contentDescription = "Active",
                                                tint = semantic.emerald,
                                                modifier = Modifier.size(16.dp)
                                            )
                                        }
                                    }
                                },
                                onClick = {
                                    onSetDropdownExpanded(false)
                                    if (!isActive) onLoadLocalModel(file)
                                }
                            )
                        }
                        if (isReady) {
                            HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.5f), thickness = 0.8.dp)
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = "Unload Active Model",
                                        style = QuantTextStyles.LabelMd,
                                        color = semantic.rose
                                    )
                                },
                                onClick = {
                                    onSetDropdownExpanded(false)
                                    onUnloadLocalModel()
                                }
                            )
                        }
                    }
                    HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.5f), thickness = 0.8.dp)
                    DropdownMenuItem(
                        text = {
                            Text(
                                text = "Browse / Download Models →",
                                style = QuantTextStyles.LabelMd,
                                color = semantic.emerald
                            )
                        },
                        onClick = {
                            onSetDropdownExpanded(false)
                            onGoToModels()
                        }
                    )
                }
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            if (isReady && chatSupported) {
                IconButton(
                    onClick = onResetKvCache,
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("reset_kv_cache_button")
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Cached,
                        contentDescription = "Reset Thread KV Cache",
                        tint = colors.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
            if (hasMessages) {
                IconButton(
                    onClick = onClearMessages,
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("chat_detail_clear_button")
                ) {
                    Icon(
                        imageVector = Icons.Outlined.DeleteSweep,
                        contentDescription = "Clear Messages",
                        tint = colors.onSurfaceVariant,
                        modifier = Modifier.size(19.dp)
                    )
                }
            }
            IconButton(
                onClick = onOpenInferenceSettings,
                modifier = Modifier
                    .size(48.dp)
                    .testTag("chat_detail_tune_button")
            ) {
                Icon(
                    imageVector = Icons.Outlined.Tune,
                    contentDescription = "Quick Chat Settings",
                    tint = colors.onSurfaceVariant,
                    modifier = Modifier.size(19.dp)
                )
            }
        }
    }
}

@Composable
internal fun ChatDetailComposerBar(
    inputText: String,
    isReady: Boolean,
    chatSupported: Boolean,
    isGenerating: Boolean,
    onInputChange: (String) -> Unit,
    onSend: () -> Unit,
    onStopGeneration: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val semantic = QuantTheme.colors

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.surfaceContainerLow)
            .imePadding()
            .navigationBarsPadding()
            .padding(horizontal = 12.dp, vertical = 10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(24.dp))
                    .background(colors.surfaceContainerHigh)
                    .border(1.dp, colors.outlineVariant.copy(alpha = 0.5f), RoundedCornerShape(24.dp))
                    .padding(horizontal = 16.dp, vertical = 13.dp)
            ) {
                if (inputText.isEmpty()) {
                    Text(
                        text = when {
                            isReady && !chatSupported -> "Loaded model is Embedding-only; switch to a Chat LLM..."
                            isReady -> "Message local model offline..."
                            else -> "Load a GGUF model to chat offline..."
                        },
                        style = QuantTextStyles.BodyMd,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                BasicTextField(
                    value = inputText,
                    onValueChange = onInputChange,
                    textStyle = QuantTextStyles.BodyMd.copy(color = colors.onSurface),
                    cursorBrush = SolidColor(semantic.emerald),
                    maxLines = 5,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("chat_message_input")
                )
            }

            val canSend = isReady && chatSupported && inputText.isNotBlank()
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .background(
                        when {
                            isGenerating -> semantic.roseContainer
                            canSend -> semantic.emerald
                            else -> colors.surfaceContainerHigh
                        }
                    )
                    .testTag("chat_send_button")
                    .clickable(enabled = isGenerating || canSend) {
                        if (isGenerating) onStopGeneration() else onSend()
                    },
                contentAlignment = Alignment.Center
            ) {
                if (isGenerating) {
                    Icon(
                        imageVector = Icons.Filled.Stop,
                        contentDescription = "Stop Generation",
                        tint = semantic.rose,
                        modifier = Modifier.size(20.dp)
                    )
                } else {
                    Icon(
                        imageVector = Icons.Filled.ArrowUpward,
                        contentDescription = "Send Message",
                        tint = if (canSend) semantic.onEmerald else colors.onSurfaceVariant,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
    }
}

private fun formatChatWeightSize(bytes: Long): String {
    if (bytes <= 0L) return "0 MB"
    val gb = bytes / (1024.0 * 1024.0 * 1024.0)
    return if (gb >= 1.0) String.format(Locale.US, "%.2f GB", gb)
    else String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
}
