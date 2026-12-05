package com.example

import com.example.data.remote.BsonDateTime
import com.example.data.remote.BsonDocument
import com.example.data.remote.BsonNull
import com.example.data.remote.BsonObjectId
import com.example.data.remote.MongoWireConnection
import com.example.data.remote.MongoWriteException
import com.example.data.remote.bsonDoc
import com.example.data.security.CryptoSaltedHasher
import com.example.domain.model.AiProvider
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.UUID
import java.util.concurrent.TimeUnit

class MongoUserCreationTest {

    @Test
    fun checkWriteErrors_throwsMongoWriteException_whenOkIsOneWithDuplicateKeyError() {
        val resp = bsonDoc {
            putDouble("ok", 1.0)
            putInt("n", 0)
            putArray(
                "writeErrors",
                listOf(
                    bsonDoc {
                        putInt("index", 0)
                        putInt("code", 11000)
                        putString("errmsg", "E11000 duplicate key error collection: Scraper.user_details index: idx_user_details_email_unique")
                    }
                )
            )
        }

        try {
            MongoWireConnection.checkWriteErrors(resp)
            fail("Expected MongoWriteException for writeErrors even when ok == 1.0")
        } catch (ex: MongoWriteException) {
            assertEquals(11000, ex.code)
            assertTrue(ex.message.contains("E11000"))
        }
    }

    @Test
    fun checkWriteErrors_throwsMongoWriteException_onWriteConcernError() {
        val resp = bsonDoc {
            putDouble("ok", 1.0)
            putInt("n", 1)
            putDocument(
                "writeConcernError",
                bsonDoc {
                    putInt("code", 64)
                    putString("errmsg", "waiting for replication timed out")
                }
            )
        }

        try {
            MongoWireConnection.checkWriteErrors(resp)
            fail("Expected MongoWriteException for writeConcernError")
        } catch (ex: MongoWriteException) {
            assertEquals(64, ex.code)
            assertTrue(ex.message.contains("replication"))
        }
    }

    @Test
    fun checkWriteErrors_passesWhenInsertSucceededCleanly() {
        val resp = bsonDoc {
            putDouble("ok", 1.0)
            putInt("n", 1)
        }
        MongoWireConnection.checkWriteErrors(resp)
    }

    @Test
    fun liveMongoUserDetailsCollection_insertsVerifiesAndStoresEncryptedApiKeyHashWithoutSalt() = runBlocking {
        val uri = BuildConfig.MONGODB_URI.trim().removeSurrounding("\"").removeSurrounding("'").trim()
        val dbName = BuildConfig.MONGODB_DB.trim().ifBlank { "Scraper" }
        val usersCollection = BuildConfig.MONGODB_USERS_COLLECTION.trim().ifBlank { "user_details" }

        assumeTrue(
            "Skipping live MongoDB verification: MONGODB_URI not configured",
            uri.startsWith("mongodb+srv://", ignoreCase = true) || uri.startsWith("mongodb://", ignoreCase = true)
        )

        val http = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .build()
        val wire = MongoWireConnection(http)

        val uniqueToken = UUID.randomUUID().toString().replace("-", "").take(10)
        val testEmail = "jobpulse.verify.$uniqueToken@example.com"
        val testName = "Verify User $uniqueToken"
        val nowMs = System.currentTimeMillis()
        val secret = CryptoSaltedHasher.resolveApiKeyEncryptionSecret(
            configuredSecret = BuildConfig.API_KEY_ENCRYPTION_SECRET,
            applicationId = BuildConfig.APPLICATION_ID,
            mongoUri = uri
        )
        val encryptedApiHash = CryptoSaltedHasher.encryptApiKeysPayload(
            keys = mapOf(AiProvider.GEMINI to "AIzaSyLiveCheck_$uniqueToken"),
            encryptionSecret = secret,
            ownerEmail = testEmail
        )!!

        runCatching {
            wire.runCommand(
                uri = uri,
                database = dbName,
                command = bsonDoc {
                    putString("createIndexes", usersCollection)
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

        val initialCount = wire.runCommand(
            uri = uri,
            database = dbName,
            command = bsonDoc {
                putString("count", usersCollection)
                putDocument("query", bsonDoc {})
            }
        ).getInt("n", -1)
        assertTrue("Expected non-negative initial document count", initialCount >= 0)

        try {
            val userDoc = bsonDoc {
                putString("first_name", "Verify")
                putString("last_name", "User $uniqueToken")
                putString("user_name", testName)
                putString("email_id", testEmail)
                putString("auth_provider", "google")
                putString("api_key_hash", encryptedApiHash)
                putBoolean("initial_api_setup_completed", true)
                putBoolean("is_verified", true)
                this["created_at"] = BsonDateTime(nowMs)
                this["updated_at"] = BsonDateTime(nowMs)
            }

            val insertResp = wire.runCommand(
                uri = uri,
                database = dbName,
                command = bsonDoc {
                    putString("insert", usersCollection)
                    putArray("documents", listOf(userDoc))
                }
            )
            assertEquals("Expected MongoDB insert to confirm n=1", 1, insertResp.getInt("n", 0))

            val findResp = wire.runCommand(
                uri = uri,
                database = dbName,
                command = bsonDoc {
                    putString("find", usersCollection)
                    putDocument("filter", bsonDoc { putString("email_id", testEmail) })
                    putInt("limit", 2)
                    putBoolean("singleBatch", true)
                }
            )
            val docs = findResp.getDocument("cursor")?.getArray("firstBatch").orEmpty()
            assertEquals("Expected exactly 1 inserted user document in $dbName.$usersCollection", 1, docs.size)

            val stored = docs.first() as BsonDocument
            assertTrue("Expected BsonObjectId _id", stored["_id"] is BsonObjectId)
            assertEquals(testName, stored.getString("user_name"))
            assertEquals(testEmail, stored.getString("email_id"))
            assertFalse("api_key_salt must NOT exist", stored.entries.containsKey("api_key_salt"))
            val decrypted = CryptoSaltedHasher.decryptApiKeysPayload(
                stored.getString("api_key_hash"),
                secret,
                testEmail
            )
            assertNotNull(decrypted)
            assertEquals("AIzaSyLiveCheck_$uniqueToken", decrypted!![AiProvider.GEMINI])
            assertTrue(stored.getBoolean("is_verified", false))

            try {
                wire.runCommand(
                    uri = uri,
                    database = dbName,
                    command = bsonDoc {
                        putString("insert", usersCollection)
                        putArray("documents", listOf(userDoc))
                    }
                )
                fail("Duplicate email insert should have thrown MongoWriteException(11000)")
            } catch (dupErr: MongoWriteException) {
                assertEquals(11000, dupErr.code)
            }
        } finally {
            runCatching {
                wire.runCommand(
                    uri = uri,
                    database = dbName,
                    command = bsonDoc {
                        putString("delete", usersCollection)
                        putArray(
                            "deletes",
                            listOf(
                                bsonDoc {
                                    putDocument("q", bsonDoc { putString("email_id", testEmail) })
                                    putInt("limit", 1)
                                }
                            )
                        )
                    }
                )
            }
        }

        val finalCount = wire.runCommand(
            uri = uri,
            database = dbName,
            command = bsonDoc {
                putString("count", usersCollection)
                putDocument("query", bsonDoc {})
            }
        ).getInt("n", -1)
        assertEquals("Existing user count must remain unaffected", initialCount, finalCount)
    }
}
