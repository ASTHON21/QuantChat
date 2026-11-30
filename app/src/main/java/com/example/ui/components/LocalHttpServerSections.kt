package com.example.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.ui.theme.QuantTextStyles
import com.example.ui.theme.QuantTheme
import com.quantchat.engine.core.ModelCapabilityRole
import com.quantchat.engine.core.RuntimeCapabilities
import com.quantchat.server.AccessLogEntry
import com.quantchat.server.LocalServerTokenGenerator
import com.quantchat.server.RequestAuthOutcome
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
internal fun LocalApiTokenSection(
    bearerToken: String,
    tokenRevealed: Boolean,
    authRequired: Boolean,
    onToggleReveal: () -> Unit,
    onCopyToken: () -> Unit,
    onRotateToken: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val semantic = QuantTheme.colors

    val displayedToken = if (bearerToken.isBlank()) {
        "Auto-generated when needed"
    } else if (tokenRevealed) {
        bearerToken
    } else {
        LocalServerTokenGenerator.maskedPreview(bearerToken)
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(colors.surfaceContainerLowest)
            .border(1.dp, colors.outlineVariant.copy(alpha = 0.5f), RoundedCornerShape(14.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp)
            .testTag("local_http_token_card"),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = if (authRequired) "BEARER API TOKEN (REQUIRED)" else "BEARER API TOKEN (STANDBY)",
                style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                color = if (authRequired) semantic.emerald else colors.outline,
                modifier = Modifier.weight(1f).padding(end = 6.dp)
            )
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                MiniActionPill(
                    label = if (tokenRevealed) "Hide" else "Show",
                    accent = false,
                    tag = "toggle_reveal_token_button",
                    onClick = onToggleReveal
                )
                MiniActionPill(
                    label = "Copy",
                    accent = false,
                    tag = "copy_http_token_button",
                    onClick = onCopyToken
                )
                MiniActionPill(
                    label = "Rotate",
                    accent = true,
                    tag = "rotate_http_token_button",
                    onClick = onRotateToken
                )
            }
        }
        Text(
            text = displayedToken,
            style = QuantTextStyles.DataTabular,
            color = if (bearerToken.isBlank()) colors.outline else colors.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.testTag("local_http_token_value")
        )
    }
}

@Composable
internal fun LocalApiCurlSnippetSection(
    endpointUrl: String,
    authRequired: Boolean,
    bearerToken: String,
    tokenRevealed: Boolean,
    onCopyCurl: (String) -> Unit
) {
    val colors = MaterialTheme.colorScheme

    val authPart = if (authRequired) {
        val tok = if (tokenRevealed && bearerToken.isNotBlank()) bearerToken else "<BEARER_TOKEN>"
        " -H \"Authorization: Bearer $tok\""
    } else {
        ""
    }
    val curlCommand =
        "curl -sN ${endpointUrl}/chat/completions -H \"Content-Type: application/json\"$authPart " +
            "-d '{\"model\":\"local\",\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"Hello\"}]}'"

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(colors.surfaceContainerLowest)
            .border(1.dp, colors.outlineVariant.copy(alpha = 0.5f), RoundedCornerShape(14.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp)
            .testTag("curl_snippet_card"),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "CURL QUICK TEST",
                style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                color = colors.onSurfaceVariant
            )
            MiniActionPill(
                label = "Copy curl",
                accent = true,
                tag = "copy_curl_button",
                onClick = { onCopyCurl(curlCommand) }
            )
        }
        Text(
            text = curlCommand,
            style = QuantTextStyles.LabelSm,
            color = colors.onSurfaceVariant,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.testTag("curl_snippet_text")
        )
    }
}

@Composable
internal fun LocalApiRouteGatesSection(
    isRunning: Boolean,
    isModelReady: Boolean,
    runtimeCapabilities: RuntimeCapabilities,
    activeModelRole: ModelCapabilityRole,
    isEngineBusy: Boolean = false
) {
    val colors = MaterialTheme.colorScheme
    val semantic = QuantTheme.colors

    val chatCapable = isModelReady && runtimeCapabilities.chat
    val embCapable = isModelReady && runtimeCapabilities.embeddings

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(colors.surfaceContainerLowest)
            .border(1.dp, colors.outlineVariant.copy(alpha = 0.5f), RoundedCornerShape(14.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp)
            .testTag("local_http_endpoint_gates"),
        verticalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Text(
            text = "OPENAI & RUNTIME ROUTE GATES (7)",
            style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
            color = colors.onSurfaceVariant
        )
        EndpointGateRow(
            route = "GET /health",
            enabled = true,
            detail = if (isRunning) "READY" else "IDLE",
            tag = "http_gate_health"
        )
        EndpointGateRow(
            route = "GET /v1/models & /v1/capabilities",
            enabled = true,
            detail = if (isRunning) "READY" else "IDLE",
            tag = "http_gate_models"
        )
        EndpointGateRow(
            route = "GET /v1/runtime & /v1/runtime/status",
            enabled = true,
            detail = if (isRunning) "READY" else "IDLE",
            tag = "http_gate_runtime_status"
        )
        EndpointGateRow(
            route = "POST /v1/runtime/unload",
            enabled = isModelReady && !isEngineBusy,
            detail = when {
                !isModelReady -> "NO MODEL"
                isEngineBusy -> "BUSY"
                else -> "READY (IDLE)"
            },
            tag = "http_gate_unload",
            detailColor = if (isModelReady && isEngineBusy) semantic.rose else null
        )
        EndpointGateRow(
            route = "POST /v1/chat/completions",
            enabled = chatCapable && !isEngineBusy,
            detail = when {
                !isModelReady -> "GATED (No model)"
                !chatCapable -> "GATED (${activeModelRole.label})"
                isEngineBusy -> "BUSY"
                else -> "READY"
            },
            tag = "http_gate_chat",
            detailColor = if (chatCapable && isEngineBusy) semantic.rose else null
        )
        EndpointGateRow(
            route = "POST /v1/completions",
            enabled = chatCapable && !isEngineBusy,
            detail = when {
                !isModelReady -> "GATED (No model)"
                !chatCapable -> "GATED (${activeModelRole.label})"
                isEngineBusy -> "BUSY"
                else -> "READY"
            },
            tag = "http_gate_completions",
            detailColor = if (chatCapable && isEngineBusy) semantic.rose else null
        )
        EndpointGateRow(
            route = "POST /v1/embeddings",
            enabled = embCapable && !isEngineBusy,
            detail = when {
                !isModelReady -> "GATED (No model)"
                !embCapable -> "GATED (${activeModelRole.label})"
                isEngineBusy -> "BUSY"
                else -> "READY"
            },
            tag = "http_gate_embeddings",
            detailColor = if (embCapable && isEngineBusy) semantic.rose else null
        )
    }
}

@Composable
internal fun LocalApiAccessLogsSection(
    accessLogs: List<AccessLogEntry>,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    onClearLogs: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val semantic = QuantTheme.colors

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(colors.surfaceContainerLowest)
            .border(1.dp, colors.outlineVariant.copy(alpha = 0.5f), RoundedCornerShape(14.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "ACCESS LOGS (${accessLogs.size})",
                style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                color = colors.onSurfaceVariant
            )
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (expanded && accessLogs.isNotEmpty()) {
                    MiniActionPill(
                        label = "Clear",
                        accent = false,
                        tag = "clear_access_logs_button",
                        onClick = onClearLogs
                    )
                }
                MiniActionPill(
                    label = if (expanded) "Hide Logs" else "Show Logs",
                    accent = false,
                    tag = "toggle_access_logs_button",
                    onClick = onToggleExpand
                )
            }
        }
        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically(animationSpec = tween(220)) + fadeIn(animationSpec = tween(220)),
            exit = shrinkVertically(animationSpec = tween(180)) + fadeOut(animationSpec = tween(180))
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics(mergeDescendants = true) {}
                    .testTag("access_logs_drawer"),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                if (accessLogs.isEmpty()) {
                    Text(
                        text = "No HTTP requests recorded yet.",
                        style = QuantTextStyles.LabelSm,
                        color = colors.outline
                    )
                } else {
                    val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)
                    accessLogs.take(15).forEach { entry ->
                        val ok = entry.statusCode in 200..299 &&
                            (entry.authOutcome == RequestAuthOutcome.ALLOWED_NO_AUTH ||
                                entry.authOutcome == RequestAuthOutcome.ALLOWED_TOKEN)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "${fmt.format(Date(entry.timestampMs))} ${entry.method} ${entry.path} · ${entry.clientIp}",
                                style = QuantTextStyles.LabelSm,
                                color = colors.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f).padding(end = 6.dp)
                            )
                            Text(
                                text = "${entry.statusCode} · ${entry.authOutcome.label} · ${entry.durationMs}ms",
                                style = QuantTextStyles.DataTabular,
                                color = if (ok) semantic.emerald else semantic.rose
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun MiniActionPill(
    label: String,
    accent: Boolean,
    tag: String,
    onClick: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val semantic = QuantTheme.colors

    Box(
        modifier = Modifier
            .minimumInteractiveComponentSize()
            .clip(RoundedCornerShape(12.dp))
            .background(if (accent) semantic.emeraldContainer.copy(alpha = 0.8f) else colors.surfaceContainerHigh)
            .border(
                1.dp,
                if (accent) semantic.emerald.copy(alpha = 0.45f) else colors.outlineVariant.copy(alpha = 0.6f),
                RoundedCornerShape(12.dp)
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp)
            .testTag(tag),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
            color = if (accent) semantic.onEmeraldContainer else colors.onSurface
        )
    }
}

@Composable
private fun EndpointGateRow(
    route: String,
    enabled: Boolean,
    detail: String,
    tag: String,
    detailColor: Color? = null
) {
    val colors = MaterialTheme.colorScheme
    val semantic = QuantTheme.colors

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) {}
            .testTag(tag),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = route,
            style = QuantTextStyles.LabelSm,
            color = colors.onSurfaceVariant
        )
        Text(
            text = detail,
            style = QuantTextStyles.DataTabular,
            color = detailColor ?: if (enabled) semantic.emerald else colors.outline
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LocalApiIdleTimeoutSection(
    effectiveIdleMinutes: Int,
    onSelectIdleMinutes: (Int) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val semantic = QuantTheme.colors

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("idle_timeout_chips"),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Text(
            text = "IDLE AUTO-STOP WATCHDOG",
            style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
            color = colors.onSurfaceVariant
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            listOf(5 to "5m", 15 to "15m", 30 to "30m", 0 to "Off").forEach { (mins, label) ->
                val selected = effectiveIdleMinutes == mins
                Box(
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .clip(RoundedCornerShape(999.dp))
                        .background(if (selected) semantic.emeraldContainer else colors.surfaceContainerLowest)
                        .border(
                            1.dp,
                            if (selected) semantic.emerald else colors.outlineVariant.copy(alpha = 0.6f),
                            RoundedCornerShape(999.dp)
                        )
                        .clickable { onSelectIdleMinutes(mins) }
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                        .testTag("idle_chip_$mins"),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = label,
                        style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                        color = if (selected) semantic.onEmeraldContainer else colors.onSurfaceVariant
                    )
                }
            }
        }
    }
}
