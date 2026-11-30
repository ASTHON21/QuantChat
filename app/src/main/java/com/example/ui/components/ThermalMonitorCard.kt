package com.example.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.ui.theme.QuantTextStyles
import com.example.ui.theme.QuantTheme
import com.quantchat.engine.core.DeviceCapabilities
import com.quantchat.engine.core.ThermalInferenceAction
import com.quantchat.hardware.ThermalSeverity
import com.quantchat.resource.ThermalRuntimeActionState
import java.util.Locale

@Composable
fun ThermalStatusMatrixCard(
    thermalState: ThermalRuntimeActionState,
    modifier: Modifier = Modifier
) {
    val colors = MaterialTheme.colorScheme
    val semantic = QuantTheme.colors

    val accent = when (thermalState.severity) {
        ThermalSeverity.CRITICAL, ThermalSeverity.SEVERE -> semantic.rose
        ThermalSeverity.MODERATE -> semantic.amber
        ThermalSeverity.NOMINAL, ThermalSeverity.LIGHT, ThermalSeverity.UNAVAILABLE -> semantic.emerald
    }

    val tierRows = listOf(
        Triple(
            "NONE / LIGHT",
            "Normal inference",
            thermalState.action == ThermalInferenceAction.NORMAL
        ),
        Triple(
            "MODERATE",
            "Reduce threads or GPU load",
            thermalState.action == ThermalInferenceAction.REDUCE_THREADS_AND_GPU
        ),
        Triple(
            "SEVERE",
            "Throttle speed · pause non-essential tasks",
            thermalState.action == ThermalInferenceAction.THROTTLE_SPEED_AND_PAUSE_NON_ESSENTIAL
        ),
        Triple(
            "CRITICAL",
            "Stop inference & safely release resources",
            thermalState.action == ThermalInferenceAction.STOP_AND_RELEASE
        )
    )

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(colors.surfaceContainer)
            .border(1.dp, accent.copy(alpha = 0.45f), RoundedCornerShape(16.dp))
            .padding(14.dp)
            .testTag("thermal_governance_card"),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "THERMAL MONITOR · POWERMANAGER API",
                style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                color = accent
            )
            Text(
                text = "${thermalState.severity.label.uppercase(Locale.US)} (${thermalState.severity.statusCode})",
                style = QuantTextStyles.DataTabular,
                color = accent
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(text = "Active Action", style = QuantTextStyles.LabelSm, color = colors.onSurfaceVariant)
            Text(
                text = "${thermalState.action.title} · ${thermalState.threadCap}T · GPU ${(thermalState.gpuLoadScaleFactor * 100).toInt()}%",
                style = QuantTextStyles.DataTabular,
                color = colors.onSurface
            )
        }

        if (thermalState.tokenPacingDelayMs > 0L || thermalState.nonEssentialTasksPaused || thermalState.inferenceBlocked) {
            val detail = buildList {
                if (thermalState.tokenPacingDelayMs > 0L) add("Pacing ${thermalState.tokenPacingDelayMs}ms/tok")
                if (thermalState.nonEssentialTasksPaused) add("Downloads/Bench paused")
                if (thermalState.inferenceBlocked) add("Inference halted")
                if (thermalState.emergencyReleaseCount > 0) add("Releases: ${thermalState.emergencyReleaseCount}")
            }.joinToString(" · ")
            Text(
                text = detail,
                style = QuantTextStyles.LabelSm,
                color = semantic.rose
            )
        }

        thermalState.thermalHeadroomForecast?.let { headroom ->
            Text(
                text = String.format(Locale.US, "PowerManager 10s thermal headroom: %.2f", headroom),
                style = QuantTextStyles.LabelSm,
                color = colors.onSurfaceVariant
            )
        }

        HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.45f), thickness = 0.6.dp)

        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            tierRows.forEach { (tierLabel, behavior, isCurrent) ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (isCurrent) accent.copy(alpha = 0.16f) else colors.surfaceContainerHigh)
                        .padding(horizontal = 9.dp, vertical = 5.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (isCurrent) "▶ $tierLabel" else tierLabel,
                        style = QuantTextStyles.LabelSm.copy(
                            fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Normal
                        ),
                        color = if (isCurrent) accent else colors.onSurfaceVariant
                    )
                    Text(
                        text = behavior,
                        style = QuantTextStyles.LabelSm,
                        color = if (isCurrent) colors.onSurface else colors.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
fun ChatThermalGuardBanner(
    thermalState: ThermalRuntimeActionState,
    modifier: Modifier = Modifier
) {
    val colors = MaterialTheme.colorScheme
    val semantic = QuantTheme.colors

    if (!thermalState.autoProtectionEnabled ||
        thermalState.severity.statusCode < DeviceCapabilities.THERMAL_STATUS_MODERATE
    ) {
        return
    }

    val isSevereOrCritical = thermalState.severity.statusCode >= DeviceCapabilities.THERMAL_STATUS_SEVERE
    val bannerColor = if (isSevereOrCritical) semantic.rose else semantic.amber
    val bgColor = if (isSevereOrCritical) semantic.roseContainer.copy(alpha = 0.6f) else semantic.amberContainer.copy(alpha = 0.55f)
    val headline = when (thermalState.severity) {
        ThermalSeverity.CRITICAL -> "CRITICAL TEMP · INFERENCE STOPPED & MEMORY RELEASED"
        ThermalSeverity.SEVERE -> "SEVERE TEMP · SPEED THROTTLED & NON-ESSENTIAL PAUSED"
        ThermalSeverity.MODERATE -> "MODERATE TEMP · THREADS & GPU LOAD REDUCED"
        else -> "THERMAL GUARD ACTIVE"
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(bgColor)
            .border(1.dp, bannerColor.copy(alpha = 0.45f), RoundedCornerShape(14.dp))
            .padding(horizontal = 12.dp, vertical = 7.dp)
            .testTag("chat_thermal_guard_banner"),
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Text(
            text = headline,
            style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
            color = bannerColor
        )
        Text(
            text = thermalState.lastThermalEventNote ?: thermalState.severity.recommendedBehaviorSummary,
            style = QuantTextStyles.LabelSm,
            color = colors.onSurface
        )
    }
}
