package com.example.dexai.core.protocol

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.atomic.AtomicInteger

@Serializable
data class McpServerConfig(
    val id: String,
    val name: String,
    val endpointUrl: String,
    val enabled: Boolean = true
)

/**
 * Lightweight MCP (Model Context Protocol) JSON-RPC 2.0 client over HTTP POST.
 * Only contacts servers explicitly configured by the user.
 */
class McpClient(
    private val httpClient: OkHttpClient = createDefaultHttpClient()
) {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val idGen = AtomicInteger(1)

    suspend fun initialize(server: McpServerConfig, authToken: String?): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val resp = rpc(
                server = server,
                authToken = authToken,
                method = "initialize",
                params = buildJsonObject {
                    put("protocolVersion", "2024-11-05")
                    put("capabilities", buildJsonObject {})
                    put("clientInfo", buildJsonObject {
                        put("name", "DexAI-Android")
                        put("version", "1.0.0")
                    })
                }
            )
            resp["result"]?.jsonObject?.get("serverInfo")?.jsonObject?.get("name")?.jsonPrimitive?.contentOrNull
                ?: server.name
        }
    }

    suspend fun listTools(server: McpServerConfig, authToken: String?): Result<List<ToolDefinition>> = withContext(Dispatchers.IO) {
        runCatching {
            val resp = rpc(server, authToken, "tools/list", buildJsonObject {})
            val toolsArr = resp["result"]?.jsonObject?.get("tools")?.jsonArray ?: return@runCatching emptyList()
            toolsArr.mapNotNull { elem ->
                val obj = elem.jsonObject
                val name = obj["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val desc = obj["description"]?.jsonPrimitive?.contentOrNull ?: "MCP tool from ${server.name}"
                val schema = obj["inputSchema"]?.jsonObject ?: buildJsonObject { put("type", "object") }
                ToolDefinition(
                    name = "mcp_${server.id.take(6)}_$name",
                    description = "[MCP:${server.name}] $desc",
                    parametersSchema = schema
                )
            }
        }
    }

    suspend fun callTool(
        server: McpServerConfig,
        authToken: String?,
        remoteToolName: String,
        argumentsJson: String
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val argsObj = runCatching { json.parseToJsonElement(argumentsJson).jsonObject }
                .getOrElse { JsonObject(emptyMap()) }
            val resp = rpc(
                server = server,
                authToken = authToken,
                method = "tools/call",
                params = buildJsonObject {
                    put("name", remoteToolName)
                    put("arguments", argsObj)
                }
            )
            val errObj = resp["error"]?.jsonObject
            if (errObj != null) {
                throw IllegalStateException(errObj["message"]?.jsonPrimitive?.contentOrNull ?: "MCP tool error")
            }
            val contentArr = resp["result"]?.jsonObject?.get("content")?.jsonArray
            if (contentArr != null && contentArr.isNotEmpty()) {
                contentArr.joinToString("\n") {
                    it.jsonObject["text"]?.jsonPrimitive?.contentOrNull ?: it.toString()
                }
            } else {
                resp["result"]?.toString().orEmpty()
            }
        }
    }

    private fun rpc(
        server: McpServerConfig,
        authToken: String?,
        method: String,
        params: JsonObject
    ): JsonObject {
        val body = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", idGen.getAndIncrement())
            put("method", method)
            put("params", params)
        }
        val reqBuilder = Request.Builder()
            .url(server.endpointUrl)
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .post(body.toString().toRequestBody(jsonMedia))
        if (!authToken.isNullOrBlank()) {
            reqBuilder.header("Authorization", "Bearer $authToken")
        }
        httpClient.newCall(reqBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("MCP HTTP ${resp.code}: ${resp.message}")
            }
            val text = resp.body?.string().orEmpty()
            return json.parseToJsonElement(text).jsonObject
        }
    }
}
