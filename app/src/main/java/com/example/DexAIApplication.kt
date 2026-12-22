package com.example

import android.app.Application
import com.example.dexai.agent.AgentEngine
import com.example.dexai.agent.AgentForegroundService
import com.example.dexai.agent.DexAIKillTileService
import com.example.dexai.control.DexAIAccessibilityService
import com.example.dexai.control.ToolRegistry
import com.example.dexai.core.protocol.McpClient
import com.example.dexai.core.protocol.OAuthEngine
import com.example.dexai.core.security.KeystoreVault
import com.example.dexai.data.DexAIDatabase
import com.example.dexai.data.DexAIRepository
import com.example.dexai.data.SettingsStore
import com.example.dexai.diagnostics.DiagnosticsLogger
import com.example.dexai.display.DisplayTargetManager
import com.example.dexai.selfdev.BuildBridgeClient
import com.example.dexai.selfdev.EvolutionManager
import com.example.dexai.selfdev.SelfUpdateManager
import com.example.dexai.selfdev.WebResearchTools
import com.example.dexai.terminal.TerminalSessionManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

class DexAIApplication : Application() {

    lateinit var vault: KeystoreVault
        private set
    lateinit var database: DexAIDatabase
        private set
    lateinit var repository: DexAIRepository
        private set
    lateinit var settingsStore: SettingsStore
        private set
    lateinit var displayManager: DisplayTargetManager
        private set
    lateinit var workspaceRoot: File
        private set
    lateinit var terminalManager: TerminalSessionManager
        private set
    lateinit var mcpClient: McpClient
        private set
    lateinit var oauthEngine: OAuthEngine
        private set
    lateinit var diagnostics: DiagnosticsLogger
        private set
    lateinit var buildBridgeClient: BuildBridgeClient
        private set
    lateinit var selfUpdateManager: SelfUpdateManager
        private set
    lateinit var webResearchTools: WebResearchTools
        private set
    lateinit var evolutionManager: EvolutionManager
        private set
    lateinit var toolRegistry: ToolRegistry
        private set
    lateinit var agentEngine: AgentEngine
        private set

    @Volatile
    var volumeKillSwitchEnabled: Boolean = true

    @Volatile
    var latestBuildBridgeUrl: String = BuildBridgeClient.DEFAULT_URL

    @Volatile
    var forceVisionProviderIds: Set<String> = emptySet()

    private val _pendingOAuthCallback = MutableStateFlow<Pair<String?, String?>?>(null)
    val pendingOAuthCallback: StateFlow<Pair<String?, String?>?> = _pendingOAuthCallback.asStateFlow()

    fun emitOAuthCallback(code: String?, state: String?) {
        _pendingOAuthCallback.value = code to state
    }

    fun consumeOAuthCallback() {
        _pendingOAuthCallback.value = null
    }

    override fun onCreate() {
        super.onCreate()
        vault = KeystoreVault(this)
        database = DexAIDatabase.getInstance(this)
        repository = DexAIRepository(database, vault)
        settingsStore = SettingsStore(this)
        displayManager = DisplayTargetManager(this)
        workspaceRoot = File(filesDir, "workspace").apply { mkdirs() }
        terminalManager = TerminalSessionManager(workspaceRoot)
        mcpClient = McpClient()
        oauthEngine = OAuthEngine()
        diagnostics = DiagnosticsLogger(File(filesDir, "diagnostics")).also { it.installCrashHandler() }
        buildBridgeClient = BuildBridgeClient()
        selfUpdateManager = SelfUpdateManager(this)
        webResearchTools = WebResearchTools()
        evolutionManager = EvolutionManager(File(filesDir, "evolution"))
        toolRegistry = ToolRegistry(
            context = this,
            displayManager = displayManager,
            workspaceRoot = workspaceRoot,
            mcpClient = mcpClient,
            diagnostics = diagnostics,
            buildBridge = buildBridgeClient,
            buildBridgeConfigProvider = { latestBuildBridgeUrl to vault.getSecret(BUILD_BRIDGE_TOKEN_SLOT) },
            selfUpdate = selfUpdateManager,
            webResearch = webResearchTools
        )
        agentEngine = AgentEngine(
            context = this,
            repository = repository,
            displayManager = displayManager,
            toolRegistry = toolRegistry,
            diagnostics = diagnostics,
            forceVisionProviderIdsProvider = { forceVisionProviderIds }
        )

        // Wire global emergency kill switches
        val killAction = { agentEngine.emergencyStop() }
        AgentForegroundService.onStopRequested = killAction
        DexAIKillTileService.onKillRequested = killAction
        DexAIKillTileService.isAgentRunningProvider = { agentEngine.state.value.isRunning }
        DexAIAccessibilityService.onKillSwitchTriggered = killAction
        DexAIAccessibilityService.volumeKillEnabledProvider = { volumeKillSwitchEnabled }
    }

    companion object {
        const val BUILD_BRIDGE_TOKEN_SLOT = "build_bridge_token"
    }
}
