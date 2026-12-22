package com.example.dexai.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Science
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.dexai.agent.AgentRuntimeState
import com.example.dexai.agent.PendingConfirmation
import com.example.dexai.core.protocol.ModelFilter
import com.example.dexai.core.protocol.ProviderProfile
import com.example.dexai.data.MessageEntity
import com.example.dexai.data.SessionEntity
import com.example.dexai.ui.tr
import com.example.ui.theme.DangerRed
import com.example.ui.theme.WarningAmber

@Composable
fun AgentScreen(
    sessions: List<SessionEntity>,
    activeSessionId: String?,
    messages: List<MessageEntity>,
    providers: List<ProviderProfile>,
    hasUsableProvider: Boolean = providers.isNotEmpty(),
    selectedProviderId: String?,
    selectedModelOverride: String?,
    agentState: AgentRuntimeState,
    activeDisplayLabel: String,
    isSandboxWindow: Boolean = false,
    onNewSession: () -> Unit,
    onSelectSession: (SessionEntity) -> Unit,
    onDeleteSession: (String) -> Unit,
    onSelectProviderModel: (String?, String?) -> Unit,
    onSendPrompt: (String) -> Unit,
    onRetryLastPrompt: () -> Unit = {},
    onContinueResponse: () -> Unit = {},
    onOpenSandbox: () -> Unit = {},
    onResolveConfirmation: (Boolean) -> Unit,
    onOpenProviders: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var inputValue by remember { mutableStateOf(TextFieldValue("")) }
    var isSending by remember { mutableStateOf(false) }
    var lastSendAtMs by remember { mutableLongStateOf(0L) }
    var showHistory by remember { mutableStateOf(false) }
    var showModelDialog by remember { mutableStateOf(false) }
    var confirmDeleteSession by remember { mutableStateOf<SessionEntity?>(null) }
    val listState = rememberLazyListState()

    val activeSession = sessions.firstOrNull { it.id == activeSessionId }

    LaunchedEffect(agentState.isRunning) {
        if (!agentState.isRunning) {
            isSending = false
        }
    }

    LaunchedEffect(isSending) {
        if (isSending) {
            kotlinx.coroutines.delay(900L)
            if (!agentState.isRunning) isSending = false
        }
    }

    val dispatchPrompt: () -> Unit = {
        val now = System.currentTimeMillis()
        val payload = inputValue.text.trim()
        if (payload.isNotEmpty() && !agentState.isRunning && !isSending && now - lastSendAtMs >= 600L) {
            isSending = true
            lastSendAtMs = now
            inputValue = TextFieldValue("")
            onSendPrompt(payload)
        }
    }

    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) {
            listState.animateScrollToItem(messages.lastIndex)
        }
    }

    agentState.pendingConfirmation?.let { pending ->
        RiskConfirmationDialog(
            pending = pending,
            onAllow = { onResolveConfirmation(true) },
            onDeny = { onResolveConfirmation(false) }
        )
    }

    confirmDeleteSession?.let { target ->
        AlertDialog(
            onDismissRequest = { confirmDeleteSession = null },
            icon = { Icon(Icons.Rounded.Warning, contentDescription = null, tint = DangerRed) },
            title = { Text(tr(R.string.confirm_delete_session_title)) },
            text = { Text(tr(R.string.confirm_delete_session_body, target.title)) },
            dismissButton = {
                OutlinedButton(onClick = { confirmDeleteSession = null }) {
                    Text(tr(R.string.wizard_cancel))
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        onDeleteSession(target.id)
                        confirmDeleteSession = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = DangerRed)
                ) {
                    Text(tr(R.string.confirm_delete_action))
                }
            }
        )
    }

    if (showModelDialog) {
        ModelPickerDialog(
            providers = providers,
            selectedProviderId = selectedProviderId,
            selectedModelOverride = selectedModelOverride,
            onSelect = { pid, m ->
                onSelectProviderModel(pid, m)
                showModelDialog = false
            },
            onDismiss = { showModelDialog = false }
        )
    }

    if (showHistory) {
        AlertDialog(
            onDismissRequest = { showHistory = false },
            title = { Text(tr(R.string.agent_history)) },
            text = {
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.heightIn(max = 380.dp)
                ) {
                    items(sessions, key = { it.id }) { s ->
                        Surface(
                            onClick = {
                                onSelectSession(s)
                                showHistory = false
                            },
                            shape = MaterialTheme.shapes.medium,
                            color = if (s.id == activeSessionId) MaterialTheme.colorScheme.primaryContainer
                            else MaterialTheme.colorScheme.surfaceVariant,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        s.title,
                                        style = MaterialTheme.typography.titleMedium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        "${s.status} • display #${s.targetDisplayId} • ${s.inputTokens + s.outputTokens} tok",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                IconButton(onClick = { confirmDeleteSession = s }) {
                                    Icon(
                                        Icons.Rounded.DeleteOutline,
                                        contentDescription = tr(R.string.agent_delete_session),
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                Button(onClick = { showHistory = false }) { Text("OK") }
            }
        )
    }

    Column(modifier = modifier.fillMaxSize()) {
        // Session bar + per-task model selector
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            IconButton(
                onClick = { showHistory = true },
                modifier = Modifier.testTag("history_button")
            ) {
                Icon(Icons.Rounded.History, contentDescription = tr(R.string.agent_history))
            }
            if (!isSandboxWindow) {
                IconButton(
                    onClick = onNewSession,
                    modifier = Modifier.testTag("new_session_button")
                ) {
                    Icon(Icons.Rounded.Add, contentDescription = tr(R.string.agent_new_session))
                }
            }

            Box(modifier = Modifier.weight(1f)) {
                val activeProvider = providers.firstOrNull { it.id == selectedProviderId } ?: providers.firstOrNull()
                val label = activeProvider?.let {
                    "${it.name}: ${selectedModelOverride ?: it.defaultModel}"
                } ?: "Select provider"
                FilterChip(
                    selected = activeProvider != null,
                    onClick = {
                        if (providers.isEmpty()) onOpenProviders() else showModelDialog = true
                    },
                    leadingIcon = {
                        Icon(Icons.Rounded.Memory, contentDescription = null, modifier = Modifier.size(16.dp))
                    },
                    label = {
                        Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelSmall)
                    },
                    modifier = Modifier.testTag("model_selector_chip")
                )
            }

            if (!isSandboxWindow) {
                IconButton(
                    onClick = onOpenSandbox,
                    modifier = Modifier.testTag("open_sandbox_button")
                ) {
                    Icon(Icons.Rounded.Science, contentDescription = tr(R.string.agent_open_sandbox), tint = WarningAmber)
                }
            }
        }

        // Token & cost readout
        if (activeSession != null) {
            Text(
                text = tr(
                    R.string.agent_tokens_cost,
                    activeSession.inputTokens,
                    activeSession.outputTokens,
                    activeSession.estimatedCostUsd
                ),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp)
            )
        }

        // No-provider or missing-API-key guidance banner
        if (!hasUsableProvider) {
            Surface(
                onClick = onOpenProviders,
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f),
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.4f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp)
                    .testTag("no_provider_banner")
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(Icons.Rounded.Warning, contentDescription = null, tint = WarningAmber, modifier = Modifier.size(20.dp))
                    Text(
                        text = tr(if (providers.isEmpty()) R.string.agent_no_provider_banner else R.string.agent_no_key_banner),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                }
            }
        }

        // Parallel sub-tasks strip
        if (agentState.subTasks.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = tr(R.string.agent_parallel_subtasks),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.align(Alignment.CenterVertically)
                )
                agentState.subTasks.forEach { st ->
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
                    ) {
                        Text(
                            text = "${st.title} (${st.status})",
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                }
            }
        }

        // Conversation / Plan-Act-Observe stream
        if (messages.isEmpty()) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(24.dp),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = MaterialTheme.colorScheme.primaryContainer,
                        modifier = Modifier.size(64.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                Icons.Rounded.Shield,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(32.dp)
                            )
                        }
                    }
                    Text(
                        text = tr(R.string.agent_empty_title),
                        style = MaterialTheme.typography.headlineMedium,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                    Text(
                        text = tr(R.string.agent_empty_subtitle),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant
                    ) {
                        Text(
                            text = "Target: $activeDisplayLabel",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                        )
                    }
                }
            }
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                items(messages, key = { it.id }) { msg ->
                    val isLast = msg.id == messages.lastOrNull()?.id
                    val isActiveStream = agentState.isRunning && msg.statusTag == "STREAMING" && isLast
                    MessageCard(
                        msg = msg,
                        showRetry = msg.statusTag == "ERROR" && !agentState.isRunning,
                        showContinue = msg.statusTag == "TRUNCATED" && isLast && !agentState.isRunning,
                        streamingHint = if (isActiveStream) {
                            val detail = agentState.phaseDetail.ifBlank { "Waiting for model…" }
                            if (agentState.elapsedSeconds > 0) "$detail • ${agentState.elapsedSeconds}s" else detail
                        } else null,
                        onCopy = {
                            runCatching {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                cm.setPrimaryClip(ClipData.newPlainText("DexAI", msg.content))
                            }
                        },
                        onRerun = { onSendPrompt(msg.content) },
                        onRetry = onRetryLastPrompt,
                        onContinue = onContinueResponse,
                        onOpenProviders = onOpenProviders
                    )
                }
            }
        }

        // Prompt composer with hardware keyboard Ctrl+Enter shortcut
        Surface(
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 2.dp,
            border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outline)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = inputValue,
                    onValueChange = { inputValue = it },
                    placeholder = { Text(tr(R.string.agent_prompt_placeholder), style = MaterialTheme.typography.bodyMedium) },
                    maxLines = 6,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier
                        .weight(1f)
                        .testTag("agent_prompt_input")
                        .onPreviewKeyEvent { ev ->
                            val isEnterKey = ev.key == Key.Enter || ev.key == Key.NumPadEnter
                            if (!isEnterKey) return@onPreviewKeyEvent false
                            when (ev.type) {
                                KeyEventType.KeyDown -> {
                                    if (ev.isShiftPressed) {
                                        if (ev.nativeKeyEvent.repeatCount == 0) {
                                            val cur = inputValue
                                            val start = cur.selection.min.coerceIn(0, cur.text.length)
                                            val end = cur.selection.max.coerceIn(start, cur.text.length)
                                            val nextText = cur.text.substring(0, start) + "\n" + cur.text.substring(end)
                                            inputValue = TextFieldValue(
                                                text = nextText,
                                                selection = TextRange(start + 1)
                                            )
                                        }
                                        true
                                    } else if (!ev.isAltPressed && ev.nativeKeyEvent.repeatCount == 0) {
                                        dispatchPrompt()
                                        true
                                    } else {
                                        !ev.isAltPressed
                                    }
                                }
                                KeyEventType.KeyUp -> !ev.isAltPressed
                                else -> false
                            }
                        }
                )
                FilledIconButton(
                    onClick = dispatchPrompt,
                    enabled = inputValue.text.isNotBlank() && !agentState.isRunning && !isSending,
                    modifier = Modifier
                        .size(52.dp)
                        .testTag("agent_send_button")
                ) {
                    Icon(
                        Icons.AutoMirrored.Rounded.Send,
                        contentDescription = tr(R.string.agent_send)
                    )
                }
            }
        }
    }
}

@Composable
private fun ModelPickerDialog(
    providers: List<ProviderProfile>,
    selectedProviderId: String?,
    selectedModelOverride: String?,
    onSelect: (String, String) -> Unit,
    onDismiss: () -> Unit
) {
    var chatOnly by remember { mutableStateOf(true) }
    var search by remember { mutableStateOf("") }

    val entries = remember(providers, chatOnly, search) {
        val q = search.trim().lowercase()
        providers.flatMap { p ->
            val raw = (listOf(p.defaultModel) + p.availableModels).distinct()
            val filtered = ModelFilter.filterChatModels(raw, chatOnly)
                .let { list -> if (p.defaultModel !in list) listOf(p.defaultModel) + list else list }
                .filter { q.isEmpty() || q in it.lowercase() || q in p.name.lowercase() }
            filtered.map { m -> p to m }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Select Provider & Model") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(
                        selected = chatOnly,
                        onClick = { chatOnly = true },
                        label = { Text(tr(R.string.models_chat_only), style = MaterialTheme.typography.labelSmall) }
                    )
                    FilterChip(
                        selected = !chatOnly,
                        onClick = { chatOnly = false },
                        label = { Text(tr(R.string.models_show_all), style = MaterialTheme.typography.labelSmall) }
                    )
                }
                OutlinedTextField(
                    value = search,
                    onValueChange = { search = it },
                    placeholder = { Text(tr(R.string.models_search_hint), style = MaterialTheme.typography.labelSmall) },
                    leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null, modifier = Modifier.size(16.dp)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                LazyColumn(
                    modifier = Modifier.heightIn(max = 320.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    items(entries, key = { "${it.first.id}:${it.second}" }) { (p, m) ->
                        val active = p.id == selectedProviderId && (selectedModelOverride ?: p.defaultModel) == m
                        Surface(
                            onClick = { onSelect(p.id, m) },
                            shape = RoundedCornerShape(10.dp),
                            color = if (active) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                                Text(
                                    text = m,
                                    style = MaterialTheme.typography.labelLarge,
                                    color = if (active) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = p.name,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            OutlinedButton(onClick = onDismiss) { Text(tr(R.string.wizard_cancel)) }
        }
    )
}

@Composable
private fun MessageCard(
    msg: MessageEntity,
    showRetry: Boolean = false,
    showContinue: Boolean = false,
    streamingHint: String? = null,
    onCopy: () -> Unit,
    onRerun: () -> Unit,
    onRetry: () -> Unit = {},
    onContinue: () -> Unit = {},
    onOpenProviders: () -> Unit = {}
) {
    var contextMenuOpen by remember { mutableStateOf(false) }

    val (bg, border, labelColor) = when {
        msg.statusTag == "ERROR" -> Triple(MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f), DangerRed.copy(alpha = 0.6f), DangerRed)
        msg.statusTag == "TRUNCATED" -> Triple(MaterialTheme.colorScheme.surface, WarningAmber.copy(alpha = 0.7f), WarningAmber)
        msg.statusTag == "NO_PROVIDER" -> Triple(MaterialTheme.colorScheme.surface, WarningAmber.copy(alpha = 0.7f), WarningAmber)
        msg.role == "USER" -> Triple(MaterialTheme.colorScheme.primaryContainer, MaterialTheme.colorScheme.primary.copy(alpha = 0.4f), MaterialTheme.colorScheme.onPrimaryContainer)
        msg.role == "TOOL" -> Triple(MaterialTheme.colorScheme.surfaceVariant, MaterialTheme.colorScheme.outline, MaterialTheme.colorScheme.primary)
        msg.role == "PLAN" -> Triple(MaterialTheme.colorScheme.surface, WarningAmber.copy(alpha = 0.45f), WarningAmber)
        else -> Triple(MaterialTheme.colorScheme.surface, MaterialTheme.colorScheme.outline, MaterialTheme.colorScheme.secondary)
    }

    Box {
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = bg,
            border = BorderStroke(1.dp, border),
            modifier = Modifier
                .fillMaxWidth()
                .pointerInput(msg.id) {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent()
                            if (event.type == PointerEventType.Press && event.buttons.isSecondaryPressed) {
                                contextMenuOpen = true
                            }
                        }
                    }
                }
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        if (msg.role == "TOOL") {
                            Icon(Icons.Rounded.Build, contentDescription = null, tint = labelColor, modifier = Modifier.size(14.dp))
                        }
                        Text(
                            text = if (msg.toolName != null) "TOOL • ${msg.toolName}" else msg.role,
                            style = MaterialTheme.typography.labelSmall,
                            color = labelColor
                        )
                    }
                    msg.displayTag?.let {
                        Text(
                            text = it.take(36),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                if (msg.content.isBlank() && streamingHint != null) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        Text(
                            text = streamingHint,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                } else {
                    Text(
                        text = msg.content.ifBlank { "…" },
                        style = if (msg.role == "TOOL") MaterialTheme.typography.labelLarge else MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    if (streamingHint != null) {
                        Text(
                            text = streamingHint,
                            style = MaterialTheme.typography.labelSmall,
                            color = WarningAmber
                        )
                    }
                    if (msg.statusTag == "NO_PROVIDER") {
                        OutlinedButton(
                            onClick = onOpenProviders,
                            modifier = Modifier.testTag("msg_open_providers_button")
                        ) {
                            Text(tr(R.string.agent_open_providers_btn))
                        }
                    }
                    if (showRetry) {
                        OutlinedButton(
                            onClick = onRetry,
                            modifier = Modifier.testTag("msg_retry_button")
                        ) {
                            Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(tr(R.string.agent_retry_btn))
                        }
                    }
                    if (showContinue) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = tr(R.string.agent_truncated_badge),
                                style = MaterialTheme.typography.labelSmall,
                                color = WarningAmber
                            )
                            OutlinedButton(
                                onClick = onContinue,
                                modifier = Modifier.testTag("msg_continue_button")
                            ) {
                                Text(tr(R.string.agent_continue_btn))
                            }
                        }
                    }
                }
            }
        }
        DropdownMenu(expanded = contextMenuOpen, onDismissRequest = { contextMenuOpen = false }) {
            DropdownMenuItem(
                text = { Text(tr(R.string.agent_copy_msg)) },
                onClick = { onCopy(); contextMenuOpen = false }
            )
            if (msg.role == "USER") {
                DropdownMenuItem(
                    text = { Text(tr(R.string.agent_rerun_msg)) },
                    onClick = { onRerun(); contextMenuOpen = false }
                )
            }
        }
    }
}

@Composable
private fun RiskConfirmationDialog(
    pending: PendingConfirmation,
    onAllow: () -> Unit,
    onDeny: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDeny,
        icon = { Icon(Icons.Rounded.Warning, contentDescription = null, tint = DangerRed) },
        title = { Text(tr(R.string.agent_confirm_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Tool: ${pending.toolName}", style = MaterialTheme.typography.titleMedium)
                Text("Risk: ${pending.riskCategory.name} • Tier ${pending.tier.level}", style = MaterialTheme.typography.labelSmall, color = WarningAmber)
                Text(pending.displayTag, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        pending.argsPreview,
                        style = MaterialTheme.typography.labelLarge,
                        modifier = Modifier.padding(10.dp)
                    )
                }
            }
        },
        dismissButton = {
            OutlinedButton(
                onClick = onDeny,
                modifier = Modifier.testTag("confirm_deny_button")
            ) {
                Text(tr(R.string.agent_confirm_deny))
            }
        },
        confirmButton = {
            Button(
                onClick = onAllow,
                colors = ButtonDefaults.buttonColors(containerColor = DangerRed),
                modifier = Modifier.testTag("confirm_allow_button")
            ) {
                Spacer(Modifier.width(2.dp))
                Text(tr(R.string.agent_confirm_allow))
            }
        }
    )
}
