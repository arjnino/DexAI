package com.example.dexai.core.protocol

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicReference

class VisionMultimodalTest {

    private fun startCaptureServer(path: String, responseSse: String): Triple<HttpServer, Int, AtomicReference<String>> {
        val captured = AtomicReference("")
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = server.address.port
        server.createContext(path) { ex ->
            captured.set(ex.requestBody.bufferedReader(Charsets.UTF_8).readText())
            val bytes = responseSse.toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "text/event-stream")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        return Triple(server, port, captured)
    }

    @Test
    fun `model filter identifies vision-capable models and rejects text-only ones`() {
        assertTrue(ModelFilter.isLikelyVisionModel("gpt-4o-mini"))
        assertTrue(ModelFilter.isLikelyVisionModel("gemini-2.5-flash"))
        assertTrue(ModelFilter.isLikelyVisionModel("anthropic/claude-sonnet-4-20250514"))
        assertTrue(ModelFilter.isLikelyVisionModel("meta/llama-3.2-90b-vision-instruct"))
        assertTrue(ModelFilter.isLikelyVisionModel("qwen2.5-vl-72b-instruct"))

        assertFalse(ModelFilter.isLikelyVisionModel("nvidia/nemotron-3-ultra-550b-a55b"))
        assertFalse(ModelFilter.isLikelyVisionModel("deepseek-ai/deepseek-r1"))
        assertFalse(ModelFilter.isLikelyVisionModel("llama3.2"))
    }

    @Test
    fun `openai codec attaches valid jpeg as image_url and drops oversized base64 payload`() = runBlocking {
        val sse = "data: {\"choices\":[{\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"
        val (server, port, captured) = startCaptureServer("/v1/chat/completions", sse)
        try {
            val profile = ProviderProfile("p1", "OpenAI", ProviderKind.OPENAI_COMPATIBLE, AuthMode.API_KEY, "http://127.0.0.1:$port/v1", "gpt-4o-mini")
            val validImg = LlmImageAttachment("image/jpeg", "AQIDBA==", "display_27")
            val oversizedImg = LlmImageAttachment("image/jpeg", "A".repeat(LlmImageAttachment.MAX_BASE64_CHARS + 10), "too_big")
            val req = LlmRequest(
                model = "gpt-4o-mini",
                systemPrompt = "sys",
                messages = listOf(
                    LlmMessage(LlmRole.USER, "Inspect screenshot", images = listOf(validImg, oversizedImg))
                )
            )
            val events = createLlmClient(profile, "k").streamChat(req).toList()
            assertEquals("ok", events.filterIsInstance<LlmStreamEvent.TextDelta>().joinToString("") { it.text })

            val body = captured.get()
            assertTrue("Expected image_url block", body.contains("\"type\":\"image_url\""))
            assertTrue("Expected base64 JPEG data URL", body.contains("data:image/jpeg;base64,AQIDBA=="))
            assertFalse("Oversized base64 must be dropped", body.contains("A".repeat(1000)))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `anthropic codec attaches bounded jpeg as base64 image source`() = runBlocking {
        val sse = "data: {\"type\":\"content_block_delta\",\"delta\":{\"type\":\"text_delta\",\"text\":\"seen\"}}\n\n"
        val (server, port, captured) = startCaptureServer("/v1/messages", sse)
        try {
            val profile = ProviderProfile("a1", "Anthropic", ProviderKind.ANTHROPIC, AuthMode.API_KEY, "http://127.0.0.1:$port/v1", "claude-sonnet-4")
            val req = LlmRequest(
                model = "claude-sonnet-4",
                systemPrompt = "sys",
                messages = listOf(
                    LlmMessage(LlmRole.USER, "Check UI", images = listOf(LlmImageAttachment("image/jpeg", "AQIDBA==")))
                )
            )
            createLlmClient(profile, "k").streamChat(req).toList()
            val body = captured.get()
            assertTrue(body.contains("\"type\":\"image\""))
            assertTrue(body.contains("\"media_type\":\"image/jpeg\""))
            assertTrue(body.contains("\"data\":\"AQIDBA==\""))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `gemini codec attaches bounded jpeg as inlineData`() = runBlocking {
        val sse = "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"seen\"}]}}]}\n\n"
        val (server, port, captured) = startCaptureServer("/v1beta/models/gemini-2.5-flash:streamGenerateContent", sse)
        try {
            val profile = ProviderProfile("g1", "Gemini", ProviderKind.GEMINI, AuthMode.API_KEY, "http://127.0.0.1:$port/v1beta", "gemini-2.5-flash")
            val req = LlmRequest(
                model = "gemini-2.5-flash",
                systemPrompt = "sys",
                messages = listOf(
                    LlmMessage(LlmRole.USER, "Check UI", images = listOf(LlmImageAttachment("image/jpeg", "AQIDBA==")))
                )
            )
            createLlmClient(profile, "k").streamChat(req).toList()
            val body = captured.get()
            assertTrue(body.contains("\"inlineData\""))
            assertTrue(body.contains("\"mimeType\":\"image/jpeg\""))
            assertTrue(body.contains("\"data\":\"AQIDBA==\""))
        } finally {
            server.stop(0)
        }
    }
}
