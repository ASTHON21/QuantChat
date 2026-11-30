package com.example.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.data.InferenceSettings
import com.example.ui.theme.QuantTextStyles
import com.example.ui.theme.QuantTheme
import com.quantchat.engine.core.AcceleratorPreference
import com.quantchat.engine.core.CpuScheduleMode
import com.quantchat.resource.GpuOffloadPlanner
import com.quantchat.resource.OrchestratorSnapshot
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun ConsoleComputeSection(
    snapshot: OrchestratorSnapshot,
    currentSettings: InferenceSettings,
    isModelReady: Boolean,
    onSelectAcceleratorPreference: (AcceleratorPreference) -> Unit,
    onUpdateSettings: (InferenceSettings) -> Unit,
    onSelectScheduleMode: (CpuScheduleMode) -> Unit,
    onToggleAutoThermal: (Boolean) -> Unit,
    onRunBenchmark: () -> Unit,
    onCancelBenchmark: () -> Unit,
    onCalibrateThreads: () -> Unit,
    onCancelCalibration: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = MaterialTheme.colorScheme
    val semantic = QuantTheme.colors

    val totalLayersForSlider = (snapshot.gpuOffloadPlan?.totalLayers ?: 32).coerceIn(1, 128)
    var sliderManualLayers by remember(currentSettings.manualGpuLayers, totalLayersForSlider) {
        mutableIntStateOf(currentSettings.manualGpuLayers.coerceIn(0, totalLayersForSlider))
    }

    val liveOffloadPreview = remember(
        snapshot,
        currentSettings.acceleratorPreference,
        currentSettings.autoGpuLayerOffload,
        sliderManualLayers,
        currentSettings.contextSize
    ) {
        val basePlan = snapshot.gpuOffloadPlan
        val metrics = snapshot.liveMetrics ?: snapshot.hardwareProfile?.liveMetrics
        val probe = snapshot.vulkanCapabilities
        if (metrics != null) {
            val estSizeBytes = (snapshot.lastAdmission?.estimatedMemoryMb ?: 2048L) * 1024L * 1024L
            GpuOffloadPlanner.planOffload(
                fileSizeBytes = estSizeBytes,
                header = null,
                contextSize = currentSettings.contextSize,
                availableRamMb = metrics.availableRamMb,
                lowMemory = metrics.lowMemory,
                vulkanProbe = probe,
                preference = currentSettings.acceleratorPreference,
                autoOffload = currentSettings.autoGpuLayerOffload,
                manualLayersOverride = sliderManualLayers
            ).copy(totalLayers = basePlan?.totalLayers ?: totalLayersForSlider)
        } else {
            basePlan
        }
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        AcceleratorPreferenceSelector(
            selectedPreference = currentSettings.acceleratorPreference,
            onSelectPreference = onSelectAcceleratorPreference
        )

        GpuLayerOffloadCard(
            preference = currentSettings.acceleratorPreference,
            autoGpuLayerOffload = currentSettings.autoGpuLayerOffload,
            manualGpuLayers = sliderManualLayers,
            totalLayers = totalLayersForSlider,
            recommendedLayers = liveOffloadPreview?.recommendedLayers ?: 0,
            effectiveLayers = if (currentSettings.acceleratorPreference == AcceleratorPreference.CPU_ONLY) {
                0
            } else if (currentSettings.autoGpuLayerOffload) {
                liveOffloadPreview?.recommendedLayers ?: 0
            } else {
                sliderManualLayers.coerceIn(0, totalLayersForSlider)
            },
            estimatedGpuMb = liveOffloadPreview?.estimatedGpuMemoryMb ?: 0L,
            estimatedCpuMb = liveOffloadPreview?.estimatedCpuMemoryMb ?: 0L,
            policySummary = liveOffloadPreview?.policySummary ?: "Auto RAM/VRAM calculation active",
            onToggleAuto = { auto ->
                val resolvedManual = if (!auto && sliderManualLayers == 0 && (liveOffloadPreview?.recommendedLayers ?: 0) > 0) {
                    liveOffloadPreview?.recommendedLayers ?: 0
                } else {
                    sliderManualLayers
                }
                sliderManualLayers = resolvedManual
                onUpdateSettings(
                    currentSettings.copy(
                        autoGpuLayerOffload = auto,
                        manualGpuLayers = resolvedManual
                    )
                )
            },
            onManualLayersChange = { sliderManualLayers = it },
            onManualLayersCommit = {
                onUpdateSettings(
                    currentSettings.copy(
                        autoGpuLayerOffload = false,
                        manualGpuLayers = sliderManualLayers
                    )
                )
            }
        )

        CpuScheduleModeGrid(
            selectedMode = currentSettings.scheduleMode,
            modeThreadPreview = snapshot.modeThreadPreview,
            isThermallyThrottled = snapshot.schedulingDecision?.isThermallyThrottled == true,
            onSelectMode = onSelectScheduleMode
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(colors.surfaceContainer)
                .border(1.dp, colors.outlineVariant.copy(alpha = 0.5f), RoundedCornerShape(16.dp))
                .clickable { onToggleAutoThermal(!currentSettings.autoThermalDownshift) }
                .padding(horizontal = 14.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
                Text(
                    text = "Auto Thermal Safe Protection",
                    style = QuantTextStyles.LabelMd.copy(fontWeight = FontWeight.SemiBold),
                    color = colors.onSurface
                )
                Text(
                    text = "Downshift threads at Moderate+ temperature and restore when cooled.",
                    style = QuantTextStyles.BodySm,
                    color = colors.onSurfaceVariant
                )
            }
            Switch(
                checked = currentSettings.autoThermalDownshift,
                onCheckedChange = onToggleAutoThermal,
                modifier = Modifier.testTag("auto_thermal_switch"),
                colors = SwitchDefaults.colors(
                    checkedThumbColor = semantic.onEmerald,
                    checkedTrackColor = semantic.emerald,
                    uncheckedThumbColor = colors.outline,
                    uncheckedTrackColor = colors.surfaceContainerHighest
                )
            )
        }

        ManualThreadOverrideRow(
            selectedOverride = currentSettings.manualThreadsOverride,
            recommendedForMode = snapshot.modeThreadPreview[currentSettings.scheduleMode]
                ?: snapshot.recommendedThreads,
            onSelectOverride = { overrideThreads ->
                val resolvedThreads = overrideThreads
                    ?: snapshot.modeThreadPreview[currentSettings.scheduleMode]
                    ?: currentSettings.threads
                onUpdateSettings(
                    currentSettings.copy(
                        manualThreadsOverride = overrideThreads,
                        threads = resolvedThreads
                    )
                )
            }
        )

        HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.45f), thickness = 0.8.dp)

        CalibrationAndBenchmarkPanel(
            snapshot = snapshot,
            isModelReady = isModelReady,
            onRunBenchmark = onRunBenchmark,
            onCancelBenchmark = onCancelBenchmark,
            onCalibrateThreads = onCalibrateThreads,
            onCancelCalibration = onCancelCalibration
        )
    }
}

@Composable
private fun AcceleratorPreferenceSelector(
    selectedPreference: AcceleratorPreference,
    onSelectPreference: (AcceleratorPreference) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val semantic = QuantTheme.colors

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = "ACCELERATOR BACKEND",
            style = QuantTextStyles.LabelSm,
            color = colors.onSurfaceVariant
        )
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            AcceleratorPreference.entries.forEach { pref ->
                val isSelected = selectedPreference == pref
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(
                            if (isSelected) semantic.emeraldContainer.copy(alpha = 0.55f)
                            else colors.surfaceContainer
                        )
                        .border(
                            1.dp,
                            if (isSelected) semantic.emerald else colors.outlineVariant.copy(alpha = 0.5f),
                            RoundedCornerShape(16.dp)
                        )
                        .clickable { onSelectPreference(pref) }
                        .padding(horizontal = 14.dp, vertical = 11.dp)
                        .testTag("accelerator_pref_${pref.name.lowercase(Locale.US)}"),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                        Text(
                            text = pref.label,
                            style = QuantTextStyles.LabelMd.copy(fontWeight = FontWeight.SemiBold),
                            color = if (isSelected) semantic.emerald else colors.onSurface
                        )
                        Text(
                            text = pref.description,
                            style = QuantTextStyles.LabelSm,
                            color = colors.onSurfaceVariant
                        )
                    }
                    Text(
                        text = if (isSelected) "ACTIVE" else "SELECT",
                        style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                        color = if (isSelected) semantic.onEmeraldContainer else colors.onSurfaceVariant,
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .background(
                                if (isSelected) semantic.emeraldContainer else colors.surfaceContainerHigh
                            )
                            .padding(horizontal = 10.dp, vertical = 4.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun GpuLayerOffloadCard(
    preference: AcceleratorPreference,
    autoGpuLayerOffload: Boolean,
    manualGpuLayers: Int,
    totalLayers: Int,
    recommendedLayers: Int,
    effectiveLayers: Int,
    estimatedGpuMb: Long,
    estimatedCpuMb: Long,
    policySummary: String,
    onToggleAuto: (Boolean) -> Unit,
    onManualLayersChange: (Int) -> Unit,
    onManualLayersCommit: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val semantic = QuantTheme.colors
    val isCpuForced = preference == AcceleratorPreference.CPU_ONLY

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(colors.surfaceContainer)
            .border(1.dp, colors.outlineVariant.copy(alpha = 0.5f), RoundedCornerShape(16.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                Text(
                    text = "GPU LAYER OFFLOAD (N_GPU_LAYERS)",
                    style = QuantTextStyles.LabelSm,
                    color = if (isCpuForced) colors.onSurfaceVariant else semantic.emerald
                )
                Text(
                    text = if (isCpuForced) "0 / ${totalLayers}L (CPU Only)" else "$effectiveLayers / ${totalLayers}L offloaded",
                    style = QuantTextStyles.DataTabular.copy(fontWeight = FontWeight.SemiBold),
                    color = colors.onSurface
                )
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = "Auto",
                    style = QuantTextStyles.LabelSm,
                    color = colors.onSurfaceVariant
                )
                Switch(
                    checked = autoGpuLayerOffload,
                    enabled = !isCpuForced,
                    onCheckedChange = onToggleAuto,
                    modifier = Modifier.testTag("auto_gpu_offload_switch"),
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = semantic.onEmerald,
                        checkedTrackColor = semantic.emerald,
                        uncheckedThumbColor = colors.outline,
                        uncheckedTrackColor = colors.surfaceContainerHighest
                    )
                )
            }
        }

        val sliderValue = if (isCpuForced) 0 else if (autoGpuLayerOffload) recommendedLayers else manualGpuLayers
        Slider(
            value = sliderValue.toFloat(),
            enabled = !isCpuForced && !autoGpuLayerOffload,
            onValueChange = { value ->
                onManualLayersChange(value.roundToInt().coerceIn(0, totalLayers))
            },
            onValueChangeFinished = onManualLayersCommit,
            valueRange = 0f..totalLayers.toFloat().coerceAtLeast(1f),
            steps = (totalLayers - 1).coerceAtLeast(0),
            modifier = Modifier.testTag("manual_gpu_layers_slider"),
            colors = SliderDefaults.colors(
                thumbColor = semantic.emerald,
                activeTrackColor = semantic.emerald,
                inactiveTrackColor = colors.surfaceContainerHighest,
                disabledThumbColor = colors.outline,
                disabledActiveTrackColor = colors.outline.copy(alpha = 0.4f)
            )
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "Est. GPU: ~${estimatedGpuMb}MB",
                style = QuantTextStyles.DataTabular,
                color = if (effectiveLayers > 0 && !isCpuForced) semantic.emerald else colors.onSurfaceVariant
            )
            Text(
                text = "Est. CPU/KV: ~${estimatedCpuMb}MB",
                style = QuantTextStyles.DataTabular,
                color = colors.onSurfaceVariant
            )
        }
        Text(
            text = policySummary,
            style = QuantTextStyles.LabelSm,
            color = colors.onSurfaceVariant
        )
    }
}
