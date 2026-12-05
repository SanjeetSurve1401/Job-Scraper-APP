package com.example.data.security

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.example.domain.model.AiProvider
import com.example.domain.model.AuthStatus
import com.example.domain.model.SessionSnapshot
import com.example.domain.model.UserAccount
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import javax.inject.Inject
import javax.inject.Singleton

data class LocalFallbackUserRecord(
    val account: UserAccount,
    val apiKeyHash: String?,
    val preferredProvider: String? = null,
    val preferredModel: String? = null,
    val initialApiSetupCompleted: Boolean = false
)

@Singleton
class SecureVault @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val prefs: SharedPreferences = createEncryptedPrefs(context)

    private val _linkedInSession = MutableStateFlow(readSession(PREFIX_LINKEDIN))
    val linkedInSession: StateFlow<SessionSnapshot> = _linkedInSession.asStateFlow()

    private val _glassdoorSession = MutableStateFlow(readSession(PREFIX_GLASSDOOR))
    val glassdoorSession: StateFlow<SessionSnapshot> = _glassdoorSession.asStateFlow()

    private val _userSession = MutableStateFlow(readUserSession())
    val userSession: StateFlow<UserAccount?> = _userSession.asStateFlow()

    private val _configuredProviders = MutableStateFlow(readConfiguredProviders())
    val configuredProviders: StateFlow<Set<AiProvider>> = _configuredProviders.asStateFlow()

    @Suppress("DEPRECATION")
    private fun createEncryptedPrefs(ctx: Context): SharedPreferences {
        return try {
            val masterKey = MasterKey.Builder(ctx)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                ctx,
                VAULT_FILE_NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (t: Throwable) {
            Log.w(TAG, "EncryptedSharedPreferences unavailable in this environment, using private fallback", t)
            ctx.getSharedPreferences("${VAULT_FILE_NAME}_fallback", Context.MODE_PRIVATE)
        }
    }

    private fun readConfiguredProviders(): Set<AiProvider> {
        return AiProvider.entries.filter { getApiKey(it).isNotBlank() }.toSet()
    }

    private fun refreshConfiguredProviders() {
        _configuredProviders.value = readConfiguredProviders()
    }

    fun getApiKey(provider: AiProvider): String =
        prefs.getString("api_key_${provider.name}", "").orEmpty()

    fun setApiKey(provider: AiProvider, key: String) {
        val clean = key.trim()
        prefs.edit().apply {
            if (clean.isBlank()) {
                remove("api_key_${provider.name}")
            } else {
                putString("api_key_${provider.name}", clean)
            }
        }.apply()
        refreshConfiguredProviders()
    }

    fun removeApiKey(provider: AiProvider) {
        prefs.edit().remove("api_key_${provider.name}").apply()
        refreshConfiguredProviders()
    }

    fun replaceAllApiKeys(keys: Map<AiProvider, String>) {
        prefs.edit().apply {
            AiProvider.entries.forEach { provider ->
                val clean = keys[provider]?.trim().orEmpty()
                if (clean.isBlank()) {
                    remove("api_key_${provider.name}")
                } else {
                    putString("api_key_${provider.name}", clean)
                }
            }
        }.apply()
        refreshConfiguredProviders()
    }

    fun clearAllApiKeys() {
        prefs.edit().apply {
            AiProvider.entries.forEach { remove("api_key_${it.name}") }
        }.apply()
        refreshConfiguredProviders()
    }

    fun hasApiKey(provider: AiProvider): Boolean = getApiKey(provider).isNotBlank()

    // -------------------------------------------------------------------------
    // Authenticated App User Session (EncryptedSharedPreferences)
    // -------------------------------------------------------------------------
    fun saveUserSession(user: UserAccount) {
        prefs.edit()
            .putString(KEY_USER_ID, user.id)
            .putString(KEY_USER_FIRST_NAME, user.firstName)
            .putString(KEY_USER_LAST_NAME, user.lastName)
            .putString(KEY_USER_NAME, user.userName)
            .putString(KEY_USER_EMAIL, user.emailId)
            .putBoolean(KEY_USER_VERIFIED, user.isVerified)
            .putBoolean(KEY_USER_HAS_API_HASH, user.hasApiKeyHash)
            .putBoolean(KEY_USER_INITIAL_API_SETUP, user.initialApiSetupCompleted)
            .putString(KEY_USER_PREF_PROVIDER, user.preferredProvider ?: "")
            .putString(KEY_USER_PREF_MODEL, user.preferredModel ?: "")
            .putLong(KEY_USER_CREATED_AT, user.createdAt)
            .putLong(KEY_USER_UPDATED_AT, user.updatedAt)
            .putBoolean(KEY_USER_MONGO_BACKED, user.isMongoBacked)
            .apply()
        _userSession.value = user
    }

    fun clearUserSession() {
        prefs.edit()
            .remove(KEY_USER_ID)
            .remove(KEY_USER_FIRST_NAME)
            .remove(KEY_USER_LAST_NAME)
            .remove(KEY_USER_NAME)
            .remove(KEY_USER_EMAIL)
            .remove(KEY_USER_VERIFIED)
            .remove(KEY_USER_HAS_API_HASH)
            .remove(KEY_USER_INITIAL_API_SETUP)
            .remove(KEY_USER_PREF_PROVIDER)
            .remove(KEY_USER_PREF_MODEL)
            .remove(KEY_USER_CREATED_AT)
            .remove(KEY_USER_UPDATED_AT)
            .remove(KEY_USER_MONGO_BACKED)
            .apply()
        _userSession.value = null
    }

    private fun readUserSession(): UserAccount? {
        val email = prefs.getString(KEY_USER_EMAIL, "").orEmpty()
        if (email.isBlank()) return null
        val fullName = prefs.getString(KEY_USER_NAME, "").orEmpty()
        val firstName = prefs.getString(KEY_USER_FIRST_NAME, "").orEmpty()
            .ifBlank { fullName.trim().substringBefore(" ", fullName.trim()) }
        val lastName = prefs.getString(KEY_USER_LAST_NAME, "").orEmpty()
            .ifBlank { fullName.trim().substringAfter(" ", "") }
        return UserAccount(
            id = prefs.getString(KEY_USER_ID, "").orEmpty(),
            firstName = firstName,
            lastName = lastName,
            userName = fullName,
            emailId = email,
            isVerified = prefs.getBoolean(KEY_USER_VERIFIED, false),
            hasApiKeyHash = prefs.getBoolean(KEY_USER_HAS_API_HASH, false),
            initialApiSetupCompleted = prefs.getBoolean(KEY_USER_INITIAL_API_SETUP, false),
            preferredProvider = prefs.getString(KEY_USER_PREF_PROVIDER, "")?.takeIf { it.isNotBlank() },
            preferredModel = prefs.getString(KEY_USER_PREF_MODEL, "")?.takeIf { it.isNotBlank() },
            createdAt = prefs.getLong(KEY_USER_CREATED_AT, 0L),
            updatedAt = prefs.getLong(KEY_USER_UPDATED_AT, 0L),
            isMongoBacked = prefs.getBoolean(KEY_USER_MONGO_BACKED, false)
        )
    }

    // Encrypted local fallback store when MONGODB_URI is not yet set in Secrets
    fun saveLocalFallbackUser(
        account: UserAccount,
        apiKeyHash: String?,
        preferredProvider: String? = null,
        preferredModel: String? = null
    ) {
        val arr = readLocalUsersJsonArray()
        val updated = JSONArray()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            if (!obj.optString("email_id").equals(account.emailId, ignoreCase = true)) {
                updated.put(obj)
            }
        }
        updated.put(
            JSONObject().apply {
                put("id", account.id)
                put("first_name", account.firstName)
                put("last_name", account.lastName)
                put("user_name", account.userName)
                put("email_id", account.emailId)
                put("api_key_hash", apiKeyHash ?: JSONObject.NULL)
                put("preferred_provider", preferredProvider ?: JSONObject.NULL)
                put("preferred_model", preferredModel ?: JSONObject.NULL)
                put("initial_api_setup_completed", account.initialApiSetupCompleted)
                put("is_verified", account.isVerified)
                put("created_at", account.createdAt)
                put("updated_at", account.updatedAt)
            }
        )
        prefs.edit().putString(KEY_LOCAL_USERS_JSON, updated.toString()).apply()
    }

    fun updateLocalFallbackApiKeys(
        emailId: String,
        apiKeyHash: String?,
        preferredProvider: String? = null,
        preferredModel: String? = null,
        initialApiSetupCompleted: Boolean? = null
    ) {
        val arr = readLocalUsersJsonArray()
        val updated = JSONArray()
        var found = false
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            if (obj.optString("email_id").equals(emailId, ignoreCase = true)) {
                found = true
                obj.put("api_key_hash", apiKeyHash ?: JSONObject.NULL)
                obj.remove("api_key_salt")
                obj.remove("encrypted_api_keys")
                if (preferredProvider != null) obj.put("preferred_provider", preferredProvider)
                if (preferredModel != null) obj.put("preferred_model", preferredModel)
                if (initialApiSetupCompleted != null) {
                    obj.put("initial_api_setup_completed", initialApiSetupCompleted)
                }
                obj.put("updated_at", System.currentTimeMillis())
            }
            updated.put(obj)
        }
        if (!found) {
            updated.put(
                JSONObject().apply {
                    put("id", emailId)
                    put("first_name", emailId.substringBefore("@"))
                    put("last_name", "")
                    put("user_name", emailId.substringBefore("@"))
                    put("email_id", emailId)
                    put("api_key_hash", apiKeyHash ?: JSONObject.NULL)
                    put("preferred_provider", preferredProvider ?: JSONObject.NULL)
                    put("preferred_model", preferredModel ?: JSONObject.NULL)
                    put("initial_api_setup_completed", initialApiSetupCompleted ?: !apiKeyHash.isNullOrBlank())
                    put("is_verified", true)
                    put("created_at", System.currentTimeMillis())
                    put("updated_at", System.currentTimeMillis())
                }
            )
        }
        prefs.edit().putString(KEY_LOCAL_USERS_JSON, updated.toString()).apply()
    }

    fun findLocalFallbackUser(normalizedEmail: String): LocalFallbackUserRecord? {
        val arr = readLocalUsersJsonArray()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val email = obj.optString("email_id")
            if (email.equals(normalizedEmail, ignoreCase = true)) {
                val apiHash = if (obj.isNull("api_key_hash")) null else obj.optString("api_key_hash").takeIf { it.isNotBlank() }
                val fullName = obj.optString("user_name")
                val firstName = obj.optString("first_name").ifBlank { fullName.substringBefore(" ") }
                val lastName = obj.optString("last_name").ifBlank { fullName.substringAfter(" ", "") }
                val setupCompleted = obj.optBoolean("initial_api_setup_completed", !apiHash.isNullOrBlank())
                val prefProvider = obj.optString("preferred_provider").takeIf { it.isNotBlank() && it != "null" }
                val prefModel = obj.optString("preferred_model").takeIf { it.isNotBlank() && it != "null" }
                val account = UserAccount(
                    id = obj.optString("id"),
                    firstName = firstName,
                    lastName = lastName,
                    userName = fullName,
                    emailId = email,
                    isVerified = obj.optBoolean("is_verified", true),
                    hasApiKeyHash = !apiHash.isNullOrBlank(),
                    initialApiSetupCompleted = setupCompleted,
                    preferredProvider = prefProvider,
                    preferredModel = prefModel,
                    createdAt = obj.optLong("created_at", 0L),
                    updatedAt = obj.optLong("updated_at", 0L),
                    isMongoBacked = false
                )
                return LocalFallbackUserRecord(
                    account = account,
                    apiKeyHash = apiHash,
                    preferredProvider = prefProvider,
                    preferredModel = prefModel,
                    initialApiSetupCompleted = setupCompleted
                )
            }
        }
        return null
    }

    private fun readLocalUsersJsonArray(): JSONArray {
        val raw = prefs.getString(KEY_LOCAL_USERS_JSON, "").orEmpty()
        return runCatching { if (raw.isBlank()) JSONArray() else JSONArray(raw) }.getOrDefault(JSONArray())
    }

    // -------------------------------------------------------------------------
    // Job Board Sessions (LinkedIn / Glassdoor)
    // -------------------------------------------------------------------------
    fun saveLinkedInSession(cookies: String, userAgent: String, status: AuthStatus = AuthStatus.CONNECTED) {
        writeSession(PREFIX_LINKEDIN, cookies, userAgent, status)
        _linkedInSession.value = readSession(PREFIX_LINKEDIN)
    }

    fun markLinkedInExpired() {
        val current = _linkedInSession.value
        writeSession(PREFIX_LINKEDIN, current.cookies, current.userAgent, AuthStatus.EXPIRED)
        _linkedInSession.value = readSession(PREFIX_LINKEDIN)
    }

    fun clearLinkedInSession() {
        writeSession(PREFIX_LINKEDIN, "", "", AuthStatus.GUEST_ONLY)
        _linkedInSession.value = readSession(PREFIX_LINKEDIN)
    }

    fun saveGlassdoorSession(cookies: String, userAgent: String, status: AuthStatus = AuthStatus.CONNECTED) {
        writeSession(PREFIX_GLASSDOOR, cookies, userAgent, status)
        _glassdoorSession.value = readSession(PREFIX_GLASSDOOR)
    }

    fun markGlassdoorExpired() {
        val current = _glassdoorSession.value
        writeSession(PREFIX_GLASSDOOR, current.cookies, current.userAgent, AuthStatus.EXPIRED)
        _glassdoorSession.value = readSession(PREFIX_GLASSDOOR)
    }

    fun clearGlassdoorSession() {
        writeSession(PREFIX_GLASSDOOR, "", "", AuthStatus.GUEST_ONLY)
        _glassdoorSession.value = readSession(PREFIX_GLASSDOOR)
    }

    private fun writeSession(prefix: String, cookies: String, ua: String, status: AuthStatus) {
        prefs.edit()
            .putString("${prefix}_cookies", cookies)
            .putString("${prefix}_ua", ua)
            .putString("${prefix}_status", status.name)
            .putLong("${prefix}_updated", System.currentTimeMillis())
            .apply()
    }

    private fun readSession(prefix: String): SessionSnapshot {
        val cookies = prefs.getString("${prefix}_cookies", "").orEmpty()
        val ua = prefs.getString("${prefix}_ua", "").orEmpty()
        val statusName = prefs.getString("${prefix}_status", null)
        val status = runCatching {
            if (statusName != null) AuthStatus.valueOf(statusName) else AuthStatus.GUEST_ONLY
        }.getOrDefault(AuthStatus.GUEST_ONLY)
        val updated = prefs.getLong("${prefix}_updated", 0L)
        return SessionSnapshot(
            status = if (cookies.isBlank() && status == AuthStatus.CONNECTED) AuthStatus.GUEST_ONLY else status,
            cookies = cookies,
            userAgent = ua,
            updatedAt = updated
        )
    }

    companion object {
        private const val TAG = "SecureVault"
        private const val VAULT_FILE_NAME = "jobpulse_secure_vault"
        private const val PREFIX_LINKEDIN = "li"
        private const val PREFIX_GLASSDOOR = "gd"
        private const val KEY_USER_ID = "auth_user_id"
        private const val KEY_USER_FIRST_NAME = "auth_user_first_name"
        private const val KEY_USER_LAST_NAME = "auth_user_last_name"
        private const val KEY_USER_NAME = "auth_user_name"
        private const val KEY_USER_EMAIL = "auth_user_email"
        private const val KEY_USER_VERIFIED = "auth_user_verified"
        private const val KEY_USER_HAS_API_HASH = "auth_user_has_api_hash"
        private const val KEY_USER_INITIAL_API_SETUP = "auth_user_initial_api_setup"
        private const val KEY_USER_PREF_PROVIDER = "auth_user_pref_provider"
        private const val KEY_USER_PREF_MODEL = "auth_user_pref_model"
        private const val KEY_USER_CREATED_AT = "auth_user_created_at"
        private const val KEY_USER_UPDATED_AT = "auth_user_updated_at"
        private const val KEY_USER_MONGO_BACKED = "auth_user_mongo_backed"
        private const val KEY_LOCAL_USERS_JSON = "auth_local_fallback_users_v1"
    }
}
