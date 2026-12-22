package com.example.dexai.ui

import android.content.res.Configuration
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.AutoFixHigh
import androidx.compose.material.icons.rounded.CloudQueue
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.dexai.ui.components.PersistentControlBar
import com.example.dexai.ui.screens.AgentScreen
import com.example.dexai.ui.screens.EvolutionScreen
import com.example.dexai.ui.screens.ProvidersScreen
import com.example.dexai.ui.screens.SecurityScreen
import com.example.dexai.ui.screens.TerminalScreen
import java.util.Locale

/**
 * Adaptive DeX-first shell supporting Compact (phone bottom bar),
 * Medium (tablet/foldable navigation rail), and Expanded/Samsung DeX
 * (navigation rail + live split multi-pane with docked Terminal beside Agent!).
 */
@Composable
fun DexAIAppShell(viewModel: DexAIViewModel) {
    val prefs by viewModel.prefs.collectAsStateWithLifecycle()
    val selectedTab by viewModel.selectedTab.collectAsStateWithLifecycle()
    val displays by viewModel.displays.collectAsStateWithLifecycle()
    val selectedDisplayId by viewModel.selectedDisplayId.collectAsStateWithLifecycle()
    val sessionTier by viewModel.sessionTier.collectAsStateWithLifecycle()
    val agentState by viewModel.agentState.collectAsStateWithLifecycle()
    val sessions by viewModel.sessions.collectAsStateWithLifecycle()
    val activeSessionId by viewModel.activeSessionId.collectAsStateWithLifecycle()
    val messages by viewModel.messages.collectAsStateWithLifecycle()
    val providers by viewModel.providers.collectAsStateWithLifecycle()
    val selectedProviderId by viewModel.selectedProviderId.collectAsStateWithLifecycle()
    val selectedModelOverride by viewModel.selectedModelOverride.collectAsStateWithLifecycle()
    val terminalTabs by viewModel.terminalTabs.collectAsStateWithLifecycle()
    val activeTerminalTabId by viewModel.activeTerminalTabId.collectAsStateWithLifecycle()
    val testResults by viewModel.providerTestResults.collectAsStateWithLifecycle()
    val mcpServers by viewModel.mcpServers.collectAsStateWithLifecycle()
    val deviceCodeState by viewModel.deviceCodeState.collectAsStateWithLifecycle()
    val tierStatus by viewModel.tierStatus.collectAsStateWithLifecycle()
    val auditLogs by viewModel.auditLogs.collectAsStateWithLifecycle()
    val diagnosticEvents by viewModel.diagnosticEvents.collectAsStateWithLifecycle()
    val buildBridgeState by viewModel.buildBridgeState.collectAsStateWithLifecycle()
    val evolutionProposals by viewModel.evolutionProposals.collectAsStateWithLifecycle()
    val auditSummary by viewModel.auditSummary.collectAsStateWithLifecycle()
    val researchResults by viewModel.researchResults.collectAsStateWithLifecycle()
    val isResearching by viewModel.isResearching.collectAsStateWithLifecycle()
    val hasBuildBridgeToken by viewModel.hasBuildBridgeToken.collectAsStateWithLifecycle()
    val backupMeta by viewModel.backupMeta.collectAsStateWithLifecycle()
    val canInstallPackages by viewModel.canInstallPackages.collectAsStateWithLifecycle()
    val statusToast by viewModel.statusToast.collectAsStateWithLifecycle()
    val credentialsVersion by viewModel.credentialsVersion.collectAsStateWithLifecycle()
    val hasUsableProvider = remember(providers, credentialsVersion) {
        providers.any { it.enabled && viewModel.hasCredential(it) }
    }

    val snackbarHostState = remember { SnackbarHostState() }
    LaunchedEffect(statusToast) {
        statusToast?.let {
            snackbarHostState.showSnackbar(it)
            viewModel.clearToast()
        }
    }

    // Reactive Georgian / English Resources WITHOUT overriding LocalContext,
    // preserving the real ComponentActivity for ActivityResultContracts & intents.
    val baseContext = LocalContext.current
    val baseConfig = LocalConfiguration.current
    val localizedResources = remember(baseContext, baseConfig, prefs.languageTag) {
        runCatching {
            val locale = Locale.forLanguageTag(prefs.languageTag)
            val config = Configuration(baseConfig)
            config.setLocale(locale)
            baseContext.createConfigurationContext(config).resources
        }.getOrElse { baseContext.resources }
    }

    val activeDisplay = displays.firstOrNull { it.displayId == selectedDisplayId } ?: displays.firstOrNull()
    val density = LocalDensity.current
    val layoutDirection = LocalLayoutDirection.current
    val imeVisible = WindowInsets.ime.getBottom(density) > 0

    CompositionLocalProvider(LocalLocalizedResources provides localizedResources) {
        BackHandler(enabled = selectedTab != DexTab.AGENT) {
            viewModel.selectTab(DexTab.AGENT)
        }
        val navItems = listOf(
            Triple(DexTab.AGENT, R.string.nav_agent, Icons.Rounded.AutoAwesome),
            Triple(DexTab.TERMINAL, R.string.nav_terminal, Icons.Rounded.Terminal),
            Triple(DexTab.PROVIDERS, R.string.nav_providers, Icons.Rounded.CloudQueue),
            Triple(DexTab.EVOLUTION, R.string.nav_evolution, Icons.Rounded.AutoFixHigh),
            Triple(DexTab.SECURITY, R.string.nav_security, Icons.Rounded.Security)
        )

        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .onPreviewKeyEvent { ev ->
                    if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    when {
                        ev.key == Key.Escape -> {
                            viewModel.emergencyStop(); true
                        }
                        ev.isCtrlPressed && ev.isShiftPressed && ev.key == Key.X -> {
                            viewModel.emergencyStop(); true
                        }
                        ev.isCtrlPressed && ev.key == Key.One -> { viewModel.selectTab(DexTab.AGENT); true }
                        ev.isCtrlPressed && ev.key == Key.Two -> { viewModel.selectTab(DexTab.TERMINAL); true }
                        ev.isCtrlPressed && ev.key == Key.Three -> { viewModel.selectTab(DexTab.PROVIDERS); true }
                        ev.isCtrlPressed && ev.key == Key.Four -> { viewModel.selectTab(DexTab.EVOLUTION); true }
                        ev.isCtrlPressed && ev.key == Key.Five -> { viewModel.selectTab(DexTab.SECURITY); true }
                        ev.isCtrlPressed && ev.key == Key.T -> {
                            viewModel.terminalManager.createTab()
                            viewModel.selectTab(DexTab.TERMINAL)
                            true
                        }
                        else -> false
                    }
                }
        ) {
            val isMedium = maxWidth >= 600.dp && maxWidth < 840.dp
            val isExpandedDex = maxWidth >= 840.dp
            val showBottomBar = !isMedium && !isExpandedDex && !imeVisible

            val primaryContent: @Composable (Modifier) -> Unit = { mod ->
                when (selectedTab) {
                    DexTab.AGENT -> AgentScreen(
                        sessions = sessions,
                        activeSessionId = activeSessionId,
                        messages = messages,
                        providers = providers,
                        hasUsableProvider = hasUsableProvider,
                        selectedProviderId = selectedProviderId,
                        selectedModelOverride = selectedModelOverride,
                        agentState = agentState,
                        activeDisplayLabel = activeDisplay?.shortLabel() ?: "#0 Phone",
                        onNewSession = viewModel::createNewSession,
                        onSelectSession = viewModel::selectSession,
                        onDeleteSession = viewModel::deleteSession,
                        onSelectProviderModel = viewModel::selectProviderAndModel,
                        onSendPrompt = viewModel::sendAgentPrompt,
                        onRetryLastPrompt = viewModel::retryLastPrompt,
                        onContinueResponse = viewModel::continueResponse,
                        onOpenSandbox = { viewModel.openSandboxWindow() },
                        onResolveConfirmation = viewModel::resolveConfirmation,
                        onOpenProviders = { viewModel.selectTab(DexTab.PROVIDERS) },
                        modifier = mod
                    )
                    DexTab.TERMINAL -> TerminalScreen(
                        tabs = terminalTabs,
                        activeTabId = activeTerminalTabId,
                        activeTier = sessionTier,
                        onCreateTab = { viewModel.terminalManager.createTab() },
                        onSelectTab = viewModel.terminalManager::selectTab,
                        onCloseTab = viewModel.terminalManager::closeTab,
                        onToggleElevated = viewModel.terminalManager::toggleElevatedForActive,
                        onClearActive = viewModel.terminalManager::clearActive,
                        onRunCommand = viewModel::runTerminalCommand,
                        modifier = mod
                    )
                    DexTab.PROVIDERS -> ProvidersScreen(
                        providers = providers,
                        testResults = testResults,
                        mcpServers = mcpServers,
                        deviceCodeState = deviceCodeState,
                        hasCredential = viewModel::hasCredential,
                        keyCountFor = viewModel::keyCountFor,
                        defaultModelFor = viewModel::defaultModelFor,
                        onSaveApiProvider = viewModel::saveApiProvider,
                        forceVisionProviderIds = prefs.forceVisionProviderIds,
                        onToggleForceVision = viewModel::setProviderForceVision,
                        onTestAndFetchDraft = viewModel::testAndFetchModelsDraft,
                        onStartOAuthPkce = viewModel::startOAuthPkce,
                        onStartDeviceCode = viewModel::startDeviceCodeFlow,
                        onDismissDeviceCode = viewModel::dismissDeviceCode,
                        onTestProvider = viewModel::testProvider,
                        onMovePriority = viewModel::moveProviderPriority,
                        onDeleteProvider = viewModel::deleteProvider,
                        onSaveMcpServer = viewModel::saveAndSyncMcpServer,
                        onSyncMcpServer = viewModel::syncMcpServer,
                        onDeleteMcpServer = viewModel::deleteMcpServer,
                        modifier = mod
                    )
                    DexTab.EVOLUTION -> EvolutionScreen(
                        auditSummary = auditSummary,
                        proposals = evolutionProposals,
                        bridgeState = buildBridgeState,
                        researchResults = researchResults,
                        isResearching = isResearching,
                        onRunAutoAudit = viewModel::runAutoAudit,
                        onSearchWeb = viewModel::searchEvolutionWeb,
                        onAddProposalFromResult = viewModel::addProposalFromResult,
                        onApproveAndBuildDev = viewModel::approveAndBuildDev,
                        onBuildDevOnly = viewModel::buildDevOnly,
                        onInstallDevApk = viewModel::installDevApk,
                        onRejectProposal = viewModel::rejectProposal,
                        modifier = mod
                    )
                    DexTab.SECURITY -> SecurityScreen(
                        prefs = prefs,
                        displays = displays,
                        selectedDisplayId = selectedDisplayId,
                        tierStatus = tierStatus,
                        auditLogs = auditLogs,
                        diagnosticEvents = diagnosticEvents,
                        onRefreshDisplays = viewModel::refreshDisplays,
                        onSelectDisplay = viewModel::selectDisplay,
                        onToggleTheme = viewModel::toggleTheme,
                        onSetLanguage = viewModel::setLanguage,
                        onSetRootEnabled = viewModel::setRootEnabled,
                        onSetUnrestrictedMode = viewModel::setUnrestrictedMode,
                        onSetVolumeKill = viewModel::setVolumeKillSwitch,
                        onUpdatePolicy = viewModel::updatePolicy,
                        onClearAudit = viewModel::clearAuditLogs,
                        onClearDiagnostics = viewModel::clearDiagnostics,
                        onOpenSandbox = { viewModel.openSandboxWindow() },
                        buildBridgeState = buildBridgeState,
                        hasBuildBridgeToken = hasBuildBridgeToken,
                        backupMeta = backupMeta,
                        canInstallPackages = canInstallPackages,
                        onSaveBuildBridgeConfig = viewModel::saveBuildBridgeConfig,
                        onClearBuildBridgeToken = viewModel::clearBuildBridgeToken,
                        onCheckBuildBridgeHealth = viewModel::checkBuildBridgeHealth,
                        onRunBuildCommand = viewModel::runBuildCommand,
                        onCancelBuildCommand = viewModel::cancelBuildCommand,
                        onWriteBuildServerScript = viewModel::writeBuildServerScript,
                        onBackupApk = viewModel::backupCurrentApk,
                        onRollbackApk = viewModel::rollbackApk,
                        onOpenInstallPermissionSettings = viewModel::openInstallPermissionSettings,
                        onNotify = viewModel::showToast,
                        modifier = mod
                    )
                }
            }

            Scaffold(
                containerColor = MaterialTheme.colorScheme.background,
                contentWindowInsets = WindowInsets.systemBars.union(WindowInsets.displayCutout),
                snackbarHost = { SnackbarHost(snackbarHostState) },
                bottomBar = {
                    if (showBottomBar) {
                        NavigationBar {
                            navItems.forEach { (tab, labelRes, icon) ->
                                NavigationBarItem(
                                    selected = selectedTab == tab,
                                    onClick = { viewModel.selectTab(tab) },
                                    icon = { Icon(icon, contentDescription = tr(labelRes)) },
                                    label = { Text(tr(labelRes), maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) },
                                    modifier = Modifier.testTag("nav_${tab.name.lowercase()}")
                                )
                            }
                        }
                    }
                }
            ) { innerPadding ->
                val contentModifier = if (imeVisible) {
                    Modifier
                        .fillMaxSize()
                        .padding(
                            top = innerPadding.calculateTopPadding(),
                            start = innerPadding.calculateStartPadding(layoutDirection),
                            end = innerPadding.calculateEndPadding(layoutDirection)
                        )
                        .imePadding()
                } else {
                    Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                }

                Row(modifier = contentModifier) {
                    if (isMedium || isExpandedDex) {
                        NavigationRail(modifier = Modifier.fillMaxHeight()) {
                            navItems.forEach { (tab, labelRes, icon) ->
                                NavigationRailItem(
                                    selected = selectedTab == tab,
                                    onClick = { viewModel.selectTab(tab) },
                                    icon = { Icon(icon, contentDescription = tr(labelRes)) },
                                    label = { Text(tr(labelRes), maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) },
                                    modifier = Modifier.testTag("rail_${tab.name.lowercase()}")
                                )
                            }
                        }
                        VerticalDivider()
                    }

                    Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
                        PersistentControlBar(
                            isRunning = agentState.isRunning,
                            phaseLabel = agentState.phaseLabel,
                            elapsedSeconds = agentState.elapsedSeconds,
                            activeTier = sessionTier,
                            displays = displays,
                            selectedDisplayId = selectedDisplayId,
                            rootEnabled = prefs.rootEnabled,
                            tierStatus = tierStatus,
                            unrestrictedMode = prefs.unrestrictedMode,
                            onFullAccessClick = { viewModel.selectTab(DexTab.SECURITY) },
                            onSelectTier = viewModel::selectTier,
                            onSelectDisplay = viewModel::selectDisplay,
                            onEmergencyStop = viewModel::emergencyStop
                        )

                        if (isExpandedDex && selectedTab == DexTab.AGENT) {
                            // Samsung DeX / Expanded multi-pane: Agent on left + docked live Terminal on right
                            Row(modifier = Modifier.weight(1f)) {
                                Box(modifier = Modifier.weight(1.15f).fillMaxHeight()) {
                                    primaryContent(Modifier.fillMaxSize())
                                }
                                VerticalDivider()
                                TerminalScreen(
                                    tabs = terminalTabs,
                                    activeTabId = activeTerminalTabId,
                                    activeTier = sessionTier,
                                    onCreateTab = { viewModel.terminalManager.createTab() },
                                    onSelectTab = viewModel.terminalManager::selectTab,
                                    onCloseTab = viewModel.terminalManager::closeTab,
                                    onToggleElevated = viewModel.terminalManager::toggleElevatedForActive,
                                    onClearActive = viewModel.terminalManager::clearActive,
                                    onRunCommand = viewModel::runTerminalCommand,
                                    modifier = Modifier.weight(0.85f).fillMaxHeight()
                                )
                            }
                        } else {
                            Box(modifier = Modifier.weight(1f)) {
                                primaryContent(Modifier.fillMaxSize())
                            }
                        }
                    }
                }
            }
        }
    }
}
