package com.example.dexai.ui

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.browser.customtabs.CustomTabsIntent
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.BuildConfig
import com.example.DexAIApplication
import com.example.dexai.agent.AgentRuntimeState
import com.example.dexai.control.McpToolBinding
import com.example.dexai.control.PrivilegedTierDetector
import com.example.dexai.control.TierStatusSnapshot
import com.example.dexai.core.protocol.AuthMode
import com.example.dexai.core.protocol.ConnectionTestResult
import com.example.dexai.core.protocol.DeviceCodeResponse
import com.example.dexai.core.protocol.McpServerConfig
import com.example.dexai.core.protocol.ModelInfo
import com.example.dexai.core.protocol.ProviderKind
import com.example.dexai.core.protocol.ProviderProfile
import com.example.dexai.core.protocol.createLlmClient
import com.example.dexai.core.security.ControlTier
import com.example.dexai.core.security.OAuthPkce
import com.example.dexai.core.security.PkceSession
import com.example.dexai.core.security.PolicyAction
import com.example.dexai.core.security.RiskCategory
import com.example.dexai.core.security.UrlPolicyValidator
import com.example.dexai.core.security.UrlValidationResult
import com.example.dexai.data.AppPreferences
import com.example.dexai.data.AuditLogEntity
import com.example.dexai.data.McpServerEntity
import com.example.dexai.data.MessageEntity
import com.example.dexai.data.SessionEntity
import com.example.dexai.display.TargetDisplay
import com.example.dexai.selfdev.ApkBackupMeta
import com.example.dexai.selfdev.AutoAuditSummary
import com.example.dexai.selfdev.BuildBridgeClient
import com.example.dexai.selfdev.BuildBridgeState
import com.example.dexai.selfdev.EvolutionProposal
import com.example.dexai.selfdev.ProposalStatus
import com.example.dexai.selfdev.WebSearchResult
import com.example.dexai.terminal.TerminalTabState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

enum class DexTab { AGENT, TERMINAL, PROVIDERS, EVOLUTION, SECURITY }

data class PendingOAuthFlow(
    val profile: ProviderProfile,
    val pkce: PkceSession,
    val redirectUri: String = "dexai://oauth/callback"
)

@OptIn(ExperimentalCoroutinesApi::class)
class DexAIViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as DexAIApplication
    val repo = app.repository
    val settings = app.settingsStore
    val displayManager = app.displayManager
    val terminalManager = app.terminalManager
    val agentEngine = app.agentEngine
    val toolRegistry = app.toolRegistry
    val diagnostics = app.diagnostics
    val diagnosticEvents = diagnostics.recentEvents
    val buildBridge = app.buildBridgeClient
    val selfUpdate = app.selfUpdateManager
    val evolution = app.evolutionManager
    val webResearch = app.webResearchTools
    val buildBridgeState: StateFlow<BuildBridgeState> = buildBridge.state
    val evolutionProposals: StateFlow<List<EvolutionProposal>> = evolution.proposals
    val auditSummary: StateFlow<AutoAuditSummary> = evolution.auditSummary

    private val _researchResults = MutableStateFlow<List<WebSearchResult>>(emptyList())
    val researchResults: StateFlow<List<WebSearchResult>> = _researchResults.asStateFlow()

    private val _isResearching = MutableStateFlow(false)
    val isResearching: StateFlow<Boolean> = _isResearching.asStateFlow()

    private val viewJson = Json { ignoreUnknownKeys = true; isLenient = true }

    private val _backupMeta = MutableStateFlow<ApkBackupMeta?>(selfUpdate.getCurrentBackupMeta())
    val backupMeta: StateFlow<ApkBackupMeta?> = _backupMeta.asStateFlow()

    private val _canInstallPackages = MutableStateFlow(selfUpdate.canRequestPackageInstalls())
    val canInstallPackages: StateFlow<Boolean> = _canInstallPackages.asStateFlow()

    private val _hasBuildBridgeToken = MutableStateFlow(app.vault.hasSecret(DexAIApplication.BUILD_BRIDGE_TOKEN_SLOT))
    val hasBuildBridgeToken: StateFlow<Boolean> = _hasBuildBridgeToken.asStateFlow()

    private val isDispatchingPrompt = AtomicBoolean(false)
    @Volatile private var lastDispatchedText: String = ""
    @Volatile private var lastDispatchedAtMs: Long = 0L

    private val _selectedTab = MutableStateFlow(DexTab.AGENT)
    val selectedTab: StateFlow<DexTab> = _selectedTab.asStateFlow()

    val prefs: StateFlow<AppPreferences> = settings.preferences.stateIn(
        viewModelScope, SharingStarted.Eagerly, AppPreferences()
    )

    val displays: StateFlow<List<TargetDisplay>> = displayManager.displays
    val selectedDisplayId: StateFlow<Int> = displayManager.selectedDisplayId

    val providers: StateFlow<List<ProviderProfile>> = repo.providers.stateIn(
        viewModelScope, SharingStarted.Eagerly, emptyList()
    )

    val sessions: StateFlow<List<SessionEntity>> = repo.sessions.stateIn(
        viewModelScope, SharingStarted.Eagerly, emptyList()
    )

    val auditLogs: StateFlow<List<AuditLogEntity>> = repo.auditLogs.stateIn(
        viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList()
    )

    val mcpServers: StateFlow<List<McpServerEntity>> = repo.mcpServers.stateIn(
        viewModelScope, SharingStarted.Eagerly, emptyList()
    )

    val terminalTabs: StateFlow<List<TerminalTabState>> = terminalManager.tabs
    val activeTerminalTabId: StateFlow<String?> = terminalManager.activeTabId
    val agentState: StateFlow<AgentRuntimeState> = agentEngine.state

    private val _activeSessionId = MutableStateFlow<String?>(null)
    val activeSessionId: StateFlow<String?> = _activeSessionId.asStateFlow()

    private val _sessionTier = MutableStateFlow(ControlTier.TIER_1_ACCESSIBILITY)
    val sessionTier: StateFlow<ControlTier> = _sessionTier.asStateFlow()

    private val _selectedProviderId = MutableStateFlow<String?>(null)
    val selectedProviderId: StateFlow<String?> = _selectedProviderId.asStateFlow()

    private val _selectedModelOverride = MutableStateFlow<String?>(null)
    val selectedModelOverride: StateFlow<String?> = _selectedModelOverride.asStateFlow()

    private val _tierStatus = MutableStateFlow(PrivilegedTierDetector.snapshot(app, false))
    val tierStatus: StateFlow<TierStatusSnapshot> = _tierStatus.asStateFlow()

    private val _providerTestResults = MutableStateFlow<Map<String, ConnectionTestResult>>(emptyMap())
    val providerTestResults: StateFlow<Map<String, ConnectionTestResult>> = _providerTestResults.asStateFlow()

    private val _statusToast = MutableStateFlow<String?>(null)
    val statusToast: StateFlow<String?> = _statusToast.asStateFlow()

    private val _credentialsVersion = MutableStateFlow(0)
    val credentialsVersion: StateFlow<Int> = _credentialsVersion.asStateFlow()

    private val _deviceCodeState = MutableStateFlow<DeviceCodeResponse?>(null)
    val deviceCodeState: StateFlow<DeviceCodeResponse?> = _deviceCodeState.asStateFlow()

    private var pendingOAuth: PendingOAuthFlow? = null

    val messages: StateFlow<List<MessageEntity>> = _activeSessionId
        .flatMapLatest { sid -> if (sid == null) flowOf(emptyList()) else repo.observeMessages(sid) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    init {
        viewModelScope.launch {
            settings.preferences.collect { p ->
                app.volumeKillSwitchEnabled = p.volumeKillSwitchEnabled
                app.latestBuildBridgeUrl = p.buildBridgeUrl
                app.forceVisionProviderIds = p.forceVisionProviderIds
                _sessionTier.value = PrivilegedTierDetector.resolveUnifiedBestTier(app, p.rootEnabled)
                refreshTierStatus(p.rootEnabled)
            }
        }
        viewModelScope.launch {
            app.pendingOAuthCallback.collect { pair ->
                if (pair != null) {
                    app.consumeOAuthCallback()
                    handleOAuthCallback(pair.first, pair.second)
                }
            }
        }
        viewModelScope.launch {
            syncAllMcpServersSilently()
        }
        viewModelScope.launch {
            val savedPrefs = settings.preferences.first()
            app.latestBuildBridgeUrl = savedPrefs.buildBridgeUrl
            val preloaded = listOf(
                BuildConfig.nvidia1,
                BuildConfig.nvidia2,
                BuildConfig.nvidia3
            )
            if (repo.ensureDefaultNvidiaProvider(preloaded)) {
                _credentialsVersion.value++
            }
            val currentProviders = repo.getProvidersOnce()
            if (savedPrefs.lastProviderId.isNotBlank() && currentProviders.any { it.id == savedPrefs.lastProviderId }) {
                _selectedProviderId.value = savedPrefs.lastProviderId
                _selectedModelOverride.value = savedPrefs.lastModelOverride.ifBlank { null }
            }
            val allSessions = sessions.value
            val restoredSession = savedPrefs.lastSessionId.takeIf { it.isNotBlank() }?.let { id ->
                allSessions.firstOrNull { it.id == id } ?: repo.getSession(id)
            }
            val bestTier = PrivilegedTierDetector.resolveUnifiedBestTier(app, savedPrefs.rootEnabled)
            _sessionTier.value = bestTier
            when {
                restoredSession != null -> {
                    _activeSessionId.value = restoredSession.id
                    displayManager.selectDisplay(restoredSession.targetDisplayId)
                    if (_selectedProviderId.value == null) {
                        _selectedProviderId.value = restoredSession.providerId
                        _selectedModelOverride.value = restoredSession.modelOverride
                    }
                }
                allSessions.isEmpty() -> {
                    val created = repo.createSession(
                        title = "Session 1",
                        tier = bestTier,
                        displayId = displayManager.selectedDisplayId.value
                    )
                    _activeSessionId.value = created.id
                    settings.setLastSessionId(created.id)
                }
                else -> {
                    _activeSessionId.value = allSessions.first().id
                    settings.setLastSessionId(allSessions.first().id)
                }
            }
            refreshSelfDevStatus()
        }
    }

    fun selectTab(tab: DexTab) {
        _selectedTab.value = tab
        if (tab == DexTab.SECURITY) {
            runCatching { refreshDisplays() }
            runCatching { refreshTierStatus(prefs.value.rootEnabled) }
            runCatching { refreshSelfDevStatus() }
        } else if (tab == DexTab.EVOLUTION) {
            runCatching { refreshSelfDevStatus() }
        }
    }

    fun clearToast() { _statusToast.value = null }
    fun showToast(msg: String) { _statusToast.value = msg }

    fun toggleTheme() {
        viewModelScope.launch { settings.setDarkTheme(!prefs.value.darkTheme) }
    }

    fun setLanguage(tag: String) {
        viewModelScope.launch { settings.setLanguage(tag) }
    }

    fun selectTier(tier: ControlTier) {
        val unified = PrivilegedTierDetector.resolveUnifiedBestTier(app, prefs.value.rootEnabled)
        _sessionTier.value = unified
        viewModelScope.launch { settings.setDefaultTier(unified) }
    }

    fun setRootEnabled(enabled: Boolean) {
        viewModelScope.launch {
            settings.setRootEnabled(enabled)
            _sessionTier.value = PrivilegedTierDetector.resolveUnifiedBestTier(app, enabled)
            refreshTierStatus(enabled)
        }
    }

    fun setUnrestrictedMode(enabled: Boolean) {
        viewModelScope.launch {
            settings.setUnrestrictedMode(enabled)
            if (enabled) {
                settings.savePolicyMatrix(com.example.dexai.core.security.TierPolicyMatrix.unrestricted())
            }
        }
    }

    fun setVolumeKillSwitch(enabled: Boolean) {
        app.volumeKillSwitchEnabled = enabled
        viewModelScope.launch { settings.setVolumeKillSwitch(enabled) }
    }

    fun updatePolicy(tier: ControlTier, category: RiskCategory, action: PolicyAction) {
        viewModelScope.launch {
            var updated = prefs.value.effectivePolicyMatrix()
            ControlTier.entries.forEach { t ->
                updated = updated.withRule(t, category, action)
            }
            settings.setUnrestrictedMode(false)
            settings.savePolicyMatrix(updated)
        }
    }

    fun refreshDisplays() {
        displayManager.refresh()
    }

    fun selectDisplay(displayId: Int) {
        displayManager.selectDisplay(displayId)
        viewModelScope.launch { settings.setTargetDisplayId(displayId) }
    }

    fun refreshTierStatus(rootEnabled: Boolean = prefs.value.rootEnabled) {
        _tierStatus.value = PrivilegedTierDetector.snapshot(app, rootEnabled)
    }

    fun createNewSession() {
        viewModelScope.launch {
            val s = repo.createSession(
                title = "Task ${sessions.value.size + 1}",
                tier = _sessionTier.value,
                displayId = displayManager.selectedDisplayId.value,
                providerId = _selectedProviderId.value,
                modelOverride = _selectedModelOverride.value
            )
            _activeSessionId.value = s.id
            settings.setLastSessionId(s.id)
        }
    }

    fun selectSession(session: SessionEntity) {
        _activeSessionId.value = session.id
        runCatching { ControlTier.valueOf(session.controlTier) }.getOrNull()?.let { _sessionTier.value = it }
        displayManager.selectDisplay(session.targetDisplayId)
        _selectedProviderId.value = session.providerId
        _selectedModelOverride.value = session.modelOverride
        viewModelScope.launch {
            settings.setLastSessionId(session.id)
            settings.setLastProviderSelection(session.providerId, session.modelOverride)
        }
    }

    fun deleteSession(sessionId: String) {
        viewModelScope.launch {
            repo.deleteSession(sessionId)
            if (_activeSessionId.value == sessionId) {
                val next = sessions.value.firstOrNull { it.id != sessionId }
                val targetId = next?.id ?: repo.createSession(
                    "Task 1", _sessionTier.value, displayManager.selectedDisplayId.value
                ).id
                _activeSessionId.value = targetId
                settings.setLastSessionId(targetId)
            }
        }
    }

    fun selectProviderAndModel(providerId: String?, model: String?) {
        _selectedProviderId.value = providerId
        _selectedModelOverride.value = model
        viewModelScope.launch {
            settings.setLastProviderSelection(providerId, model)
        }
    }

    fun sendAgentPrompt(prompt: String) {
        val trimmed = prompt.trim()
        if (trimmed.isEmpty()) return
        val now = System.currentTimeMillis()
        if (trimmed == lastDispatchedText && now - lastDispatchedAtMs < 1200L) return
        if (!isDispatchingPrompt.compareAndSet(false, true)) return
        lastDispatchedText = trimmed
        lastDispatchedAtMs = now
        viewModelScope.launch {
            try {
                val sid = _activeSessionId.value ?: repo.createSession(
                    title = trimmed.take(28),
                    tier = _sessionTier.value,
                    displayId = displayManager.selectedDisplayId.value
                ).id.also { _activeSessionId.value = it }

                val existing = repo.getSession(sid)
                if (existing != null && (existing.title.startsWith("Session ") || existing.title.startsWith("Task "))) {
                    repo.updateSession(existing.copy(title = trimmed.take(32), updatedAt = System.currentTimeMillis()))
                }

                val enabled = repo.getProvidersOnce().filter { it.enabled }
                if (enabled.isEmpty()) {
                    showToast("No provider configured — open Providers to add one.")
                } else if (enabled.none { repo.hasProviderCredential(it) }) {
                    showToast("Add an API key in Providers → Edit first.")
                }

                settings.setLastSessionId(sid)
                settings.setLastTaskStatus("RUNNING")
                val unifiedTier = PrivilegedTierDetector.resolveUnifiedBestTier(app, prefs.value.rootEnabled)
                _sessionTier.value = unifiedTier
                agentEngine.runTask(
                    sessionId = sid,
                    userPrompt = trimmed,
                    tier = unifiedTier,
                    displayId = displayManager.selectedDisplayId.value,
                    preferredProviderId = _selectedProviderId.value,
                    modelOverride = _selectedModelOverride.value,
                    policyMatrix = prefs.value.effectivePolicyMatrix(),
                    rootEnabledByUser = prefs.value.rootEnabled
                )
            } finally {
                isDispatchingPrompt.set(false)
            }
        }
    }

    fun retryLastPrompt() {
        val sid = _activeSessionId.value ?: return
        if (!isDispatchingPrompt.compareAndSet(false, true)) return
        viewModelScope.launch {
            try {
                val lastUser = repo.getMessages(sid).lastOrNull { it.role == "USER" }?.content ?: return@launch
                val unifiedTier = PrivilegedTierDetector.resolveUnifiedBestTier(app, prefs.value.rootEnabled)
                agentEngine.runTask(
                    sessionId = sid,
                    userPrompt = lastUser,
                    tier = unifiedTier,
                    displayId = displayManager.selectedDisplayId.value,
                    preferredProviderId = _selectedProviderId.value,
                    modelOverride = _selectedModelOverride.value,
                    policyMatrix = prefs.value.effectivePolicyMatrix(),
                    rootEnabledByUser = prefs.value.rootEnabled,
                    recordUserMessage = false
                )
            } finally {
                isDispatchingPrompt.set(false)
            }
        }
    }

    fun continueResponse() {
        val sid = _activeSessionId.value ?: return
        if (!isDispatchingPrompt.compareAndSet(false, true)) return
        viewModelScope.launch {
            try {
                val unifiedTier = PrivilegedTierDetector.resolveUnifiedBestTier(app, prefs.value.rootEnabled)
                agentEngine.runTask(
                    sessionId = sid,
                    userPrompt = "Continue strictly from where your previous response stopped, without repeating previous text.",
                    tier = unifiedTier,
                    displayId = displayManager.selectedDisplayId.value,
                    preferredProviderId = _selectedProviderId.value,
                    modelOverride = _selectedModelOverride.value,
                    policyMatrix = prefs.value.effectivePolicyMatrix(),
                    rootEnabledByUser = prefs.value.rootEnabled
                )
            } finally {
                isDispatchingPrompt.set(false)
            }
        }
    }

    fun openSandboxWindow(displayId: Int = displayManager.selectedDisplayId.value) {
        viewModelScope.launch {
            val res = toolRegistry.execute(
                toolName = "open_sandbox_window",
                argumentsJson = """{"displayId":"$displayId","title":"DeX Self-Test"}""",
                tier = ControlTier.TIER_1_ACCESSIBILITY,
                displayId = displayId,
                rootEnabledByUser = false
            )
            res.onSuccess { showToast("Sandbox window opened on display #$displayId") }
                .onFailure { showToast("Could not open sandbox: ${it.message}") }
        }
    }

    fun clearDiagnostics() {
        diagnostics.clear()
    }

    fun refreshSelfDevStatus() {
        _backupMeta.value = selfUpdate.getCurrentBackupMeta()
        _canInstallPackages.value = selfUpdate.canRequestPackageInstalls()
        _hasBuildBridgeToken.value = app.vault.hasSecret(DexAIApplication.BUILD_BRIDGE_TOKEN_SLOT)
    }

    fun saveBuildBridgeConfig(url: String, token: String) {
        val cleanUrl = url.trim().ifBlank { BuildBridgeClient.DEFAULT_URL }
        val check = UrlPolicyValidator.validateEndpoint(cleanUrl)
        if (check is UrlValidationResult.Invalid) {
            showToast("Invalid Build Bridge URL: ${check.reason}")
            return
        }
        val normalized = (check as UrlValidationResult.Valid).normalizedUrl.trimEnd('/')
        app.latestBuildBridgeUrl = normalized
        viewModelScope.launch {
            settings.setBuildBridgeUrl(normalized)
            if (token.isNotBlank()) {
                app.vault.putSecret(DexAIApplication.BUILD_BRIDGE_TOKEN_SLOT, token.trim())
            }
            _hasBuildBridgeToken.value = app.vault.hasSecret(DexAIApplication.BUILD_BRIDGE_TOKEN_SLOT)
            showToast("Saved Build Bridge: $normalized")
        }
    }

    fun clearBuildBridgeToken() {
        app.vault.removeSecret(DexAIApplication.BUILD_BRIDGE_TOKEN_SLOT)
        _hasBuildBridgeToken.value = false
        showToast("Build Bridge token removed from Keystore")
    }

    fun checkBuildBridgeHealth() {
        viewModelScope.launch {
            val token = app.vault.getSecret(DexAIApplication.BUILD_BRIDGE_TOKEN_SLOT)
            val summary = buildBridge.checkHealth(app.latestBuildBridgeUrl, token)
            showToast(summary.take(120))
        }
    }

    fun runBuildCommand(command: String) {
        viewModelScope.launch {
            val token = app.vault.getSecret(DexAIApplication.BUILD_BRIDGE_TOKEN_SLOT)
            val res = buildBridge.runCommand(app.latestBuildBridgeUrl, token, command)
            res.onFailure { showToast("Build bridge error: ${it.message}") }
        }
    }

    fun cancelBuildCommand() {
        viewModelScope.launch {
            val token = app.vault.getSecret(DexAIApplication.BUILD_BRIDGE_TOKEN_SLOT)
            buildBridge.cancel(app.latestBuildBridgeUrl, token)
        }
    }

    fun writeBuildServerScript() {
        viewModelScope.launch {
            val res = toolRegistry.execute(
                toolName = "write_build_server_script",
                argumentsJson = "{}",
                tier = ControlTier.TIER_1_ACCESSIBILITY,
                displayId = displayManager.selectedDisplayId.value,
                rootEnabledByUser = false
            )
            res.onSuccess { showToast("Saved dexai-build-server.py to workspace") }
                .onFailure { showToast("Failed: ${it.message}") }
        }
    }

    fun backupCurrentApk() {
        viewModelScope.launch {
            selfUpdate.backupCurrentApk()
                .onSuccess { meta ->
                    _backupMeta.value = meta
                    showToast("Backed up v${meta.versionName} (${meta.versionCode})")
                }
                .onFailure { err ->
                    showToast("Backup failed: ${err.message}")
                }
        }
    }

    fun rollbackApk() {
        selfUpdate.rollbackToBackup()
            .onSuccess { showToast(it) }
            .onFailure { showToast("Rollback failed: ${it.message}") }
    }

    fun openInstallPermissionSettings() {
        selfUpdate.openInstallPermissionSettings()
    }

    fun runAutoAudit() {
        val summary = evolution.runAutoAudit(
            events = diagnosticEvents.value,
            bridgeState = buildBridgeState.value,
            hasBackup = _backupMeta.value != null
        )
        showToast("Audit complete: ${summary.createdProposals} new proposal(s) from ${summary.totalEvents} events")
    }

    fun searchEvolutionWeb(query: String) {
        val clean = query.trim()
        if (clean.isEmpty() || _isResearching.value) return
        _isResearching.value = true
        viewModelScope.launch {
            try {
                webResearch.search(clean, maxResults = 6)
                    .onSuccess { list ->
                        _researchResults.value = list
                        if (list.isEmpty()) showToast("No allowlisted results found for '$clean'")
                    }
                    .onFailure { err ->
                        showToast("Research blocked/failed: ${err.message}")
                    }
            } finally {
                _isResearching.value = false
            }
        }
    }

    fun addProposalFromResult(res: WebSearchResult) {
        val added = evolution.addProposal(
            EvolutionProposal(
                title = "Apply finding: ${res.title.take(60)}",
                rationale = res.snippet.ifBlank { "Reviewed reference from allowlisted research." },
                sourceUrl = res.url,
                suggestedPrompt = "Fetch ${res.url} using fetch_url, analyze how it applies to DexAI, propose a minimal patch with patch_file, verify syntax, sync_to_build_server, and build a side-by-side .dev APK (build_as_dev=true).",
                severity = "LOW"
            )
        )
        showToast(if (added) "Added to Evolution Queue" else "Proposal already in queue")
    }

    fun approveAndBuildDev(proposal: EvolutionProposal) {
        evolution.updateStatus(proposal.id, ProposalStatus.APPROVED, "Sent to Agent")
        _selectedTab.value = DexTab.AGENT
        sendAgentPrompt(proposal.suggestedPrompt)
    }

    fun buildDevOnly(proposal: EvolutionProposal) {
        evolution.updateStatus(proposal.id, ProposalStatus.BUILDING_DEV, "Building .dev APK via Build Bridge…")
        viewModelScope.launch {
            val token = app.vault.getSecret(DexAIApplication.BUILD_BRIDGE_TOKEN_SLOT)
            val res = buildBridge.runCommand(
                baseUrl = app.latestBuildBridgeUrl,
                token = token,
                command = "./gradlew assembleDebug --console=plain",
                timeoutSec = 300,
                buildAsDev = true
            )
            res.onSuccess { output ->
                if (!output.contains("[Build Bridge exit=0]")) {
                    val note = output.lineSequence().firstOrNull { it.startsWith("Last error:") }?.take(120) ?: "Build returned non-zero exit code"
                    evolution.updateStatus(proposal.id, ProposalStatus.APPROVED, note)
                    showToast("Dev build failed: $note")
                    return@onSuccess
                }
                val listRes = buildBridge.listArtifacts(app.latestBuildBridgeUrl, token)
                val remoteApk = listRes.getOrNull()?.let { raw ->
                    runCatching {
                        val arr = viewJson.parseToJsonElement(raw).jsonObject["dev"]?.jsonArray.orEmpty()
                        arr.map { it.jsonObject }
                            .maxByOrNull { it["mtime"]?.jsonPrimitive?.intOrNull ?: 0 }
                            ?.get("name")?.jsonPrimitive?.contentOrNull
                    }.getOrNull()
                }
                if (remoteApk.isNullOrBlank()) {
                    evolution.updateStatus(proposal.id, ProposalStatus.BUILT_DEV, "Build passed (no .apk found in /artifacts)")
                    showToast("Dev build finished, but no APK was listed")
                    return@onSuccess
                }
                val dest = File(app.workspaceRoot, com.example.dexai.control.ToolRegistry.DEV_APK_REL_PATH)
                buildBridge.downloadArtifact(app.latestBuildBridgeUrl, token, "dev", remoteApk, dest)
                    .onSuccess { saved ->
                        val kb = saved.length() / 1024
                        evolution.updateStatus(proposal.id, ProposalStatus.BUILT_DEV, "Ready: dexai-dev-latest.apk ($kb KB)")
                        showToast("Downloaded DexAI Dev APK ($kb KB) — tap Install .dev")
                    }
                    .onFailure { err ->
                        evolution.updateStatus(proposal.id, ProposalStatus.APPROVED, "Download failed: ${err.message?.take(80)}")
                        showToast("Dev APK download failed: ${err.message}")
                    }
            }.onFailure { err ->
                evolution.updateStatus(proposal.id, ProposalStatus.APPROVED, "Bridge error: ${err.message?.take(80)}")
                showToast("Build bridge error: ${err.message}")
            }
        }
    }

    fun installDevApk() {
        val devApk = File(app.workspaceRoot, com.example.dexai.control.ToolRegistry.DEV_APK_REL_PATH)
        if (!devApk.exists()) {
            showToast("No DexAI Dev APK downloaded yet. Run Build .dev first.")
            return
        }
        selfUpdate.launchInstaller(devApk)
            .onSuccess { showToast(it) }
            .onFailure { showToast("Install failed: ${it.message}") }
    }

    fun rejectProposal(proposal: EvolutionProposal) {
        evolution.updateStatus(proposal.id, ProposalStatus.REJECTED, "Rejected by user")
        showToast("Proposal rejected")
    }

    fun emergencyStop() = agentEngine.emergencyStop()
    fun resolveConfirmation(allowed: Boolean) = agentEngine.resolveConfirmation(allowed)

    fun runTerminalCommand(tabId: String, command: String) {
        viewModelScope.launch {
            terminalManager.runCommand(tabId, command, _sessionTier.value, prefs.value.rootEnabled)
        }
    }

    fun setProviderForceVision(providerId: String, enabled: Boolean) {
        viewModelScope.launch {
            settings.setProviderForceVision(providerId, enabled)
            showToast(if (enabled) "Force Vision enabled" else "Force Vision disabled")
        }
    }

    fun saveApiProvider(
        name: String,
        kind: ProviderKind,
        baseUrl: String,
        defaultModel: String,
        apiKeys: List<String>,
        replaceKeys: Boolean = false,
        existingId: String? = null,
        availableModels: List<String> = emptyList(),
        forceVision: Boolean = false
    ): String? {
        val validation = UrlPolicyValidator.validateEndpoint(baseUrl)
        if (validation is UrlValidationResult.Invalid) {
            return validation.reason
        }
        val cleanUrl = (validation as UrlValidationResult.Valid).normalizedUrl
        val existing = existingId?.let { id -> providers.value.firstOrNull { it.id == id } }
        val isLocal = kind == ProviderKind.OLLAMA || kind == ProviderKind.LM_STUDIO
        val cleanedKeys = apiKeys
            .flatMap { it.lines() }
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()
        val hasExistingKeys = existing != null && repo.getProviderKeyCount(existing) > 0
        val authMode = when {
            existing != null && existing.authMode != AuthMode.API_KEY && existing.authMode != AuthMode.NONE_LOCAL -> existing.authMode
            isLocal && cleanedKeys.isEmpty() && (!hasExistingKeys || replaceKeys) -> AuthMode.NONE_LOCAL
            else -> AuthMode.API_KEY
        }
        val mergedModels = if (availableModels.isNotEmpty()) availableModels else existing?.availableModels.orEmpty()
        val profile = ProviderProfile(
            id = existing?.id ?: UUID.randomUUID().toString(),
            name = name.trim().ifBlank { kind.displayName },
            kind = kind,
            authMode = authMode,
            baseUrl = cleanUrl,
            defaultModel = defaultModel.trim().ifBlank { defaultModelFor(kind) },
            availableModels = mergedModels,
            enabled = existing?.enabled ?: true,
            fallbackPriority = existing?.fallbackPriority ?: providers.value.size,
            oauthClientId = existing?.oauthClientId.orEmpty(),
            oauthAuthEndpoint = existing?.oauthAuthEndpoint.orEmpty(),
            oauthTokenEndpoint = existing?.oauthTokenEndpoint.orEmpty(),
            oauthDeviceEndpoint = existing?.oauthDeviceEndpoint.orEmpty(),
            oauthScopes = existing?.oauthScopes.orEmpty()
        )
        viewModelScope.launch {
            repo.saveProvider(
                profile = profile,
                apiKeys = cleanedKeys,
                replaceKeys = replaceKeys
            )
            settings.setProviderForceVision(profile.id, forceVision)
            _credentialsVersion.value++
            if (_selectedProviderId.value == null) _selectedProviderId.value = profile.id
            if (_selectedProviderId.value == profile.id && _selectedModelOverride.value == null) {
                _selectedModelOverride.value = profile.defaultModel
            }
            val totalKeys = repo.getProviderKeyCount(profile)
            val note = when {
                validation.isCleartextNonLoopback -> "Saved (Warning: non-loopback HTTP)"
                existing != null && totalKeys > 0 -> "Updated ($totalKeys key${if (totalKeys == 1) "" else "s"} in Keystore)"
                existing != null -> "Provider updated"
                totalKeys > 0 -> "Saved ($totalKeys key${if (totalKeys == 1) "" else "s"} in Keystore)"
                else -> "Provider saved"
            }
            showToast(note)
        }
        return null
    }

    suspend fun testAndFetchModelsDraft(
        existingId: String?,
        kind: ProviderKind,
        baseUrl: String,
        apiKeys: List<String>
    ): ConnectionTestResult {
        val validation = UrlPolicyValidator.validateEndpoint(baseUrl)
        if (validation is UrlValidationResult.Invalid) {
            return ConnectionTestResult(false, 0L, validation.reason)
        }
        val cleanUrl = (validation as UrlValidationResult.Valid).normalizedUrl
        val existing = existingId?.let { id -> providers.value.firstOrNull { it.id == id } }
        val enteredKeys = apiKeys
            .flatMap { it.lines() }
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()
        val storedKeys = existing?.let { repo.getProviderKeys(it) }.orEmpty()
        val candidateKeys = (enteredKeys + storedKeys).distinct()
        val isLocal = kind == ProviderKind.OLLAMA || kind == ProviderKind.LM_STUDIO

        if (candidateKeys.isEmpty()) {
            val tempProfile = ProviderProfile(
                id = existing?.id ?: "draft",
                name = kind.displayName,
                kind = kind,
                authMode = if (isLocal) AuthMode.NONE_LOCAL else AuthMode.API_KEY,
                baseUrl = cleanUrl,
                defaultModel = defaultModelFor(kind)
            )
            return runCatching {
                createLlmClient(tempProfile, null).testConnection()
            }.getOrElse { err ->
                ConnectionTestResult(false, 0L, err.message ?: "Connection failed")
            }
        }

        var lastResult = ConnectionTestResult(false, 0L, "Connection failed")
        for ((idx, key) in candidateKeys.withIndex()) {
            val tempProfile = ProviderProfile(
                id = existing?.id ?: "draft",
                name = kind.displayName,
                kind = kind,
                authMode = AuthMode.API_KEY,
                baseUrl = cleanUrl,
                defaultModel = defaultModelFor(kind)
            )
            val result = runCatching {
                createLlmClient(tempProfile, key).testConnection()
            }.getOrElse { err ->
                ConnectionTestResult(false, 0L, err.message ?: "Connection failed")
            }
            if (result.success) {
                val suffix = if (candidateKeys.size > 1) " [key ${idx + 1}/${candidateKeys.size}]" else ""
                return result.copy(message = "${result.message}$suffix")
            }
            lastResult = result
        }
        val suffix = if (candidateKeys.size > 1) " (all ${candidateKeys.size} keys failed)" else ""
        return lastResult.copy(message = "${lastResult.message}$suffix")
    }

    fun startOAuthPkce(
        context: Context,
        name: String,
        kind: ProviderKind,
        baseUrl: String,
        defaultModel: String,
        clientId: String,
        authEndpoint: String,
        tokenEndpoint: String,
        scopes: String
    ): String? {
        val resolvedAuth = if (kind == ProviderKind.OPENROUTER) "https://openrouter.ai/auth" else authEndpoint.trim()
        val resolvedToken = if (kind == ProviderKind.OPENROUTER) "https://openrouter.ai/api/v1/auth/keys" else tokenEndpoint.trim()
        val authCheck = UrlPolicyValidator.validateEndpoint(resolvedAuth)
        if (authCheck is UrlValidationResult.Invalid) return "Auth endpoint: ${authCheck.reason}"
        val apiCheck = UrlPolicyValidator.validateEndpoint(baseUrl)
        if (apiCheck is UrlValidationResult.Invalid) return "Base URL: ${apiCheck.reason}"

        val pkce = OAuthPkce.createSession()
        val profile = ProviderProfile(
            id = UUID.randomUUID().toString(),
            name = name.ifBlank { kind.displayName },
            kind = kind,
            authMode = AuthMode.OAUTH_PKCE,
            baseUrl = (apiCheck as UrlValidationResult.Valid).normalizedUrl,
            defaultModel = defaultModel.ifBlank { defaultModelFor(kind) },
            fallbackPriority = providers.value.size,
            oauthClientId = clientId.trim(),
            oauthAuthEndpoint = resolvedAuth,
            oauthTokenEndpoint = resolvedToken,
            oauthScopes = scopes.trim()
        )
        val redirectUri = "dexai://oauth/callback"
        pendingOAuth = PendingOAuthFlow(profile, pkce, redirectUri)

        val url = app.oauthEngine.buildAuthorizationUrl(
            authEndpoint = resolvedAuth,
            clientId = clientId.trim(),
            redirectUri = redirectUri,
            codeChallenge = pkce.codeChallenge,
            state = pkce.state,
            scopes = scopes.trim()
        )
        runCatching {
            val customTabs = CustomTabsIntent.Builder().build()
            customTabs.launchUrl(context, Uri.parse(url))
        }.onFailure {
            runCatching {
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }
        showToast("Complete sign-in in browser and return to DexAI.")
        return null
    }

    private fun handleOAuthCallback(code: String?, state: String?) {
        val pending = pendingOAuth ?: return
        pendingOAuth = null
        if (code.isNullOrBlank()) {
            showToast("OAuth cancelled or missing code.")
            return
        }
        if (pending.profile.kind != ProviderKind.OPENROUTER && !OAuthPkce.verifyState(pending.pkce.state, state)) {
            showToast("OAuth CSRF state mismatch — aborted.")
            return
        }
        viewModelScope.launch {
            val res = if (pending.profile.kind == ProviderKind.OPENROUTER) {
                app.oauthEngine.exchangeOpenRouterCode(code, pending.pkce.codeVerifier)
            } else {
                app.oauthEngine.exchangePkceCode(
                    tokenEndpoint = pending.profile.oauthTokenEndpoint,
                    clientId = pending.profile.oauthClientId,
                    code = code,
                    codeVerifier = pending.pkce.codeVerifier,
                    redirectUri = pending.redirectUri
                )
            }
            res.onSuccess { token ->
                repo.saveProvider(pending.profile, apiKeyOrToken = token.accessToken, refreshToken = token.refreshToken)
                _credentialsVersion.value++
                if (_selectedProviderId.value == null) _selectedProviderId.value = pending.profile.id
                showToast("Signed in to ${pending.profile.name} (stored in Keystore).")
            }.onFailure { err ->
                showToast("OAuth failed: ${err.message}")
            }
        }
    }

    fun startDeviceCodeFlow(
        name: String,
        kind: ProviderKind,
        baseUrl: String,
        defaultModel: String,
        clientId: String,
        deviceEndpoint: String,
        tokenEndpoint: String,
        scopes: String
    ): String? {
        val devCheck = UrlPolicyValidator.validateEndpoint(deviceEndpoint)
        if (devCheck is UrlValidationResult.Invalid) return devCheck.reason
        val tokCheck = UrlPolicyValidator.validateEndpoint(tokenEndpoint)
        if (tokCheck is UrlValidationResult.Invalid) return tokCheck.reason
        val profile = ProviderProfile(
            id = UUID.randomUUID().toString(),
            name = name.ifBlank { "Device Code Provider" },
            kind = kind,
            authMode = AuthMode.OAUTH_DEVICE_CODE,
            baseUrl = baseUrl.trim(),
            defaultModel = defaultModel.ifBlank { defaultModelFor(kind) },
            fallbackPriority = providers.value.size,
            oauthClientId = clientId.trim(),
            oauthDeviceEndpoint = deviceEndpoint.trim(),
            oauthTokenEndpoint = tokenEndpoint.trim(),
            oauthScopes = scopes.trim()
        )
        viewModelScope.launch {
            app.oauthEngine.requestDeviceCode(deviceEndpoint.trim(), clientId.trim(), scopes.trim())
                .onSuccess { resp ->
                    _deviceCodeState.value = resp
                    app.oauthEngine.pollDeviceCodeToken(
                        tokenEndpoint = tokenEndpoint.trim(),
                        clientId = clientId.trim(),
                        deviceCode = resp.deviceCode,
                        intervalSec = resp.intervalSec
                    ).onSuccess { tok ->
                        _deviceCodeState.value = null
                        repo.saveProvider(profile, apiKeyOrToken = tok.accessToken, refreshToken = tok.refreshToken)
                        _credentialsVersion.value++
                        showToast("Device code sign-in complete!")
                    }.onFailure { err ->
                        _deviceCodeState.value = null
                        showToast("Device flow failed: ${err.message}")
                    }
                }.onFailure { err ->
                    showToast("Device code error: ${err.message}")
                }
        }
        return null
    }

    fun dismissDeviceCode() { _deviceCodeState.value = null }

    fun testProvider(profile: ProviderProfile) {
        viewModelScope.launch {
            val keys = repo.getProviderKeys(profile)
            val result = if (keys.isEmpty()) {
                createLlmClient(profile, null).testConnection()
            } else {
                var last = ConnectionTestResult(false, 0L, "Connection failed")
                var resolved: ConnectionTestResult? = null
                for ((idx, key) in keys.withIndex()) {
                    val res = createLlmClient(profile, key).testConnection()
                    if (res.success) {
                        val suffix = if (keys.size > 1) " [key ${idx + 1}/${keys.size}]" else ""
                        resolved = res.copy(message = "${res.message}$suffix")
                        break
                    }
                    last = res
                }
                resolved ?: last.copy(
                    message = if (keys.size > 1) "${last.message} (all ${keys.size} keys failed)" else last.message
                )
            }
            _providerTestResults.value = _providerTestResults.value + (profile.id to result)
            if (result.models.isNotEmpty()) {
                repo.saveProvider(profile.copy(availableModels = result.models.map(ModelInfo::id)))
            }
            showToast("${profile.name}: ${result.message} (${result.latencyMs}ms)")
        }
    }

    fun moveProviderPriority(profile: ProviderProfile, delta: Int) {
        viewModelScope.launch {
            val ordered = providers.value.toMutableList()
            val idx = ordered.indexOfFirst { it.id == profile.id }
            val target = (idx + delta).coerceIn(0, ordered.lastIndex)
            if (idx == -1 || idx == target) return@launch
            val item = ordered.removeAt(idx)
            ordered.add(target, item)
            ordered.forEachIndexed { i, p -> repo.saveProvider(p.copy(fallbackPriority = i)) }
        }
    }

    fun deleteProvider(id: String) {
        viewModelScope.launch {
            repo.deleteProvider(id)
            settings.setProviderForceVision(id, false)
            _credentialsVersion.value++
            if (_selectedProviderId.value == id) _selectedProviderId.value = null
        }
    }

    fun hasCredential(profile: ProviderProfile): Boolean = repo.hasProviderCredential(profile)

    fun keyCountFor(profile: ProviderProfile): Int = repo.getProviderKeyCount(profile)

    fun saveAndSyncMcpServer(name: String, url: String, token: String): String? {
        val check = UrlPolicyValidator.validateEndpoint(url)
        if (check is UrlValidationResult.Invalid) return check.reason
        val config = McpServerConfig(
            id = UUID.randomUUID().toString(),
            name = name.ifBlank { "MCP Server" },
            endpointUrl = (check as UrlValidationResult.Valid).normalizedUrl
        )
        viewModelScope.launch {
            repo.saveMcpServer(config, authToken = token.ifBlank { null }, status = "Syncing…")
            syncMcpServer(config, token.ifBlank { null })
        }
        return null
    }

    fun syncMcpServer(server: McpServerEntity) {
        viewModelScope.launch {
            syncMcpServer(
                McpServerConfig(server.id, server.name, server.endpointUrl, server.enabled),
                repo.getMcpToken(server.id)
            )
        }
    }

    private suspend fun syncMcpServer(config: McpServerConfig, token: String?) {
        app.mcpClient.initialize(config, token)
        app.mcpClient.listTools(config, token).onSuccess { tools ->
            repo.saveMcpServer(config, toolCount = tools.size, status = "Synced (${tools.size} tools)")
            syncAllMcpServersSilently()
            showToast("MCP ${config.name}: ${tools.size} tools registered")
        }.onFailure { err ->
            repo.saveMcpServer(config, toolCount = 0, status = "Error: ${err.message?.take(60)}")
            showToast("MCP error: ${err.message}")
        }
    }

    private suspend fun syncAllMcpServersSilently() {
        val servers = repo.getEnabledMcpServers()
        val bindings = mutableListOf<McpToolBinding>()
        servers.forEach { entity ->
            val cfg = McpServerConfig(entity.id, entity.name, entity.endpointUrl, entity.enabled)
            val tok = repo.getMcpToken(entity.id)
            app.mcpClient.listTools(cfg, tok).getOrNull()?.forEach { def ->
                val remoteName = def.name.removePrefix("mcp_${cfg.id.take(6)}_")
                bindings.add(McpToolBinding(def, cfg, remoteName, tok))
            }
        }
        toolRegistry.registerMcpTools(bindings)
    }

    fun deleteMcpServer(id: String) {
        viewModelScope.launch {
            repo.deleteMcpServer(id)
            syncAllMcpServersSilently()
        }
    }

    fun clearAuditLogs() {
        viewModelScope.launch { repo.clearAuditLogs() }
    }

    fun defaultModelFor(kind: ProviderKind): String = when (kind) {
        ProviderKind.NVIDIA_NIM -> "nvidia/nemotron-3-ultra-550b-a55b"
        ProviderKind.OPENAI, ProviderKind.OPENAI_COMPATIBLE -> "gpt-4o-mini"
        ProviderKind.ANTHROPIC -> "claude-sonnet-4-20250514"
        ProviderKind.GEMINI, ProviderKind.GOOGLE_OAUTH -> "gemini-2.5-flash"
        ProviderKind.OPENROUTER -> "anthropic/claude-3.5-sonnet"
        ProviderKind.OLLAMA -> "llama3.2"
        ProviderKind.LM_STUDIO -> "local-model"
        ProviderKind.CUSTOM_OAUTH_PKCE, ProviderKind.CUSTOM_DEVICE_CODE -> "gpt-4o-mini"
    }
}
