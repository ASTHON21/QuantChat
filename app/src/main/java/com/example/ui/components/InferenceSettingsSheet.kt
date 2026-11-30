package com.example.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import com.example.ui.theme.QuantTextStyles
import com.example.ui.theme.QuantTheme
import com.quantchat.engine.core.AcceleratorPreference
import java.util.Locale

private val SYSTEM_PROMPT_PRESETS = listOf(
    "General" to InferenceSettings.DEFAULT_SYSTEM_PROMPT,
    "Coding" to "You are an expert software engineer. Provide clean, accurate code and concise technical explanations without filler.",
    "Analyst" to "You are a quantitative and technical analyst. Use structured reasoning, clear numbers, and concise bullet points."
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun InferenceSettingsSheet(
    currentSettings: InferenceSettings,
    onSelectThemeMode: (AppThemeMode) -> Unit = {},
    onOpenConsole: () -> Unit = {},
    onDismiss: () -> Unit,
    onApply: (InferenceSettings) -> Unit,
    onOpenVersionInfo: () -> Unit = {}
) {
    val colors = MaterialTheme.colorScheme
    val semantic = QuantTheme.colors
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    var systemPrompt by remember(currentSettings) { mutableStateOf(currentSettings.systemPrompt) }
    var contextSize by remember(currentSettings) { mutableIntStateOf(currentSettings.contextSize) }
    var maxTokens by remember(currentSettings) { mutableIntStateOf(currentSettings.maxTokens) }
    var temperature by remember(currentSettings) { mutableFloatStateOf(currentSettings.temperature) }
    var acceleratorPreference by remember(currentSettings) { mutableStateOf(currentSettings.acceleratorPreference) }
    var themeMode by remember(currentSettings) { mutableStateOf(currentSettings.themeMode) }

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
                .testTag("quick_chat_settings_sheet"),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text(
                        text = "CHAT PARAMETERS // ON-DEVICE",
                        style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                        color = semantic.emerald
                    )
                    Text(
                        text = "Quick Chat Settings",
                        style = QuantTextStyles.HeadlineMd,
                        color = colors.onSurface
                    )
                }
                Text(
                    text = "LOCAL",
                    style = QuantTextStyles.LabelMd.copy(fontWeight = FontWeight.SemiBold),
                    color = semantic.onEmeraldContainer,
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(semantic.emeraldContainer)
                        .padding(horizontal = 10.dp, vertical = 4.dp)
                )
            }

            // Appearance Theme Selector (System / Dark / Light)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "APPEARANCE",
                    style = QuantTextStyles.LabelSm,
                    color = colors.onSurfaceVariant
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    AppThemeMode.entries.forEach { mode ->
                        val isSelected = themeMode == mode
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .minimumInteractiveComponentSize()
                                .clip(RoundedCornerShape(14.dp))
                                .background(if (isSelected) semantic.emerald else colors.surfaceContainer)
                                .border(
                                    1.dp,
                                    if (isSelected) semantic.emerald else colors.outlineVariant.copy(alpha = 0.5f),
                                    RoundedCornerShape(14.dp)
                                )
                                .clickable {
                                    themeMode = mode
                                    onSelectThemeMode(mode)
                                }
                                .padding(vertical = 8.dp)
                                .testTag("quick_theme_mode_${mode.name.lowercase(Locale.US)}"),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = mode.label,
                                style = QuantTextStyles.LabelMd.copy(fontWeight = FontWeight.SemiBold),
                                color = if (isSelected) semantic.onEmerald else colors.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            // System Prompt Presets + Editor
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "SYSTEM PROMPT",
                        style = QuantTextStyles.LabelSm,
                        color = colors.onSurfaceVariant
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        SYSTEM_PROMPT_PRESETS.forEach { (label, prompt) ->
                            val isMatch = systemPrompt.trim() == prompt
                            Text(
                                text = label,
                                style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                                color = if (isMatch) semantic.onEmerald else colors.onSurfaceVariant,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(50))
                                    .background(if (isMatch) semantic.emerald else colors.surfaceContainer)
                                    .clickable { systemPrompt = prompt }
                                    .padding(horizontal = 10.dp, vertical = 5.dp)
                            )
                        }
                    }
                }
                OutlinedTextField(
                    value = systemPrompt,
                    onValueChange = { systemPrompt = it },
                    minLines = 2,
                    maxLines = 4,
                    shape = RoundedCornerShape(16.dp),
                    textStyle = QuantTextStyles.BodySm,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = semantic.emerald,
                        unfocusedBorderColor = colors.outlineVariant.copy(alpha = 0.6f),
                        focusedTextColor = colors.onSurface,
                        unfocusedTextColor = colors.onSurface
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("inference_system_prompt_input")
                )
            }

            // Context Window
            QuickChipSelectorRow(
                label = "CONTEXT WINDOW (N_CTX)",
                options = listOf(1024, 2048, 4096),
                selected = contextSize,
                formatter = { "$it" },
                onSelect = { contextSize = it }
            )

            // Max Output Tokens
            QuickChipSelectorRow(
                label = "MAX OUTPUT TOKENS",
                options = listOf(256, 512, 1024),
                selected = maxTokens,
                formatter = { "$it" },
                onSelect = { maxTokens = it }
            )

            // Temperature
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(colors.surfaceContainer)
                    .border(1.dp, colors.outlineVariant.copy(alpha = 0.5f), RoundedCornerShape(16.dp))
                    .padding(14.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "SAMPLING TEMPERATURE",
                        style = QuantTextStyles.LabelSm,
                        color = colors.onSurfaceVariant
                    )
                    Text(
                        text = String.format(Locale.US, "%.2f", temperature),
                        style = QuantTextStyles.DataTabular.copy(fontWeight = FontWeight.SemiBold),
                        color = semantic.emerald
                    )
                }
                Slider(
                    value = temperature,
                    onValueChange = { temperature = it },
                    valueRange = 0.0f..1.0f,
                    colors = SliderDefaults.colors(
                        thumbColor = semantic.emerald,
                        activeTrackColor = semantic.emerald,
                        inactiveTrackColor = colors.surfaceContainerHighest
                    )
                )
            }

            // Compact Accelerator Mode Pills
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "ACCELERATOR MODE",
                    style = QuantTextStyles.LabelSm,
                    color = colors.onSurfaceVariant
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    AcceleratorPreference.entries.forEach { pref ->
                        val isSelected = acceleratorPreference == pref
                        val shortLabel = when (pref) {
                            AcceleratorPreference.AUTO -> "Auto"
                            AcceleratorPreference.PREFER_VULKAN -> "Vulkan"
                            AcceleratorPreference.CPU_ONLY -> "CPU"
                        }
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .minimumInteractiveComponentSize()
                                .clip(RoundedCornerShape(12.dp))
                                .background(if (isSelected) semantic.emerald else colors.surfaceContainer)
                                .border(
                                    1.dp,
                                    if (isSelected) semantic.emerald else colors.outlineVariant.copy(alpha = 0.55f),
                                    RoundedCornerShape(12.dp)
                                )
                                .clickable { acceleratorPreference = pref }
                                .padding(vertical = 8.dp)
                                .testTag("quick_accel_${pref.name.lowercase(Locale.US)}"),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = shortLabel,
                                style = QuantTextStyles.LabelMd.copy(fontWeight = FontWeight.SemiBold),
                                color = if (isSelected) semantic.onEmerald else colors.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(2.dp))

            Button(
                onClick = {
                    onApply(
                        currentSettings.copy(
                            systemPrompt = systemPrompt.trim().ifEmpty {
                                InferenceSettings.DEFAULT_SYSTEM_PROMPT
                            },
                            contextSize = contextSize,
                            maxTokens = maxTokens,
                            temperature = temperature,
                            acceleratorPreference = acceleratorPreference,
                            themeMode = themeMode
                        )
                    )
                    onDismiss()
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("apply_inference_settings_button"),
                shape = RoundedCornerShape(16.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = semantic.emerald,
                    contentColor = semantic.onEmerald
                )
            ) {
                Text(
                    text = "Apply Chat Settings",
                    style = QuantTextStyles.LabelLg.copy(fontWeight = FontWeight.SemiBold)
                )
            }

            OutlinedButton(
                onClick = {
                    onDismiss()
                    onOpenConsole()
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("open_console_from_settings_button"),
                shape = RoundedCornerShape(16.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.Terminal,
                    contentDescription = null,
                    tint = semantic.emerald,
                    modifier = Modifier.padding(end = 8.dp)
                )
                Text(
                    text = "Open Power Console (API, GPU Offload & Telemetry)",
                    style = QuantTextStyles.LabelMd.copy(fontWeight = FontWeight.SemiBold),
                    color = colors.onSurface
                )
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                    contentDescription = null,
                    tint = colors.onSurfaceVariant,
                    modifier = Modifier.padding(start = 6.dp)
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .minimumInteractiveComponentSize()
                    .clip(RoundedCornerShape(14.dp))
                    .background(colors.surfaceContainer)
                    .border(1.dp, colors.outlineVariant.copy(alpha = 0.45f), RoundedCornerShape(14.dp))
                    .clickable {
                        onDismiss()
                        onOpenVersionInfo()
                    }
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "QuantChat ${AppReleaseInfo.fullVersionLabel} · ${AppReleaseInfo.gitSha}",
                    style = QuantTextStyles.LabelSm,
                    color = colors.onSurfaceVariant
                )
                Text(
                    text = "Changelog →",
                    style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                    color = semantic.emerald
                )
            }
        }
    }
}

@Composable
private fun QuickChipSelectorRow(
    label: String,
    options: List<Int>,
    selected: Int,
    formatter: (Int) -> String,
    onSelect: (Int) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val semantic = QuantTheme.colors

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = label,
            style = QuantTextStyles.LabelSm,
            color = colors.onSurfaceVariant
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            options.forEach { value ->
                val isSelected = selected == value
                Box(
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .clip(RoundedCornerShape(12.dp))
                        .background(if (isSelected) semantic.emerald else colors.surfaceContainer)
                        .border(
                            1.dp,
                            if (isSelected) semantic.emerald else colors.outlineVariant.copy(alpha = 0.55f),
                            RoundedCornerShape(12.dp)
                        )
                        .clickable { onSelect(value) }
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = formatter(value),
                        style = QuantTextStyles.LabelMd.copy(fontWeight = FontWeight.SemiBold),
                        color = if (isSelected) semantic.onEmerald else colors.onSurfaceVariant
                    )
                }
            }
        }
    }
}
