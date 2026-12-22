package com.example.dexai.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.dexai.core.security.ControlTier
import com.example.dexai.core.security.TierPolicyMatrix
import com.example.dexai.selfdev.BuildBridgeClient
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private val Context.dexAiDataStore by preferencesDataStore(name = "dexai_settings")

data class AppPreferences(
    val languageTag: String = "en",
    val darkTheme: Boolean = true,
    val defaultTier: ControlTier = ControlTier.TIER_1_ACCESSIBILITY,
    val rootEnabled: Boolean = true, // Auto-use su whenever present on device
    val unrestrictedMode: Boolean = true, // Full AI autonomy without confirmation popups
    val volumeKillSwitchEnabled: Boolean = true,
    val targetDisplayId: Int = 0,
    val policyMatrix: TierPolicyMatrix = TierPolicyMatrix.unrestricted(),
    val buildBridgeUrl: String = BuildBridgeClient.DEFAULT_URL,
    val lastSessionId: String = "",
    val lastProviderId: String = "",
    val lastModelOverride: String = "",
    val lastTaskStatus: String = "",
    val forceVisionProviderIds: Set<String> = emptySet()
) {
    fun effectivePolicyMatrix(): TierPolicyMatrix =
        if (unrestrictedMode) TierPolicyMatrix.unrestricted() else policyMatrix
}

class SettingsStore(private val context: Context) {
    private val json = Json { ignoreUnknownKeys = true }

    private object Keys {
        val LANG = stringPreferencesKey("language_tag")
        val DARK = booleanPreferencesKey("dark_theme")
        val TIER = stringPreferencesKey("default_tier")
        val ROOT = booleanPreferencesKey("root_enabled")
        val VOL_KILL = booleanPreferencesKey("volume_kill_switch")
        val DISPLAY_ID = intPreferencesKey("target_display_id")
        val POLICY_JSON = stringPreferencesKey("policy_matrix_json")
        val BUILD_BRIDGE_URL = stringPreferencesKey("build_bridge_url")
        val LAST_SESSION_ID = stringPreferencesKey("last_session_id")
        val LAST_PROVIDER_ID = stringPreferencesKey("last_provider_id")
        val LAST_MODEL_OVERRIDE = stringPreferencesKey("last_model_override")
        val LAST_TASK_STATUS = stringPreferencesKey("last_task_status")
        val FORCE_VISION_IDS = androidx.datastore.preferences.core.stringSetPreferencesKey("force_vision_provider_ids")
        val UNRESTRICTED = booleanPreferencesKey("unrestricted_mode")
    }

    val preferences: Flow<AppPreferences> = context.dexAiDataStore.data.map { prefs ->
        val tier = runCatching {
            ControlTier.valueOf(prefs[Keys.TIER] ?: ControlTier.TIER_1_ACCESSIBILITY.name)
        }.getOrDefault(ControlTier.TIER_1_ACCESSIBILITY)

        val matrix = prefs[Keys.POLICY_JSON]?.let { raw ->
            runCatching { json.decodeFromString<TierPolicyMatrix>(raw) }.getOrNull()
        } ?: TierPolicyMatrix.unrestricted()

        AppPreferences(
            languageTag = prefs[Keys.LANG] ?: "en",
            darkTheme = prefs[Keys.DARK] ?: true,
            defaultTier = tier,
            rootEnabled = prefs[Keys.ROOT] ?: true,
            unrestrictedMode = prefs[Keys.UNRESTRICTED] ?: true,
            volumeKillSwitchEnabled = prefs[Keys.VOL_KILL] ?: true,
            targetDisplayId = prefs[Keys.DISPLAY_ID] ?: 0,
            policyMatrix = matrix,
            buildBridgeUrl = prefs[Keys.BUILD_BRIDGE_URL] ?: BuildBridgeClient.DEFAULT_URL,
            lastSessionId = prefs[Keys.LAST_SESSION_ID] ?: "",
            lastProviderId = prefs[Keys.LAST_PROVIDER_ID] ?: "",
            lastModelOverride = prefs[Keys.LAST_MODEL_OVERRIDE] ?: "",
            lastTaskStatus = prefs[Keys.LAST_TASK_STATUS] ?: "",
            forceVisionProviderIds = prefs[Keys.FORCE_VISION_IDS] ?: emptySet()
        )
    }

    suspend fun setLanguage(tag: String) {
        context.dexAiDataStore.edit { it[Keys.LANG] = tag }
    }

    suspend fun setDarkTheme(dark: Boolean) {
        context.dexAiDataStore.edit { it[Keys.DARK] = dark }
    }

    suspend fun setDefaultTier(tier: ControlTier) {
        context.dexAiDataStore.edit { it[Keys.TIER] = tier.name }
    }

    suspend fun setRootEnabled(enabled: Boolean) {
        context.dexAiDataStore.edit { it[Keys.ROOT] = enabled }
    }

    suspend fun setUnrestrictedMode(enabled: Boolean) {
        context.dexAiDataStore.edit { it[Keys.UNRESTRICTED] = enabled }
    }

    suspend fun setVolumeKillSwitch(enabled: Boolean) {
        context.dexAiDataStore.edit { it[Keys.VOL_KILL] = enabled }
    }

    suspend fun setTargetDisplayId(displayId: Int) {
        context.dexAiDataStore.edit { it[Keys.DISPLAY_ID] = displayId }
    }

    suspend fun savePolicyMatrix(matrix: TierPolicyMatrix) {
        context.dexAiDataStore.edit { it[Keys.POLICY_JSON] = json.encodeToString(matrix) }
    }

    suspend fun setBuildBridgeUrl(url: String) {
        context.dexAiDataStore.edit { it[Keys.BUILD_BRIDGE_URL] = url.trim() }
    }

    suspend fun setLastSessionId(sessionId: String) {
        context.dexAiDataStore.edit { it[Keys.LAST_SESSION_ID] = sessionId }
    }

    suspend fun setLastProviderSelection(providerId: String?, modelOverride: String?) {
        context.dexAiDataStore.edit {
            it[Keys.LAST_PROVIDER_ID] = providerId.orEmpty()
            it[Keys.LAST_MODEL_OVERRIDE] = modelOverride.orEmpty()
        }
    }

    suspend fun setLastTaskStatus(status: String) {
        context.dexAiDataStore.edit { it[Keys.LAST_TASK_STATUS] = status }
    }

    suspend fun setProviderForceVision(providerId: String, enabled: Boolean) {
        if (providerId.isBlank()) return
        context.dexAiDataStore.edit { prefs ->
            val current = prefs[Keys.FORCE_VISION_IDS]?.toMutableSet() ?: mutableSetOf()
            if (enabled) current.add(providerId) else current.remove(providerId)
            prefs[Keys.FORCE_VISION_IDS] = current
        }
    }
}
