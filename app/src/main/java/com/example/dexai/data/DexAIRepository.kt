package com.example.dexai.data

import com.example.dexai.core.protocol.AuthMode
import com.example.dexai.core.protocol.McpServerConfig
import com.example.dexai.core.protocol.ProviderKind
import com.example.dexai.core.protocol.ProviderProfile
import com.example.dexai.core.security.ControlTier
import com.example.dexai.core.security.KeystoreVault
import com.example.dexai.core.security.SecretRedactor
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID

class DexAIRepository(
    private val db: DexAIDatabase,
    val vault: KeystoreVault
) {
    private val json = Json { ignoreUnknownKeys = true }

    val providers: Flow<List<ProviderProfile>> = db.providerDao().observeAll().map { rows ->
        rows.map { it.toProfile() }
    }

    val sessions: Flow<List<SessionEntity>> = db.sessionDao().observeAll()
    val auditLogs: Flow<List<AuditLogEntity>> = db.auditLogDao().observeRecent()
    val mcpServers: Flow<List<McpServerEntity>> = db.mcpServerDao().observeAll()

    fun observeMessages(sessionId: String): Flow<List<MessageEntity>> =
        db.messageDao().observeForSession(sessionId)

    suspend fun getMessages(sessionId: String): List<MessageEntity> =
        db.messageDao().getForSession(sessionId)

    suspend fun getProvidersOnce(): List<ProviderProfile> =
        db.providerDao().getAll().map { it.toProfile() }

    suspend fun saveProvider(profile: ProviderProfile, apiKeyOrToken: String? = null, refreshToken: String? = null) {
        db.providerDao().upsert(profile.toEntity())
        if (apiKeyOrToken != null) {
            if (profile.authMode == AuthMode.API_KEY) {
                vault.putSecret(KeystoreVault.providerApiKeySlot(profile.id), apiKeyOrToken)
            } else if (profile.authMode == AuthMode.OAUTH_PKCE || profile.authMode == AuthMode.OAUTH_DEVICE_CODE) {
                vault.putSecret(KeystoreVault.providerAccessTokenSlot(profile.id), apiKeyOrToken)
            }
        }
        if (refreshToken != null) {
            vault.putSecret(KeystoreVault.providerRefreshTokenSlot(profile.id), refreshToken)
        }
    }

    fun getProviderCredential(profile: ProviderProfile): String? = when (profile.authMode) {
        AuthMode.API_KEY -> vault.getSecret(KeystoreVault.providerApiKeySlot(profile.id))
        AuthMode.OAUTH_PKCE, AuthMode.OAUTH_DEVICE_CODE ->
            vault.getSecret(KeystoreVault.providerAccessTokenSlot(profile.id))
        AuthMode.NONE_LOCAL -> null
    }

    fun hasProviderCredential(profile: ProviderProfile): Boolean =
        profile.authMode == AuthMode.NONE_LOCAL || !getProviderCredential(profile).isNullOrBlank()

    suspend fun deleteProvider(providerId: String) {
        db.providerDao().deleteById(providerId)
        vault.removeSecret(KeystoreVault.providerApiKeySlot(providerId))
        vault.removeSecret(KeystoreVault.providerAccessTokenSlot(providerId))
        vault.removeSecret(KeystoreVault.providerRefreshTokenSlot(providerId))
    }

    suspend fun createSession(
        title: String,
        tier: ControlTier,
        displayId: Int,
        providerId: String? = null,
        modelOverride: String? = null
    ): SessionEntity {
        val session = SessionEntity(
            id = UUID.randomUUID().toString(),
            title = title,
            status = "IDLE",
            controlTier = tier.name,
            targetDisplayId = displayId,
            providerId = providerId,
            modelOverride = modelOverride
        )
        db.sessionDao().upsert(session)
        return session
    }

    suspend fun getSession(sessionId: String): SessionEntity? = db.sessionDao().getById(sessionId)

    suspend fun updateSession(session: SessionEntity) = db.sessionDao().update(session)

    suspend fun updateSessionStatus(sessionId: String, status: String) =
        db.sessionDao().updateStatus(sessionId, status)

    suspend fun addSessionUsage(sessionId: String, inTok: Int, outTok: Int, cost: Double) =
        db.sessionDao().addUsage(sessionId, inTok, outTok, cost)

    suspend fun deleteSession(sessionId: String) {
        db.messageDao().deleteForSession(sessionId)
        db.sessionDao().deleteById(sessionId)
    }

    suspend fun addMessage(
        sessionId: String,
        role: String,
        content: String,
        displayTag: String? = null,
        toolCallId: String? = null,
        toolName: String? = null,
        toolCallsJson: String? = null,
        statusTag: String? = null,
        id: String = UUID.randomUUID().toString()
    ): MessageEntity {
        val entity = MessageEntity(
            id = id,
            sessionId = sessionId,
            role = role,
            content = content,
            displayTag = displayTag,
            toolCallId = toolCallId,
            toolName = toolName,
            toolCallsJson = toolCallsJson,
            statusTag = statusTag
        )
        db.messageDao().upsert(entity)
        return entity
    }

    suspend fun updateMessageContent(id: String, content: String, statusTag: String? = null) =
        db.messageDao().updateContent(id, content, statusTag)

    suspend fun logAudit(
        sessionId: String,
        tier: ControlTier,
        displayId: Int,
        displayName: String,
        toolName: String,
        rawArgs: String,
        riskCategory: String,
        policyAction: String,
        approvedByUser: Boolean?,
        outcome: String,
        resultPreview: String
    ) {
        db.auditLogDao().insert(
            AuditLogEntity(
                sessionId = sessionId,
                tier = tier.name,
                displayId = displayId,
                displayName = displayName,
                toolName = toolName,
                argsRedacted = SecretRedactor.redact(rawArgs).take(600),
                riskCategory = riskCategory,
                policyAction = policyAction,
                approvedByUser = approvedByUser,
                outcome = outcome,
                resultPreview = SecretRedactor.redact(resultPreview).take(600)
            )
        )
    }

    suspend fun clearAuditLogs() = db.auditLogDao().clearAll()

    suspend fun saveMcpServer(server: McpServerConfig, authToken: String? = null, toolCount: Int = 0, status: String = "Saved") {
        db.mcpServerDao().upsert(
            McpServerEntity(
                id = server.id,
                name = server.name,
                endpointUrl = server.endpointUrl,
                enabled = server.enabled,
                lastToolCount = toolCount,
                lastStatus = status
            )
        )
        if (authToken != null) {
            vault.putSecret(KeystoreVault.mcpAuthTokenSlot(server.id), authToken)
        }
    }

    suspend fun getEnabledMcpServers(): List<McpServerEntity> = db.mcpServerDao().getEnabled()

    fun getMcpToken(serverId: String): String? = vault.getSecret(KeystoreVault.mcpAuthTokenSlot(serverId))

    suspend fun deleteMcpServer(serverId: String) {
        db.mcpServerDao().deleteById(serverId)
        vault.removeSecret(KeystoreVault.mcpAuthTokenSlot(serverId))
    }

    private fun ProviderEntity.toProfile(): ProviderProfile = ProviderProfile(
        id = id,
        name = name,
        kind = runCatching { ProviderKind.valueOf(kind) }.getOrDefault(ProviderKind.OPENAI_COMPATIBLE),
        authMode = runCatching { AuthMode.valueOf(authMode) }.getOrDefault(AuthMode.API_KEY),
        baseUrl = baseUrl,
        defaultModel = defaultModel,
        availableModels = runCatching { json.decodeFromString<List<String>>(availableModelsJson) }.getOrDefault(emptyList()),
        enabled = enabled,
        fallbackPriority = fallbackPriority,
        oauthClientId = oauthClientId,
        oauthAuthEndpoint = oauthAuthEndpoint,
        oauthTokenEndpoint = oauthTokenEndpoint,
        oauthDeviceEndpoint = oauthDeviceEndpoint,
        oauthScopes = oauthScopes
    )

    private fun ProviderProfile.toEntity(): ProviderEntity = ProviderEntity(
        id = id,
        name = name,
        kind = kind.name,
        authMode = authMode.name,
        baseUrl = baseUrl,
        defaultModel = defaultModel,
        availableModelsJson = json.encodeToString(availableModels),
        enabled = enabled,
        fallbackPriority = fallbackPriority,
        oauthClientId = oauthClientId,
        oauthAuthEndpoint = oauthAuthEndpoint,
        oauthTokenEndpoint = oauthTokenEndpoint,
        oauthDeviceEndpoint = oauthDeviceEndpoint,
        oauthScopes = oauthScopes
    )
}
