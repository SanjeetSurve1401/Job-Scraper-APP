package com.example.data.remote

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.FakeMongoCommandExecutor
import com.example.data.local.JobPulseDatabase
import com.example.data.security.CryptoSaltedHasher
import com.example.data.security.SecureVault
import com.example.domain.model.AiProvider
import com.example.domain.model.JobDomain
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.BufferUnderflowException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MongoAndBsonEdgeCaseTest {

    private lateinit var context: Context
    private lateinit var db: JobPulseDatabase
    private lateinit var vault: SecureVault

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, JobPulseDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        vault = SecureVault(context)
        vault.clearAllApiKeys()
        vault.clearUserSession()
    }

    @After
    fun tearDown() {
        db.close()
    }

    // =========================================================================
    // 1. BsonCodec Edge Cases & Truncated/Unsupported Buffer Handling
    // =========================================================================

    @Test
    fun bsonCodec_roundTripExtendedTypesUtf8DeepNestingAndNumericCoercions() {
        val oidBytes = ByteArray(12) { (it + 1).toByte() }
        val decBytes = ByteArray(16) { (0x10 + it).toByte() }
        val binBytes = byteArrayOf(0x01, 0x02, 0x7F, -0x01)

        val original = bsonDoc {
            putString("utf8", "QA Engineer • पुणे • 🚀")
            putInt("i32", 42)
            putLong("i64", 9_000_000_000L)
            putDouble("dbl", 3.75)
            putBoolean("flag", true)
            putNull("nothing")
            putRegex("rx", "^qa.*sdet$", "im")
            putBinary("bin", binBytes, subtype = 2)
            this["oid"] = BsonObjectId(oidBytes)
            this["dt"] = BsonDateTime(1_700_000_000_000L)
            this["ts"] = BsonTimestamp(0x0000000100000002L)
            this["dec"] = BsonDecimal128(decBytes)
            putDocument(
                "nested",
                bsonDoc {
                    putArray(
                        "deep",
                        listOf(
                            bsonDoc { putString("leaf", "ok") },
                            BsonNull,
                            BsonInt32(-7)
                        )
                    )
                }
            )
            putDouble("ok", 1.0)
        }

        val encoded = BsonCodec.encodeDocument(original)
        // Decode with non-zero offset prefix
        val prefixed = ByteArray(4) { 0x55 } + encoded
        val decoded = BsonCodec.decodeDocument(prefixed, offset = 4)

        assertTrue(decoded.isOk())
        assertEquals("QA Engineer • पुणे • 🚀", decoded.getString("utf8"))
        assertEquals(42L, decoded.getLong("i32"))
        assertEquals(42.0, decoded.getDouble("i32"), 0.001)
        assertEquals(9_000_000_000L, decoded.getLong("i64"))
        assertEquals(3, decoded.getInt("dbl"))
        assertEquals(1_700_000_000_000L, decoded.getLong("dt"))
        assertEquals(BsonTimestamp(0x0000000100000002L), decoded["ts"])
        assertEquals(BsonDecimal128(decBytes), decoded["dec"])
        assertEquals("0102030405060708090a0b0c", (decoded["oid"] as BsonObjectId).toHexString())
        assertEquals(BsonBinary(2, binBytes), decoded.getBinary("bin"))
        assertEquals(BsonBinary(2, binBytes).hashCode(), decoded.getBinary("bin").hashCode())
        assertEquals(BsonRegex("^qa.*sdet$", "im"), decoded["rx"])
        val deepArr = decoded.getDocument("nested")?.getArray("deep").orEmpty()
        assertEquals(3, deepArr.size)
        assertEquals("ok", (deepArr[0] as BsonDocument).getString("leaf"))
        assertEquals(BsonNull, deepArr[1])
        assertEquals(BsonInt32(-7), deepArr[2])
    }

    @Test
    fun bsonCodec_emptyDocumentTruncatedBuffersAndUnsupportedType() {
        val emptyBytes = BsonCodec.encodeDocument(bsonDoc {})
        assertEquals(5, emptyBytes.size)
        assertTrue(BsonCodec.decodeDocument(emptyBytes).entries.isEmpty())

        // Empty / truncated input throws BufferUnderflowException
        val emptyErr = runCatching { BsonCodec.decodeDocument(ByteArray(0)) }.exceptionOrNull()
        assertTrue(emptyErr is BufferUnderflowException)

        val truncatedDoc = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(24) // claims 24 bytes, only 8 exist
            .put(0x10)  // Int32
            .put('a'.code.toByte())
            .put(0x00)
            .put(0x01)  // truncated 4-byte int
            .array()
        val truncErr = runCatching { BsonCodec.decodeDocument(truncatedDoc) }.exceptionOrNull()
        assertTrue(truncErr is BufferUnderflowException)

        // Unsupported BSON type 0x42 throws IllegalArgumentException
        val badTypeDoc = ByteBuffer.allocate(9).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(9)
            .put(0x42) // unknown BSON type
            .put('k'.code.toByte())
            .put(0x00)
            .put(0x00)
            .put(0x00)
            .array()
        val badTypeErr = runCatching { BsonCodec.decodeDocument(badTypeDoc) }.exceptionOrNull()
        assertTrue(badTypeErr is IllegalArgumentException)
        assertTrue(badTypeErr!!.message.orEmpty().contains("0x42"))
    }

    // =========================================================================
    // 2. MongoWireConnection Helpers & Live Loopback Socket Tests
    // =========================================================================

    @Test
    fun mongoWireConnection_uriParsingPercentDecodeOpMsgErrorsAndScramValidation() {
        // Invalid URI scheme
        val badScheme = runCatching { MongoWireConnection.parseMongoUri("https://atlas.example.com") }.exceptionOrNull()
        assertTrue(badScheme is IllegalArgumentException)

        // Multi-host, user without password, explicit ssl=true, percent-decoding preserving '+'
        val parsed = MongoWireConnection.parseMongoUri(
            "mongodb://alice%40org:p%2Bss+word@host1:27018,host2/myDb?ssl=true&authSource=customAuth&authMechanism=SCRAM-SHA-1"
        )
        assertFalse(parsed.isSrv)
        assertEquals("alice@org", parsed.username)
        assertEquals("p+ss+word", parsed.password)
        assertEquals(listOf(HostPort("host1", 27018), HostPort("host2", 27017)), parsed.hosts)
        assertEquals("myDb", parsed.defaultDatabase)
        assertEquals("customAuth", parsed.authSource)
        assertEquals("SCRAM-SHA-1", parsed.authMechanism)
        assertTrue(parsed.useTls)

        // Invalid %ZZ stays intact
        assertEquals("a%ZZ+b", MongoWireConnection.percentDecode("a%ZZ+b"))

        // Truncated OP_MSG body & unsupported section kind
        assertTrue(runCatching { MongoWireConnection.parseOpMsgResponseBody(ByteArray(4)) }.exceptionOrNull() is IllegalStateException)
        val kind1Body = ByteArray(10).also { it[4] = 1 }
        assertTrue(runCatching { MongoWireConnection.parseOpMsgResponseBody(kind1Body) }.exceptionOrNull() is IllegalStateException)

        // SCRAM SHA-256 & SHA-1 missing/mismatched fields
        assertTrue(
            runCatching {
                MongoWireConnection.computeScramSha256ClientFinal("pw", "clientNonce", "n=u,r=clientNonce", "r=otherNonce,s=AAAA,i=4096")
            }.exceptionOrNull() is IllegalStateException
        )
        assertTrue(
            runCatching {
                MongoWireConnection.computeScramSha1ClientFinal("u", "pw", "cn", "n=u,r=cn", "r=cn123,s=AAAA")
            }.exceptionOrNull() is IllegalStateException
        )

        // Base64 round-trip across lengths 0, 1, 2, 3, 17
        for (len in listOf(0, 1, 2, 3, 17)) {
            val raw = ByteArray(len) { (it * 31).toByte() }
            val enc = MongoWireConnection.base64Encode(raw)
            assertArrayEquals(raw, MongoWireConnection.base64Decode(enc))
        }
    }

    @Test
    fun mongoWireConnection_loopbackReconnectOnSocketDropAndPrimaryStepDown() = runTest {
        val acceptedConnections = AtomicInteger(0)
        val server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort

        val serverThread = thread(start = true) {
            try {
                // Connection 1: accepts hello, then drops socket on first user command -> triggers auto-reconnect!
                server.accept().use { sock ->
                    acceptedConnections.incrementAndGet()
                    val inp = DataInputStream(BufferedInputStream(sock.getInputStream()))
                    val out = sock.getOutputStream()
                    val hello = readOpMsgFrame(inp)
                    assertEquals(1, hello.getInt("hello"))
                    writeOpMsgFrame(out, bsonDoc { putDouble("ok", 1.0); putBoolean("isWritablePrimary", true) })
                    // Read command then abruptly close socket
                    readOpMsgFrame(inp)
                }

                // Connection 2: accepts hello, returns primary step-down code 10107 on first ping
                server.accept().use { sock ->
                    acceptedConnections.incrementAndGet()
                    val inp = DataInputStream(BufferedInputStream(sock.getInputStream()))
                    val out = sock.getOutputStream()
                    readOpMsgFrame(inp) // hello
                    writeOpMsgFrame(out, bsonDoc { putDouble("ok", 1.0); putBoolean("isWritablePrimary", true) })
                    val cmd = readOpMsgFrame(inp)
                    if (cmd.getInt("ping") == 1) {
                        writeOpMsgFrame(out, bsonDoc { putDouble("ok", 1.0); putString("pong", "reconnected") })
                    }
                    // Next command gets primary step-down code 10107
                    val stepDownCmd = readOpMsgFrame(inp)
                    if (stepDownCmd.getInt("triggerStepDown") == 1) {
                        writeOpMsgFrame(out, bsonDoc { putDouble("ok", 0.0); putInt("code", 10107); putString("errmsg", "not primary") })
                    }
                }

                // Connection 3: recovery after primary step-down
                server.accept().use { sock ->
                    acceptedConnections.incrementAndGet()
                    val inp = DataInputStream(BufferedInputStream(sock.getInputStream()))
                    val out = sock.getOutputStream()
                    readOpMsgFrame(inp) // hello
                    writeOpMsgFrame(out, bsonDoc { putDouble("ok", 1.0); putBoolean("isWritablePrimary", true) })
                    readOpMsgFrame(inp) // retried triggerStepDown
                    writeOpMsgFrame(out, bsonDoc { putDouble("ok", 1.0); putString("recovered", "yes") })
                }
            } catch (_: Throwable) {
            } finally {
                runCatching { server.close() }
            }
        }

        val wire = MongoWireConnection(OkHttpClient())
        val uri = "mongodb://127.0.0.1:$port/Scraper?tls=false"

        val resp1 = wire.runCommand(uri, "Scraper", bsonDoc { putInt("ping", 1) })
        assertEquals("reconnected", resp1.getString("pong"))

        val resp2 = wire.runCommand(uri, "Scraper", bsonDoc { putInt("triggerStepDown", 1) })
        assertEquals("yes", resp2.getString("recovered"))

        serverThread.join(3_000)
        assertEquals(3, acceptedConnections.get())
    }

    @Test
    fun mongoWireConnection_placeholderPasswordThrowsMongoAuthExceptionImmediately() = runTest {
        val server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort
        val accepted = AtomicInteger(0)

        val serverThread = thread(start = true) {
            try {
                server.accept().use { sock ->
                    accepted.incrementAndGet()
                    val inp = DataInputStream(BufferedInputStream(sock.getInputStream()))
                    val out = sock.getOutputStream()
                    readOpMsgFrame(inp) // hello
                    writeOpMsgFrame(out, bsonDoc { putDouble("ok", 1.0); putBoolean("isWritablePrimary", true) })
                }
            } catch (_: Throwable) {
            } finally {
                runCatching { server.close() }
            }
        }

        val wire = MongoWireConnection(OkHttpClient())
        val err = runCatching {
            wire.runCommand("mongodb://atlasUser:<password>@127.0.0.1:$port/Scraper?tls=false", "Scraper", bsonDoc { putInt("ping", 1) })
        }.exceptionOrNull()

        serverThread.join(3_000)
        assertTrue(err is MongoAuthException)
        assertTrue(err!!.message.orEmpty().contains("placeholder"))
        // MongoAuthException must NOT trigger retry loop
        assertEquals(1, accepted.get())
    }

    // =========================================================================
    // 3. MongoAtlasSyncClient Pagination Clamping, Merge & Backup-Before-Delete Abort
    // =========================================================================

    @Test
    fun mongoAtlasSyncClient_unconfiguredUri_returnsFailure() = runTest {
        val client = MongoAtlasSyncClient(
            commandExecutor = object : MongoCommandExecutor {
                override suspend fun runCommand(uri: String, database: String, command: BsonDocument): BsonDocument =
                    error("Should not run")
            },
            configProvider = { MongoJobsConfig("", "Scraper", "job_details", "backup_jobs") }
        )
        assertFalse(client.isCloudPrimaryEnabled())
        assertTrue(client.queryJobsPage(JobCategoryFilter.ALL, "", 1).isFailure)
        assertTrue(client.upsertJob(sampleJob("k1")).isFailure)
        assertTrue(client.backupAndDeleteJob("k1").isFailure)
        assertTrue(client.backupAndClearAllJobs().isFailure)
    }

    @Test
    fun mongoAtlasSyncClient_queryJobsPage_clampsPageAndPageSizeAndUpsertMergesExisting() = runTest {
        val fake = FakeMongoCommandExecutor()
        val client = MongoAtlasSyncClient(
            commandExecutor = fake,
            configProvider = { MongoJobsConfig("mongodb+srv://u:p@cluster.test/Scraper", "Scraper", "job_details", "backup_jobs") }
        )

        // Upsert initial job, then upsert again with longer JD, second source, and extra tokens
        val first = sampleJob("dk_merge").copy(
            aboutJob = "Short JD",
            sources = listOf("LinkedIn"),
            inputTokens = 100,
            outputTokens = 40,
            costUsd = 0.01,
            createdAt = 1000L
        )
        assertTrue(client.upsertJob(first, userEmail = "User@Example.com").isSuccess)

        val second = sampleJob("dk_merge").copy(
            aboutJob = "Much longer job description with Kotlin, Appium, and CI/CD requirements",
            sources = listOf("Glassdoor"),
            matchScore = 9,
            isRecommended = true,
            cvHashAtEval = "hash_abc",
            inputTokens = 250,
            outputTokens = 60,
            costUsd = 0.02
        )
        val merged = client.upsertJob(second, userEmail = "user@example.com").getOrThrow()
        assertEquals(listOf("LinkedIn", "Glassdoor"), merged.sources)
        assertEquals(350, merged.inputTokens)
        assertEquals(100, merged.outputTokens)
        assertEquals(0.03, merged.costUsd, 0.0001)
        assertEquals(1000L, merged.createdAt)
        assertTrue(merged.aboutJob.contains("Appium"))

        // Page clamping: page=-5 -> 1, page=99 -> totalPages(1), pageSize=200 -> 50
        val pageRes = client.queryJobsPage(JobCategoryFilter.RECOMMENDED, "", page = 99, pageSize = 200, userEmail = "user@example.com").getOrThrow()
        assertEquals(1, pageRes.page)
        assertEquals(50, pageRes.pageSize)
        assertEquals(1, pageRes.totalPages)
        assertEquals(1, pageRes.counts.recommended)
        assertEquals(1, pageRes.items.size)

        val cached = client.getCachedDedupKeys(listOf("hash_abc"), userEmail = "user@example.com").getOrThrow()
        assertEquals(setOf("dk_merge"), cached)
    }

    @Test
    fun mongoAtlasSyncClient_backupFailureAbortsDelete() = runTest {
        var deleteCalled = false
        val executor = object : MongoCommandExecutor {
            override suspend fun runCommand(uri: String, database: String, command: BsonDocument): BsonDocument {
                return when {
                    command["createIndexes"] != null -> bsonDoc { putDouble("ok", 1.0) }
                    command.getString("find") == "job_details" -> bsonDoc {
                        putDouble("ok", 1.0)
                        putDocument(
                            "cursor",
                            bsonDoc {
                                putArray(
                                    "firstBatch",
                                    listOf(
                                        MongoAtlasSyncClient.jobToBson(sampleJob("dk_safe")).apply {
                                            putString("_id", "oid_safe_1")
                                        }
                                    )
                                )
                            }
                        )
                    }
                    command.getString("update") == "backup_jobs" -> bsonDoc {
                        // Simulate backup write reporting n = 0 -> must abort before delete!
                        putDouble("ok", 1.0)
                        putInt("n", 0)
                    }
                    command.getString("delete") == "job_details" -> {
                        deleteCalled = true
                        bsonDoc { putDouble("ok", 1.0); putInt("n", 1) }
                    }
                    else -> bsonDoc { putDouble("ok", 1.0) }
                }
            }
        }

        val client = MongoAtlasSyncClient(
            commandExecutor = executor,
            configProvider = { MongoJobsConfig("mongodb://127.0.0.1:27017/Scraper", "Scraper", "job_details", "backup_jobs") }
        )

        val singleRes = client.backupAndDeleteJob("dk_safe", userEmail = "u@test.com")
        assertTrue(singleRes.isFailure)
        assertTrue(singleRes.exceptionOrNull()?.message.orEmpty().contains("deletion aborted"))
        assertFalse("Delete MUST NOT run when backup fails", deleteCalled)

        val clearRes = client.backupAndClearAllJobs(userEmail = "u@test.com")
        assertTrue(clearRes.isFailure)
        assertFalse("Clear-all delete MUST NOT run when backup fails", deleteCalled)
    }

    // =========================================================================
    // 4. MongoAuthService Local-Fallback, Validation, Unverified Remote & SignOut
    // =========================================================================

    @Test
    fun mongoAuthService_localFallbackFullLifecycleAndInvalidEmailRejection() = runTest {
        val service = MongoAuthService(
            commandExecutor = object : MongoCommandExecutor {
                override suspend fun runCommand(uri: String, database: String, command: BsonDocument): BsonDocument =
                    error("Unconfigured Mongo must not invoke executor")
            },
            secureVault = vault,
            activeUserDao = db.activeUserDao(),
            configProvider = { MongoUsersConfig("", "Scraper", "user_details", "test-secret-1234567890") }
        )

        assertFalse(service.isMongoConfigured())
        assertTrue(service.syncAuthenticatedGoogleUser("uid1", "Bad", "not-an-email").isFailure)
        assertTrue(service.saveUserApiKeyConfig("  ", AiProvider.GEMINI, "m", "k").isFailure)

        val synced = service.syncAuthenticatedGoogleUser("uid-local", "Riya Shah", "Riya@Example.com").getOrThrow()
        assertEquals("riya@example.com", synced.emailId)
        assertFalse(synced.isMongoBacked)

        val saved = service.saveUserApiKeyConfig("riya@example.com", AiProvider.GEMINI, "gemini-3-flash-preview", "AIza-local-1").getOrThrow()
        assertTrue(saved.hasApiKeyHash)
        assertTrue(saved.initialApiSetupCompleted)
        assertEquals("AIza-local-1", vault.getApiKey(AiProvider.GEMINI))

        // Delete key updates local fallback & vault
        val afterDelete = service.deleteUserApiKeyConfig("riya@example.com", AiProvider.GEMINI).getOrThrow()
        assertFalse(afterDelete.hasApiKeyHash)
        assertEquals("", vault.getApiKey(AiProvider.GEMINI))

        // Observe returns active user with matching email and display name
        val observed = service.observeLocalActiveUser().first()
        assertEquals("riya@example.com", observed?.emailId)
        assertEquals("Riya Shah", observed?.userName)

        // Sign out clears both vault keys and Room active user
        service.signOut()
        assertNull(db.activeUserDao().getActiveUser())
        assertNull(vault.userSession.value)
        assertTrue(vault.configuredProviders.value.isEmpty())
    }

    @Test
    fun mongoAuthService_localFallback_preservesFirstNameAndSetupFlagAcrossKeySaveAndDelete() = runTest {
        val service = MongoAuthService(
            commandExecutor = object : MongoCommandExecutor {
                override suspend fun runCommand(uri: String, database: String, command: BsonDocument): BsonDocument =
                    error("Unconfigured Mongo must not invoke executor")
            },
            secureVault = vault,
            activeUserDao = db.activeUserDao(),
            configProvider = { MongoUsersConfig("", "Scraper", "user_details", "test-secret-1234567890") }
        )

        service.syncAuthenticatedGoogleUser("uid-local", "Riya Shah", "Riya@Example.com").getOrThrow()
        service.saveUserApiKeyConfig("riya@example.com", AiProvider.GEMINI, "gemini-3-flash-preview", "AIza-local-1").getOrThrow()
        service.deleteUserApiKeyConfig("riya@example.com", AiProvider.GEMINI).getOrThrow()

        val observed = service.observeLocalActiveUser().first()
        assertEquals("Riya", observed?.firstName)
        assertEquals("Shah", observed?.lastName)
        assertTrue(observed?.initialApiSetupCompleted == true)
    }

    @Test
    fun mongoAuthService_unverifiedRemoteUserClearsLocalSessionAndDuplicateKeyFallsBack() = runTest {
        val fake = FakeMongoCommandExecutor()
        val config = MongoUsersConfig("mongodb+srv://u:p@cluster.test/Scraper", "Scraper", "user_details", "sec-test-32-chars")
        val service = MongoAuthService(fake, vault, db.activeUserDao()) { config }

        // Seed unverified user directly in fake Mongo + verified local session
        fake.seedDocument(
            "user_details",
            bsonDoc {
                putString("_id", "u_unverified")
                putString("email_id", "revoked@example.com")
                putString("user_name", "Revoked User")
                putBoolean("is_verified", false)
            }
        )
        vault.saveUserSession(
            com.example.domain.model.UserAccount(
                id = "u_unverified",
                userName = "Revoked User",
                emailId = "revoked@example.com",
                isVerified = true
            )
        )

        val checked = service.checkExistingUserSession()
        assertNull("Unverified remote user should clear local session", checked)
        assertNull(db.activeUserDao().getActiveUser())
        assertNull(vault.userSession.value)

        // Duplicate key (11000) during concurrent Google user insert gracefully falls back to existing doc
        var findCalls = 0
        val dupExecutor = object : MongoCommandExecutor {
            override suspend fun runCommand(uri: String, database: String, command: BsonDocument): BsonDocument {
                return when {
                    command["createIndexes"] != null -> bsonDoc { putDouble("ok", 1.0) }
                    command["find"] != null -> {
                        findCalls++
                        val batch = if (findCalls == 1) {
                            emptyList() // first lookup sees nothing (race condition)
                        } else {
                            listOf(
                                bsonDoc {
                                    putString("_id", "race_uid")
                                    putString("email_id", "race@example.com")
                                    putString("user_name", "Race User")
                                    putBoolean("is_verified", true)
                                }
                            )
                        }
                        bsonDoc {
                            putDouble("ok", 1.0)
                            putDocument("cursor", bsonDoc { putArray("firstBatch", batch) })
                        }
                    }
                    command["insert"] != null -> throw MongoWriteException(11000, "E11000 duplicate key error")
                    else -> bsonDoc { putDouble("ok", 1.0) }
                }
            }
        }
        val dupService = MongoAuthService(dupExecutor, vault, db.activeUserDao()) { config }
        val raceUser = dupService.syncAuthenticatedGoogleUser("fb_race", "Race User", "race@example.com").getOrThrow()
        assertEquals("race@example.com", raceUser.emailId)
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private fun sampleJob(dedupKey: String) = JobDomain(
        dedupKey = dedupKey,
        title = "QA Engineer",
        company = "Acme",
        location = "Pune",
        aboutJob = "Automation"
    )

    private fun readOpMsgFrame(inp: DataInputStream): BsonDocument {
        val header = ByteArray(16)
        inp.readFully(header)
        val totalLen = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN).int
        val body = ByteArray(totalLen - 16)
        inp.readFully(body)
        return MongoWireConnection.parseOpMsgResponseBody(body)
    }

    private fun writeOpMsgFrame(out: java.io.OutputStream, doc: BsonDocument) {
        out.write(MongoWireConnection.buildOpMsgFrame(1, doc))
        out.flush()
    }
}
