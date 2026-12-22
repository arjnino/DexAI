package com.example

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material.icons.rounded.Science
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.room.Room
import com.example.dexai.agent.AgentEngine
import com.example.dexai.control.ToolRegistry
import com.example.dexai.core.security.ControlTier
import com.example.dexai.data.DexAIDatabase
import com.example.dexai.data.DexAIRepository
import com.example.dexai.diagnostics.DiagnosticEvent
import com.example.dexai.ui.screens.AgentScreen
import com.example.ui.theme.DexAITheme
import com.example.ui.theme.WarningAmber
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID

/**
 * Isolated self-test Activity launched as a separate multi-window task on Samsung DeX
 * (e.g., displayId=27) or phone. Uses an in-memory Room DB, temporary workspace directory,
 * and sandbox-restricted ToolRegistry so tests never mutate main chat history or files.
 * All temporary state is automatically deleted onDestroy (with optional report export).
 */
class SandboxActivity : ComponentActivity() {

    private lateinit var sandboxDb: DexAIDatabase
    private lateinit var sandboxRepo: DexAIRepository
    private lateinit var sandboxWorkspace: File
    private lateinit var sandboxTools: ToolRegistry
    private lateinit var sandboxEngine: AgentEngine
    private lateinit var sandboxSessionId: String
    private var targetDisplayId: Int = 0
    private var windowTitle: String = "Self-Test"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val app = application as DexAIApplication
        targetDisplayId = intent.getIntExtra(EXTRA_DISPLAY_ID, app.displayManager.selectedDisplayId.value)
        windowTitle = intent.getStringExtra(EXTRA_TITLE)?.takeIf { it.isNotBlank() } ?: "Self-Test"
        val sandboxId = UUID.randomUUID().toString().take(8)
        sandboxWorkspace = File(cacheDir, "sandbox_$sandboxId").apply { mkdirs() }
        File(sandboxWorkspace, "README.md").writeText(
            "# Isolated Self-Test Sandbox ($sandboxId)\nTemporary workspace on displayId=$targetDisplayId. Deleted automatically when window closes.\n",
            Charsets.UTF_8
        )

        sandboxDb = Room.inMemoryDatabaseBuilder(applicationContext, DexAIDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        sandboxRepo = DexAIRepository(sandboxDb, app.vault)
        sandboxTools = ToolRegistry(
            context = applicationContext,
            displayManager = app.displayManager,
            workspaceRoot = sandboxWorkspace,
            mcpClient = app.mcpClient,
            diagnostics = app.diagnostics,
            isSandboxInstance = true
        )
        sandboxEngine = AgentEngine(
            context = applicationContext,
            repository = sandboxRepo,
            displayManager = app.displayManager,
            toolRegistry = sandboxTools,
            diagnostics = app.diagnostics,
            isSandboxSession = true
        )
        sandboxSessionId = "sandbox_$sandboxId"

        app.diagnostics.log(
            DiagnosticEvent(
                kind = "SANDBOX",
                sessionId = sandboxSessionId,
                resultPreview = "Opened isolated sandbox window on displayId=$targetDisplayId ($windowTitle)",
                isSandbox = true
            )
        )

        setContent {
            val prefs by app.settingsStore.preferences.collectAsStateWithLifecycle(initialValue = com.example.dexai.data.AppPreferences())
            val providers by app.repository.providers.collectAsStateWithLifecycle(initialValue = emptyList())
            val agentState by sandboxEngine.state.collectAsStateWithLifecycle()
            val messages by sandboxRepo.observeMessages(sandboxSessionId).collectAsStateWithLifecycle(initialValue = emptyList())
            val sessions by sandboxRepo.sessions.collectAsStateWithLifecycle(initialValue = emptyList())
            var selectedProviderId by remember { mutableStateOf<String?>(null) }
            var selectedModelOverride by remember { mutableStateOf<String?>(null) }
            val scope = rememberCoroutineScope()
            val snackbarHostState = remember { SnackbarHostState() }

            LaunchedEffect(Unit) {
                // Mirror enabled provider metadata into isolated in-memory DB without duplicating credentials
                val mainProviders = app.repository.getProvidersOnce()
                mainProviders.forEach { p ->
                    sandboxDb.providerDao().upsert(
                        com.example.dexai.data.ProviderEntity(
                            id = p.id,
                            name = p.name,
                            kind = p.kind.name,
                            authMode = p.authMode.name,
                            baseUrl = p.baseUrl,
                            defaultModel = p.defaultModel,
                            availableModelsJson = kotlinx.serialization.json.Json.encodeToString(
                                kotlinx.serialization.builtins.ListSerializer(kotlinx.serialization.serializer<String>()),
                                p.availableModels
                            ),
                            enabled = p.enabled,
                            fallbackPriority = p.fallbackPriority,
                            oauthClientId = p.oauthClientId,
                            oauthAuthEndpoint = p.oauthAuthEndpoint,
                            oauthTokenEndpoint = p.oauthTokenEndpoint,
                            oauthDeviceEndpoint = p.oauthDeviceEndpoint,
                            oauthScopes = p.oauthScopes
                        )
                    )
                }
                sandboxDb.sessionDao().upsert(
                    com.example.dexai.data.SessionEntity(
                        id = sandboxSessionId,
                        title = "Sandbox: $windowTitle",
                        controlTier = ControlTier.TIER_1_ACCESSIBILITY.name,
                        targetDisplayId = targetDisplayId,
                        status = "IDLE"
                    )
                )
            }

            DexAITheme(darkTheme = prefs.darkTheme) {
                Scaffold(
                    containerColor = MaterialTheme.colorScheme.background,
                    contentWindowInsets = WindowInsets.systemBars.union(WindowInsets.displayCutout),
                    snackbarHost = { SnackbarHost(snackbarHostState) }
                ) { innerPadding ->
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(innerPadding)
                            .imePadding()
                    ) {
                        Surface(
                            color = WarningAmber.copy(alpha = 0.16f),
                            border = BorderStroke(1.dp, WarningAmber.copy(alpha = 0.6f)),
                            shape = RoundedCornerShape(0.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Icon(Icons.Rounded.Science, contentDescription = null, tint = WarningAmber, modifier = Modifier.size(18.dp))
                                    Column {
                                        Text(
                                            text = "SANDBOX • $windowTitle",
                                            style = MaterialTheme.typography.titleMedium,
                                            color = WarningAmber
                                        )
                                        Text(
                                            text = "displayId=$targetDisplayId • ${sandboxWorkspace.name} • auto-cleans on close",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                                OutlinedButton(
                                    onClick = {
                                        scope.launch {
                                            val lines = messages.map { "[${it.role}/${it.statusTag}] ${it.content}" }
                                            val file = app.diagnostics.saveSandboxReport(sandboxSessionId, targetDisplayId, lines)
                                            snackbarHostState.showSnackbar("Saved: ${file.name}")
                                        }
                                    },
                                    modifier = Modifier.testTag("sandbox_save_report_button")
                                ) {
                                    Icon(Icons.Rounded.Save, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Text("Report")
                                }
                                IconButton(
                                    onClick = { finish() },
                                    modifier = Modifier.testTag("sandbox_close_button")
                                ) {
                                    Icon(Icons.Rounded.Close, contentDescription = "Close sandbox")
                                }
                            }
                        }

                        AgentScreen(
                            sessions = sessions,
                            activeSessionId = sandboxSessionId,
                            messages = messages,
                            providers = providers,
                            hasUsableProvider = providers.any { it.enabled && app.repository.hasProviderCredential(it) },
                            selectedProviderId = selectedProviderId,
                            selectedModelOverride = selectedModelOverride,
                            agentState = agentState,
                            activeDisplayLabel = "Sandbox #$targetDisplayId",
                            isSandboxWindow = true,
                            onNewSession = {},
                            onSelectSession = {},
                            onDeleteSession = {},
                            onSelectProviderModel = { pid, m ->
                                selectedProviderId = pid
                                selectedModelOverride = m
                            },
                            onSendPrompt = { prompt ->
                                sandboxEngine.runTask(
                                    sessionId = sandboxSessionId,
                                    userPrompt = prompt,
                                    tier = ControlTier.TIER_1_ACCESSIBILITY,
                                    displayId = targetDisplayId,
                                    preferredProviderId = selectedProviderId,
                                    modelOverride = selectedModelOverride,
                                    policyMatrix = prefs.policyMatrix,
                                    rootEnabledByUser = false
                                )
                            },
                            onRetryLastPrompt = {
                                scope.launch {
                                    val lastUser = sandboxRepo.getMessages(sandboxSessionId).lastOrNull { it.role == "USER" }?.content
                                    if (!lastUser.isNullOrBlank()) {
                                        sandboxEngine.runTask(
                                            sessionId = sandboxSessionId,
                                            userPrompt = lastUser,
                                            tier = ControlTier.TIER_1_ACCESSIBILITY,
                                            displayId = targetDisplayId,
                                            preferredProviderId = selectedProviderId,
                                            modelOverride = selectedModelOverride,
                                            policyMatrix = prefs.policyMatrix,
                                            rootEnabledByUser = false,
                                            recordUserMessage = false
                                        )
                                    }
                                }
                            },
                            onContinueResponse = {
                                sandboxEngine.runTask(
                                    sessionId = sandboxSessionId,
                                    userPrompt = "Continue strictly from where your previous response stopped, without repeating previous text.",
                                    tier = ControlTier.TIER_1_ACCESSIBILITY,
                                    displayId = targetDisplayId,
                                    preferredProviderId = selectedProviderId,
                                    modelOverride = selectedModelOverride,
                                    policyMatrix = prefs.policyMatrix,
                                    rootEnabledByUser = false
                                )
                            },
                            onResolveConfirmation = sandboxEngine::resolveConfirmation,
                            onOpenProviders = { finish() },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        runCatching { sandboxEngine.emergencyStop() }
        runCatching { sandboxDb.close() }
        runCatching { sandboxWorkspace.deleteRecursively() }
        runCatching {
            (application as DexAIApplication).diagnostics.log(
                DiagnosticEvent(
                    kind = "SANDBOX",
                    sessionId = sandboxSessionId,
                    resultPreview = "Closed sandbox window; temp workspace deleted",
                    isSandbox = true
                )
            )
        }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_DISPLAY_ID = "extra_sandbox_display_id"
        const val EXTRA_TITLE = "extra_sandbox_title"
    }
}
