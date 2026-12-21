package com.example.dexai.agent

import android.content.Context
import com.example.dexai.control.ToolRegistry
import com.example.dexai.core.protocol.LlmMessage
import com.example.dexai.core.protocol.LlmRole
import com.example.dexai.core.protocol.LlmRequest
import com.example.dexai.core.protocol.LlmStreamEvent
import com.example.dexai.core.protocol.ProviderProfile
import com.example.dexai.core.protocol.TokenUsage
import com.example.dexai.core.protocol.ToolCallRequest
import com.example.dexai.core.protocol.createLlmClient
import com.example.dexai.core.security.ControlTier
import com.example.dexai.core.security.PolicyAction
import com.example.dexai.core.security.RiskCategory
import com.example.dexai.core.security.RiskClassifier
import com.example.dexai.core.security.SecretRedactor
import com.example.dexai.core.security.TierPolicyMatrix
import com.example.dexai.data.DexAIRepository
import com.example.dexai.display.DisplayTargetManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID

data class PendingConfirmation(
    val id: String = UUID.randomUUID().toString(),
    val toolName: String,
    val argsPreview: String,
    val riskCategory: RiskCategory,
    val tier: ControlTier,
    val displayTag: String
)

data class SubTaskStatus(
    val id: String,
    val title: String,
    val status: String // RUNNING, DONE, FAILED, DENIED
)

data class AgentRuntimeState(
    val isRunning: Boolean = false,
    val phaseLabel: String = "IDLE", // IDLE, PLANNING, ACTING, OBSERVING, AWAITING_CONFIRM, STOPPED, ERROR
    val activeSessionId: String? = null,
    val activeProviderLabel: String? = null,
    val pendingConfirmation: PendingConfirmation? = null,
    val subTasks: List<SubTaskStatus> = emptyList(),
    val lastError: String? = null,
    val stepIndex: Int = 0
)

/**
 * Local-first agent orchestrator running a Plan -> Act -> Observe loop with:
 * - provider-agnostic streaming + tool calling
 * - automatic fallback chain across configured providers
 * - parallel execution of concurrent read-only tool calls
 * - per-tier risk confirmation gate + redacted local audit log
 * - immediate kill-switch cancellation
 */
class AgentEngine(
    private val context: Context,
    private val repository: DexAIRepository,
    private val displayManager: DisplayTargetManager,
    private val toolRegistry: ToolRegistry
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true }

    private val _state = MutableStateFlow(AgentRuntimeState())
    val state: StateFlow<AgentRuntimeState> = _state.asStateFlow()

    private var activeJob: Job? = null
    private var confirmDeferred: CompletableDeferred<Boolean>? = null

    fun resolveConfirmation(approved: Boolean) {
        confirmDeferred?.complete(approved)
        confirmDeferred = null
        _state.value = _state.value.copy(pendingConfirmation = null)
    }

    fun emergencyStop() {
        confirmDeferred?.complete(false)
        confirmDeferred = null
        activeJob?.cancel()
        activeJob = null
        val sid = _state.value.activeSessionId
        _state.value = _state.value.copy(
            isRunning = false,
            phaseLabel = "STOPPED",
            pendingConfirmation = null,
            subTasks = emptyList()
        )
        AgentForegroundService.stop(context)
        if (sid != null) {
            scope.launch {
                val target = displayManager.currentTarget()
                repository.updateSessionStatus(sid, "STOPPED")
                repository.logAudit(
                    sessionId = sid,
                    tier = ControlTier.TIER_1_ACCESSIBILITY,
                    displayId = target.displayId,
                    displayName = target.name,
                    toolName = "KILL_SWITCH",
                    rawArgs = "emergency_stop",
                    riskCategory = "SYSTEM",
                    policyAction = "STOP",
                    approvedByUser = true,
                    outcome = "STOPPED",
                    resultPreview = "Stopped by user kill switch"
                )
            }
        }
    }

    fun runTask(
        sessionId: String,
        userPrompt: String,
        tier: ControlTier,
        displayId: Int,
        preferredProviderId: String?,
        modelOverride: String?,
        policyMatrix: TierPolicyMatrix,
        rootEnabledByUser: Boolean
    ) {
        if (_state.value.isRunning) return

        activeJob = scope.launch {
            val display = displayManager.displays.value.firstOrNull { it.displayId == displayId }
                ?: displayManager.currentTarget()
            val displayTag = display.observationTag()

            repository.addMessage(
                sessionId = sessionId,
                role = "USER",
                content = userPrompt,
                displayTag = displayTag
            )
            repository.updateSessionStatus(sessionId, "RUNNING")

            _state.value = AgentRuntimeState(
                isRunning = true,
                phaseLabel = "PLANNING",
                activeSessionId = sessionId,
                stepIndex = 0
            )
            AgentForegroundService.start(context, "Acting on ${display.shortLabel()}")

            try {
                val allProviders = repository.getProvidersOnce().filter { it.enabled }
                val orderedChain = buildFallbackChain(allProviders, preferredProviderId)

                if (orderedChain.isEmpty()) {
                    val notice = "$displayTag\nNo LLM provider is configured yet.\n\n" +
                        "Open the **Providers** tab to add OpenAI-compatible, Anthropic, Gemini, OpenRouter, Ollama, or LM Studio credentials (stored in Android Keystore).\n\n" +
                        "You can still use the **Terminal** tab, inspect **Displays**, and manage **Security & Audit** policies offline right now."
                    repository.addMessage(sessionId, "ASSISTANT", notice, displayTag = displayTag, statusTag = "NO_PROVIDER")
                    repository.updateSessionStatus(sessionId, "IDLE")
                    _state.value = _state.value.copy(isRunning = false, phaseLabel = "IDLE", lastError = "No provider configured")
                    AgentForegroundService.stop(context)
                    return@launch
                }

                // Planning header message
                repository.addMessage(
                    sessionId = sessionId,
                    role = "PLAN",
                    content = "Plan loop started • Tier ${tier.level} • Target $displayTag • ${orderedChain.size} provider(s) in fallback chain.",
                    displayTag = displayTag,
                    statusTag = "PLAN"
                )

                val conversation = buildHistory(sessionId).toMutableList()
                val systemPrompt = buildSystemPrompt(tier, displayTag)
                val tools = toolRegistry.allToolDefinitions()

                for (step in 1..MAX_STEPS) {
                    _state.value = _state.value.copy(phaseLabel = if (step == 1) "PLANNING" else "OBSERVING", stepIndex = step)

                    val assistantMsgId = UUID.randomUUID().toString()
                    repository.addMessage(
                        id = assistantMsgId,
                        sessionId = sessionId,
                        role = "ASSISTANT",
                        content = "",
                        displayTag = displayTag,
                        statusTag = "STREAMING"
                    )

                    val turnResult = callWithFallback(
                        chain = orderedChain,
                        modelOverride = modelOverride,
                        request = LlmRequest(
                            model = modelOverride ?: orderedChain.first().defaultModel,
                            systemPrompt = systemPrompt,
                            messages = conversation,
                            tools = tools
                        ),
                        onDelta = { text ->
                            repository.updateMessageContent(assistantMsgId, text, statusTag = "STREAMING")
                        }
                    )

                    if (turnResult.error != null) {
                        repository.updateMessageContent(
                            assistantMsgId,
                            "Provider error: ${SecretRedactor.redact(turnResult.error)}",
                            statusTag = "ERROR"
                        )
                        repository.updateSessionStatus(sessionId, "ERROR")
                        _state.value = _state.value.copy(isRunning = false, phaseLabel = "ERROR", lastError = turnResult.error)
                        AgentForegroundService.stop(context)
                        return@launch
                    }

                    repository.updateMessageContent(
                        assistantMsgId,
                        turnResult.text.ifBlank { if (turnResult.toolCalls.isNotEmpty()) "Executing ${turnResult.toolCalls.size} tool call(s)..." else "(empty response)" },
                        statusTag = "DONE"
                    )
                    if (turnResult.usage.inputTokens > 0 || turnResult.usage.outputTokens > 0) {
                        repository.addSessionUsage(
                            sessionId,
                            turnResult.usage.inputTokens,
                            turnResult.usage.outputTokens,
                            turnResult.usage.estimatedCostUsd
                        )
                    }

                    conversation.add(
                        LlmMessage(
                            role = LlmRole.ASSISTANT,
                            content = turnResult.text,
                            toolCalls = turnResult.toolCalls
                        )
                    )

                    if (turnResult.toolCalls.isEmpty()) {
                        repository.updateSessionStatus(sessionId, "COMPLETED")
                        _state.value = _state.value.copy(isRunning = false, phaseLabel = "IDLE", subTasks = emptyList())
                        AgentForegroundService.stop(context)
                        return@launch
                    }

                    _state.value = _state.value.copy(phaseLabel = "ACTING")

                    // Run read-only calls in parallel; risky/mutating calls sequentially with confirmation gate
                    val readOnlyCalls = turnResult.toolCalls.filter {
                        RiskClassifier.classify(it.name, it.argumentsJson) == RiskCategory.LOW_OBSERVE
                    }
                    val mutatingCalls = turnResult.toolCalls.filterNot { it in readOnlyCalls }

                    val results = mutableListOf<Pair<ToolCallRequest, String>>()

                    if (readOnlyCalls.size > 1) {
                        _state.value = _state.value.copy(
                            subTasks = readOnlyCalls.map { SubTaskStatus(it.id, it.name, "RUNNING") }
                        )
                        val parallelRes = coroutineScope {
                            readOnlyCalls.map { tc ->
                                async {
                                    val out = executeGatedTool(
                                        sessionId, tc, tier, display.displayId, display.name, displayTag, policyMatrix, rootEnabledByUser
                                    )
                                    updateSubTask(tc.id, "DONE")
                                    tc to out
                                }
                            }.awaitAll()
                        }
                        results.addAll(parallelRes)
                    } else {
                        readOnlyCalls.forEach { tc ->
                            results.add(tc to executeGatedTool(sessionId, tc, tier, display.displayId, display.name, displayTag, policyMatrix, rootEnabledByUser))
                        }
                    }

                    for (tc in mutatingCalls) {
                        _state.value = _state.value.copy(
                            subTasks = listOf(SubTaskStatus(tc.id, tc.name, "RUNNING"))
                        )
                        val out = executeGatedTool(sessionId, tc, tier, display.displayId, display.name, displayTag, policyMatrix, rootEnabledByUser)
                        results.add(tc to out)
                    }

                    _state.value = _state.value.copy(subTasks = emptyList())

                    for ((tc, out) in results) {
                        repository.addMessage(
                            sessionId = sessionId,
                            role = "TOOL",
                            content = out,
                            displayTag = displayTag,
                            toolCallId = tc.id,
                            toolName = tc.name,
                            toolCallsJson = json.encodeToString(tc),
                            statusTag = "OBSERVATION"
                        )
                        conversation.add(
                            LlmMessage(
                                role = LlmRole.TOOL,
                                content = out,
                                toolCallId = tc.id,
                                toolName = tc.name
                            )
                        )
                    }
                }

                repository.addMessage(sessionId, "SYSTEM", "Reached step limit ($MAX_STEPS).", displayTag = displayTag)
                repository.updateSessionStatus(sessionId, "COMPLETED")
                _state.value = _state.value.copy(isRunning = false, phaseLabel = "IDLE")
                AgentForegroundService.stop(context)
            } catch (_: CancellationException) {
                repository.updateSessionStatus(sessionId, "STOPPED")
                _state.value = _state.value.copy(isRunning = false, phaseLabel = "STOPPED", pendingConfirmation = null, subTasks = emptyList())
                AgentForegroundService.stop(context)
            } catch (t: Throwable) {
                repository.addMessage(sessionId, "SYSTEM", "Agent error: ${SecretRedactor.redact(t.message.orEmpty())}", displayTag = displayTag)
                repository.updateSessionStatus(sessionId, "ERROR")
                _state.value = _state.value.copy(isRunning = false, phaseLabel = "ERROR", lastError = t.message)
                AgentForegroundService.stop(context)
            }
        }
    }

    private suspend fun executeGatedTool(
        sessionId: String,
        tc: ToolCallRequest,
        tier: ControlTier,
        displayId: Int,
        displayName: String,
        displayTag: String,
        policyMatrix: TierPolicyMatrix,
        rootEnabledByUser: Boolean
    ): String {
        val risk = RiskClassifier.classify(tc.name, tc.argumentsJson)
        val policy = policyMatrix.actionFor(tier, risk)
        val redactedArgs = SecretRedactor.redact(tc.argumentsJson)

        if (policy == PolicyAction.DENY) {
            val msg = "$displayTag\n[BLOCKED by Tier ${tier.level} policy: ${risk.name}] Tool '${tc.name}' was denied."
            repository.logAudit(sessionId, tier, displayId, displayName, tc.name, redactedArgs, risk.name, policy.name, false, "DENIED", msg)
            return msg
        }

        var approvedByUser: Boolean? = null
        if (policy == PolicyAction.CONFIRM) {
            val deferred = CompletableDeferred<Boolean>()
            confirmDeferred = deferred
            _state.value = _state.value.copy(
                phaseLabel = "AWAITING_CONFIRM",
                pendingConfirmation = PendingConfirmation(
                    toolName = tc.name,
                    argsPreview = redactedArgs.take(320),
                    riskCategory = risk,
                    tier = tier,
                    displayTag = displayTag
                )
            )
            repository.updateSessionStatus(sessionId, "PAUSED_CONFIRM")
            val allowed = deferred.await()
            approvedByUser = allowed
            repository.updateSessionStatus(sessionId, "RUNNING")
            _state.value = _state.value.copy(phaseLabel = "ACTING", pendingConfirmation = null)
            if (!allowed) {
                val msg = "$displayTag\n[User denied '${tc.name}' (${risk.name})]"
                repository.logAudit(sessionId, tier, displayId, displayName, tc.name, redactedArgs, risk.name, policy.name, false, "DENIED", msg)
                return msg
            }
        }

        val result = toolRegistry.execute(tc.name, tc.argumentsJson, tier, displayId, rootEnabledByUser)
        val output = result.getOrElse { "Tool error: ${it.message}" }
        val outcome = if (result.isSuccess) "OK" else "ERROR"
        repository.logAudit(sessionId, tier, displayId, displayName, tc.name, redactedArgs, risk.name, policy.name, approvedByUser, outcome, output)
        return output
    }

    private fun updateSubTask(id: String, status: String) {
        _state.value = _state.value.copy(
            subTasks = _state.value.subTasks.map { if (it.id == id) it.copy(status = status) else it }
        )
    }

    private fun buildFallbackChain(all: List<ProviderProfile>, preferredId: String?): List<ProviderProfile> {
        val preferred = preferredId?.let { id -> all.firstOrNull { it.id == id } }
        val rest = all.filterNot { it.id == preferredId }.sortedBy { it.fallbackPriority }
        return listOfNotNull(preferred) + rest
    }

    private data class TurnResult(
        val text: String = "",
        val toolCalls: List<ToolCallRequest> = emptyList(),
        val usage: TokenUsage = TokenUsage(),
        val error: String? = null
    )

    private suspend fun callWithFallback(
        chain: List<ProviderProfile>,
        modelOverride: String?,
        request: LlmRequest,
        onDelta: suspend (String) -> Unit
    ): TurnResult {
        var lastErr = "No provider succeeded"
        for ((idx, provider) in chain.withIndex()) {
            val cred = repository.getProviderCredential(provider)
            val model = if (idx == 0 && !modelOverride.isNullOrBlank()) modelOverride else provider.defaultModel
            val client = createLlmClient(provider, cred)
            _state.value = _state.value.copy(activeProviderLabel = "${provider.name} • $model")

            val accText = StringBuilder()
            val calls = mutableListOf<ToolCallRequest>()
            var usage = TokenUsage()
            var errMsg: String? = null

            client.streamChat(request.copy(model = model)).collect { event ->
                when (event) {
                    is LlmStreamEvent.TextDelta -> {
                        accText.append(event.text)
                        onDelta(accText.toString())
                    }
                    is LlmStreamEvent.ToolCallReady -> calls.add(event.toolCall)
                    is LlmStreamEvent.UsageUpdate -> usage += event.usage
                    is LlmStreamEvent.Error -> errMsg = "${provider.name}: ${event.message}"
                    is LlmStreamEvent.Completed -> Unit
                }
            }
            if (errMsg == null) {
                return TurnResult(accText.toString(), calls, usage, null)
            }
            lastErr = errMsg!!
        }
        return TurnResult(error = lastErr)
    }

    private suspend fun buildHistory(sessionId: String): List<LlmMessage> =
        repository.getMessages(sessionId).takeLast(24).mapNotNull { m ->
            when (m.role) {
                "USER" -> LlmMessage(LlmRole.USER, m.content)
                "ASSISTANT" -> LlmMessage(LlmRole.ASSISTANT, m.content)
                "TOOL" -> LlmMessage(LlmRole.TOOL, m.content, toolCallId = m.toolCallId, toolName = m.toolName)
                else -> null
            }
        }

    private fun buildSystemPrompt(tier: ControlTier, displayTag: String): String =
        """You are DexAI, a local-first autonomous Android & Samsung DeX agent operating under user control.
Active control tier: Tier ${tier.level} (${tier.name}).
Active target display: $displayTag.
Always state which displayId you are observing or acting on.
Think step-by-step (Plan -> Act -> Observe). Prefer read-only observation (`list_displays`, `read_screen`, `file_list`, `file_read`) before mutating state.
Never bypass user confirmations or attempt unauthorized access."""

    companion object {
        private const val MAX_STEPS = 12
    }
}
