package com.example.dexai.ui

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.browser.customtabs.CustomTabsIntent
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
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
import com.example.dexai.terminal.TerminalTabState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.UUID

enum class DexTab { AGENT, TERMINAL, PROVIDERS, SECURITY }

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
            if (sessions.value.isEmpty()) {
                val created = repo.createSession(
                    title = "Session 1",
                    tier = prefs.value.defaultTier,
                    displayId = displayManager.selectedDisplayId.value
                )
                _activeSessionId.value = created.id
            } else {
                _activeSessionId.value = sessions.value.first().id
            }
        }
    }

    fun selectTab(tab: DexTab) {
        _selectedTab.value = tab
        if (tab == DexTab.SECURITY) {
            refreshDisplays()
            refreshTierStatus(prefs.value.rootEnabled)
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
        if (tier == ControlTier.TIER_3_ROOT && !prefs.value.rootEnabled) {
            showToast("Enable Tier 3 Root opt-in in Control tab first (OFF by default).")
            return
        }
        _sessionTier.value = tier
        viewModelScope.launch { settings.setDefaultTier(tier) }
    }

    fun setRootEnabled(enabled: Boolean) {
        viewModelScope.launch {
            settings.setRootEnabled(enabled)
            if (!enabled && _sessionTier.value == ControlTier.TIER_3_ROOT) {
                _sessionTier.value = ControlTier.TIER_1_ACCESSIBILITY
            }
            refreshTierStatus(enabled)
        }
    }

    fun setVolumeKillSwitch(enabled: Boolean) {
        app.volumeKillSwitchEnabled = enabled
        viewModelScope.launch { settings.setVolumeKillSwitch(enabled) }
    }

    fun updatePolicy(tier: ControlTier, category: RiskCategory, action: PolicyAction) {
        viewModelScope.launch {
            settings.savePolicyMatrix(prefs.value.policyMatrix.withRule(tier, category, action))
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
        }
    }

    fun selectSession(session: SessionEntity) {
        _activeSessionId.value = session.id
        runCatching { ControlTier.valueOf(session.controlTier) }.getOrNull()?.let { _sessionTier.value = it }
        displayManager.selectDisplay(session.targetDisplayId)
        _selectedProviderId.value = session.providerId
        _selectedModelOverride.value = session.modelOverride
    }

    fun deleteSession(sessionId: String) {
        viewModelScope.launch {
            repo.deleteSession(sessionId)
            if (_activeSessionId.value == sessionId) {
                val next = sessions.value.firstOrNull { it.id != sessionId }
                _activeSessionId.value = next?.id ?: repo.createSession(
                    "Task 1", _sessionTier.value, displayManager.selectedDisplayId.value
                ).id
            }
        }
    }

    fun selectProviderAndModel(providerId: String?, model: String?) {
        _selectedProviderId.value = providerId
        _selectedModelOverride.value = model
    }

    fun sendAgentPrompt(prompt: String) {
        val trimmed = prompt.trim()
        if (trimmed.isEmpty()) return
        viewModelScope.launch {
            val sid = _activeSessionId.value ?: repo.createSession(
                title = trimmed.take(28),
                tier = _sessionTier.value,
                displayId = displayManager.selectedDisplayId.value
            ).id.also { _activeSessionId.value = it }

            val existing = repo.getSession(sid)
            if (existing != null && existing.title.startsWith("Session ") || existing?.title?.startsWith("Task ") == true) {
                repo.updateSession(existing.copy(title = trimmed.take(32), updatedAt = System.currentTimeMillis()))
            }

            agentEngine.runTask(
                sessionId = sid,
                userPrompt = trimmed,
                tier = _sessionTier.value,
                displayId = displayManager.selectedDisplayId.value,
                preferredProviderId = _selectedProviderId.value,
                modelOverride = _selectedModelOverride.value,
                policyMatrix = prefs.value.policyMatrix,
                rootEnabledByUser = prefs.value.rootEnabled
            )
        }
    }

    fun emergencyStop() = agentEngine.emergencyStop()
    fun resolveConfirmation(allowed: Boolean) = agentEngine.resolveConfirmation(allowed)

    fun runTerminalCommand(tabId: String, command: String) {
        viewModelScope.launch {
            terminalManager.runCommand(tabId, command, _sessionTier.value, prefs.value.rootEnabled)
        }
    }

    fun saveApiProvider(
        name: String,
        kind: ProviderKind,
        baseUrl: String,
        defaultModel: String,
        apiKey: String
    ): String? {
        val validation = UrlPolicyValidator.validateEndpoint(baseUrl)
        if (validation is UrlValidationResult.Invalid) {
            return validation.reason
        }
        val cleanUrl = (validation as UrlValidationResult.Valid).normalizedUrl
        val isLocal = kind == ProviderKind.OLLAMA || kind == ProviderKind.LM_STUDIO
        val authMode = if (isLocal && apiKey.isBlank()) AuthMode.NONE_LOCAL else AuthMode.API_KEY
        val profile = ProviderProfile(
            id = UUID.randomUUID().toString(),
            name = name.ifBlank { kind.displayName },
            kind = kind,
            authMode = authMode,
            baseUrl = cleanUrl,
            defaultModel = defaultModel.ifBlank { defaultModelFor(kind) },
            fallbackPriority = providers.value.size
        )
        viewModelScope.launch {
            repo.saveProvider(profile, apiKeyOrToken = apiKey.trim().ifBlank { null })
            if (_selectedProviderId.value == null) _selectedProviderId.value = profile.id
            val note = if (validation.isCleartextNonLoopback) "Saved (Warning: non-loopback HTTP)" else "Provider saved to Keystore"
            showToast(note)
        }
        return null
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
            val cred = repo.getProviderCredential(profile)
            val result = createLlmClient(profile, cred).testConnection()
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
            if (_selectedProviderId.value == id) _selectedProviderId.value = null
        }
    }

    fun hasCredential(profile: ProviderProfile): Boolean = repo.hasProviderCredential(profile)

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
        ProviderKind.OPENAI_COMPATIBLE -> "gpt-4o-mini"
        ProviderKind.ANTHROPIC -> "claude-sonnet-4-20250514"
        ProviderKind.GEMINI, ProviderKind.GOOGLE_OAUTH -> "gemini-2.5-flash"
        ProviderKind.OPENROUTER -> "anthropic/claude-3.5-sonnet"
        ProviderKind.OLLAMA -> "llama3.2"
        ProviderKind.LM_STUDIO -> "local-model"
        ProviderKind.CUSTOM_OAUTH_PKCE, ProviderKind.CUSTOM_DEVICE_CODE -> "gpt-4o-mini"
    }
}
