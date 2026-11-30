package com.example.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.data.LocalWeightFile
import com.example.ui.theme.QuantTextStyles
import com.example.ui.theme.QuantTheme
import com.quantchat.hardware.LiveDeviceMetrics
import com.quantchat.hardware.ProcessMemoryTelemetry
import com.quantchat.resource.AdmissionAssessment
import com.quantchat.resource.AdmissionDowngradeSuggestion
import com.quantchat.resource.AdmissionVerdict
import com.quantchat.resource.MemoryBudgetBreakdown

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MemoryAdmissionBreakdownStrip(
    assessment: AdmissionAssessment,
    modifier: Modifier = Modifier
) {
    val colors = MaterialTheme.colorScheme
    val semantic = QuantTheme.colors
    val breakdown = assessment.breakdown ?: return
    val statusColor = when (assessment.verdict) {
        AdmissionVerdict.ALLOWED -> semantic.emerald
        AdmissionVerdict.WARNING -> semantic.amber
        AdmissionVerdict.BLOCKED -> semantic.rose
    }
    val statusLabel = when (assessment.verdict) {
        AdmissionVerdict.ALLOWED -> "ADMISSION SAFE"
        AdmissionVerdict.WARNING -> "TIGHT HEADROOM"
        AdmissionVerdict.BLOCKED -> "ADMISSION BLOCKED"
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(
                if (assessment.verdict == AdmissionVerdict.BLOCKED) {
                    semantic.roseContainer.copy(alpha = 0.45f)
                } else {
                    colors.surfaceContainer
                }
            )
            .border(
                1.dp,
                statusColor.copy(alpha = 0.45f),
                RoundedCornerShape(14.dp)
            )
            .padding(horizontal = 11.dp, vertical = 9.dp)
            .testTag("memory_admission_strip"),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = statusLabel,
                style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                color = statusColor
            )
            Text(
                text = if (breakdown.systemAvailableMb > 0L) {
                    "M_total ${breakdown.totalRequiredMb}MB / ${breakdown.systemAvailableMb}MB free"
                } else {
                    "M_total ~${breakdown.totalRequiredMb}MB (ctx ${breakdown.activeContextSize})"
                },
                style = QuantTextStyles.DataTabular,
                color = colors.onSurface
            )
        }

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            MemoryTermPill("Weights", breakdown.weightsMb)
            MemoryTermPill("KV", breakdown.kvCacheMb)
            MemoryTermPill("Compute", breakdown.computeBufferMb)
            MemoryTermPill("Runtime", breakdown.runtimeMb)
            MemoryTermPill("Reserve", breakdown.reserveMb)
        }

        val telemetry = assessment.processTelemetry
        if (telemetry != null) {
            val rssText = buildString {
                if (telemetry.processTotalPssMb > 0L) append("PSS ${telemetry.processTotalPssMb}MB")
                if (telemetry.processVmRssMb > 0L) {
                    if (isNotEmpty()) append(" · ")
                    append("RSS ${telemetry.processVmRssMb}MB")
                }
                if (telemetry.systemThresholdMb > 0L) {
                    if (isNotEmpty()) append(" · ")
                    append("LMK ${telemetry.systemThresholdMb}MB")
                }
            }
            if (rssText.isNotBlank()) {
                Text(
                    text = rssText,
                    style = QuantTextStyles.LabelSm,
                    color = colors.onSurfaceVariant
                )
            }
        }

        val downgrade = assessment.downgradeSuggestion
        if (assessment.verdict == AdmissionVerdict.BLOCKED && downgrade != null) {
            Text(
                text = "Safe downgrade available: ${downgrade.rationale}",
                style = QuantTextStyles.LabelSm,
                color = semantic.rose
            )
        }
    }
}

@Composable
fun ProcessAndAdmissionTelemetrySection(
    liveMetrics: LiveDeviceMetrics?,
    lastAdmission: AdmissionAssessment?,
    contextSize: Int,
    modifier: Modifier = Modifier
) {
    val colors = MaterialTheme.colorScheme
    val semantic = QuantTheme.colors
    val proc: ProcessMemoryTelemetry? = liveMetrics?.processMemory ?: lastAdmission?.processTelemetry
    val breakdown: MemoryBudgetBreakdown? = lastAdmission?.breakdown

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(colors.surfaceContainer)
            .border(1.dp, colors.outlineVariant.copy(alpha = 0.5f), RoundedCornerShape(16.dp))
            .padding(14.dp)
            .testTag("process_memory_telemetry_section"),
        verticalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Text(
            text = "MEMORY ADMISSION & PROCESS STATS",
            style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
            color = semantic.emerald
        )

        if (liveMetrics != null) {
            val avail = liveMetrics.availableRamMb
            val nominal = liveMetrics.totalRamMb
            val threshold = proc?.systemThresholdMb ?: 0L
            AdmissionStatRow(
                label = "ActivityManager.availMem",
                value = "${avail}MB free (nominal ${nominal}MB · LMK ${threshold}MB)",
                valueColor = if (liveMetrics.lowMemory) semantic.rose else colors.onSurface
            )
        }

        if (proc != null) {
            AdmissionStatRow(
                label = "Process PSS / VmRSS",
                value = "${proc.processTotalPssMb}MB PSS · ${proc.processVmRssMb}MB RSS · Native ${proc.nativeHeapAllocatedMb}MB"
            )
            if (proc.memoryClassMb > 0) {
                AdmissionStatRow(
                    label = "App Heap Class",
                    value = "${proc.memoryClassMb}MB std / ${proc.largeMemoryClassMb}MB large"
                )
            }
        }

        if (breakdown != null) {
            HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.45f), thickness = 0.6.dp)
            val verdictColor = when (lastAdmission.verdict) {
                AdmissionVerdict.ALLOWED -> semantic.emerald
                AdmissionVerdict.WARNING -> semantic.amber
                AdmissionVerdict.BLOCKED -> semantic.rose
            }
            AdmissionStatRow(
                label = "Model Budget (ctx=${breakdown.activeContextSize})",
                value = "M_total ${breakdown.totalRequiredMb}MB (headroom ${breakdown.safeHeadroomMb}MB)",
                valueColor = verdictColor
            )
            Text(
                text = "W=${breakdown.weightsMb} + KV=${breakdown.kvCacheMb} + C=${breakdown.computeBufferMb} + Rt=${breakdown.runtimeMb} + Res=${breakdown.reserveMb} MB",
                style = QuantTextStyles.DataTabular,
                color = colors.onSurfaceVariant
            )
        } else {
            Text(
                text = "5-Term Formula active for n_ctx=$contextSize: Weights + KV + Compute + Runtime + Reserve (never nominal RAM alone).",
                style = QuantTextStyles.LabelSm,
                color = colors.onSurfaceVariant
            )
        }
    }
}

@Composable
fun MemoryAdmissionBlockedDialog(
    file: LocalWeightFile,
    assessment: AdmissionAssessment,
    onDismiss: () -> Unit,
    onApplyDowngrade: (AdmissionDowngradeSuggestion) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val semantic = QuantTheme.colors
    val breakdown = assessment.breakdown
    val telemetry = assessment.processTelemetry
    val suggestion = assessment.downgradeSuggestion

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(24.dp),
        containerColor = colors.surfaceContainerLow,
        titleContentColor = colors.onSurface,
        textContentColor = colors.onSurfaceVariant,
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "MEMORY ADMISSION GUARD",
                    style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                    color = semantic.rose
                )
                Text(
                    text = "Load Blocked: ${file.displayFileName}",
                    style = QuantTextStyles.BodyLg.copy(fontWeight = FontWeight.SemiBold),
                    color = colors.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .verticalScroll(rememberScrollState())
                    .testTag("memory_admission_blocked_dialog"),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = assessment.blockReason
                        ?: "Estimated runtime footprint exceeds live Android allocatable RAM headroom.",
                    style = QuantTextStyles.LabelSm,
                    color = semantic.rose,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis
                )

                if (breakdown != null) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(colors.surfaceContainer)
                            .border(1.dp, colors.outlineVariant.copy(alpha = 0.5f), RoundedCornerShape(14.dp))
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Text(
                            text = "M_total = Weights + KV + Compute + Runtime + Reserve",
                            style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                            color = semantic.emerald
                        )
                        AdmissionStatRow("M_weights", "${breakdown.weightsMb} MB")
                        AdmissionStatRow("M_KV (n_ctx=${breakdown.activeContextSize})", "${breakdown.kvCacheMb} MB")
                        AdmissionStatRow("M_compute", "${breakdown.computeBufferMb} MB")
                        AdmissionStatRow("M_runtime", "${breakdown.runtimeMb} MB")
                        AdmissionStatRow("M_reserve (LMK + safety)", "${breakdown.reserveMb} MB")
                        HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.45f), thickness = 0.6.dp)
                        AdmissionStatRow(
                            label = "M_total Required",
                            value = "${breakdown.totalRequiredMb} MB",
                            valueColor = semantic.rose
                        )
                        AdmissionStatRow(
                            label = "Live ActivityManager availMem",
                            value = "${breakdown.systemAvailableMb} MB (nom ${breakdown.nominalTotalRamMb} MB)",
                            valueColor = colors.onSurface
                        )
                    }
                }

                if (telemetry != null) {
                    Text(
                        text = "Live Process: ${telemetry.processTotalPssMb}MB PSS · ${telemetry.processVmRssMb}MB RSS · LMK ${telemetry.systemThresholdMb}MB",
                        style = QuantTextStyles.LabelSm,
                        color = colors.onSurfaceVariant
                    )
                }

                if (suggestion != null) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(semantic.emeraldContainer.copy(alpha = 0.55f))
                            .border(1.dp, semantic.emerald.copy(alpha = 0.45f), RoundedCornerShape(14.dp))
                            .padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Text(
                            text = "RECOMMENDED SAFE DOWNGRADE",
                            style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                            color = semantic.emerald
                        )
                        Text(
                            text = "${suggestion.rationale} · +${suggestion.projectedHeadroomMb}MB safe margin",
                            style = QuantTextStyles.LabelSm,
                            color = colors.onSurface
                        )
                    }
                }
            }
        },
        confirmButton = {
            if (suggestion != null) {
                Button(
                    onClick = { onApplyDowngrade(suggestion) },
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("apply_admission_downgrade_button"),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = semantic.emerald,
                        contentColor = semantic.onEmerald
                    )
                ) {
                    Text(
                        text = "Downgrade & Load",
                        style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold)
                    )
                }
            } else {
                Button(
                    onClick = onDismiss,
                    modifier = Modifier.minimumInteractiveComponentSize(),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Text("Close")
                }
            }
        },
        dismissButton = {
            if (suggestion != null) {
                OutlinedButton(
                    onClick = onDismiss,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("dismiss_admission_blocked_button"),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Text("Cancel", style = QuantTextStyles.LabelSm, color = colors.onSurfaceVariant)
                }
            }
        }
    )
}

@Composable
private fun MemoryTermPill(label: String, valueMb: Long) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(colors.surfaceContainerHigh)
            .padding(horizontal = 8.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = QuantTextStyles.LabelSm,
            color = colors.onSurfaceVariant
        )
        Spacer(modifier = Modifier.width(4.dp))
        Text(
            text = "${valueMb}M",
            style = QuantTextStyles.DataTabular,
            color = colors.onSurface
        )
    }
}

@Composable
private fun AdmissionStatRow(
    label: String,
    value: String,
    valueColor: Color = MaterialTheme.colorScheme.onSurfaceVariant
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(text = label, style = QuantTextStyles.LabelSm, color = colors.onSurfaceVariant)
        Text(text = value, style = QuantTextStyles.DataTabular, color = valueColor)
    }
}
