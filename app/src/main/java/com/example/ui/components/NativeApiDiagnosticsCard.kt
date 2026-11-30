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
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.ui.theme.QuantTextStyles
import com.example.ui.theme.QuantTheme
import com.quantchat.engine.core.ContextTokenBreakdown
import com.quantchat.engine.core.EmbeddingResult
import com.quantchat.engine.core.ModelCapabilityRole
import com.quantchat.engine.core.TokenizeRoundTripResult
import com.quantchat.resource.OrchestratorSnapshot
import kotlinx.coroutines.launch
import java.util.Locale

private const val DEFAULT_NATIVE_PROBE_TEXT = "QuantChat GGUF native probe"

@Composable
fun NativeApiDiagnosticsCard(
    snapshot: OrchestratorSnapshot,
    isModelReady: Boolean,
    onRunTokenizerRoundTrip: (suspend (String) -> TokenizeRoundTripResult)?,
    onRunEmbeddingTest: (suspend (String) -> EmbeddingResult)?,
    onRunContextBreakdown: (suspend (String) -> ContextTokenBreakdown)? = null,
    modifier: Modifier = Modifier
) {
    val colors = MaterialTheme.colorScheme
    val semantic = QuantTheme.colors
    val scope = rememberCoroutineScope()
    val canTokenize = snapshot.runtimeCapabilities.tokenization
    val canEmbed = snapshot.runtimeCapabilities.embeddings
    val activeRole = snapshot.activeModelRole
    val header = snapshot.activeModelHeader

    var probeInput by remember { mutableStateOf(DEFAULT_NATIVE_PROBE_TEXT) }
    var tokResult by remember { mutableStateOf<TokenizeRoundTripResult?>(null) }
    var tokError by remember { mutableStateOf<String?>(null) }
    var embResult by remember { mutableStateOf<EmbeddingResult?>(null) }
    var embError by remember { mutableStateOf<String?>(null) }
    var ctxResult by remember { mutableStateOf<ContextTokenBreakdown?>(null) }
    var ctxError by remember { mutableStateOf<String?>(null) }
    var metadataExpanded by remember(header != null) { mutableStateOf(header != null) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(colors.surfaceContainerLow)
            .border(1.dp, colors.outlineVariant.copy(alpha = 0.5f), RoundedCornerShape(16.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp)
            .testTag("native_api_diagnostics_card"),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "NATIVE API SELF-CHECK & KV LAB",
                style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                color = semantic.emerald
            )
            Text(
                text = if (isModelReady) activeRole.badgeText else "UNLOADED",
                style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                color = when {
                    !isModelReady -> colors.outline
                    activeRole == ModelCapabilityRole.DEDICATED_EMBEDDING -> semantic.rose
                    else -> semantic.emerald
                },
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(colors.surfaceContainerLowest)
                    .padding(horizontal = 8.dp, vertical = 2.dp)
            )
        }

        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "PROBE INPUT (TOKENIZER / EMBEDDING / CTX)",
                    style = QuantTextStyles.LabelSm,
                    color = colors.outline
                )
                if (probeInput != DEFAULT_NATIVE_PROBE_TEXT) {
                    Text(
                        text = "Reset",
                        style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                        color = semantic.emerald,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { probeInput = DEFAULT_NATIVE_PROBE_TEXT }
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
            }
            OutlinedTextField(
                value = probeInput,
                onValueChange = { probeInput = it },
                placeholder = {
                    Text(
                        text = "Enter text to tokenize, embed, or measure context budget...",
                        style = QuantTextStyles.BodySm,
                        color = colors.outline
                    )
                },
                shape = RoundedCornerShape(12.dp),
                minLines = 1,
                maxLines = 3,
                textStyle = QuantTextStyles.DataTabular,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = semantic.emerald,
                    unfocusedBorderColor = colors.outlineVariant.copy(alpha = 0.65f),
                    focusedTextColor = colors.onSurface,
                    unfocusedTextColor = colors.onSurface,
                    focusedContainerColor = colors.surfaceContainerLowest,
                    unfocusedContainerColor = colors.surfaceContainerLowest
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("native_probe_input")
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            if (onRunTokenizerRoundTrip != null) {
                val tokEnabled = isModelReady && canTokenize && probeInput.isNotBlank()
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .minimumInteractiveComponentSize()
                        .clip(RoundedCornerShape(12.dp))
                        .background(if (tokEnabled) colors.surfaceContainerLowest else colors.surfaceContainer)
                        .border(
                            1.dp,
                            if (tokEnabled) semantic.emerald.copy(alpha = 0.4f) else colors.outlineVariant.copy(alpha = 0.4f),
                            RoundedCornerShape(12.dp)
                        )
                        .clickable(enabled = tokEnabled) {
                            val input = probeInput.trim()
                            scope.launch {
                                runCatching {
                                    onRunTokenizerRoundTrip(input)
                                }.onSuccess { res ->
                                    tokError = null
                                    tokResult = res
                                }.onFailure { err ->
                                    tokResult = null
                                    tokError = err.message ?: "Tokenize check failed"
                                }
                            }
                        }
                        .padding(horizontal = 6.dp, vertical = 6.dp)
                        .testTag("native_tokenizer_test_button"),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = if (isModelReady && canTokenize) "Test Tokenize" else "Tokenize N/A",
                        style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                        color = if (tokEnabled) semantic.emerald else colors.outline,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            if (onRunEmbeddingTest != null) {
                val embEnabled = isModelReady && canEmbed && probeInput.isNotBlank()
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .minimumInteractiveComponentSize()
                        .clip(RoundedCornerShape(12.dp))
                        .background(if (embEnabled) colors.surfaceContainerLowest else colors.surfaceContainer)
                        .border(
                            1.dp,
                            if (embEnabled) semantic.emerald.copy(alpha = 0.4f) else colors.outlineVariant.copy(alpha = 0.4f),
                            RoundedCornerShape(12.dp)
                        )
                        .clickable(enabled = embEnabled) {
                            val input = probeInput.trim()
                            scope.launch {
                                runCatching {
                                    onRunEmbeddingTest(input)
                                }.onSuccess { res ->
                                    embError = null
                                    embResult = res
                                }.onFailure { err ->
                                    embResult = null
                                    embError = err.message ?: "Embedding failed"
                                }
                            }
                        }
                        .padding(horizontal = 6.dp, vertical = 6.dp)
                        .testTag("native_embedding_test_button"),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = when {
                            !isModelReady -> "Embed (No Model)"
                            canEmbed -> "Test Embed"
                            else -> "Embed Gated (${activeRole.label})"
                        },
                        style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                        color = if (embEnabled) semantic.emerald else colors.outline,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            if (onRunContextBreakdown != null) {
                val ctxEnabled = probeInput.isNotBlank()
                Box(
                    modifier = Modifier
                        .weight(0.85f)
                        .minimumInteractiveComponentSize()
                        .clip(RoundedCornerShape(12.dp))
                        .background(if (ctxEnabled) colors.surfaceContainerLowest else colors.surfaceContainer)
                        .border(
                            1.dp,
                            if (ctxEnabled) semantic.emerald.copy(alpha = 0.35f) else colors.outlineVariant.copy(alpha = 0.4f),
                            RoundedCornerShape(12.dp)
                        )
                        .clickable(enabled = ctxEnabled) {
                            val input = probeInput.trim()
                            scope.launch {
                                runCatching {
                                    onRunContextBreakdown(input)
                                }.onSuccess { res ->
                                    ctxError = null
                                    ctxResult = res
                                }.onFailure { err ->
                                    ctxResult = null
                                    ctxError = err.message ?: "Context probe failed"
                                }
                            }
                        }
                        .padding(horizontal = 6.dp, vertical = 6.dp)
                        .testTag("native_context_probe_button"),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "Check Ctx",
                        style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                        color = if (ctxEnabled) colors.onSurface else colors.outline,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        val currentTok = tokResult
        val currentTokErr = tokError
        if (currentTok != null || currentTokErr != null) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(colors.surfaceContainerLowest)
                    .border(
                        1.dp,
                        if (currentTokErr != null) semantic.rose.copy(alpha = 0.45f) else colors.outlineVariant.copy(alpha = 0.5f),
                        RoundedCornerShape(12.dp)
                    )
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = if (currentTokErr != null) {
                        currentTokErr
                    } else {
                        String.format(
                            Locale.US,
                            "Tokenize OK · %d tokens · exact=%s · %dms",
                            currentTok!!.tokenCount,
                            currentTok.roundTripExact,
                            currentTok.elapsedMs
                        )
                    },
                    style = QuantTextStyles.DataTabular,
                    color = if (currentTokErr != null) semantic.rose else semantic.emerald,
                    modifier = Modifier.testTag("native_tokenizer_result")
                )
                if (currentTok != null) {
                    val previewIds = currentTok.tokenIds.take(8).joinToString(", ")
                    val suffix = if (currentTok.tokenIds.size > 8) ", … (+${currentTok.tokenIds.size - 8})" else ""
                    Text(
                        text = "IDs: [$previewIds$suffix]",
                        style = QuantTextStyles.DataTabular,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.testTag("native_tokenizer_ids_preview")
                    )
                    Text(
                        text = "Decoded: \"${currentTok.decodedText}\"",
                        style = QuantTextStyles.LabelSm,
                        color = colors.outline,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        val currentEmb = embResult
        val currentEmbErr = embError
        if (currentEmb != null || currentEmbErr != null) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(colors.surfaceContainerLowest)
                    .border(
                        1.dp,
                        if (currentEmbErr != null) semantic.rose.copy(alpha = 0.45f) else colors.outlineVariant.copy(alpha = 0.5f),
                        RoundedCornerShape(12.dp)
                    )
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = if (currentEmbErr != null) {
                        currentEmbErr
                    } else {
                        String.format(
                            Locale.US,
                            "Embed OK · %dd · L2=%.3f · %dms · %s",
                            currentEmb!!.dimensions,
                            currentEmb.l2Norm,
                            currentEmb.elapsedMs,
                            currentEmb.backendId
                        )
                    },
                    style = QuantTextStyles.DataTabular,
                    color = if (currentEmbErr != null) semantic.rose else semantic.emerald,
                    modifier = Modifier.testTag("native_embedding_result")
                )
                if (currentEmb != null && currentEmb.vector.isNotEmpty()) {
                    val previewCount = minOf(6, currentEmb.vector.size)
                    val formattedSlice = (0 until previewCount).joinToString(", ") { idx ->
                        String.format(Locale.US, "%.4f", currentEmb.vector[idx])
                    }
                    val tail = if (currentEmb.vector.size > previewCount) ", …" else ""
                    Text(
                        text = "Preview[0..${previewCount - 1}]: [$formattedSlice$tail]",
                        style = QuantTextStyles.DataTabular,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.testTag("native_embedding_preview")
                    )
                }
            }
        }

        val currentCtx = ctxResult
        val currentCtxErr = ctxError
        if (currentCtx != null || currentCtxErr != null) {
            Text(
                text = currentCtxErr ?: String.format(
                    Locale.US,
                    "Ctx Breakdown · sys=%dt · hist=%dt · prompt=%dt · total=%d/%dt (free=%dt)",
                    currentCtx!!.systemPromptTokens,
                    currentCtx.historyTokens,
                    currentCtx.userPromptTokens,
                    currentCtx.totalPromptTokens,
                    currentCtx.contextLimit,
                    currentCtx.availableGenerationTokens
                ),
                style = QuantTextStyles.DataTabular,
                color = if (currentCtxErr != null) semantic.rose else colors.onSurfaceVariant,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(colors.surfaceContainerLowest)
                    .padding(horizontal = 10.dp, vertical = 6.dp)
                    .testTag("native_context_probe_result")
            )
        }

        KvCacheStatusSection(snapshot = snapshot)

        GgufMetadataInspectorSection(
            header = header,
            activeRole = activeRole,
            roleReason = snapshot.activeModelRoleReason,
            expanded = metadataExpanded,
            onToggleExpanded = { metadataExpanded = !metadataExpanded }
        )
    }
}
