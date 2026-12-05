package com.example.ui.components

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.data.AppReleaseInfo
import com.example.ui.theme.QuantTextStyles
import com.example.ui.theme.QuantTheme

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppVersionSheet(
    onDismiss: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val semantic = QuantTheme.colors
    val primaryAbi = Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown"
    val axes = AppReleaseInfo.versionAxes
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = colors.surfaceContainerLow,
        contentColor = colors.onSurface,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp)
                .testTag("app_version_sheet"),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                    Text(
                        text = "QUANTCHAT RELEASE BUILD",
                        style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                        color = semantic.emerald
                    )
                    Text(
                        text = "Version ${AppReleaseInfo.versionName} (Build ${AppReleaseInfo.versionCode})",
                        style = QuantTextStyles.HeadlineMd,
                        color = colors.onSurface
                    )
                }
                Text(
                    text = AppReleaseInfo.buildType.uppercase(),
                    style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                    color = semantic.onEmerald,
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(semantic.emerald)
                        .padding(horizontal = 10.dp, vertical = 5.dp)
                        .testTag("version_build_type_badge")
                )
            }

            // 4-Segment Version Principle Breakdown Card (UI.Core.Diagnostics.Security)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(colors.surfaceContainer)
                    .border(1.dp, semantic.emerald.copy(alpha = 0.35f), RoundedCornerShape(18.dp))
                    .padding(14.dp)
                    .testTag("version_axes_card"),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "4-AXIS ITERATION VERSIONING",
                        style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                        color = semantic.emerald
                    )
                    Text(
                        text = "vUI.Core.Diag.Sec",
                        style = QuantTextStyles.DataTabular,
                        color = colors.onSurfaceVariant
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    VersionAxisPill(
                        label = "UI",
                        value = axes.ui,
                        role = "Interface",
                        accent = semantic.emerald,
                        container = semantic.emeraldContainer,
                        onContainer = semantic.onEmeraldContainer,
                        tag = "version_axis_ui",
                        modifier = Modifier.weight(1f)
                    )
                    VersionAxisPill(
                        label = "CORE",
                        value = axes.core,
                        role = "Engine",
                        accent = colors.primary,
                        container = colors.surfaceContainerHigh,
                        onContainer = colors.onSurface,
                        tag = "version_axis_core",
                        modifier = Modifier.weight(1f)
                    )
                    VersionAxisPill(
                        label = "DIAG",
                        value = axes.diagnostics,
                        role = "Faults",
                        accent = semantic.amber,
                        container = semantic.amberContainer,
                        onContainer = semantic.onAmberContainer,
                        tag = "version_axis_diagnostics",
                        modifier = Modifier.weight(1f)
                    )
                    VersionAxisPill(
                        label = "SEC",
                        value = axes.security,
                        role = "Security",
                        accent = semantic.rose,
                        container = semantic.roseContainer,
                        onContainer = semantic.onRoseContainer,
                        tag = "version_axis_security",
                        modifier = Modifier.weight(1f)
                    )
                }

                Text(
                    text = "UI = Layout & UX · Core = Runtime & Features · Diag = Error Detection · Sec = Hardening",
                    style = QuantTextStyles.LabelSm,
                    color = colors.onSurfaceVariant
                )
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(colors.surfaceContainer)
                    .border(1.dp, colors.outlineVariant.copy(alpha = 0.5f), RoundedCornerShape(16.dp))
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                BuildMetaRow(label = "Commit", value = AppReleaseInfo.gitSha)
                BuildMetaRow(label = "Engine", value = "llama.cpp (llamacpp-kotlin 0.4.0)")
                BuildMetaRow(label = "Device ABI", value = primaryAbi)
                BuildMetaRow(label = "Android API", value = "SDK ${Build.VERSION.SDK_INT}")
            }

            Text(
                text = "ITERATION CHANGELOG",
                style = QuantTextStyles.LabelSm,
                color = colors.onSurfaceVariant
            )

            AppReleaseInfo.changelog.forEach { entry ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(colors.surfaceContainer)
                        .border(1.dp, colors.outlineVariant.copy(alpha = 0.45f), RoundedCornerShape(16.dp))
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "${entry.version} · Build ${entry.buildNumber}",
                            style = QuantTextStyles.LabelLg.copy(fontWeight = FontWeight.SemiBold),
                            color = colors.onSurface
                        )
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = entry.date,
                                style = QuantTextStyles.LabelSm,
                                color = colors.onSurfaceVariant
                            )
                            Text(
                                text = entry.badge,
                                style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                                color = if (entry.badge == "CURRENT") semantic.onEmeraldContainer else colors.onSurfaceVariant,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(50))
                                    .background(if (entry.badge == "CURRENT") semantic.emeraldContainer else colors.surfaceContainerHigh)
                                    .padding(horizontal = 8.dp, vertical = 2.dp)
                            )
                        }
                    }
                    HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.45f), thickness = 0.8.dp)
                    entry.highlights.forEach { bullet ->
                        Text(
                            text = "• $bullet",
                            style = QuantTextStyles.BodySm,
                            color = colors.onSurfaceVariant
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(2.dp))

            Button(
                onClick = onDismiss,
                modifier = Modifier
                    .fillMaxWidth()
                    .minimumInteractiveComponentSize()
                    .height(48.dp)
                    .testTag("close_version_sheet_button"),
                shape = RoundedCornerShape(16.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = semantic.emerald,
                    contentColor = semantic.onEmerald
                )
            ) {
                Text(
                    text = "Close",
                    style = QuantTextStyles.LabelLg.copy(fontWeight = FontWeight.SemiBold)
                )
            }
        }
    }
}

@Composable
private fun VersionAxisPill(
    label: String,
    value: Int,
    role: String,
    accent: Color,
    container: Color,
    onContainer: Color,
    tag: String,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(container.copy(alpha = 0.72f))
            .border(1.dp, accent.copy(alpha = 0.35f), RoundedCornerShape(14.dp))
            .padding(horizontal = 8.dp, vertical = 8.dp)
            .semantics(mergeDescendants = true) {}
            .testTag(tag),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Text(
            text = label,
            style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.Bold),
            color = accent
        )
        Text(
            text = "$value",
            style = QuantTextStyles.HeadlineMd.copy(fontWeight = FontWeight.Bold),
            color = onContainer
        )
        Text(
            text = role,
            style = QuantTextStyles.LabelSm,
            color = onContainer.copy(alpha = 0.85f)
        )
    }
}

@Composable
private fun BuildMetaRow(label: String, value: String) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = QuantTextStyles.LabelSm,
            color = colors.onSurfaceVariant
        )
        Text(
            text = value,
            style = QuantTextStyles.DataTabular,
            color = colors.onSurface
        )
    }
}
