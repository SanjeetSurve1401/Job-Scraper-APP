package com.example

import com.example.data.remote.BsonArray
import com.example.data.remote.BsonBoolean
import com.example.data.remote.BsonDateTime
import com.example.data.remote.BsonDocument
import com.example.data.remote.BsonDouble
import com.example.data.remote.BsonInt32
import com.example.data.remote.BsonInt64
import com.example.data.remote.BsonNull
import com.example.data.remote.BsonObjectId
import com.example.data.remote.BsonRegex
import com.example.data.remote.BsonString
import com.example.data.remote.BsonValue
import com.example.data.remote.MongoCommandExecutor
import com.example.data.remote.MongoWriteException
import com.example.data.remote.bsonDoc
import java.util.concurrent.atomic.AtomicInteger

/**
 * Deterministic in-memory BSON MongoDB command executor implementing `MongoCommandExecutor`
 * for offline JVM & Robolectric tests across `user_details`, `job_details`, and `backup_jobs`.
 */
class FakeMongoCommandExecutor : MongoCommandExecutor {

    private val collections = LinkedHashMap<String, MutableList<BsonDocument>>()
    private val uniqueIndexes = LinkedHashMap<String, MutableSet<String>>()
    private val oidCounter = AtomicInteger(1)

    val recordedCommands = mutableListOf<Pair<String, BsonDocument>>()

    /**
     * Optional hook allowing tests to simulate transient errors, write errors, or partial failures
     * on any command (`insert`, `update`, `delete`, `find`, `count`, `createIndexes`).
     */
    var commandInterceptor: ((collection: String, opName: String, command: BsonDocument) -> Throwable?)? = null

    fun collectionDocs(collection: String): List<BsonDocument> =
        collections[collection]?.map { deepCopy(it) }.orEmpty()

    fun seedDocument(collection: String, doc: BsonDocument) {
        val list = collections.getOrPut(collection) { mutableListOf() }
        val copy = deepCopy(doc)
        if (!copy.entries.containsKey("_id")) {
            copy["_id"] = nextObjectId()
        }
        list.add(copy)
    }

    fun clearAllCollections() {
        collections.clear()
        uniqueIndexes.clear()
        recordedCommands.clear()
    }

    override suspend fun runCommand(uri: String, database: String, command: BsonDocument): BsonDocument {
        val (opName, targetCollection) = detectOperation(command)
        recordedCommands.add(opName to deepCopy(command))

        commandInterceptor?.invoke(targetCollection, opName, command)?.let { err ->
            throw err
        }

        return when (opName) {
            "createIndexes" -> handleCreateIndexes(targetCollection, command)
            "insert" -> handleInsert(targetCollection, command)
            "find" -> handleFind(targetCollection, command)
            "count" -> handleCount(targetCollection, command)
            "update" -> handleUpdate(targetCollection, command)
            "delete" -> handleDelete(targetCollection, command)
            else -> throw IllegalArgumentException("Unsupported fake Mongo command: $opName")
        }
    }

    private fun detectOperation(cmd: BsonDocument): Pair<String, String> {
        val ops = listOf("createIndexes", "insert", "find", "count", "update", "delete")
        for (op in ops) {
            val col = cmd.getString(op)
            if (col.isNotBlank()) return op to col
        }
        val firstKey = cmd.entries.keys.firstOrNull().orEmpty()
        return firstKey to cmd.getString(firstKey)
    }

    private fun handleCreateIndexes(collection: String, command: BsonDocument): BsonDocument {
        val set = uniqueIndexes.getOrPut(collection) { mutableSetOf() }
        command.getArray("indexes").forEach { item ->
            val idxDoc = item as? BsonDocument ?: return@forEach
            if (idxDoc.getBoolean("unique", false)) {
                val keyDoc = idxDoc.getDocument("key")
                val firstField = keyDoc?.entries?.keys?.firstOrNull()
                if (!firstField.isNullOrBlank()) {
                    set.add(firstField)
                }
            }
        }
        return bsonDoc { putDouble("ok", 1.0) }
    }

    private fun handleInsert(collection: String, command: BsonDocument): BsonDocument {
        val list = collections.getOrPut(collection) { mutableListOf() }
        val uniqueFields = uniqueIndexes[collection].orEmpty()
        val docs = command.getArray("documents").mapNotNull { it as? BsonDocument }
        var inserted = 0
        for (raw in docs) {
            val doc = deepCopy(raw)
            if (!doc.entries.containsKey("_id")) {
                doc["_id"] = nextObjectId()
            }
            for (uField in uniqueFields) {
                val newVal = doc[uField]
                if (newVal != null && newVal !is BsonNull) {
                    val dup = list.any { it[uField] == newVal }
                    if (dup) {
                        throw MongoWriteException(
                            11000,
                            "E11000 duplicate key error collection: $collection index: $uField"
                        )
                    }
                }
            }
            list.add(doc)
            inserted++
        }
        return bsonDoc {
            putDouble("ok", 1.0)
            putInt("n", inserted)
        }
    }

    private fun handleCount(collection: String, command: BsonDocument): BsonDocument {
        val list = collections[collection].orEmpty()
        val query = command.getDocument("query") ?: bsonDoc {}
        val count = list.count { matchesFilter(it, query) }
        return bsonDoc {
            putDouble("ok", 1.0)
            putInt("n", count)
        }
    }

    private fun handleFind(collection: String, command: BsonDocument): BsonDocument {
        val list = collections[collection].orEmpty()
        val filter = command.getDocument("filter") ?: bsonDoc {}
        val sort = command.getDocument("sort")
        val skip = command.getInt("skip", 0).coerceAtLeast(0)
        val limit = command.getInt("limit", Int.MAX_VALUE).let { if (it <= 0) Int.MAX_VALUE else it }
        val projection = command.getDocument("projection")

        var matched = list.filter { matchesFilter(it, filter) }.map { deepCopy(it) }
        if (sort != null && sort.entries.isNotEmpty()) {
            matched = matched.sortedWith { a, b -> compareBySort(a, b, sort) }
        }
        val sliced = matched.drop(skip).take(limit).map { applyProjection(it, projection) }
        return bsonDoc {
            putDouble("ok", 1.0)
            putDocument(
                "cursor",
                bsonDoc {
                    putArray("firstBatch", sliced)
                }
            )
        }
    }

    private fun handleUpdate(collection: String, command: BsonDocument): BsonDocument {
        val list = collections.getOrPut(collection) { mutableListOf() }
        val uniqueFields = uniqueIndexes[collection].orEmpty()
        val updates = command.getArray("updates").mapNotNull { it as? BsonDocument }
        var n = 0

        for (upd in updates) {
            val q = upd.getDocument("q") ?: bsonDoc {}
            val u = upd.getDocument("u") ?: bsonDoc {}
            val upsert = upd.getBoolean("upsert", false)
            val existingIdx = list.indexOfFirst { matchesFilter(it, q) }

            if (existingIdx >= 0) {
                val target = deepCopy(list[existingIdx])
                applyUpdateOperators(target, u, isInsert = false)
                checkUniqueCollision(list, existingIdx, target, uniqueFields, collection)
                list[existingIdx] = target
                n++
            } else if (upsert) {
                val newDoc = BsonDocument()
                // Copy simple equality fields from q
                q.entries.forEach { (k, v) ->
                    if (!k.startsWith("$") && v !is BsonDocument) {
                        newDoc[k] = deepCopyValue(v)
                    }
                }
                newDoc["_id"] = nextObjectId()
                applyUpdateOperators(newDoc, u, isInsert = true)
                checkUniqueCollision(list, -1, newDoc, uniqueFields, collection)
                list.add(newDoc)
                n++
            }
        }
        return bsonDoc {
            putDouble("ok", 1.0)
            putInt("n", n)
        }
    }

    private fun checkUniqueCollision(
        list: List<BsonDocument>,
        skipIdx: Int,
        candidate: BsonDocument,
        uniqueFields: Set<String>,
        collection: String
    ) {
        for (uField in uniqueFields) {
            val valCandidate = candidate[uField] ?: continue
            if (valCandidate is BsonNull) continue
            val dup = list.indices.any { i -> i != skipIdx && list[i][uField] == valCandidate }
            if (dup) {
                throw MongoWriteException(
                    11000,
                    "E11000 duplicate key error collection: $collection index: $uField"
                )
            }
        }
    }

    private fun applyUpdateOperators(target: BsonDocument, u: BsonDocument, isInsert: Boolean) {
        u.getDocument("\$set")?.entries?.forEach { (k, v) ->
            target[k] = deepCopyValue(v)
        }
        if (isInsert) {
            u.getDocument("\$setOnInsert")?.entries?.forEach { (k, v) ->
                if (!target.entries.containsKey(k)) {
                    target[k] = deepCopyValue(v)
                }
            }
        }
        u.getDocument("\$unset")?.entries?.keys?.forEach { k ->
            target.entries.remove(k)
        }
        u.getDocument("\$inc")?.entries?.forEach { (k, delta) ->
            val current = target[k]
            target[k] = when (delta) {
                is BsonInt32 -> BsonInt32((current as? BsonInt32)?.value?.plus(delta.value) ?: delta.value)
                is BsonInt64 -> BsonInt64((current as? BsonInt64)?.value?.plus(delta.value) ?: delta.value)
                is BsonDouble -> BsonDouble((current as? BsonDouble)?.value?.plus(delta.value) ?: delta.value)
                else -> delta
            }
        }
    }

    private fun handleDelete(collection: String, command: BsonDocument): BsonDocument {
        val list = collections[collection] ?: return bsonDoc {
            putDouble("ok", 1.0)
            putInt("n", 0)
        }
        val deletes = command.getArray("deletes").mapNotNull { it as? BsonDocument }
        var totalDeleted = 0
        for (del in deletes) {
            val q = del.getDocument("q") ?: bsonDoc {}
            val limit = del.getInt("limit", 0)
            if (limit == 1) {
                val idx = list.indexOfFirst { matchesFilter(it, q) }
                if (idx >= 0) {
                    list.removeAt(idx)
                    totalDeleted++
                }
            } else {
                val iter = list.iterator()
                while (iter.hasNext()) {
                    if (matchesFilter(iter.next(), q)) {
                        iter.remove()
                        totalDeleted++
                    }
                }
            }
        }
        return bsonDoc {
            putDouble("ok", 1.0)
            putInt("n", totalDeleted)
        }
    }

    private fun matchesFilter(doc: BsonDocument, filter: BsonDocument): Boolean {
        for ((key, condition) in filter.entries) {
            when (key) {
                "\$and" -> {
                    val items = (condition as? BsonArray)?.items.orEmpty().mapNotNull { it as? BsonDocument }
                    if (!items.all { matchesFilter(doc, it) }) return false
                }
                "\$or" -> {
                    val items = (condition as? BsonArray)?.items.orEmpty().mapNotNull { it as? BsonDocument }
                    if (items.none { matchesFilter(doc, it) }) return false
                }
                else -> {
                    if (!matchesFieldCondition(doc, key, condition)) return false
                }
            }
        }
        return true
    }

    private fun matchesFieldCondition(doc: BsonDocument, field: String, condition: BsonValue): Boolean {
        val exists = doc.entries.containsKey(field)
        val actual = doc[field]

        return when (condition) {
            is BsonDocument -> {
                if (condition.entries.keys.none { it.startsWith("$") }) {
                    actual == condition
                } else {
                    for ((op, arg) in condition.entries) {
                        val passed = when (op) {
                            "\$exists" -> exists == ((arg as? BsonBoolean)?.value ?: true)
                            "\$ne" -> !valuesEqual(actual, arg)
                            "\$in" -> {
                                val candidates = (arg as? BsonArray)?.items.orEmpty()
                                candidates.any { valuesEqual(actual, it) }
                            }
                            "\$type" -> {
                                val typeName = (arg as? BsonString)?.value.orEmpty()
                                when (typeName) {
                                    "string" -> actual is BsonString
                                    "bool", "boolean" -> actual is BsonBoolean
                                    "int" -> actual is BsonInt32
                                    "long" -> actual is BsonInt64
                                    else -> false
                                }
                            }
                            else -> true
                        }
                        if (!passed) return false
                    }
                    true
                }
            }
            is BsonRegex -> {
                val str = (actual as? BsonString)?.value ?: return false
                val opts = if (condition.options.contains('i')) setOf(RegexOption.IGNORE_CASE) else emptySet()
                Regex(condition.pattern, opts).containsMatchIn(str)
            }
            is BsonNull -> !exists || actual is BsonNull
            else -> valuesEqual(actual, condition)
        }
    }

    private fun valuesEqual(a: BsonValue?, b: BsonValue?): Boolean {
        if ((a == null || a is BsonNull) && (b == null || b is BsonNull)) return true
        if (a == null || b == null) return false
        return when {
            a is BsonInt32 && b is BsonInt64 -> a.value.toLong() == b.value
            a is BsonInt64 && b is BsonInt32 -> a.value == b.value.toLong()
            else -> a == b
        }
    }

    private fun compareBySort(a: BsonDocument, b: BsonDocument, sort: BsonDocument): Int {
        for ((field, dirVal) in sort.entries) {
            val dir = when (dirVal) {
                is BsonInt32 -> dirVal.value
                is BsonInt64 -> dirVal.value.toInt()
                else -> 1
            }
            val cmp = compareValues(a[field], b[field])
            if (cmp != 0) return if (dir < 0) -cmp else cmp
        }
        return 0
    }

    private fun compareValues(a: BsonValue?, b: BsonValue?): Int {
        if ((a == null || a is BsonNull) && (b == null || b is BsonNull)) return 0
        if (a == null || a is BsonNull) return -1
        if (b == null || b is BsonNull) return 1
        return when {
            a is BsonInt32 && b is BsonInt32 -> a.value.compareTo(b.value)
            a is BsonInt64 && b is BsonInt64 -> a.value.compareTo(b.value)
            a is BsonInt32 && b is BsonInt64 -> a.value.toLong().compareTo(b.value)
            a is BsonInt64 && b is BsonInt32 -> a.value.compareTo(b.value.toLong())
            a is BsonDateTime && b is BsonDateTime -> a.millis.compareTo(b.millis)
            a is BsonDateTime && b is BsonInt64 -> a.millis.compareTo(b.value)
            a is BsonInt64 && b is BsonDateTime -> a.value.compareTo(b.millis)
            a is BsonDouble && b is BsonDouble -> a.value.compareTo(b.value)
            a is BsonString && b is BsonString -> a.value.compareTo(b.value)
            else -> 0
        }
    }

    private fun applyProjection(doc: BsonDocument, projection: BsonDocument?): BsonDocument {
        if (projection == null || projection.entries.isEmpty()) return doc
        val excludesIdOnly = projection.entries.size == 1 && projection.getInt("_id", 1) == 0
        if (excludesIdOnly) {
            doc.entries.remove("_id")
            return doc
        }
        val includeFields = projection.entries.filterValues { (it as? BsonInt32)?.value == 1 }.keys
        if (includeFields.isNotEmpty()) {
            val out = BsonDocument()
            if (projection.getInt("_id", 1) != 0 && doc.entries.containsKey("_id")) {
                out["_id"] = doc["_id"]!!
            }
            includeFields.forEach { k ->
                doc[k]?.let { out[k] = it }
            }
            return out
        }
        return doc
    }

    private fun deepCopy(doc: BsonDocument): BsonDocument {
        val copy = LinkedHashMap<String, BsonValue>()
        doc.entries.forEach { (k, v) -> copy[k] = deepCopyValue(v) }
        return BsonDocument(copy)
    }

    private fun deepCopyValue(v: BsonValue): BsonValue = when (v) {
        is BsonDocument -> deepCopy(v)
        is BsonArray -> BsonArray(v.items.map(::deepCopyValue))
        else -> v
    }

    private fun nextObjectId(): BsonObjectId {
        val seq = oidCounter.getAndIncrement()
        val bytes = ByteArray(12)
        bytes[8] = ((seq ushr 24) and 0xFF).toByte()
        bytes[9] = ((seq ushr 16) and 0xFF).toByte()
        bytes[10] = ((seq ushr 8) and 0xFF).toByte()
        bytes[11] = (seq and 0xFF).toByte()
        return BsonObjectId(bytes)
    }
}
