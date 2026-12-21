package com.example.dexai.core.protocol

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder

data class OAuthTokenResult(
    val accessToken: String,
    val refreshToken: String? = null,
    val expiresInSec: Int? = null
)

data class DeviceCodeResponse(
    val deviceCode: String,
    val userCode: String,
    val verificationUri: String,
    val intervalSec: Int = 5,
    val expiresInSec: Int = 600
)

/**
 * Generic OAuth2 PKCE + Device Code engine, plus OpenRouter OAuth PKCE key exchange.
 * Uses only user-configured endpoints/client IDs with no embedded secrets.
 */
class OAuthEngine(
    private val httpClient: OkHttpClient = createDefaultHttpClient()
) {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    fun buildAuthorizationUrl(
        authEndpoint: String,
        clientId: String,
        redirectUri: String,
        codeChallenge: String,
        state: String,
        scopes: String
    ): String {
        val enc = { s: String -> URLEncoder.encode(s, "UTF-8") }
        val base = if ("?" in authEndpoint) "$authEndpoint&" else "$authEndpoint?"
        return buildString {
            append(base)
            if (clientId.isNotBlank()) append("client_id=${enc(clientId)}&")
            append("response_type=code&")
            append("redirect_uri=${enc(redirectUri)}&")
            append("callback_url=${enc(redirectUri)}&")
            append("code_challenge=${enc(codeChallenge)}&")
            append("code_challenge_method=S256&")
            append("state=${enc(state)}")
            if (scopes.isNotBlank()) append("&scope=${enc(scopes)}")
        }
    }

    /**
     * OpenRouter's OAuth PKCE flow exchanges the code at https://openrouter.ai/api/v1/auth/keys
     * returning a dedicated user-scoped API key.
     */
    suspend fun exchangeOpenRouterCode(code: String, codeVerifier: String): Result<OAuthTokenResult> =
        withContext(Dispatchers.IO) {
            runCatching {
                val payload = buildJsonObject {
                    put("code", code)
                    put("code_verifier", codeVerifier)
                    put("code_challenge_method", "S256")
                }
                val req = Request.Builder()
                    .url("https://openrouter.ai/api/v1/auth/keys")
                    .post(payload.toString().toRequestBody(jsonMedia))
                    .build()
                httpClient.newCall(req).execute().use { resp ->
                    val text = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) throw IllegalStateException("OpenRouter OAuth HTTP ${resp.code}: $text")
                    val obj = json.parseToJsonElement(text).jsonObject
                    val key = obj["key"]?.jsonPrimitive?.contentOrNull
                        ?: throw IllegalStateException("OpenRouter response missing key")
                    OAuthTokenResult(accessToken = key)
                }
            }
        }

    suspend fun exchangePkceCode(
        tokenEndpoint: String,
        clientId: String,
        code: String,
        codeVerifier: String,
        redirectUri: String
    ): Result<OAuthTokenResult> = withContext(Dispatchers.IO) {
        runCatching {
            val form = FormBody.Builder()
                .add("grant_type", "authorization_code")
                .add("client_id", clientId)
                .add("code", code)
                .add("code_verifier", codeVerifier)
                .add("redirect_uri", redirectUri)
                .build()
            val req = Request.Builder().url(tokenEndpoint).post(form).build()
            httpClient.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) throw IllegalStateException("Token HTTP ${resp.code}: $text")
                val obj = json.parseToJsonElement(text).jsonObject
                OAuthTokenResult(
                    accessToken = obj["access_token"]?.jsonPrimitive?.contentOrNull
                        ?: throw IllegalStateException("Missing access_token"),
                    refreshToken = obj["refresh_token"]?.jsonPrimitive?.contentOrNull,
                    expiresInSec = obj["expires_in"]?.jsonPrimitive?.intOrNull
                )
            }
        }
    }

    suspend fun requestDeviceCode(
        deviceEndpoint: String,
        clientId: String,
        scopes: String
    ): Result<DeviceCodeResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val form = FormBody.Builder()
                .add("client_id", clientId)
                .apply { if (scopes.isNotBlank()) add("scope", scopes) }
                .build()
            val req = Request.Builder()
                .url(deviceEndpoint)
                .header("Accept", "application/json")
                .post(form)
                .build()
            httpClient.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) throw IllegalStateException("Device code HTTP ${resp.code}: $text")
                val obj = json.parseToJsonElement(text).jsonObject
                DeviceCodeResponse(
                    deviceCode = obj["device_code"]?.jsonPrimitive?.contentOrNull
                        ?: throw IllegalStateException("Missing device_code"),
                    userCode = obj["user_code"]?.jsonPrimitive?.contentOrNull
                        ?: throw IllegalStateException("Missing user_code"),
                    verificationUri = obj["verification_uri"]?.jsonPrimitive?.contentOrNull
                        ?: obj["verification_uri_complete"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    intervalSec = obj["interval"]?.jsonPrimitive?.intOrNull ?: 5,
                    expiresInSec = obj["expires_in"]?.jsonPrimitive?.intOrNull ?: 600
                )
            }
        }
    }

    suspend fun pollDeviceCodeToken(
        tokenEndpoint: String,
        clientId: String,
        deviceCode: String,
        intervalSec: Int,
        maxWaitSec: Int = 180
    ): Result<OAuthTokenResult> = withContext(Dispatchers.IO) {
        runCatching {
            var currentIntervalMs = (intervalSec.coerceAtLeast(2)) * 1000L
            val deadline = System.currentTimeMillis() + maxWaitSec * 1000L
            while (System.currentTimeMillis() < deadline) {
                delay(currentIntervalMs)
                val form = FormBody.Builder()
                    .add("grant_type", "urn:ietf:params:oauth:grant-type:device_code")
                    .add("device_code", deviceCode)
                    .add("client_id", clientId)
                    .build()
                val req = Request.Builder()
                    .url(tokenEndpoint)
                    .header("Accept", "application/json")
                    .post(form)
                    .build()
                httpClient.newCall(req).execute().use { resp ->
                    val text = resp.body?.string().orEmpty()
                    val obj = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
                    val token = obj?.get("access_token")?.jsonPrimitive?.contentOrNull
                    if (resp.isSuccessful && !token.isNullOrBlank()) {
                        return@runCatching OAuthTokenResult(
                            accessToken = token,
                            refreshToken = obj["refresh_token"]?.jsonPrimitive?.contentOrNull,
                            expiresInSec = obj["expires_in"]?.jsonPrimitive?.intOrNull
                        )
                    }
                    when (val error = obj?.get("error")?.jsonPrimitive?.contentOrNull) {
                        "authorization_pending" -> Unit
                        "slow_down" -> currentIntervalMs += 3000L
                        "access_denied" -> throw IllegalStateException("User denied access")
                        "expired_token" -> throw IllegalStateException("Device code expired")
                        else -> throw IllegalStateException("OAuth error: ${error ?: text}")
                    }
                }
            }
            throw IllegalStateException("Timed out waiting for device authorization")
        }
    }
}
