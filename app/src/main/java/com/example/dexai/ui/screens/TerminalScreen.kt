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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.dexai.core.security.ControlTier
import com.example.dexai.terminal.TerminalTabState
import com.example.dexai.ui.tr
import com.example.ui.theme.DangerRed

@Composable
fun TerminalScreen(
    tabs: List<TerminalTabState>,
    activeTabId: String?,
    activeTier: ControlTier,
    onCreateTab: () -> Unit,
    onSelectTab: (String) -> Unit,
    onCloseTab: (String) -> Unit,
    onToggleElevated: (Boolean) -> Unit,
    onClearActive: () -> Unit,
    onRunCommand: (String, String) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val activeTab = tabs.firstOrNull { it.id == activeTabId } ?: tabs.firstOrNull()
    var cmdInput by remember { mutableStateOf("") }
    var historyIdx by remember(activeTab?.id) { mutableIntStateOf(-1) }
    var rightClickMenu by remember { mutableStateOf(false) }
    val scrollState = rememberLazyListState()

    LaunchedEffect(activeTab?.lines?.size) {
        val count = activeTab?.lines?.size ?: 0
        if (count > 0) scrollState.animateScrollToItem(count - 1)
    }

    val clipboard = remember { context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager }

    val copyAll: () -> Unit = {
        runCatching {
            val all = activeTab?.lines?.joinToString("\n") { it.text }.orEmpty()
            clipboard.setPrimaryClip(ClipData.newPlainText("DexAI Terminal", all))
        }
    }
    val paste: () -> Unit = {
        runCatching {
            val clip = clipboard.primaryClip
            if (clip != null && clip.itemCount > 0) {
                val text = clip.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                cmdInput += text
            }
        }
    }

    Column(modifier = modifier.fillMaxSize()) {
        // Multi-tab bar + actions
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            tabs.forEach { tab ->
                Surface(
                    onClick = { onSelectTab(tab.id) },
                    shape = RoundedCornerShape(10.dp),
                    color = if (tab.id == activeTab?.id) MaterialTheme.colorScheme.primaryContainer
                    else MaterialTheme.colorScheme.surfaceVariant,
                    border = BorderStroke(
                        1.dp,
                        if (tab.id == activeTab?.id) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
                    )
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(start = 12.dp, end = 4.dp)
                    ) {
                        Text(
                            tab.title,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        IconButton(onClick = { onCloseTab(tab.id) }) {
                            Icon(Icons.Rounded.Close, contentDescription = "Close tab", modifier = Modifier.size(16.dp))
                        }
                    }
                }
            }
            IconButton(
                onClick = onCreateTab,
                modifier = Modifier.testTag("terminal_new_tab_button")
            ) {
                Icon(Icons.Rounded.Add, contentDescription = tr(R.string.terminal_new_tab))
            }

            if (activeTab != null) {
                FilterChip(
                    selected = activeTab.useElevatedTier,
                    onClick = { onToggleElevated(!activeTab.useElevatedTier) },
                    label = {
                        Text(
                            if (activeTab.useElevatedTier) tr(R.string.terminal_elevated_badge, activeTier.level)
                            else tr(R.string.terminal_sandbox_badge),
                            style = MaterialTheme.typography.labelSmall
                        )
                    }
                )
            }
            IconButton(onClick = copyAll) {
                Icon(Icons.Rounded.ContentCopy, contentDescription = tr(R.string.terminal_copy_all), modifier = Modifier.size(18.dp))
            }
            IconButton(onClick = paste) {
                Icon(Icons.Rounded.ContentPaste, contentDescription = tr(R.string.terminal_paste), modifier = Modifier.size(18.dp))
            }
            IconButton(onClick = onClearActive) {
                Icon(Icons.Rounded.DeleteSweep, contentDescription = tr(R.string.terminal_clear), modifier = Modifier.size(18.dp))
            }
        }

        // Scrollback output buffer with right-click context menu
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = 8.dp)
        ) {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.background,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(activeTab?.id) {
                        awaitPointerEventScope {
                            while (true) {
                                val event = awaitPointerEvent()
                                if (event.type == PointerEventType.Press && event.buttons.isSecondaryPressed) {
                                    rightClickMenu = true
                                }
                            }
                        }
                    }
            ) {
                LazyColumn(
                    state = scrollState,
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    items(activeTab?.lines.orEmpty(), key = { it.id }) { line ->
                        Text(
                            text = line.text,
                            style = MaterialTheme.typography.labelLarge,
                            color = when {
                                line.isCommand -> MaterialTheme.colorScheme.primary
                                line.isError -> DangerRed
                                else -> MaterialTheme.colorScheme.onBackground
                            }
                        )
                    }
                }
            }
            DropdownMenu(expanded = rightClickMenu, onDismissRequest = { rightClickMenu = false }) {
                DropdownMenuItem(text = { Text(tr(R.string.terminal_copy_all)) }, onClick = { copyAll(); rightClickMenu = false })
                DropdownMenuItem(text = { Text(tr(R.string.terminal_paste)) }, onClick = { paste(); rightClickMenu = false })
                DropdownMenuItem(text = { Text(tr(R.string.terminal_clear)) }, onClick = { onClearActive(); rightClickMenu = false })
            }
        }

        // Command input with Up/Down history + Enter execution
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedTextField(
                value = cmdInput,
                onValueChange = { cmdInput = it },
                singleLine = true,
                placeholder = { Text(tr(R.string.terminal_input_placeholder), style = MaterialTheme.typography.labelLarge) },
                textStyle = MaterialTheme.typography.labelLarge,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .weight(1f)
                    .testTag("terminal_command_input")
                    .onPreviewKeyEvent { ev ->
                        if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        val hist = activeTab?.history.orEmpty()
                        when (ev.key) {
                            Key.Enter -> {
                                if (activeTab != null && cmdInput.isNotBlank()) {
                                    onRunCommand(activeTab.id, cmdInput)
                                    cmdInput = ""
                                    historyIdx = -1
                                }
                                true
                            }
                            Key.DirectionUp -> {
                                if (hist.isNotEmpty()) {
                                    val next = if (historyIdx == -1) hist.lastIndex else (historyIdx - 1).coerceAtLeast(0)
                                    historyIdx = next
                                    cmdInput = hist[next]
                                }
                                true
                            }
                            Key.DirectionDown -> {
                                if (historyIdx != -1) {
                                    val next = historyIdx + 1
                                    if (next > hist.lastIndex) {
                                        historyIdx = -1
                                        cmdInput = ""
                                    } else {
                                        historyIdx = next
                                        cmdInput = hist[next]
                                    }
                                }
                                true
                            }
                            else -> false
                        }
                    }
            )
            IconButton(
                onClick = {
                    if (activeTab != null && cmdInput.isNotBlank()) {
                        onRunCommand(activeTab.id, cmdInput)
                        cmdInput = ""
                        historyIdx = -1
                    }
                },
                modifier = Modifier
                    .size(48.dp)
                    .testTag("terminal_run_button")
            ) {
                Icon(Icons.Rounded.PlayArrow, contentDescription = tr(R.string.terminal_run), tint = MaterialTheme.colorScheme.primary)
            }
        }
    }
}
