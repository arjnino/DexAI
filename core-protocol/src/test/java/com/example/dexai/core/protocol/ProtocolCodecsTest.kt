package com.example.dexai.core.protocol

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress

class ProtocolCodecsTest {

    private fun startServer(path: String, handler: (String, String?) -> Triple<Int, String, String>): Pair<HttpServer, Int> {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = server.address.port
        server.createContext(path) { ex ->
            val reqBody = ex.requestBody.bufferedReader().readText()
            val auth = ex.requestHeaders.getFirst("Authorization")
                ?: ex.requestHeaders.getFirst("x-api-key")
                ?: ex.requestHeaders.getFirst("x-goog-api-key")
            val (code, contentType, body) = handler(reqBody, auth)
            ex.responseHeaders.add("Content-Type", contentType)
            val bytes = body.toByteArray()
            ex.sendResponseHeaders(code, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        return server to port
    }

    @Test
    fun `openai client streams tool call fragments and surfaces HTTP 401 and 410 codes`() = runBlocking {
        val sseTool = """
            data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","function":{"name":"file_","arguments":"{\"path\":"}}]}}]}

            data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"name":"read","arguments":"\"README.md\"}"}}]}}]}

            data: {"usage":{"prompt_tokens":30,"completion_tokens":10}}

            data: [DONE]

        """.trimIndent() + "\n"

        val (server, port) = startServer("/v1/chat/completions") { _, auth ->
            when (auth) {
                "Bearer bad-key" -> Triple(401, "application/json", """{"error":{"message":"Invalid key"}}""")
                "Bearer eol-key" -> Triple(410, "application/json", """{"error":{"message":"Model retired"}}""")
                else -> Triple(200, "text/event-stream", sseTool)
            }
        }
        try {
            val profile = ProviderProfile("p1", "Mock", ProviderKind.OPENAI_COMPATIBLE, AuthMode.API_KEY, "http://127.0.0.1:$port/v1", "m")
            val req = LlmRequest("m", "sys", listOf(LlmMessage(LlmRole.USER, "read readme")))

            val okEvents = createLlmClient(profile, "good-key").streamChat(req).toList()
            val call = okEvents.filterIsInstance<LlmStreamEvent.ToolCallReady>().single().toolCall
            assertEquals("call_1", call.id)
            assertEquals("file_read", call.name)
            assertEquals("""{"path":"README.md"}""", call.argumentsJson)
            val usage = okEvents.filterIsInstance<LlmStreamEvent.UsageUpdate>().single().usage
            assertEquals(30, usage.inputTokens)
            assertEquals(10, usage.outputTokens)

            val err401 = createLlmClient(profile, "bad-key").streamChat(req).toList().filterIsInstance<LlmStreamEvent.Error>().single()
            assertEquals(401, err401.httpCode)
            assertTrue(err401.message.contains("API key", ignoreCase = true))

            val err410 = createLlmClient(profile, "eol-key").streamChat(req).toList().filterIsInstance<LlmStreamEvent.Error>().single()
            assertEquals(410, err410.httpCode)
            assertTrue(err410.message.contains("deprecated", ignoreCase = true))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `anthropic client parses sse text, tool_use, and usage`() = runBlocking {
        val sse = """
            data: {"type":"message_start","message":{"usage":{"input_tokens":18}}}

            data: {"type":"content_block_delta","delta":{"type":"text_delta","text":"Checking "}}

            data: {"type":"content_block_start","content_block":{"type":"tool_use","id":"tu_1","name":"list_displays"}}

            data: {"type":"content_block_delta","delta":{"type":"input_json_delta","partial_json":"{}"}}

            data: {"type":"content_block_stop"}

            data: {"type":"message_delta","usage":{"output_tokens":9}}

        """.trimIndent() + "\n"

        val (server, port) = startServer("/v1/messages") { _, auth ->
            assertEquals("ant-key", auth)
            Triple(200, "text/event-stream", sse)
        }
        try {
            val profile = ProviderProfile("a1", "Anthropic", ProviderKind.ANTHROPIC, AuthMode.API_KEY, "http://127.0.0.1:$port/v1", "claude-sonnet-4")
            val events = createLlmClient(profile, "ant-key").streamChat(
                LlmRequest("claude-sonnet-4", "sys", listOf(LlmMessage(LlmRole.USER, "hi")))
            ).toList()
            assertEquals("Checking ", events.filterIsInstance<LlmStreamEvent.TextDelta>().joinToString("") { it.text })
            val tc = events.filterIsInstance<LlmStreamEvent.ToolCallReady>().single().toolCall
            assertEquals("tu_1", tc.id)
            assertEquals("list_displays", tc.name)
            val usage = events.filterIsInstance<LlmStreamEvent.UsageUpdate>().single().usage
            assertEquals(18, usage.inputTokens)
            assertEquals(9, usage.outputTokens)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `gemini client parses sse text, functionCall, and usageMetadata`() = runBlocking {
        val sse = """
            data: {"candidates":[{"content":{"parts":[{"text":"Hi from Gemini"},{"functionCall":{"name":"file_list","args":{"path":"."}}}]}}],"usageMetadata":{"promptTokenCount":15,"candidatesTokenCount":6}}

        """.trimIndent() + "\n"

        val (server, port) = startServer("/v1beta/models/gemini-2.5-flash:streamGenerateContent") { _, auth ->
            assertEquals("gem-key", auth)
            Triple(200, "text/event-stream", sse)
        }
        try {
            val profile = ProviderProfile("g1", "Gemini", ProviderKind.GEMINI, AuthMode.API_KEY, "http://127.0.0.1:$port/v1beta", "gemini-2.5-flash")
            val tool = ToolDefinition("file_list", "list files", buildJsonObject { put("type", "object") })
            val events = createLlmClient(profile, "gem-key").streamChat(
                LlmRequest("gemini-2.5-flash", "sys", listOf(LlmMessage(LlmRole.USER, "ls")), tools = listOf(tool))
            ).toList()
            assertEquals("Hi from Gemini", events.filterIsInstance<LlmStreamEvent.TextDelta>().joinToString("") { it.text })
            val tc = events.filterIsInstance<LlmStreamEvent.ToolCallReady>().single().toolCall
            assertEquals("file_list", tc.name)
            assertTrue(tc.argumentsJson.contains("\"path\":\".\""))
            val usage = events.filterIsInstance<LlmStreamEvent.UsageUpdate>().single().usage
            assertEquals(15, usage.inputTokens)
            assertEquals(6, usage.outputTokens)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `gemini client captures thoughtSignature, routes thought parts to reasoning, and replays signatures`() = runBlocking {
        val sse = """
            data: {"candidates":[{"content":{"parts":[{"thought":true,"text":"Need screen"},{"functionCall":{"name":"read_screen","args":{"displayId":"27"}},"thoughtSignature":"sig_abc_123"},{"functionCall":{"name":"list_displays","args":{}}}]}}]}

        """.trimIndent() + "\n"

        var capturedReplayBody = ""
        val (server, port) = startServer("/v1beta/models/gemini-4-helium:streamGenerateContent") { body, _ ->
            capturedReplayBody = body
            Triple(200, "text/event-stream", sse)
        }
        try {
            val profile = ProviderProfile("g2", "Gemini", ProviderKind.GEMINI, AuthMode.API_KEY, "http://127.0.0.1:$port/v1beta", "gemini-4-helium")
            val client = createLlmClient(profile, "gem-key")
            val events1 = client.streamChat(
                LlmRequest("gemini-4-helium", "sys", listOf(LlmMessage(LlmRole.USER, "inspect")))
            ).toList()

            val reasoning = events1.filterIsInstance<LlmStreamEvent.ReasoningDelta>().joinToString("") { it.text }
            assertEquals("Need screen", reasoning)
            assertTrue(events1.filterIsInstance<LlmStreamEvent.TextDelta>().isEmpty())
            val calls = events1.filterIsInstance<LlmStreamEvent.ToolCallReady>().map { it.toolCall }
            assertEquals(2, calls.size)
            assertEquals("sig_abc_123", calls[0].thoughtSignature)
            assertEquals(null, calls[1].thoughtSignature)

            // Turn 2: replay preserved signature + verify unsigned legacy turn gets skip validator
            client.streamChat(
                LlmRequest(
                    "gemini-4-helium",
                    "sys",
                    listOf(
                        LlmMessage(LlmRole.USER, "old"),
                        LlmMessage(LlmRole.ASSISTANT, "", toolCalls = listOf(ToolCallRequest("c0", "clipboard_read", "{}"))),
                        LlmMessage(LlmRole.TOOL, "dexai_ok", toolCallId = "c0", toolName = "clipboard_read"),
                        LlmMessage(LlmRole.ASSISTANT, "", toolCalls = calls),
                        LlmMessage(LlmRole.TOOL, "ok", toolCallId = calls[0].id, toolName = calls[0].name),
                        LlmMessage(LlmRole.TOOL, "ok", toolCallId = calls[1].id, toolName = calls[1].name)
                    )
                )
            ).toList()
            assertTrue("Expected replayed thoughtSignature", capturedReplayBody.contains(""""thoughtSignature":"sig_abc_123""""))
            assertTrue("Expected legacy validator bypass", capturedReplayBody.contains(""""thoughtSignature":"skip_thought_signature_validator""""))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `gemini client drops leading model turn and merges consecutive tool responses into single user turn`() = runBlocking {
        val sse = """
            data: {"candidates":[{"content":{"parts":[{"text":"Merged ok"}]}}]}

        """.trimIndent() + "\n"
        var capturedBody = ""
        val (server, port) = startServer("/v1beta/models/gemini-2.5-flash:streamGenerateContent") { body, _ ->
            capturedBody = body
            Triple(200, "text/event-stream", sse)
        }
        try {
            val profile = ProviderProfile("g3", "Gemini", ProviderKind.GEMINI, AuthMode.API_KEY, "http://127.0.0.1:$port/v1beta", "gemini-2.5-flash")
            createLlmClient(profile, "gem-key").streamChat(
                LlmRequest(
                    "gemini-2.5-flash",
                    "sys",
                    listOf(
                        LlmMessage(LlmRole.ASSISTANT, "orphan leading assistant"),
                        LlmMessage(LlmRole.USER, "run two tools"),
                        LlmMessage(
                            LlmRole.ASSISTANT,
                            "",
                            toolCalls = listOf(
                                ToolCallRequest("c1", "list_apps", "{}"),
                                ToolCallRequest("c2", "list_displays", "{}")
                            )
                        ),
                        LlmMessage(LlmRole.TOOL, "apps ok", toolCallId = "c1", toolName = "list_apps"),
                        LlmMessage(LlmRole.TOOL, "displays ok", toolCallId = "c2", toolName = "list_displays"),
                        LlmMessage(LlmRole.USER, "[Vision note]")
                    )
                )
            ).toList()
            val root = kotlinx.serialization.json.Json.parseToJsonElement(capturedBody) as kotlinx.serialization.json.JsonObject
            val contents = root["contents"] as kotlinx.serialization.json.JsonArray
            assertEquals(3, contents.size)
            assertEquals("user", (contents[0] as kotlinx.serialization.json.JsonObject)["role"].toString().trim('"'))
            assertEquals("model", (contents[1] as kotlinx.serialization.json.JsonObject)["role"].toString().trim('"'))
            assertEquals("user", (contents[2] as kotlinx.serialization.json.JsonObject)["role"].toString().trim('"'))
            val mergedParts = (contents[2] as kotlinx.serialization.json.JsonObject)["parts"] as kotlinx.serialization.json.JsonArray
            assertEquals(3, mergedParts.size)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `token cost estimator returns zero for local providers and positive for cloud`() {
        assertEquals(0.0, TokenCostEstimator.estimate("llama3.2", 1000, 500, ProviderKind.OLLAMA), 0.0)
        assertEquals(0.0, TokenCostEstimator.estimate("local", 1000, 500, ProviderKind.LM_STUDIO), 0.0)
        assertTrue(TokenCostEstimator.estimate("gpt-4o-mini", 100_000, 50_000, ProviderKind.OPENAI) > 0.0)
        assertTrue(TokenCostEstimator.approxTokens("hello world test") >= 1)
    }
}
