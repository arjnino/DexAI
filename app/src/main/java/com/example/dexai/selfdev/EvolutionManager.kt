package com.example.dexai.selfdev

import com.example.dexai.diagnostics.DiagnosticEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

@Serializable
enum class ProposalStatus {
    PENDING,
    APPROVED,
    BUILDING_DEV,
    BUILT_DEV,
    INSTALLED_DEV,
    REJECTED
}

@Serializable
data class EvolutionProposal(
    val id: String = UUID.randomUUID().toString().take(8),
    val title: String,
    val rationale: String,
    val targetFiles: List<String> = emptyList(),
    val sourceUrl: String = "",
    val suggestedPrompt: String,
    val severity: String = "MEDIUM", // HIGH, MEDIUM, LOW
    val status: ProposalStatus = ProposalStatus.PENDING,
    val lastBuildNote: String = "",
    val createdAt: Long = System.currentTimeMillis()
)

data class AutoAuditSummary(
    val totalEvents: Int = 0,
    val crashCount: Int = 0,
    val errorCount: Int = 0,
    val truncatedCount: Int = 0,
    val slowLlmCount: Int = 0,
    val bridgeConnected: Boolean = false,
    val createdProposals: Int = 0,
    val lastAuditAt: Long = 0L
)

/**
 * Self-Evolution state & real diagnostics-driven auto-auditor.
 * Stores proposals in filesDir/evolution/proposals.json (independent of Room schema migrations).
 */
class EvolutionManager(private val baseDir: File) {
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }
    private val proposalsFile = File(baseDir, "proposals.json")
    private val lock = Any()

    private val _proposals = MutableStateFlow<List<EvolutionProposal>>(emptyList())
    val proposals: StateFlow<List<EvolutionProposal>> = _proposals.asStateFlow()

    private val _auditSummary = MutableStateFlow(AutoAuditSummary())
    val auditSummary: StateFlow<AutoAuditSummary> = _auditSummary.asStateFlow()

    init {
        baseDir.mkdirs()
        load()
    }

    private fun load() {
        if (!proposalsFile.exists()) return
        runCatching {
            val loaded = json.decodeFromString<List<EvolutionProposal>>(proposalsFile.readText(Charsets.UTF_8))
            _proposals.value = loaded.sortedByDescending { it.createdAt }
        }
    }

    private fun persist(list: List<EvolutionProposal>) {
        synchronized(lock) {
            _proposals.value = list.sortedByDescending { it.createdAt }
            runCatching {
                baseDir.mkdirs()
                proposalsFile.writeText(json.encodeToString(_proposals.value), Charsets.UTF_8)
            }
        }
    }

    fun addProposal(proposal: EvolutionProposal): Boolean {
        val current = _proposals.value
        val duplicate = current.any {
            it.title.equals(proposal.title, ignoreCase = true) &&
                it.status != ProposalStatus.REJECTED
        }
        if (duplicate) return false
        persist(listOf(proposal) + current)
        return true
    }

    fun updateStatus(id: String, status: ProposalStatus, note: String? = null) {
        val updated = _proposals.value.map { p ->
            if (p.id == id) p.copy(status = status, lastBuildNote = note ?: p.lastBuildNote) else p
        }
        persist(updated)
    }

    fun deleteProposal(id: String) {
        persist(_proposals.value.filterNot { it.id == id })
    }

    /**
     * Reads real redacted diagnostic events + build bridge state and generates concrete,
     * deduplicated proposals grounded exclusively in observed logs/facts.
     */
    fun runAutoAudit(
        events: List<DiagnosticEvent>,
        bridgeState: BuildBridgeState,
        hasBackup: Boolean
    ): AutoAuditSummary {
        val crashes = events.filter { it.kind == "CRASH" }
        val errors = events.filter { it.error.isNotBlank() || (it.httpStatus != null && it.httpStatus >= 400) }
        val truncated = events.filter {
            val r = it.finishReason.lowercase()
            r == "length" || r == "max_tokens" || r == "interrupted"
        }
        val slow = events.filter { it.kind == "LLM" && it.latencyMs >= 20_000L }

        var created = 0
        if (crashes.isNotEmpty()) {
            val latest = crashes.first()
            if (addProposal(
                    EvolutionProposal(
                        title = "Fix crash: ${latest.error.take(64)}",
                        rationale = "${crashes.size} crash event(s) recorded in events.jsonl. Inspect stacktrace via read_diagnostics(filter='crash') and patch the root cause before building .dev.",
                        targetFiles = listOf("diagnostics/events.jsonl"),
                        suggestedPrompt = "Read crash logs via read_diagnostics(filter='crash'), locate the root cause, propose minimal patch with patch_file, run syntax_check, sync_to_build_server, and build_exec with build_as_dev=true.",
                        severity = "HIGH"
                    )
                )
            ) created++
        }
        if (truncated.isNotEmpty()) {
            val models = truncated.map { it.model }.filter { it.isNotBlank() }.distinct().joinToString(", ")
            if (addProposal(
                    EvolutionProposal(
                        title = "Reduce response truncation (${truncated.size}×)",
                        rationale = "Observed finish_reason=length/interrupted on: ${models.ifBlank { "active model" }}. Consider adjusting maxTokens, retry prompts, or switching to higher-output models.",
                        targetFiles = listOf("core-protocol/.../ProviderCodecs.kt", "app/.../AgentEngine.kt"),
                        suggestedPrompt = "Inspect truncated LLM events via read_diagnostics(filter='llm'), check finish_reason and token counts, and recommend a safe patch for cleaner continuation.",
                        severity = "MEDIUM"
                    )
                )
            ) created++
        }
        if (errors.isNotEmpty() && crashes.isEmpty()) {
            val sample = errors.first().error.take(80)
            if (addProposal(
                    EvolutionProposal(
                        title = "Resolve ${errors.size} runtime/API error(s)",
                        rationale = "Latest error: $sample. Audit provider fallback, timeouts, or tool argument validation.",
                        targetFiles = listOf("app/.../AgentEngine.kt", "app/.../ToolRegistry.kt"),
                        suggestedPrompt = "Inspect errors via read_diagnostics(filter='error'), diagnose root cause, patch safely, check syntax, and build a .dev APK.",
                        severity = "MEDIUM"
                    )
                )
            ) created++
        }
        if (slow.size >= 2) {
            val avgSec = (slow.map { it.latencyMs }.average() / 1000.0).toInt()
            if (addProposal(
                    EvolutionProposal(
                        title = "Optimize slow LLM turns (avg ${avgSec}s)",
                        rationale = "${slow.size} LLM requests exceeded 20s latency. Consider tightening context window or prioritizing faster fallback models.",
                        targetFiles = listOf("app/.../AgentEngine.kt"),
                        suggestedPrompt = "Review slow LLM events via read_diagnostics(filter='llm') and propose context trimming or timeout tuning.",
                        severity = "LOW"
                    )
                )
            ) created++
        }
        if (!hasBackup) {
            if (addProposal(
                    EvolutionProposal(
                        title = "Create baseline APK backup before self-update",
                        rationale = "No last_working.apk backup exists yet. Back up the current stable APK before installing any .dev or updated build.",
                        targetFiles = listOf("apk_backups/last_working.apk"),
                        suggestedPrompt = "Run apk_backup and verify it with apk_verify(path='backup').",
                        severity = "HIGH"
                    )
                )
            ) created++
        }
        if (!bridgeState.isConnected) {
            if (addProposal(
                    EvolutionProposal(
                        title = "Connect Termux / PC Build Bridge for .dev builds",
                        rationale = "Build Bridge is currently offline. Write dexai-build-server.py and start it in Termux/proot/PC to enable real Gradle .dev compilation and APK downloads.",
                        targetFiles = listOf("dexai-build-server.py"),
                        suggestedPrompt = "Run write_build_server_script to generate the hardened build server with /sync and build_as_dev support.",
                        severity = "LOW"
                    )
                )
            ) created++
        }

        val summary = AutoAuditSummary(
            totalEvents = events.size,
            crashCount = crashes.size,
            errorCount = errors.size,
            truncatedCount = truncated.size,
            slowLlmCount = slow.size,
            bridgeConnected = bridgeState.isConnected,
            createdProposals = created,
            lastAuditAt = System.currentTimeMillis()
        )
        _auditSummary.value = summary
        return summary
    }
}
