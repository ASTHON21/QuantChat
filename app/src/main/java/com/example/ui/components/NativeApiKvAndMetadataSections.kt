package com.example.ui.components

import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.ui.theme.QuantTextStyles
import com.example.ui.theme.QuantTheme
import com.quantchat.engine.core.ModelCapabilityRole
import com.quantchat.model.GgufHeaderMetadata
import com.quantchat.resource.OrchestratorSnapshot

@Composable
internal fun KvCacheStatusSection(snapshot: OrchestratorSnapshot) {
    val colors = MaterialTheme.colorScheme
    val semantic = QuantTheme.colors

    val invalidation = snapshot.lastSessionInvalidation
    val cache = snapshot.activeSessionCache
    val budget = snapshot.lastContextBudget

    val isRebuilt = invalidation != null
    val statusBadge = when {
        isRebuilt -> "REBUILT · ${invalidation.reasonCode}"
        cache != null && budget?.kvCacheHit == true -> "KV HIT · ${cache.cachedTokens}t"
        cache != null -> "CACHED · ${cache.cachedTokens}t"
        else -> "COLD START"
    }
    val statusColor = when {
        isRebuilt -> semantic.rose
        cache != null -> semantic.emerald
        else -> colors.outline
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(
                if (isRebuilt) semantic.roseContainer.copy(alpha = 0.65f)
                else colors.surfaceContainerLowest
            )
            .border(
                1.dp,
                if (isRebuilt) semantic.rose.copy(alpha = 0.45f) else colors.outlineVariant.copy(alpha = 0.5f),
                RoundedCornerShape(12.dp)
            )
            .padding(horizontal = 10.dp, vertical = 8.dp)
            .testTag("native_kv_cache_status_section"),
        verticalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .semantics(mergeDescendants = true) {}
                .testTag("native_kv_status_value"),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(text = "KV Cache Status", style = QuantTextStyles.LabelSm, color = colors.outline)
            Text(
                text = statusBadge,
                style = QuantTextStyles.DataTabular.copy(fontWeight = FontWeight.SemiBold),
                color = statusColor
            )
        }
        if (invalidation != null) {
            Text(
                text = invalidation.humanMessage,
                style = QuantTextStyles.LabelSm,
                color = semantic.onRoseContainer,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        } else if (cache != null) {
            Text(
                text = "turns=${cache.turnCount} · fmt=${cache.kvFormat} · backend=${cache.backendType} · fp=${cache.fingerprint.take(10)}",
                style = QuantTextStyles.DataTabular,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        } else {
            Text(
                text = "No persisted KV snapshot for current thread yet.",
                style = QuantTextStyles.LabelSm,
                color = colors.outline
            )
        }
        if (budget != null) {
            Text(
                text = "Last CTX: ${budget.promptTokens}/${budget.contextLimit}t · rem=${budget.remainingOutputTokens}t · trimmed=${budget.trimmedTurnsCount}T · tok=${if (budget.usedExactTokenizer) "exact" else "est"}",
                style = QuantTextStyles.DataTabular,
                color = colors.outline,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
internal fun GgufMetadataInspectorSection(
    header: GgufHeaderMetadata?,
    activeRole: ModelCapabilityRole,
    roleReason: String?,
    expanded: Boolean,
    onToggleExpanded: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val semantic = QuantTheme.colors

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(colors.surfaceContainerLowest)
            .border(1.dp, colors.outlineVariant.copy(alpha = 0.5f), RoundedCornerShape(12.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp)
            .testTag("gguf_metadata_inspector_card"),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .minimumInteractiveComponentSize()
                .clickable(onClick = onToggleExpanded)
                .testTag("gguf_metadata_inspector_toggle"),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = if (header != null) {
                    "GGUF METADATA (${header.architecture ?: "gguf"} · v${header.ggufVersion})"
                } else {
                    "GGUF METADATA INSPECTOR"
                },
                style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                color = if (header != null) semantic.emerald else colors.outline
            )
            Text(
                text = if (expanded) "Hide" else "Inspect",
                style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                color = semantic.emerald
            )
        }

        AnimatedVisibility(visible = expanded) {
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                if (header == null) {
                    Text(
                        text = "Load any GGUF file to inspect parsed architecture, quant type, tokenizer, pooling, and chat template metadata.",
                        style = QuantTextStyles.LabelSm,
                        color = colors.outline
                    )
                } else {
                    MetaRow("Role", "${activeRole.label} (${roleReason ?: header.roleClassificationReason})")
                    MetaRow(
                        "Arch / Type",
                        "${header.architecture ?: "—"} · type=${header.modelType ?: "—"} · v${header.ggufVersion}"
                    )
                    MetaRow(
                        "Quant / Graph",
                        "${header.fileTypeLabel ?: "—"} · tensors=${header.tensorCount} · kv=${header.kvCount}"
                    )
                    MetaRow(
                        "Shape",
                        "n_ctx_train=${header.declaredContextLength ?: "—"} · embd=${header.embeddingLength ?: "—"} · L=${header.blockCount ?: "—"} · kvH=${header.kvHeadCount ?: "—"}"
                    )
                    MetaRow(
                        "Tokenizer",
                        "model=${header.tokenizerModel ?: "—"} · pre=${header.tokenizerPre ?: "—"} · vocab=${header.vocabSize ?: "—"}"
                    )
                    MetaRow(
                        "Tokens / Pool",
                        "bos=${header.bosTokenId ?: "—"} · eos=${header.eosTokenId ?: "—"} · pool=${header.poolingTypeLabel ?: "None"}"
                    )
                    MetaRow(
                        "Chat Template",
                        if (header.hasChatTemplate) {
                            "present · sha256:${header.chatTemplateSha256?.take(12) ?: "—"}"
                        } else {
                            "absent"
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun MetaRow(label: String, value: String) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) {},
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Top
    ) {
        Text(
            text = label,
            style = QuantTextStyles.LabelSm,
            color = colors.outline,
            modifier = Modifier.padding(end = 8.dp)
        )
        Text(
            text = value,
            style = QuantTextStyles.DataTabular,
            color = colors.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }
}
