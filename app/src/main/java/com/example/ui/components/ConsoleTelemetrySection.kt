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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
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
import com.quantchat.hardware.CpuCoreTier
import com.quantchat.hardware.ThermalSeverity
import com.quantchat.resource.OrchestratorSnapshot
import java.util.Locale

@Composable
fun ConsoleTelemetrySection(
    snapshot: OrchestratorSnapshot,
    currentSettings: InferenceSettings,
    acceleratorPreference: AcceleratorPreference,
    contextSize: Int,
    onRefreshCapabilities: () -> Unit,
    onRunVulkanSelfTest: () -> Unit,
    onRunNpuProbe: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = MaterialTheme.colorScheme
    val semantic = QuantTheme.colors
    val profile = snapshot.hardwareProfile
    val metrics = snapshot.liveMetrics ?: profile?.liveMetrics
    val decision = snapshot.schedulingDecision

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(colors.surfaceContainer)
                .border(1.dp, colors.outlineVariant.copy(alpha = 0.5f), RoundedCornerShape(16.dp))
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "CPU TOPOLOGY & SOC",
                    style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                    color = semantic.emerald
                )
                Text(
                    text = "${snapshot.versionInfo.backendId.uppercase(Locale.US)} · ${snapshot.versionInfo.engineVersion}",
                    style = QuantTextStyles.LabelSm,
                    color = colors.onSurfaceVariant
                )
            }

            if (profile != null) {
                val simdText = if (profile.cpuFeatures.isNotEmpty()) {
                    profile.cpuFeatures.joinToString(" · ")
                } else {
                    "Standard ${profile.primaryAbi}"
                }
                TelemetryRow(label = "SoC / SIMD", value = "${profile.socName} · $simdText")
                TelemetryRow(
                    label = "Topology",
                    value = "${profile.cpuClusters.topologyLabel} (${profile.cpuClusters.onlineCores}/${profile.cpuClusters.totalCores} online)"
                )

                if (profile.cpuClusters.clusters.isNotEmpty()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(colors.surfaceContainerHigh)
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        profile.cpuClusters.clusters.forEach { group ->
                            val tierColor = when (group.tier) {
                                CpuCoreTier.PRIME -> semantic.emerald
                                CpuCoreTier.BIG -> colors.onSurface
                                CpuCoreTier.LITTLE, CpuCoreTier.UNKNOWN -> colors.onSurfaceVariant
                            }
                            val freqText = if (group.maxFreqMhz > 0) "${group.maxFreqMhz}MHz" else "freq hidden"
                            val capText = group.capacity?.let { "cap $it" } ?: "freq-sorted"
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = "${group.tier.label} · ${group.coreIds.size}C (cpu ${group.coreIds.first()}–${group.coreIds.last()})",
                                    style = QuantTextStyles.LabelSm,
                                    color = tierColor
                                )
                                Text(
                                    text = "$freqText · $capText",
                                    style = QuantTextStyles.DataTabular,
                                    color = colors.onSurfaceVariant
                                )
                            }
                        }
                        if (profile.cpuClusters.sysfsRestricted) {
                            Text(
                                text = "Some sysfs capacity nodes hidden by kernel · using frequency/core fallback.",
                                style = QuantTextStyles.LabelSm,
                                color = colors.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            if (metrics != null) {
                val thermalColor = when (metrics.thermalSeverity) {
                    ThermalSeverity.MODERATE -> semantic.amber
                    ThermalSeverity.SEVERE, ThermalSeverity.CRITICAL -> semantic.rose
                    else -> semantic.emerald
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "Memory / Thermal",
                        style = QuantTextStyles.LabelSm,
                        color = colors.onSurfaceVariant
                    )
                    Text(
                        text = "${metrics.availableRamMb}MB / ${metrics.totalRamMb}MB free · ${metrics.thermalSeverity.label}",
                        style = QuantTextStyles.DataTabular,
                        color = thermalColor
                    )
                }
            }

            if (decision != null) {
                TelemetryRow(
                    label = "Active Policy",
                    value = "${decision.effectiveMode.label} · ${decision.effectiveThreads}T (${decision.priorityHint.label})"
                )
            } else if (currentSettings.calibratedOptimalThreads != null) {
                TelemetryRow(
                    label = "Calibrated Base",
                    value = "${currentSettings.calibratedOptimalThreads}T saved on this device"
                )
            }
        }

        UnifiedCapabilitiesCard(
            deviceCapabilities = snapshot.deviceCapabilities,
            backendStatus = snapshot.backendRuntimeStatus,
            acceleratorPreference = acceleratorPreference,
            mmapLifecycle = snapshot.mmapLifecycle,
            runtimeCapabilities = snapshot.runtimeCapabilities,
            activeModelRole = snapshot.activeModelRole,
            onRefreshCapabilities = onRefreshCapabilities
        )

        ProcessAndAdmissionTelemetrySection(
            liveMetrics = metrics,
            lastAdmission = snapshot.lastAdmission,
            contextSize = contextSize
        )

        ThermalStatusMatrixCard(
            thermalState = snapshot.thermalState
        )

        val vk = snapshot.vulkanCapabilities ?: profile?.vulkanCapabilities
        val backendStatus = snapshot.backendRuntimeStatus
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(colors.surfaceContainer)
                .border(1.dp, colors.outlineVariant.copy(alpha = 0.5f), RoundedCornerShape(16.dp))
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "GPU · VULKAN ACCELERATION",
                    style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                    color = if (vk?.isUsableForInference == true) semantic.emerald else colors.onSurfaceVariant
                )
                Text(
                    text = "Run GPU Probe",
                    style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                    color = semantic.emerald,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .clip(RoundedCornerShape(12.dp))
                        .background(semantic.emeraldContainer.copy(alpha = 0.45f))
                        .border(0.8.dp, semantic.emerald.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
                        .clickable(onClick = onRunVulkanSelfTest)
                        .padding(horizontal = 10.dp, vertical = 5.dp)
                        .testTag("run_vulkan_probe_button")
                )
            }
            if (vk != null) {
                TelemetryRow(
                    label = "GPU / Vulkan",
                    value = listOfNotNull(
                        vk.deviceName ?: vk.vendorLabel,
                        "VK ${vk.vulkanApiVersionLabel ?: vk.systemVulkanVersion}"
                    ).joinToString(" · ")
                )
                TelemetryRow(
                    label = "Self-Test",
                    value = if (vk.isUsableForInference) {
                        "Verified (16bit=${if (vk.supports16BitStorage) "Y" else "N"} · FP16=${if (vk.supportsFp16Compute) "Y" else "N"})"
                    } else {
                        vk.status.label
                    }
                )
                if (!vk.reason.isNullOrBlank()) {
                    Text(
                        text = vk.reason.orEmpty(),
                        style = QuantTextStyles.LabelSm,
                        color = if (vk.isUsableForInference) colors.onSurfaceVariant else semantic.rose
                    )
                }
            } else {
                TelemetryRow(
                    label = "GPU Status",
                    value = profile?.gpuStatusSummary ?: "Probing..."
                )
            }
            if (backendStatus.fallbackOccurred && !backendStatus.fallbackReason.isNullOrBlank()) {
                Text(
                    text = "CPU Auto-Fallback Active: ${backendStatus.fallbackReason}",
                    style = QuantTextStyles.LabelSm,
                    color = semantic.rose
                )
            }
            Text(
                text = profile?.openClStatusNote ?: "OpenCL deferred to compatibility track",
                style = QuantTextStyles.LabelSm,
                color = colors.onSurfaceVariant
            )
        }

        NpuDiagnosticsSection(
            npuCapabilities = snapshot.npuCapabilities ?: profile?.npuCapabilities,
            compatibilityReport = snapshot.npuCompatibilityReport,
            onRunNpuProbe = onRunNpuProbe
        )
    }
}

@Composable
private fun TelemetryRow(label: String, value: String) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(text = label, style = QuantTextStyles.LabelSm, color = colors.onSurfaceVariant)
        Text(text = value, style = QuantTextStyles.LabelSm, color = colors.onSurface)
    }
}
