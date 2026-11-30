package com.example.ui.components

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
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
import com.example.ui.theme.QuantTextStyles
import com.example.ui.theme.QuantTheme
import com.quantchat.engine.core.MmapLifecycleSnapshot
import com.quantchat.model.StorageSpaceSnapshot

@Composable
fun DeviceStorageAndMmapCard(
    storageSnapshot: StorageSpaceSnapshot?,
    mmapLifecycle: MmapLifecycleSnapshot?
) {
    val colors = MaterialTheme.colorScheme
    val semantic = QuantTheme.colors
    val lowStorage = storageSnapshot?.isLowStorage == true
    val activeLeases = mmapLifecycle?.totalActiveMappings ?: 0
    val borderColor = when {
        lowStorage -> semantic.rose.copy(alpha = 0.55f)
        activeLeases > 0 -> semantic.emerald.copy(alpha = 0.5f)
        else -> colors.outlineVariant.copy(alpha = 0.45f)
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("storage_mmap_lifecycle_card"),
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
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Shield,
                        contentDescription = null,
                        tint = if (lowStorage) semantic.rose else semantic.emerald,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = "STORAGE & MMAP LIFECYCLE",
                        style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                        color = if (lowStorage) semantic.rose else semantic.emerald
                    )
                }
                Text(
                    text = "$activeLeases active mmap${if (activeLeases == 1) "" else "s"}",
                    style = QuantTextStyles.DataTabular,
                    color = if (activeLeases > 0) semantic.emerald else colors.onSurfaceVariant
                )
            }

            if (storageSnapshot != null) {
                val usedBytes = (storageSnapshot.totalBytes - storageSnapshot.availableBytes).coerceAtLeast(0L)
                val usedFraction = if (storageSnapshot.totalBytes > 0L) {
                    (usedBytes.toFloat() / storageSnapshot.totalBytes.toFloat()).coerceIn(0f, 1f)
                } else 0f

                LinearProgressIndicator(
                    progress = { usedFraction },
                    color = if (lowStorage) semantic.rose else semantic.emerald,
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
                        text = "${formatModelBytes(storageSnapshot.availableBytes)} free / ${formatModelBytes(storageSnapshot.totalBytes)}",
                        style = QuantTextStyles.LabelSm,
                        color = if (lowStorage) semantic.rose else colors.onSurface
                    )
                    Text(
                        text = "GGUF ${formatModelBytes(storageSnapshot.modelsUsedBytes)} · Part ${formatModelBytes(storageSnapshot.partialUsedBytes)}",
                        style = QuantTextStyles.DataTabular,
                        color = colors.onSurfaceVariant
                    )
                }
                if (lowStorage) {
                    Text(
                        text = "Low storage (<1 GB free): new downloads keep a 256 MB / 5% safety buffer.",
                        style = QuantTextStyles.LabelSm,
                        color = semantic.rose
                    )
                }
            }

            if (mmapLifecycle != null) {
                val activeSummary = if (mmapLifecycle.activeLeases.isNotEmpty()) {
                    mmapLifecycle.activeLeases.joinToString(" · ") { lease ->
                        val lockTag = if (lease.sharedFileLockHeld) "FileLock" else "Lease"
                        "${lease.fileName} (${lease.backendId}, $lockTag)"
                    }
                } else {
                    "No open mmap / PFD file leases (safe to modify or delete)"
                }
                Text(
                    text = activeSummary,
                    style = QuantTextStyles.LabelSm,
                    color = if (mmapLifecycle.activeLeases.isNotEmpty()) semantic.emerald else colors.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                mmapLifecycle.lastBlockedDeleteReason?.let { blocked ->
                    Text(
                        text = blocked,
                        style = QuantTextStyles.LabelSm,
                        color = semantic.rose,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}
