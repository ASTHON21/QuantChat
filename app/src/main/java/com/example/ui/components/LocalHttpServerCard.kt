package com.example.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.example.data.InferenceSettings
import com.example.ui.theme.QuantTextStyles
import com.example.ui.theme.QuantTheme
import com.quantchat.engine.core.ModelCapabilityRole
import com.quantchat.engine.core.RuntimeCapabilities
import com.quantchat.integration.LocalApiServiceSnapshot
import com.quantchat.server.AccessLogEntry
import com.quantchat.server.LanNetworkPreflight
import com.quantchat.server.LocalHttpServer
import com.quantchat.server.LocalServerConfig
import com.quantchat.server.LocalServerState

@Composable
fun LocalHttpServerCard(
    localServerState: LocalServerState,
    runtimeCapabilities: RuntimeCapabilities,
    activeModelRole: ModelCapabilityRole,
    isModelReady: Boolean,
    onToggleServer: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    isEngineBusy: Boolean = false,
    onStartServerOnPort: ((Int) -> Unit)? = null,
    serverSettings: InferenceSettings = InferenceSettings(),
    accessLogs: List<AccessLogEntry> = emptyList(),
    localApiService: LocalApiServiceSnapshot? = null,
    onApplyServerConfig: (
        port: Int,
        lanEnabled: Boolean,
        requireTokenOnLoopback: Boolean,
        idleTimeoutMinutes: Int
    ) -> Unit = { _, _, _, _ -> },
    onCheckLanPreflight: (() -> LanNetworkPreflight)? = null,
    onRotateToken: () -> Unit = {},
    onClearAccessLogs: () -> Unit = {},
    onCopyText: (label: String, value: String) -> Unit = { _, _ -> }
) {
    val colors = MaterialTheme.colorScheme
    val semantic = QuantTheme.colors
    val clipboardManager = LocalClipboardManager.current
    val isRunning = localServerState is LocalServerState.Running
    val runningState = localServerState as? LocalServerState.Running

    val lanActive = runningState?.lanAccessEnabled ?: serverSettings.localServerLanEnabled
    val authRequired = runningState?.authRequired
        ?: (serverSettings.localServerLanEnabled || serverSettings.localServerRequireTokenOnLoopback)
    val effectiveIdleMinutes = runningState?.idleTimeoutMinutes ?: serverSettings.localServerIdleTimeoutMinutes

    var portText by remember(serverSettings.localServerPort, runningState?.port) {
        mutableStateOf((runningState?.port ?: serverSettings.localServerPort).toString())
    }
    var portError by remember { mutableStateOf<String?>(null) }
    var lanConfirmPending by remember { mutableStateOf(false) }
    var lanPreflightError by remember { mutableStateOf<String?>(null) }
    var tokenRevealed by remember { mutableStateOf(false) }
    var accessLogsExpanded by remember { mutableStateOf(false) }

    val statusLabel = when (localServerState) {
        is LocalServerState.Running -> "RUNNING"
        is LocalServerState.Stopped -> "STOPPED"
        is LocalServerState.Error -> "ERROR"
    }
    val statusColor = when (localServerState) {
        is LocalServerState.Running -> semantic.emerald
        is LocalServerState.Stopped -> colors.outline
        is LocalServerState.Error -> semantic.rose
    }
    val endpointUrl = when (localServerState) {
        is LocalServerState.Running -> localServerState.baseUrl
        else -> {
            val hostPreview = if (serverSettings.localServerLanEnabled) {
                LocalHttpServer.LAN_BIND_HOST
            } else {
                LocalHttpServer.LOOPBACK_HOST
            }
            "http://$hostPreview:${serverSettings.localServerPort}/v1"
        }
    }
    val requestsServed = runningState?.requestsServed ?: 0L

    fun copyAndNotify(label: String, value: String) {
        if (value.isBlank()) return
        clipboardManager.setText(AnnotatedString(value))
        onCopyText(label, value)
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(colors.surfaceContainerLow)
            .border(1.dp, colors.outlineVariant.copy(alpha = 0.5f), RoundedCornerShape(18.dp))
            .padding(horizontal = 12.dp, vertical = 12.dp)
            .testTag("local_http_server_card"),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = "LOCAL OPENAI HTTP API",
                        style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                        color = if (isRunning) semantic.emerald else colors.onSurfaceVariant
                    )
                    Text(
                        text = statusLabel,
                        style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.Bold),
                        color = statusColor,
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(colors.surfaceContainerLowest)
                            .padding(horizontal = 8.dp, vertical = 2.dp)
                            .testTag("local_http_server_status")
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = if (lanActive) "LAN + TOKEN AUTH" else "LOOPBACK 127.0.0.1",
                        style = QuantTextStyles.LabelSm,
                        color = if (lanActive) semantic.rose else semantic.emerald,
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(colors.surfaceContainerLowest)
                            .padding(horizontal = 8.dp, vertical = 2.dp)
                            .testTag("local_http_security_badge")
                    )
                    if (localApiService?.foregroundActive == true) {
                        Text(
                            text = "FGS KEEP-ALIVE",
                            style = QuantTextStyles.LabelSm,
                            color = semantic.emerald,
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(colors.surfaceContainerLowest)
                                .padding(horizontal = 8.dp, vertical = 2.dp)
                                .testTag("local_http_fgs_badge")
                        )
                    }
                }
            }

            Box(
                modifier = Modifier.minimumInteractiveComponentSize(),
                contentAlignment = Alignment.Center
            ) {
                Switch(
                    checked = isRunning,
                    onCheckedChange = { wantRunning ->
                        if (!wantRunning) {
                            onToggleServer(false)
                        } else {
                            val parsed = portText.toIntOrNull()
                            if (parsed == null || parsed !in LocalServerConfig.MIN_PORT..LocalServerConfig.MAX_PORT) {
                                portError = "Valid port: ${LocalServerConfig.MIN_PORT}–${LocalServerConfig.MAX_PORT}"
                            } else {
                                portError = null
                                if (parsed != serverSettings.localServerPort) {
                                    if (onStartServerOnPort != null) {
                                        onStartServerOnPort(parsed)
                                    } else {
                                        onApplyServerConfig(
                                            parsed,
                                            serverSettings.localServerLanEnabled,
                                            serverSettings.localServerRequireTokenOnLoopback,
                                            effectiveIdleMinutes
                                        )
                                        onToggleServer(true)
                                    }
                                } else {
                                    onToggleServer(true)
                                }
                            }
                        }
                    },
                    modifier = Modifier.testTag("local_http_server_switch"),
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = semantic.onEmerald,
                        checkedTrackColor = semantic.emerald,
                        uncheckedThumbColor = colors.outline,
                        uncheckedTrackColor = colors.surfaceContainerHigh
                    )
                )
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .semantics(mergeDescendants = true) {}
                .testTag("local_http_server_url"),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                Text(text = "Endpoint", style = QuantTextStyles.LabelSm, color = colors.outline)
                Text(
                    text = endpointUrl,
                    style = QuantTextStyles.DataTabular,
                    color = if (isRunning) semantic.emerald else colors.onSurfaceVariant
                )
            }
            MiniActionPill(
                label = "Copy",
                accent = false,
                tag = "copy_http_endpoint_button",
                onClick = { copyAndNotify("API Endpoint", endpointUrl) }
            )
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .semantics(mergeDescendants = true) {}
                .testTag("local_http_server_requests"),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(text = "Requests served", style = QuantTextStyles.LabelSm, color = colors.outline)
            Text(
                text = "$requestsServed",
                style = QuantTextStyles.DataTabular,
                color = colors.onSurface
            )
        }

        if (localServerState is LocalServerState.Error) {
            Text(
                text = localServerState.message,
                style = QuantTextStyles.LabelSm,
                color = semantic.rose,
                modifier = Modifier.testTag("local_http_server_error")
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedTextField(
                value = portText,
                onValueChange = { raw ->
                    portText = raw.filter { it.isDigit() }.take(5)
                    portError = null
                },
                label = { Text("Port (1024–65535)", style = QuantTextStyles.LabelSm) },
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                textStyle = QuantTextStyles.DataTabular,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = semantic.emerald,
                    unfocusedBorderColor = colors.outlineVariant.copy(alpha = 0.7f),
                    focusedTextColor = colors.onSurface,
                    unfocusedTextColor = colors.onSurface
                ),
                modifier = Modifier
                    .weight(1f)
                    .widthIn(min = 120.dp)
                    .testTag("local_http_port_input")
            )
            MiniActionPill(
                label = "Apply Port",
                accent = true,
                tag = "apply_http_port_button",
                onClick = {
                    val parsed = portText.toIntOrNull()
                    if (parsed == null || parsed !in LocalServerConfig.MIN_PORT..LocalServerConfig.MAX_PORT) {
                        portError = "Valid port: ${LocalServerConfig.MIN_PORT}–${LocalServerConfig.MAX_PORT}"
                    } else {
                        portError = null
                        onApplyServerConfig(
                            parsed,
                            serverSettings.localServerLanEnabled,
                            serverSettings.localServerRequireTokenOnLoopback,
                            effectiveIdleMinutes
                        )
                    }
                }
            )
        }
        portError?.let { errMsg ->
            Text(
                text = errMsg,
                style = QuantTextStyles.LabelSm,
                color = semantic.rose,
                modifier = Modifier.testTag("http_port_error")
            )
        }

        LocalApiSecuritySection(
            lanEnabled = serverSettings.localServerLanEnabled,
            lanActive = lanActive,
            lanConfirmPending = lanConfirmPending,
            lanPreflightError = lanPreflightError,
            requireTokenOnLoopback = serverSettings.localServerRequireTokenOnLoopback,
            onLanSwitchChanged = { wantLan ->
                lanPreflightError = null
                if (wantLan && !serverSettings.localServerLanEnabled) {
                    lanConfirmPending = true
                } else {
                    lanConfirmPending = false
                    val targetPort = portText.toIntOrNull()
                        ?.takeIf { it in LocalServerConfig.MIN_PORT..LocalServerConfig.MAX_PORT }
                        ?: serverSettings.localServerPort
                    onApplyServerConfig(targetPort, false, serverSettings.localServerRequireTokenOnLoopback, effectiveIdleMinutes)
                }
            },
            onConfirmEnableLan = {
                val preflight = onCheckLanPreflight?.invoke()
                lanConfirmPending = false
                if (preflight != null && !preflight.lanAvailable) {
                    lanPreflightError = preflight.reason
                        ?: "Connect to Wi-Fi or Ethernet before enabling LAN access."
                } else {
                    lanPreflightError = null
                    val targetPort = portText.toIntOrNull()
                        ?.takeIf { it in LocalServerConfig.MIN_PORT..LocalServerConfig.MAX_PORT }
                        ?: serverSettings.localServerPort
                    onApplyServerConfig(targetPort, true, serverSettings.localServerRequireTokenOnLoopback, effectiveIdleMinutes)
                }
            },
            onCancelEnableLan = { lanConfirmPending = false },
            onRequireTokenLoopbackChanged = { reqToken ->
                val targetPort = portText.toIntOrNull()
                    ?.takeIf { it in LocalServerConfig.MIN_PORT..LocalServerConfig.MAX_PORT }
                    ?: serverSettings.localServerPort
                onApplyServerConfig(
                    targetPort,
                    serverSettings.localServerLanEnabled,
                    reqToken,
                    effectiveIdleMinutes
                )
            }
        )

        LocalApiTokenSection(
            bearerToken = serverSettings.localServerBearerToken,
            tokenRevealed = tokenRevealed,
            authRequired = authRequired,
            onToggleReveal = { tokenRevealed = !tokenRevealed },
            onCopyToken = {
                val tok = serverSettings.localServerBearerToken
                if (tok.isNotBlank()) copyAndNotify("Bearer API Token", tok)
            },
            onRotateToken = onRotateToken
        )

        LocalApiIdleTimeoutSection(
            effectiveIdleMinutes = effectiveIdleMinutes,
            onSelectIdleMinutes = { mins ->
                val targetPort = portText.toIntOrNull()
                    ?.takeIf { it in LocalServerConfig.MIN_PORT..LocalServerConfig.MAX_PORT }
                    ?: serverSettings.localServerPort
                onApplyServerConfig(
                    targetPort,
                    serverSettings.localServerLanEnabled,
                    serverSettings.localServerRequireTokenOnLoopback,
                    mins
                )
            }
        )

        LocalApiCurlSnippetSection(
            endpointUrl = endpointUrl,
            authRequired = authRequired,
            bearerToken = serverSettings.localServerBearerToken,
            tokenRevealed = tokenRevealed,
            onCopyCurl = { cmd -> copyAndNotify("curl command", cmd) }
        )

        LocalApiRouteGatesSection(
            isRunning = isRunning,
            isModelReady = isModelReady,
            runtimeCapabilities = runtimeCapabilities,
            activeModelRole = activeModelRole,
            isEngineBusy = isEngineBusy
        )

        LocalApiAccessLogsSection(
            accessLogs = accessLogs,
            expanded = accessLogsExpanded,
            onToggleExpand = { accessLogsExpanded = !accessLogsExpanded },
            onClearLogs = onClearAccessLogs
        )
    }
}
