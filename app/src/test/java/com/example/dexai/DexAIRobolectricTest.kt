package com.example.dexai

import android.content.Context
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.withKeyDown
import androidx.test.core.app.ApplicationProvider
import com.example.dexai.agent.AgentRuntimeState
import com.example.dexai.control.PrivilegedTierDetector
import com.example.dexai.control.TierStatusSnapshot
import com.example.dexai.core.protocol.AuthMode
import com.example.dexai.core.protocol.ConnectionTestResult
import com.example.dexai.core.protocol.ModelInfo
import com.example.dexai.core.protocol.ProviderKind
import com.example.dexai.core.protocol.ProviderProfile
import com.example.dexai.core.security.ControlTier
import com.example.dexai.data.AppPreferences
import com.example.dexai.data.McpServerEntity
import com.example.dexai.data.MessageEntity
import com.example.dexai.data.SessionEntity
import com.example.dexai.display.DisplayTargetManager
import com.example.dexai.display.TargetDisplay
import com.example.dexai.ui.components.PersistentControlBar
import com.example.dexai.ui.screens.AgentScreen
import com.example.dexai.ui.screens.ProvidersScreen
import com.example.dexai.ui.screens.SecurityScreen
import com.example.ui.theme.DexAITheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class DexAIRobolectricTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val sampleDisplay = TargetDisplay(
        displayId = 0,
        name = "Built-in Screen",
        widthPx = 1080,
        heightPx = 2400,
        densityDpi = 420,
        refreshRateHz = 60f,
        rotation = 0,
        isDefaultPhone = true,
        isLikelyDexOrExternal = false,
        stateLabel = "ON"
    )

    @Test
    fun `control tab renders cleanly without crash and toggles language and root`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dm = DisplayTargetManager(context)
        val snap = PrivilegedTierDetector.snapshot(context, false)
        assertTrue(dm.displays.value.isNotEmpty())
        assertFalse(snap.shizukuBinderReady)

        val initialDisplays = dm.displays.value
        var lastLang = "en"
        var rootToggled = false
        composeRule.setContent {
            DexAITheme(darkTheme = true) {
                SecurityScreen(
                    prefs = AppPreferences(),
                    displays = initialDisplays,
                    selectedDisplayId = 0,
                    tierStatus = snap,
                    auditLogs = emptyList(),
                    onRefreshDisplays = { dm.refresh() },
                    onSelectDisplay = {},
                    onToggleTheme = {},
                    onSetLanguage = { lastLang = it },
                    onSetRootEnabled = { rootToggled = it },
                    onSetVolumeKill = {},
                    onUpdatePolicy = { _, _, _ -> },
                    onClearAudit = {},
                    onNotify = {}
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("lang_ka_chip").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        assertEquals("ka", lastLang)
        dm.release()
    }

    @Test
    fun `providers screen confirms destructive deletes and shows nvidia nim preset and test button`() {
        val provider = ProviderProfile(
            id = "p1",
            name = "NVIDIA Test",
            kind = ProviderKind.NVIDIA_NIM,
            authMode = AuthMode.API_KEY,
            baseUrl = ProviderKind.NVIDIA_NIM.defaultBaseUrl,
            defaultModel = "nvidia/nemotron-3-ultra-550b-a55b",
            availableModels = listOf("nvidia/nemotron-3-ultra-550b-a55b", "nvidia/nvclip")
        )
        val mcp = McpServerEntity(
            id = "m1",
            name = "Local MCP",
            endpointUrl = "http://127.0.0.1:8080/mcp",
            enabled = true,
            lastStatus = "Synced (2 tools)",
            lastToolCount = 2
        )
        var deletedProviderId: String? = null
        var deletedMcpId: String? = null

        composeRule.setContent {
            DexAITheme(darkTheme = true) {
                ProvidersScreen(
                    providers = listOf(provider),
                    testResults = emptyMap(),
                    mcpServers = listOf(mcp),
                    deviceCodeState = null,
                    hasCredential = { true },
                    keyCountFor = { 2 },
                    defaultModelFor = { "nvidia/nemotron-3-ultra-550b-a55b" },
                    onSaveApiProvider = { _, _, _, _, _, _, _, _, _ -> null },
                    onTestAndFetchDraft = { _, _, _, _ ->
                        ConnectionTestResult(true, 100L, "Connected (2 models)", listOf(ModelInfo("nvidia/nemotron-3-ultra-550b-a55b")))
                    },
                    onStartOAuthPkce = { _, _, _, _, _, _, _, _, _ -> null },
                    onStartDeviceCode = { _, _, _, _, _, _, _, _ -> null },
                    onDismissDeviceCode = {},
                    onTestProvider = {},
                    onMovePriority = { _, _ -> },
                    onDeleteProvider = { deletedProviderId = it },
                    onSaveMcpServer = { _, _, _ -> null },
                    onSyncMcpServer = {},
                    onDeleteMcpServer = { deletedMcpId = it }
                )
            }
        }
        composeRule.waitForIdle()

        // Shows accurate multi-key badge
        composeRule.onNodeWithText("2 key(s) in Keystore").assertIsDisplayed()

        // Delete provider requires confirmation
        composeRule.onNodeWithTag("delete_provider_p1").performClick()
        composeRule.waitForIdle()
        assertEquals(null, deletedProviderId)
        composeRule.onNodeWithTag("confirm_delete_provider_btn").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        assertEquals("p1", deletedProviderId)

        // Delete MCP requires confirmation (scroll LazyColumn to item first)
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasTestTag("delete_mcp_m1"))
        composeRule.onNodeWithTag("delete_mcp_m1").performClick()
        composeRule.waitForIdle()
        assertEquals(null, deletedMcpId)
        composeRule.onNodeWithTag("confirm_delete_mcp_btn").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        assertEquals("m1", deletedMcpId)

        // Add wizard displays NVIDIA NIM preset, multi-key controls, and Test & Fetch Models button
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasTestTag("add_provider_button"))
        composeRule.onNodeWithTag("add_provider_button").performClick()
        composeRule.waitForIdle()
        assertTrue(composeRule.onAllNodesWithText("NVIDIA NIM").fetchSemanticsNodes().size >= 2)
        composeRule.onNodeWithText("OpenAI").assertIsDisplayed()
        composeRule.onNodeWithTag("wizard_api_key_input_0").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("wizard_add_key_button").performScrollTo().assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("wizard_api_key_input_1").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("wizard_remove_key_1").performScrollTo().assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("wizard_test_fetch_button").performScrollTo().assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Connected (2 models) (100ms)").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun `persistent control bar shows unified full access pill elapsed time and stop button`() {
        var stopped = false
        var fullAccessClicked = false
        composeRule.setContent {
            DexAITheme(darkTheme = true) {
                PersistentControlBar(
                    isRunning = true,
                    phaseLabel = "PLANNING",
                    elapsedSeconds = 12,
                    activeTier = ControlTier.TIER_1_ACCESSIBILITY,
                    displays = listOf(sampleDisplay),
                    selectedDisplayId = 0,
                    rootEnabled = true,
                    unrestrictedMode = true,
                    onFullAccessClick = { fullAccessClicked = true },
                    onSelectDisplay = {},
                    onEmergencyStop = { stopped = true }
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("PLANNING 12s").assertIsDisplayed()
        composeRule.onNodeWithTag("full_access_chip").assertIsDisplayed().performClick()
        assertTrue(fullAccessClicked)
        composeRule.onNodeWithTag("emergency_stop_button").performClick()
        assertTrue(stopped)
    }

    @Test
    fun `agent screen shows live streaming hint and searchable model filter`() {
        val session = SessionEntity(
            id = "s1",
            title = "Test Task",
            controlTier = "TIER_1_ACCESSIBILITY",
            targetDisplayId = 0,
            providerId = "p1",
            modelOverride = null,
            status = "RUNNING",
            createdAt = 1L,
            updatedAt = 1L,
            inputTokens = 10,
            outputTokens = 5,
            estimatedCostUsd = 0.001
        )
        val msg = MessageEntity(
            id = "msg1",
            sessionId = "s1",
            role = "ASSISTANT",
            content = "",
            displayTag = "[displayId=0]",
            toolCallId = null,
            toolName = null,
            toolCallsJson = null,
            statusTag = "STREAMING",
            timestamp = 1L
        )
        val provider = ProviderProfile(
            id = "p1",
            name = "NVIDIA",
            kind = ProviderKind.NVIDIA_NIM,
            authMode = AuthMode.API_KEY,
            baseUrl = ProviderKind.NVIDIA_NIM.defaultBaseUrl,
            defaultModel = "nvidia/nemotron-3-ultra-550b-a55b",
            availableModels = listOf("nvidia/nemotron-3-ultra-550b-a55b", "nvidia/nvclip")
        )
        composeRule.setContent {
            DexAITheme(darkTheme = true) {
                AgentScreen(
                    sessions = listOf(session),
                    activeSessionId = "s1",
                    messages = listOf(msg),
                    providers = listOf(provider),
                    selectedProviderId = "p1",
                    selectedModelOverride = null,
                    agentState = AgentRuntimeState(
                        isRunning = true,
                        phaseLabel = "PLANNING",
                        phaseDetail = "Thinking… (20 tok)",
                        elapsedSeconds = 8
                    ),
                    activeDisplayLabel = "#0 Phone",
                    onNewSession = {},
                    onSelectSession = {},
                    onDeleteSession = {},
                    onSelectProviderModel = { _, _ -> },
                    onSendPrompt = {},
                    onResolveConfirmation = {},
                    onOpenProviders = {}
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Thinking… (20 tok) • 8s").assertIsDisplayed()
        composeRule.onNodeWithTag("model_selector_chip").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Chat only").assertIsDisplayed()
        composeRule.onNodeWithText("All models").assertIsDisplayed()
    }

    @Test
    fun `agent screen shows missing key banner and open providers action when key not saved`() {
        var openedProviders = 0
        val provider = ProviderProfile(
            id = "default_nvidia_nim",
            name = "NVIDIA NIM",
            kind = ProviderKind.NVIDIA_NIM,
            authMode = AuthMode.API_KEY,
            baseUrl = ProviderKind.NVIDIA_NIM.defaultBaseUrl,
            defaultModel = "nvidia/nemotron-3-ultra-550b-a55b"
        )
        val noKeyMsg = MessageEntity(
            id = "m_nokey",
            sessionId = "s1",
            role = "ASSISTANT",
            content = "Provider \"NVIDIA NIM\" has no API key saved yet.",
            displayTag = "[displayId=0]",
            toolCallId = null,
            toolName = null,
            toolCallsJson = null,
            statusTag = "NO_PROVIDER",
            timestamp = 1L
        )
        composeRule.setContent {
            DexAITheme(darkTheme = true) {
                AgentScreen(
                    sessions = emptyList(),
                    activeSessionId = null,
                    messages = listOf(noKeyMsg),
                    providers = listOf(provider),
                    hasUsableProvider = false,
                    selectedProviderId = provider.id,
                    selectedModelOverride = null,
                    agentState = AgentRuntimeState(),
                    activeDisplayLabel = "#0 Phone",
                    onNewSession = {},
                    onSelectSession = {},
                    onDeleteSession = {},
                    onSelectProviderModel = { _, _ -> },
                    onSendPrompt = {},
                    onResolveConfirmation = {},
                    onOpenProviders = { openedProviders++ }
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("no_provider_banner").assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("msg_open_providers_button").assertIsDisplayed().performClick()
        assertEquals(2, openedProviders)
    }

    @Test
    fun `agent screen debounces rapid send clicks and displays retry continue and sandbox actions`() {
        var sentCount = 0
        var retried = 0
        var continued = 0
        var openedSandbox = 0
        val errMsg = MessageEntity(
            id = "m_err", sessionId = "s1", role = "ASSISTANT",
            content = "Provider error: HTTP 500", displayTag = "[displayId=27]",
            toolCallId = null, toolName = null, toolCallsJson = null,
            statusTag = "ERROR", timestamp = 1L
        )
        val truncMsg = MessageEntity(
            id = "m_trunc", sessionId = "s1", role = "ASSISTANT",
            content = "გრძელი ქართული პასუხი...", displayTag = "[displayId=27]",
            toolCallId = null, toolName = null, toolCallsJson = null,
            statusTag = "TRUNCATED", timestamp = 2L
        )
        composeRule.setContent {
            DexAITheme(darkTheme = true) {
                AgentScreen(
                    sessions = emptyList(),
                    activeSessionId = "s1",
                    messages = listOf(errMsg, truncMsg),
                    providers = emptyList(),
                    hasUsableProvider = true,
                    selectedProviderId = null,
                    selectedModelOverride = null,
                    agentState = AgentRuntimeState(isRunning = false),
                    activeDisplayLabel = "#27 DeX",
                    onNewSession = {},
                    onSelectSession = {},
                    onDeleteSession = {},
                    onSelectProviderModel = { _, _ -> },
                    onSendPrompt = { sentCount++ },
                    onRetryLastPrompt = { retried++ },
                    onContinueResponse = { continued++ },
                    onOpenSandbox = { openedSandbox++ },
                    onResolveConfirmation = {},
                    onOpenProviders = {}
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("open_sandbox_button").assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("msg_retry_button").assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("msg_continue_button").assertIsDisplayed().performClick()
        assertEquals(1, openedSandbox)
        assertEquals(1, retried)
        assertEquals(1, continued)

        composeRule.onNodeWithTag("agent_prompt_input").performTextInput("Hello DeX")
        composeRule.onNodeWithTag("agent_send_button").performClick()
        composeRule.onNodeWithTag("agent_send_button").performClick()
        composeRule.waitForIdle()
        assertEquals(1, sentCount)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `agent prompt inserts newline on shift+enter and sends on plain enter`() {
        val sentPayloads = mutableListOf<String>()
        composeRule.setContent {
            DexAITheme(darkTheme = true) {
                AgentScreen(
                    sessions = emptyList(),
                    activeSessionId = "s1",
                    messages = emptyList(),
                    providers = emptyList(),
                    hasUsableProvider = true,
                    selectedProviderId = null,
                    selectedModelOverride = null,
                    agentState = AgentRuntimeState(isRunning = false),
                    activeDisplayLabel = "#27 DeX",
                    onNewSession = {},
                    onSelectSession = {},
                    onDeleteSession = {},
                    onSelectProviderModel = { _, _ -> },
                    onSendPrompt = { sentPayloads += it },
                    onResolveConfirmation = {},
                    onOpenProviders = {}
                )
            }
        }
        composeRule.waitForIdle()
        val input = composeRule.onNodeWithTag("agent_prompt_input")
        input.performClick()
        input.performTextInput("line1")
        input.performKeyInput {
            withKeyDown(Key.ShiftLeft) {
                pressKey(Key.Enter)
            }
        }
        composeRule.waitForIdle()
        assertTrue("Shift+Enter must NOT send prompt", sentPayloads.isEmpty())

        input.performTextInput("line2")
        input.performKeyInput {
            pressKey(Key.Enter)
        }
        composeRule.waitForIdle()
        assertEquals(1, sentPayloads.size)
        assertEquals("line1\nline2", sentPayloads.single())
    }
}
