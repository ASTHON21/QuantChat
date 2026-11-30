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
import com.example.ui.theme.QuantTextStyles
import com.example.ui.theme.QuantTheme
import com.quantchat.integration.BackgroundServicesStatus
import com.quantchat.integration.ForegroundLaunchOutcome

@Composable
fun BackgroundServicesCard(
    status: BackgroundServicesStatus,
    onRunMaintenanceNow: () -> Unit,
    onRequestNotificationsPermission: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = MaterialTheme.colorScheme
    val semantic = QuantTheme.colors

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(colors.surfaceContainer)
            .border(1.dp, colors.outlineVariant.copy(alpha = 0.5f), RoundedCornerShape(16.dp))
            .padding(14.dp)
            .testTag("background_services_card"),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "BACKGROUND & FOREGROUND SERVICES",
                style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                color = semantic.emerald
            )
            Text(
                text = "Run Maintenance",
                style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                color = semantic.onEmeraldContainer,
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .clip(RoundedCornerShape(12.dp))
                    .background(semantic.emeraldContainer)
                    .border(0.8.dp, semantic.emerald.copy(alpha = 0.4f), RoundedCornerShape(12.dp))
                    .clickable(onClick = onRunMaintenanceNow)
                    .padding(horizontal = 10.dp, vertical = 5.dp)
                    .testTag("run_maintenance_button")
            )
        }

        val dl = status.downloadService
        val dlLabel = when {
            dl.foregroundActive -> "FGS dataSync Active · ${dl.statusText}"
            dl.lastLaunchOutcome == ForegroundLaunchOutcome.BLOCKED_BACKGROUND_RESTRICTION ->
                "Blocked by OS Background FGS Policy"
            else -> dl.statusText
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(text = "ModelDownloadService", style = QuantTextStyles.LabelSm, color = colors.onSurfaceVariant)
            Text(
                text = dlLabel,
                style = QuantTextStyles.DataTabular,
                color = if (dl.foregroundActive) semantic.emerald else colors.onSurface
            )
        }

        val inf = status.inferenceService
        val infLabel = when {
            inf.foregroundActive -> "FGS specialUse Active · ${inf.phaseLabel}"
            inf.lastLaunchOutcome == ForegroundLaunchOutcome.BLOCKED_BACKGROUND_RESTRICTION ->
                "Blocked by OS Background FGS Policy"
            else -> inf.phaseLabel
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(text = "InferenceForegroundService", style = QuantTextStyles.LabelSm, color = colors.onSurfaceVariant)
            Text(
                text = infLabel,
                style = QuantTextStyles.DataTabular,
                color = if (inf.foregroundActive) semantic.emerald else colors.onSurface
            )
        }

        val apiSvc = status.localApiService
        val apiLabel = when {
            apiSvc.foregroundActive -> "FGS specialUse Active · ${apiSvc.phaseLabel}"
            apiSvc.lastLaunchOutcome == ForegroundLaunchOutcome.BLOCKED_BACKGROUND_RESTRICTION ->
                "Blocked by OS Background FGS Policy"
            else -> apiSvc.phaseLabel
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .testTag("background_local_api_service_row"),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(text = "LocalApiForegroundService", style = QuantTextStyles.LabelSm, color = colors.onSurfaceVariant)
            Text(
                text = apiLabel,
                style = QuantTextStyles.DataTabular,
                color = if (apiSvc.foregroundActive) semantic.emerald else colors.onSurface
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(text = "ModelMaintenanceWorker", style = QuantTextStyles.LabelSm, color = colors.onSurfaceVariant)
            Text(
                text = status.maintenanceStateLabel,
                style = QuantTextStyles.DataTabular,
                color = if (status.lastMaintenanceReport?.deferredByThermal == true) semantic.rose else colors.onSurface
            )
        }

        val report = status.lastMaintenanceReport
        if (report != null) {
            Text(
                text = report.summary,
                style = QuantTextStyles.LabelSm,
                color = if (report.corruptGgufCount > 0 || report.deferredByThermal) semantic.rose else colors.onSurfaceVariant
            )
        } else {
            Text(
                text = status.nextScheduledMaintenanceNote,
                style = QuantTextStyles.LabelSm,
                color = colors.onSurfaceVariant
            )
        }

        if (!status.notificationsPermissionGranted) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(semantic.roseContainer.copy(alpha = 0.6f))
                    .border(1.dp, semantic.rose.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "POST_NOTIFICATIONS denied — allow alerts for visible FGS progress",
                    style = QuantTextStyles.LabelSm,
                    color = semantic.onRoseContainer,
                    modifier = Modifier.weight(1f).padding(end = 8.dp)
                )
                Text(
                    text = "Allow",
                    style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                    color = semantic.onRose,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .clip(RoundedCornerShape(10.dp))
                        .background(semantic.rose)
                        .clickable(onClick = onRequestNotificationsPermission)
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                        .testTag("enable_notifications_button")
                )
            }
        }
    }
}
