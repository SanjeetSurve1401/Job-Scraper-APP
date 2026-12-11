package com.example.data.remote

import android.util.Log
import com.example.BuildConfig
import com.example.data.local.ActiveUserDao
import com.example.data.local.ActiveUserEntity
import com.example.data.security.CryptoSaltedHasher
import com.example.data.security.SecureVault
import com.example.domain.model.AiProvider
import com.example.domain.model.UserAccount
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

data class MongoUsersConfig(
    val mongoUri: String,
    val databaseName: String,
    val usersCollection: String,
    val apiKeyEncryptionSecret: String
) {
    companion object {
        fun fromBuildConfig(): MongoUsersConfig = MongoUsersConfig(
            mongoUri = BuildConfig.MONGODB_URI.trim().removeSurrounding("\"").removeSurrounding("'").trim(),
            databaseName = BuildConfig.MONGODB_DB.trim().ifBlank { "Scraper" },
            usersCollection = BuildConfig.MONGODB_USERS_COLLECTION.trim().ifBlank { "user_details" },
            apiKeyEncryptionSecret = BuildConfig.API_KEY_ENCRYPTION_SECRET
        )
    }
}

/**
 * MongoDB Atlas Authentication & User Details Service (`user_details`):
 * - Supports Google Sign-In authentication exclusively (no manual login/signup or OTP)
 * - Stores AES-256-GCM encrypted AI API keys (`GEMINI`, `CLAUDE`) directly inside `api_key_hash`
 *   using the environment encryption secret (`API_KEY_ENCRYPTION_SECRET`)
 * - Never writes `api_key_salt` and strips legacy `api_key_salt` / `encrypted_api_keys` on updates
 * - Transparently migrates legacy `encrypted_api_keys` documents to `api_key_hash`
 * - Clears and hydrates `SecureVault` across logout, restart, and storage clear
 */
@Singleton
class MongoAuthService internal constructor(
    private val commandExecutor: MongoCommandExecutor,
    private val secureVault: SecureVault,
    private val activeUserDao: ActiveUserDao,
    private val configProvider: () -> MongoUsersConfig
) {
    @Inject
    constructor(
        commandExecutor: MongoCommandExecutor,
        secureVault: SecureVault,
        activeUserDao: ActiveUserDao
    ) : this(
        commandExecutor = commandExecutor,
        secureVault = secureVault,
        activeUserDao = activeUserDao,
        configProvider = MongoUsersConfig::fromBuildConfig
    )

    private val indexesEnsured = AtomicBoolean(false)

    private val config: MongoUsersConfig
        get() = configProvider()

    private val mongoUri: String
        get() = config.mongoUri

    val targetDatabaseName: String
        get() = config.databaseName.ifBlank { "Scraper" }

    val targetUsersCollection: String
        get() = config.usersCollection.ifBlank { "user_details" }

    private val encryptionSecret: String
        get() = CryptoSaltedHasher.resolveApiKeyEncryptionSecret(
            configuredSecret = config.apiKeyEncryptionSecret,
            applicationId = BuildConfig.APPLICATION_ID,
            mongoUri = mongoUri
        )

    fun observeLocalActiveUser(): Flow<UserAccount?> =
        activeUserDao.observeActiveUser().map { entity ->
            val domain = entity?.toDomain() ?: return@map null
            val vaultUser = secureVault.userSession.value
            if (vaultUser != null && vaultUser.emailId.equals(domain.emailId, ignoreCase = true)) {
                domain.copy(
                    firstName = vaultUser.firstName,
                    lastName = vaultUser.lastName,
                    initialApiSetupCompleted = vaultUser.initialApiSetupCompleted,
                    preferredProvider = vaultUser.preferredProvider,
                    preferredModel = vaultUser.preferredModel
                )
            } else {
                domain
            }
        }

    fun isMongoConfigured(): Boolean {
        val uri = mongoUri
        return uri.startsWith("mongodb+srv://", ignoreCase = true) ||
            uri.startsWith("mongodb://", ignoreCase = true)
    }

    private fun legacyApiKeyEncryptionMaterial(normalizedEmail: String): String {
        return "jobpulse_ak_v1::${BuildConfig.APPLICATION_ID}::${targetDatabaseName}::$normalizedEmail"
    }

    private fun decryptKeysFromDocument(
        doc: BsonDocument,
        normalizedEmail: String
    ): Pair<Map<AiProvider, String>, Boolean> {
        val rawHash = doc.getNullableString("api_key_hash")?.trim().orEmpty()
        val hasLegacySalt = doc.entries.containsKey("api_key_salt") && doc["api_key_salt"] !is BsonNull
        val hasLegacyEncMap = doc.getDocument("encrypted_api_keys") != null

        if (rawHash.startsWith("v1:")) {
            val decrypted = CryptoSaltedHasher.decryptApiKeysPayload(
                encryptedPayload = rawHash,
                encryptionSecret = encryptionSecret,
                ownerEmail = normalizedEmail
            ).orEmpty()
            return decrypted to (hasLegacySalt || hasLegacyEncMap)
        }

        // Transparent fallback for legacy docs storing encrypted_api_keys + api_key_salt
        val legacyDoc = doc.getDocument("encrypted_api_keys") ?: return emptyMap<AiProvider, String>() to hasLegacySalt
        val material = legacyApiKeyEncryptionMaterial(normalizedEmail)
        val migrated = LinkedHashMap<AiProvider, String>()
        AiProvider.entries.forEach { provider ->
            val cipher = legacyDoc.getNullableString(provider.name)
            if (!cipher.isNullOrBlank()) {
                val plain = CryptoSaltedHasher.decryptFromSession(cipher, material)
                if (!plain.isNullOrBlank()) {
                    migrated[provider] = plain
                }
            }
        }
        return migrated to true
    }

    private fun decryptKeysFromHashString(
        apiKeyHash: String?,
        normalizedEmail: String
    ): Map<AiProvider, String> {
        val clean = apiKeyHash?.trim().orEmpty()
        if (!clean.startsWith("v1:")) return emptyMap()
        return CryptoSaltedHasher.decryptApiKeysPayload(
            encryptedPayload = clean,
            encryptionSecret = encryptionSecret,
            ownerEmail = normalizedEmail
        ).orEmpty()
    }

    private suspend fun ensureUserIndexesIfNeeded() {
        if (!isMongoConfigured() || indexesEnsured.get()) return
        val emailIdxResult = runCatching {
            commandExecutor.runCommand(
                uri = mongoUri,
                database = targetDatabaseName,
                command = bsonDoc {
                    putString("createIndexes", targetUsersCollection)
                    putArray(
                        "indexes",
                        listOf(
                            bsonDoc {
                                putDocument("key", bsonDoc { putInt("email_id", 1) })
                                putString("name", "idx_user_details_email_unique")
                                putBoolean("unique", true)
                            }
                        )
                    )
                }
            )
        }
        emailIdxResult.onFailure { err ->
            Log.w(TAG, "createIndexes(email_id) on $targetUsersCollection: ${err.message}")
        }
        if (emailIdxResult.isSuccess) {
            indexesEnsured.set(true)
        }
    }

    /**
     * Checks local session and refreshes the active Google user's encrypted API keys from MongoDB `user_details`.
     */
    suspend fun checkExistingUserSession(): UserAccount? = withContext(Dispatchers.IO) {
        val localDbUser = activeUserDao.getActiveUser()?.toDomain()
        val vaultSession = secureVault.userSession.value?.takeIf { it.isVerified && it.emailId.isNotBlank() }
        val saved = localDbUser?.let {
            if (vaultSession != null && vaultSession.emailId.equals(it.emailId, ignoreCase = true)) {
                it.copy(
                    firstName = vaultSession.firstName,
                    lastName = vaultSession.lastName,
                    initialApiSetupCompleted = vaultSession.initialApiSetupCompleted,
                    preferredProvider = vaultSession.preferredProvider,
                    preferredModel = vaultSession.preferredModel
                )
            } else {
                it
            }
        } ?: vaultSession

        if (saved == null || !saved.isVerified || saved.emailId.isBlank()) {
            clearActiveSession()
            return@withContext null
        }

        if (localDbUser == null) {
            activeUserDao.upsertActiveUser(ActiveUserEntity.fromDomain(saved))
        } else if (secureVault.userSession.value?.emailId != saved.emailId) {
            secureVault.saveUserSession(saved)
        }

        if (!isMongoConfigured()) {
            secureVault.findLocalFallbackUser(saved.emailId)?.let { local ->
                val restored = decryptKeysFromHashString(local.apiKeyHash, saved.emailId)
                if (restored.isNotEmpty()) {
                    secureVault.replaceAllApiKeys(restored)
                }
            }
            return@withContext saved
        }

        val remote = runCatching {
            ensureUserIndexesIfNeeded()
            findUserDocByEmail(saved.emailId)
        }.getOrNull()

        return@withContext if (remote != null) {
            val normalizedEmail = CryptoSaltedHasher.normalizeEmail(saved.emailId)
            val (restoredKeys, needsSchemaMigration) = decryptKeysFromDocument(remote, normalizedEmail)
            val finalDoc = if (needsSchemaMigration) {
                migrateUserDocToApiKeyHashOnly(remote, normalizedEmail, restoredKeys) ?: remote
            } else {
                remote
            }
            val synced = bsonToUserAccount(finalDoc)
            if (synced.isVerified) {
                secureVault.replaceAllApiKeys(restoredKeys)
                persistActiveSession(synced)
                synced
            } else {
                clearActiveSession()
                null
            }
        } else {
            saved
        }
    }

    private suspend fun persistActiveSession(account: UserAccount) {
        activeUserDao.upsertActiveUser(ActiveUserEntity.fromDomain(account))
        secureVault.saveUserSession(account)
    }

    private suspend fun clearActiveSession() {
        activeUserDao.clearActiveUser()
        secureVault.clearUserSession()
    }

    /**
     * Syncs an authenticated Google user into `user_details` without creating duplicates,
     * hydrates any encrypted API keys from `api_key_hash` into `SecureVault`,
     * and migrates away any legacy `api_key_salt` or `encrypted_api_keys` fields.
     */
    suspend fun syncAuthenticatedGoogleUser(
        firebaseUid: String,
        displayName: String?,
        email: String?
    ): Result<UserAccount> = withContext(Dispatchers.IO) {
        val rawEmail = email?.trim().orEmpty()
        if (rawEmail.isBlank() || !CryptoSaltedHasher.isValidEmail(rawEmail)) {
            return@withContext Result.failure(IllegalArgumentException("Authenticated user has no valid email address."))
        }
        val normalizedEmail = CryptoSaltedHasher.normalizeEmail(rawEmail)
        val cleanName = displayName?.trim()?.takeIf { it.isNotBlank() }
            ?: normalizedEmail.substringBefore("@")
        val nameParts = cleanName.split(Regex("\\s+"), limit = 2)
        val firstName = nameParts.getOrElse(0) { cleanName }
        val lastName = nameParts.getOrElse(1) { "" }
        val nowMs = System.currentTimeMillis()

        runCatching {
            if (!isMongoConfigured()) {
                secureVault.clearAllApiKeys()
                val existingLocal = secureVault.findLocalFallbackUser(normalizedEmail)
                if (existingLocal != null) {
                    val restored = decryptKeysFromHashString(existingLocal.apiKeyHash, normalizedEmail)
                    if (restored.isNotEmpty()) {
                        secureVault.replaceAllApiKeys(restored)
                    }
                    val account = existingLocal.account.copy(
                        id = firebaseUid.ifBlank { existingLocal.account.id },
                        hasApiKeyHash = restored.isNotEmpty() || existingLocal.account.hasApiKeyHash,
                        updatedAt = nowMs
                    )
                    persistActiveSession(account)
                    return@runCatching account
                }
                val newLocalAccount = UserAccount(
                    id = firebaseUid,
                    firstName = firstName,
                    lastName = lastName,
                    userName = cleanName,
                    emailId = normalizedEmail,
                    isVerified = true,
                    hasApiKeyHash = false,
                    initialApiSetupCompleted = false,
                    createdAt = nowMs,
                    updatedAt = nowMs,
                    isMongoBacked = false
                )
                secureVault.saveLocalFallbackUser(newLocalAccount, apiKeyHash = null)
                persistActiveSession(newLocalAccount)
                return@runCatching newLocalAccount
            }

            ensureUserIndexesIfNeeded()
            // Never leak keys from another account or stale session
            secureVault.clearAllApiKeys()

            val existing = findUserDocByEmail(normalizedEmail)
            if (existing != null) {
                val (restoredKeys, needsSchemaMigration) = decryptKeysFromDocument(existing, normalizedEmail)
                val migratedHash = if (restoredKeys.isNotEmpty()) {
                    CryptoSaltedHasher.encryptApiKeysPayload(restoredKeys, encryptionSecret, normalizedEmail)
                } else {
                    existing.getNullableString("api_key_hash")?.takeIf { it.startsWith("v1:") }
                }

                val setUpdates = bsonDoc {
                    putString("firebase_uid", firebaseUid)
                    putString("auth_provider", "google")
                    if (existing.getString("user_name").isBlank()) {
                        putString("user_name", cleanName)
                        putString("first_name", firstName)
                        putString("last_name", lastName)
                    }
                    if (needsSchemaMigration) {
                        putNullableString("api_key_hash", migratedHash)
                        if (restoredKeys.isNotEmpty()) {
                            putBoolean("initial_api_setup_completed", true)
                        }
                    }
                    this["updated_at"] = BsonDateTime(nowMs)
                }
                val updateOp = bsonDoc {
                    putDocument("\$set", setUpdates)
                    putDocument(
                        "\$unset",
                        bsonDoc {
                            putString("api_key_salt", "")
                            putString("encrypted_api_keys", "")
                        }
                    )
                }
                commandExecutor.runCommand(
                    uri = mongoUri,
                    database = targetDatabaseName,
                    command = bsonDoc {
                        putString("update", targetUsersCollection)
                        putArray(
                            "updates",
                            listOf(
                                bsonDoc {
                                    putDocument("q", bsonDoc { putString("email_id", normalizedEmail) })
                                    putDocument("u", updateOp)
                                    putBoolean("upsert", false)
                                }
                            )
                        )
                    }
                )
                val refreshed = findUserDocByEmail(normalizedEmail)
                    ?: throw IllegalStateException("Failed to read back user '$normalizedEmail' from $targetUsersCollection.")
                val (finalKeys, _) = decryptKeysFromDocument(refreshed, normalizedEmail)
                secureVault.replaceAllApiKeys(finalKeys)
                val account = bsonToUserAccount(refreshed)
                persistActiveSession(account)
                return@runCatching account
            }

            val userDoc = bsonDoc {
                putString("first_name", firstName)
                putString("last_name", lastName)
                putString("user_name", cleanName)
                putString("email_id", normalizedEmail)
                putString("firebase_uid", firebaseUid)
                putString("auth_provider", "google")
                putNull("api_key_hash")
                putBoolean("initial_api_setup_completed", false)
                putBoolean("is_verified", true)
                this["created_at"] = BsonDateTime(nowMs)
                this["updated_at"] = BsonDateTime(nowMs)
            }

            val created = insertUserDocumentAndVerify(
                userDoc = userDoc,
                normalizedEmail = normalizedEmail,
                allowDuplicateFallback = true
            )
            val createdKeys = findUserDocByEmail(normalizedEmail)?.let { doc ->
                decryptKeysFromDocument(doc, normalizedEmail).first
            }.orEmpty()
            secureVault.replaceAllApiKeys(createdKeys)
            persistActiveSession(created)
            created
        }
    }

    /**
     * Saves or updates a per-provider AI API key encrypted with AES-256-GCM directly inside
     * `user_details.api_key_hash`, without any `api_key_salt` column, and syncs into `SecureVault`.
     */
    suspend fun saveUserApiKeyConfig(
        emailId: String,
        provider: AiProvider,
        model: String,
        rawApiKey: String?,
        displayNameHint: String? = null,
        firebaseUidHint: String? = null
    ): Result<UserAccount> = withContext(Dispatchers.IO) {
        val normalizedEmail = CryptoSaltedHasher.normalizeEmail(emailId)
        if (normalizedEmail.isBlank()) {
            return@withContext Result.failure(IllegalStateException("No signed-in email available to persist API key."))
        }
        val cleanedKey = rawApiKey?.trim().orEmpty()
        val nowMs = System.currentTimeMillis()

        runCatching {
            val localKeys = LinkedHashMap<AiProvider, String>()
            AiProvider.entries.forEach { p ->
                val existing = secureVault.getApiKey(p)
                if (existing.isNotBlank()) localKeys[p] = existing
            }
            if (cleanedKey.isNotBlank()) {
                localKeys[provider] = cleanedKey
            }

            if (isMongoConfigured()) {
                ensureUserIndexesIfNeeded()
                var existingDoc = findUserDocByEmail(normalizedEmail)
                if (existingDoc == null) {
                    val cleanName = displayNameHint?.trim()?.takeIf { it.isNotBlank() }
                        ?: normalizedEmail.substringBefore("@")
                    val parts = cleanName.split(Regex("\\s+"), limit = 2)
                    val bootstrapDoc = bsonDoc {
                        putString("first_name", parts.getOrElse(0) { cleanName })
                        putString("last_name", parts.getOrElse(1) { "" })
                        putString("user_name", cleanName)
                        putString("email_id", normalizedEmail)
                        if (!firebaseUidHint.isNullOrBlank()) {
                            putString("firebase_uid", firebaseUidHint)
                        }
                        putString("auth_provider", "google")
                        putNull("api_key_hash")
                        putBoolean("is_verified", true)
                        putBoolean("initial_api_setup_completed", true)
                        this["created_at"] = BsonDateTime(nowMs)
                        this["updated_at"] = BsonDateTime(nowMs)
                    }
                    insertUserDocumentAndVerify(bootstrapDoc, normalizedEmail, allowDuplicateFallback = true)
                    existingDoc = findUserDocByEmail(normalizedEmail)
                }

                // Verify user ownership & merge any previously saved keys from DB before updating
                val remoteKeys = existingDoc?.let { decryptKeysFromDocument(it, normalizedEmail).first }.orEmpty()
                val mergedPlainKeys = LinkedHashMap<AiProvider, String>()
                mergedPlainKeys.putAll(remoteKeys)
                mergedPlainKeys.putAll(localKeys)

                val encryptedHash = CryptoSaltedHasher.encryptApiKeysPayload(
                    keys = mergedPlainKeys,
                    encryptionSecret = encryptionSecret,
                    ownerEmail = normalizedEmail
                )

                val setDoc = bsonDoc {
                    putNullableString("api_key_hash", encryptedHash)
                    putString("preferred_provider", provider.name)
                    putString("preferred_model", model)
                    putBoolean("initial_api_setup_completed", true)
                    this["updated_at"] = BsonDateTime(nowMs)
                }
                val updateResp = commandExecutor.runCommand(
                    uri = mongoUri,
                    database = targetDatabaseName,
                    command = bsonDoc {
                        putString("update", targetUsersCollection)
                        putArray(
                            "updates",
                            listOf(
                                bsonDoc {
                                    putDocument("q", bsonDoc { putString("email_id", normalizedEmail) })
                                    putDocument(
                                        "u",
                                        bsonDoc {
                                            putDocument("\$set", setDoc)
                                            putDocument(
                                                "\$unset",
                                                bsonDoc {
                                                    putString("api_key_salt", "")
                                                    putString("encrypted_api_keys", "")
                                                }
                                            )
                                        }
                                    )
                                    putBoolean("upsert", false)
                                }
                            )
                        )
                    }
                )
                if (updateResp.getInt("n", 0) < 1) {
                    throw IllegalStateException(
                        "User '$normalizedEmail' was not found in MongoDB collection '$targetUsersCollection'."
                    )
                }
                val updatedDoc = findUserDocByEmail(normalizedEmail)
                    ?: throw IllegalStateException(
                        "Failed to verify updated user '$normalizedEmail' in MongoDB collection '$targetUsersCollection'."
                    )
                val updated = bsonToUserAccount(updatedDoc)
                secureVault.replaceAllApiKeys(mergedPlainKeys)
                persistActiveSession(updated)
                updated
            } else {
                val encryptedHash = CryptoSaltedHasher.encryptApiKeysPayload(
                    keys = localKeys,
                    encryptionSecret = encryptionSecret,
                    ownerEmail = normalizedEmail
                )
                secureVault.updateLocalFallbackApiKeys(
                    emailId = normalizedEmail,
                    apiKeyHash = encryptedHash,
                    preferredProvider = provider.name,
                    preferredModel = model,
                    initialApiSetupCompleted = true
                )
                secureVault.replaceAllApiKeys(localKeys)
                val current = loadMergedLocalUser(normalizedEmail, displayNameHint)
                val updated = current.copy(
                    hasApiKeyHash = !encryptedHash.isNullOrBlank(),
                    initialApiSetupCompleted = true,
                    preferredProvider = provider.name,
                    preferredModel = model,
                    updatedAt = nowMs
                )
                persistActiveSession(updated)
                updated
            }
        }
    }

    /**
     * Removes a specific provider's API key from `SecureVault` and re-encrypts remaining keys into
     * `user_details.api_key_hash` (or sets `null` if none remain). Never creates `api_key_salt`.
     */
    suspend fun deleteUserApiKeyConfig(emailId: String, provider: AiProvider): Result<UserAccount> =
        withContext(Dispatchers.IO) {
            val normalizedEmail = CryptoSaltedHasher.normalizeEmail(emailId)
            val nowMs = System.currentTimeMillis()
            secureVault.removeApiKey(provider)

            val remainingLocal = LinkedHashMap<AiProvider, String>()
            AiProvider.entries.forEach { p ->
                val v = secureVault.getApiKey(p)
                if (v.isNotBlank()) remainingLocal[p] = v
            }

            runCatching {
                if (isMongoConfigured()) {
                    ensureUserIndexesIfNeeded()
                    val existingDoc = findUserDocByEmail(normalizedEmail)
                    val remoteRemaining = existingDoc
                        ?.let { decryptKeysFromDocument(it, normalizedEmail).first.toMutableMap() }
                        ?: mutableMapOf()
                    remoteRemaining.remove(provider)
                    remainingLocal.forEach { (p, k) -> if (p != provider) remoteRemaining[p] = k }

                    val encryptedHash = CryptoSaltedHasher.encryptApiKeysPayload(
                        keys = remoteRemaining,
                        encryptionSecret = encryptionSecret,
                        ownerEmail = normalizedEmail
                    )

                    val setDoc = bsonDoc {
                        putNullableString("api_key_hash", encryptedHash)
                        this["updated_at"] = BsonDateTime(nowMs)
                    }
                    commandExecutor.runCommand(
                        uri = mongoUri,
                        database = targetDatabaseName,
                        command = bsonDoc {
                            putString("update", targetUsersCollection)
                            putArray(
                                "updates",
                                listOf(
                                    bsonDoc {
                                        putDocument("q", bsonDoc { putString("email_id", normalizedEmail) })
                                        putDocument(
                                            "u",
                                            bsonDoc {
                                                putDocument("\$set", setDoc)
                                                putDocument(
                                                    "\$unset",
                                                    bsonDoc {
                                                        putString("api_key_salt", "")
                                                        putString("encrypted_api_keys", "")
                                                    }
                                                )
                                            }
                                        )
                                        putBoolean("upsert", false)
                                    }
                                )
                            )
                        }
                    )
                    val updatedDoc = findUserDocByEmail(normalizedEmail)
                        ?: throw IllegalStateException("User '$normalizedEmail' not found after key deletion.")
                    val updated = bsonToUserAccount(updatedDoc)
                    secureVault.replaceAllApiKeys(remoteRemaining)
                    persistActiveSession(updated)
                    updated
                } else {
                    val encryptedHash = CryptoSaltedHasher.encryptApiKeysPayload(
                        keys = remainingLocal,
                        encryptionSecret = encryptionSecret,
                        ownerEmail = normalizedEmail
                    )
                    secureVault.updateLocalFallbackApiKeys(
                        emailId = normalizedEmail,
                        apiKeyHash = encryptedHash
                    )
                    secureVault.replaceAllApiKeys(remainingLocal)
                    val current = loadMergedLocalUser(normalizedEmail)
                    val updated = current.copy(
                        hasApiKeyHash = !encryptedHash.isNullOrBlank(),
                        updatedAt = nowMs
                    )
                    persistActiveSession(updated)
                    updated
                }
            }
        }

    private suspend fun loadMergedLocalUser(
        normalizedEmail: String,
        displayNameHint: String? = null
    ): UserAccount {
        val localDbUser = activeUserDao.getActiveUser()?.toDomain()
        val vaultSession = secureVault.userSession.value
        val matchingVault = vaultSession?.takeIf {
            it.emailId.equals(normalizedEmail, ignoreCase = true) || localDbUser == null
        }
        return when {
            localDbUser != null && matchingVault != null -> localDbUser.copy(
                firstName = matchingVault.firstName.ifBlank { localDbUser.firstName },
                lastName = matchingVault.lastName.ifBlank { localDbUser.lastName },
                initialApiSetupCompleted = localDbUser.initialApiSetupCompleted || matchingVault.initialApiSetupCompleted,
                preferredProvider = matchingVault.preferredProvider ?: localDbUser.preferredProvider,
                preferredModel = matchingVault.preferredModel ?: localDbUser.preferredModel
            )
            localDbUser != null -> localDbUser
            matchingVault != null -> matchingVault
            else -> UserAccount(
                emailId = normalizedEmail,
                userName = displayNameHint.orEmpty(),
                isVerified = true
            )
        }
    }

    suspend fun markInitialApiSetupCompleted(emailId: String) = withContext(Dispatchers.IO) {
        val normalizedEmail = CryptoSaltedHasher.normalizeEmail(emailId)
        if (normalizedEmail.isBlank()) return@withContext
        val nowMs = System.currentTimeMillis()
        val current = secureVault.userSession.value
        if (current != null && current.emailId.equals(normalizedEmail, ignoreCase = true)) {
            persistActiveSession(current.copy(initialApiSetupCompleted = true, updatedAt = nowMs))
        }
        if (isMongoConfigured()) {
            runCatching {
                ensureUserIndexesIfNeeded()
                commandExecutor.runCommand(
                    uri = mongoUri,
                    database = targetDatabaseName,
                    command = bsonDoc {
                        putString("update", targetUsersCollection)
                        putArray(
                            "updates",
                            listOf(
                                bsonDoc {
                                    putDocument("q", bsonDoc { putString("email_id", normalizedEmail) })
                                    putDocument(
                                        "u",
                                        bsonDoc {
                                            putDocument(
                                                "\$set",
                                                bsonDoc {
                                                    putBoolean("initial_api_setup_completed", true)
                                                    this["updated_at"] = BsonDateTime(nowMs)
                                                }
                                            )
                                            putDocument(
                                                "\$unset",
                                                bsonDoc {
                                                    putString("api_key_salt", "")
                                                }
                                            )
                                        }
                                    )
                                    putBoolean("upsert", false)
                                }
                            )
                        )
                    }
                )
            }
        } else {
            val local = secureVault.findLocalFallbackUser(normalizedEmail)
            if (local != null) {
                secureVault.updateLocalFallbackApiKeys(
                    emailId = normalizedEmail,
                    apiKeyHash = local.apiKeyHash,
                    initialApiSetupCompleted = true
                )
            }
        }
    }

    suspend fun signOut() = withContext(Dispatchers.IO) {
        secureVault.clearAllApiKeys()
        clearActiveSession()
    }

    private suspend fun migrateUserDocToApiKeyHashOnly(
        existingDoc: BsonDocument,
        normalizedEmail: String,
        restoredKeys: Map<AiProvider, String>
    ): BsonDocument? {
        val migratedHash = if (restoredKeys.isNotEmpty()) {
            CryptoSaltedHasher.encryptApiKeysPayload(restoredKeys, encryptionSecret, normalizedEmail)
        } else {
            existingDoc.getNullableString("api_key_hash")?.takeIf { it.startsWith("v1:") }
        }
        return runCatching {
            commandExecutor.runCommand(
                uri = mongoUri,
                database = targetDatabaseName,
                command = bsonDoc {
                    putString("update", targetUsersCollection)
                    putArray(
                        "updates",
                        listOf(
                            bsonDoc {
                                putDocument("q", bsonDoc { putString("email_id", normalizedEmail) })
                                putDocument(
                                    "u",
                                    bsonDoc {
                                        putDocument(
                                            "\$set",
                                            bsonDoc {
                                                putNullableString("api_key_hash", migratedHash)
                                                this["updated_at"] = BsonDateTime(System.currentTimeMillis())
                                            }
                                        )
                                        putDocument(
                                            "\$unset",
                                            bsonDoc {
                                                putString("api_key_salt", "")
                                                putString("encrypted_api_keys", "")
                                            }
                                        )
                                    }
                                )
                                putBoolean("upsert", false)
                            }
                        )
                    )
                }
            )
            findUserDocByEmail(normalizedEmail)
        }.getOrNull()
    }

    private suspend fun insertUserDocumentAndVerify(
        userDoc: BsonDocument,
        normalizedEmail: String,
        allowDuplicateFallback: Boolean
    ): UserAccount {
        try {
            val insertResp = commandExecutor.runCommand(
                uri = mongoUri,
                database = targetDatabaseName,
                command = bsonDoc {
                    putString("insert", targetUsersCollection)
                    putArray("documents", listOf(userDoc))
                }
            )
            val insertedCount = insertResp.getInt("n", 0)
            if (insertedCount < 1) {
                throw IllegalStateException(
                    "MongoDB insert returned n=$insertedCount for collection '$targetUsersCollection'."
                )
            }
        } catch (e: MongoWriteException) {
            if (e.code == 11000 || e.message.contains("E11000") || e.message.contains("duplicate key", ignoreCase = true)) {
                if (allowDuplicateFallback) {
                    val existing = findUserDocByEmail(normalizedEmail)
                    if (existing != null) return bsonToUserAccount(existing)
                }
                throw IllegalStateException("An account with this email address already exists in $targetUsersCollection.")
            }
            throw IllegalStateException("MongoDB write error (code ${e.code}): ${e.message}")
        } catch (e: Throwable) {
            val msg = e.message.orEmpty()
            if (msg.contains("E11000") || msg.contains("duplicate key", ignoreCase = true)) {
                throw IllegalStateException("An account with this email address already exists in $targetUsersCollection.")
            }
            throw IllegalStateException("MongoDB user creation failed: $msg")
        }

        val createdDoc = findUserDocByEmail(normalizedEmail)
            ?: throw IllegalStateException(
                "User document was not confirmed in MongoDB '$targetDatabaseName.$targetUsersCollection' after insert."
            )
        return bsonToUserAccount(createdDoc)
    }

    private suspend fun findUserDocByEmail(normalizedEmail: String): BsonDocument? {
        val resp = commandExecutor.runCommand(
            uri = mongoUri,
            database = targetDatabaseName,
            command = bsonDoc {
                putString("find", targetUsersCollection)
                putDocument("filter", bsonDoc { putString("email_id", normalizedEmail) })
                putInt("limit", 1)
                putBoolean("singleBatch", true)
            }
        )
        return resp.getDocument("cursor")?.getArray("firstBatch")?.firstOrNull() as? BsonDocument
    }

    private fun bsonToUserAccount(doc: BsonDocument): UserAccount {
        val idStr = when (val rawId = doc["_id"]) {
            is BsonObjectId -> rawId.toHexString()
            is BsonString -> rawId.value
            else -> ""
        }
        val fullName = doc.getString("user_name")
        val firstName = doc.getString("first_name").ifBlank { fullName.substringBefore(" ") }
        val lastName = doc.getString("last_name").ifBlank { fullName.substringAfter(" ", "") }
        val rawHash = doc.getNullableString("api_key_hash")?.trim().orEmpty()
        val hasHash = rawHash.isNotBlank()
        val setupCompleted = doc.getBoolean("initial_api_setup_completed", hasHash)
        return UserAccount(
            id = idStr,
            firstName = firstName,
            lastName = lastName,
            userName = fullName,
            emailId = doc.getString("email_id"),
            isVerified = doc.getBoolean("is_verified", false),
            hasApiKeyHash = hasHash,
            initialApiSetupCompleted = setupCompleted,
            preferredProvider = doc.getNullableString("preferred_provider"),
            preferredModel = doc.getNullableString("preferred_model"),
            createdAt = doc.getLong("created_at"),
            updatedAt = doc.getLong("updated_at"),
            isMongoBacked = true
        )
    }

    companion object {
        private const val TAG = "MongoAuthService"
    }
}
