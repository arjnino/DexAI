package com.example.dexai.core.protocol

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

@Serializable
enum class ProviderKind(val displayName: String, val defaultBaseUrl: String, val supportsOAuth: Boolean = false) {
    NVIDIA_NIM("NVIDIA NIM", "https://integrate.api.nvidia.com/v1"),
    OPENAI("OpenAI", "https://api.openai.com/v1"),
    OPENAI_COMPATIBLE("OpenAI-Compatible", "https://api.openai.com/v1"),
    ANTHROPIC("Anthropic", "https://api.anthropic.com/v1"),
    GEMINI("Gemini", "https://generativelanguage.googleapis.com/v1beta"),
    OPENROUTER("OpenRouter", "https://openrouter.ai/api/v1", supportsOAuth = true),
    OLLAMA("Ollama (Local)", "http://127.0.0.1:11434/v1"),
    LM_STUDIO("LM Studio (Local)", "http://127.0.0.1:1234/v1"),
    GOOGLE_OAUTH("Google OAuth2", "https://generativelanguage.googleapis.com/v1beta", supportsOAuth = true),
    CUSTOM_OAUTH_PKCE("OAuth2 PKCE", "https://api.openai.com/v1", supportsOAuth = true),
    CUSTOM_DEVICE_CODE("OAuth2 Device Code", "https://api.openai.com/v1", supportsOAuth = true)
}

@Serializable
enum class AuthMode {
    API_KEY,
    OAUTH_PKCE,
    OAUTH_DEVICE_CODE,
    NONE_LOCAL
}

@Serializable
data class ProviderProfile(
    val id: String,
    val name: String,
    val kind: ProviderKind,
    val authMode: AuthMode,
    val baseUrl: String,
    val defaultModel: String,
    val availableModels: List<String> = emptyList(),
    val enabled: Boolean = true,
    val fallbackPriority: Int = 0,
    val oauthClientId: String = "",
    val oauthAuthEndpoint: String = "",
    val oauthTokenEndpoint: String = "",
    val oauthDeviceEndpoint: String = "",
    val oauthScopes: String = ""
)

@Serializable
data class ModelInfo(
    val id: String,
    val displayName: String = id,
    val contextWindow: Int? = null
)

@Serializable
enum class LlmRole {
    SYSTEM,
    USER,
    ASSISTANT,
    TOOL
}

@Serializable
data class ToolCallRequest(
    val id: String,
    val name: String,
    val argumentsJson: String,
    val thoughtSignature: String? = null
)

@Serializable
data class LlmImageAttachment(
    val mimeType: String = "image/jpeg",
    val base64Data: String,
    val label: String = ""
) {
    companion object {
        const val MAX_BASE64_CHARS = 2_000_000 // ~1.5 MB raw JPEG ceiling
    }
}

@Serializable
data class LlmMessage(
    val role: LlmRole,
    val content: String,
    val toolCallId: String? = null,
    val toolName: String? = null,
    val toolCalls: List<ToolCallRequest> = emptyList(),
    val images: List<LlmImageAttachment> = emptyList()
)

@Serializable
data class ToolDefinition(
    val name: String,
    val description: String,
    val parametersSchema: JsonObject
)

@Serializable
data class TokenUsage(
    val inputTokens: Int = 0,
    val outputTokens: Int = 0,
    val estimatedCostUsd: Double = 0.0
) {
    operator fun plus(other: TokenUsage) = TokenUsage(
        inputTokens = inputTokens + other.inputTokens,
        outputTokens = outputTokens + other.outputTokens,
        estimatedCostUsd = estimatedCostUsd + other.estimatedCostUsd
    )
}

data class LlmRequest(
    val model: String,
    val systemPrompt: String,
    val messages: List<LlmMessage>,
    val tools: List<ToolDefinition> = emptyList(),
    val maxTokens: Int = 8192,
    val temperature: Double = 0.2
)

sealed interface LlmStreamEvent {
    data class HttpResponse(val statusCode: Int) : LlmStreamEvent
    data class TextDelta(val text: String) : LlmStreamEvent
    data class ReasoningDelta(val text: String) : LlmStreamEvent
    data class ToolCallReady(val toolCall: ToolCallRequest) : LlmStreamEvent
    data class UsageUpdate(val usage: TokenUsage) : LlmStreamEvent
    data class Completed(val stopReason: String) : LlmStreamEvent
    data class Error(val message: String, val httpCode: Int? = null) : LlmStreamEvent
}

data class ConnectionTestResult(
    val success: Boolean,
    val latencyMs: Long,
    val message: String,
    val models: List<ModelInfo> = emptyList()
)

/**
 * Provider-agnostic interface implemented for OpenAI-compatible, Anthropic,
 * Gemini, OpenRouter, Ollama, and LM Studio.
 */
interface LlmProviderClient {
    val profile: ProviderProfile
    fun streamChat(request: LlmRequest): Flow<LlmStreamEvent>
    suspend fun fetchModels(): List<ModelInfo>
    suspend fun testConnection(): ConnectionTestResult
}

object TokenCostEstimator {
    fun estimate(model: String, inputTokens: Int, outputTokens: Int, kind: ProviderKind): Double {
        if (kind == ProviderKind.OLLAMA || kind == ProviderKind.LM_STUDIO) return 0.0
        val m = model.lowercase()
        val (inPer1M, outPer1M) = when {
            "opus" in m -> 15.0 to 75.0
            "sonnet" in m -> 3.0 to 15.0
            "haiku" in m -> 0.8 to 4.0
            "gpt-4o-mini" in m -> 0.15 to 0.60
            "gpt-4o" in m -> 2.50 to 10.0
            "flash" in m -> 0.10 to 0.40
            "pro" in m && "gemini" in m -> 1.25 to 5.0
            else -> 1.0 to 3.0
        }
        return (inputTokens / 1_000_000.0) * inPer1M + (outputTokens / 1_000_000.0) * outPer1M
    }

    fun approxTokens(text: String): Int = if (text.isBlank()) 0 else (text.length / 4).coerceAtLeast(1)
}

/**
 * Filters fetched provider model lists down to chat-capable models by default,
 * hiding embeddings, rerankers, detectors, safety guards, OCR, speech, and image models.
 */
object ModelFilter {
    private val nonChatKeywords = listOf(
        "embed", "embedding", "rerank", "bge-", "e5-", "arctic-embed",
        "detector", "guard", "shield", "moderation", "content-safety", "safety",
        "synthetic-video", "gliner", "pii", "decision", "decider", "calibration",
        "translate", "nvclip", "reward", "parse", "ocr", "table-extract",
        "graphic-elements", "page-elements", "whisper", "asr", "tts",
        "audio-transcrib", "speech", "riva", "diffusion", "sdxl", "flux",
        "imagen", "dall-e", "stable-diffusion", "video", "cosmos-predict",
        "clip", "siglip", "streampetr", "bevformer", "grounding-dino",
        "sam2", "alphafold", "boltz", "evo2", "protein", "esm2",
        "diffdock", "molmim", "genmol", "msa-search", "rfdiffusion",
        "aqa", "imagen-", "veo-", "lyria", "text-embedding"
    )

    fun isLikelyChatModel(modelId: String): Boolean {
        val m = modelId.lowercase()
        return nonChatKeywords.none { it in m }
    }

    fun filterChatModels(models: List<String>, chatOnly: Boolean): List<String> =
        if (chatOnly) models.filter(::isLikelyChatModel) else models

    private val visionKeywords = listOf(
        "vision", "-vl", "_vl", "gpt-4o", "gpt-4.1", "gpt-5", "claude-3", "claude-4",
        "sonnet", "opus", "haiku", "gemini", "omni", "multimodal", "pixtral",
        "llava", "gemma-3", "gemma3", "llama-3.2-11b", "llama-3.2-90b", "llama-4",
        "phi-4-multimodal", "qwen2.5-vl", "qwen3-vl", "qwen4"
    )

    fun isLikelyVisionModel(modelId: String): Boolean {
        val m = modelId.lowercase()
        return visionKeywords.any { it in m }
    }
}
