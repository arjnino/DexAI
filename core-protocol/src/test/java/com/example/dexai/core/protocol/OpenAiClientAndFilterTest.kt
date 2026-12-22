package com.example.dexai.core.protocol

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.net.InetSocketAddress
import com.sun.net.httpserver.HttpServer

class OpenAiClientAndFilterTest {

    @Test
    fun `model filter excludes embeddings, guards, detectors, pii, decider, and keeps chat models`() {
        val sample = listOf(
            "nvidia/nemotron-3-ultra-550b-a55b",
            "nvidia/nemotron-3-nano-omni-30b-a3b-reasoning",
            "qwen/qwen4-35b-a3b",
            "nvidia/llama-3.2-nv-embedqa-1b-v1",
            "nvidia/ai-synthetic-video-detector",
            "nvidia/llama-3.1-nemoguard-8b-topic-control",
            "nvidia/llama-3.1-nemotron-safety-guard-8b-v3",
            "fastino/gliner2-pii",
            "nvidia/nvclip",
            "nvidia/nemotron-3.5-decision-8b",
            "perplexity-ai/pplx-decider-v1.3",
            "nvidia/ising-calibration-1.5-31b",
            "nvidia/riva-translate-4b-instruct-v2",
            "snowflake/arctic-embed-l"
        )
        val filtered = ModelFilter.filterChatModels(sample, chatOnly = true)
        assertEquals(
            listOf(
                "nvidia/nemotron-3-ultra-550b-a55b",
                "nvidia/nemotron-3-nano-omni-30b-a3b-reasoning",
                "qwen/qwen4-35b-a3b"
            ),
            filtered
        )
        assertEquals(sample.size, ModelFilter.filterChatModels(sample, chatOnly = false).size)
    }

    @Test
    fun `non-sse json response fallback parses text and usage`() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = server.address.port
        server.createContext("/v1/chat/completions") { ex ->
            val body = """{"choices":[{"message":{"role":"assistant","content":"Hello JSON fallback"}}],"usage":{"prompt_tokens":12,"completion_tokens":7}}"""
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, body.toByteArray().size.toLong())
            ex.responseBody.use { it.write(body.toByteArray()) }
        }
        server.start()
        try {
            val profile = ProviderProfile(
                id = "local-test",
                name = "Mock",
                kind = ProviderKind.OPENAI_COMPATIBLE,
                authMode = AuthMode.NONE_LOCAL,
                baseUrl = "http://127.0.0.1:$port/v1",
                defaultModel = "mock-model"
            )
            val events = createLlmClient(profile, null).streamChat(
                LlmRequest("mock-model", "sys", listOf(LlmMessage(LlmRole.USER, "hi")))
            ).toList()
            val text = events.filterIsInstance<LlmStreamEvent.TextDelta>().joinToString("") { it.text }
            val usage = events.filterIsInstance<LlmStreamEvent.UsageUpdate>().firstOrNull()?.usage
            assertEquals("Hello JSON fallback", text)
            assertEquals(12, usage?.inputTokens)
            assertEquals(7, usage?.outputTokens)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `sse stream retries without stream_options on HTTP 400`() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = server.address.port
        var attempts = 0
        server.createContext("/v1/chat/completions") { ex ->
            attempts++
            val reqBody = ex.requestBody.bufferedReader().readText()
            if ("stream_options" in reqBody) {
                val err = """{"error":{"message":"Unknown field stream_options"}}"""
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(400, err.toByteArray().size.toLong())
                ex.responseBody.use { it.write(err.toByteArray()) }
            } else {
                val sse = "data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"plan\",\"content\":\"Done\"}}]}\n\ndata: [DONE]\n\n"
                ex.responseHeaders.add("Content-Type", "text/event-stream")
                ex.sendResponseHeaders(200, sse.toByteArray().size.toLong())
                ex.responseBody.use { it.write(sse.toByteArray()) }
            }
        }
        server.start()
        try {
            val profile = ProviderProfile(
                id = "retry-test",
                name = "RetryMock",
                kind = ProviderKind.OPENAI_COMPATIBLE,
                authMode = AuthMode.NONE_LOCAL,
                baseUrl = "http://127.0.0.1:$port/v1",
                defaultModel = "m"
            )
            val events = createLlmClient(profile, null).streamChat(
                LlmRequest("m", "", listOf(LlmMessage(LlmRole.USER, "hi")))
            ).toList()
            assertEquals(2, attempts)
            assertEquals("plan", events.filterIsInstance<LlmStreamEvent.ReasoningDelta>().joinToString("") { it.text })
            assertEquals("Done", events.filterIsInstance<LlmStreamEvent.TextDelta>().joinToString("") { it.text })
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `sse stream decodes long Georgian UTF-8 text split mid-codepoint without truncation or mojibake`() = runBlocking {
        val georgian = "გამარჯობა, ეს არის გრძელი ქართული ტესტირების ტექსტი Samsung DeX გარემოში — ჭყონია, ღამე, ძალიან, წყალი. ".repeat(28)
        val chunks = georgian.chunked(23)
        val ssePayload = buildString {
            chunks.forEach { piece ->
                val escaped = piece.replace("\\", "\\\\").replace("\"", "\\\"")
                append("data: {\"choices\":[{\"delta\":{\"content\":\"$escaped\"}}]}\n\n")
            }
            append("data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n")
            append("data: [DONE]\n\n")
        }.toByteArray(Charsets.UTF_8)

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = server.address.port
        server.createContext("/v1/chat/completions") { ex ->
            ex.responseHeaders.add("Content-Type", "text/event-stream; charset=utf-8")
            ex.sendResponseHeaders(200, 0) // chunked transfer encoding
            ex.responseBody.use { out ->
                // Intentionally split 3-byte Georgian UTF-8 characters across small odd-sized byte slices
                var pos = 0
                while (pos < ssePayload.size) {
                    val end = (pos + 5).coerceAtMost(ssePayload.size)
                    out.write(ssePayload, pos, end - pos)
                    out.flush()
                    pos = end
                }
            }
        }
        server.start()
        try {
            val profile = ProviderProfile(
                id = "ka-utf8-test",
                name = "KaMock",
                kind = ProviderKind.OPENAI_COMPATIBLE,
                authMode = AuthMode.NONE_LOCAL,
                baseUrl = "http://127.0.0.1:$port/v1",
                defaultModel = "m"
            )
            val events = createLlmClient(profile, null).streamChat(
                LlmRequest("m", "", listOf(LlmMessage(LlmRole.USER, "მოყევი")))
            ).toList()
            val reconstructed = events.filterIsInstance<LlmStreamEvent.TextDelta>().joinToString("") { it.text }
            val completed = events.filterIsInstance<LlmStreamEvent.Completed>().firstOrNull()
            assertFalse("Must not contain UTF-8 replacement character", reconstructed.contains('\uFFFD'))
            assertEquals(georgian, reconstructed)
            assertEquals("stop", completed?.stopReason)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `live nvidia nim test connection streaming and tool calling`() = runBlocking {
        val key = System.getenv("NVIDIA_TEST_KEY")
        assumeTrue("Skipping live NVIDIA NIM test (NVIDIA_TEST_KEY env var not set)", !key.isNullOrBlank())

        val profile = ProviderProfile(
            id = "nim-live",
            name = "NVIDIA NIM",
            kind = ProviderKind.NVIDIA_NIM,
            authMode = AuthMode.API_KEY,
            baseUrl = ProviderKind.NVIDIA_NIM.defaultBaseUrl,
            defaultModel = "nvidia/nemotron-3-ultra-550b-a55b"
        )
        val client = createLlmClient(profile, key)

        // 1. Test connection & model list fetch
        val conn = client.testConnection()
        println("[LIVE] testConnection: success=${conn.success}, latency=${conn.latencyMs}ms, models=${conn.models.size}")
        assertTrue("Expected testConnection success, got: ${conn.message}", conn.success)
        val chatModels = ModelFilter.filterChatModels(conn.models.map { it.id }, chatOnly = true)
        println("[LIVE] chatModels filtered: ${chatModels.size} / ${conn.models.size} -> $chatModels")
        assertTrue(chatModels.isNotEmpty())
        assertTrue("nvidia/nemotron-3-ultra-550b-a55b" in chatModels)

        // 2. Streaming chat + reasoning + real usage
        val chatEvents = client.streamChat(
            LlmRequest(
                model = profile.defaultModel,
                systemPrompt = "Reply very briefly.",
                messages = listOf(LlmMessage(LlmRole.USER, "Say OK only.")),
                maxTokens = 64
            )
        ).toList()
        val chatErrors = chatEvents.filterIsInstance<LlmStreamEvent.Error>()
        assertTrue("Unexpected chat error: $chatErrors", chatErrors.isEmpty())
        val reply = chatEvents.filterIsInstance<LlmStreamEvent.TextDelta>().joinToString("") { it.text }
        val reasoning = chatEvents.filterIsInstance<LlmStreamEvent.ReasoningDelta>().joinToString("") { it.text }
        val usage = chatEvents.filterIsInstance<LlmStreamEvent.UsageUpdate>().firstOrNull()?.usage
        println("[LIVE] chat reply='$reply' | reasoning_len=${reasoning.length} | usage=$usage")
        assertTrue("Expected non-empty reply", reply.isNotBlank())
        assertTrue("Expected non-zero usage tokens", usage != null && usage.inputTokens > 0 && usage.outputTokens > 0)

        // 3. Tool calling stream
        val toolDef = ToolDefinition(
            name = "list_displays",
            description = "Enumerate connected displays and displayId values",
            parametersSchema = buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject {})
            }
        )
        val toolEvents = client.streamChat(
            LlmRequest(
                model = profile.defaultModel,
                systemPrompt = "Use tools when asked.",
                messages = listOf(LlmMessage(LlmRole.USER, "Call list_displays tool now.")),
                tools = listOf(toolDef),
                maxTokens = 200
            )
        ).toList()
        val toolErrors = toolEvents.filterIsInstance<LlmStreamEvent.Error>()
        assertTrue("Unexpected tool error: $toolErrors", toolErrors.isEmpty())
        val calls = toolEvents.filterIsInstance<LlmStreamEvent.ToolCallReady>().map { it.toolCall }
        println("[LIVE] tool calls=$calls")
        assertTrue("Expected list_displays tool call", calls.any { it.name == "list_displays" })
        assertFalse(calls.first().id.isBlank())

        // 4. Retired model produces helpful HTTP 410 hint
        val retiredEvents = client.streamChat(
            LlmRequest(
                model = "meta/llama-3.3-70b-instruct",
                systemPrompt = "",
                messages = listOf(LlmMessage(LlmRole.USER, "hi")),
                maxTokens = 16
            )
        ).toList()
        val err410 = retiredEvents.filterIsInstance<LlmStreamEvent.Error>().firstOrNull()
        println("[LIVE] retired model error=$err410")
        assertEquals(410, err410?.httpCode)
        assertTrue(err410?.message?.contains("deprecated", ignoreCase = true) == true)
    }
}
