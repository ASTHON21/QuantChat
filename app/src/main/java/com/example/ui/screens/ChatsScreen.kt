package com.example.ui.screens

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
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.EditNote
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.AppReleaseInfo
import com.example.data.ChatThread
import com.example.data.LocalRuntimeState
import com.example.data.LocalWeightFile
import com.example.ui.components.ChatThreadCard
import com.example.ui.components.ChatsEmptyWorkspaceCard
import com.example.ui.theme.QuantTextStyles
import com.example.ui.theme.QuantTheme

@Composable
fun ChatsScreen(
    threads: List<ChatThread>,
    searchQuery: String,
    runtimeState: LocalRuntimeState,
    readyLocalFiles: List<LocalWeightFile>,
    onSearchQueryChange: (String) -> Unit,
    onOpenThread: (String) -> Unit,
    onCreateNewChat: () -> Unit,
    onDeleteThread: (String) -> Unit,
    onOpenInferenceSettings: () -> Unit,
    onOpenVersionInfo: () -> Unit,
    onGoToModels: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = MaterialTheme.colorScheme
    val semantic = QuantTheme.colors

    val filteredThreads = remember(threads, searchQuery) {
        val q = searchQuery.trim().lowercase()
        if (q.isEmpty()) threads
        else threads.filter {
            it.title.lowercase().contains(q) ||
                it.preview.lowercase().contains(q) ||
                (it.modelFileName?.lowercase()?.contains(q) == true)
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(colors.background),
        contentAlignment = Alignment.TopCenter
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 720.dp)
                .fillMaxSize()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(colors.background)
                    .statusBarsPadding()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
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
                        Text(
                            text = "Chats",
                            style = QuantTextStyles.HeadlineLg.copy(fontWeight = FontWeight.SemiBold),
                            color = colors.onSurface
                        )
                        Text(
                            text = "${threads.size}",
                            style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                            color = colors.onSurfaceVariant,
                            modifier = Modifier
                                .clip(RoundedCornerShape(50))
                                .background(colors.surfaceContainerHigh)
                                .padding(horizontal = 8.dp, vertical = 3.dp)
                        )
                        Box(
                            modifier = Modifier
                                .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                                .testTag("chats_version_badge")
                                .clickable(onClick = onOpenVersionInfo),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "v${AppReleaseInfo.versionName}",
                                style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                                color = semantic.onEmeraldContainer,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(50))
                                    .background(semantic.emeraldContainer)
                                    .padding(horizontal = 9.dp, vertical = 4.dp)
                            )
                        }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                        IconButton(
                            onClick = onOpenInferenceSettings,
                            modifier = Modifier
                                .size(48.dp)
                                .testTag("chats_tune_button")
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Tune,
                                contentDescription = "Quick Chat Settings",
                                tint = colors.onSurfaceVariant,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        IconButton(
                            onClick = onCreateNewChat,
                            modifier = Modifier
                                .size(48.dp)
                                .testTag("chats_new_button")
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.EditNote,
                                contentDescription = "New Chat",
                                tint = semantic.emerald,
                                modifier = Modifier.size(22.dp)
                            )
                        }
                    }
                }
            }

            val (stripBg, stripBorder, stripTextColor) = when (runtimeState) {
                is LocalRuntimeState.Ready,
                is LocalRuntimeState.Loading -> Triple(
                    semantic.emeraldContainer.copy(alpha = 0.5f),
                    semantic.emerald.copy(alpha = 0.4f),
                    semantic.onEmeraldContainer
                )
                is LocalRuntimeState.Error -> Triple(
                    semantic.roseContainer.copy(alpha = 0.6f),
                    semantic.rose.copy(alpha = 0.45f),
                    semantic.onRoseContainer
                )
                is LocalRuntimeState.Unloaded -> Triple(
                    colors.surfaceContainerLow,
                    colors.outlineVariant.copy(alpha = 0.5f),
                    colors.onSurfaceVariant
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(stripBg)
                    .border(1.dp, stripBorder, RoundedCornerShape(16.dp))
                    .clickable(onClick = onGoToModels)
                    .padding(horizontal = 14.dp, vertical = 10.dp)
                    .testTag("chats_runtime_status_pill"),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    when (runtimeState) {
                        is LocalRuntimeState.Loading -> {
                            CircularProgressIndicator(
                                color = semantic.emerald,
                                strokeWidth = 2.dp,
                                modifier = Modifier.size(13.dp)
                            )
                            Text(
                                text = "Loading ${runtimeState.file.displayFileName}...",
                                style = QuantTextStyles.LabelMd.copy(fontWeight = FontWeight.Medium),
                                color = stripTextColor,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        is LocalRuntimeState.Ready -> {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(semantic.emerald)
                            )
                            Text(
                                text = "Ready · ${runtimeState.file.displayFileName}",
                                style = QuantTextStyles.LabelMd.copy(fontWeight = FontWeight.SemiBold),
                                color = stripTextColor,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        is LocalRuntimeState.Error -> {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(semantic.rose)
                            )
                            Text(
                                text = "Runtime error · Tap to inspect Models",
                                style = QuantTextStyles.LabelMd.copy(fontWeight = FontWeight.SemiBold),
                                color = stripTextColor,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        is LocalRuntimeState.Unloaded -> {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(colors.outline)
                            )
                            Text(
                                text = if (readyLocalFiles.isEmpty()) {
                                    "No GGUF downloaded · Tap to browse models"
                                } else {
                                    "${readyLocalFiles.size} local GGUF ready · Tap to load"
                                },
                                style = QuantTextStyles.LabelMd,
                                color = stripTextColor,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
                Text(
                    text = "Models →",
                    style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                    color = semantic.emerald,
                    modifier = Modifier.padding(start = 8.dp)
                )
            }

            if (threads.isNotEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(28.dp))
                            .background(colors.surfaceContainerHigh)
                            .border(1.dp, colors.outlineVariant.copy(alpha = 0.45f), RoundedCornerShape(28.dp))
                            .padding(horizontal = 14.dp, vertical = 11.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Search,
                            contentDescription = "Search chats",
                            tint = colors.onSurfaceVariant,
                            modifier = Modifier.size(17.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Box(modifier = Modifier.weight(1f)) {
                            if (searchQuery.isEmpty()) {
                                Text(
                                    text = "Search local conversations...",
                                    style = QuantTextStyles.BodySm,
                                    color = colors.onSurfaceVariant
                                )
                            }
                            BasicTextField(
                                value = searchQuery,
                                onValueChange = onSearchQueryChange,
                                singleLine = true,
                                textStyle = QuantTextStyles.BodySm.copy(color = colors.onSurface),
                                cursorBrush = SolidColor(semantic.emerald),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("chats_search_input")
                            )
                        }
                    }
                }
            }

            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (threads.isEmpty()) {
                    item(key = "empty_workspace") {
                        ChatsEmptyWorkspaceCard(
                            hasLocalModels = readyLocalFiles.isNotEmpty(),
                            onCreateNewChat = onCreateNewChat,
                            onGoToModels = onGoToModels
                        )
                    }
                } else if (filteredThreads.isEmpty()) {
                    item(key = "empty_search") {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 48.dp, horizontal = 24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = "No matching conversations",
                                style = QuantTextStyles.HeadlineMd,
                                color = colors.onSurface
                            )
                            Text(
                                text = "Clear the search bar or tap compose to start a new chat.",
                                style = QuantTextStyles.BodySm,
                                color = colors.onSurfaceVariant
                            )
                        }
                    }
                } else {
                    items(filteredThreads, key = { it.id }) { thread ->
                        ChatThreadCard(
                            thread = thread,
                            onClick = { onOpenThread(thread.id) },
                            onDelete = { onDeleteThread(thread.id) }
                        )
                    }
                }
            }
        }
    }
}
