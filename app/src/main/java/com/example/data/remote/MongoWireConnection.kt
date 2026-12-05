package com.example.data.remote

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

data class ParsedMongoUri(
    val isSrv: Boolean,
    val username: String,
    val password: String,
    val hosts: List<HostPort>,
    val defaultDatabase: String,
    val authSource: String,
    val authMechanism: String?,
    val useTls: Boolean
)

data class HostPort(val host: String, val port: Int = 27017)

class MongoAuthException(message: String) : IllegalStateException(message)

class MongoWriteException(
    val code: Int,
    override val message: String
) : IllegalStateException(message)

interface MongoCommandExecutor {
    suspend fun runCommand(uri: String, database: String, command: BsonDocument): BsonDocument
}

/**
 * Pure-Kotlin native Android MongoDB Wire Protocol (OP_MSG, opcode 2013) client with:
 * - DNS-over-HTTPS SRV/TXT resolution for `mongodb+srv://` (zero `javax.naming` dependency)
 * - TLS + SNI hostname verification
 * - Automatic Atlas replica-set primary discovery (`hello` + `saslSupportedMechs`)
 * - Full RFC 7677 SCRAM-SHA-256 and RFC 5802 SCRAM-SHA-1 authentication (pure HMAC PBKDF2 for API 24+)
 * - RFC 3986 URI percent-decoding (preserves `+` in passwords)
 * - Thread-safe connection pooling with automatic reconnect on socket drop or primary step-down
 */
class MongoWireConnection(
    private val okHttpClient: OkHttpClient
) : MongoCommandExecutor {
    private val mutex = Mutex()
    private val requestIdGen = AtomicInteger(1)

    @Volatile
    private var activeUri: String = ""
    private var resolvedHosts: List<HostPort> = emptyList()
    private var resolvedAuthSource: String = "admin"
    private var socket: Socket? = null
    private var input: DataInputStream? = null
    private var output: OutputStream? = null
    private var currentPrimary: HostPort? = null

    override suspend fun runCommand(uri: String, database: String, command: BsonDocument): BsonDocument =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                var lastError: Throwable? = null
                repeat(2) { attempt ->
                    try {
                        ensureConnectedLocked(uri)
                        val cmdWithDb = BsonDocument(LinkedHashMap(command.entries)).apply {
                            putString("\$db", database)
                        }
                        val resp = sendOpMsgLocked(cmdWithDb)
                        if (!resp.isOk()) {
                            val code = resp.getInt("code", -1)
                            val errMsg = resp.getString("errmsg", "MongoDB command failed (code $code)")
                            // Retry once on primary step-down / failover error codes
                            if (attempt == 0 && code in PRIMARY_RETRY_CODES) {
                                closeQuietlyLocked()
                                lastError = IllegalStateException(errMsg)
                                return@repeat
                            }
                            throw IllegalStateException(errMsg)
                        }
                        checkWriteErrors(resp)
                        return@withLock resp
                    } catch (authErr: MongoAuthException) {
                        closeQuietlyLocked()
                        throw authErr
                    } catch (writeErr: MongoWriteException) {
                        throw writeErr
                    } catch (t: Throwable) {
                        lastError = t
                        closeQuietlyLocked()
                        if (attempt == 1) throw t
                    }
                }
                throw lastError ?: IllegalStateException("MongoDB connection failed")
            }
        }

    private fun ensureConnectedLocked(uri: String) {
        if (socket != null && socket?.isClosed == false && socket?.isConnected == true && activeUri == uri) {
            return
        }
        closeQuietlyLocked()

        val parsed = parseMongoUri(uri)
        val hostsToTry = mutableListOf<HostPort>()
        var authSource = parsed.authSource

        if (parsed.isSrv) {
            if (activeUri != uri || resolvedHosts.isEmpty()) {
                val srvHost = parsed.hosts.first().host
                val srvHosts = resolveSrvRecordsOverHttps(srvHost)
                val txtParams = resolveTxtOptionsOverHttps(srvHost)
                if (txtParams["authSource"]?.isNotBlank() == true && parsed.authSource == "admin") {
                    authSource = txtParams["authSource"]!!
                }
                resolvedHosts = srvHosts
                resolvedAuthSource = authSource
                activeUri = uri
            }
            currentPrimary?.let { hostsToTry.add(it) }
            resolvedHosts.forEach { if (it !in hostsToTry) hostsToTry.add(it) }
            authSource = resolvedAuthSource
        } else {
            currentPrimary?.let { hostsToTry.add(it) }
            parsed.hosts.forEach { if (it !in hostsToTry) hostsToTry.add(it) }
            resolvedHosts = parsed.hosts
            resolvedAuthSource = authSource
            activeUri = uri
        }

        if (hostsToTry.isEmpty()) {
            throw IllegalStateException("Could not resolve any MongoDB hosts from URI.")
        }

        var connectedPrimary: HostPort? = null
        var discoveredPrimaryHint: HostPort? = null
        var supportedMechs: List<String> = emptyList()
        var lastConnError: Throwable? = null

        val helloCommand = bsonDoc {
            putInt("hello", 1)
            if (parsed.username.isNotBlank()) {
                putString("saslSupportedMechs", "$authSource.${parsed.username}")
            }
            putString("\$db", "admin")
        }

        for (candidate in hostsToTry) {
            try {
                openSocketLocked(candidate, parsed.useTls)
                val helloResp = sendOpMsgLocked(helloCommand)
                val isPrimary = helloResp.getBoolean("isWritablePrimary", false) ||
                    helloResp.getBoolean("ismaster", false)
                if (isPrimary) {
                    connectedPrimary = candidate
                    supportedMechs = helloResp.getArray("saslSupportedMechs")
                        .mapNotNull { (it as? BsonString)?.value }
                    break
                } else {
                    val primaryStr = helloResp.getString("primary")
                    closeQuietlyLocked()
                    if (primaryStr.isNotBlank()) {
                        discoveredPrimaryHint = parseHostPort(primaryStr)
                        break
                    }
                }
            } catch (t: Throwable) {
                lastConnError = t
                closeQuietlyLocked()
            }
        }

        if (connectedPrimary == null && discoveredPrimaryHint != null) {
            openSocketLocked(discoveredPrimaryHint, parsed.useTls)
            val helloResp = sendOpMsgLocked(helloCommand)
            if (!helloResp.isOk()) {
                closeQuietlyLocked()
                throw IllegalStateException("Primary handshake failed: ${helloResp.getString("errmsg")}")
            }
            supportedMechs = helloResp.getArray("saslSupportedMechs")
                .mapNotNull { (it as? BsonString)?.value }
            connectedPrimary = discoveredPrimaryHint
        }

        if (connectedPrimary == null || socket == null) {
            throw IllegalStateException(
                "Unable to connect to MongoDB Atlas primary (${lastConnError?.message ?: "check Atlas Network Access 0.0.0.0/0"})."
            )
        }

        currentPrimary = connectedPrimary

        if (parsed.username.isNotBlank()) {
            val chosenMech = selectAuthMechanism(parsed.authMechanism, supportedMechs)
            authenticateScramLocked(
                username = parsed.username,
                password = parsed.password,
                authSource = authSource,
                mechanism = chosenMech
            )
        }
    }

    private fun selectAuthMechanism(explicitMech: String?, serverMechs: List<String>): String {
        if (!explicitMech.isNullOrBlank()) return explicitMech.uppercase()
        if (serverMechs.any { it.equals("SCRAM-SHA-256", ignoreCase = true) }) return "SCRAM-SHA-256"
        if (serverMechs.any { it.equals("SCRAM-SHA-1", ignoreCase = true) }) return "SCRAM-SHA-1"
        return "SCRAM-SHA-256"
    }

    private fun openSocketLocked(target: HostPort, useTls: Boolean) {
        val rawSocket = Socket()
        rawSocket.connect(InetSocketAddress(target.host, target.port), CONNECT_TIMEOUT_MS)
        rawSocket.soTimeout = READ_TIMEOUT_MS
        rawSocket.tcpNoDelay = true

        val finalSocket: Socket = if (useTls) {
            val sslFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
            val ssl = sslFactory.createSocket(rawSocket, target.host, target.port, true) as SSLSocket
            val params = ssl.sslParameters
            params.serverNames = listOf(SNIHostName(target.host))
            params.endpointIdentificationAlgorithm = "HTTPS"
            ssl.sslParameters = params
            ssl.startHandshake()
            ssl
        } else {
            rawSocket
        }

        socket = finalSocket
        input = DataInputStream(BufferedInputStream(finalSocket.getInputStream(), 16 * 1024))
        output = finalSocket.getOutputStream()
    }

    private fun sendOpMsgLocked(commandDoc: BsonDocument): BsonDocument {
        val out = output ?: throw IllegalStateException("MongoDB socket output stream is closed")
        val inp = input ?: throw IllegalStateException("MongoDB socket input stream is closed")

        val frame = buildOpMsgFrame(requestIdGen.getAndIncrement(), commandDoc)
        out.write(frame)
        out.flush()

        val headerBytes = ByteArray(16)
        inp.readFully(headerBytes)
        val hdr = ByteBuffer.wrap(headerBytes).order(ByteOrder.LITTLE_ENDIAN)
        val totalLen = hdr.int
        hdr.int // requestID
        hdr.int // responseTo
        val opCode = hdr.int
        if (opCode != OP_MSG) {
            throw IllegalStateException("Unexpected MongoDB wire opcode: $opCode")
        }
        if (totalLen < 21 || totalLen > 48 * 1024 * 1024) {
            throw IllegalStateException("Invalid MongoDB OP_MSG frame size: $totalLen")
        }

        val bodyBytes = ByteArray(totalLen - 16)
        inp.readFully(bodyBytes)
        return parseOpMsgResponseBody(bodyBytes)
    }

    private fun authenticateScramLocked(
        username: String,
        password: String,
        authSource: String,
        mechanism: String
    ) {
        if (password.startsWith("<") && password.endsWith(">")) {
            throw MongoAuthException(
                "MongoDB password is still a placeholder ($password). Replace it with your real Atlas Database Access password in AI Studio Secrets."
            )
        }

        val nonceBytes = ByteArray(24)
        SecureRandom().nextBytes(nonceBytes)
        val clientNonce = base64Encode(nonceBytes)

        val escapedUser = username.replace("=", "=3D").replace(",", "=2C")
        val clientFirstBare = "n=$escapedUser,r=$clientNonce"
        val clientFirstMsg = "n,,$clientFirstBare"

        val startResp = sendOpMsgLocked(
            bsonDoc {
                putInt("saslStart", 1)
                putString("mechanism", mechanism)
                putBinary("payload", clientFirstMsg.toByteArray(StandardCharsets.UTF_8))
                putInt("autoAuthorize", 1)
                putDocument("options", bsonDoc { putBoolean("skipEmptyExchange", true) })
                putString("\$db", authSource)
            }
        )
        if (!startResp.isOk()) {
            throw MongoAuthException(
                "MongoDB auth start failed: ${startResp.getString("errmsg")}. Check your Atlas username, password, and authSource in Secrets."
            )
        }

        val conversationId = startResp.getInt("conversationId")
        val serverFirstBytes = startResp.getBinary("payload")?.data
            ?: throw MongoAuthException("MongoDB SCRAM serverFirst payload missing")
        val serverFirstMsg = String(serverFirstBytes, StandardCharsets.UTF_8)

        val step = if (mechanism.equals("SCRAM-SHA-1", ignoreCase = true)) {
            computeScramSha1ClientFinal(
                username = username,
                password = password,
                clientNonce = clientNonce,
                clientFirstBare = clientFirstBare,
                serverFirstMessage = serverFirstMsg
            )
        } else {
            computeScramSha256ClientFinal(
                password = password,
                clientNonce = clientNonce,
                clientFirstBare = clientFirstBare,
                serverFirstMessage = serverFirstMsg
            )
        }

        val continueResp = sendOpMsgLocked(
            bsonDoc {
                putInt("saslContinue", 1)
                putInt("conversationId", conversationId)
                putBinary("payload", step.clientFinalMessage.toByteArray(StandardCharsets.UTF_8))
                putString("\$db", authSource)
            }
        )
        if (!continueResp.isOk()) {
            val serverErr = continueResp.getString("errmsg", "authentication failed")
            throw MongoAuthException(
                "MongoDB authentication failed: $serverErr. Verify the database user '$username' and password in MongoDB Atlas → Database Access (and URL-encode special characters like @ : / ? # in MONGODB_URI)."
            )
        }

        val serverFinalBytes = continueResp.getBinary("payload")?.data
            ?: throw MongoAuthException("MongoDB SCRAM serverFinal payload missing")
        val serverFinalMsg = String(serverFinalBytes, StandardCharsets.UTF_8)
        val serverSigMap = parseScramAttributes(serverFinalMsg)
        val serverV = serverSigMap["v"]
            ?: throw MongoAuthException("MongoDB SCRAM server verification signature missing")
        val serverSigBytes = base64Decode(serverV)
        if (!MessageDigest.isEqual(serverSigBytes, step.expectedServerSignature)) {
            throw MongoAuthException("MongoDB SCRAM server signature verification failed")
        }

        if (!continueResp.getBoolean("done", false)) {
            val finalResp = sendOpMsgLocked(
                bsonDoc {
                    putInt("saslContinue", 1)
                    putInt("conversationId", conversationId)
                    putBinary("payload", ByteArray(0))
                    putString("\$db", authSource)
                }
            )
            if (!finalResp.isOk()) {
                throw MongoAuthException("MongoDB SCRAM finalization failed: ${finalResp.getString("errmsg")}")
            }
        }
    }

    private fun resolveSrvRecordsOverHttps(srvHost: String): List<HostPort> {
        val lookupName = "_mongodb._tcp.$srvHost"
        val answers = queryDnsOverHttps(lookupName, "SRV")
        val hosts = answers.mapNotNull { data ->
            // SRV format: "<priority> <weight> <port> <target.>"
            val parts = data.trim().split(Regex("\\s+"))
            if (parts.size >= 4) {
                val port = parts[2].toIntOrNull() ?: 27017
                val target = parts[3].trimEnd('.')
                if (target.isNotBlank()) HostPort(target, port) else null
            } else {
                null
            }
        }
        if (hosts.isEmpty()) {
            throw IllegalStateException("DNS SRV lookup returned no MongoDB hosts for $srvHost")
        }
        return hosts
    }

    private fun resolveTxtOptionsOverHttps(srvHost: String): Map<String, String> {
        val answers = runCatching { queryDnsOverHttps(srvHost, "TXT") }.getOrDefault(emptyList())
        val map = mutableMapOf<String, String>()
        answers.forEach { raw ->
            val unquoted = raw.replace("\"", "").replace(" ", "")
            unquoted.split("&").forEach { pair ->
                val idx = pair.indexOf('=')
                if (idx > 0) {
                    map[pair.substring(0, idx)] = pair.substring(idx + 1)
                }
            }
        }
        return map
    }

    private fun queryDnsOverHttps(name: String, type: String): List<String> {
        val urls = listOf(
            "https://dns.google/resolve?name=$name&type=$type",
            "https://cloudflare-dns.com/dns-query?name=$name&type=$type"
        )
        var lastErr: Throwable? = null
        for (url in urls) {
            try {
                val req = Request.Builder()
                    .url(url)
                    .header("Accept", "application/dns-json")
                    .get()
                    .build()
                okHttpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) throw IllegalStateException("DoH HTTP ${resp.code}")
                    val json = JSONObject(resp.body?.string().orEmpty())
                    val arr = json.optJSONArray("Answer") ?: return emptyList()
                    val expectedType = if (type == "SRV") 33 else 16
                    return buildList {
                        for (i in 0 until arr.length()) {
                            val item = arr.optJSONObject(i) ?: continue
                            if (item.optInt("type", -1) == expectedType) {
                                val data = item.optString("data").trim()
                                if (data.isNotBlank()) add(data)
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                lastErr = t
            }
        }
        throw IllegalStateException("DNS lookup failed for $name ($type): ${lastErr?.message}")
    }

    private fun closeQuietlyLocked() {
        runCatching { input?.close() }
        runCatching { output?.close() }
        runCatching { socket?.close() }
        input = null
        output = null
        socket = null
    }

    data class ScramClientFinalStep(
        val clientFinalMessage: String,
        val expectedServerSignature: ByteArray
    )

    companion object {
        const val OP_MSG = 2013
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val READ_TIMEOUT_MS = 20_000
        private val PRIMARY_RETRY_CODES = setOf(10107, 13435, 13436, 11600, 11602, 189, 91)

        /**
         * Inspects a MongoDB OP_MSG command reply for `writeErrors` or `writeConcernError`.
         * MongoDB write commands (`insert`, `update`, `delete`) return `ok: 1.0` even when
         * individual document writes fail (e.g., duplicate key code 11000 or schema validation).
         */
        fun checkWriteErrors(resp: BsonDocument) {
            val writeErrors = resp.getArray("writeErrors")
            if (writeErrors.isNotEmpty()) {
                val firstErr = writeErrors.firstOrNull() as? BsonDocument
                val code = firstErr?.getInt("code", -1) ?: -1
                val errmsg = firstErr?.getString("errmsg", "MongoDB write error (code $code)")
                    ?: "MongoDB write error"
                throw MongoWriteException(code = code, message = errmsg)
            }
            val wcError = resp.getDocument("writeConcernError")
            if (wcError != null) {
                val code = wcError.getInt("code", -1)
                val errmsg = wcError.getString("errmsg", "MongoDB write concern error (code $code)")
                throw MongoWriteException(code = code, message = errmsg)
            }
        }

        fun buildOpMsgFrame(requestId: Int, commandDoc: BsonDocument): ByteArray {
            val docBytes = BsonCodec.encodeDocument(commandDoc)
            val totalLen = 16 + 4 + 1 + docBytes.size
            val buf = ByteBuffer.allocate(totalLen).order(ByteOrder.LITTLE_ENDIAN)
            buf.putInt(totalLen)
            buf.putInt(requestId)
            buf.putInt(0) // responseTo
            buf.putInt(OP_MSG)
            buf.putInt(0) // flagBits
            buf.put(0x00) // section kind 0 (body)
            buf.put(docBytes)
            return buf.array()
        }

        fun parseOpMsgResponseBody(bodyBytes: ByteArray): BsonDocument {
            if (bodyBytes.size < 9) {
                throw IllegalStateException("Truncated OP_MSG response body")
            }
            // Skip 4-byte flagBits; byte 4 is section kind
            val kind = bodyBytes[4].toInt()
            if (kind != 0) {
                throw IllegalStateException("Unsupported OP_MSG section kind: $kind")
            }
            return BsonCodec.decodeDocument(bodyBytes, offset = 5)
        }

        /**
         * RFC 3986 percent-decoding: decodes valid `%XX` UTF-8 sequences while preserving
         * literal `+` characters (unlike `URLDecoder.decode`, which corrupts `+` into spaces).
         */
        fun percentDecode(input: String): String {
            if (!input.contains('%')) return input
            val out = ByteArrayOutputStream(input.length)
            var i = 0
            while (i < input.length) {
                val c = input[i]
                if (c == '%' && i + 2 < input.length) {
                    val hi = Character.digit(input[i + 1], 16)
                    val lo = Character.digit(input[i + 2], 16)
                    if (hi >= 0 && lo >= 0) {
                        out.write((hi shl 4) or lo)
                        i += 3
                        continue
                    }
                }
                val utf8 = c.toString().toByteArray(StandardCharsets.UTF_8)
                out.write(utf8)
                i++
            }
            return String(out.toByteArray(), StandardCharsets.UTF_8)
        }

        fun parseMongoUri(rawUri: String): ParsedMongoUri {
            val trimmed = rawUri.trim().removeSurrounding("\"").removeSurrounding("'").trim()
            val isSrv = when {
                trimmed.startsWith("mongodb+srv://", ignoreCase = true) -> true
                trimmed.startsWith("mongodb://", ignoreCase = true) -> false
                else -> throw IllegalArgumentException("MONGODB_URI must start with mongodb+srv:// or mongodb://")
            }
            val remainder = trimmed.substringAfter("://")
            val queryIdx = remainder.indexOf('?')
            val beforeQuery = if (queryIdx >= 0) remainder.substring(0, queryIdx) else remainder
            val queryString = if (queryIdx >= 0) remainder.substring(queryIdx + 1) else ""

            val queryParams = mutableMapOf<String, String>()
            if (queryString.isNotBlank()) {
                queryString.split("&").forEach { kv ->
                    val eq = kv.indexOf('=')
                    if (eq > 0) {
                        val k = percentDecode(kv.substring(0, eq))
                        val v = percentDecode(kv.substring(eq + 1))
                        queryParams[k] = v
                    }
                }
            }

            val atIdx = beforeQuery.lastIndexOf('@')
            val userInfo = if (atIdx >= 0) beforeQuery.substring(0, atIdx) else ""
            val hostAndPath = if (atIdx >= 0) beforeQuery.substring(atIdx + 1) else beforeQuery

            val (username, password) = if (userInfo.isNotBlank()) {
                val colonIdx = userInfo.indexOf(':')
                if (colonIdx >= 0) {
                    percentDecode(userInfo.substring(0, colonIdx)) to
                        percentDecode(userInfo.substring(colonIdx + 1))
                } else {
                    percentDecode(userInfo) to ""
                }
            } else {
                "" to ""
            }

            val slashIdx = hostAndPath.indexOf('/')
            val hostPart = if (slashIdx >= 0) hostAndPath.substring(0, slashIdx) else hostAndPath
            val defaultDb = if (slashIdx >= 0) hostAndPath.substring(slashIdx + 1).trim('/') else ""

            val hosts = hostPart.split(",")
                .map { it.trim() }
                .filter { it.isNotBlank() }
                .map { parseHostPort(it) }

            val authSource = queryParams["authSource"]?.takeIf { it.isNotBlank() } ?: "admin"
            val authMechanism = queryParams["authMechanism"]?.takeIf { it.isNotBlank() }
            val tlsParam = queryParams["tls"] ?: queryParams["ssl"]
            val useTls = when (tlsParam?.lowercase()) {
                "true" -> true
                "false" -> false
                else -> isSrv
            }

            return ParsedMongoUri(
                isSrv = isSrv,
                username = username,
                password = password,
                hosts = hosts,
                defaultDatabase = defaultDb,
                authSource = authSource,
                authMechanism = authMechanism,
                useTls = useTls
            )
        }

        private fun parseHostPort(spec: String): HostPort {
            val trimmed = spec.trim()
            val idx = trimmed.lastIndexOf(':')
            return if (idx > 0 && idx < trimmed.lastIndex) {
                HostPort(trimmed.substring(0, idx), trimmed.substring(idx + 1).toIntOrNull() ?: 27017)
            } else {
                HostPort(trimmed, 27017)
            }
        }

        fun computeScramSha256ClientFinal(
            password: String,
            clientNonce: String,
            clientFirstBare: String,
            serverFirstMessage: String
        ): ScramClientFinalStep {
            val attrs = parseScramAttributes(serverFirstMessage)
            val serverNonce = attrs["r"]
                ?: throw IllegalStateException("SCRAM serverFirst missing nonce (r)")
            if (!serverNonce.startsWith(clientNonce)) {
                throw IllegalStateException("SCRAM server nonce does not match client nonce")
            }
            val saltB64 = attrs["s"]
                ?: throw IllegalStateException("SCRAM serverFirst missing salt (s)")
            val iterations = attrs["i"]?.toIntOrNull()
                ?: throw IllegalStateException("SCRAM serverFirst missing iteration count (i)")

            val salt = base64Decode(saltB64)
            val saltedPassword = pbkdf2Hmac(
                algorithm = "HmacSHA256",
                hashLen = 32,
                password = password.toByteArray(StandardCharsets.UTF_8),
                salt = salt,
                iterations = iterations,
                keyLengthBytes = 32
            )
            val clientKey = hmac("HmacSHA256", saltedPassword, "Client Key".toByteArray(StandardCharsets.UTF_8))
            val storedKey = digest("SHA-256", clientKey)
            val clientFinalWithoutProof = "c=biws,r=$serverNonce"
            val authMessage = "$clientFirstBare,$serverFirstMessage,$clientFinalWithoutProof"
            val authMsgBytes = authMessage.toByteArray(StandardCharsets.UTF_8)

            val clientSignature = hmac("HmacSHA256", storedKey, authMsgBytes)
            val clientProof = ByteArray(clientKey.size) { i ->
                (clientKey[i].toInt() xor clientSignature[i].toInt()).toByte()
            }
            val serverKey = hmac("HmacSHA256", saltedPassword, "Server Key".toByteArray(StandardCharsets.UTF_8))
            val expectedServerSignature = hmac("HmacSHA256", serverKey, authMsgBytes)

            val clientFinalMessage = "$clientFinalWithoutProof,p=${base64Encode(clientProof)}"
            return ScramClientFinalStep(
                clientFinalMessage = clientFinalMessage,
                expectedServerSignature = expectedServerSignature
            )
        }

        fun computeScramSha1ClientFinal(
            username: String,
            password: String,
            clientNonce: String,
            clientFirstBare: String,
            serverFirstMessage: String
        ): ScramClientFinalStep {
            val attrs = parseScramAttributes(serverFirstMessage)
            val serverNonce = attrs["r"]
                ?: throw IllegalStateException("SCRAM serverFirst missing nonce (r)")
            if (!serverNonce.startsWith(clientNonce)) {
                throw IllegalStateException("SCRAM server nonce does not match client nonce")
            }
            val saltB64 = attrs["s"]
                ?: throw IllegalStateException("SCRAM serverFirst missing salt (s)")
            val iterations = attrs["i"]?.toIntOrNull()
                ?: throw IllegalStateException("SCRAM serverFirst missing iteration count (i)")

            val mongoDigest = md5Hex("$username:mongo:$password")
            val salt = base64Decode(saltB64)
            val saltedPassword = pbkdf2Hmac(
                algorithm = "HmacSHA1",
                hashLen = 20,
                password = mongoDigest.toByteArray(StandardCharsets.UTF_8),
                salt = salt,
                iterations = iterations,
                keyLengthBytes = 20
            )
            val clientKey = hmac("HmacSHA1", saltedPassword, "Client Key".toByteArray(StandardCharsets.UTF_8))
            val storedKey = digest("SHA-1", clientKey)
            val clientFinalWithoutProof = "c=biws,r=$serverNonce"
            val authMessage = "$clientFirstBare,$serverFirstMessage,$clientFinalWithoutProof"
            val authMsgBytes = authMessage.toByteArray(StandardCharsets.UTF_8)

            val clientSignature = hmac("HmacSHA1", storedKey, authMsgBytes)
            val clientProof = ByteArray(clientKey.size) { i ->
                (clientKey[i].toInt() xor clientSignature[i].toInt()).toByte()
            }
            val serverKey = hmac("HmacSHA1", saltedPassword, "Server Key".toByteArray(StandardCharsets.UTF_8))
            val expectedServerSignature = hmac("HmacSHA1", serverKey, authMsgBytes)

            val clientFinalMessage = "$clientFinalWithoutProof,p=${base64Encode(clientProof)}"
            return ScramClientFinalStep(
                clientFinalMessage = clientFinalMessage,
                expectedServerSignature = expectedServerSignature
            )
        }

        fun parseScramAttributes(msg: String): Map<String, String> {
            val map = mutableMapOf<String, String>()
            msg.split(",").forEach { token ->
                val eq = token.indexOf('=')
                if (eq == 1) {
                    map[token.substring(0, 1)] = token.substring(2)
                }
            }
            return map
        }

        fun pbkdf2HmacSha256(
            password: ByteArray,
            salt: ByteArray,
            iterations: Int,
            keyLengthBytes: Int
        ): ByteArray = pbkdf2Hmac(
            algorithm = "HmacSHA256",
            hashLen = 32,
            password = password,
            salt = salt,
            iterations = iterations,
            keyLengthBytes = keyLengthBytes
        )

        private fun pbkdf2Hmac(
            algorithm: String,
            hashLen: Int,
            password: ByteArray,
            salt: ByteArray,
            iterations: Int,
            keyLengthBytes: Int
        ): ByteArray {
            val mac = Mac.getInstance(algorithm)
            mac.init(SecretKeySpec(password, algorithm))
            val blockCount = (keyLengthBytes + hashLen - 1) / hashLen
            val output = ByteArray(blockCount * hashLen)

            for (blockIndex in 1..blockCount) {
                val saltAndIndex = ByteArray(salt.size + 4)
                System.arraycopy(salt, 0, saltAndIndex, 0, salt.size)
                saltAndIndex[salt.size] = ((blockIndex ushr 24) and 0xFF).toByte()
                saltAndIndex[salt.size + 1] = ((blockIndex ushr 16) and 0xFF).toByte()
                saltAndIndex[salt.size + 2] = ((blockIndex ushr 8) and 0xFF).toByte()
                saltAndIndex[salt.size + 3] = (blockIndex and 0xFF).toByte()

                var u = mac.doFinal(saltAndIndex)
                val t = u.copyOf()
                for (i in 2..iterations) {
                    u = mac.doFinal(u)
                    for (j in t.indices) {
                        t[j] = (t[j].toInt() xor u[j].toInt()).toByte()
                    }
                }
                System.arraycopy(t, 0, output, (blockIndex - 1) * hashLen, hashLen)
            }
            return output.copyOf(keyLengthBytes)
        }

        private fun hmac(algorithm: String, key: ByteArray, data: ByteArray): ByteArray {
            val mac = Mac.getInstance(algorithm)
            mac.init(SecretKeySpec(key, algorithm))
            return mac.doFinal(data)
        }

        private fun digest(algorithm: String, data: ByteArray): ByteArray =
            MessageDigest.getInstance(algorithm).digest(data)

        private fun md5Hex(input: String): String =
            digest("MD5", input.toByteArray(StandardCharsets.UTF_8))
                .joinToString("") { "%02x".format(it) }

        // Pure-Kotlin RFC 4648 Base64 codec (works identically on Android API 24+ and JVM unit tests)
        private const val B64_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

        fun base64Encode(input: ByteArray): String {
            val sb = StringBuilder(((input.size + 2) / 3) * 4)
            var i = 0
            while (i < input.size) {
                val b0 = input[i].toInt() and 0xFF
                val b1 = if (i + 1 < input.size) input[i + 1].toInt() and 0xFF else 0
                val b2 = if (i + 2 < input.size) input[i + 2].toInt() and 0xFF else 0
                val triple = (b0 shl 16) or (b1 shl 8) or b2
                sb.append(B64_ALPHABET[(triple ushr 18) and 0x3F])
                sb.append(B64_ALPHABET[(triple ushr 12) and 0x3F])
                sb.append(if (i + 1 < input.size) B64_ALPHABET[(triple ushr 6) and 0x3F] else '=')
                sb.append(if (i + 2 < input.size) B64_ALPHABET[triple and 0x3F] else '=')
                i += 3
            }
            return sb.toString()
        }

        fun base64Decode(encoded: String): ByteArray {
            val clean = encoded.trim().filter { it != '\n' && it != '\r' }
            if (clean.isEmpty()) return ByteArray(0)
            val padded = when (clean.length % 4) {
                2 -> "$clean=="
                3 -> "$clean="
                else -> clean
            }
            val out = ByteArray((padded.length * 3) / 4)
            var outIdx = 0
            var i = 0
            while (i + 3 < padded.length) {
                val c0 = B64_ALPHABET.indexOf(padded[i])
                val c1 = B64_ALPHABET.indexOf(padded[i + 1])
                val c2 = if (padded[i + 2] == '=') -1 else B64_ALPHABET.indexOf(padded[i + 2])
                val c3 = if (padded[i + 3] == '=') -1 else B64_ALPHABET.indexOf(padded[i + 3])
                if (c0 < 0 || c1 < 0) break
                val triple = (c0 shl 18) or (c1 shl 12) or ((if (c2 >= 0) c2 else 0) shl 6) or (if (c3 >= 0) c3 else 0)
                out[outIdx++] = ((triple ushr 16) and 0xFF).toByte()
                if (c2 >= 0) out[outIdx++] = ((triple ushr 8) and 0xFF).toByte()
                if (c3 >= 0) out[outIdx++] = (triple and 0xFF).toByte()
                i += 4
            }
            return out.copyOf(outIdx)
        }
    }
}
