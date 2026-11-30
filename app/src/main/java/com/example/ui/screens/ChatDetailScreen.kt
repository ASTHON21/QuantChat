package com.example.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.data.ChatMessage
import com.example.data.ChatRole
import com.example.data.ChatThread
import com.example.data.InferenceSettings
import com.example.data.LocalRuntimeState
import com.example.data.LocalWeightFile
import com.example.ui.components.AssistantChatBubble
import com.example.ui.components.ChatDetailComposerBar
import com.example.ui.components.ChatDetailTelemetryBar
import com.example.ui.components.ChatDetailTelemetryDrawer
import com.example.ui.components.ChatDetailTopAppBar
import com.example.ui.components.ChatRuntimeReadinessCard
import com.example.ui.components.ChatStarterPromptsCard
import com.example.ui.components.ChatThermalGuardBanner
import com.example.ui.components.UserChatBubble
import com.example.ui.theme.QuantTextStyles
import com.example.ui.theme.QuantTheme
import com.quantchat.engine.core.AcceleratorBackendType
import com.quantchat.engine.core.AcceleratorPreference
import com.quantchat.engine.core.CpuScheduleMode
import com.quantchat.engine.core.ModelCapabilityRole
import com.quantchat.resource.OrchestratorSnapshot
import java.util.Locale

@Composable
fun ChatDetailScreen(
    thread: ChatThread,
    messages: List<ChatMessage>,
    streamingMessage: ChatMessage?,
    runtimeState: LocalRuntimeState,
    readyLocalFiles: List<LocalWeightFile>,
    inferenceSettings: InferenceSettings,
    isGenerating: Boolean,
    orchestratorSnapshot: OrchestratorSnapshot? = null,
    initialDraftText: String? = null,
    onDraftConsumed: () -> Unit = {},
    onBack: () -> Unit,
    onLoadLocalModel: (LocalWeightFile) -> Unit,
    onUnloadLocalModel: () -> Unit,
    onClearMessages: () -> Unit,
    onResetKvCache: () -> Unit = {},
    onDismissSessionNotice: () -> Unit = {},
    onOpenInferenceSettings: () -> Unit,
    onGoToModels: () -> Unit,
    onSelectScheduleMode: (CpuScheduleMode) -> Unit = {},
    onToggleAutoThermal: (Boolean) -> Unit = {},
    onSelectAcceleratorPreference: (AcceleratorPreference) -> Unit = {},
    onSendMessage: (String) -> Unit,
    onStopGeneration: () -> Unit,
    onCopiedMessage: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = MaterialTheme.colorScheme
    val semantic = QuantTheme.colors

    var inputText by remember { mutableStateOf("") }
    var modelDropdownExpanded by remember { mutableStateOf(false) }
    var telemetryDrawerExpanded by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val clipboardManager = LocalClipboardManager.current

    LaunchedEffect(initialDraftText) {
        if (!initialDraftText.isNullOrBlank()) {
            inputText = initialDraftText
            onDraftConsumed()
        }
    }

    val combinedMessages = remember(messages, streamingMessage, thread.id) {
        if (streamingMessage != null &&
            streamingMessage.threadId == thread.id &&
            messages.none { it.id == streamingMessage.id }
        ) {
            messages + streamingMessage
        } else {
            messages
        }
    }

    LaunchedEffect(combinedMessages.size, streamingMessage?.text?.length) {
        if (combinedMessages.isNotEmpty()) {
            listState.scrollToItem(combinedMessages.lastIndex)
        }
    }

    val activeFileName = when (runtimeState) {
        is LocalRuntimeState.Ready -> runtimeState.file.displayFileName
        is LocalRuntimeState.Loading -> "Loading ${runtimeState.file.displayFileName}..."
        else -> "Select Local GGUF"
    }

    val isReady = runtimeState is LocalRuntimeState.Ready
    val runtimeCaps = orchestratorSnapshot?.runtimeCapabilities
    val activeModelRole = orchestratorSnapshot?.activeModelRole ?: ModelCapabilityRole.UNKNOWN
    val chatSupported = !isReady || (runtimeCaps?.chat != false)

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
                ChatDetailTopAppBar(
                    activeFileName = activeFileName,
                    runtimeState = runtimeState,
                    readyLocalFiles = readyLocalFiles,
                    isReady = isReady,
                    chatSupported = chatSupported,
                    hasMessages = messages.isNotEmpty(),
                    modelDropdownExpanded = modelDropdownExpanded,
                    onSetDropdownExpanded = { modelDropdownExpanded = it },
                    onBack = onBack,
                    onLoadLocalModel = onLoadLocalModel,
                    onUnloadLocalModel = onUnloadLocalModel,
                    onGoToModels = onGoToModels,
                    onResetKvCache = onResetKvCache,
                    onClearMessages = onClearMessages,
                    onOpenInferenceSettings = onOpenInferenceSettings
                )

                ChatDetailTelemetryBar(
                    runtimeState = runtimeState,
                    inferenceSettings = inferenceSettings,
                    orchestratorSnapshot = orchestratorSnapshot,
                    drawerExpanded = telemetryDrawerExpanded,
                    onToggleDrawer = { telemetryDrawerExpanded = !telemetryDrawerExpanded }
                )

                ChatDetailTelemetryDrawer(
                    visible = telemetryDrawerExpanded,
                    isReady = isReady,
                    chatSupported = chatSupported,
                    inferenceSettings = inferenceSettings,
                    orchestratorSnapshot = orchestratorSnapshot,
                    onSelectAcceleratorPreference = onSelectAcceleratorPreference,
                    onSelectScheduleMode = onSelectScheduleMode,
                    onToggleAutoThermal = onToggleAutoThermal,
                    onResetKvCache = onResetKvCache,
                    onOpenQuickSettings = onOpenInferenceSettings
                )

                orchestratorSnapshot?.thermalState?.let { thermal ->
                    ChatThermalGuardBanner(thermalState = thermal)
                }

                val sessionInvalidation = orchestratorSnapshot?.lastSessionInvalidation
                    ?.takeIf { it.threadId == thread.id }
                if (sessionInvalidation != null) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 4.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(semantic.roseContainer.copy(alpha = 0.65f))
                            .border(1.dp, semantic.rose.copy(alpha = 0.45f), RoundedCornerShape(14.dp))
                            .padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp)
                            .testTag("kv_cache_invalidation_banner"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(
                            modifier = Modifier.weight(1f).padding(end = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Text(
                                text = "KV CACHE REBUILT · ${sessionInvalidation.reasonCode}",
                                style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                                color = semantic.rose,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = sessionInvalidation.humanMessage,
                                style = QuantTextStyles.BodySm,
                                color = semantic.onRoseContainer
                            )
                        }
                        IconButton(
                            onClick = onDismissSessionNotice,
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .testTag("dismiss_kv_notice_button")
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Close,
                                contentDescription = "Dismiss KV cache rebuild notice",
                                tint = semantic.onRoseContainer,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
            }

            LazyColumn(
                state = listState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                if (runtimeState !is LocalRuntimeState.Ready) {
                    item(key = "runtime_readiness_card") {
                        ChatRuntimeReadinessCard(
                            runtimeState = runtimeState,
                            readyLocalFiles = readyLocalFiles,
                            onLoadModel = onLoadLocalModel,
                            onGoToModels = onGoToModels
                        )
                    }
                }

                if (isReady && !chatSupported) {
                    item(key = "chat_unsupported_role_banner") {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(20.dp))
                                .background(semantic.roseContainer.copy(alpha = 0.65f))
                                .border(1.dp, semantic.rose.copy(alpha = 0.45f), RoundedCornerShape(20.dp))
                                .padding(16.dp)
                                .testTag("chat_unsupported_role_banner"),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = "CAPABILITY GATE · ${activeModelRole.label.uppercase(Locale.US)}",
                                style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold),
                                color = semantic.rose
                            )
                            Text(
                                text = "$activeFileName is a ${activeModelRole.label} GGUF (${orchestratorSnapshot.activeModelRoleReason ?: "chat completions unavailable"}). Load a Generative Chat model to run conversations.",
                                style = QuantTextStyles.BodySm,
                                color = semantic.onRoseContainer
                            )
                            Button(
                                onClick = onGoToModels,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = colors.surfaceContainerLowest,
                                    contentColor = semantic.emerald
                                ),
                                shape = RoundedCornerShape(14.dp)
                            ) {
                                Text("Switch to Chat Model", style = QuantTextStyles.LabelSm.copy(fontWeight = FontWeight.SemiBold))
                            }
                        }
                    }
                }

                if (combinedMessages.isEmpty() && isReady && chatSupported) {
                    item(key = "empty_ready_card") {
                        ChatStarterPromptsCard(
                            activeFileName = activeFileName,
                            onSelectPrompt = { inputText = it }
                        )
                    }
                }

                items(combinedMessages, key = { it.id }) { msg ->
                    when (msg.role) {
                        ChatRole.USER -> UserChatBubble(message = msg)
                        ChatRole.ASSISTANT -> AssistantChatBubble(
                            message = msg,
                            isVulkanActive = orchestratorSnapshot?.backendRuntimeStatus?.activeBackend == AcceleratorBackendType.VULKAN_GPU,
                            onCopy = {
                                clipboardManager.setText(AnnotatedString(msg.text))
                                onCopiedMessage()
                            }
                        )
                    }
                }
            }

            ChatDetailComposerBar(
                inputText = inputText,
                isReady = isReady,
                chatSupported = chatSupported,
                isGenerating = isGenerating,
                onInputChange = { inputText = it },
                onSend = {
                    val toSend = inputText
                    inputText = ""
                    onSendMessage(toSend)
                },
                onStopGeneration = onStopGeneration
            )
        }
    }
}
