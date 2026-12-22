package com.example.dexai.diagnostics

import com.example.dexai.core.security.SecretRedactor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

@Serializable
data class DiagnosticEvent(
    val id: String = UUID.randomUUID().toString(),
    val timestamp: Long = System.currentTimeMillis(),
    val kind: String, // LLM, TOOL, CRASH, SANDBOX
    val sessionId: String = "",
    val provider: String = "",
    val model: String = "",
    val finishReason: String = "",
    val inputTokens: Int = 0,
    val outputTokens: Int = 0,
    val latencyMs: Long = 0L,
    val httpStatus: Int? = null,
    val toolName: String = "",
    val toolCallsJson: String = "",
    val error: String = "",
    val resultPreview: String = "",
    val isSandbox: Boolean = false
)

/**
 * Thread-safe redacted ring buffer + bounded JSONL log store for deep self-diagnostics.
 * Exposes read-only inspection to the agent (`read_diagnostics`) and local UI/report export.
 */
class DiagnosticsLogger(private val baseDir: File) {
    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Any()
    private val maxInMemory = 250
    private val maxFileBytes = 512_000L
    private val buffer = ArrayDeque<DiagnosticEvent>()
    private val eventsFile = File(baseDir, "events.jsonl")
    private val reportsDir = File(baseDir, "reports")

    private val _recentEvents = MutableStateFlow<List<DiagnosticEvent>>(emptyList())
    val recentEvents: StateFlow<List<DiagnosticEvent>> = _recentEvents.asStateFlow()

    init {
        baseDir.mkdirs()
        reportsDir.mkdirs()
        loadRecentFromDisk()
    }

    private fun loadRecentFromDisk() {
        if (!eventsFile.exists()) return
        runCatching {
            val lines = eventsFile.readLines(Charsets.UTF_8).takeLast(maxInMemory)
            synchronized(lock) {
                lines.forEach { line ->
                    runCatching { json.decodeFromString<DiagnosticEvent>(line) }.getOrNull()?.let {
                        buffer.addLast(it)
                    }
                }
                _recentEvents.value = buffer.toList().reversed()
            }
        }
    }

    fun log(event: DiagnosticEvent) {
        val maxPreview = if (event.kind == "CRASH") 3000 else 600
        val redacted = event.copy(
            toolCallsJson = SecretRedactor.redact(event.toolCallsJson).take(1200),
            error = SecretRedactor.redact(event.error).take(800),
            resultPreview = SecretRedactor.redact(event.resultPreview).take(maxPreview)
        )
        synchronized(lock) {
            buffer.addLast(redacted)
            while (buffer.size > maxInMemory) buffer.removeFirst()
            _recentEvents.value = buffer.toList().reversed()
            runCatching {
                if (eventsFile.exists() && eventsFile.length() > maxFileBytes) {
                    val keep = eventsFile.readLines(Charsets.UTF_8).takeLast(120)
                    eventsFile.writeText(keep.joinToString("\n") + "\n", Charsets.UTF_8)
                }
                eventsFile.appendText(json.encodeToString(redacted) + "\n", Charsets.UTF_8)
            }
        }
    }

    fun logCrash(threadName: String, throwable: Throwable) {
        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))
        log(
            DiagnosticEvent(
                kind = "CRASH",
                error = "[$threadName] ${throwable::class.simpleName}: ${throwable.message.orEmpty()}",
                resultPreview = sw.toString().take(1500)
            )
        )
    }

    fun installCrashHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching { logCrash(thread.name, throwable) }
            previous?.uncaughtException(thread, throwable)
        }
    }

    fun clear() {
        synchronized(lock) {
            buffer.clear()
            _recentEvents.value = emptyList()
            runCatching { eventsFile.delete() }
        }
    }

    fun saveSandboxReport(sandboxSessionId: String, displayId: Int, lines: List<String>): File {
        reportsDir.mkdirs()
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val out = File(reportsDir, "sandbox_${displayId}_$stamp.md")
        val content = buildString {
            appendLine("# DexAI Sandbox Self-Test Report")
            appendLine("- Session: $sandboxSessionId")
            appendLine("- Display ID: $displayId")
            appendLine("- Generated: $stamp")
            appendLine()
            appendLine("## Transcript")
            lines.forEach { appendLine(SecretRedactor.redact(it)) }
            appendLine()
            appendLine("## Diagnostics")
            appendLine(readFormatted(limit = 40, filter = "all"))
        }
        out.writeText(content, Charsets.UTF_8)
        log(DiagnosticEvent(kind = "SANDBOX", sessionId = sandboxSessionId, resultPreview = "Saved report: ${out.name}", isSandbox = true))
        return out
    }

    fun readFormatted(limit: Int = 25, filter: String = "all"): String {
        val safeLimit = limit.coerceIn(1, 100)
        val normFilter = filter.trim().lowercase()
        val snapshot = synchronized(lock) { buffer.toList() }
        val filtered = snapshot.filter { ev ->
            when (normFilter) {
                "llm" -> ev.kind == "LLM"
                "tool" -> ev.kind == "TOOL"
                "error", "errors" -> ev.error.isNotBlank() || (ev.httpStatus != null && ev.httpStatus >= 400) || ev.kind == "CRASH"
                "crash", "crashes" -> ev.kind == "CRASH"
                "sandbox" -> ev.isSandbox || ev.kind == "SANDBOX"
                else -> true
            }
        }.takeLast(safeLimit)

        if (filtered.isEmpty()) {
            return "No diagnostic events matching filter='$normFilter'."
        }

        val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)
        return filtered.joinToString("\n\n") { ev ->
            buildString {
                val scope = if (ev.isSandbox) " [SANDBOX]" else ""
                append("[${fmt.format(Date(ev.timestamp))}] ${ev.kind}$scope")
                if (ev.provider.isNotBlank()) append(" | provider=${ev.provider}")
                if (ev.model.isNotBlank()) append(" | model=${ev.model}")
                if (ev.httpStatus != null) append(" | http=${ev.httpStatus}")
                if (ev.finishReason.isNotBlank()) append(" | finish=${ev.finishReason}")
                if (ev.inputTokens > 0 || ev.outputTokens > 0) append(" | tok=${ev.inputTokens}/${ev.outputTokens}")
                if (ev.latencyMs > 0) append(" | ${ev.latencyMs}ms")
                if (ev.toolName.isNotBlank()) append(" | tool=${ev.toolName}")
                if (ev.error.isNotBlank()) append("\n  error: ${ev.error}")
                if (ev.toolCallsJson.isNotBlank()) append("\n  tool_json: ${ev.toolCallsJson}")
                if (ev.resultPreview.isNotBlank()) append("\n  result: ${ev.resultPreview.replace("\n", " ").take(320)}")
            }
        }
    }
}
