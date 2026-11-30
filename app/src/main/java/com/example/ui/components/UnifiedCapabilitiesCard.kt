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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.ui.theme.QuantTextStyles
import com.example.ui.theme.QuantTheme
import com.quantchat.engine.core.AcceleratorBackendType
import com.quantchat.engine.core.AcceleratorPreference
import com.quantchat.engine.core.BackendRuntimeStatus
import com.quantchat.engine.core.DeviceCapabilities
import com.quantchat.engine.core.DeviceCapabilitiesPolicy
import com.quantchat.engine.core.MmapLifecycleSnapshot
import com.quantchat.engine.core.ModelCapabilityRole
import com.quantchat.engine.core.RuntimeCapabilities
import java.util.Locale

@Composable
fun UnifiedCapabilitiesCard(
    deviceCapabilities: DeviceCapabilities?,
    backendStatus: BackendRuntimeStatus,
    acceleratorPreference: AcceleratorPreference,
    onRefreshCapabilities: () -> Unit,
    mmapLifecycle: MmapLifecycleSnapshot? = null,
    runtimeCapabilities: RuntimeCapabilities = RuntimeCapabilities.UNLOADED_DEFAULT,
    activeModelRole: ModelCapabilityRole = ModelCapabilityRole.UNKNOWN,
    modifier: Modifier = Modifier
) {
    val colors = MaterialTheme.colorScheme
    val semantic = QuantTheme.colors

    val thermalLabel = deviceCapabilities?.let { thermalStatusLabel(it.thermalStatus) } ?: "Unknown"
    val isThermallyThrottled = deviceCapabilities?.isThermallyThrottled == true
    val gateResult = deviceCapabilities?.let {
        DeviceCapabilitiesPolicy.evaluateGpuEligibility(it, acceleratorPreference)
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(colors.surfaceContainerLow)
            .border(1.dp, colors.outlineVariant.copy(alpha = 0.5f), RoundedCornerShape(16.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp)
            .testTag("unified_device_capabilities_card"),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "UNIFIED DEVICE CAPABILITIES",
                    style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                    color = semantic.emerald
                )
                Text(
                    text = "HardwareManager -> Engine Scheduler",
                    style = QuantTextStyles.LabelSm,
                    color = colors.outline
                )
            }
            Box(
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .clip(RoundedCornerShape(12.dp))
                    .background(colors.surfaceContainerLowest)
                    .border(1.dp, semantic.emerald.copy(alpha = 0.4f), RoundedCornerShape(12.dp))
                    .clickable(onClick = onRefreshCapabilities)
                    .padding(horizontal = 10.dp, vertical = 6.dp)
                    .testTag("refresh_device_capabilities_button"),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "Refresh",
                    style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                    color = semantic.emerald
                )
            }
        }

        if (deviceCapabilities != null) {
            CapRow(
                label = "cpuCores",
                value = "${deviceCapabilities.cpuCores} cores"
            )
            CapRow(
                label = "cpuFeatures",
                value = if (deviceCapabilities.cpuFeatures.isNotEmpty()) {
                    deviceCapabilities.cpuFeatures.sorted().joinToString(" · ")
                } else {
                    "Standard SIMD"
                }
            )
            CapRow(
                label = "gpuBackends",
                value = if (deviceCapabilities.gpuBackends.isNotEmpty()) {
                    deviceCapabilities.gpuBackends.sorted().joinToString(" · ")
                } else {
                    "None (CPU Fallback)"
                },
                valueColor = if (deviceCapabilities.hasVulkanGpu) semantic.emerald else colors.onSurfaceVariant
            )
            CapRow(
                label = "npuAvailable",
                value = if (deviceCapabilities.npuAvailable) "true (Vendor Runtime Ready)" else "false (GGUF -> GPU/CPU)",
                valueColor = if (deviceCapabilities.npuAvailable) semantic.emerald else colors.onSurfaceVariant
            )
            CapRow(
                label = "availableMemoryBytes",
                value = formatMemorySnapshot(deviceCapabilities.availableMemoryBytes)
            )
            CapRow(
                label = "thermalStatus",
                value = "$thermalLabel (${deviceCapabilities.thermalStatus})",
                valueColor = if (isThermallyThrottled) semantic.rose else colors.onSurfaceVariant
            )
            if (mmapLifecycle != null) {
                val mmapText = if (mmapLifecycle.totalActiveMappings > 0) {
                    "${mmapLifecycle.totalActiveMappings} active lease(s) · FileLock"
                } else {
                    "0 active leases (unmapped)"
                }
                CapRow(
                    label = "mmapLifecycle",
                    value = mmapText,
                    valueColor = if (mmapLifecycle.totalActiveMappings > 0) semantic.emerald else colors.onSurfaceVariant
                )
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 2.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(
                        if (isThermallyThrottled) semantic.roseContainer.copy(alpha = 0.65f)
                        else colors.surfaceContainerLowest
                    )
                    .border(
                        1.dp,
                        if (isThermallyThrottled) semantic.rose.copy(alpha = 0.45f)
                        else colors.outlineVariant.copy(alpha = 0.5f),
                        RoundedCornerShape(12.dp)
                    )
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (isThermallyThrottled) {
                            "SCHEDULER · THERMAL GUARD ACTIVE"
                        } else if (gateResult?.gpuEligible == true) {
                            "SCHEDULER · GPU ROUTING ELIGIBLE"
                        } else {
                            "SCHEDULER · CPU ROUTING"
                        },
                        style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                        color = when {
                            isThermallyThrottled -> semantic.rose
                            gateResult?.gpuEligible == true -> semantic.emerald
                            else -> colors.onSurface
                        }
                    )
                    Text(
                        text = backendStatus.statusSummary,
                        style = QuantTextStyles.DataTabular,
                        color = if (backendStatus.activeBackend == AcceleratorBackendType.VULKAN_GPU) {
                            semantic.emerald
                        } else {
                            colors.onSurfaceVariant
                        }
                    )
                }
                val linkDetail = when {
                    deviceCapabilities.isSevereThermal ->
                        "Severe thermal load detected: Vulkan offload blocked & inference threads capped."
                    isThermallyThrottled ->
                        "Moderate thermal status: automatic thread downshift & BACKGROUND priority applied."
                    gateResult != null && !gateResult.gpuEligible && !gateResult.reason.isNullOrBlank() ->
                        gateResult.reason.orEmpty()
                    else ->
                        "Live capabilities synced across hardware probe, admission gate, and engine router."
                }
                Text(
                    text = linkDetail,
                    style = QuantTextStyles.LabelSm,
                    color = if (isThermallyThrottled) semantic.onRoseContainer else colors.onSurfaceVariant
                )
            }
        } else {
            CapRow(label = "Status", value = "Collecting unified DeviceCapabilities snapshot...")
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 4.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(colors.surfaceContainerLowest)
                .border(1.dp, colors.outlineVariant.copy(alpha = 0.5f), RoundedCornerShape(12.dp))
                .padding(horizontal = 10.dp, vertical = 8.dp)
                .testTag("runtime_capabilities_section"),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics(mergeDescendants = true) {}
                    .testTag("runtime_cap_role"),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "RUNTIME CAPABILITIES (ENGINE)",
                    style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                    color = semantic.emerald
                )
                Text(
                    text = activeModelRole.label,
                    style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                    color = when (activeModelRole) {
                        ModelCapabilityRole.DEDICATED_EMBEDDING -> semantic.rose
                        ModelCapabilityRole.GENERATIVE_CHAT -> semantic.emerald
                        else -> colors.onSurfaceVariant
                    }
                )
            }
            CapRow(
                label = "chat",
                value = runtimeCapabilities.chat.toString(),
                valueColor = if (runtimeCapabilities.chat) semantic.emerald else colors.onSurfaceVariant,
                rowModifier = Modifier.testTag("runtime_cap_chat")
            )
            CapRow(
                label = "streaming",
                value = runtimeCapabilities.streaming.toString(),
                valueColor = if (runtimeCapabilities.streaming) semantic.emerald else colors.onSurfaceVariant,
                rowModifier = Modifier.testTag("runtime_cap_streaming")
            )
            CapRow(
                label = "sessionPersistence",
                value = runtimeCapabilities.sessionPersistence.toString(),
                valueColor = if (runtimeCapabilities.sessionPersistence) semantic.emerald else colors.onSurfaceVariant,
                rowModifier = Modifier.testTag("runtime_cap_sessionPersistence")
            )
            CapRow(
                label = "tokenization",
                value = runtimeCapabilities.tokenization.toString(),
                valueColor = if (runtimeCapabilities.tokenization) semantic.emerald else colors.onSurfaceVariant,
                rowModifier = Modifier.testTag("runtime_cap_tokenization")
            )
            CapRow(
                label = "embeddings",
                value = runtimeCapabilities.embeddings.toString(),
                valueColor = if (runtimeCapabilities.embeddings) semantic.emerald else colors.onSurfaceVariant,
                rowModifier = Modifier.testTag("runtime_cap_embeddings")
            )
            CapRow(
                label = "benchmarking",
                value = runtimeCapabilities.benchmarking.toString(),
                valueColor = if (runtimeCapabilities.benchmarking) semantic.emerald else colors.onSurfaceVariant,
                rowModifier = Modifier.testTag("runtime_cap_benchmarking")
            )
            CapRow(
                label = "localHttpServer",
                value = runtimeCapabilities.localHttpServer.toString(),
                valueColor = if (runtimeCapabilities.localHttpServer) semantic.emerald else colors.onSurfaceVariant,
                rowModifier = Modifier.testTag("runtime_cap_localHttpServer")
            )
            CapRow(
                label = "gpuOffload",
                value = runtimeCapabilities.gpuOffload.toString(),
                valueColor = if (runtimeCapabilities.gpuOffload) semantic.emerald else colors.onSurfaceVariant,
                rowModifier = Modifier.testTag("runtime_cap_gpuOffload")
            )
            CapRow(
                label = "npuOffload",
                value = runtimeCapabilities.npuOffload.toString(),
                valueColor = if (runtimeCapabilities.npuOffload) semantic.emerald else colors.onSurfaceVariant,
                rowModifier = Modifier.testTag("runtime_cap_npuOffload")
            )
        }
    }
}

@Composable
private fun CapRow(
    label: String,
    value: String,
    valueColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    rowModifier: Modifier = Modifier
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = rowModifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) {},
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = QuantTextStyles.LabelSm,
            color = colors.outline
        )
        Text(
            text = value,
            style = QuantTextStyles.DataTabular,
            color = valueColor
        )
    }
}

private fun formatMemorySnapshot(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val mb = bytes / (1024L * 1024L)
    val gb = bytes / (1024.0 * 1024.0 * 1024.0)
    return String.format(Locale.US, "%d MB (%.2f GB)", mb, gb)
}

private fun thermalStatusLabel(statusCode: Int): String = when (statusCode) {
    DeviceCapabilities.THERMAL_STATUS_NOMINAL -> "Nominal"
    DeviceCapabilities.THERMAL_STATUS_LIGHT -> "Light"
    DeviceCapabilities.THERMAL_STATUS_MODERATE -> "Moderate"
    DeviceCapabilities.THERMAL_STATUS_SEVERE -> "Severe"
    DeviceCapabilities.THERMAL_STATUS_CRITICAL -> "Critical"
    else -> "Unknown"
}
