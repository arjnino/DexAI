package com.example.dexai.core.protocol

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.UUID
import java.util.concurrent.TimeUnit

private val json = Json { ignoreUnknownKeys = true; isLenient = true }
private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

fun createDefaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(20, TimeUnit.SECONDS)
    .readTimeout(90, TimeUnit.SECONDS)
    .writeTimeout(30, TimeUnit.SECONDS)
    .callTimeout(180, TimeUnit.SECONDS)
    .build()

fun createLlmClient(
    profile: ProviderProfile,
    credential: String?,
    httpClient: OkHttpClient = createDefaultHttpClient()
): LlmProviderClient = when (profile.kind) {
    ProviderKind.ANTHROPIC -> AnthropicClient(profile, credential, httpClient)
    ProviderKind.GEMINI, ProviderKind.GOOGLE_OAUTH -> GeminiRestClient(profile, credential, httpClient)
    else -> OpenAiCompatibleClient(profile, credential, httpClient)
}

private fun formatHttpError(code: Int, body: String): String {
    val clean = body.take(400).trim()
    val hint = when (code) {
        401, 403 -> " (Check your API key or token permissions)"
        404 -> " (Endpoint or model not found — verify Base URL and click Fetch Models)"
        410 -> " (This model is deprecated/retired — click Fetch Models to pick an active model)"
        429 -> " (Rate limited — wait a moment or try another model)"
        else -> ""
    }
    return "HTTP $code$hint: $clean"
}

/**
 * OpenAI-compatible SSE client supporting OpenAI, OpenRouter, Ollama (/v1),
 * LM Studio (/v1), and custom OpenAI-compatible endpoints.
 */
class OpenAiCompatibleClient(
    override val profile: ProviderProfile,
    private val credential: String?,
    private val httpClient: OkHttpClient
) : LlmProviderClient {

    private fun baseUrl(): String = profile.baseUrl.trimEnd('/')

    private fun Request.Builder.applyAuth(): Request.Builder {
        if (!credential.isNullOrBlank()) {
            header("Authorization", "Bearer $credential")
        }
        if (profile.kind == ProviderKind.OPENROUTER) {
            header("X-Title", "DexAI Android")
        }
        return this
    }

    override fun streamChat(request: LlmRequest): Flow<LlmStreamEvent> = flow {
        val messagesJson = buildJsonArray {
            if (request.systemPrompt.isNotBlank()) {
                add(buildJsonObject {
                    put("role", "system")
                    put("content", request.systemPrompt)
                })
            }
            for (msg in request.messages) {
                when (msg.role) {
                    LlmRole.SYSTEM -> add(buildJsonObject {
                        put("role", "system")
                        put("content", msg.content)
                    })
                    LlmRole.USER -> add(buildJsonObject {
                        put("role", "user")
                        val safeImages = msg.images.filter {
                            it.base64Data.isNotBlank() && it.base64Data.length <= LlmImageAttachment.MAX_BASE64_CHARS
                        }
                        if (safeImages.isEmpty()) {
                            put("content", msg.content)
                        } else {
                            put("content", buildJsonArray {
                                if (msg.content.isNotBlank()) {
                                    add(buildJsonObject {
                                        put("type", "text")
                                        put("text", msg.content)
                                    })
                                }
                                safeImages.forEach { img ->
                                    add(buildJsonObject {
                                        put("type", "image_url")
                                        put("image_url", buildJsonObject {
                                            put("url", "data:${img.mimeType};base64,${img.base64Data}")
                                        })
                                    })
                                }
                            })
                        }
                    })
                    LlmRole.ASSISTANT -> add(buildJsonObject {
                        put("role", "assistant")
                        put("content", msg.content)
                        if (msg.toolCalls.isNotEmpty()) {
                            put("tool_calls", buildJsonArray {
                                msg.toolCalls.forEach { tc ->
                                    add(buildJsonObject {
                                        put("id", tc.id)
                                        put("type", "function")
                                        put("function", buildJsonObject {
                                            put("name", tc.name)
                                            put("arguments", tc.argumentsJson)
                                        })
                                    })
                                }
                            })
                        }
                    })
                    LlmRole.TOOL -> add(buildJsonObject {
                        put("role", "tool")
                        put("tool_call_id", msg.toolCallId ?: "")
                        put("content", msg.content)
                    })
                }
            }
        }

        fun buildPayload(includeStreamOptions: Boolean, maxTokensOverride: Int) = buildJsonObject {
            put("model", request.model)
            put("stream", true)
            if (includeStreamOptions) {
                put("stream_options", buildJsonObject {
                    put("include_usage", true)
                })
            }
            put("max_tokens", maxTokensOverride)
            put("temperature", request.temperature)
            put("messages", messagesJson)
            if (request.tools.isNotEmpty()) {
                put("tools", buildJsonArray {
                    request.tools.forEach { tool ->
                        add(buildJsonObject {
                            put("type", "function")
                            put("function", buildJsonObject {
                                put("name", tool.name)
                                put("description", tool.description)
                                put("parameters", tool.parametersSchema)
                            })
                        })
                    }
                })
            }
        }

        val currentJob = currentCoroutineContext()[Job]
        var useStreamOptions = true
        var maxTokensToSend = request.maxTokens
        var attempt = 0

        while (attempt < 3) {
            attempt++
            val httpReq = Request.Builder()
                .url("${baseUrl()}/chat/completions")
                .applyAuth()
                .header("Accept", "text/event-stream, application/json")
                .post(buildPayload(useStreamOptions, maxTokensToSend).toString().toRequestBody(JSON_MEDIA))
                .build()

            val call = httpClient.newCall(httpReq)
            val cancelHandle = currentJob?.invokeOnCompletion { if (it != null) call.cancel() }
            try {
                val response = call.execute()
                var retryMaxTokens = false
                val shouldRetryWithoutStreamOptions = response.use { resp ->
                    if (!resp.isSuccessful) {
                        val errBody = resp.body?.string().orEmpty()
                        if (resp.code == 400 && useStreamOptions && "stream_options" in errBody.lowercase()) {
                            return@use true
                        }
                        if (resp.code == 400 && maxTokensToSend > 4096 && "max_tokens" in errBody.lowercase()) {
                            retryMaxTokens = true
                            return@use false
                        }
                        emit(LlmStreamEvent.Error(formatHttpError(resp.code, errBody), resp.code))
                        return@flow
                    }
                    emit(LlmStreamEvent.HttpResponse(resp.code))
                    val body = resp.body ?: run {
                        emit(LlmStreamEvent.Error("Empty response body"))
                        return@flow
                    }

                    val contentType = resp.header("Content-Type").orEmpty().lowercase()
                    val isLikelySse = "text/event-stream" in contentType

                    val partialToolIds = mutableMapOf<Int, String>()
                    val partialToolNames = mutableMapOf<Int, String>()
                    val partialToolArgs = mutableMapOf<Int, StringBuilder>()
                    var inTokens = 0
                    var outTokens = 0
                    var sawSseData = false
                    var sawAnyContent = false
                    var sawDoneMarker = false
                    var finishReason: String? = null
                    val rawBuffer = if (!isLikelySse) StringBuilder() else null

                    BufferedReader(InputStreamReader(body.byteStream(), Charsets.UTF_8)).useLines { lines ->
                        for (line in lines) {
                            if (currentJob?.isCancelled == true) {
                                call.cancel()
                                throw CancellationException("Cancelled")
                            }
                            if (!line.startsWith("data:")) {
                                if (rawBuffer != null && rawBuffer.length < 512_000) {
                                    rawBuffer.append(line).append('\n')
                                }
                                continue
                            }
                            sawSseData = true
                            val data = line.removePrefix("data:").trim()
                            if (data == "[DONE]") {
                                sawDoneMarker = true
                                break
                            }
                            val obj = runCatching { json.parseToJsonElement(data).jsonObject }.getOrNull() ?: continue
                            val errObj = obj["error"]?.jsonObject
                            if (errObj != null) {
                                val msg = errObj["message"]?.jsonPrimitive?.contentOrNull ?: errObj.toString()
                                emit(LlmStreamEvent.Error("Provider stream error: $msg", resp.code))
                                return@flow
                            }
                            val usage = obj["usage"]?.jsonObject
                            if (usage != null) {
                                inTokens = usage["prompt_tokens"]?.jsonPrimitive?.intOrNull ?: inTokens
                                outTokens = usage["completion_tokens"]?.jsonPrimitive?.intOrNull ?: outTokens
                            }
                            val choice = obj["choices"]?.jsonArray?.firstOrNull()?.jsonObject ?: continue
                            choice["finish_reason"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() && it != "null" }?.let {
                                finishReason = it
                                sawDoneMarker = true
                            }
                            val delta = choice["delta"]?.jsonObject ?: choice["message"]?.jsonObject ?: continue
                            val reasoning = delta["reasoning_content"]?.jsonPrimitive?.contentOrNull
                                ?: delta["reasoning"]?.jsonPrimitive?.contentOrNull
                            if (!reasoning.isNullOrEmpty()) {
                                sawAnyContent = true
                                emit(LlmStreamEvent.ReasoningDelta(reasoning))
                            }
                            val text = delta["content"]?.jsonPrimitive?.contentOrNull
                            if (!text.isNullOrEmpty()) {
                                sawAnyContent = true
                                emit(LlmStreamEvent.TextDelta(text))
                            }
                            val toolCalls = delta["tool_calls"]?.jsonArray
                            toolCalls?.forEach { elem ->
                                sawAnyContent = true
                                val tc = elem.jsonObject
                                val idx = tc["index"]?.jsonPrimitive?.intOrNull ?: 0
                                tc["id"]?.jsonPrimitive?.contentOrNull?.let { partialToolIds[idx] = it }
                                val fn = tc["function"]?.jsonObject
                                fn?.get("name")?.jsonPrimitive?.contentOrNull?.let {
                                    partialToolNames[idx] = (partialToolNames[idx] ?: "") + it
                                }
                                fn?.get("arguments")?.jsonPrimitive?.contentOrNull?.let {
                                    partialToolArgs.getOrPut(idx) { StringBuilder() }.append(it)
                                }
                            }
                        }
                    }

                    // Fallback: server returned non-SSE standard JSON body
                    if (!sawSseData && rawBuffer != null && rawBuffer.isNotBlank()) {
                        val root = runCatching { json.parseToJsonElement(rawBuffer.toString().trim()).jsonObject }.getOrNull()
                        if (root != null) {
                            val errObj = root["error"]?.jsonObject
                            if (errObj != null) {
                                val msg = errObj["message"]?.jsonPrimitive?.contentOrNull ?: errObj.toString()
                                emit(LlmStreamEvent.Error("Provider error: $msg"))
                                return@flow
                            }
                            val usage = root["usage"]?.jsonObject
                            if (usage != null) {
                                inTokens = usage["prompt_tokens"]?.jsonPrimitive?.intOrNull ?: inTokens
                                outTokens = usage["completion_tokens"]?.jsonPrimitive?.intOrNull ?: outTokens
                            }
                            val firstChoice = root["choices"]?.jsonArray?.firstOrNull()?.jsonObject
                            firstChoice?.get("finish_reason")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() && it != "null" }?.let {
                                finishReason = it
                                sawDoneMarker = true
                            }
                            val msg = firstChoice?.get("message")?.jsonObject
                            val reasoning = msg?.get("reasoning_content")?.jsonPrimitive?.contentOrNull
                                ?: msg?.get("reasoning")?.jsonPrimitive?.contentOrNull
                            if (!reasoning.isNullOrEmpty()) {
                                sawAnyContent = true
                                emit(LlmStreamEvent.ReasoningDelta(reasoning))
                            }
                            val text = msg?.get("content")?.jsonPrimitive?.contentOrNull
                            if (!text.isNullOrEmpty()) {
                                sawAnyContent = true
                                emit(LlmStreamEvent.TextDelta(text))
                            }
                            msg?.get("tool_calls")?.jsonArray?.forEachIndexed { idx, elem ->
                                sawAnyContent = true
                                val tc = elem.jsonObject
                                val fn = tc["function"]?.jsonObject
                                val name = fn?.get("name")?.jsonPrimitive?.contentOrNull ?: return@forEachIndexed
                                partialToolIds[idx] = tc["id"]?.jsonPrimitive?.contentOrNull
                                    ?: "call_${UUID.randomUUID().toString().take(8)}"
                                partialToolNames[idx] = name
                                partialToolArgs[idx] = StringBuilder(fn["arguments"]?.jsonPrimitive?.contentOrNull ?: "{}")
                            }
                        } else {
                            emit(LlmStreamEvent.Error("Unexpected non-SSE response: ${rawBuffer.toString().take(240)}"))
                            return@flow
                        }
                    }

                    partialToolNames.keys.sorted().forEach { idx ->
                        emit(
                            LlmStreamEvent.ToolCallReady(
                                ToolCallRequest(
                                    id = partialToolIds[idx] ?: "call_${UUID.randomUUID().toString().take(8)}",
                                    name = partialToolNames[idx].orEmpty(),
                                    argumentsJson = partialToolArgs[idx]?.toString()?.ifBlank { "{}" } ?: "{}"
                                )
                            )
                        )
                    }
                    if (inTokens > 0 || outTokens > 0) {
                        emit(
                            LlmStreamEvent.UsageUpdate(
                                TokenUsage(
                                    inputTokens = inTokens,
                                    outputTokens = outTokens,
                                    estimatedCostUsd = TokenCostEstimator.estimate(request.model, inTokens, outTokens, profile.kind)
                                )
                            )
                        )
                    }
                    if (!sawAnyContent) {
                        val reasonPart = finishReason?.let { " (finish_reason=$it)" }.orEmpty()
                        emit(LlmStreamEvent.Error("Empty response stream$reasonPart from ${profile.name}", resp.code))
                        return@flow
                    }
                    val resolvedStop = when {
                        finishReason != null -> finishReason!!
                        partialToolNames.isNotEmpty() -> "tool_calls"
                        sawDoneMarker -> "stop"
                        else -> "interrupted"
                    }
                    emit(LlmStreamEvent.Completed(resolvedStop))
                    false
                }
                if (shouldRetryWithoutStreamOptions) {
                    useStreamOptions = false
                    continue
                }
                if (retryMaxTokens) {
                    maxTokensToSend = 4096
                    continue
                }
                return@flow
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                val msg = if (t is java.net.SocketTimeoutException) {
                    "Timed out waiting for ${profile.name} (${request.model}). Model may be overloaded or very slow."
                } else {
                    t.message ?: "Network error"
                }
                emit(LlmStreamEvent.Error(msg))
                return@flow
            } finally {
                cancelHandle?.dispose()
            }
        }
    }.flowOn(Dispatchers.IO)

    override suspend fun fetchModels(): List<ModelInfo> = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url("${baseUrl()}/models")
            .applyAuth()
            .get()
            .build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("HTTP ${resp.code}: ${resp.message}")
            }
            val body = resp.body?.string().orEmpty()
            val root = json.parseToJsonElement(body).jsonObject
            val arr = root["data"]?.jsonArray ?: JsonArray(emptyList())
            arr.mapNotNull { item ->
                val obj = item.jsonObject
                val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                ModelInfo(
                    id = id,
                    displayName = obj["name"]?.jsonPrimitive?.contentOrNull ?: id,
                    contextWindow = obj["context_length"]?.jsonPrimitive?.intOrNull
                )
            }
        }
    }

    override suspend fun testConnection(): ConnectionTestResult = withContext(Dispatchers.IO) {
        val start = System.currentTimeMillis()
        runCatching {
            val models = fetchModels()
            ConnectionTestResult(
                success = true,
                latencyMs = System.currentTimeMillis() - start,
                message = "Connected (${models.size} models)",
                models = models
            )
        }.getOrElse { err ->
            ConnectionTestResult(
                success = false,
                latencyMs = System.currentTimeMillis() - start,
                message = err.message ?: "Connection failed"
            )
        }
    }
}

/**
 * Anthropic Messages API SSE client using x-api-key header.
 */
class AnthropicClient(
    override val profile: ProviderProfile,
    private val credential: String?,
    private val httpClient: OkHttpClient
) : LlmProviderClient {

    private fun baseUrl(): String = profile.baseUrl.trimEnd('/')

    private fun Request.Builder.applyHeaders(): Request.Builder {
        if (!credential.isNullOrBlank()) {
            header("x-api-key", credential)
        }
        header("anthropic-version", "2023-06-01")
        return this
    }

    override fun streamChat(request: LlmRequest): Flow<LlmStreamEvent> = flow {
        val messagesJson = buildJsonArray {
            for (msg in request.messages) {
                if (msg.role == LlmRole.SYSTEM) continue
                val role = if (msg.role == LlmRole.ASSISTANT) "assistant" else "user"
                val contentArray = buildJsonArray {
                    if (msg.role == LlmRole.TOOL) {
                        add(buildJsonObject {
                            put("type", "tool_result")
                            put("tool_use_id", msg.toolCallId ?: "")
                            put("content", msg.content)
                        })
                    } else {
                        if (msg.content.isNotBlank()) {
                            add(buildJsonObject {
                                put("type", "text")
                                put("text", msg.content)
                            })
                        }
                        msg.images.filter {
                            it.base64Data.isNotBlank() && it.base64Data.length <= LlmImageAttachment.MAX_BASE64_CHARS
                        }.forEach { img ->
                            add(buildJsonObject {
                                put("type", "image")
                                put("source", buildJsonObject {
                                    put("type", "base64")
                                    put("media_type", img.mimeType)
                                    put("data", img.base64Data)
                                })
                            })
                        }
                        msg.toolCalls.forEach { tc ->
                            val inputObj = runCatching {
                                json.parseToJsonElement(tc.argumentsJson).jsonObject
                            }.getOrElse { JsonObject(emptyMap()) }
                            add(buildJsonObject {
                                put("type", "tool_use")
                                put("id", tc.id)
                                put("name", tc.name)
                                put("input", inputObj)
                            })
                        }
                    }
                }
                add(buildJsonObject {
                    put("role", role)
                    put("content", contentArray)
                })
            }
        }

        val payload = buildJsonObject {
            put("model", request.model)
            put("max_tokens", request.maxTokens)
            put("stream", true)
            if (request.systemPrompt.isNotBlank()) put("system", request.systemPrompt)
            put("messages", messagesJson)
            if (request.tools.isNotEmpty()) {
                put("tools", buildJsonArray {
                    request.tools.forEach { tool ->
                        add(buildJsonObject {
                            put("name", tool.name)
                            put("description", tool.description)
                            put("input_schema", tool.parametersSchema)
                        })
                    }
                })
            }
        }

        val httpReq = Request.Builder()
            .url("${baseUrl()}/messages")
            .applyHeaders()
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .build()

        val currentJob = currentCoroutineContext()[Job]
        val call = httpClient.newCall(httpReq)
        val cancelHandle = currentJob?.invokeOnCompletion { if (it != null) call.cancel() }
        try {
            call.execute().use { resp ->
                if (!resp.isSuccessful) {
                    val err = resp.body?.string().orEmpty()
                    emit(LlmStreamEvent.Error(formatHttpError(resp.code, err), resp.code))
                    return@flow
                }
                val body = resp.body ?: run {
                    emit(LlmStreamEvent.Error("Empty body"))
                    return@flow
                }
                emit(LlmStreamEvent.HttpResponse(resp.code))
                var activeToolId: String? = null
                var activeToolName: String? = null
                val activeToolJson = StringBuilder()
                var inTokens = 0
                var outTokens = 0
                var sawAnyContent = false
                var sawDone = false
                var stopReason: String? = null

                BufferedReader(InputStreamReader(body.byteStream(), Charsets.UTF_8)).useLines { lines ->
                    for (line in lines) {
                        if (!line.startsWith("data:")) continue
                        val data = line.removePrefix("data:").trim()
                        val obj = runCatching { json.parseToJsonElement(data).jsonObject }.getOrNull() ?: continue
                        when (obj["type"]?.jsonPrimitive?.contentOrNull) {
                            "message_start" -> {
                                inTokens = obj["message"]?.jsonObject?.get("usage")?.jsonObject
                                    ?.get("input_tokens")?.jsonPrimitive?.intOrNull ?: inTokens
                            }
                            "content_block_start" -> {
                                val block = obj["content_block"]?.jsonObject
                                if (block?.get("type")?.jsonPrimitive?.contentOrNull == "tool_use") {
                                    activeToolId = block["id"]?.jsonPrimitive?.contentOrNull
                                    activeToolName = block["name"]?.jsonPrimitive?.contentOrNull
                                    activeToolJson.clear()
                                    sawAnyContent = true
                                }
                            }
                            "content_block_delta" -> {
                                val delta = obj["delta"]?.jsonObject
                                when (delta?.get("type")?.jsonPrimitive?.contentOrNull) {
                                    "text_delta" -> delta["text"]?.jsonPrimitive?.contentOrNull?.let {
                                        sawAnyContent = true
                                        emit(LlmStreamEvent.TextDelta(it))
                                    }
                                    "input_json_delta" -> delta["partial_json"]?.jsonPrimitive?.contentOrNull?.let {
                                        activeToolJson.append(it)
                                    }
                                }
                            }
                            "content_block_stop" -> {
                                if (activeToolName != null) {
                                    emit(
                                        LlmStreamEvent.ToolCallReady(
                                            ToolCallRequest(
                                                id = activeToolId ?: "tool_${UUID.randomUUID().toString().take(8)}",
                                                name = activeToolName!!,
                                                argumentsJson = activeToolJson.toString().ifBlank { "{}" }
                                            )
                                        )
                                    )
                                    activeToolId = null
                                    activeToolName = null
                                    activeToolJson.clear()
                                }
                            }
                            "message_delta" -> {
                                obj["delta"]?.jsonObject?.get("stop_reason")?.jsonPrimitive?.contentOrNull
                                    ?.takeIf { it.isNotBlank() && it != "null" }
                                    ?.let {
                                        stopReason = it
                                        sawDone = true
                                    }
                                outTokens = obj["usage"]?.jsonObject
                                    ?.get("output_tokens")?.jsonPrimitive?.intOrNull ?: outTokens
                            }
                            "message_stop" -> sawDone = true
                        }
                    }
                }
                emit(
                    LlmStreamEvent.UsageUpdate(
                        TokenUsage(
                            inputTokens = inTokens,
                            outputTokens = outTokens,
                            estimatedCostUsd = TokenCostEstimator.estimate(request.model, inTokens, outTokens, profile.kind)
                        )
                    )
                )
                if (!sawAnyContent) {
                    emit(LlmStreamEvent.Error("Empty response stream from ${profile.name}", resp.code))
                    return@flow
                }
                emit(LlmStreamEvent.Completed(stopReason ?: if (sawDone) "stop" else "interrupted"))
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            emit(LlmStreamEvent.Error(t.message ?: "Anthropic request failed"))
        } finally {
            cancelHandle?.dispose()
        }
    }.flowOn(Dispatchers.IO)

    override suspend fun fetchModels(): List<ModelInfo> = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url("${baseUrl()}/models")
            .applyHeaders()
            .get()
            .build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}: ${resp.message}")
            val root = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
            root["data"]?.jsonArray?.mapNotNull {
                val obj = it.jsonObject
                val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                ModelInfo(id = id, displayName = obj["display_name"]?.jsonPrimitive?.contentOrNull ?: id)
            } ?: emptyList()
        }
    }

    override suspend fun testConnection(): ConnectionTestResult = withContext(Dispatchers.IO) {
        val start = System.currentTimeMillis()
        runCatching {
            val models = fetchModels()
            ConnectionTestResult(true, System.currentTimeMillis() - start, "Connected (${models.size} models)", models)
        }.getOrElse { err ->
            ConnectionTestResult(false, System.currentTimeMillis() - start, err.message ?: "Connection failed")
        }
    }
}

/**
 * Gemini REST SSE client using user-provided key via x-goog-api-key header (never hardcoded).
 */
class GeminiRestClient(
    override val profile: ProviderProfile,
    private val credential: String?,
    private val httpClient: OkHttpClient
) : LlmProviderClient {

    private fun baseUrl(): String = profile.baseUrl.trimEnd('/')

    private fun Request.Builder.applyHeaders(): Request.Builder {
        if (!credential.isNullOrBlank()) {
            if (profile.authMode == AuthMode.OAUTH_PKCE || profile.authMode == AuthMode.OAUTH_DEVICE_CODE) {
                header("Authorization", "Bearer $credential")
            } else {
                header("x-goog-api-key", credential)
            }
        }
        return this
    }

    override fun streamChat(request: LlmRequest): Flow<LlmStreamEvent> = flow {
        // Build turn-normalized Gemini contents:
        // - never start with a 'model' turn
        // - merge consecutive same-role turns (critical when multiple TOOL functionResponses occur)
        // - never emit empty parts arrays
        val turnParts = mutableListOf<Pair<String, MutableList<kotlinx.serialization.json.JsonElement>>>()
        for (msg in request.messages) {
            if (msg.role == LlmRole.SYSTEM) continue
            val role = if (msg.role == LlmRole.ASSISTANT) "model" else "user"
            val msgParts = mutableListOf<kotlinx.serialization.json.JsonElement>()
            if (msg.role == LlmRole.TOOL) {
                msgParts += buildJsonObject {
                    put("functionResponse", buildJsonObject {
                        put("name", msg.toolName ?: "tool")
                        put("response", buildJsonObject {
                            put("result", msg.content)
                        })
                    })
                }
            } else {
                if (msg.content.isNotBlank()) {
                    msgParts += buildJsonObject { put("text", msg.content) }
                }
                msg.images.filter {
                    it.base64Data.isNotBlank() && it.base64Data.length <= LlmImageAttachment.MAX_BASE64_CHARS
                }.forEach { img ->
                    msgParts += buildJsonObject {
                        put("inlineData", buildJsonObject {
                            put("mimeType", img.mimeType)
                            put("data", img.base64Data)
                        })
                    }
                }
                val anySigInMsg = msg.toolCalls.any { !it.thoughtSignature.isNullOrBlank() }
                msg.toolCalls.forEachIndexed { idx, tc ->
                    val argsObj = runCatching {
                        json.parseToJsonElement(tc.argumentsJson).jsonObject
                    }.getOrElse { JsonObject(emptyMap()) }
                    msgParts += buildJsonObject {
                        put("functionCall", buildJsonObject {
                            put("name", tc.name)
                            put("args", argsObj)
                        })
                        val sig = tc.thoughtSignature?.takeIf { it.isNotBlank() }
                            ?: if (!anySigInMsg && idx == 0) "skip_thought_signature_validator" else null
                        if (sig != null) {
                            put("thoughtSignature", sig)
                        }
                    }
                }
            }
            if (msgParts.isEmpty()) continue
            if (turnParts.isEmpty() && role == "model") continue
            val last = turnParts.lastOrNull()
            if (last != null && last.first == role) {
                last.second.addAll(msgParts)
            } else {
                turnParts += role to msgParts
            }
        }
        val contents = buildJsonArray {
            for ((role, partsList) in turnParts) {
                add(buildJsonObject {
                    put("role", role)
                    put("parts", buildJsonArray { partsList.forEach { add(it) } })
                })
            }
        }

        val payload = buildJsonObject {
            if (request.systemPrompt.isNotBlank()) {
                put("systemInstruction", buildJsonObject {
                    put("parts", buildJsonArray {
                        add(buildJsonObject { put("text", request.systemPrompt) })
                    })
                })
            }
            put("contents", contents)
            if (request.tools.isNotEmpty()) {
                put("tools", buildJsonArray {
                    add(buildJsonObject {
                        put("functionDeclarations", buildJsonArray {
                            request.tools.forEach { tool ->
                                add(buildJsonObject {
                                    put("name", tool.name)
                                    put("description", tool.description)
                                    put("parameters", tool.parametersSchema)
                                })
                            }
                        })
                    })
                })
            }
            put("generationConfig", buildJsonObject {
                put("maxOutputTokens", request.maxTokens)
                put("temperature", request.temperature)
            })
        }

        val modelPath = request.model.removePrefix("models/")
        val httpReq = Request.Builder()
            .url("${baseUrl()}/models/$modelPath:streamGenerateContent?alt=sse")
            .applyHeaders()
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .build()

        val currentJob = currentCoroutineContext()[Job]
        val call = httpClient.newCall(httpReq)
        val cancelHandle = currentJob?.invokeOnCompletion { if (it != null) call.cancel() }
        try {
            call.execute().use { resp ->
                if (!resp.isSuccessful) {
                    val err = resp.body?.string().orEmpty()
                    emit(LlmStreamEvent.Error(formatHttpError(resp.code, err), resp.code))
                    return@flow
                }
                val body = resp.body ?: run {
                    emit(LlmStreamEvent.Error("Empty response"))
                    return@flow
                }
                emit(LlmStreamEvent.HttpResponse(resp.code))
                var inTokens = 0
                var outTokens = 0
                var sawAnyContent = false
                var finishReason: String? = null
                BufferedReader(InputStreamReader(body.byteStream(), Charsets.UTF_8)).useLines { lines ->
                    for (line in lines) {
                        if (!line.startsWith("data:")) continue
                        val data = line.removePrefix("data:").trim()
                        val obj = runCatching { json.parseToJsonElement(data).jsonObject }.getOrNull() ?: continue
                        val usage = obj["usageMetadata"]?.jsonObject
                        if (usage != null) {
                            inTokens = usage["promptTokenCount"]?.jsonPrimitive?.intOrNull ?: inTokens
                            outTokens = usage["candidatesTokenCount"]?.jsonPrimitive?.intOrNull ?: outTokens
                        }
                        val cand = obj["candidates"]?.jsonArray?.firstOrNull()?.jsonObject ?: continue
                        cand["finishReason"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() && it != "null" }?.let {
                            finishReason = it
                        }
                        val parts = cand["content"]?.jsonObject?.get("parts")?.jsonArray ?: continue
                        parts.forEach { part ->
                            val po = part.jsonObject
                            val isThought = po["thought"]?.jsonPrimitive?.booleanOrNull == true
                            po["text"]?.jsonPrimitive?.contentOrNull?.let {
                                sawAnyContent = true
                                if (isThought) {
                                    emit(LlmStreamEvent.ReasoningDelta(it))
                                } else {
                                    emit(LlmStreamEvent.TextDelta(it))
                                }
                            }
                            po["functionCall"]?.jsonObject?.let { fc ->
                                val name = fc["name"]?.jsonPrimitive?.contentOrNull ?: return@let
                                val args = fc["args"]?.toString() ?: "{}"
                                val sig = po["thoughtSignature"]?.jsonPrimitive?.contentOrNull
                                    ?: fc["thoughtSignature"]?.jsonPrimitive?.contentOrNull
                                sawAnyContent = true
                                emit(
                                    LlmStreamEvent.ToolCallReady(
                                        ToolCallRequest(
                                            id = "gem_${UUID.randomUUID().toString().take(8)}",
                                            name = name,
                                            argumentsJson = args,
                                            thoughtSignature = sig
                                        )
                                    )
                                )
                            }
                        }
                    }
                }
                emit(
                    LlmStreamEvent.UsageUpdate(
                        TokenUsage(
                            inputTokens = inTokens,
                            outputTokens = outTokens,
                            estimatedCostUsd = TokenCostEstimator.estimate(request.model, inTokens, outTokens, profile.kind)
                        )
                    )
                )
                if (!sawAnyContent) {
                    val reasonPart = finishReason?.let { " (finishReason=$it)" }.orEmpty()
                    emit(LlmStreamEvent.Error("Empty response stream$reasonPart from ${profile.name}", resp.code))
                    return@flow
                }
                emit(LlmStreamEvent.Completed(finishReason ?: "interrupted"))
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            emit(LlmStreamEvent.Error(t.message ?: "Gemini request failed"))
        } finally {
            cancelHandle?.dispose()
        }
    }.flowOn(Dispatchers.IO)

    override suspend fun fetchModels(): List<ModelInfo> = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url("${baseUrl()}/models")
            .applyHeaders()
            .get()
            .build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}: ${resp.message}")
            val root = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
            root["models"]?.jsonArray?.mapNotNull { item ->
                val obj = item.jsonObject
                val id = obj["name"]?.jsonPrimitive?.contentOrNull?.removePrefix("models/") ?: return@mapNotNull null
                ModelInfo(
                    id = id,
                    displayName = obj["displayName"]?.jsonPrimitive?.contentOrNull ?: id,
                    contextWindow = obj["inputTokenLimit"]?.jsonPrimitive?.intOrNull
                )
            } ?: emptyList()
        }
    }

    override suspend fun testConnection(): ConnectionTestResult = withContext(Dispatchers.IO) {
        val start = System.currentTimeMillis()
        runCatching {
            val models = fetchModels()
            ConnectionTestResult(true, System.currentTimeMillis() - start, "Connected (${models.size} models)", models)
        }.getOrElse { err ->
            ConnectionTestResult(false, System.currentTimeMillis() - start, err.message ?: "Connection failed")
        }
    }
}
