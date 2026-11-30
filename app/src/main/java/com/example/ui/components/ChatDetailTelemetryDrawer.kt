package com.example.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.outlined.Cached
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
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
import com.example.data.InferenceSettings
import com.example.data.LocalRuntimeState
import com.example.ui.theme.QuantTextStyles
import com.example.ui.theme.QuantTheme
import com.quantchat.engine.core.AcceleratorBackendType
import com.quantchat.engine.core.AcceleratorPreference
import com.quantchat.engine.core.CpuScheduleMode
import com.quantchat.hardware.ThermalSeverity
import com.quantchat.resource.OrchestratorSnapshot
import java.util.Locale

@Composable
fun ChatDetailTelemetryBar(
    runtimeState: LocalRuntimeState,
    inferenceSettings: InferenceSettings,
    orchestratorSnapshot: OrchestratorSnapshot?,
    drawerExpanded: Boolean,
    onToggleDrawer: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val semantic = QuantTheme.colors

    val budget = orchestratorSnapshot?.lastContextBudget
    val backendStatus = orchestratorSnapshot?.backendRuntimeStatus
    val isGpuActive = backendStatus?.activeBackend == AcceleratorBackendType.VULKAN_GPU
    val isFallback = backendStatus?.fallbackOccurred == true
    val decision = orchestratorSnapshot?.schedulingDecision
    val effectiveMode = decision?.effectiveMode ?: inferenceSettings.scheduleMode
    val effectiveThreads = decision?.effectiveThreads ?: inferenceSettings.threads
    val isThrottled = decision?.isThermallyThrottled == true
    val thermalSeverity = orchestratorSnapshot?.liveMetrics?.thermalSeverity ?: ThermalSeverity.NOMINAL

    val accelShort = when {
        isGpuActive -> "VK ${backendStatus.appliedGpuLayers}L"
        isFallback -> "CPU Fallback"
        else -> "CPU"
    }
    val statusTone = when {
        isThrottled || isFallback || thermalSeverity == ThermalSeverity.SEVERE || thermalSeverity == ThermalSeverity.CRITICAL -> semantic.rose
        thermalSeverity == ThermalSeverity.MODERATE -> semantic.amber
        runtimeState is LocalRuntimeState.Ready -> semantic.emerald
        else -> colors.onSurfaceVariant
    }
    val pillBg = when {
        isThrottled || isFallback || thermalSeverity == ThermalSeverity.SEVERE || thermalSeverity == ThermalSeverity.CRITICAL ->
            semantic.roseContainer.copy(alpha = 0.6f)
        thermalSeverity == ThermalSeverity.MODERATE -> semantic.amberContainer.copy(alpha = 0.55f)
        else -> colors.surfaceContainerLow
    }

    val ctxSummary = if (budget != null) {
        "CTX ${budget.promptTokens}/${budget.contextLimit}" + if (budget.kvCacheHit) " · KV" else ""
    } else {
        "CTX ${inferenceSettings.contextSize}"
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .minimumInteractiveComponentSize()
            .clip(RoundedCornerShape(16.dp))
            .background(pillBg)
            .border(1.dp, statusTone.copy(alpha = 0.35f), RoundedCornerShape(16.dp))
            .clickable(onClick = onToggleDrawer)
            .padding(horizontal = 12.dp, vertical = 7.dp)
            .testTag("chat_telemetry_pill"),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = "$ctxSummary · $accelShort · ${effectiveMode.label} ${effectiveThreads}T",
            style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.Medium),
            color = colors.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).padding(end = 8.dp)
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                text = when (runtimeState) {
                    is LocalRuntimeState.Ready -> "OFFLINE"
                    is LocalRuntimeState.Loading -> "LOADING"
                    is LocalRuntimeState.Error -> "ERROR"
                    is LocalRuntimeState.Unloaded -> "IDLE"
                },
                style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                color = statusTone
            )
            Icon(
                imageVector = if (drawerExpanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                contentDescription = if (drawerExpanded) "Hide telemetry drawer" else "Show telemetry drawer",
                tint = statusTone,
                modifier = Modifier.size(16.dp)
            )
        }
    }
}

@Composable
fun ChatDetailTelemetryDrawer(
    visible: Boolean,
    isReady: Boolean,
    chatSupported: Boolean,
    inferenceSettings: InferenceSettings,
    orchestratorSnapshot: OrchestratorSnapshot?,
    onSelectAcceleratorPreference: (AcceleratorPreference) -> Unit,
    onSelectScheduleMode: (CpuScheduleMode) -> Unit,
    onToggleAutoThermal: (Boolean) -> Unit,
    onResetKvCache: () -> Unit,
    onOpenQuickSettings: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val semantic = QuantTheme.colors

    AnimatedVisibility(
        visible = visible,
        enter = expandVertically(spring(stiffness = Spring.StiffnessMediumLow)) + fadeIn(tween(200)),
        exit = shrinkVertically(spring(stiffness = Spring.StiffnessMediumLow)) + fadeOut(tween(150))
    ) {
        val budget = orchestratorSnapshot?.lastContextBudget
        val usedFraction = if (budget != null && budget.contextLimit > 0) {
            (budget.promptTokens.toFloat() / budget.contextLimit.toFloat()).coerceIn(0f, 1f)
        } else {
            0f
        }
        val budgetColor = when {
            usedFraction >= 0.85f -> semantic.rose
            usedFraction >= 0.65f -> semantic.amber
            else -> semantic.emerald
        }

        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp)
                .padding(bottom = 8.dp)
                .testTag("chat_telemetry_drawer"),
            shape = RoundedCornerShape(20.dp),
            color = colors.surfaceContainerLow
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, colors.outlineVariant.copy(alpha = 0.5f), RoundedCornerShape(20.dp))
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // Context Budget Progress Bar
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (budget != null) {
                            "Context Budget: ${budget.promptTokens} / ${budget.contextLimit} tokens"
                        } else {
                            "Context Window: ${inferenceSettings.contextSize} tokens"
                        },
                        style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                        color = colors.onSurface
                    )
                    Text(
                        text = "Temp ${String.format(Locale.US, "%.2f", inferenceSettings.temperature)}",
                        style = QuantTextStyles.DataTabular,
                        color = semantic.emerald
                    )
                }
                if (budget != null) {
                    LinearProgressIndicator(
                        progress = { usedFraction },
                        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(50)),
                        color = budgetColor,
                        trackColor = colors.surfaceContainerHighest
                    )
                }

                // Accelerator Quick Pills
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "ACCELERATOR BACKEND",
                        style = QuantTextStyles.LabelSm,
                        color = colors.onSurfaceVariant
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        AcceleratorPreference.entries.forEach { pref ->
                            val selected = inferenceSettings.acceleratorPreference == pref
                            val label = when (pref) {
                                AcceleratorPreference.AUTO -> "Auto"
                                AcceleratorPreference.PREFER_VULKAN -> "Vulkan"
                                AcceleratorPreference.CPU_ONLY -> "CPU"
                            }
                            Text(
                                text = label,
                                style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                                color = if (selected) semantic.onEmerald else colors.onSurfaceVariant,
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .clip(RoundedCornerShape(50))
                                    .background(if (selected) semantic.emerald else colors.surfaceContainerHigh)
                                    .clickable { onSelectAcceleratorPreference(pref) }
                                    .padding(horizontal = 12.dp, vertical = 6.dp)
                                    .testTag("accel_menu_${pref.name.lowercase(Locale.US)}")
                            )
                        }
                    }
                }

                // CPU Schedule Quick Pills
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "CPU SCHEDULE PROFILE",
                        style = QuantTextStyles.LabelSm,
                        color = colors.onSurfaceVariant
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        CpuScheduleMode.entries.forEach { mode ->
                            val selected = inferenceSettings.scheduleMode == mode
                            val previewT = orchestratorSnapshot?.modeThreadPreview?.get(mode)
                            val accent = if (mode == CpuScheduleMode.THERMAL_SAFE) semantic.rose else semantic.emerald
                            val onAccent = if (mode == CpuScheduleMode.THERMAL_SAFE) semantic.onRose else semantic.onEmerald
                            Text(
                                text = if (previewT != null) "${mode.label} · ${previewT}T" else mode.label,
                                style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                                color = if (selected) onAccent else colors.onSurfaceVariant,
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .clip(RoundedCornerShape(50))
                                    .background(if (selected) accent else colors.surfaceContainerHigh)
                                    .clickable { onSelectScheduleMode(mode) }
                                    .padding(horizontal = 12.dp, vertical = 6.dp)
                                    .testTag("schedule_menu_mode_${mode.name.lowercase(Locale.US)}")
                            )
                        }
                    }
                }

                // Auto Thermal Toggle + Quick Actions
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Switch(
                            checked = inferenceSettings.autoThermalDownshift,
                            onCheckedChange = onToggleAutoThermal,
                            modifier = Modifier.testTag("schedule_menu_auto_thermal_toggle"),
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = semantic.onEmerald,
                                checkedTrackColor = semantic.emerald
                            )
                        )
                        Text(
                            text = "Auto Thermal Safe",
                            style = QuantTextStyles.LabelSm,
                            color = colors.onSurface
                        )
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (isReady && chatSupported) {
                            Row(
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .clip(RoundedCornerShape(50))
                                    .background(colors.surfaceContainerHigh)
                                    .clickable(onClick = onResetKvCache)
                                    .padding(horizontal = 10.dp, vertical = 6.dp)
                                    .testTag("drawer_reset_kv_cache_button"),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Cached,
                                    contentDescription = "Reset KV Cache",
                                    tint = semantic.emerald,
                                    modifier = Modifier.size(14.dp)
                                )
                                Text(
                                    text = "Reset KV",
                                    style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                                    color = colors.onSurface
                                )
                            }
                        }
                        Row(
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .clip(RoundedCornerShape(50))
                                .background(semantic.emeraldContainer)
                                .clickable(onClick = onOpenQuickSettings)
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Tune,
                                contentDescription = "Quick Settings",
                                tint = semantic.onEmeraldContainer,
                                modifier = Modifier.size(14.dp)
                            )
                            Text(
                                text = "Chat Tuning",
                                style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                                color = semantic.onEmeraldContainer
                            )
                        }
                    }
                }
            }
        }
    }
}
