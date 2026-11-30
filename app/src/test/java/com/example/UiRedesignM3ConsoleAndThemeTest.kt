package com.example

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.example.data.AppThemeMode
import com.example.data.ChatThread
import com.example.data.InferenceSettings
import com.example.data.LocalRuntimeState
import com.example.data.LocalWeightFile
import com.example.ui.components.InferenceSettingsSheet
import com.example.ui.components.QuantBottomNav
import com.example.ui.components.QuantTab
import com.example.ui.screens.ChatDetailScreen
import com.example.ui.screens.ConsoleScreen
import com.example.ui.theme.QuantChatTheme
import com.example.ui.theme.QuantDarkColorScheme
import com.example.ui.theme.QuantLightColorScheme
import com.example.ui.theme.QuantTheme
import com.quantchat.engine.core.AcceleratorBackendType
import com.quantchat.engine.core.AcceleratorPreference
import com.quantchat.engine.core.CpuScheduleMode
import com.quantchat.engine.core.EngineCapabilities
import com.quantchat.engine.core.EngineLifecycleState
import com.quantchat.engine.core.EngineVersionInfo
import com.quantchat.engine.core.ModelCapabilityRole
import com.quantchat.engine.core.ModelConfig
import com.quantchat.engine.core.ModelId
import com.quantchat.engine.core.RuntimeCapabilities
import com.quantchat.resource.OrchestratorSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class UiRedesignM3ConsoleAndThemeTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `QuantChatTheme switches polarity and high-contrast color tokens between DARK and LIGHT`() {
        var activeTheme by mutableStateOf(AppThemeMode.DARK)
        var observedBg: Color? = null
        var observedIsDark: Boolean? = null

        composeRule.setContent {
            QuantChatTheme(themeMode = activeTheme) {
                observedBg = MaterialTheme.colorScheme.background
                observedIsDark = QuantTheme.colors.isDark
            }
        }
        composeRule.waitForIdle()
        assertEquals(true, observedIsDark)
        assertEquals(QuantDarkColorScheme.background, observedBg)

        activeTheme = AppThemeMode.LIGHT
        composeRule.waitForIdle()
        assertEquals(false, observedIsDark)
        assertEquals(QuantLightColorScheme.background, observedBg)
    }

    @Test
    fun `QuantBottomNav renders 3 tabs including Console and dispatches selection`() {
        val selectedTabs = mutableListOf<QuantTab>()
        composeRule.setContent {
            QuantChatTheme {
                QuantBottomNav(
                    currentRoute = QuantTab.CHATS.route,
                    onSelectTab = { selectedTabs += it }
                )
            }
        }

        composeRule.onNodeWithTag("nav_tab_chats").assertIsDisplayed()
        composeRule.onNodeWithTag("nav_tab_models").assertIsDisplayed()
        composeRule.onNodeWithTag("nav_tab_console").assertIsDisplayed().performClick()
        assertEquals(listOf(QuantTab.CONSOLE), selectedTabs)
    }

    @Test
    fun `ConsoleScreen theme selector switches AppThemeMode`() {
        val selectedThemes = mutableListOf<AppThemeMode>()
        val snapshot = OrchestratorSnapshot(
            lifecycleState = EngineLifecycleState.Uninitialized,
            versionInfo = EngineVersionInfo("llamacpp-cpu", "llama.cpp", "0.4.0", "arm64-v8a"),
            capabilities = EngineCapabilities(
                supportedBackends = setOf(AcceleratorBackendType.CPU),
                supportsStreaming = true,
                supportsKvSession = true,
                supportsTokenize = true,
                supportsEmbedding = false,
                supportsNativeBenchmark = true,
                supportsGpuOffload = false,
                supportsNpuOffload = false
            )
        )

        composeRule.setContent {
            QuantChatTheme {
                ConsoleScreen(
                    currentSettings = InferenceSettings(themeMode = AppThemeMode.SYSTEM),
                    orchestratorSnapshot = snapshot,
                    onSelectThemeMode = { selectedThemes += it }
                )
            }
        }

        composeRule.onNodeWithTag("theme_mode_selector").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("theme_mode_dark").performClick()
        composeRule.onNodeWithTag("theme_mode_light").performClick()
        composeRule.onNodeWithTag("theme_mode_system").performClick()

        assertEquals(
            listOf(AppThemeMode.DARK, AppThemeMode.LIGHT, AppThemeMode.SYSTEM),
            selectedThemes
        )
    }

    @Test
    fun `ChatDetailScreen inline telemetry pill expands drawer and dispatches accelerator and schedule actions`() {
        val selectedAccels = mutableListOf<AcceleratorPreference>()
        val selectedModes = mutableListOf<CpuScheduleMode>()
        var autoThermalChangedTo: Boolean? = null

        val file = LocalWeightFile(
            diskFileName = "qwen3.gguf",
            displayFileName = "Qwen3-1.7B",
            repoId = "Qwen/Qwen3-1.7B-GGUF",
            sizeBytes = 1_200_000_000L,
            isPartial = false
        )
        val thread = ChatThread(
            id = "thread_ui_1",
            title = "UI Redesign Check",
            preview = "Hello",
            modelFileName = file.displayFileName,
            updatedAtMs = 1000L,
            timestampLabel = "Now"
        )
        val snapshot = OrchestratorSnapshot(
            lifecycleState = EngineLifecycleState.Ready(
                modelId = ModelId(file.diskFileName),
                contextId = 1,
                config = ModelConfig(ModelId(file.diskFileName), file.displayFileName, "/tmp/q.gguf", "file:///tmp/q.gguf", 2048)
            ),
            versionInfo = EngineVersionInfo("llamacpp-cpu", "llama.cpp", "0.4.0", "arm64-v8a"),
            capabilities = EngineCapabilities(
                supportedBackends = setOf(AcceleratorBackendType.CPU),
                supportsStreaming = true,
                supportsKvSession = true,
                supportsTokenize = true,
                supportsEmbedding = false,
                supportsNativeBenchmark = true,
                supportsGpuOffload = false,
                supportsNpuOffload = false
            ),
            runtimeCapabilities = RuntimeCapabilities(
                chat = true,
                streaming = true,
                sessionPersistence = true,
                tokenization = true,
                embeddings = false,
                benchmarking = true,
                localHttpServer = false,
                gpuOffload = false,
                npuOffload = false
            ),
            activeModelRole = ModelCapabilityRole.GENERATIVE_CHAT
        )

        composeRule.setContent {
            QuantChatTheme {
                ChatDetailScreen(
                    thread = thread,
                    messages = emptyList(),
                    streamingMessage = null,
                    runtimeState = LocalRuntimeState.Ready(file, contextId = 1, contextSize = 2048, threads = 4),
                    readyLocalFiles = listOf(file),
                    inferenceSettings = InferenceSettings(),
                    isGenerating = false,
                    orchestratorSnapshot = snapshot,
                    onBack = {},
                    onLoadLocalModel = {},
                    onUnloadLocalModel = {},
                    onClearMessages = {},
                    onOpenInferenceSettings = {},
                    onGoToModels = {},
                    onSelectScheduleMode = { selectedModes += it },
                    onToggleAutoThermal = { autoThermalChangedTo = it },
                    onSelectAcceleratorPreference = { selectedAccels += it },
                    onSendMessage = {},
                    onStopGeneration = {},
                    onCopiedMessage = {}
                )
            }
        }
        composeRule.waitForIdle()

        // Drawer hidden initially; expands on pill tap
        composeRule.onNodeWithTag("chat_telemetry_drawer").assertDoesNotExist()
        composeRule.onNodeWithTag("chat_telemetry_pill").assertIsDisplayed().performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("chat_telemetry_drawer").assertIsDisplayed()
        composeRule.onNodeWithTag("accel_menu_prefer_vulkan").performClick()
        composeRule.onNodeWithTag("schedule_menu_mode_performance").performClick()
        composeRule.onNodeWithTag("schedule_menu_auto_thermal_toggle").performClick()
        composeRule.waitForIdle()

        assertEquals(listOf(AcceleratorPreference.PREFER_VULKAN), selectedAccels)
        assertEquals(listOf(CpuScheduleMode.PERFORMANCE), selectedModes)
        assertFalse(autoThermalChangedTo ?: true)
    }

    @Test
    fun `InferenceSettingsSheet quick chat sheet renders theme controls and deep-links to Console`() {
        var openedConsole = false
        val selectedThemes = mutableListOf<AppThemeMode>()

        composeRule.setContent {
            QuantChatTheme {
                InferenceSettingsSheet(
                    currentSettings = InferenceSettings(),
                    onSelectThemeMode = { selectedThemes += it },
                    onOpenConsole = { openedConsole = true },
                    onDismiss = {},
                    onApply = {}
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("quick_chat_settings_sheet").assertIsDisplayed()
        composeRule.onNodeWithTag("quick_theme_mode_dark").performScrollTo().performClick()
        composeRule.onNodeWithTag("open_console_from_settings_button").performScrollTo().performClick()
        composeRule.waitForIdle()

        assertEquals(listOf(AppThemeMode.DARK), selectedThemes)
        assertTrue(openedConsole)
    }
}
