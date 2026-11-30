package com.example.ui.screens

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.data.ActiveDownloadState
import com.example.data.DownloadPhase
import com.example.data.FileInspectionUiState
import com.example.data.HfAuthState
import com.example.data.HubModelItem
import com.example.data.HubModelTab
import com.example.data.HubSearchUiState
import com.example.data.LocalRuntimeState
import com.example.data.LocalWeightFile
import com.example.data.ModelFileArtifact
import com.example.ui.components.ActiveDownloadBanner
import com.example.ui.components.ActiveMmapDeleteConfirmDialog
import com.example.ui.components.DeviceStorageAndMmapCard
import com.example.ui.components.EmptyHubHint
import com.example.ui.components.FileInspectionBottomSheet
import com.example.ui.components.HfTokenBannerStrip
import com.example.ui.components.HfTokenDialog
import com.example.ui.components.HubModelCard
import com.example.ui.components.LocalWeightCard
import com.example.ui.components.ModelsSearchAndTabsBar
import com.example.ui.components.ModelsTopHeader
import com.example.ui.theme.QuantTextStyles
import com.example.ui.theme.QuantTheme
import com.quantchat.engine.core.MmapLifecycleSnapshot
import com.quantchat.engine.core.NpuCompatibilityReport
import com.quantchat.engine.core.NpuProbeResult
import com.quantchat.integration.BackgroundServicesStatus
import com.quantchat.model.StorageSpaceSnapshot

@Composable
fun ModelsScreen(
    curatedModels: List<HubModelItem>,
    selectedTab: HubModelTab,
    searchQuery: String,
    hubSearchState: HubSearchUiState,
    fileInspectionState: FileInspectionUiState,
    activeDownload: ActiveDownloadState,
    localWeightFiles: List<LocalWeightFile>,
    runtimeState: LocalRuntimeState,
    hfAuthState: HfAuthState,
    isOnline: Boolean,
    isImportingLocalFile: Boolean,
    npuCapabilities: NpuProbeResult? = null,
    npuCompatibilityReport: NpuCompatibilityReport? = null,
    backgroundServicesStatus: BackgroundServicesStatus? = null,
    storageSnapshot: StorageSpaceSnapshot? = null,
    mmapLifecycle: MmapLifecycleSnapshot? = null,
    pendingDeleteConfirmation: LocalWeightFile? = null,
    onSelectTab: (HubModelTab) -> Unit,
    onSearchQueryChange: (String) -> Unit,
    onSearchHubClick: () -> Unit,
    onInspectModelFiles: (HubModelItem, Boolean) -> Unit,
    onCloseFileInspection: () -> Unit,
    onSelectArtifactToDownload: (HubModelItem, ModelFileArtifact) -> Unit,
    onPauseDownload: () -> Unit,
    onResumeDownload: () -> Unit,
    onCancelDownload: () -> Unit,
    onSwitchDownloadToMirror: () -> Unit,
    onLoadLocalModel: (LocalWeightFile) -> Unit,
    onUnloadLocalModel: () -> Unit,
    onOpenChatWithModel: () -> Unit,
    onImportLocalGgufUri: (Uri) -> Unit,
    onResumeLocalPartial: (LocalWeightFile) -> Unit,
    onVerifyLocalFile: (LocalWeightFile) -> Unit = {},
    onDeleteLocalFile: (LocalWeightFile) -> Unit,
    onConfirmUnloadAndDelete: (LocalWeightFile) -> Unit = {},
    onDismissDeleteConfirmation: () -> Unit = {},
    onSaveHfToken: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = MaterialTheme.colorScheme
    val semantic = QuantTheme.colors
    val uriHandler = LocalUriHandler.current
    var showTokenDialog by remember { mutableStateOf(false) }

    val openDocumentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            onImportLocalGgufUri(uri)
        }
    }

    val filteredCurated = remember(curatedModels, searchQuery) {
        val q = searchQuery.trim().lowercase()
        if (q.isEmpty()) curatedModels
        else curatedModels.filter {
            it.displayName.lowercase().contains(q) ||
                it.repoId.lowercase().contains(q) ||
                it.paramsLabel.lowercase().contains(q)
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
            ModelsTopHeader(isOnline = isOnline)

            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("models_lazy_column"),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                item(key = "hf_auth_strip") {
                    HfTokenBannerStrip(
                        hfAuthState = hfAuthState,
                        onEditTokenClick = { showTokenDialog = true }
                    )
                }

                if (activeDownload.phase != DownloadPhase.IDLE) {
                    item(key = "active_download_banner") {
                        ActiveDownloadBanner(
                            state = activeDownload,
                            fgsActive = backgroundServicesStatus?.downloadService?.foregroundActive == true,
                            onPause = onPauseDownload,
                            onResume = onResumeDownload,
                            onCancel = onCancelDownload,
                            onAddToken = { showTokenDialog = true },
                            onUseMirror = onSwitchDownloadToMirror
                        )
                    }
                }

                item(key = "search_and_tabs") {
                    ModelsSearchAndTabsBar(
                        searchQuery = searchQuery,
                        selectedTab = selectedTab,
                        curatedCount = curatedModels.size,
                        localCount = localWeightFiles.size,
                        hubSearchState = hubSearchState,
                        onSearchQueryChange = onSearchQueryChange,
                        onSearchHubClick = onSearchHubClick,
                        onSelectTab = onSelectTab
                    )
                }

                when (selectedTab) {
                    HubModelTab.CURATED -> {
                        if (filteredCurated.isEmpty()) {
                            item(key = "curated_empty") {
                                EmptyHubHint(
                                    title = "No local match for \"$searchQuery\"",
                                    subtitle = "Tap \"Search Hub\" above to query Hugging Face Hub online for latest GGUF models."
                                )
                            }
                        } else {
                            items(filteredCurated, key = { it.id }) { model ->
                                HubModelCard(
                                    model = model,
                                    onOpenRepo = { uriHandler.openUri(model.repoUrl) },
                                    onInspectClick = { onInspectModelFiles(model, false) }
                                )
                            }
                        }
                    }

                    HubModelTab.HUB_RESULTS -> {
                        when (val state = hubSearchState) {
                            is HubSearchUiState.Idle -> {
                                item(key = "hub_idle") {
                                    EmptyHubHint(
                                        title = "Search Official Hugging Face Models",
                                        subtitle = "Enter a model name (e.g. Qwen3.5, Gemma 3, Phi-4, Llama 3.2) and tap Search Hub to fetch downloadable GGUF repositories."
                                    )
                                }
                            }
                            is HubSearchUiState.Loading -> {
                                item(key = "hub_loading") {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(vertical = 32.dp),
                                        horizontalArrangement = Arrangement.Center,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        CircularProgressIndicator(
                                            color = semantic.emerald,
                                            strokeWidth = 2.dp,
                                            modifier = Modifier.size(18.dp)
                                        )
                                        Spacer(modifier = Modifier.width(10.dp))
                                        Text(
                                            text = "Querying huggingface.co/api/models...",
                                            style = QuantTextStyles.LabelMd,
                                            color = colors.onSurfaceVariant
                                        )
                                    }
                                }
                            }
                            is HubSearchUiState.Error -> {
                                item(key = "hub_error") {
                                    Surface(
                                        modifier = Modifier.fillMaxWidth(),
                                        shape = RoundedCornerShape(20.dp),
                                        color = colors.surfaceContainerLow
                                    ) {
                                        Column(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .border(1.dp, semantic.rose.copy(alpha = 0.55f), RoundedCornerShape(20.dp))
                                                .padding(16.dp),
                                            verticalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            Text(
                                                text = "Hub Search Unavailable",
                                                style = QuantTextStyles.HeadlineMd,
                                                color = semantic.rose
                                            )
                                            Text(
                                                text = state.message,
                                                style = QuantTextStyles.BodySm,
                                                color = colors.onSurfaceVariant
                                            )
                                            Text(
                                                text = "Retry Search",
                                                style = QuantTextStyles.LabelMd.copy(fontWeight = FontWeight.SemiBold),
                                                color = semantic.emerald,
                                                modifier = Modifier
                                                    .clickable(onClick = onSearchHubClick)
                                                    .padding(vertical = 4.dp)
                                            )
                                        }
                                    }
                                }
                            }
                            is HubSearchUiState.Success -> {
                                if (state.items.isEmpty()) {
                                    item(key = "hub_empty_results") {
                                        EmptyHubHint(
                                            title = "No GGUF models found for \"${state.query}\"",
                                            subtitle = "Try a shorter keyword such as Qwen3, Gemma, Phi-4, or DeepSeek."
                                        )
                                    }
                                } else {
                                    items(state.items, key = { it.id }) { item ->
                                        HubModelCard(
                                            model = item,
                                            onOpenRepo = { uriHandler.openUri(item.repoUrl) },
                                            onInspectClick = { onInspectModelFiles(item, false) }
                                        )
                                    }
                                }
                            }
                        }
                    }

                    HubModelTab.DOWNLOADED -> {
                        item(key = "import_local_gguf") {
                            OutlinedButton(
                                onClick = { openDocumentLauncher.launch(arrayOf("*/*")) },
                                enabled = !isImportingLocalFile,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(48.dp)
                                    .testTag("import_local_gguf_button"),
                                shape = RoundedCornerShape(16.dp)
                            ) {
                                if (isImportingLocalFile) {
                                    CircularProgressIndicator(
                                        color = semantic.emerald,
                                        strokeWidth = 2.dp,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = "Importing .gguf into app storage...",
                                        style = QuantTextStyles.LabelMd,
                                        color = semantic.emerald
                                    )
                                } else {
                                    Icon(
                                        imageVector = Icons.Filled.FolderOpen,
                                        contentDescription = null,
                                        tint = semantic.emerald,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = "Import Local .gguf File from Device",
                                        style = QuantTextStyles.LabelMd.copy(fontWeight = FontWeight.SemiBold),
                                        color = semantic.emerald
                                    )
                                }
                            }
                        }

                        if (storageSnapshot != null || mmapLifecycle != null) {
                            item(key = "storage_mmap_lifecycle_card") {
                                DeviceStorageAndMmapCard(
                                    storageSnapshot = storageSnapshot,
                                    mmapLifecycle = mmapLifecycle
                                )
                            }
                        }

                        if (localWeightFiles.isEmpty()) {
                            item(key = "downloaded_empty") {
                                EmptyHubHint(
                                    title = "No Local GGUF Weights Yet",
                                    subtitle = "Download a model from Curated (${curatedModels.size}) / Hub Results, or import a .gguf file already on your device."
                                )
                            }
                        } else {
                            items(localWeightFiles, key = { it.diskFileName }) { file ->
                                val isLoaded = (runtimeState as? LocalRuntimeState.Ready)?.file?.diskFileName == file.diskFileName
                                val isLoading = (runtimeState as? LocalRuntimeState.Loading)?.file?.diskFileName == file.diskFileName
                                LocalWeightCard(
                                    file = file,
                                    isLoaded = isLoaded,
                                    isLoading = isLoading,
                                    npuCapabilities = npuCapabilities,
                                    npuCompatibilityReport = if (isLoaded) npuCompatibilityReport else null,
                                    onLoad = { onLoadLocalModel(file) },
                                    onUnload = onUnloadLocalModel,
                                    onOpenChat = onOpenChatWithModel,
                                    onResume = { onResumeLocalPartial(file) },
                                    onVerify = { onVerifyLocalFile(file) },
                                    onDelete = { onDeleteLocalFile(file) }
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (fileInspectionState !is FileInspectionUiState.Closed) {
        FileInspectionBottomSheet(
            fileInspectionState = fileInspectionState,
            storageSnapshot = storageSnapshot,
            onCloseFileInspection = onCloseFileInspection,
            onOpenTokenDialog = { showTokenDialog = true },
            onUseOpenMirror = { model -> onInspectModelFiles(model, true) },
            onSelectArtifactToDownload = onSelectArtifactToDownload
        )
    }

    if (showTokenDialog) {
        HfTokenDialog(
            currentToken = hfAuthState.token,
            onDismiss = { showTokenDialog = false },
            onSave = { newToken ->
                showTokenDialog = false
                onSaveHfToken(newToken)
            }
        )
    }

    if (pendingDeleteConfirmation != null) {
        ActiveMmapDeleteConfirmDialog(
            file = pendingDeleteConfirmation,
            onDismiss = onDismissDeleteConfirmation,
            onConfirmUnloadAndDelete = { onConfirmUnloadAndDelete(pendingDeleteConfirmation) }
        )
    }
}
