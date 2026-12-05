package com.example.data.remote

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * Typed BSON value hierarchy for native Android MongoDB Wire Protocol (OP_MSG) communication
 * without desktop JVM dependencies.
 */
sealed interface BsonValue

data class BsonDocument(
    val entries: LinkedHashMap<String, BsonValue> = LinkedHashMap()
) : BsonValue {
    operator fun get(key: String): BsonValue? = entries[key]
    operator fun set(key: String, value: BsonValue) {
        entries[key] = value
    }

    fun putString(key: String, value: String): BsonDocument = apply { entries[key] = BsonString(value) }
    fun putInt(key: String, value: Int): BsonDocument = apply { entries[key] = BsonInt32(value) }
    fun putLong(key: String, value: Long): BsonDocument = apply { entries[key] = BsonInt64(value) }
    fun putDouble(key: String, value: Double): BsonDocument = apply { entries[key] = BsonDouble(value) }
    fun putBoolean(key: String, value: Boolean): BsonDocument = apply { entries[key] = BsonBoolean(value) }
    fun putNull(key: String): BsonDocument = apply { entries[key] = BsonNull }
    fun putNullableInt(key: String, value: Int?): BsonDocument = apply {
        entries[key] = if (value != null) BsonInt32(value) else BsonNull
    }
    fun putNullableString(key: String, value: String?): BsonDocument = apply {
        entries[key] = if (value != null) BsonString(value) else BsonNull
    }
    fun putDocument(key: String, doc: BsonDocument): BsonDocument = apply { entries[key] = doc }
    fun putArray(key: String, values: List<BsonValue>): BsonDocument = apply { entries[key] = BsonArray(values) }
    fun putBinary(key: String, bytes: ByteArray, subtype: Byte = 0): BsonDocument = apply {
        entries[key] = BsonBinary(subtype, bytes)
    }
    fun putRegex(key: String, pattern: String, options: String = "i"): BsonDocument = apply {
        entries[key] = BsonRegex(pattern, options)
    }

    fun getString(key: String, default: String = ""): String =
        (entries[key] as? BsonString)?.value ?: default

    fun getNullableString(key: String): String? =
        (entries[key] as? BsonString)?.value

    fun getIntOrNull(key: String): Int? = when (val v = entries[key]) {
        is BsonInt32 -> v.value
        is BsonInt64 -> v.value.toInt()
        is BsonDouble -> v.value.toInt()
        else -> null
    }

    fun getInt(key: String, default: Int = 0): Int = getIntOrNull(key) ?: default

    fun getLong(key: String, default: Long = 0L): Long = when (val v = entries[key]) {
        is BsonInt64 -> v.value
        is BsonInt32 -> v.value.toLong()
        is BsonDouble -> v.value.toLong()
        is BsonDateTime -> v.millis
        else -> default
    }

    fun getDouble(key: String, default: Double = 0.0): Double = when (val v = entries[key]) {
        is BsonDouble -> v.value
        is BsonInt32 -> v.value.toDouble()
        is BsonInt64 -> v.value.toDouble()
        else -> default
    }

    fun getBoolean(key: String, default: Boolean = false): Boolean =
        (entries[key] as? BsonBoolean)?.value ?: default

    fun getDocument(key: String): BsonDocument? = entries[key] as? BsonDocument

    fun getArray(key: String): List<BsonValue> = (entries[key] as? BsonArray)?.items.orEmpty()

    fun getBinary(key: String): BsonBinary? = entries[key] as? BsonBinary

    fun isOk(): Boolean = getDouble("ok", 0.0) >= 1.0
}

data class BsonArray(val items: List<BsonValue>) : BsonValue
data class BsonString(val value: String) : BsonValue
data class BsonInt32(val value: Int) : BsonValue
data class BsonInt64(val value: Long) : BsonValue
data class BsonDouble(val value: Double) : BsonValue
data class BsonBoolean(val value: Boolean) : BsonValue
data object BsonNull : BsonValue
data class BsonDateTime(val millis: Long) : BsonValue
data class BsonTimestamp(val raw: Long) : BsonValue
data class BsonRegex(val pattern: String, val options: String) : BsonValue

data class BsonBinary(val subtype: Byte, val data: ByteArray) : BsonValue {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is BsonBinary) return false
        return subtype == other.subtype && data.contentEquals(other.data)
    }

    override fun hashCode(): Int = 31 * subtype.toInt() + data.contentHashCode()
}

data class BsonObjectId(val bytes: ByteArray) : BsonValue {
    fun toHexString(): String = bytes.joinToString("") { "%02x".format(it) }
    override fun equals(other: Any?): Boolean = other is BsonObjectId && bytes.contentEquals(other.bytes)
    override fun hashCode(): Int = bytes.contentHashCode()
}

data class BsonDecimal128(val bytes: ByteArray) : BsonValue {
    override fun equals(other: Any?): Boolean = other is BsonDecimal128 && bytes.contentEquals(other.bytes)
    override fun hashCode(): Int = bytes.contentHashCode()
}

fun bsonDoc(block: BsonDocument.() -> Unit): BsonDocument = BsonDocument().apply(block)

object BsonCodec {
    private const val TYPE_DOUBLE: Byte = 0x01
    private const val TYPE_STRING: Byte = 0x02
    private const val TYPE_DOCUMENT: Byte = 0x03
    private const val TYPE_ARRAY: Byte = 0x04
    private const val TYPE_BINARY: Byte = 0x05
    private const val TYPE_UNDEFINED: Byte = 0x06
    private const val TYPE_OBJECT_ID: Byte = 0x07
    private const val TYPE_BOOLEAN: Byte = 0x08
    private const val TYPE_DATETIME: Byte = 0x09
    private const val TYPE_NULL: Byte = 0x0A
    private const val TYPE_REGEX: Byte = 0x0B
    private const val TYPE_JS_CODE: Byte = 0x0D
    private const val TYPE_SYMBOL: Byte = 0x0E
    private const val TYPE_INT32: Byte = 0x10
    private const val TYPE_TIMESTAMP: Byte = 0x11
    private const val TYPE_INT64: Byte = 0x12
    private const val TYPE_DECIMAL128: Byte = 0x13
    private const val TYPE_MIN_KEY: Byte = -1 // 0xFF
    private const val TYPE_MAX_KEY: Byte = 0x7F

    fun encodeDocument(doc: BsonDocument): ByteArray {
        val body = ByteArrayOutputStream()
        for ((key, value) in doc.entries) {
            writeElement(body, key, value)
        }
        val bodyBytes = body.toByteArray()
        val totalSize = 4 + bodyBytes.size + 1
        val out = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN)
        out.putInt(totalSize)
        out.put(bodyBytes)
        out.put(0x00)
        return out.array()
    }

    private fun encodeArray(arr: BsonArray): ByteArray {
        val doc = BsonDocument()
        arr.items.forEachIndexed { index, bsonValue ->
            doc[index.toString()] = bsonValue
        }
        return encodeDocument(doc)
    }

    private fun writeElement(out: ByteArrayOutputStream, key: String, value: BsonValue) {
        when (value) {
            is BsonDouble -> {
                out.write(TYPE_DOUBLE.toInt())
                writeCString(out, key)
                writeDoubleLe(out, value.value)
            }
            is BsonString -> {
                out.write(TYPE_STRING.toInt())
                writeCString(out, key)
                writeBsonString(out, value.value)
            }
            is BsonDocument -> {
                out.write(TYPE_DOCUMENT.toInt())
                writeCString(out, key)
                out.write(encodeDocument(value))
            }
            is BsonArray -> {
                out.write(TYPE_ARRAY.toInt())
                writeCString(out, key)
                out.write(encodeArray(value))
            }
            is BsonBinary -> {
                out.write(TYPE_BINARY.toInt())
                writeCString(out, key)
                writeIntLe(out, value.data.size)
                out.write(value.subtype.toInt())
                out.write(value.data)
            }
            is BsonObjectId -> {
                out.write(TYPE_OBJECT_ID.toInt())
                writeCString(out, key)
                out.write(value.bytes)
            }
            is BsonBoolean -> {
                out.write(TYPE_BOOLEAN.toInt())
                writeCString(out, key)
                out.write(if (value.value) 1 else 0)
            }
            is BsonDateTime -> {
                out.write(TYPE_DATETIME.toInt())
                writeCString(out, key)
                writeLongLe(out, value.millis)
            }
            is BsonNull -> {
                out.write(TYPE_NULL.toInt())
                writeCString(out, key)
            }
            is BsonRegex -> {
                out.write(TYPE_REGEX.toInt())
                writeCString(out, key)
                writeCString(out, value.pattern)
                writeCString(out, value.options)
            }
            is BsonInt32 -> {
                out.write(TYPE_INT32.toInt())
                writeCString(out, key)
                writeIntLe(out, value.value)
            }
            is BsonTimestamp -> {
                out.write(TYPE_TIMESTAMP.toInt())
                writeCString(out, key)
                writeLongLe(out, value.raw)
            }
            is BsonInt64 -> {
                out.write(TYPE_INT64.toInt())
                writeCString(out, key)
                writeLongLe(out, value.value)
            }
            is BsonDecimal128 -> {
                out.write(TYPE_DECIMAL128.toInt())
                writeCString(out, key)
                out.write(value.bytes)
            }
        }
    }

    fun decodeDocument(bytes: ByteArray, offset: Int = 0): BsonDocument {
        val buf = ByteBuffer.wrap(bytes, offset, bytes.size - offset).order(ByteOrder.LITTLE_ENDIAN)
        return readDocument(buf)
    }

    private fun readDocument(buf: ByteBuffer): BsonDocument {
        val startPos = buf.position()
        val size = buf.int
        val endPos = startPos + size - 1 // last byte is 0x00 terminator
        val doc = BsonDocument()

        while (buf.position() < endPos) {
            val type = buf.get()
            if (type == 0x00.toByte()) break
            val key = readCString(buf)
            val value: BsonValue = when (type) {
                TYPE_DOUBLE -> BsonDouble(buf.double)
                TYPE_STRING, TYPE_JS_CODE, TYPE_SYMBOL -> BsonString(readBsonString(buf))
                TYPE_DOCUMENT -> readDocument(buf)
                TYPE_ARRAY -> {
                    val arrDoc = readDocument(buf)
                    BsonArray(arrDoc.entries.values.toList())
                }
                TYPE_BINARY -> {
                    val len = buf.int
                    val subtype = buf.get()
                    val data = ByteArray(len)
                    buf.get(data)
                    BsonBinary(subtype, data)
                }
                TYPE_UNDEFINED, TYPE_NULL, TYPE_MIN_KEY, TYPE_MAX_KEY -> BsonNull
                TYPE_OBJECT_ID -> {
                    val oid = ByteArray(12)
                    buf.get(oid)
                    BsonObjectId(oid)
                }
                TYPE_BOOLEAN -> BsonBoolean(buf.get() != 0x00.toByte())
                TYPE_DATETIME -> BsonDateTime(buf.long)
                TYPE_REGEX -> {
                    val pattern = readCString(buf)
                    val options = readCString(buf)
                    BsonRegex(pattern, options)
                }
                TYPE_INT32 -> BsonInt32(buf.int)
                TYPE_TIMESTAMP -> BsonTimestamp(buf.long)
                TYPE_INT64 -> BsonInt64(buf.long)
                TYPE_DECIMAL128 -> {
                    val dec = ByteArray(16)
                    buf.get(dec)
                    BsonDecimal128(dec)
                }
                else -> throw IllegalArgumentException("Unsupported BSON type: 0x${"%02x".format(type)}")
            }
            doc[key] = value
        }
        buf.position(startPos + size)
        return doc
    }

    private fun writeCString(out: ByteArrayOutputStream, str: String) {
        out.write(str.toByteArray(StandardCharsets.UTF_8))
        out.write(0x00)
    }

    private fun writeBsonString(out: ByteArrayOutputStream, str: String) {
        val bytes = str.toByteArray(StandardCharsets.UTF_8)
        writeIntLe(out, bytes.size + 1)
        out.write(bytes)
        out.write(0x00)
    }

    private fun readCString(buf: ByteBuffer): String {
        val out = ByteArrayOutputStream()
        while (buf.hasRemaining()) {
            val b = buf.get()
            if (b == 0x00.toByte()) break
            out.write(b.toInt())
        }
        return out.toString(StandardCharsets.UTF_8.name())
    }

    private fun readBsonString(buf: ByteBuffer): String {
        val len = buf.int
        if (len <= 1) {
            if (len == 1) buf.get()
            return ""
        }
        val bytes = ByteArray(len - 1)
        buf.get(bytes)
        buf.get() // trailing null terminator
        return String(bytes, StandardCharsets.UTF_8)
    }

    private fun writeIntLe(out: ByteArrayOutputStream, v: Int) {
        out.write(v and 0xFF)
        out.write((v ushr 8) and 0xFF)
        out.write((v ushr 16) and 0xFF)
        out.write((v ushr 24) and 0xFF)
    }

    private fun writeLongLe(out: ByteArrayOutputStream, v: Long) {
        for (shift in 0..56 step 8) {
            out.write(((v ushr shift) and 0xFF).toInt())
        }
    }

    private fun writeDoubleLe(out: ByteArrayOutputStream, v: Double) {
        writeLongLe(out, java.lang.Double.doubleToRawLongBits(v))
    }
}
