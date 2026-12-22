package com.example.dexai.terminal

import com.example.dexai.core.security.ControlTier
import com.example.dexai.core.security.WorkspacePathGuard
import com.example.dexai.control.ElevatedShellRunner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

data class ShellResult(
    val exitCode: Int,
    val output: String,
    val newCwd: File
)

object WorkspaceShellExecutor {
    private val ansiRegex = Regex("""\u001B\[[0-?]*[ -/]*[@-~]""")

    suspend fun execute(workspaceRoot: File, currentCwd: File, command: String): ShellResult =
        withContext(Dispatchers.IO) {
            val trimmed = command.trim()
            if (trimmed.isEmpty()) return@withContext ShellResult(0, "", currentCwd)

            // Handle built-in cd cleanly while enforcing workspace confinement
            if (trimmed == "cd" || trimmed.startsWith("cd ")) {
                val targetArg = trimmed.removePrefix("cd").trim().ifBlank { "." }
                return@withContext runCatching {
                    val resolved = WorkspacePathGuard.resolveSafe(workspaceRoot, if (targetArg.startsWith("/")) targetArg else File(currentCwd, targetArg).path)
                    if (resolved.exists() && resolved.isDirectory) {
                        ShellResult(0, "", resolved)
                    } else {
                        ShellResult(1, "cd: $targetArg: No such directory", currentCwd)
                    }
                }.getOrElse { err ->
                    ShellResult(1, "cd: ${err.message}", currentCwd)
                }
            }

            runCatching {
                val shellBin = if (File("/system/bin/sh").exists()) "/system/bin/sh" else "/bin/sh"
                val pb = ProcessBuilder(shellBin, "-c", trimmed)
                    .directory(currentCwd)
                    .redirectErrorStream(true)
                pb.environment()["HOME"] = workspaceRoot.absolutePath
                pb.environment()["WORKSPACE"] = workspaceRoot.absolutePath
                val proc = pb.start()
                val rawBuffer = StringBuilder()
                val readerThread = Thread {
                    runCatching {
                        proc.inputStream.bufferedReader().use { r ->
                            val buf = CharArray(4096)
                            while (rawBuffer.length < 64_000) {
                                val n = r.read(buf)
                                if (n == -1) break
                                rawBuffer.append(buf, 0, n)
                            }
                        }
                    }
                }.apply { isDaemon = true; start() }
                val finished = proc.waitFor(15, java.util.concurrent.TimeUnit.SECONDS)
                if (!finished) {
                    proc.destroyForcibly()
                    readerThread.join(300)
                    val partial = ansiRegex.replace(rawBuffer.toString(), "").trimEnd()
                    return@withContext ShellResult(
                        124,
                        if (partial.isBlank()) "Command timed out after 15s." else "$partial\n[timed out after 15s]",
                        currentCwd
                    )
                }
                readerThread.join(500)
                val exit = proc.exitValue()
                ShellResult(exit, ansiRegex.replace(rawBuffer.toString(), "").trimEnd(), currentCwd)
            }.getOrElse { err ->
                ShellResult(1, "Shell error: ${err.message}", currentCwd)
            }
        }
}

data class TerminalLine(
    val id: String = UUID.randomUUID().toString(),
    val text: String,
    val isCommand: Boolean = false,
    val isError: Boolean = false
)

data class TerminalTabState(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val cwd: File,
    val lines: List<TerminalLine> = emptyList(),
    val history: List<String> = emptyList(),
    val isRunning: Boolean = false,
    val useElevatedTier: Boolean = false
)

/**
 * Multi-tab persistent terminal emulator running inside the app sandbox workspace,
 * with clean upgrade path to Tier 2 (Shizuku) / Tier 3 (Root).
 */
class TerminalSessionManager(private val workspaceRoot: File) {
    private var tabCounter = 1
    private val _tabs = MutableStateFlow<List<TerminalTabState>>(emptyList())
    val tabs: StateFlow<List<TerminalTabState>> = _tabs.asStateFlow()

    private val _activeTabId = MutableStateFlow<String?>(null)
    val activeTabId: StateFlow<String?> = _activeTabId.asStateFlow()

    init {
        workspaceRoot.mkdirs()
        seedWorkspaceIfEmpty()
        createTab()
    }

    private fun seedWorkspaceIfEmpty() {
        val readme = File(workspaceRoot, "README.md")
        if (!readme.exists()) {
            readme.writeText("# DexAI Workspace\nPersistent local workspace shared between the Terminal tab and Agent tools.\n")
        }
    }

    fun createTab(title: String? = null): TerminalTabState {
        val tab = TerminalTabState(
            title = title ?: "sh-${tabCounter++}",
            cwd = workspaceRoot,
            lines = listOf(
                TerminalLine(text = "DexAI Sandbox Shell • workspace=${workspaceRoot.name}"),
                TerminalLine(text = "Type `ls`, `pwd`, `echo hi > note.txt`, `cat README.md`, or `clear`.")
            )
        )
        _tabs.value = _tabs.value + tab
        _activeTabId.value = tab.id
        return tab
    }

    fun selectTab(tabId: String) {
        if (_tabs.value.any { it.id == tabId }) {
            _activeTabId.value = tabId
        }
    }

    fun closeTab(tabId: String) {
        val remaining = _tabs.value.filterNot { it.id == tabId }
        if (remaining.isEmpty()) {
            _tabs.value = emptyList()
            createTab()
        } else {
            _tabs.value = remaining
            if (_activeTabId.value == tabId) {
                _activeTabId.value = remaining.last().id
            }
        }
    }

    fun toggleElevatedForActive(enabled: Boolean) {
        val id = _activeTabId.value ?: return
        _tabs.value = _tabs.value.map { if (it.id == id) it.copy(useElevatedTier = enabled) else it }
    }

    fun clearActive() {
        val id = _activeTabId.value ?: return
        _tabs.value = _tabs.value.map { if (it.id == id) it.copy(lines = emptyList()) else it }
    }

    suspend fun runCommand(tabId: String, command: String, tier: ControlTier, rootEnabledByUser: Boolean) {
        val tab = _tabs.value.firstOrNull { it.id == tabId } ?: return
        val trimmed = command.trim()
        if (trimmed == "clear") {
            updateTab(tabId) { t -> t.copy(lines = emptyList(), history = (t.history + trimmed).takeLast(100)) }
            return
        }
        val relCwd = tab.cwd.relativeToOrNull(workspaceRoot)?.path?.ifBlank { "." } ?: "."
        val promptPrefix = if (tab.useElevatedTier) "[T${tier.level} $relCwd] # $trimmed" else "[sandbox $relCwd] $ $trimmed"
        updateTab(tabId) {
            it.copy(
                lines = (it.lines + TerminalLine(text = promptPrefix, isCommand = true)).takeLast(400),
                history = if (trimmed.isNotBlank()) (it.history + trimmed).takeLast(100) else it.history,
                isRunning = true
            )
        }

        val (exitCode, output, nextCwd) = if (tab.useElevatedTier && tier == ControlTier.TIER_3_ROOT) {
            val r = ElevatedShellRunner.runRootIfPermitted(trimmed, rootEnabledByUser)
            Triple(r.exitCode, r.output, tab.cwd)
        } else if (tab.useElevatedTier && tier == ControlTier.TIER_2_SHIZUKU_SHELL) {
            val r = ElevatedShellRunner.shizukuUnavailableResult(trimmed)
            Triple(r.exitCode, r.output, tab.cwd)
        } else {
            val r = WorkspaceShellExecutor.execute(workspaceRoot, tab.cwd, trimmed)
            Triple(r.exitCode, r.output, r.newCwd)
        }

        val newLines = if (output.isBlank()) emptyList() else output.lines().map {
            TerminalLine(text = it, isError = exitCode != 0)
        }
        updateTab(tabId) {
            it.copy(
                cwd = nextCwd,
                lines = (it.lines + newLines + if (exitCode != 0 && output.isBlank()) listOf(TerminalLine(text = "exit $exitCode", isError = true)) else emptyList()).takeLast(400),
                isRunning = false
            )
        }
    }

    private fun updateTab(tabId: String, transform: (TerminalTabState) -> TerminalTabState) {
        _tabs.value = _tabs.value.map { if (it.id == tabId) transform(it) else it }
    }
}
