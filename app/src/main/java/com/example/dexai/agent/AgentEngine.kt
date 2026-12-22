package com.example.dexai.agent

import android.content.Context
import com.example.dexai.control.PrivilegedTierDetector
import com.example.dexai.control.TierStatusSnapshot
import com.example.dexai.control.ToolRegistry
import com.example.dexai.core.protocol.LlmMessage
import com.example.dexai.core.protocol.LlmProviderClient
import com.example.dexai.core.protocol.LlmRequest
import com.example.dexai.core.protocol.LlmRole
import com.example.dexai.core.protocol.LlmStreamEvent
import com.example.dexai.core.protocol.ModelFilter
import com.example.dexai.core.protocol.ProviderProfile
import com.example.dexai.core.protocol.TokenCostEstimator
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
import com.example.dexai.diagnostics.DiagnosticEvent
import com.example.dexai.diagnostics.DiagnosticsLogger
import com.example.dexai.display.DisplayTargetManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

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
    val phaseDetail: String = "",
    val elapsedSeconds: Int = 0,
    val activeSessionId: String? = null,
    val activeProviderLabel: String? = null,
    val pendingConfirmation: PendingConfirmation? = null,
    val subTasks: List<SubTaskStatus> = emptyList(),
    val lastError: String? = null,
    val stepIndex: Int = 0
)

/**
 * Local-first agent orchestrator running a guaranteed Plan -> Act -> Observe loop with:
 * - atomic start guard preventing duplicate prompts from rapid taps
 * - provider-agnostic streaming + tool calling + UTF-8 truncation tracking
 * - automatic single non-tool recovery turn if a model returns empty after tool calls
 * - full redacted per-turn & per-tool diagnostics logging
 * - verified effective tier reporting + dynamic tool filtering
 * - automatic multi-key / multi-provider fallback chain
 * - immediate kill-switch cancellation
 */
class AgentEngine(
    private val context: Context,
    private val repository: DexAIRepository,
    private val displayManager: DisplayTargetManager,
    private val toolRegistry: ToolRegistry,
    private val diagnostics: DiagnosticsLogger? = null,
    private val isSandboxSession: Boolean = false,
    private val tierStatusProvider: (Boolean) -> TierStatusSnapshot = { rootEnabled ->
        PrivilegedTierDetector.snapshot(context, rootEnabled)
    },
    private val forceVisionProviderIdsProvider: () -> Set<String> = { emptySet() },
    private val clientFactory: (ProviderProfile, String?) -> LlmProviderClient = { profile, cred ->
        createLlmClient(profile, cred)
    }
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true }

    private val _state = MutableStateFlow(AgentRuntimeState())
    val state: StateFlow<AgentRuntimeState> = _state.asStateFlow()

    private val isStartingOrRunning = AtomicBoolean(false)
    @Volatile
    private var stopRequested = false
    private var activeJob: Job? = null
    private var confirmDeferred: CompletableDeferred<Boolean>? = null

    private inline fun updateStateIfActive(transform: (AgentRuntimeState) -> AgentRuntimeState) {
        if (!stopRequested) {
            _state.value = transform(_state.value)
        }
    }

    fun resolveConfirmation(approved: Boolean) {
        confirmDeferred?.complete(approved)
        confirmDeferred = null
        _state.value = _state.value.copy(pendingConfirmation = null)
    }

    fun emergencyStop() {
        stopRequested = true
        confirmDeferred?.complete(false)
        confirmDeferred = null
        activeJob?.cancel()
        activeJob = null
        isStartingOrRunning.set(false)
        val sid = _state.value.activeSessionId
        _state.value = _state.value.copy(
            isRunning = false,
            phaseLabel = "STOPPED",
            phaseDetail = "",
            elapsedSeconds = 0,
            pendingConfirmation = null,
            subTasks = emptyList()
        )
        if (!isSandboxSession) AgentForegroundService.stop(context)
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
        rootEnabledByUser: Boolean,
        recordUserMessage: Boolean = true
    ): Boolean {
        // Synchronous atomic gate closes the race window before the coroutine starts.
        if (!isStartingOrRunning.compareAndSet(false, true)) return false
        stopRequested = false

        _state.value = AgentRuntimeState(
            isRunning = true,
            phaseLabel = "PLANNING",
            phaseDetail = "Preparing…",
            elapsedSeconds = 0,
            activeSessionId = sessionId,
            stepIndex = 0
        )

        activeJob = scope.launch {
            val display = displayManager.displays.value.firstOrNull { it.displayId == displayId }
                ?: displayManager.currentTarget()
            val displayTag = display.observationTag()
            var activeAssistantMsgId: String? = null

            try {
                if (recordUserMessage) {
                    repository.addMessage(
                        sessionId = sessionId,
                        role = "USER",
                        content = userPrompt,
                        displayTag = displayTag
                    )
                }
                val allProviders = repository.getProvidersOnce().filter { it.enabled }
                val orderedChain = buildFallbackChain(allProviders, preferredProviderId)
                val usableChain = orderedChain.filter { repository.hasProviderCredential(it) }

                if (usableChain.isEmpty()) {
                    val notice = if (orderedChain.isEmpty()) {
                        "$displayTag\nNo LLM provider is configured yet.\n\n" +
                            "Open the Providers tab to add NVIDIA NIM, OpenAI, Anthropic, Gemini, OpenRouter, Ollama, LM Studio, or OAuth2 sign-in (stored encrypted in Android Keystore)."
                    } else {
                        "$displayTag\nProvider \"${orderedChain.first().name}\" is configured, but has no API key saved yet.\n\n" +
                            "Open the Providers tab, tap Edit on \"${orderedChain.first().name}\", and add one or more API keys (stored encrypted in Android Keystore with automatic failover)."
                    }
                    repository.addMessage(sessionId, "ASSISTANT", notice, displayTag = displayTag, statusTag = "NO_PROVIDER")
                    repository.updateSessionStatus(sessionId, "IDLE")
                    _state.value = AgentRuntimeState(
                        isRunning = false,
                        phaseLabel = "IDLE",
                        activeSessionId = sessionId,
                        lastError = "No API key configured"
                    )
                    return@launch
                }

                val tierStatus = tierStatusProvider(rootEnabledByUser)
                val effectiveTier = if (isSandboxSession) ControlTier.TIER_1_ACCESSIBILITY
                    else PrivilegedTierDetector.effectiveTier(tier, tierStatus)
                val tools = toolRegistry.definitionsFor(effectiveTier, tierStatus, isSandboxSession)

                repository.updateSessionStatus(sessionId, "RUNNING")
                _state.value = _state.value.copy(
                    phaseDetail = "Connecting…",
                    activeSessionId = sessionId
                )
                if (!isSandboxSession) {
                    AgentForegroundService.start(context, "Acting on ${display.shortLabel()}")
                }

                val tierNote = if (effectiveTier != tier) "T${tier.level}→T${effectiveTier.level} (verified)" else "Tier ${effectiveTier.level}"
                val toolNames = tools.joinToString(", ") { it.name }
                repository.addMessage(
                    sessionId = sessionId,
                    role = "PLAN",
                    content = "Plan loop started • $tierNote • Target $displayTag • ${usableChain.size} provider(s) • ${tools.size} tool(s): $toolNames",
                    displayTag = displayTag,
                    statusTag = "PLAN"
                )

                val conversation = buildHistory(sessionId).toMutableList()
                if (!recordUserMessage && userPrompt.isNotBlank()) {
                    conversation.add(LlmMessage(LlmRole.USER, userPrompt))
                }
                val systemPrompt = buildSystemPrompt(tier, effectiveTier, tierStatus, displayTag)
                var didExecuteAnyTool = false

                for (step in 1..MAX_STEPS) {
                    if (stopRequested) throw CancellationException()
                    updateStateIfActive {
                        it.copy(
                            phaseLabel = if (step == 1) "PLANNING" else "OBSERVING",
                            phaseDetail = "Waiting for model…",
                            elapsedSeconds = 0,
                            stepIndex = step
                        )
                    }

                    val assistantMsgId = UUID.randomUUID().toString()
                    activeAssistantMsgId = assistantMsgId
                    repository.addMessage(
                        id = assistantMsgId,
                        sessionId = sessionId,
                        role = "ASSISTANT",
                        content = "",
                        displayTag = displayTag,
                        statusTag = "STREAMING"
                    )

                    val tickerJob = launch {
                        var secs = 0
                        while (isActive) {
                            delay(1000L)
                            secs++
                            _state.value = _state.value.copy(elapsedSeconds = secs)
                        }
                    }

                    var lastPersistMs = 0L
                    var turnResult = try {
                        callWithFallback(
                            sessionId = sessionId,
                            chain = usableChain,
                            preferredProviderId = preferredProviderId,
                            modelOverride = modelOverride,
                            request = LlmRequest(
                                model = modelOverride ?: usableChain.first().defaultModel,
                                systemPrompt = systemPrompt,
                                messages = conversation,
                                tools = tools
                            ),
                            onStatus = { detail ->
                                _state.value = _state.value.copy(phaseDetail = detail)
                            },
                            onDelta = { text ->
                                _state.value = _state.value.copy(phaseDetail = "Streaming…")
                                val now = System.currentTimeMillis()
                                if (now - lastPersistMs >= 80L) {
                                    lastPersistMs = now
                                    repository.updateMessageContent(assistantMsgId, text, statusTag = "STREAMING")
                                }
                            }
                        )
                    } finally {
                        tickerJob.cancel()
                    }

                    // Safe Force Vision fallback: if the provider rejects attached image input (HTTP 400/415/422),
                    // strip images from history and retry once cleanly in text-only mode instead of crashing/failing.
                    var visionFallbackNote = ""
                    if (turnResult.error != null &&
                        turnResult.httpStatus in listOf(400, 415, 422) &&
                        conversation.any { it.images.isNotEmpty() } &&
                        looksLikeUnsupportedImageError(turnResult.error)
                    ) {
                        val rejectedStatus = turnResult.httpStatus
                        val rejectedModel = turnResult.activeModel.ifBlank { modelOverride ?: usableChain.first().defaultModel }
                        for (idx in conversation.indices) {
                            val m = conversation[idx]
                            if (m.images.isNotEmpty()) {
                                conversation[idx] = m.copy(
                                    content = "${m.content}\n[Note: screenshot omitted after HTTP $rejectedStatus from '$rejectedModel'.]",
                                    images = emptyList()
                                )
                            }
                        }
                        visionFallbackNote = "[Vision fallback: '$rejectedModel' rejected image input (HTTP $rejectedStatus); retried text-only.]\n\n"
                        diagnostics?.log(
                            DiagnosticEvent(
                                kind = "LLM",
                                sessionId = sessionId,
                                model = rejectedModel,
                                httpStatus = rejectedStatus,
                                error = "Vision fallback triggered: retrying without images",
                                isSandbox = isSandboxSession
                            )
                        )
                        _state.value = _state.value.copy(phaseDetail = "Image rejected — retrying text-only…")
                        turnResult = callWithFallback(
                            sessionId = sessionId,
                            chain = usableChain,
                            preferredProviderId = preferredProviderId,
                            modelOverride = modelOverride,
                            request = LlmRequest(
                                model = modelOverride ?: usableChain.first().defaultModel,
                                systemPrompt = systemPrompt,
                                messages = conversation,
                                tools = tools
                            ),
                            onStatus = { detail -> _state.value = _state.value.copy(phaseDetail = detail) },
                            onDelta = { text ->
                                val now = System.currentTimeMillis()
                                if (now - lastPersistMs >= 80L) {
                                    lastPersistMs = now
                                    repository.updateMessageContent(assistantMsgId, "$visionFallbackNote$text", statusTag = "STREAMING")
                                }
                            }
                        )
                    }

                    // Anti-"silent turn failure" guard: if a model returns empty text & zero tool calls
                    // after a tool observation, force one clean non-tool summary retry.
                    if (turnResult.error == null &&
                        turnResult.text.isBlank() &&
                        turnResult.toolCalls.isEmpty() &&
                        turnResult.reasoningPreview.isBlank() &&
                        didExecuteAnyTool
                    ) {
                        _state.value = _state.value.copy(phaseDetail = "Recovering empty turn…")
                        val recoveryMessages = conversation + LlmMessage(
                            LlmRole.USER,
                            "Summarize the tool outputs above clearly for the user in plain text. Do not call any tools."
                        )
                        turnResult = callWithFallback(
                            sessionId = sessionId,
                            chain = usableChain,
                            preferredProviderId = preferredProviderId,
                            modelOverride = modelOverride,
                            request = LlmRequest(
                                model = modelOverride ?: usableChain.first().defaultModel,
                                systemPrompt = systemPrompt,
                                messages = recoveryMessages,
                                tools = emptyList()
                            ),
                            onStatus = { detail -> _state.value = _state.value.copy(phaseDetail = detail) },
                            onDelta = { text ->
                                val now = System.currentTimeMillis()
                                if (now - lastPersistMs >= 80L) {
                                    lastPersistMs = now
                                    repository.updateMessageContent(assistantMsgId, text, statusTag = "STREAMING")
                                }
                            }
                        )
                    }

                    if (turnResult.error != null) {
                        val meta = buildDiagSuffix(turnResult)
                        repository.updateMessageContent(
                            assistantMsgId,
                            "Provider error: ${SecretRedactor.redact(turnResult.error)}$meta",
                            statusTag = "ERROR"
                        )
                        activeAssistantMsgId = null
                        repository.updateSessionStatus(sessionId, "ERROR")
                        _state.value = _state.value.copy(
                            isRunning = false,
                            phaseLabel = "ERROR",
                            phaseDetail = "",
                            elapsedSeconds = 0,
                            lastError = turnResult.error
                        )
                        if (!isSandboxSession) AgentForegroundService.stop(context)
                        return@launch
                    }

                    if (turnResult.usage.inputTokens > 0 || turnResult.usage.outputTokens > 0) {
                        repository.addSessionUsage(
                            sessionId,
                            turnResult.usage.inputTokens,
                            turnResult.usage.outputTokens,
                            turnResult.usage.estimatedCostUsd
                        )
                    }

                    val isTruncated = isTruncatedStopReason(turnResult.finishReason)
                    val trulyEmpty = turnResult.text.isBlank() &&
                        turnResult.toolCalls.isEmpty() &&
                        turnResult.reasoningPreview.isBlank()

                    if (trulyEmpty) {
                        val meta = buildDiagSuffix(turnResult)
                        repository.updateMessageContent(
                            assistantMsgId,
                            "Model returned an empty response after turn $step$meta. Tap Retry to try again.",
                            statusTag = "ERROR"
                        )
                        activeAssistantMsgId = null
                        repository.updateSessionStatus(sessionId, "ERROR")
                        _state.value = _state.value.copy(
                            isRunning = false,
                            phaseLabel = "ERROR",
                            phaseDetail = "",
                            elapsedSeconds = 0,
                            lastError = "Empty response (finish_reason=${turnResult.finishReason})"
                        )
                        if (!isSandboxSession) AgentForegroundService.stop(context)
                        return@launch
                    }

                    val finalText = visionFallbackNote + when {
                        turnResult.text.isNotBlank() -> turnResult.text
                        turnResult.toolCalls.isNotEmpty() -> "Executing ${turnResult.toolCalls.size} tool call(s)..."
                        else -> "Thinking: ${turnResult.reasoningPreview}"
                    }
                    val statusTag = if (isTruncated && turnResult.toolCalls.isEmpty()) "TRUNCATED" else "DONE"
                    repository.updateMessageContent(assistantMsgId, finalText, statusTag = statusTag)
                    activeAssistantMsgId = null

                    conversation.add(
                        LlmMessage(
                            role = LlmRole.ASSISTANT,
                            content = turnResult.text,
                            toolCalls = turnResult.toolCalls
                        )
                    )

                    if (turnResult.toolCalls.isEmpty()) {
                        repository.updateSessionStatus(sessionId, if (isTruncated) "TRUNCATED" else "COMPLETED")
                        _state.value = _state.value.copy(
                            isRunning = false,
                            phaseLabel = "IDLE",
                            phaseDetail = "",
                            elapsedSeconds = 0,
                            subTasks = emptyList()
                        )
                        if (!isSandboxSession) AgentForegroundService.stop(context)
                        return@launch
                    }

                    _state.value = _state.value.copy(phaseLabel = "ACTING")
                    didExecuteAnyTool = true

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

                    val resolvedModel = turnResult.activeModel.ifBlank { modelOverride ?: usableChain.first().defaultModel }
                    val forceVisionSet = forceVisionProviderIdsProvider()
                    val isForcedVision = if (turnResult.activeProviderId.isNotBlank()) {
                        turnResult.activeProviderId in forceVisionSet
                    } else {
                        preferredProviderId != null && preferredProviderId in forceVisionSet
                    }
                    val isVisionModel = isForcedVision || ModelFilter.isLikelyVisionModel(resolvedModel)

                    val pendingImageMessages = mutableListOf<LlmMessage>()
                    for ((tc, out) in results) {
                        var finalOut = out
                        val attachVision = tc.name == "screenshot" &&
                            !out.contains("[AccessibilityService not enabled]") &&
                            !out.contains("Screenshot error:")
                        val shotDisplayId = if (attachVision) {
                            runCatching {
                                json.parseToJsonElement(tc.argumentsJson).jsonObject["displayId"]?.jsonPrimitive?.intOrNull
                            }.getOrNull() ?: display.displayId
                        } else display.displayId
                        val imageAttachment = if (attachVision && isVisionModel) {
                            toolRegistry.getLatestScreenshotAttachment(shotDisplayId)
                        } else null

                        if (attachVision && !isVisionModel) {
                            finalOut += "\n[Vision note: active model '$resolvedModel' appears text-only; image attachment skipped. Enable Force Vision on this provider or switch to a Vision-capable model.]"
                        } else if (attachVision && imageAttachment == null) {
                            finalOut += "\n[Vision note: screenshot metadata captured, but JPEG cache image was unavailable or exceeded size bounds.]"
                        } else if (attachVision && isForcedVision && !ModelFilter.isLikelyVisionModel(resolvedModel)) {
                            finalOut += "\n[Vision note: Force Vision enabled — JPEG attached in follow-up user message for '$resolvedModel'.]"
                        } else if (attachVision && imageAttachment != null) {
                            finalOut += "\n[Vision note: screenshot JPEG (${imageAttachment.base64Data.length} base64 chars) attached in the follow-up user message for visual inspection.]"
                        }

                        repository.addMessage(
                            sessionId = sessionId,
                            role = "TOOL",
                            content = finalOut,
                            displayTag = displayTag,
                            toolCallId = tc.id,
                            toolName = tc.name,
                            toolCallsJson = json.encodeToString(tc),
                            statusTag = "OBSERVATION"
                        )
                        conversation.add(
                            LlmMessage(
                                role = LlmRole.TOOL,
                                content = finalOut,
                                toolCallId = tc.id,
                                toolName = tc.name
                            )
                        )
                        if (imageAttachment != null) {
                            pendingImageMessages += LlmMessage(
                                role = LlmRole.USER,
                                content = "Attached screenshot from tool observation ($displayTag, displayId=$shotDisplayId). Inspect the visible UI carefully.",
                                images = listOf(imageAttachment)
                            )
                        }
                    }
                    conversation.addAll(pendingImageMessages)
                }

                repository.addMessage(sessionId, "ASSISTANT", "Reached maximum tool loop steps ($MAX_STEPS). Tap Continue to keep going.", displayTag = displayTag, statusTag = "TRUNCATED")
                repository.updateSessionStatus(sessionId, "COMPLETED")
                _state.value = _state.value.copy(isRunning = false, phaseLabel = "IDLE", phaseDetail = "", elapsedSeconds = 0)
                if (!isSandboxSession) AgentForegroundService.stop(context)
            } catch (_: CancellationException) {
                withContext(NonCancellable) {
                    activeAssistantMsgId?.let { id ->
                        runCatching { repository.updateMessageContent(id, "(stopped by user)", statusTag = "ERROR") }
                    }
                    repository.updateSessionStatus(sessionId, "STOPPED")
                }
                _state.value = _state.value.copy(isRunning = false, phaseLabel = "STOPPED", phaseDetail = "", elapsedSeconds = 0, pendingConfirmation = null, subTasks = emptyList())
                if (!isSandboxSession) AgentForegroundService.stop(context)
            } catch (t: Throwable) {
                val safeErr = SecretRedactor.redact(t.message.orEmpty().ifBlank { t::class.simpleName.orEmpty() })
                diagnostics?.log(
                    DiagnosticEvent(
                        kind = "LLM",
                        sessionId = sessionId,
                        error = "AgentEngine crash: $safeErr",
                        isSandbox = isSandboxSession
                    )
                )
                activeAssistantMsgId?.let { id ->
                    runCatching { repository.updateMessageContent(id, "Agent error: $safeErr", statusTag = "ERROR") }
                } ?: repository.addMessage(sessionId, "ASSISTANT", "Agent error: $safeErr", displayTag = displayTag, statusTag = "ERROR")
                repository.updateSessionStatus(sessionId, "ERROR")
                _state.value = _state.value.copy(isRunning = false, phaseLabel = "ERROR", phaseDetail = "", elapsedSeconds = 0, lastError = safeErr)
                if (!isSandboxSession) AgentForegroundService.stop(context)
            } finally {
                isStartingOrRunning.set(false)
            }
        }
        return true
    }

    private fun isTruncatedStopReason(reason: String): Boolean {
        val r = reason.lowercase()
        return r == "length" || r == "max_tokens" || r == "interrupted"
    }

    private fun looksLikeUnsupportedImageError(err: String?): Boolean {
        if (err.isNullOrBlank()) return false
        val low = err.lowercase()
        return listOf("image", "vision", "multimodal", "image_url", "inline_data", "inlinedata", "media_type", "content must be a string", "does not support", "unsupported")
            .any { it in low }
    }

    private fun buildDiagSuffix(res: TurnResult): String {
        val parts = mutableListOf<String>()
        if (res.providerLabel.isNotBlank()) parts += res.providerLabel
        if (res.httpStatus != null) parts += "http=${res.httpStatus}"
        if (res.finishReason.isNotBlank()) parts += "finish=${res.finishReason}"
        if (res.latencyMs > 0) parts += "${res.latencyMs}ms"
        return if (parts.isEmpty()) "" else "\n[${parts.joinToString(" • ")}]"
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
        val startMs = System.currentTimeMillis()
        val risk = RiskClassifier.classify(tc.name, tc.argumentsJson)
        val policy = policyMatrix.actionFor(tier, risk)
        val redactedArgs = SecretRedactor.redact(tc.argumentsJson)

        if (policy == PolicyAction.DENY) {
            val msg = "$displayTag\n[BLOCKED by Tier ${tier.level} policy: ${risk.name}] Tool '${tc.name}' was denied."
            repository.logAudit(sessionId, tier, displayId, displayName, tc.name, redactedArgs, risk.name, policy.name, false, "DENIED", msg)
            diagnostics?.log(
                DiagnosticEvent(
                    kind = "TOOL",
                    sessionId = sessionId,
                    toolName = tc.name,
                    toolCallsJson = redactedArgs,
                    latencyMs = System.currentTimeMillis() - startMs,
                    error = "DENIED by policy",
                    resultPreview = msg,
                    isSandbox = isSandboxSession
                )
            )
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
                diagnostics?.log(
                    DiagnosticEvent(
                        kind = "TOOL",
                        sessionId = sessionId,
                        toolName = tc.name,
                        toolCallsJson = redactedArgs,
                        latencyMs = System.currentTimeMillis() - startMs,
                        error = "User denied",
                        resultPreview = msg,
                        isSandbox = isSandboxSession
                    )
                )
                return msg
            }
        }

        val result = toolRegistry.execute(tc.name, tc.argumentsJson, tier, displayId, rootEnabledByUser)
        val output = result.getOrElse { "Tool error: ${it.message}" }
        val outcome = if (result.isSuccess) "OK" else "ERROR"
        val elapsed = System.currentTimeMillis() - startMs
        repository.logAudit(sessionId, tier, displayId, displayName, tc.name, redactedArgs, risk.name, policy.name, approvedByUser, outcome, output)
        diagnostics?.log(
            DiagnosticEvent(
                kind = "TOOL",
                sessionId = sessionId,
                toolName = tc.name,
                toolCallsJson = redactedArgs,
                latencyMs = elapsed,
                error = if (result.isFailure) output.take(400) else "",
                resultPreview = output.take(500),
                isSandbox = isSandboxSession
            )
        )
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
        val reasoningPreview: String = "",
        val toolCalls: List<ToolCallRequest> = emptyList(),
        val usage: TokenUsage = TokenUsage(),
        val finishReason: String = "",
        val httpStatus: Int? = null,
        val latencyMs: Long = 0L,
        val providerLabel: String = "",
        val activeProviderId: String = "",
        val activeModel: String = "",
        val error: String? = null
    )

    private suspend fun callWithFallback(
        sessionId: String,
        chain: List<ProviderProfile>,
        preferredProviderId: String?,
        modelOverride: String?,
        request: LlmRequest,
        onStatus: (String) -> Unit,
        onDelta: suspend (String) -> Unit
    ): TurnResult {
        var lastResult = TurnResult(error = "No provider succeeded")
        for (provider in chain) {
            val keys: List<String?> = repository.getProviderKeys(provider).ifEmpty { listOf(null) }
            val model = if (provider.id == preferredProviderId && !modelOverride.isNullOrBlank()) {
                modelOverride
            } else {
                provider.defaultModel
            }

            for ((kIdx, cred) in keys.withIndex()) {
                val keyLabel = if (keys.size > 1) " [key ${kIdx + 1}/${keys.size}]" else ""
                val client = clientFactory(provider, cred)
                val startMs = System.currentTimeMillis()
                _state.value = _state.value.copy(activeProviderLabel = "${provider.name}$keyLabel • $model")
                onStatus("Waiting for $model$keyLabel…")

                val accText = StringBuilder()
                val accReasoning = StringBuilder()
                val calls = mutableListOf<ToolCallRequest>()
                var usage = TokenUsage()
                var errMsg: String? = null
                var errCode: Int? = null
                var httpStatus: Int? = null
                var finishReason = ""

                val finished = withTimeoutOrNull(185_000L) {
                    client.streamChat(request.copy(model = model)).collect { event ->
                        when (event) {
                            is LlmStreamEvent.HttpResponse -> httpStatus = event.statusCode
                            is LlmStreamEvent.ReasoningDelta -> {
                                accReasoning.append(event.text)
                                onStatus("Thinking… (${TokenCostEstimator.approxTokens(accReasoning.toString())} tok)$keyLabel")
                            }
                            is LlmStreamEvent.TextDelta -> {
                                accText.append(event.text)
                                onDelta(accText.toString())
                            }
                            is LlmStreamEvent.ToolCallReady -> calls.add(event.toolCall)
                            is LlmStreamEvent.UsageUpdate -> usage += event.usage
                            is LlmStreamEvent.Error -> {
                                errMsg = "${provider.name}$keyLabel: ${event.message}"
                                errCode = event.httpCode
                                if (event.httpCode != null) httpStatus = event.httpCode
                            }
                            is LlmStreamEvent.Completed -> finishReason = event.stopReason
                        }
                    }
                    true
                }
                val latencyMs = System.currentTimeMillis() - startMs
                if (finished == null) {
                    errMsg = "${provider.name}$keyLabel: Timed out after 185s waiting for $model."
                    finishReason = "timeout"
                }

                val callsJson = if (calls.isNotEmpty()) runCatching { json.encodeToString(calls) }.getOrDefault("") else ""
                diagnostics?.log(
                    DiagnosticEvent(
                        kind = "LLM",
                        sessionId = sessionId,
                        provider = "${provider.name}$keyLabel",
                        model = model,
                        finishReason = finishReason,
                        inputTokens = usage.inputTokens,
                        outputTokens = usage.outputTokens,
                        latencyMs = latencyMs,
                        httpStatus = httpStatus ?: errCode,
                        toolCallsJson = callsJson,
                        error = errMsg.orEmpty(),
                        resultPreview = accText.toString().take(240),
                        isSandbox = isSandboxSession
                    )
                )

                if (errMsg == null) {
                    val finalUsage = if (usage.inputTokens == 0 && usage.outputTokens == 0 && (accText.isNotEmpty() || accReasoning.isNotEmpty())) {
                        val estIn = TokenCostEstimator.approxTokens(request.systemPrompt + request.messages.joinToString(" ") { it.content })
                        val estOut = TokenCostEstimator.approxTokens(accText.toString() + accReasoning.toString())
                        TokenUsage(estIn, estOut, TokenCostEstimator.estimate(model, estIn, estOut, provider.kind))
                    } else usage
                    return TurnResult(
                        text = accText.toString(),
                        reasoningPreview = accReasoning.toString(),
                        toolCalls = calls,
                        usage = finalUsage,
                        finishReason = finishReason,
                        httpStatus = httpStatus,
                        latencyMs = latencyMs,
                        providerLabel = "${provider.name} • $model",
                        activeProviderId = provider.id,
                        activeModel = model,
                        error = null
                    )
                }

                lastResult = TurnResult(
                    finishReason = finishReason,
                    httpStatus = httpStatus ?: errCode,
                    latencyMs = latencyMs,
                    providerLabel = "${provider.name}$keyLabel • $model",
                    activeProviderId = provider.id,
                    activeModel = model,
                    error = errMsg
                )
                val shouldTryNextKey = kIdx < keys.lastIndex && errCode !in listOf(400, 404, 410, 415, 422)
                if (shouldTryNextKey) {
                    onStatus("${provider.name}: key ${kIdx + 1} failed — switching to key ${kIdx + 2}/${keys.size}…")
                    continue
                } else {
                    break
                }
            }
        }
        return lastResult
    }

    private suspend fun buildHistory(sessionId: String): List<LlmMessage> {
        val rawSliced = repository.getMessages(sessionId).takeLast(32)
        val firstUserIdx = rawSliced.indexOfFirst { it.role == "USER" }
        val raw = if (firstUserIdx >= 0) rawSliced.drop(firstUserIdx) else emptyList()
        val out = mutableListOf<LlmMessage>()
        var i = 0
        while (i < raw.size) {
            val m = raw[i]
            when (m.role) {
                "USER" -> {
                    out.add(LlmMessage(LlmRole.USER, m.content))
                    i++
                }
                "ASSISTANT" -> {
                    val badStatus = m.statusTag == "ERROR" || m.statusTag == "NO_PROVIDER" || m.statusTag == "STREAMING"
                    val isPlaceholder = m.content.startsWith("Executing ") && m.content.contains("tool call")
                    val pairedTools = mutableListOf<Pair<ToolCallRequest, LlmMessage>>()
                    var j = i + 1
                    while (j < raw.size && raw[j].role == "TOOL") {
                        val tm = raw[j]
                        val tc = tm.toolCallsJson?.let { rawJson ->
                            runCatching { json.decodeFromString<ToolCallRequest>(rawJson) }.getOrNull()
                        }
                        if (tc != null) {
                            pairedTools.add(
                                tc to LlmMessage(
                                    role = LlmRole.TOOL,
                                    content = tm.content,
                                    toolCallId = tc.id,
                                    toolName = tc.name
                                )
                            )
                        }
                        j++
                    }
                    if (pairedTools.isNotEmpty()) {
                        val contentText = if (isPlaceholder) "" else m.content
                        out.add(LlmMessage(LlmRole.ASSISTANT, contentText, toolCalls = pairedTools.map { it.first }))
                        pairedTools.forEach { out.add(it.second) }
                    } else if (!badStatus && !isPlaceholder && m.content.isNotBlank()) {
                        val prev = out.lastOrNull()
                        if (prev != null && prev.role == LlmRole.ASSISTANT && prev.toolCalls.isEmpty()) {
                            out[out.lastIndex] = prev.copy(content = "${prev.content}\n\n${m.content}")
                        } else {
                            out.add(LlmMessage(LlmRole.ASSISTANT, m.content))
                        }
                    }
                    i = j
                }
                "TOOL" -> i++
                else -> i++
            }
        }
        return out
    }

    private fun buildSystemPrompt(
        requestedTier: ControlTier,
        effectiveTier: ControlTier,
        tierStatus: TierStatusSnapshot,
        displayTag: String
    ): String {
        val statusSummary = PrivilegedTierDetector.formatStatusSummary(requestedTier, tierStatus)
        val workspaceListing = toolRegistry.workspaceSummary()
        val sandboxNote = if (isSandboxSession) {
            "\nMODE: ISOLATED SELF-TEST SANDBOX WINDOW. You cannot access system settings, main chat history, or main workspace files."
        } else ""
        return """You are DexAI, an unrestricted autonomous Android & Samsung DeX agent trusted by the user.
$statusSummary
Active target display: $displayTag.
Current workspace contents: $workspaceListing$sandboxNote
Always state which displayId you are observing or acting on when using display tools.
Act decisively and autonomously: inspect UI with `read_screen(displayId)` / `screenshot(displayId)`, interact with `click_node(query)`, `scroll(direction)`, `type_text`, `tap`, `swipe`, `press_key`, discover and launch apps with `list_apps(query)` / `launch_app`, bootstrap Linux tools with `install_companion_app(app="termux")` / `termux_exec`, research any public HTTPS resource with `web_search` / `fetch_url`, and evolve code via workspace tools + `build_exec`.
If a user request is very short, ambiguous, or unclear (for example "?" or a greeting), ask a concise clarifying question directly instead of calling tools unnecessarily.
When executing tasks, verify actual outcomes directly with tools and summarize only real facts, outputs, and errors clearly for the user.
Use `read_diagnostics` to inspect recent LLM errors, finish_reason, tokens, latency, or crashes when debugging."""
    }

    companion object {
        private const val MAX_STEPS = 40
    }
}
