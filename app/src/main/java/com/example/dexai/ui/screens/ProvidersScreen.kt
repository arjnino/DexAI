package com.example.dexai.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.dexai.core.protocol.AuthMode
import com.example.dexai.core.protocol.ConnectionTestResult
import com.example.dexai.core.protocol.DeviceCodeResponse
import com.example.dexai.core.protocol.ModelFilter
import com.example.dexai.core.protocol.ModelInfo
import com.example.dexai.core.protocol.ProviderKind
import com.example.dexai.core.protocol.ProviderProfile
import com.example.dexai.core.security.UrlPolicyValidator
import com.example.dexai.core.security.UrlValidationResult
import com.example.dexai.data.McpServerEntity
import com.example.dexai.ui.tr
import com.example.ui.theme.DangerRed
import com.example.ui.theme.SuccessGreen
import com.example.ui.theme.WarningAmber
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ProvidersScreen(
    providers: List<ProviderProfile>,
    testResults: Map<String, ConnectionTestResult>,
    mcpServers: List<McpServerEntity>,
    deviceCodeState: DeviceCodeResponse?,
    hasCredential: (ProviderProfile) -> Boolean,
    keyCountFor: (ProviderProfile) -> Int,
    defaultModelFor: (ProviderKind) -> String,
    onSaveApiProvider: (
        name: String,
        kind: ProviderKind,
        baseUrl: String,
        model: String,
        apiKeys: List<String>,
        replaceKeys: Boolean,
        existingId: String?,
        availableModels: List<String>,
        forceVision: Boolean
    ) -> String?,
    forceVisionProviderIds: Set<String> = emptySet(),
    onToggleForceVision: (providerId: String, enabled: Boolean) -> Unit = { _, _ -> },
    onTestAndFetchDraft: suspend (
        existingId: String?,
        kind: ProviderKind,
        baseUrl: String,
        apiKeys: List<String>
    ) -> ConnectionTestResult,
    onStartOAuthPkce: (
        context: android.content.Context,
        name: String,
        kind: ProviderKind,
        baseUrl: String,
        model: String,
        clientId: String,
        authUrl: String,
        tokenUrl: String,
        scopes: String
    ) -> String?,
    onStartDeviceCode: (
        name: String,
        kind: ProviderKind,
        baseUrl: String,
        model: String,
        clientId: String,
        deviceUrl: String,
        tokenUrl: String,
        scopes: String
    ) -> String?,
    onDismissDeviceCode: () -> Unit,
    onTestProvider: (ProviderProfile) -> Unit,
    onMovePriority: (ProviderProfile, Int) -> Unit,
    onDeleteProvider: (String) -> Unit,
    onSaveMcpServer: (name: String, url: String, token: String) -> String?,
    onSyncMcpServer: (McpServerEntity) -> Unit,
    onDeleteMcpServer: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    var showAddWizard by remember { mutableStateOf(false) }
    var editingProvider by remember { mutableStateOf<ProviderProfile?>(null) }
    var showAddMcp by remember { mutableStateOf(false) }
    var confirmDeleteProvider by remember { mutableStateOf<ProviderProfile?>(null) }
    var confirmDeleteMcp by remember { mutableStateOf<McpServerEntity?>(null) }

    // Confirmation dialog for deleting an AI Provider
    confirmDeleteProvider?.let { target ->
        AlertDialog(
            onDismissRequest = { confirmDeleteProvider = null },
            icon = { Icon(Icons.Rounded.Warning, contentDescription = null, tint = DangerRed) },
            title = { Text(tr(R.string.confirm_delete_provider_title)) },
            text = { Text(tr(R.string.confirm_delete_provider_body, target.name)) },
            dismissButton = {
                OutlinedButton(onClick = { confirmDeleteProvider = null }) {
                    Text(tr(R.string.wizard_cancel))
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        onDeleteProvider(target.id)
                        confirmDeleteProvider = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = DangerRed),
                    modifier = Modifier.testTag("confirm_delete_provider_btn")
                ) {
                    Text(tr(R.string.confirm_delete_action))
                }
            }
        )
    }

    // Confirmation dialog for deleting an MCP Server
    confirmDeleteMcp?.let { target ->
        AlertDialog(
            onDismissRequest = { confirmDeleteMcp = null },
            icon = { Icon(Icons.Rounded.Warning, contentDescription = null, tint = DangerRed) },
            title = { Text(tr(R.string.confirm_delete_mcp_title)) },
            text = { Text(tr(R.string.confirm_delete_mcp_body, target.name)) },
            dismissButton = {
                OutlinedButton(onClick = { confirmDeleteMcp = null }) {
                    Text(tr(R.string.wizard_cancel))
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        onDeleteMcpServer(target.id)
                        confirmDeleteMcp = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = DangerRed),
                    modifier = Modifier.testTag("confirm_delete_mcp_btn")
                ) {
                    Text(tr(R.string.confirm_delete_action))
                }
            }
        )
    }

    if (deviceCodeState != null) {
        AlertDialog(
            onDismissRequest = onDismissDeviceCode,
            title = { Text(tr(R.string.device_code_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(tr(R.string.device_code_visit), style = MaterialTheme.typography.labelSmall)
                    Text(deviceCodeState.verificationUri, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    Text(tr(R.string.device_code_enter), style = MaterialTheme.typography.labelSmall)
                    Surface(shape = RoundedCornerShape(10.dp), color = MaterialTheme.colorScheme.surfaceVariant) {
                        Text(
                            deviceCodeState.userCode,
                            style = MaterialTheme.typography.headlineMedium,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
                        )
                    }
                    Text(tr(R.string.device_code_waiting), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            confirmButton = { OutlinedButton(onClick = onDismissDeviceCode) { Text(tr(R.string.wizard_cancel)) } }
        )
    }

    if (showAddWizard || editingProvider != null) {
        ProviderWizardDialog(
            editing = editingProvider,
            existingKeyCount = editingProvider?.let(keyCountFor) ?: 0,
            initialForceVision = editingProvider?.id?.let { it in forceVisionProviderIds } ?: false,
            defaultModelFor = defaultModelFor,
            onDismiss = {
                showAddWizard = false
                editingProvider = null
            },
            onTestAndFetch = onTestAndFetchDraft,
            onSaveApi = onSaveApiProvider,
            onToggleForceVision = onToggleForceVision,
            onStartPkce = onStartOAuthPkce,
            onStartDevice = onStartDeviceCode
        )
    }

    if (showAddMcp) {
        AddMcpDialog(
            onDismiss = { showAddMcp = false },
            onSave = onSaveMcpServer
        )
    }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(tr(R.string.providers_title), style = MaterialTheme.typography.headlineMedium, modifier = Modifier.weight(1f))
                Button(
                    onClick = { showAddWizard = true },
                    modifier = Modifier.testTag("add_provider_button")
                ) {
                    Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Text(tr(R.string.providers_add))
                }
            }
        }

        if (providers.isEmpty()) {
            item {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        tr(R.string.providers_empty),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp)
                    )
                }
            }
        } else {
            items(providers, key = { it.id }) { p ->
                val result = testResults[p.id]
                val hasKey = hasCredential(p)
                val keyCount = keyCountFor(p)
                val chatCount = remember(p.availableModels) { ModelFilter.filterChatModels(p.availableModels, true).size }
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(p.name, style = MaterialTheme.typography.titleMedium)
                                Text(
                                    "${p.kind.displayName} • ${p.authMode.name} • ${tr(R.string.providers_fallback_label, p.fallbackPriority + 1)}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                            Row {
                                IconButton(onClick = { onMovePriority(p, -1) }) {
                                    Icon(Icons.Rounded.ArrowUpward, contentDescription = "Move up", modifier = Modifier.size(18.dp))
                                }
                                IconButton(onClick = { onMovePriority(p, 1) }) {
                                    Icon(Icons.Rounded.ArrowDownward, contentDescription = "Move down", modifier = Modifier.size(18.dp))
                                }
                                IconButton(
                                    onClick = { editingProvider = p },
                                    modifier = Modifier.testTag("edit_provider_${p.id}")
                                ) {
                                    Icon(Icons.Rounded.Edit, contentDescription = tr(R.string.providers_edit), modifier = Modifier.size(18.dp))
                                }
                                IconButton(
                                    onClick = { confirmDeleteProvider = p },
                                    modifier = Modifier.testTag("delete_provider_${p.id}")
                                ) {
                                    Icon(Icons.Rounded.DeleteOutline, contentDescription = tr(R.string.providers_delete), modifier = Modifier.size(18.dp))
                                }
                            }
                        }

                        Text(p.baseUrl, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                Icons.Rounded.Key,
                                contentDescription = null,
                                tint = if (hasKey) SuccessGreen else WarningAmber,
                                modifier = Modifier.size(15.dp)
                            )
                            val keyBadgeText = when {
                                p.authMode == AuthMode.API_KEY && keyCount > 0 ->
                                    tr(R.string.providers_keys_stored_count, keyCount)
                                p.authMode == AuthMode.API_KEY ->
                                    tr(R.string.providers_no_keys_action)
                                hasKey -> tr(R.string.providers_key_stored)
                                else -> tr(R.string.providers_key_missing)
                            }
                            Text(
                                keyBadgeText,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (hasKey) SuccessGreen else WarningAmber
                            )
                        }
                        Text(
                            "Model: ${p.defaultModel}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        if (p.availableModels.isNotEmpty()) {
                            Text(
                                "Fetched models: $chatCount chat / ${p.availableModels.size} total",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (result != null) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Icon(
                                    if (result.success) Icons.Rounded.CheckCircle else Icons.Rounded.ErrorOutline,
                                    contentDescription = null,
                                    tint = if (result.success) SuccessGreen else DangerRed,
                                    modifier = Modifier.size(16.dp)
                                )
                                Text(
                                    "${result.message} (${result.latencyMs}ms)",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (result.success) SuccessGreen else DangerRed
                                )
                            }
                        }
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            OutlinedButton(onClick = { onTestProvider(p) }) {
                                Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text(tr(R.string.providers_test))
                            }
                            OutlinedButton(onClick = { editingProvider = p }) {
                                Icon(Icons.Rounded.Edit, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text(tr(R.string.providers_edit))
                            }
                            val isForced = p.id in forceVisionProviderIds
                            FilterChip(
                                selected = isForced,
                                onClick = { onToggleForceVision(p.id, !isForced) },
                                leadingIcon = {
                                    Icon(
                                        if (isForced) Icons.Rounded.Visibility else Icons.Rounded.VisibilityOff,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                },
                                label = { Text(tr(R.string.providers_force_vision_chip), style = MaterialTheme.typography.labelSmall, maxLines = 1) },
                                modifier = Modifier.testTag("force_vision_chip_${p.id}")
                            )
                        }
                    }
                }
            }
        }

        item {
            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Rounded.Extension, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Text(tr(R.string.mcp_title), style = MaterialTheme.typography.headlineMedium)
                }
                OutlinedButton(
                    onClick = { showAddMcp = true },
                    modifier = Modifier.testTag("add_mcp_button")
                ) {
                    Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Text(tr(R.string.mcp_add))
                }
            }
        }

        if (mcpServers.isEmpty()) {
            item {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        tr(R.string.mcp_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(14.dp)
                    )
                }
            }
        } else {
            items(mcpServers, key = { it.id }) { srv ->
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(srv.name, style = MaterialTheme.typography.titleMedium)
                            Text(srv.endpointUrl, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(srv.lastStatus, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                        }
                        Row {
                            IconButton(onClick = { onSyncMcpServer(srv) }) {
                                Icon(Icons.Rounded.Sync, contentDescription = tr(R.string.mcp_sync))
                            }
                            IconButton(
                                onClick = { confirmDeleteMcp = srv },
                                modifier = Modifier.testTag("delete_mcp_${srv.id}")
                            ) {
                                Icon(Icons.Rounded.DeleteOutline, contentDescription = tr(R.string.providers_delete))
                            }
                        }
                    }
                }
            }
        }
        item { Spacer(Modifier.height(16.dp)) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProviderWizardDialog(
    editing: ProviderProfile?,
    existingKeyCount: Int,
    initialForceVision: Boolean,
    defaultModelFor: (ProviderKind) -> String,
    onDismiss: () -> Unit,
    onTestAndFetch: suspend (String?, ProviderKind, String, List<String>) -> ConnectionTestResult,
    onSaveApi: (String, ProviderKind, String, String, List<String>, Boolean, String?, List<String>, Boolean) -> String?,
    onToggleForceVision: (String, Boolean) -> Unit,
    onStartPkce: (android.content.Context, String, ProviderKind, String, String, String, String, String, String) -> String?,
    onStartDevice: (String, ProviderKind, String, String, String, String, String, String) -> String?
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val isEdit = editing != null

    var modeTab by remember { mutableIntStateOf(0) } // 0=API, 1=OAuth
    var kind by remember { mutableStateOf(editing?.kind ?: ProviderKind.NVIDIA_NIM) }
    var name by remember { mutableStateOf(editing?.name ?: kind.displayName) }
    var baseUrl by remember { mutableStateOf(editing?.baseUrl ?: kind.defaultBaseUrl) }
    var model by remember { mutableStateOf(editing?.defaultModel ?: defaultModelFor(kind)) }
    val apiKeyInputs = remember(editing?.id) { mutableStateListOf("") }
    var replaceKeys by remember(editing?.id) { mutableStateOf(false) }

    var clientId by remember { mutableStateOf(editing?.oauthClientId.orEmpty()) }
    var authUrl by remember { mutableStateOf(editing?.oauthAuthEndpoint.orEmpty()) }
    var tokenUrl by remember { mutableStateOf(editing?.oauthTokenEndpoint.orEmpty()) }
    var deviceUrl by remember { mutableStateOf(editing?.oauthDeviceEndpoint.orEmpty()) }
    var scopes by remember { mutableStateOf(editing?.oauthScopes.orEmpty()) }

    var errorMsg by remember { mutableStateOf<String?>(null) }
    var isTesting by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<ConnectionTestResult?>(null) }
    var fetchedModels by remember { mutableStateOf(editing?.availableModels.orEmpty()) }
    var chatOnlyFilter by remember { mutableStateOf(true) }
    var modelSearch by remember { mutableStateOf("") }
    var forceVision by remember(editing?.id, initialForceVision) { mutableStateOf(initialForceVision) }

    val apiKinds = listOf(
        ProviderKind.NVIDIA_NIM,
        ProviderKind.OPENAI,
        ProviderKind.OPENROUTER,
        ProviderKind.GEMINI,
        ProviderKind.ANTHROPIC,
        ProviderKind.OLLAMA,
        ProviderKind.LM_STUDIO,
        ProviderKind.OPENAI_COMPATIBLE
    )
    val oauthKinds = listOf(
        ProviderKind.OPENROUTER,
        ProviderKind.GOOGLE_OAUTH,
        ProviderKind.CUSTOM_OAUTH_PKCE,
        ProviderKind.CUSTOM_DEVICE_CODE
    )

    val urlCheck = remember(baseUrl) { UrlPolicyValidator.validateEndpoint(baseUrl) }
    val displayedModels = remember(fetchedModels, chatOnlyFilter, modelSearch) {
        val base = ModelFilter.filterChatModels(fetchedModels, chatOnlyFilter)
        val q = modelSearch.trim().lowercase()
        if (q.isEmpty()) base else base.filter { q in it.lowercase() }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr(if (isEdit) R.string.wizard_edit_title else R.string.wizard_title)) },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 520.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (!isEdit) {
                    TabRow(selectedTabIndex = modeTab) {
                        Tab(selected = modeTab == 0, onClick = {
                            modeTab = 0
                            kind = apiKinds.first()
                            name = kind.displayName
                            baseUrl = kind.defaultBaseUrl
                            model = defaultModelFor(kind)
                            fetchedModels = emptyList()
                            testResult = null
                            errorMsg = null
                        }, text = { Text(tr(R.string.wizard_tab_api)) })
                        Tab(selected = modeTab == 1, onClick = {
                            modeTab = 1
                            kind = oauthKinds.first()
                            name = kind.displayName
                            baseUrl = kind.defaultBaseUrl
                            model = defaultModelFor(kind)
                            authUrl = if (kind == ProviderKind.OPENROUTER) "https://openrouter.ai/auth" else ""
                            tokenUrl = if (kind == ProviderKind.OPENROUTER) "https://openrouter.ai/api/v1/auth/keys" else ""
                            errorMsg = null
                        }, text = { Text(tr(R.string.wizard_tab_oauth)) })
                    }
                }

                // Wrapped FlowRow so ALL presets (NVIDIA NIM, OpenAI, OpenRouter, Gemini, Anthropic, Ollama, LM Studio, Custom) are visible immediately!
                val chips = if (modeTab == 0) apiKinds else oauthKinds
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    chips.forEach { k ->
                        FilterChip(
                            selected = kind == k,
                            onClick = {
                                kind = k
                                if (!isEdit || name.isBlank()) name = k.displayName
                                baseUrl = k.defaultBaseUrl
                                model = defaultModelFor(k)
                                testResult = null
                                if (k == ProviderKind.OPENROUTER && modeTab == 1) {
                                    authUrl = "https://openrouter.ai/auth"
                                    tokenUrl = "https://openrouter.ai/api/v1/auth/keys"
                                } else if (k == ProviderKind.GOOGLE_OAUTH) {
                                    authUrl = "https://accounts.google.com/o/oauth2/v2/auth"
                                    tokenUrl = "https://oauth2.googleapis.com/token"
                                    scopes = "openid email https://www.googleapis.com/auth/generative-language"
                                }
                            },
                            label = { Text(k.displayName, style = MaterialTheme.typography.labelSmall) }
                        )
                    }
                }

                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(tr(R.string.wizard_name)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = baseUrl,
                    onValueChange = { baseUrl = it },
                    label = { Text(tr(R.string.wizard_base_url)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                if (urlCheck is UrlValidationResult.Valid && urlCheck.isCleartextNonLoopback) {
                    Text(tr(R.string.cleartext_warning), style = MaterialTheme.typography.labelSmall, color = WarningAmber)
                }

                if (modeTab == 0) {
                    Text(
                        tr(R.string.wizard_keys_section),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (isEdit && existingKeyCount > 0) {
                        Text(
                            tr(R.string.wizard_keys_saved_hint, existingKeyCount),
                            style = MaterialTheme.typography.labelSmall,
                            color = SuccessGreen
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(
                                selected = !replaceKeys,
                                onClick = { replaceKeys = false },
                                label = { Text(tr(R.string.wizard_keys_append), style = MaterialTheme.typography.labelSmall) },
                                modifier = Modifier.testTag("wizard_keys_append_chip")
                            )
                            FilterChip(
                                selected = replaceKeys,
                                onClick = { replaceKeys = true },
                                label = { Text(tr(R.string.wizard_keys_replace), style = MaterialTheme.typography.labelSmall) },
                                modifier = Modifier.testTag("wizard_keys_replace_chip")
                            )
                        }
                    }

                    apiKeyInputs.forEachIndexed { idx, value ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            OutlinedTextField(
                                value = value,
                                onValueChange = { apiKeyInputs[idx] = it },
                                label = { Text(tr(R.string.wizard_key_hint, idx + 1)) },
                                visualTransformation = PasswordVisualTransformation(),
                                singleLine = true,
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("wizard_api_key_input_$idx")
                            )
                            if (apiKeyInputs.size > 1) {
                                IconButton(
                                    onClick = { apiKeyInputs.removeAt(idx) },
                                    modifier = Modifier.testTag("wizard_remove_key_$idx")
                                ) {
                                    Icon(
                                        Icons.Rounded.DeleteOutline,
                                        contentDescription = tr(R.string.wizard_key_remove_desc),
                                        tint = DangerRed
                                    )
                                }
                            }
                        }
                    }

                    OutlinedButton(
                        onClick = { apiKeyInputs.add("") },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("wizard_add_key_button")
                    ) {
                        Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(tr(R.string.wizard_add_key))
                    }

                    // Test connection & fetch models directly INSIDE the wizard before saving!
                    OutlinedButton(
                        onClick = {
                            if (isTesting) return@OutlinedButton
                            isTesting = true
                            testResult = null
                            errorMsg = null
                            scope.launch {
                                val res = onTestAndFetch(editing?.id, kind, baseUrl, apiKeyInputs.toList())
                                testResult = res
                                if (res.models.isNotEmpty()) {
                                    val ids = res.models.map(ModelInfo::id)
                                    fetchedModels = ids
                                    val chatModels = ModelFilter.filterChatModels(ids, true)
                                    if (model.isBlank() || (model !in ids && chatModels.isNotEmpty())) {
                                        model = chatModels.firstOrNull() ?: ids.first()
                                    }
                                }
                                isTesting = false
                            }
                        },
                        enabled = !isTesting,
                        modifier = Modifier.fillMaxWidth().testTag("wizard_test_fetch_button")
                    ) {
                        if (isTesting) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(8.dp))
                            Text(tr(R.string.wizard_testing))
                        } else {
                            Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(tr(R.string.wizard_test_fetch))
                        }
                    }

                    testResult?.let { res ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                if (res.success) Icons.Rounded.CheckCircle else Icons.Rounded.ErrorOutline,
                                contentDescription = null,
                                tint = if (res.success) SuccessGreen else DangerRed,
                                modifier = Modifier.size(16.dp)
                            )
                            Text(
                                "${res.message} (${res.latencyMs}ms)",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (res.success) SuccessGreen else DangerRed
                            )
                        }
                    }
                }

                OutlinedTextField(
                    value = model,
                    onValueChange = { model = it },
                    label = { Text(tr(R.string.wizard_model)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                        Text(tr(R.string.wizard_force_vision_label), style = MaterialTheme.typography.bodyMedium)
                        Text(
                            tr(R.string.wizard_force_vision_desc),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = forceVision,
                        onCheckedChange = { checked ->
                            forceVision = checked
                            if (editing != null) onToggleForceVision(editing.id, checked)
                        },
                        modifier = Modifier.testTag("wizard_force_vision_switch")
                    )
                }

                // Interactive fetched model picker with Chat-only toggle + search
                if (fetchedModels.isNotEmpty()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "Models (${displayedModels.size}/${fetchedModels.size})",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            FilterChip(
                                selected = chatOnlyFilter,
                                onClick = { chatOnlyFilter = true },
                                label = { Text(tr(R.string.models_chat_only), style = MaterialTheme.typography.labelSmall) }
                            )
                            FilterChip(
                                selected = !chatOnlyFilter,
                                onClick = { chatOnlyFilter = false },
                                label = { Text(tr(R.string.models_show_all), style = MaterialTheme.typography.labelSmall) }
                            )
                        }
                    }
                    OutlinedTextField(
                        value = modelSearch,
                        onValueChange = { modelSearch = it },
                        placeholder = { Text(tr(R.string.models_search_hint), style = MaterialTheme.typography.labelSmall) },
                        leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null, modifier = Modifier.size(16.dp)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                        modifier = Modifier.fillMaxWidth().heightIn(max = 170.dp)
                    ) {
                        Column(modifier = Modifier.verticalScroll(rememberScrollState()).padding(6.dp)) {
                            displayedModels.take(80).forEach { id ->
                                Surface(
                                    onClick = { model = id },
                                    shape = RoundedCornerShape(8.dp),
                                    color = if (model == id) MaterialTheme.colorScheme.primaryContainer else androidx.compose.ui.graphics.Color.Transparent,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(
                                        text = id,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (model == id) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)
                                    )
                                }
                            }
                        }
                    }
                }

                if (modeTab == 1) {
                    if (kind != ProviderKind.OPENROUTER) {
                        OutlinedTextField(value = clientId, onValueChange = { clientId = it }, label = { Text(tr(R.string.wizard_client_id)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    }
                    if (kind == ProviderKind.CUSTOM_DEVICE_CODE) {
                        OutlinedTextField(value = deviceUrl, onValueChange = { deviceUrl = it }, label = { Text(tr(R.string.wizard_device_url)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    } else {
                        OutlinedTextField(value = authUrl, onValueChange = { authUrl = it }, label = { Text(tr(R.string.wizard_auth_url)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    }
                    OutlinedTextField(value = tokenUrl, onValueChange = { tokenUrl = it }, label = { Text(tr(R.string.wizard_token_url)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = scopes, onValueChange = { scopes = it }, label = { Text(tr(R.string.wizard_scopes)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                }

                errorMsg?.let { Text(it, color = DangerRed, style = MaterialTheme.typography.labelSmall) }
            }
        },
        dismissButton = { OutlinedButton(onClick = onDismiss) { Text(tr(R.string.wizard_cancel)) } },
        confirmButton = {
            Button(onClick = {
                val err = if (modeTab == 0) {
                    onSaveApi(name, kind, baseUrl, model, apiKeyInputs.toList(), replaceKeys, editing?.id, fetchedModels, forceVision)
                } else if (kind == ProviderKind.CUSTOM_DEVICE_CODE) {
                    onStartDevice(name, kind, baseUrl, model, clientId, deviceUrl, tokenUrl, scopes)
                } else {
                    onStartPkce(context, name, kind, baseUrl, model, clientId, authUrl, tokenUrl, scopes)
                }
                if (err != null) errorMsg = err else onDismiss()
            }) {
                Text(
                    when {
                        modeTab == 0 -> tr(R.string.wizard_save)
                        kind == ProviderKind.CUSTOM_DEVICE_CODE -> tr(R.string.wizard_start_device)
                        else -> tr(R.string.wizard_start_oauth)
                    }
                )
            }
        }
    )
}

@Composable
private fun AddMcpDialog(
    onDismiss: () -> Unit,
    onSave: (name: String, url: String, token: String) -> String?
) {
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("http://127.0.0.1:8080/mcp") }
    var token by remember { mutableStateOf("") }
    var err by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr(R.string.mcp_add)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text(tr(R.string.mcp_server_name)) }, singleLine = true)
                OutlinedTextField(value = url, onValueChange = { url = it }, label = { Text(tr(R.string.mcp_endpoint_url)) }, singleLine = true)
                OutlinedTextField(
                    value = token,
                    onValueChange = { token = it },
                    label = { Text(tr(R.string.mcp_bearer_token)) },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true
                )
                err?.let { Text(it, color = DangerRed, style = MaterialTheme.typography.labelSmall) }
            }
        },
        dismissButton = { OutlinedButton(onClick = onDismiss) { Text(tr(R.string.wizard_cancel)) } },
        confirmButton = {
            Button(onClick = {
                val res = onSave(name, url, token)
                if (res != null) err = res else onDismiss()
            }) { Text(tr(R.string.wizard_save)) }
        }
    )
}
