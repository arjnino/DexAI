package com.example.dexai.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.dexai.core.security.ControlTier
import com.example.dexai.core.security.TierPolicyMatrix
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private val Context.dexAiDataStore by preferencesDataStore(name = "dexai_settings")

data class AppPreferences(
    val languageTag: String = "en",
    val darkTheme: Boolean = true,
    val defaultTier: ControlTier = ControlTier.TIER_1_ACCESSIBILITY,
    val rootEnabled: Boolean = false, // Optional Tier 3 OFF by default
    val volumeKillSwitchEnabled: Boolean = true,
    val targetDisplayId: Int = 0,
    val policyMatrix: TierPolicyMatrix = TierPolicyMatrix()
)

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
    }

    val preferences: Flow<AppPreferences> = context.dexAiDataStore.data.map { prefs ->
        val tier = runCatching {
            ControlTier.valueOf(prefs[Keys.TIER] ?: ControlTier.TIER_1_ACCESSIBILITY.name)
        }.getOrDefault(ControlTier.TIER_1_ACCESSIBILITY)

        val matrix = prefs[Keys.POLICY_JSON]?.let { raw ->
            runCatching { json.decodeFromString<TierPolicyMatrix>(raw) }.getOrNull()
        } ?: TierPolicyMatrix()

        AppPreferences(
            languageTag = prefs[Keys.LANG] ?: "en",
            darkTheme = prefs[Keys.DARK] ?: true,
            defaultTier = tier,
            rootEnabled = prefs[Keys.ROOT] ?: false,
            volumeKillSwitchEnabled = prefs[Keys.VOL_KILL] ?: true,
            targetDisplayId = prefs[Keys.DISPLAY_ID] ?: 0,
            policyMatrix = matrix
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

    suspend fun setVolumeKillSwitch(enabled: Boolean) {
        context.dexAiDataStore.edit { it[Keys.VOL_KILL] = enabled }
    }

    suspend fun setTargetDisplayId(displayId: Int) {
        context.dexAiDataStore.edit { it[Keys.DISPLAY_ID] = displayId }
    }

    suspend fun savePolicyMatrix(matrix: TierPolicyMatrix) {
        context.dexAiDataStore.edit { it[Keys.POLICY_JSON] = json.encodeToString(matrix) }
    }
}
