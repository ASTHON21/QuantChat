package com.example.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.ActiveDownloadState
import com.example.data.DownloadPhase
import com.example.data.HubModelItem
import com.example.ui.theme.QuantTextStyles
import com.example.ui.theme.QuantTheme
import java.util.Locale

@Composable
fun ActiveDownloadBanner(
    state: ActiveDownloadState,
    fgsActive: Boolean = false,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onCancel: () -> Unit,
    onAddToken: () -> Unit,
    onUseMirror: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val semantic = QuantTheme.colors
    val isError = state.phase == DownloadPhase.ERROR_AUTH_REQUIRED || state.phase == DownloadPhase.ERROR_NETWORK
    val borderColor = if (isError) semantic.rose.copy(alpha = 0.55f) else semantic.emerald.copy(alpha = 0.45f)

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = colors.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .border(1.dp, borderColor, RoundedCornerShape(20.dp))
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                    Text(
                        text = state.fileName,
                        style = QuantTextStyles.LabelMd.copy(fontWeight = FontWeight.SemiBold),
                        color = colors.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    val transportTag = if (fgsActive) "OkHttp · FGS dataSync" else "OkHttp Streaming"
                    Text(
                        text = "${state.repoId} · $transportTag",
                        style = QuantTextStyles.LabelSm,
                        color = if (fgsActive) semantic.emerald else colors.onSurfaceVariant
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    when (state.phase) {
                        DownloadPhase.DOWNLOADING -> {
                            IconButton(onClick = onPause, modifier = Modifier.size(48.dp)) {
                                Icon(Icons.Filled.Pause, contentDescription = "Pause download", tint = semantic.emerald)
                            }
                        }
                        DownloadPhase.PAUSED, DownloadPhase.ERROR_NETWORK -> {
                            IconButton(onClick = onResume, modifier = Modifier.size(48.dp)) {
                                Icon(Icons.Filled.PlayArrow, contentDescription = "Resume download", tint = semantic.emerald)
                            }
                        }
                        else -> Unit
                    }
                    IconButton(onClick = onCancel, modifier = Modifier.size(48.dp)) {
                        Icon(Icons.Filled.Close, contentDescription = "Dismiss download", tint = colors.onSurfaceVariant)
                    }
                }
            }

            if (!isError) {
                LinearProgressIndicator(
                    progress = { if (state.phase == DownloadPhase.COMPLETED) 1f else state.progressFraction },
                    color = semantic.emerald,
                    trackColor = colors.surfaceContainerHighest,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(99.dp))
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "${formatModelBytes(state.bytesDownloaded)} / ${formatModelBytes(state.totalBytes)} (${state.progressPercent}%)",
                        style = QuantTextStyles.LabelSm,
                        color = colors.onSurfaceVariant
                    )
                    val statusRight = when (state.phase) {
                        DownloadPhase.COMPLETED -> "SAVED TO APP STORAGE"
                        DownloadPhase.PAUSED -> if (state.pausedByThermal) "PAUSED (THERMAL GUARD)" else "PAUSED (RANGE READY)"
                        else -> "${formatDownloadSpeed(state.speedBytesPerSec)} · ETA ${state.etaSeconds}s"
                    }
                    Text(
                        text = statusRight,
                        style = QuantTextStyles.DataTabular.copy(fontSize = 10.sp),
                        color = semantic.emerald
                    )
                }
            } else {
                Text(
                    text = state.errorMessage ?: "Download interrupted.",
                    style = QuantTextStyles.BodySm,
                    color = semantic.rose
                )
                if (state.phase == DownloadPhase.ERROR_AUTH_REQUIRED) {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            text = "Add HF Token",
                            style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                            color = semantic.onEmeraldContainer,
                            modifier = Modifier
                                .clip(RoundedCornerShape(50))
                                .background(semantic.emeraldContainer)
                                .clickable(onClick = onAddToken)
                                .padding(horizontal = 12.dp, vertical = 6.dp)
                        )
                        if (!state.fallbackOpenRepoId.isNullOrBlank()) {
                            Text(
                                text = "Use Open Mirror",
                                style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                                color = colors.onSurface,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(50))
                                    .background(colors.surfaceContainerHigh)
                                    .clickable(onClick = onUseMirror)
                                    .padding(horizontal = 12.dp, vertical = 6.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun HubModelCard(
    model: HubModelItem,
    onOpenRepo: () -> Unit,
    onInspectClick: () -> Unit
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
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = model.displayName,
                            style = QuantTextStyles.HeadlineMd,
                            color = colors.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        Text(
                            text = model.paramsLabel,
                            style = QuantTextStyles.DataTabular.copy(fontWeight = FontWeight.SemiBold),
                            color = semantic.onEmeraldContainer,
                            modifier = Modifier
                                .clip(RoundedCornerShape(50))
                                .background(semantic.emeraldContainer)
                                .padding(horizontal = 8.dp, vertical = 3.dp)
                        )
                    }

                    Spacer(modifier = Modifier.height(6.dp))

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = if (model.isGated) "GATED · HF TOKEN" else "OPEN GGUF",
                            style = QuantTextStyles.LabelSm.copy(fontSize = 9.sp, fontWeight = FontWeight.SemiBold),
                            color = if (model.isGated) semantic.onRoseContainer else semantic.onEmeraldContainer,
                            modifier = Modifier
                                .clip(RoundedCornerShape(50))
                                .background(if (model.isGated) semantic.roseContainer else semantic.emeraldContainer)
                                .padding(horizontal = 8.dp, vertical = 2.dp)
                        )
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable(onClick = onOpenRepo)
                                .padding(vertical = 2.dp, horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Code,
                                contentDescription = "Open Hugging Face repository",
                                tint = colors.onSurfaceVariant,
                                modifier = Modifier.size(12.dp)
                            )
                            Text(
                                text = model.repoId,
                                style = QuantTextStyles.LabelSm.copy(fontSize = 10.sp),
                                color = colors.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }

                Row(
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .clip(RoundedCornerShape(14.dp))
                        .background(semantic.emeraldContainer)
                        .border(1.dp, semantic.emerald.copy(alpha = 0.4f), RoundedCornerShape(14.dp))
                        .testTag("model_download_${model.id}")
                        .clickable(onClick = onInspectClick)
                        .padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Icon(
                        imageVector = if (model.isGated) Icons.Filled.Lock else Icons.Filled.Download,
                        contentDescription = "Select GGUF File",
                        tint = semantic.onEmeraldContainer,
                        modifier = Modifier.size(15.dp)
                    )
                    Text(
                        text = "GGUF",
                        style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                        color = semantic.onEmeraldContainer
                    )
                }
            }

            Text(
                text = model.summary,
                style = QuantTextStyles.BodySm,
                color = colors.onSurfaceVariant
            )
        }
    }
}

@Composable
fun EmptyHubHint(title: String, subtitle: String) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = colors.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .border(1.dp, colors.outlineVariant.copy(alpha = 0.45f), RoundedCornerShape(20.dp))
                .padding(22.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(text = title, style = QuantTextStyles.HeadlineMd, color = colors.onSurface)
            Text(text = subtitle, style = QuantTextStyles.BodySm, color = colors.onSurfaceVariant)
        }
    }
}

fun formatModelBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 MB"
    val gb = bytes / (1024.0 * 1024.0 * 1024.0)
    return if (gb >= 1.0) {
        String.format(Locale.US, "%.2f GB", gb)
    } else {
        val mb = bytes / (1024.0 * 1024.0)
        String.format(Locale.US, "%.1f MB", mb)
    }
}

private fun formatDownloadSpeed(bytesPerSec: Long): String {
    if (bytesPerSec <= 0L) return "connecting..."
    val mbps = bytesPerSec / (1024.0 * 1024.0)
    return String.format(Locale.US, "%.1f MB/s", mbps)
}
