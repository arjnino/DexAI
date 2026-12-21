package com.example.dexai.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.dexai.core.protocol.ConnectionTestResult
import com.example.dexai.core.protocol.DeviceCodeResponse
import com.example.dexai.core.protocol.ProviderKind
import com.example.dexai.core.protocol.ProviderProfile
import com.example.dexai.core.security.UrlPolicyValidator
import com.example.dexai.core.security.UrlValidationResult
import com.example.dexai.data.McpServerEntity
import com.example.ui.theme.DangerRed
import com.example.ui.theme.SuccessGreen
import com.example.ui.theme.WarningAmber

@Composable
fun ProvidersScreen(
    providers: List<ProviderProfile>,
    testResults: Map<String, ConnectionTestResult>,
    mcpServers: List<McpServerEntity>,
    deviceCodeState: DeviceCodeResponse?,
    hasCredential: (ProviderProfile) -> Boolean,
    defaultModelFor: (ProviderKind) -> String,
    onSaveApiProvider: (name: String, kind: ProviderKind, baseUrl: String, model: String, key: String) -> String?,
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
    var showAddMcp by remember { mutableStateOf(false) }

    if (deviceCodeState != null) {
        AlertDialog(
            onDismissRequest = onDismissDeviceCode,
            title = { Text("Device Code Sign-In") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Visit:", style = MaterialTheme.typography.labelSmall)
                    Text(deviceCodeState.verificationUri, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    Text("Enter code:", style = MaterialTheme.typography.labelSmall)
                    Surface(shape = RoundedCornerShape(10.dp), color = MaterialTheme.colorScheme.surfaceVariant) {
                        Text(
                            deviceCodeState.userCode,
                            style = MaterialTheme.typography.headlineMedium,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
                        )
                    }
                    Text("Waiting for authorization…", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            confirmButton = { OutlinedButton(onClick = onDismissDeviceCode) { Text(stringResource(R.string.wizard_cancel)) } }
        )
    }

    if (showAddWizard) {
        AddProviderWizardDialog(
            defaultModelFor = defaultModelFor,
            onDismiss = { showAddWizard = false },
            onSaveApi = onSaveApiProvider,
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
                Text(stringResource(R.string.providers_title), style = MaterialTheme.typography.headlineMedium)
                Button(
                    onClick = { showAddWizard = true },
                    modifier = Modifier.testTag("add_provider_button")
                ) {
                    Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Text(stringResource(R.string.providers_add))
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
                        stringResource(R.string.providers_empty),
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
                                    "${p.kind.displayName} • ${p.authMode.name} • ${stringResource(R.string.providers_fallback_label, p.fallbackPriority + 1)}",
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
                                IconButton(onClick = { onDeleteProvider(p.id) }) {
                                    Icon(Icons.Rounded.DeleteOutline, contentDescription = stringResource(R.string.providers_delete), modifier = Modifier.size(18.dp))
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
                            Text(
                                if (hasKey) stringResource(R.string.providers_key_stored) else stringResource(R.string.providers_key_missing),
                                style = MaterialTheme.typography.labelSmall,
                                color = if (hasKey) SuccessGreen else WarningAmber
                            )
                            Text("• ${p.defaultModel}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (p.availableModels.isNotEmpty()) {
                            Text(
                                "Fetched models (${p.availableModels.size}): ${p.availableModels.take(4).joinToString(", ")}",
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
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { onTestProvider(p) }) {
                                Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                                Text(stringResource(R.string.providers_test))
                            }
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
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.Rounded.Extension, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Text(stringResource(R.string.mcp_title), style = MaterialTheme.typography.headlineMedium)
                }
                OutlinedButton(
                    onClick = { showAddMcp = true },
                    modifier = Modifier.testTag("add_mcp_button")
                ) {
                    Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Text(stringResource(R.string.mcp_add))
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
                        stringResource(R.string.mcp_empty),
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
                                Icon(Icons.Rounded.Sync, contentDescription = stringResource(R.string.mcp_sync))
                            }
                            IconButton(onClick = { onDeleteMcpServer(srv.id) }) {
                                Icon(Icons.Rounded.DeleteOutline, contentDescription = stringResource(R.string.providers_delete))
                            }
                        }
                    }
                }
            }
        }
        item { Spacer(Modifier.height(16.dp)) }
    }
}

@Composable
private fun AddProviderWizardDialog(
    defaultModelFor: (ProviderKind) -> String,
    onDismiss: () -> Unit,
    onSaveApi: (String, ProviderKind, String, String, String) -> String?,
    onStartPkce: (android.content.Context, String, ProviderKind, String, String, String, String, String, String) -> String?,
    onStartDevice: (String, ProviderKind, String, String, String, String, String, String) -> String?
) {
    val context = LocalContext.current
    var modeTab by remember { mutableIntStateOf(0) } // 0=API, 1=OAuth
    var kind by remember { mutableStateOf(ProviderKind.OPENAI_COMPATIBLE) }
    var name by remember { mutableStateOf(kind.displayName) }
    var baseUrl by remember { mutableStateOf(kind.defaultBaseUrl) }
    var model by remember { mutableStateOf(defaultModelFor(kind)) }
    var apiKey by remember { mutableStateOf("") }

    var clientId by remember { mutableStateOf("") }
    var authUrl by remember { mutableStateOf("") }
    var tokenUrl by remember { mutableStateOf("") }
    var deviceUrl by remember { mutableStateOf("") }
    var scopes by remember { mutableStateOf("") }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    val apiKinds = listOf(
        ProviderKind.OPENAI_COMPATIBLE,
        ProviderKind.ANTHROPIC,
        ProviderKind.GEMINI,
        ProviderKind.OPENROUTER,
        ProviderKind.OLLAMA,
        ProviderKind.LM_STUDIO
    )
    val oauthKinds = listOf(
        ProviderKind.OPENROUTER,
        ProviderKind.GOOGLE_OAUTH,
        ProviderKind.CUSTOM_OAUTH_PKCE,
        ProviderKind.CUSTOM_DEVICE_CODE
    )

    val urlCheck = remember(baseUrl) { UrlPolicyValidator.validateEndpoint(baseUrl) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.wizard_title)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                TabRow(selectedTabIndex = modeTab) {
                    Tab(selected = modeTab == 0, onClick = {
                        modeTab = 0
                        kind = apiKinds.first()
                        name = kind.displayName
                        baseUrl = kind.defaultBaseUrl
                        model = defaultModelFor(kind)
                        errorMsg = null
                    }, text = { Text(stringResource(R.string.wizard_tab_api)) })
                    Tab(selected = modeTab == 1, onClick = {
                        modeTab = 1
                        kind = oauthKinds.first()
                        name = kind.displayName
                        baseUrl = kind.defaultBaseUrl
                        model = defaultModelFor(kind)
                        authUrl = if (kind == ProviderKind.OPENROUTER) "https://openrouter.ai/auth" else ""
                        tokenUrl = if (kind == ProviderKind.OPENROUTER) "https://openrouter.ai/api/v1/auth/keys" else ""
                        errorMsg = null
                    }, text = { Text(stringResource(R.string.wizard_tab_oauth)) })
                }

                val chips = if (modeTab == 0) apiKinds else oauthKinds
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    chips.forEach { k ->
                        FilterChip(
                            selected = kind == k,
                            onClick = {
                                kind = k
                                name = k.displayName
                                baseUrl = k.defaultBaseUrl
                                model = defaultModelFor(k)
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

                OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text(stringResource(R.string.wizard_name)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = baseUrl, onValueChange = { baseUrl = it }, label = { Text(stringResource(R.string.wizard_base_url)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                if (urlCheck is UrlValidationResult.Valid && urlCheck.isCleartextNonLoopback) {
                    Text(stringResource(R.string.cleartext_warning), style = MaterialTheme.typography.labelSmall, color = WarningAmber)
                }
                OutlinedTextField(value = model, onValueChange = { model = it }, label = { Text(stringResource(R.string.wizard_model)) }, singleLine = true, modifier = Modifier.fillMaxWidth())

                if (modeTab == 0) {
                    OutlinedTextField(
                        value = apiKey,
                        onValueChange = { apiKey = it },
                        label = { Text(stringResource(R.string.wizard_api_key)) },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                } else {
                    if (kind != ProviderKind.OPENROUTER) {
                        OutlinedTextField(value = clientId, onValueChange = { clientId = it }, label = { Text(stringResource(R.string.wizard_client_id)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    }
                    if (kind == ProviderKind.CUSTOM_DEVICE_CODE) {
                        OutlinedTextField(value = deviceUrl, onValueChange = { deviceUrl = it }, label = { Text(stringResource(R.string.wizard_device_url)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    } else {
                        OutlinedTextField(value = authUrl, onValueChange = { authUrl = it }, label = { Text(stringResource(R.string.wizard_auth_url)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    }
                    OutlinedTextField(value = tokenUrl, onValueChange = { tokenUrl = it }, label = { Text(stringResource(R.string.wizard_token_url)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = scopes, onValueChange = { scopes = it }, label = { Text(stringResource(R.string.wizard_scopes)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                }

                errorMsg?.let { Text(it, color = DangerRed, style = MaterialTheme.typography.labelSmall) }
            }
        },
        dismissButton = { OutlinedButton(onClick = onDismiss) { Text(stringResource(R.string.wizard_cancel)) } },
        confirmButton = {
            Button(onClick = {
                val err = if (modeTab == 0) {
                    onSaveApi(name, kind, baseUrl, model, apiKey)
                } else if (kind == ProviderKind.CUSTOM_DEVICE_CODE) {
                    onStartDevice(name, kind, baseUrl, model, clientId, deviceUrl, tokenUrl, scopes)
                } else {
                    onStartPkce(context, name, kind, baseUrl, model, clientId, authUrl, tokenUrl, scopes)
                }
                if (err != null) errorMsg = err else onDismiss()
            }) {
                Text(
                    when {
                        modeTab == 0 -> stringResource(R.string.wizard_save)
                        kind == ProviderKind.CUSTOM_DEVICE_CODE -> stringResource(R.string.wizard_start_device)
                        else -> stringResource(R.string.wizard_start_oauth)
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
        title = { Text(stringResource(R.string.mcp_add)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("Server Name") }, singleLine = true)
                OutlinedTextField(value = url, onValueChange = { url = it }, label = { Text("MCP HTTP Endpoint") }, singleLine = true)
                OutlinedTextField(
                    value = token,
                    onValueChange = { token = it },
                    label = { Text("Bearer Token (optional, Keystore)") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true
                )
                err?.let { Text(it, color = DangerRed, style = MaterialTheme.typography.labelSmall) }
            }
        },
        dismissButton = { OutlinedButton(onClick = onDismiss) { Text(stringResource(R.string.wizard_cancel)) } },
        confirmButton = {
            Button(onClick = {
                val res = onSave(name, url, token)
                if (res != null) err = res else onDismiss()
            }) { Text(stringResource(R.string.wizard_save)) }
        }
    )
}
