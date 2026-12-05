package com.example.data.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.domain.model.AiProvider
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject
import javax.inject.Inject
import javax.inject.Singleton

private val Context.appPrefsDataStore: DataStore<Preferences> by preferencesDataStore(name = "jobpulse_prefs")

data class UserSettings(
    val provider: AiProvider = AiProvider.GEMINI,
    val selectedModel: String = AiProvider.GEMINI.defaultModel,
    val maxBudgetUsd: Double = 2.00,
    val strictQaIsolation: Boolean = true,
    val customCityAliases: Map<String, List<String>> = emptyMap(),
    val defaultRole: String = "Software QA Engineer",
    val defaultLocation: String = "Pune",
    val defaultExperience: String = "",
    val defaultLimit: Int = 15,
    val darkThemePreference: String = "SYSTEM", // SYSTEM, LIGHT, DARK
    val sessionResetTimestamp: Long = 0L
)

@Singleton
class AppPreferences @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private object Keys {
        val PROVIDER = stringPreferencesKey("ai_provider")
        val MODEL = stringPreferencesKey("ai_model")
        val MAX_BUDGET = doublePreferencesKey("max_budget_usd")
        val STRICT_QA = booleanPreferencesKey("strict_qa_isolation")
        val CUSTOM_ALIASES = stringPreferencesKey("custom_city_aliases_json")
        val DEFAULT_ROLE = stringPreferencesKey("default_role")
        val DEFAULT_LOCATION = stringPreferencesKey("default_location")
        val DEFAULT_EXPERIENCE = stringPreferencesKey("default_experience")
        val DEFAULT_LIMIT = intPreferencesKey("default_limit")
        val DARK_THEME = stringPreferencesKey("dark_theme_pref")
        val SESSION_RESET_TS = longPreferencesKey("session_reset_ts")
    }

    val settingsFlow: Flow<UserSettings> = context.appPrefsDataStore.data.map { prefs ->
        val provider = runCatching {
            AiProvider.valueOf(prefs[Keys.PROVIDER] ?: AiProvider.GEMINI.name)
        }.getOrDefault(AiProvider.GEMINI)
        val rawModel = prefs[Keys.MODEL]?.takeIf { it.isNotBlank() } ?: provider.defaultModel
        val model = migrateRetiredModel(provider, rawModel)
        UserSettings(
            provider = provider,
            selectedModel = model,
            maxBudgetUsd = prefs[Keys.MAX_BUDGET] ?: 2.00,
            strictQaIsolation = prefs[Keys.STRICT_QA] ?: true,
            customCityAliases = parseAliasesJson(prefs[Keys.CUSTOM_ALIASES].orEmpty()),
            defaultRole = prefs[Keys.DEFAULT_ROLE] ?: "Software QA Engineer",
            defaultLocation = prefs[Keys.DEFAULT_LOCATION] ?: "Pune",
            defaultExperience = prefs[Keys.DEFAULT_EXPERIENCE] ?: "",
            defaultLimit = prefs[Keys.DEFAULT_LIMIT] ?: 15,
            darkThemePreference = prefs[Keys.DARK_THEME] ?: "SYSTEM",
            sessionResetTimestamp = prefs[Keys.SESSION_RESET_TS] ?: 0L
        )
    }

    suspend fun getSettingsOnce(): UserSettings = settingsFlow.first()

    suspend fun setProviderAndModel(provider: AiProvider, model: String) {
        context.appPrefsDataStore.edit {
            it[Keys.PROVIDER] = provider.name
            it[Keys.MODEL] = model
        }
    }

    suspend fun setMaxBudgetUsd(budget: Double) {
        context.appPrefsDataStore.edit { it[Keys.MAX_BUDGET] = budget.coerceIn(0.10, 50.0) }
    }

    suspend fun setStrictQaIsolation(enabled: Boolean) {
        context.appPrefsDataStore.edit { it[Keys.STRICT_QA] = enabled }
    }

    suspend fun setCustomCityAliases(aliases: Map<String, List<String>>) {
        val json = JSONObject()
        aliases.forEach { (city, list) ->
            val arr = JSONArray()
            list.forEach { arr.put(it.trim().lowercase()) }
            json.put(city.trim().lowercase(), arr)
        }
        context.appPrefsDataStore.edit { it[Keys.CUSTOM_ALIASES] = json.toString() }
    }

    suspend fun saveSearchDefaults(role: String, location: String, experience: String, limit: Int) {
        context.appPrefsDataStore.edit {
            it[Keys.DEFAULT_ROLE] = role
            it[Keys.DEFAULT_LOCATION] = location
            it[Keys.DEFAULT_EXPERIENCE] = experience
            it[Keys.DEFAULT_LIMIT] = limit.coerceIn(1, 25)
        }
    }

    suspend fun setDarkThemePreference(mode: String) {
        context.appPrefsDataStore.edit { it[Keys.DARK_THEME] = mode }
    }

    suspend fun markSessionBudgetReset(timestamp: Long = System.currentTimeMillis()) {
        context.appPrefsDataStore.edit { it[Keys.SESSION_RESET_TS] = timestamp }
    }

    private fun migrateRetiredModel(provider: AiProvider, model: String): String {
        val clean = model.trim().removePrefix("models/")
        if (provider == AiProvider.GEMINI && (clean.startsWith("gemini-2.0") || clean.startsWith("gemini-2.5") || clean.startsWith("gemini-1."))) {
            return AiProvider.GEMINI.defaultModel
        }
        return clean
    }

    private fun parseAliasesJson(raw: String): Map<String, List<String>> {
        if (raw.isBlank()) return emptyMap()
        return runCatching {
            val obj = JSONObject(raw)
            val result = mutableMapOf<String, List<String>>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val arr = obj.optJSONArray(k) ?: continue
                val values = (0 until arr.length()).mapNotNull { idx ->
                    arr.optString(idx)?.takeIf { it.isNotBlank() }
                }
                if (values.isNotEmpty()) result[k] = values
            }
            result
        }.getOrDefault(emptyMap())
    }
}
