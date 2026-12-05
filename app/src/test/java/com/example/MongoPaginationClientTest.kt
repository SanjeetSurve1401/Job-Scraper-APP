package com.example

import com.example.data.remote.BsonArray
import com.example.data.remote.BsonBinary
import com.example.data.remote.BsonCodec
import com.example.data.remote.BsonDocument
import com.example.data.remote.BsonObjectId
import com.example.data.remote.BsonRegex
import com.example.data.remote.BsonString
import com.example.data.remote.JobCategoryFilter
import com.example.data.remote.MongoAtlasSyncClient
import com.example.data.remote.MongoWireConnection
import com.example.data.remote.bsonDoc
import com.example.domain.model.JobDomain
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MongoPaginationClientTest {

    @Test
    fun bsonCodec_roundTripsAllSupportedTypes() {
        val sampleBytes = byteArrayOf(1, 2, 3, 4, 5)
        val oidBytes = ByteArray(12) { (it + 1).toByte() }
        val doc = bsonDoc {
            putString("title", "Senior QA Engineer")
            putInt("matchScore", 8)
            putLong("updatedAt", 1_765_000_123_456L)
            putDouble("costUsd", 0.0042)
            putBoolean("isRecommended", true)
            putNull("atsScore")
            putBinary("payload", sampleBytes)
            putRegex("search", "qa\\+automation", "i")
            putArray("sources", listOf(BsonString("LinkedIn"), BsonString("Glassdoor")))
            putDocument("nested", bsonDoc { putString("city", "Mumbai") })
            this["_id"] = BsonObjectId(oidBytes)
        }

        val encoded = BsonCodec.encodeDocument(doc)
        val decoded = BsonCodec.decodeDocument(encoded)

        assertEquals("Senior QA Engineer", decoded.getString("title"))
        assertEquals(8, decoded.getInt("matchScore"))
        assertEquals(1_765_000_123_456L, decoded.getLong("updatedAt"))
        assertEquals(0.0042, decoded.getDouble("costUsd"), 1e-9)
        assertTrue(decoded.getBoolean("isRecommended"))
        assertNull(decoded.getIntOrNull("atsScore"))
        assertArrayEquals(sampleBytes, decoded.getBinary("payload")?.data)
        assertEquals(BsonRegex("qa\\+automation", "i"), decoded["search"])
        assertEquals(listOf(BsonString("LinkedIn"), BsonString("Glassdoor")), decoded.getArray("sources"))
        assertEquals("Mumbai", decoded.getDocument("nested")?.getString("city"))
        assertEquals(BsonObjectId(oidBytes), decoded["_id"])
    }

    @Test
    fun opMsgFrame_encodesAndDecodesCommandDocument() {
        val cmd = bsonDoc {
            putInt("hello", 1)
            putString("\$db", "admin")
        }
        val frame = MongoWireConnection.buildOpMsgFrame(requestId = 42, commandDoc = cmd)
        val body = frame.copyOfRange(16, frame.size)
        val parsed = MongoWireConnection.parseOpMsgResponseBody(body)

        assertEquals(1, parsed.getInt("hello"))
        assertEquals("admin", parsed.getString("\$db"))
    }

    @Test
    fun scramSha256_matchesRfc7677TestVector() {
        val step = MongoWireConnection.computeScramSha256ClientFinal(
            password = "pencil",
            clientNonce = "rOprNGfwEbeRWgbNEkqO",
            clientFirstBare = "n=user,r=rOprNGfwEbeRWgbNEkqO",
            serverFirstMessage = "r=rOprNGfwEbeRWgbNEkqO%hvYDpWUa2RaTCAfuxFIlj)hNlF\$k0,s=W22ZaJ0SNY7soEsUEjb6gQ==,i=4096"
        )

        assertEquals(
            "c=biws,r=rOprNGfwEbeRWgbNEkqO%hvYDpWUa2RaTCAfuxFIlj)hNlF\$k0,p=dHzbZapWIk4jUhN+Ute9ytag9zjfMHgsqmmiz7AndVQ=",
            step.clientFinalMessage
        )
        assertEquals(
            "6rriTRBi23WpRR/wtup+mMhUZUn/dB5nLTJRsjl95G4=",
            MongoWireConnection.base64Encode(step.expectedServerSignature)
        )
    }

    @Test
    fun parseMongoUri_parsesSrvClusterAndEncodedCredentials() {
        val parsed = MongoWireConnection.parseMongoUri(
            "\"mongodb+srv://alice%40org:p%40ss+123%23@cluster0.example.mongodb.net/Scraper?authSource=admin&authMechanism=SCRAM-SHA-1\""
        )

        assertTrue(parsed.isSrv)
        assertTrue(parsed.useTls)
        assertEquals("alice@org", parsed.username)
        assertEquals("p@ss+123#", parsed.password)
        assertEquals("cluster0.example.mongodb.net", parsed.hosts.first().host)
        assertEquals("Scraper", parsed.defaultDatabase)
        assertEquals("admin", parsed.authSource)
        assertEquals("SCRAM-SHA-1", parsed.authMechanism)

        val sha1Step = MongoWireConnection.computeScramSha1ClientFinal(
            username = "user",
            password = "pencil",
            clientNonce = "fyko+d2lbbFgONRv9qkxdawL",
            clientFirstBare = "n=user,r=fyko+d2lbbFgONRv9qkxdawL",
            serverFirstMessage = "r=fyko+d2lbbFgONRv9qkxdawL3rfcNHYJY1ZVvWVs7j,s=QSXCR+Q6sek8bf92,i=4096"
        )
        assertTrue(sha1Step.clientFinalMessage.startsWith("c=biws,r=fyko+d2lbbFgONRv9qkxdawL3rfcNHYJY1ZVvWVs7j,p="))
        assertEquals(20, sha1Step.expectedServerSignature.size)
    }

    @Test
    fun categoryAndSearchFilters_escapeRegexAndBuildExpectedBson() {
        val recFilter = MongoAtlasSyncClient.buildCategoryFilter(JobCategoryFilter.RECOMMENDED)
        assertTrue(recFilter.getBoolean("isRecommended"))

        val searchFilter = MongoAtlasSyncClient.buildSearchFilter("C++ / QA (Lead)?")!!
        val orList = (searchFilter["\$or"] as BsonArray).items
        assertEquals(6, orList.size)
        val firstRegex = (orList.first() as BsonDocument)["title"] as BsonRegex
        assertEquals("C\\+\\+ / QA \\(Lead\\)\\?", firstRegex.pattern)
        assertEquals("i", firstRegex.options)

        val combined = MongoAtlasSyncClient.combineFilters(recFilter, searchFilter)
        assertEquals(2, combined.getArray("\$and").size)
    }

    @Test
    fun jobBsonRoundTrip_preservesAllFieldsAndNullScores() {
        val original = JobDomain(
            dedupKey = "dedup_001",
            title = "Automation QA Lead",
            company = "Acme Tech",
            location = "Mumbai, India",
            sources = listOf("LinkedIn", "Glassdoor"),
            matchScore = 8,
            matchExplanation = "Strong Playwright + Java overlap",
            isRecommended = true,
            atsScore = null,
            tailoredDirPath = null
        )

        val encoded = BsonCodec.encodeDocument(MongoAtlasSyncClient.jobToBson(original))
        val restored = MongoAtlasSyncClient.bsonToJob(BsonCodec.decodeDocument(encoded))

        assertEquals(original.dedupKey, restored.dedupKey)
        assertEquals(original.title, restored.title)
        assertEquals(original.company, restored.company)
        assertEquals(original.location, restored.location)
        assertEquals(original.sources, restored.sources)
        assertEquals(8, restored.matchScore)
        assertTrue(restored.isRecommended)
        assertNull(restored.atsScore)
        assertNull(restored.tailoredDirPath)
    }
}
