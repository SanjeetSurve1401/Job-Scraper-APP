package com.example.data.scraper

import com.example.domain.engine.DedupHasher
import com.example.domain.model.JobDomain
import com.example.domain.model.JobSource
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup

/**
 * Next.js App Router React Server Components (RSC) parser for Glassdoor HTML pages.
 * Extracts `self.__next_f.push([...])` chunks, maps `chunkId -> chunkData`, resolves `$xx`
 * chunk references with cycle-safe memoization, and locates `pageProps` -> `jobListings`.
 */
object GlassdoorRscParser {

    private val PUSH_CALL_REGEX = Regex(
        """self\.__next_f\.push\(\[\s*\d+\s*,\s*"((?:\\.|[^"\\])*)"\s*]\)""",
        setOf(RegexOption.DOT_MATCHES_ALL)
    )

    private val CHUNK_LINE_REGEX = Regex("""^([0-9a-zA-Z]+):(.*)$""")
    private val RSC_REF_REGEX = Regex("""^\$([0-9a-zA-Z]+)$""")

    fun parseHtml(html: String): List<JobDomain> {
        if (html.isBlank()) return emptyList()

        val scriptContents = extractNextFlightScripts(html)
        val combinedPayload = scriptContents.joinToString("\n")
        val chunkMap = buildChunkMap(combinedPayload)

        val resolvedMemo = mutableMapOf<String, Any?>()
        val rawListings = mutableListOf<JSONObject>()

        // Locate pageProps or jobListings directly in any parsed JSON chunk
        for ((chunkId, rawValue) in chunkMap) {
            val parsed = parseJsonValue(rawValue) ?: continue
            val resolved = resolveRefs(parsed, chunkMap, resolvedMemo, mutableSetOf(chunkId))
            findJobListingsRecursive(resolved, rawListings, mutableSetOf())
        }

        // Also support standard __NEXT_DATA__ script tag fallback if present
        if (rawListings.isEmpty()) {
            val doc = Jsoup.parse(html)
            doc.selectFirst("script#__NEXT_DATA__")?.data()?.let { nextData ->
                runCatching {
                    val root = JSONObject(nextData)
                    findJobListingsRecursive(root, rawListings, mutableSetOf())
                }
            }
        }

        val seenKeys = mutableSetOf<String>()
        return rawListings.mapNotNull { listing ->
            mapListingToJob(listing)
        }.filter { job ->
            seenKeys.add(job.dedupKey)
        }
    }

    internal fun extractNextFlightScripts(html: String): List<String> {
        val doc = Jsoup.parse(html)
        val payloads = mutableListOf<String>()
        for (script in doc.select("script")) {
            val text = script.data()
            if (!text.contains("self.__next_f.push")) continue
            for (match in PUSH_CALL_REGEX.findAll(text)) {
                val escaped = match.groupValues[1]
                val unescaped = unescapeJsonString(escaped)
                if (unescaped.isNotBlank()) payloads.add(unescaped)
            }
        }
        return payloads
    }

    internal fun buildChunkMap(payload: String): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        payload.lineSequence().forEach { rawLine ->
            val line = rawLine.trim()
            if (line.isBlank()) return@forEach
            val match = CHUNK_LINE_REGEX.matchEntire(line) ?: return@forEach
            val chunkId = match.groupValues[1]
            var chunkData = match.groupValues[2].trim()
            // Next.js flight text chunks sometimes prefix with T<hexLen>,
            if (chunkData.startsWith("T") && chunkData.contains(",")) {
                val commaIdx = chunkData.indexOf(',')
                if (commaIdx in 2..12) {
                    chunkData = chunkData.substring(commaIdx + 1)
                }
            }
            map[chunkId] = chunkData
        }
        return map
    }

    private fun resolveRefs(
        node: Any?,
        chunkMap: Map<String, String>,
        memo: MutableMap<String, Any?>,
        visiting: MutableSet<String>
    ): Any? {
        return when (node) {
            is String -> {
                val refMatch = RSC_REF_REGEX.matchEntire(node.trim()) ?: return node
                val targetId = refMatch.groupValues[1]
                if (targetId in memo) return memo[targetId]
                if (targetId in visiting) return node // cycle-safe guard!
                val rawTarget = chunkMap[targetId] ?: return node
                visiting.add(targetId)
                val parsedTarget = parseJsonValue(rawTarget) ?: rawTarget
                val resolvedTarget = resolveRefs(parsedTarget, chunkMap, memo, visiting)
                visiting.remove(targetId)
                memo[targetId] = resolvedTarget
                resolvedTarget
            }
            is JSONObject -> {
                val out = JSONObject()
                val keys = node.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val value = node.opt(key)
                    out.put(key, resolveRefs(value, chunkMap, memo, visiting))
                }
                out
            }
            is JSONArray -> {
                val out = JSONArray()
                for (i in 0 until node.length()) {
                    out.put(resolveRefs(node.opt(i), chunkMap, memo, visiting))
                }
                out
            }
            else -> node
        }
    }

    private fun findJobListingsRecursive(
        node: Any?,
        collector: MutableList<JSONObject>,
        visitedIdentity: MutableSet<Int>
    ) {
        if (node == null) return
        val identity = System.identityHashCode(node)
        if (!visitedIdentity.add(identity)) return

        when (node) {
            is JSONObject -> {
                // Prioritize pageProps if present
                if (node.has("jobListings")) {
                    val listings = node.opt("jobListings")
                    collectListingsFromContainer(listings, collector)
                }
                if (node.has("jobview") || node.has("jobTitleText")) {
                    collector.add(node)
                }
                val keys = node.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    if (key == "jobListings") continue
                    findJobListingsRecursive(node.opt(key), collector, visitedIdentity)
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    findJobListingsRecursive(node.opt(i), collector, visitedIdentity)
                }
            }
        }
    }

    private fun collectListingsFromContainer(container: Any?, collector: MutableList<JSONObject>) {
        when (container) {
            is JSONArray -> {
                for (i in 0 until container.length()) {
                    container.optJSONObject(i)?.let { collector.add(it) }
                }
            }
            is JSONObject -> {
                val arr = container.optJSONArray("jobListings") ?: container.optJSONArray("items")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        arr.optJSONObject(i)?.let { collector.add(it) }
                    }
                }
            }
        }
    }

    private fun mapListingToJob(wrapper: JSONObject): JobDomain? {
        val jobView = wrapper.optJSONObject("jobview") ?: wrapper
        val header = jobView.optJSONObject("header") ?: jobView
        val jobObj = jobView.optJSONObject("job") ?: jobView
        val overview = jobView.optJSONObject("overview")

        val title = header.optString("jobTitleText")
            .ifBlank { jobObj.optString("jobTitleText") }
            .ifBlank { wrapper.optString("jobTitleText") }
            .trim()

        if (title.isBlank()) return null

        val employerObj = header.optJSONObject("employer")
            ?: overview?.optJSONObject("employer")
            ?: wrapper.optJSONObject("employer")

        val company = header.optString("employerNameFromSearch")
            .ifBlank { employerObj?.optString("name").orEmpty() }
            .ifBlank { employerObj?.optString("shortName").orEmpty() }
            .ifBlank { wrapper.optString("employerNameFromSearch") }
            .trim()
            .ifBlank { "Unknown Employer" }

        val location = header.optString("locationName")
            .ifBlank { wrapper.optString("locationName") }
            .trim()
            .ifBlank { "Not specified" }

        val listingId = jobObj.opt("listingId")?.toString()?.takeIf { it != "null" && it.isNotBlank() }
            ?: header.opt("listingId")?.toString()?.takeIf { it != "null" && it.isNotBlank() }
            ?: wrapper.opt("listingId")?.toString()?.takeIf { it != "null" && it.isNotBlank() }
            ?: ""

        val seoLink = header.optString("seoJobLink")
            .ifBlank { jobObj.optString("seoJobLink") }
            .ifBlank { wrapper.optString("seoJobLink") }
            .trim()

        val fullUrl = when {
            seoLink.startsWith("http") -> seoLink
            seoLink.startsWith("/") -> "https://www.glassdoor.com$seoLink"
            seoLink.isNotBlank() -> "https://www.glassdoor.com/$seoLink"
            listingId.isNotBlank() -> "https://www.glassdoor.com/job-listing/j?jl=$listingId"
            else -> ""
        }

        val salary = formatGlassdoorPay(
            header.optJSONObject("payPeriodAdjustedPay")
                ?: wrapper.optJSONObject("payPeriodAdjustedPay"),
            header.optString("payCurrency")
                .ifBlank { wrapper.optString("payCurrency") }
        )

        val descFragments = extractDescriptionFragments(jobObj, header, wrapper)
        val cleanDesc = Jsoup.parse(descFragments).text().trim()

        return JobDomain(
            dedupKey = DedupHasher.computeDedupKey(title, company, location),
            externalId = listingId,
            title = title,
            company = company,
            location = location,
            salary = salary,
            aboutJob = cleanDesc,
            url = fullUrl,
            sources = listOf(JobSource.GLASSDOOR.displayName)
        )
    }

    private fun formatGlassdoorPay(payObj: JSONObject?, fallbackCurrency: String): String {
        if (payObj == null) return ""
        val currency = payObj.optString("payCurrency").ifBlank { fallbackCurrency }.ifBlank { "INR" }
        val p10 = payObj.opt("p10")?.toString()?.takeIf { it != "null" && it.isNotBlank() }
        val p90 = payObj.opt("p90")?.toString()?.takeIf { it != "null" && it.isNotBlank() }
        val p50 = payObj.opt("p50")?.toString()?.takeIf { it != "null" && it.isNotBlank() }
        return when {
            p10 != null && p90 != null -> "$currency $p10 - $p90"
            p50 != null -> "$currency $p50"
            p10 != null -> "$currency $p10+"
            else -> ""
        }
    }

    private fun extractDescriptionFragments(vararg objs: JSONObject): String {
        for (o in objs) {
            val frag = o.opt("descriptionFragmentsText") ?: o.opt("description")
            when (frag) {
                is String -> if (frag.isNotBlank()) return frag
                is JSONArray -> {
                    val joined = (0 until frag.length()).mapNotNull { idx ->
                        frag.optString(idx)?.takeIf { it.isNotBlank() }
                    }.joinToString("\n")
                    if (joined.isNotBlank()) return joined
                }
            }
        }
        return ""
    }

    private fun parseJsonValue(raw: String): Any? {
        val trimmed = raw.trim()
        return try {
            when {
                trimmed.startsWith("{") -> JSONObject(trimmed)
                trimmed.startsWith("[") -> JSONArray(trimmed)
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun unescapeJsonString(escaped: String): String {
        return try {
            JSONObject("""{"v":"$escaped"}""").getString("v")
        } catch (_: Exception) {
            escaped
                .replace("\\n", "\n")
                .replace("\\\"", "\"")
                .replace("\\\\", "\\")
        }
    }
}
