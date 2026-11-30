package com.example.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.Verified
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import com.example.data.LocalWeightFile
import com.example.ui.theme.QuantTextStyles
import com.example.ui.theme.QuantTheme
import com.quantchat.engine.core.ModelCapabilityRole
import com.quantchat.engine.core.NpuCompatibilityReport
import com.quantchat.engine.core.NpuProbeResult
import com.quantchat.model.ModelIntegrityVerdict

@Composable
fun LocalWeightCard(
    file: LocalWeightFile,
    isLoaded: Boolean,
    isLoading: Boolean,
    npuCapabilities: NpuProbeResult?,
    npuCompatibilityReport: NpuCompatibilityReport?,
    onLoad: () -> Unit,
    onUnload: () -> Unit,
    onOpenChat: () -> Unit,
    onResume: () -> Unit,
    onVerify: () -> Unit,
    onDelete: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val semantic = QuantTheme.colors
    val isMappedOrLoaded = isLoaded || file.hasActiveMmapLease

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
                    if (isMappedOrLoaded) semantic.emerald.copy(alpha = 0.6f) else colors.outlineVariant.copy(alpha = 0.45f),
                    RoundedCornerShape(20.dp)
                )
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = if (isMappedOrLoaded) Icons.Filled.CheckCircle else Icons.Filled.Storage,
                        contentDescription = null,
                        tint = when {
                            file.isPartial -> colors.onSurfaceVariant
                            isMappedOrLoaded -> semantic.emerald
                            else -> colors.onSurfaceVariant
                        },
                        modifier = Modifier.size(20.dp)
                    )
                    Column {
                        Text(
                            text = file.displayFileName,
                            style = QuantTextStyles.LabelMd.copy(fontWeight = FontWeight.SemiBold),
                            color = colors.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = "${file.repoId} · ${file.quantTag} · ${formatModelBytes(file.sizeBytes)}" +
                                when {
                                    file.isPartial -> " (Partial)"
                                    isLoaded -> " (Loaded in RAM)"
                                    file.hasActiveMmapLease -> " (mmap Active)"
                                    else -> " (Ready)"
                                },
                            style = QuantTextStyles.LabelSm,
                            color = when {
                                file.isPartial -> semantic.rose
                                isMappedOrLoaded -> semantic.emerald
                                else -> colors.onSurfaceVariant
                            }
                        )
                        if (file.isPartial) {
                            val expected = file.expectedTotalBytes ?: 0L
                            if (expected > 0L) {
                                Spacer(modifier = Modifier.height(6.dp))
                                LinearProgressIndicator(
                                    progress = { file.partialProgressFraction ?: 0f },
                                    color = semantic.emerald,
                                    trackColor = colors.surfaceContainerHighest,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(5.dp)
                                        .clip(RoundedCornerShape(99.dp))
                                )
                                Text(
                                    text = "Checkpoint: ${formatModelBytes(file.sizeBytes)} / ${formatModelBytes(expected)} (${file.partialProgressPercent ?: 0}%) · Range resume ready",
                                    style = QuantTextStyles.LabelSm,
                                    color = colors.onSurfaceVariant,
                                    modifier = Modifier.padding(top = 3.dp)
                                )
                            }
                        } else {
                            Row(
                                modifier = Modifier.padding(top = 6.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                val verified = file.verifiedManifest
                                val badgeLabel = when (verified?.verdict) {
                                    ModelIntegrityVerdict.VERIFIED_SHA256 -> "SHA-256 Verified"
                                    ModelIntegrityVerdict.VERIFIED_GGUF -> "GGUF Verified"
                                    null -> "Unverified"
                                    else -> verified.verdict.label
                                }
                                val badgeValid = verified?.verdict == ModelIntegrityVerdict.VERIFIED_SHA256 ||
                                    verified?.verdict == ModelIntegrityVerdict.VERIFIED_GGUF
                                Row(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(50))
                                        .background(if (badgeValid) semantic.emeraldContainer else colors.surfaceContainerHigh)
                                        .padding(horizontal = 8.dp, vertical = 3.dp)
                                        .testTag("local_weight_verify_badge_${file.diskFileName}"),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.Verified,
                                        contentDescription = null,
                                        tint = if (badgeValid) semantic.onEmeraldContainer else colors.onSurfaceVariant,
                                        modifier = Modifier.size(11.dp)
                                    )
                                    Text(
                                        text = badgeLabel,
                                        style = QuantTextStyles.LabelSm,
                                        color = if (badgeValid) semantic.onEmeraldContainer else colors.onSurfaceVariant
                                    )
                                }

                                val role = file.headerMetadata?.modelRole ?: ModelCapabilityRole.UNKNOWN
                                val roleColor = when (role) {
                                    ModelCapabilityRole.GENERATIVE_CHAT -> semantic.onEmeraldContainer
                                    ModelCapabilityRole.DEDICATED_EMBEDDING -> semantic.onRoseContainer
                                    ModelCapabilityRole.UNKNOWN -> colors.onSurfaceVariant
                                }
                                val roleBg = when (role) {
                                    ModelCapabilityRole.GENERATIVE_CHAT -> semantic.emeraldContainer
                                    ModelCapabilityRole.DEDICATED_EMBEDDING -> semantic.roseContainer
                                    ModelCapabilityRole.UNKNOWN -> colors.surfaceContainerHigh
                                }
                                Row(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(50))
                                        .background(roleBg)
                                        .padding(horizontal = 8.dp, vertical = 3.dp)
                                        .testTag("local_weight_role_badge_${file.diskFileName}"),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = role.badgeText,
                                        style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                                        color = roleColor
                                    )
                                }

                                if (isMappedOrLoaded) {
                                    Row(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(50))
                                            .background(semantic.emeraldContainer)
                                            .padding(horizontal = 8.dp, vertical = 3.dp)
                                            .testTag("local_weight_mmap_badge_${file.diskFileName}"),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Filled.Lock,
                                            contentDescription = null,
                                            tint = semantic.onEmeraldContainer,
                                            modifier = Modifier.size(11.dp)
                                        )
                                        Text(
                                            text = "mmap + FileLock",
                                            style = QuantTextStyles.LabelSm,
                                            color = semantic.onEmeraldContainer
                                        )
                                    }
                                }
                            }

                            val meta = file.headerMetadata
                            val metaParts = buildList {
                                meta?.architecture?.let { add("arch: $it") }
                                meta?.fileTypeLabel?.let { add(it) }
                                meta?.declaredContextLength?.let { add("maxCtx: $it") }
                                meta?.vocabSize?.let { add("vocab: $it") }
                                meta?.poolingTypeLabel?.let { add("pool: $it") }
                                if (meta?.hasChatTemplate == true) add("Chat Template")
                                file.admission?.summary?.let { add(it) }
                            }
                            if (metaParts.isNotEmpty()) {
                                Text(
                                    text = metaParts.joinToString(" · "),
                                    style = QuantTextStyles.LabelSm,
                                    color = colors.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(top = 4.dp)
                                )
                            }
                            val compatText = when {
                                npuCompatibilityReport != null ->
                                    "NPU Gate: ${npuCompatibilityReport.verdictCode.label} → ${npuCompatibilityReport.routedFallbackTarget}"
                                file.diskFileName.endsWith(".gguf", ignoreCase = true) && npuCapabilities?.isHardwareLikelyPresent == true ->
                                    "NPU Gate (${npuCapabilities.vendorFamily.label}): GGUF runs on Vulkan GPU / CPU"
                                else -> null
                            }
                            if (compatText != null) {
                                Text(
                                    text = compatText,
                                    style = QuantTextStyles.LabelSm,
                                    color = colors.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier
                                        .padding(top = 2.dp)
                                        .testTag("local_weight_npu_gate_${file.diskFileName}")
                                )
                            }
                            file.admission?.let { admission ->
                                MemoryAdmissionBreakdownStrip(
                                    assessment = admission,
                                    modifier = Modifier.padding(top = 8.dp)
                                )
                            }
                        }
                    }
                }

                IconButton(
                    onClick = onDelete,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("delete_weight_${file.diskFileName}")
                ) {
                    Icon(
                        imageVector = Icons.Filled.DeleteOutline,
                        contentDescription = "Delete file",
                        tint = if (isMappedOrLoaded) semantic.rose else colors.onSurfaceVariant
                    )
                }
            }

            if (file.isPartial) {
                if (file.downloadUrl != null) {
                    Button(
                        onClick = onResume,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("resume_partial_${file.diskFileName}"),
                        shape = RoundedCornerShape(16.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = semantic.emeraldContainer,
                            contentColor = semantic.onEmeraldContainer
                        )
                    ) {
                        Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Resume Download", style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold))
                    }
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    when {
                        isLoading -> {
                            Row(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .clip(RoundedCornerShape(16.dp))
                                    .background(colors.surfaceContainerHigh),
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                CircularProgressIndicator(
                                    color = semantic.emerald,
                                    strokeWidth = 2.dp,
                                    modifier = Modifier.size(15.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Loading GGUF...", style = QuantTextStyles.LabelSm, color = semantic.emerald)
                            }
                        }
                        isLoaded -> {
                            val isEmbeddingOnly = file.headerMetadata?.modelRole == ModelCapabilityRole.DEDICATED_EMBEDDING
                            if (isEmbeddingOnly) {
                                Row(
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(48.dp)
                                        .clip(RoundedCornerShape(16.dp))
                                        .background(semantic.roseContainer.copy(alpha = 0.5f))
                                        .border(1.dp, semantic.rose.copy(alpha = 0.45f), RoundedCornerShape(16.dp))
                                        .testTag("embedding_ready_loaded_${file.diskFileName}"),
                                    horizontalArrangement = Arrangement.Center,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = "Embedding Ready · No Chat",
                                        style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                                        color = semantic.onRoseContainer
                                    )
                                }
                            } else {
                                Button(
                                    onClick = onOpenChat,
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(48.dp)
                                        .testTag("open_chat_loaded_${file.diskFileName}"),
                                    shape = RoundedCornerShape(16.dp),
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = semantic.emerald,
                                        contentColor = semantic.onEmerald
                                    )
                                ) {
                                    Text("Chat Now →", style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold))
                                }
                            }
                            OutlinedButton(
                                onClick = onUnload,
                                modifier = Modifier
                                    .height(48.dp)
                                    .testTag("unload_weight_${file.diskFileName}"),
                                shape = RoundedCornerShape(16.dp)
                            ) {
                                Text("Unload", style = QuantTextStyles.LabelSm, color = semantic.rose)
                            }
                        }
                        else -> {
                            Button(
                                onClick = onLoad,
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .testTag("load_weight_${file.diskFileName}"),
                                shape = RoundedCornerShape(16.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = semantic.emeraldContainer,
                                    contentColor = semantic.onEmeraldContainer
                                )
                            ) {
                                Text("Load into Offline Runtime", style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold))
                            }
                            OutlinedButton(
                                onClick = onVerify,
                                modifier = Modifier
                                    .height(48.dp)
                                    .testTag("verify_weight_${file.diskFileName}"),
                                shape = RoundedCornerShape(16.dp)
                            ) {
                                Text("Verify", style = QuantTextStyles.LabelSm, color = semantic.emerald)
                            }
                        }
                    }
                }
            }
        }
    }
}
