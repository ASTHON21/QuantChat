package com.example.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.unit.dp
import com.example.ui.theme.QuantTextStyles
import com.example.ui.theme.QuantTheme

@Composable
internal fun LocalApiSecuritySection(
    lanEnabled: Boolean,
    lanActive: Boolean,
    lanConfirmPending: Boolean,
    lanPreflightError: String?,
    requireTokenOnLoopback: Boolean,
    onLanSwitchChanged: (Boolean) -> Unit,
    onConfirmEnableLan: () -> Unit,
    onCancelEnableLan: () -> Unit,
    onRequireTokenLoopbackChanged: (Boolean) -> Unit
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
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "Opt-in LAN Remote Access (0.0.0.0)",
                    style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                    color = if (lanActive) semantic.rose else colors.onSurface
                )
                Text(
                    text = "Disabled by default · strictly enforces Bearer Token auth on Wi-Fi",
                    style = QuantTextStyles.LabelSm,
                    color = colors.onSurfaceVariant
                )
            }
            Box(modifier = Modifier.minimumInteractiveComponentSize(), contentAlignment = Alignment.Center) {
                Switch(
                    checked = lanEnabled || lanConfirmPending,
                    onCheckedChange = onLanSwitchChanged,
                    modifier = Modifier.testTag("local_http_lan_switch"),
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = semantic.onRose,
                        checkedTrackColor = semantic.rose,
                        uncheckedThumbColor = colors.outline,
                        uncheckedTrackColor = colors.surfaceContainerHigh
                    )
                )
            }
        }

        AnimatedVisibility(
            visible = lanConfirmPending,
            enter = expandVertically(animationSpec = tween(220)) + fadeIn(animationSpec = tween(220)),
            exit = shrinkVertically(animationSpec = tween(180)) + fadeOut(animationSpec = tween(180))
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(semantic.roseContainer.copy(alpha = 0.72f))
                    .border(1.dp, semantic.rose.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
                    .padding(horizontal = 10.dp, vertical = 8.dp)
                    .testTag("lan_security_warning_banner"),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "Security Notice: Binding 0.0.0.0 exposes this server to devices on your Wi-Fi network. Bearer API Token authentication will be enforced on all routes.",
                    style = QuantTextStyles.LabelSm,
                    color = semantic.onRoseContainer
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    MiniActionPill(
                        label = "Confirm Enable LAN",
                        accent = true,
                        tag = "confirm_enable_lan_button",
                        onClick = onConfirmEnableLan
                    )
                    MiniActionPill(
                        label = "Cancel",
                        accent = false,
                        tag = "cancel_enable_lan_button",
                        onClick = onCancelEnableLan
                    )
                }
            }
        }

        lanPreflightError?.let { preflightMsg ->
            Text(
                text = preflightMsg,
                style = QuantTextStyles.LabelSm,
                color = semantic.rose,
                modifier = Modifier.testTag("lan_preflight_error")
            )
        }

        if (!lanConfirmPending && lanActive) {
            Text(
                text = "LAN binding active — keep your Bearer Token private; idle auto-stop remains recommended.",
                style = QuantTextStyles.LabelSm,
                color = semantic.rose,
                modifier = Modifier.testTag("lan_active_warning")
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "Require Token on Loopback (127.0.0.1)",
                style = QuantTextStyles.LabelSm,
                color = colors.onSurfaceVariant,
                modifier = Modifier.weight(1f).padding(end = 8.dp)
            )
            Box(modifier = Modifier.minimumInteractiveComponentSize(), contentAlignment = Alignment.Center) {
                Switch(
                    checked = requireTokenOnLoopback,
                    onCheckedChange = onRequireTokenLoopbackChanged,
                    modifier = Modifier.testTag("local_http_loopback_token_switch"),
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = semantic.onEmerald,
                        checkedTrackColor = semantic.emerald,
                        uncheckedThumbColor = colors.outline,
                        uncheckedTrackColor = colors.surfaceContainerHigh
                    )
                )
            }
        }
    }
}
