package com.example.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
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
import com.example.ui.theme.QuantTextStyles
import com.example.ui.theme.QuantTheme
import com.quantchat.engine.core.CpuScheduleMode
import com.quantchat.resource.OrchestratorSnapshot
import java.util.Locale

@Composable
internal fun CpuScheduleModeGrid(
    selectedMode: CpuScheduleMode,
    modeThreadPreview: Map<CpuScheduleMode, Int>,
    isThermallyThrottled: Boolean,
    onSelectMode: (CpuScheduleMode) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val semantic = QuantTheme.colors

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "CPU SCHEDULING PROFILE",
                style = QuantTextStyles.LabelSm,
                color = colors.onSurfaceVariant
            )
            if (isThermallyThrottled) {
                Text(
                    text = "THERMAL DOWNSHIFT",
                    style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                    color = semantic.rose
                )
            }
        }

        val rows = listOf(
            listOf(CpuScheduleMode.ECO, CpuScheduleMode.BALANCED),
            listOf(CpuScheduleMode.PERFORMANCE, CpuScheduleMode.THERMAL_SAFE)
        )
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            rows.forEach { pair ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    pair.forEach { mode ->
                        val isSelected = selectedMode == mode
                        val isThermalCard = mode == CpuScheduleMode.THERMAL_SAFE
                        val accentColor = if (isThermalCard) semantic.rose else semantic.emerald
                        val cardBg = when {
                            isSelected && isThermalCard -> semantic.roseContainer.copy(alpha = 0.7f)
                            isSelected -> semantic.emeraldContainer.copy(alpha = 0.55f)
                            else -> colors.surfaceContainer
                        }
                        val cardBorder = if (isSelected) accentColor else colors.outlineVariant.copy(alpha = 0.5f)
                        val previewT = modeThreadPreview[mode]

                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(16.dp))
                                .background(cardBg)
                                .border(1.dp, cardBorder, RoundedCornerShape(16.dp))
                                .clickable { onSelectMode(mode) }
                                .padding(horizontal = 12.dp, vertical = 10.dp)
                                .testTag("schedule_mode_card_${mode.name.lowercase(Locale.US)}"),
                            verticalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = mode.label,
                                    style = QuantTextStyles.LabelMd.copy(fontWeight = FontWeight.SemiBold),
                                    color = if (isSelected) accentColor else colors.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (previewT != null) {
                                    Text(
                                        text = "${previewT}T",
                                        style = QuantTextStyles.DataTabular,
                                        color = if (isSelected) accentColor else colors.onSurfaceVariant
                                    )
                                }
                            }
                            Text(
                                text = mode.scenarioHint,
                                style = QuantTextStyles.LabelSm,
                                color = colors.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun ManualThreadOverrideRow(
    selectedOverride: Int?,
    recommendedForMode: Int,
    onSelectOverride: (Int?) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val semantic = QuantTheme.colors

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = "MANUAL THREAD OVERRIDE (AUTO = ${recommendedForMode}T)",
            style = QuantTextStyles.LabelSm,
            color = colors.onSurfaceVariant
        )
        val options: List<Int?> = listOf(null, 2, 4, 6, 8)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            options.forEach { value ->
                val isSelected = selectedOverride == value
                val label = if (value == null) "Auto" else "${value}T"
                val tagSuffix = value?.let { "${it}t" } ?: "auto"
                Box(
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .clip(RoundedCornerShape(12.dp))
                        .background(if (isSelected) semantic.emerald else colors.surfaceContainer)
                        .border(
                            1.dp,
                            if (isSelected) semantic.emerald else colors.outlineVariant.copy(alpha = 0.55f),
                            RoundedCornerShape(12.dp)
                        )
                        .clickable { onSelectOverride(value) }
                        .padding(horizontal = 12.dp, vertical = 8.dp)
                        .testTag("manual_threads_chip_$tagSuffix"),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = label,
                        style = QuantTextStyles.LabelMd.copy(fontWeight = FontWeight.Medium),
                        color = if (isSelected) semantic.onEmerald else colors.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
internal fun CalibrationAndBenchmarkPanel(
    snapshot: OrchestratorSnapshot,
    isModelReady: Boolean,
    onRunBenchmark: () -> Unit,
    onCancelBenchmark: () -> Unit,
    onCalibrateThreads: () -> Unit,
    onCancelCalibration: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val semantic = QuantTheme.colors
    val bench = snapshot.lastBenchmark
    val calProgress = snapshot.calibrationProgress
    val lastCal = snapshot.lastCalibration

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (calProgress.running) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    CircularProgressIndicator(
                        color = semantic.emerald,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(14.dp)
                    )
                    Text(
                        text = "Calibrating ${calProgress.currentThreads ?: "-"}T (${calProgress.stepIndex}/${calProgress.totalSteps})...",
                        style = QuantTextStyles.LabelSm,
                        color = semantic.emerald,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Text(
                    text = "Cancel",
                    style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                    color = semantic.onRoseContainer,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .clip(RoundedCornerShape(12.dp))
                        .background(semantic.roseContainer)
                        .border(0.8.dp, semantic.rose.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
                        .clickable(onClick = onCancelCalibration)
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                        .testTag("cancel_calibration_button")
                )
            } else if (snapshot.isBenchmarking) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    CircularProgressIndicator(
                        color = semantic.emerald,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(14.dp)
                    )
                    Text(
                        text = "Benchmarking...",
                        style = QuantTextStyles.LabelSm,
                        color = semantic.emerald,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Text(
                    text = "Cancel",
                    style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                    color = semantic.onRoseContainer,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .clip(RoundedCornerShape(12.dp))
                        .background(semantic.roseContainer)
                        .border(0.8.dp, semantic.rose.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
                        .clickable(onClick = onCancelBenchmark)
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                        .testTag("cancel_benchmark_button")
                )
            } else {
                val canCalibrate = isModelReady && snapshot.runtimeCapabilities.benchmarking && !snapshot.isBenchmarking
                val canBench = isModelReady && snapshot.runtimeCapabilities.benchmarking && !snapshot.isBenchmarking
                Row(
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .clip(RoundedCornerShape(12.dp))
                        .background(if (canCalibrate) semantic.emeraldContainer else colors.surfaceContainer)
                        .border(
                            0.8.dp,
                            if (canCalibrate) semantic.emerald.copy(alpha = 0.5f) else colors.outlineVariant.copy(alpha = 0.5f),
                            RoundedCornerShape(12.dp)
                        )
                        .clickable(enabled = canCalibrate, onClick = onCalibrateThreads)
                        .padding(horizontal = 12.dp, vertical = 8.dp)
                        .testTag("calibrate_threads_button"),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = when {
                            !isModelReady -> "Load Model to Calibrate"
                            !snapshot.runtimeCapabilities.benchmarking -> "Calibrate N/A"
                            else -> "Calibrate Optimal Threads"
                        },
                        style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                        color = if (canCalibrate) semantic.onEmeraldContainer else colors.onSurfaceVariant
                    )
                }

                Row(
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .clip(RoundedCornerShape(12.dp))
                        .background(if (canBench) colors.surfaceContainerHigh else colors.surfaceContainer)
                        .border(
                            0.8.dp,
                            if (canBench) semantic.emerald.copy(alpha = 0.45f) else colors.outlineVariant.copy(alpha = 0.5f),
                            RoundedCornerShape(12.dp)
                        )
                        .clickable(enabled = canBench, onClick = onRunBenchmark)
                        .padding(horizontal = 12.dp, vertical = 8.dp)
                        .testTag("run_benchmark_button"),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = when {
                            !isModelReady -> "Bench (No Model)"
                            !snapshot.runtimeCapabilities.benchmarking -> "Bench N/A"
                            else -> "Run Bench"
                        },
                        style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                        color = if (canBench) semantic.emerald else colors.onSurfaceVariant
                    )
                }
            }
        }

        val calEntries = if (calProgress.running && calProgress.completedEntries.isNotEmpty()) {
            calProgress.completedEntries
        } else {
            lastCal?.entries.orEmpty()
        }
        if (calEntries.isNotEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(colors.surfaceContainerHigh)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = if (lastCal != null && !calProgress.running) {
                        "THREAD CALIBRATION · OPTIMAL ${lastCal.optimalThreads}T"
                    } else {
                        "CALIBRATION SWEEP IN PROGRESS"
                    },
                    style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                    color = semantic.emerald
                )
                calEntries.forEach { entry ->
                    val isWinner = lastCal?.optimalThreads == entry.threads && !calProgress.running
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = if (isWinner) "${entry.threads}T ★ OPTIMAL" else "${entry.threads}T",
                            style = QuantTextStyles.DataTabular.copy(
                                fontWeight = if (isWinner) FontWeight.Bold else FontWeight.Normal
                            ),
                            color = if (isWinner) semantic.emerald else colors.onSurfaceVariant
                        )
                        Text(
                            text = String.format(
                                Locale.US,
                                "PP %.1f · TG %.1f tok/s",
                                entry.prefillTokPerSec,
                                entry.decodeTokPerSec
                            ),
                            style = QuantTextStyles.DataTabular,
                            color = if (isWinner) semantic.emerald else colors.onSurfaceVariant
                        )
                    }
                }
            }
        } else if (bench != null) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(colors.surfaceContainerHigh)
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                Text(
                    text = String.format(
                        Locale.US,
                        "LAST BENCH (%s) · PP %.1f tok/s (%dt) · TG %.1f tok/s (%dt)",
                        bench.measurementMode.label,
                        bench.prefillTokensPerSec,
                        bench.prefillTokens,
                        bench.decodeTokensPerSec,
                        bench.decodeTokens
                    ),
                    style = QuantTextStyles.DataTabular,
                    color = semantic.emerald,
                    modifier = Modifier.testTag("benchmark_summary_text")
                )
                if (bench.notes.isNotBlank()) {
                    Text(
                        text = bench.notes,
                        style = QuantTextStyles.LabelSm,
                        color = colors.onSurfaceVariant,
                        modifier = Modifier.testTag("benchmark_notes_text")
                    )
                }
            }
        }
    }
}
