package com.example.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.ChatMessage
import com.example.data.LocalRuntimeState
import com.example.data.LocalWeightFile
import com.example.ui.theme.QuantTextStyles
import com.example.ui.theme.QuantTheme
import java.util.Locale

private val STARTER_PROMPTS = listOf(
    "Explain Q4_K_M vs Q8_0 GGUF quantization trade-offs",
    "Write a concise Kotlin coroutine retry helper",
    "Summarize the Kelly Criterion for position sizing"
)

@Composable
fun ChatRuntimeReadinessCard(
    runtimeState: LocalRuntimeState,
    readyLocalFiles: List<LocalWeightFile>,
    onLoadModel: (LocalWeightFile) -> Unit,
    onGoToModels: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val semantic = QuantTheme.colors

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = colors.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .border(
                    1.dp,
                    if (runtimeState is LocalRuntimeState.Error) semantic.rose.copy(alpha = 0.55f)
                    else colors.outlineVariant.copy(alpha = 0.45f),
                    RoundedCornerShape(20.dp)
                )
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            when (runtimeState) {
                is LocalRuntimeState.Loading -> {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        CircularProgressIndicator(
                            color = semantic.emerald,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = "Loading ${runtimeState.file.displayFileName}...",
                            style = QuantTextStyles.HeadlineMd,
                            color = colors.onSurface
                        )
                    }
                    Text(
                        text = "Mapping GGUF tensors into native llama.cpp context. Larger 4B weights take a few seconds.",
                        style = QuantTextStyles.BodySm,
                        color = colors.onSurfaceVariant
                    )
                }
                is LocalRuntimeState.Error -> {
                    Text(
                        text = "Native Model Load Error",
                        style = QuantTextStyles.HeadlineMd,
                        color = semantic.rose
                    )
                    Text(
                        text = runtimeState.message,
                        style = QuantTextStyles.BodySm,
                        color = colors.onSurfaceVariant
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        runtimeState.file?.let { failedFile ->
                            Button(
                                onClick = { onLoadModel(failedFile) },
                                shape = RoundedCornerShape(14.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = semantic.emerald,
                                    contentColor = semantic.onEmerald
                                )
                            ) {
                                Text("Retry Load", style = QuantTextStyles.LabelMd)
                            }
                        }
                        Button(
                            onClick = onGoToModels,
                            shape = RoundedCornerShape(14.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = colors.surfaceContainerHigh,
                                contentColor = colors.onSurface
                            )
                        ) {
                            Text("Open Models", style = QuantTextStyles.LabelMd)
                        }
                    }
                }
                is LocalRuntimeState.Unloaded -> {
                    val firstReady = readyLocalFiles.firstOrNull()
                    Text(
                        text = if (firstReady != null) "Local GGUF Ready to Load" else "No Local Model Downloaded",
                        style = QuantTextStyles.HeadlineMd,
                        color = colors.onSurface
                    )
                    Text(
                        text = if (firstReady != null) {
                            "Tap below to load ${firstReady.displayFileName} into offline memory, or switch models in the top bar."
                        } else {
                            "Download Qwen3.5 4B, Qwen3 4B, Gemma 3 4B, Phi-4-mini 3.8B, or import a .gguf file to chat 100% offline."
                        },
                        style = QuantTextStyles.BodySm,
                        color = colors.onSurfaceVariant
                    )
                    Button(
                        onClick = {
                            if (firstReady != null) onLoadModel(firstReady) else onGoToModels()
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("chat_readiness_cta"),
                        shape = RoundedCornerShape(16.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = semantic.emerald,
                            contentColor = semantic.onEmerald
                        )
                    ) {
                        Text(
                            text = if (firstReady != null) {
                                "Load ${firstReady.displayFileName}"
                            } else {
                                "Download / Import GGUF Model"
                            },
                            style = QuantTextStyles.LabelMd.copy(fontWeight = FontWeight.SemiBold),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                is LocalRuntimeState.Ready -> Unit
            }
        }
    }
}

@Composable
fun ChatStarterPromptsCard(
    activeFileName: String,
    onSelectPrompt: (String) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val semantic = QuantTheme.colors

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = colors.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .border(1.dp, colors.outlineVariant.copy(alpha = 0.45f), RoundedCornerShape(20.dp))
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = "LOCAL ENGINE READY",
                style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                color = semantic.emerald
            )
            Text(
                text = "Running $activeFileName offline via bundled llama.cpp. Ask anything or pick a starter prompt:",
                style = QuantTextStyles.BodySm,
                color = colors.onSurfaceVariant
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                STARTER_PROMPTS.forEach { sample ->
                    Text(
                        text = sample,
                        style = QuantTextStyles.LabelSm,
                        color = colors.onSurface,
                        modifier = Modifier
                            .clip(RoundedCornerShape(14.dp))
                            .background(colors.surfaceContainerHigh)
                            .border(1.dp, colors.outlineVariant.copy(alpha = 0.45f), RoundedCornerShape(14.dp))
                            .clickable { onSelectPrompt(sample) }
                            .padding(horizontal = 12.dp, vertical = 8.dp)
                    )
                }
            }
        }
    }
}

@Composable
fun UserChatBubble(message: ChatMessage) {
    val semantic = QuantTheme.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 40.dp),
        horizontalAlignment = Alignment.End
    ) {
        Column(
            modifier = Modifier
                .clip(
                    RoundedCornerShape(
                        topStart = 20.dp,
                        topEnd = 6.dp,
                        bottomStart = 20.dp,
                        bottomEnd = 20.dp
                    )
                )
                .background(semantic.userBubble)
                .padding(horizontal = 14.dp, vertical = 11.dp)
        ) {
            Text(
                text = message.text,
                style = QuantTextStyles.BodyMd,
                color = semantic.onUserBubble
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = message.timestampLabel,
                style = QuantTextStyles.LabelSm,
                color = semantic.onUserBubble.copy(alpha = 0.72f),
                modifier = Modifier.align(Alignment.End)
            )
        }
    }
}

@Composable
fun AssistantChatBubble(
    message: ChatMessage,
    isVulkanActive: Boolean = false,
    onCopy: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val semantic = QuantTheme.colors

    val bubbleShape = RoundedCornerShape(
        topStart = 6.dp,
        topEnd = 20.dp,
        bottomStart = 20.dp,
        bottomEnd = 20.dp
    )

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(end = 16.dp),
        horizontalAlignment = Alignment.Start
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(bubbleShape)
                .background(semantic.assistantBubble)
                .border(
                    width = 1.dp,
                    color = if (message.isError) semantic.rose.copy(alpha = 0.6f)
                    else colors.outlineVariant.copy(alpha = 0.4f),
                    shape = bubbleShape
                )
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = message.modelLabel ?: "Local GGUF",
                    style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                    color = if (message.isError) semantic.rose else semantic.emerald,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(end = 8.dp)
                )
                val statsLabel = when {
                    message.isStreaming -> if ((message.tokenCount ?: 0) > 0) "streaming · ${message.tokenCount} tok" else "streaming..."
                    message.tokensPerSec != null && message.latencyMs != null && message.tokensPerSec > 0f ->
                        String.format(Locale.US, "%.1f tok/s · %dms", message.tokensPerSec, message.latencyMs)
                    message.latencyMs != null -> "${message.latencyMs}ms"
                    else -> message.timestampLabel
                }
                Text(
                    text = statsLabel,
                    style = QuantTextStyles.DataTabular.copy(fontSize = 10.sp),
                    color = colors.onSurfaceVariant
                )
            }

            if (message.isStreaming && message.text.isEmpty()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(vertical = 4.dp)
                ) {
                    CircularProgressIndicator(
                        color = semantic.emerald,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(14.dp)
                    )
                    Text(
                        text = if (isVulkanActive) {
                            "Evaluating prompt on Vulkan GPU..."
                        } else {
                            "Evaluating prompt on local CPU..."
                        },
                        style = QuantTextStyles.BodySm,
                        color = colors.onSurfaceVariant
                    )
                }
            } else {
                Text(
                    text = message.text,
                    style = QuantTextStyles.BodyMd,
                    color = if (message.isError) semantic.rose else semantic.onAssistantBubble
                )
            }

            if (!message.isStreaming && message.text.isNotBlank()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = message.timestampLabel,
                        style = QuantTextStyles.LabelSm,
                        color = colors.onSurfaceVariant
                    )
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .background(colors.surfaceContainerHigh)
                            .clickable(onClick = onCopy)
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.ContentCopy,
                            contentDescription = "Copy response",
                            tint = colors.onSurfaceVariant,
                            modifier = Modifier.size(13.dp)
                        )
                        Text(
                            text = "Copy",
                            style = QuantTextStyles.LabelSm,
                            color = colors.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}
