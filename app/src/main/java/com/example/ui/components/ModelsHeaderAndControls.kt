package com.example.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.data.HfAuthState
import com.example.data.HubModelTab
import com.example.data.HubSearchUiState
import com.example.ui.theme.QuantTextStyles
import com.example.ui.theme.QuantTheme

@Composable
internal fun ModelsTopHeader(isOnline: Boolean) {
    val colors = MaterialTheme.colorScheme
    val semantic = QuantTheme.colors

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.background)
            .statusBarsPadding()
            .height(58.dp)
            .padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Image(
                painter = painterResource(id = R.drawable.ic_quantchat_logo_1795221575026),
                contentDescription = "QuantChat Logo",
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .size(30.dp)
                    .clip(RoundedCornerShape(10.dp))
            )
            Column {
                Text(
                    text = "OFFLINE GGUF RUNTIME",
                    style = QuantTextStyles.LabelSm.copy(letterSpacing = 1.1.sp, fontWeight = FontWeight.SemiBold),
                    color = semantic.emerald
                )
                Text(
                    text = "Models",
                    style = QuantTextStyles.HeadlineMd,
                    color = colors.onSurface
                )
            }
        }

        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(50))
                .background(if (isOnline) semantic.emeraldContainer else semantic.roseContainer)
                .padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(if (isOnline) semantic.emerald else semantic.rose)
            )
            Text(
                text = if (isOnline) "HUB ONLINE" else "OFFLINE",
                style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                color = if (isOnline) semantic.onEmeraldContainer else semantic.onRoseContainer
            )
        }
    }
}

@Composable
internal fun HfTokenBannerStrip(
    hfAuthState: HfAuthState,
    onEditTokenClick: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val semantic = QuantTheme.colors

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = colors.surfaceContainerLow
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .border(1.dp, colors.outlineVariant.copy(alpha = 0.45f), RoundedCornerShape(16.dp))
                .padding(horizontal = 14.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.weight(1f)
            ) {
                Icon(
                    imageVector = if (hfAuthState.hasToken) Icons.Filled.Key else Icons.Filled.Public,
                    contentDescription = null,
                    tint = if (hfAuthState.hasToken) semantic.emerald else colors.onSurfaceVariant,
                    modifier = Modifier.size(18.dp)
                )
                Column {
                    Text(
                        text = if (hfAuthState.hasToken) "HF Token Active (${hfAuthState.maskedPreview})"
                        else "Public Hub Access (Token Optional)",
                        style = QuantTextStyles.LabelMd.copy(fontWeight = FontWeight.SemiBold),
                        color = colors.onSurface
                    )
                    Text(
                        text = "Open GGUF models download directly; add token for gated repos",
                        style = QuantTextStyles.LabelSm,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = if (hfAuthState.hasToken) "Edit Token" else "Add Token",
                style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                color = semantic.onEmeraldContainer,
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .clip(RoundedCornerShape(50))
                    .background(semantic.emeraldContainer)
                    .testTag("hf_token_config_button")
                    .clickable(onClick = onEditTokenClick)
                    .padding(horizontal = 12.dp, vertical = 8.dp)
            )
        }
    }
}

@Composable
internal fun ModelsSearchAndTabsBar(
    searchQuery: String,
    selectedTab: HubModelTab,
    curatedCount: Int,
    localCount: Int,
    hubSearchState: HubSearchUiState,
    onSearchQueryChange: (String) -> Unit,
    onSearchHubClick: () -> Unit,
    onSelectTab: (HubModelTab) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val semantic = QuantTheme.colors
    val keyboard = LocalSoftwareKeyboardController.current

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp)
                    .clip(RoundedCornerShape(24.dp))
                    .background(colors.surfaceContainerHigh)
                    .border(1.dp, colors.outlineVariant.copy(alpha = 0.45f), RoundedCornerShape(24.dp))
                    .padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Outlined.Search,
                    contentDescription = "Filter or search",
                    tint = colors.onSurfaceVariant,
                    modifier = Modifier.size(17.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Box(modifier = Modifier.weight(1f)) {
                    if (searchQuery.isEmpty()) {
                        Text(
                            text = "Search Qwen3, Gemma, DeepSeek...",
                            style = QuantTextStyles.BodySm,
                            color = colors.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    BasicTextField(
                        value = searchQuery,
                        onValueChange = onSearchQueryChange,
                        singleLine = true,
                        textStyle = QuantTextStyles.BodySm.copy(color = colors.onSurface),
                        cursorBrush = SolidColor(semantic.emerald),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(
                            onSearch = {
                                keyboard?.hide()
                                onSearchHubClick()
                            }
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("models_search_input")
                    )
                }
                if (searchQuery.isNotEmpty()) {
                    Icon(
                        imageVector = Icons.Filled.Close,
                        contentDescription = "Clear search",
                        tint = colors.onSurfaceVariant,
                        modifier = Modifier
                            .size(17.dp)
                            .clickable { onSearchQueryChange("") }
                    )
                }
            }

            Button(
                onClick = {
                    keyboard?.hide()
                    onSearchHubClick()
                },
                modifier = Modifier
                    .height(48.dp)
                    .testTag("models_search_hub_button"),
                shape = RoundedCornerShape(24.dp),
                contentPadding = PaddingValues(horizontal = 16.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = semantic.emerald,
                    contentColor = semantic.onEmerald
                )
            ) {
                Text(
                    text = "Search Hub",
                    style = QuantTextStyles.LabelMd.copy(fontWeight = FontWeight.SemiBold)
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            HubModelTab.entries.forEach { tab ->
                val selected = tab == selectedTab
                val label = when (tab) {
                    HubModelTab.CURATED -> "Curated ($curatedCount)"
                    HubModelTab.HUB_RESULTS -> {
                        val count = (hubSearchState as? HubSearchUiState.Success)?.items?.size
                        if (count != null) "Hub ($count)" else "Hub Results"
                    }
                    HubModelTab.DOWNLOADED -> "Downloaded ($localCount)"
                }
                Text(
                    text = label,
                    style = QuantTextStyles.LabelSm.copy(
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium
                    ),
                    color = if (selected) semantic.onEmerald else colors.onSurfaceVariant,
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(if (selected) semantic.emerald else colors.surfaceContainerHigh)
                        .testTag("models_tab_${tab.name}")
                        .clickable { onSelectTab(tab) }
                        .padding(horizontal = 14.dp, vertical = 8.dp)
                )
            }
        }
    }
}
