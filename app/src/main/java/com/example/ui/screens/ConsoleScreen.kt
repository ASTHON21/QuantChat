package com.example.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.data.AppReleaseInfo
import com.example.data.AppThemeMode
import com.example.data.InferenceSettings
import com.example.ui.components.BackgroundServicesCard
import com.example.ui.components.ConsoleComputeSection
import com.example.ui.components.ConsoleModuleCard
import com.example.ui.components.ConsoleTelemetrySection
import com.example.ui.components.ConsoleThemeAndStatusCard
import com.example.ui.components.LocalHttpServerCard
import com.example.ui.components.NativeApiDiagnosticsCard
import com.example.ui.theme.QuantTextStyles
import com.example.ui.theme.QuantTheme
import com.quantchat.engine.core.AcceleratorPreference
import com.quantchat.engine.core.ContextTokenBreakdown
import com.quantchat.engine.core.CpuScheduleMode
import com.quantchat.engine.core.EmbeddingResult
import com.quantchat.engine.core.EngineLifecycleState
import com.quantchat.engine.core.TokenizeRoundTripResult
import com.quantchat.hardware.ThermalSeverity
import com.quantchat.integration.BackgroundServicesStatus
import com.quantchat.resource.OrchestratorSnapshot
import com.quantchat.server.AccessLogEntry
import com.quantchat.server.LanNetworkPreflight
import com.quantchat.server.LocalServerState

@Composable
fun ConsoleScreen(
    currentSettings: InferenceSettings,
    orchestratorSnapshot: OrchestratorSnapshot,
    backgroundServicesStatus: BackgroundServicesStatus? = null,
    localServerState: LocalServerState = LocalServerState.Stopped,
    localServerAccessLogs: List<AccessLogEntry> = emptyList(),
    isModelReady: Boolean = false,
    isGenerating: Boolean = false,
    onRefreshDiagnostics: () -> Unit = {},
    onSelectThemeMode: (AppThemeMode) -> Unit = {},
    onSelectAcceleratorPreference: (AcceleratorPreference) -> Unit = {},
    onSelectScheduleMode: (CpuScheduleMode) -> Unit = {},
    onToggleAutoThermal: (Boolean) -> Unit = {},
    onUpdateSettings: (InferenceSettings) -> Unit = {},
    onToggleLocalHttpServer: (Boolean) -> Unit = {},
    onStartLocalHttpServerOnPort: ((Int) -> Unit)? = null,
    onApplyLocalServerConfig: (
        port: Int,
        lanEnabled: Boolean,
        requireTokenOnLoopback: Boolean,
        idleTimeoutMinutes: Int
    ) -> Unit = { _, _, _, _ -> },
    onCheckLanPreflight: (() -> LanNetworkPreflight)? = null,
    onRotateLocalServerToken: () -> Unit = {},
    onClearLocalServerAccessLogs: () -> Unit = {},
    onCopyLocalApiText: (label: String, value: String) -> Unit = { _, _ -> },
    onRunBenchmark: () -> Unit = {},
    onCancelBenchmark: () -> Unit = {},
    onCalibrateThreads: () -> Unit = {},
    onCancelCalibration: () -> Unit = {},
    onRunVulkanSelfTest: () -> Unit = {},
    onRunNpuProbe: () -> Unit = {},
    onRunMaintenanceNow: () -> Unit = {},
    onRequestNotificationsPermission: () -> Unit = {},
    onRunTokenizerRoundTrip: (suspend (String) -> TokenizeRoundTripResult)? = null,
    onRunEmbeddingTest: (suspend (String) -> EmbeddingResult)? = null,
    onRunContextBreakdown: (suspend (String) -> ContextTokenBreakdown)? = null,
    onOpenVersionInfo: () -> Unit = {}
) {
    val colors = MaterialTheme.colorScheme
    val semantic = QuantTheme.colors

    LaunchedEffect(Unit) {
        onRefreshDiagnostics()
    }

    var apiExpanded by rememberSaveable { mutableStateOf(true) }
    var computeExpanded by rememberSaveable { mutableStateOf(true) }
    var telemetryExpanded by rememberSaveable { mutableStateOf(true) }
    var labExpanded by rememberSaveable { mutableStateOf(true) }

    val isEngineBusy = isGenerating ||
        orchestratorSnapshot.lifecycleState is EngineLifecycleState.Generating ||
        orchestratorSnapshot.lifecycleState is EngineLifecycleState.Benchmarking ||
        orchestratorSnapshot.lifecycleState is EngineLifecycleState.LoadingModel ||
        orchestratorSnapshot.lifecycleState is EngineLifecycleState.Unloading ||
        orchestratorSnapshot.calibrationProgress.running ||
        orchestratorSnapshot.isBenchmarking

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.background)
            .statusBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp)
            .testTag("console_screen_root"),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "POWER CONSOLE // RUNTIME",
                    style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                    color = semantic.emerald
                )
                Text(
                    text = "Hardware & API Control",
                    style = QuantTextStyles.HeadlineMd,
                    color = colors.onSurface
                )
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                IconButton(
                    onClick = onRefreshDiagnostics,
                    modifier = Modifier.testTag("refresh_console_telemetry_button")
                ) {
                    Icon(
                        imageVector = Icons.Filled.Refresh,
                        contentDescription = "Refresh hardware telemetry",
                        tint = colors.onSurfaceVariant
                    )
                }
                Text(
                    text = AppReleaseInfo.versionName,
                    style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                    color = semantic.onEmeraldContainer,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .clip(RoundedCornerShape(50))
                        .background(semantic.emeraldContainer)
                        .clickable(onClick = onOpenVersionInfo)
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                        .testTag("console_version_chip")
                )
            }
        }

        ConsoleThemeAndStatusCard(
            selectedTheme = currentSettings.themeMode,
            snapshot = orchestratorSnapshot,
            localServerState = localServerState,
            isModelReady = isModelReady,
            onSelectThemeMode = onSelectThemeMode
        )

        val apiSummary = when (localServerState) {
            is LocalServerState.Running -> "RUNNING :${localServerState.port}"
            is LocalServerState.Error -> "ERROR"
            LocalServerState.Stopped -> "STOPPED"
        }
        val apiTone = when (localServerState) {
            is LocalServerState.Running -> semantic.emerald
            is LocalServerState.Error -> semantic.rose
            LocalServerState.Stopped -> colors.onSurfaceVariant
        }
        ConsoleModuleCard(
            title = "Local API & Security",
            subtitle = "OpenAI-compatible loopback & opt-in LAN endpoints",
            icon = Icons.Filled.Dns,
            statusLabel = apiSummary,
            statusColor = apiTone,
            expanded = apiExpanded,
            headerTag = "console_module_api_header",
            onToggle = { apiExpanded = !apiExpanded }
        ) {
            LocalHttpServerCard(
                localServerState = localServerState,
                runtimeCapabilities = orchestratorSnapshot.runtimeCapabilities,
                activeModelRole = orchestratorSnapshot.activeModelRole,
                isModelReady = isModelReady,
                isEngineBusy = isEngineBusy,
                onToggleServer = onToggleLocalHttpServer,
                onStartServerOnPort = onStartLocalHttpServerOnPort,
                serverSettings = currentSettings,
                accessLogs = localServerAccessLogs,
                localApiService = backgroundServicesStatus?.localApiService,
                onApplyServerConfig = onApplyLocalServerConfig,
                onCheckLanPreflight = onCheckLanPreflight,
                onRotateToken = onRotateLocalServerToken,
                onClearAccessLogs = onClearLocalServerAccessLogs,
                onCopyText = onCopyLocalApiText
            )
        }

        val computeSummary = "${currentSettings.acceleratorPreference.label} · ${currentSettings.scheduleMode.label}"
        ConsoleModuleCard(
            title = "Compute & Offload",
            subtitle = "Accelerator backend, GPU layer offload, CPU profile & bench",
            icon = Icons.Filled.Tune,
            statusLabel = computeSummary,
            statusColor = semantic.emerald,
            expanded = computeExpanded,
            headerTag = "console_module_compute_header",
            onToggle = { computeExpanded = !computeExpanded }
        ) {
            ConsoleComputeSection(
                snapshot = orchestratorSnapshot,
                currentSettings = currentSettings,
                isModelReady = isModelReady,
                onSelectAcceleratorPreference = onSelectAcceleratorPreference,
                onUpdateSettings = onUpdateSettings,
                onSelectScheduleMode = onSelectScheduleMode,
                onToggleAutoThermal = onToggleAutoThermal,
                onRunBenchmark = onRunBenchmark,
                onCancelBenchmark = onCancelBenchmark,
                onCalibrateThreads = onCalibrateThreads,
                onCancelCalibration = onCancelCalibration
            )
        }

        val metrics = orchestratorSnapshot.liveMetrics ?: orchestratorSnapshot.hardwareProfile?.liveMetrics
        val thermalSeverity = metrics?.thermalSeverity ?: ThermalSeverity.NOMINAL
        val telemetryColor = when (thermalSeverity) {
            ThermalSeverity.MODERATE -> semantic.amber
            ThermalSeverity.SEVERE, ThermalSeverity.CRITICAL -> semantic.rose
            else -> semantic.emerald
        }
        val telemetrySummary = metrics?.let { "${it.availableRamMb}MB · ${it.thermalSeverity.label}" } ?: "PROBING"
        ConsoleModuleCard(
            title = "Hardware & Thermal Telemetry",
            subtitle = "CPU clusters, unified admission, Vulkan GPU & NPU matrix",
            icon = Icons.Filled.Memory,
            statusLabel = telemetrySummary,
            statusColor = telemetryColor,
            expanded = telemetryExpanded,
            headerTag = "console_module_telemetry_header",
            onToggle = { telemetryExpanded = !telemetryExpanded }
        ) {
            ConsoleTelemetrySection(
                snapshot = orchestratorSnapshot,
                currentSettings = currentSettings,
                acceleratorPreference = currentSettings.acceleratorPreference,
                contextSize = currentSettings.contextSize,
                onRefreshCapabilities = onRefreshDiagnostics,
                onRunVulkanSelfTest = onRunVulkanSelfTest,
                onRunNpuProbe = onRunNpuProbe
            )
        }

        val kvLabel = if (orchestratorSnapshot.activeSessionCache != null) "KV ACTIVE" else "LAB READY"
        ConsoleModuleCard(
            title = "Native Lab & Background Services",
            subtitle = "Tokenizer round-trip, context budget, GGUF metadata & FGS",
            icon = Icons.Filled.Build,
            statusLabel = kvLabel,
            statusColor = semantic.emerald,
            expanded = labExpanded,
            headerTag = "console_module_lab_header",
            onToggle = { labExpanded = !labExpanded }
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                NativeApiDiagnosticsCard(
                    snapshot = orchestratorSnapshot,
                    isModelReady = isModelReady,
                    onRunTokenizerRoundTrip = onRunTokenizerRoundTrip,
                    onRunEmbeddingTest = onRunEmbeddingTest,
                    onRunContextBreakdown = onRunContextBreakdown
                )
                if (backgroundServicesStatus != null) {
                    BackgroundServicesCard(
                        status = backgroundServicesStatus,
                        onRunMaintenanceNow = onRunMaintenanceNow,
                        onRequestNotificationsPermission = onRequestNotificationsPermission
                    )
                }
            }
        }

        Spacer(modifier = Modifier.size(8.dp))
    }
}
