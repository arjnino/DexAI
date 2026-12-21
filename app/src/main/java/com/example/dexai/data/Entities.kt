package com.example.dexai.data

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "providers")
data class ProviderEntity(
    @PrimaryKey val id: String,
    val name: String,
    val kind: String,
    val authMode: String,
    val baseUrl: String,
    val defaultModel: String,
    val availableModelsJson: String = "[]",
    val enabled: Boolean = true,
    val fallbackPriority: Int = 0,
    val oauthClientId: String = "",
    val oauthAuthEndpoint: String = "",
    val oauthTokenEndpoint: String = "",
    val oauthDeviceEndpoint: String = "",
    val oauthScopes: String = "",
    val createdAt: Long = System.currentTimeMillis()
)

@Entity(tableName = "sessions")
data class SessionEntity(
    @PrimaryKey val id: String,
    val title: String,
    val status: String, // IDLE, RUNNING, PAUSED_CONFIRM, STOPPED, COMPLETED, ERROR
    val controlTier: String,
    val targetDisplayId: Int,
    val providerId: String? = null,
    val modelOverride: String? = null,
    val inputTokens: Int = 0,
    val outputTokens: Int = 0,
    val estimatedCostUsd: Double = 0.0,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "messages",
    indices = [Index(value = ["sessionId"])]
)
data class MessageEntity(
    @PrimaryKey val id: String,
    val sessionId: String,
    val role: String, // USER, ASSISTANT, TOOL, SYSTEM, PLAN, SUBTASK
    val content: String,
    val displayTag: String? = null,
    val toolCallId: String? = null,
    val toolName: String? = null,
    val toolCallsJson: String? = null,
    val statusTag: String? = null,
    val timestamp: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "audit_logs",
    indices = [Index(value = ["timestamp"]), Index(value = ["sessionId"])]
)
data class AuditLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val sessionId: String,
    val tier: String,
    val displayId: Int,
    val displayName: String,
    val toolName: String,
    val argsRedacted: String,
    val riskCategory: String,
    val policyAction: String,
    val approvedByUser: Boolean?,
    val outcome: String, // OK, DENIED, ERROR, STOPPED
    val resultPreview: String,
    val timestamp: Long = System.currentTimeMillis()
)

@Entity(tableName = "mcp_servers")
data class McpServerEntity(
    @PrimaryKey val id: String,
    val name: String,
    val endpointUrl: String,
    val enabled: Boolean = true,
    val lastToolCount: Int = 0,
    val lastStatus: String = "Not synced",
    val createdAt: Long = System.currentTimeMillis()
)
