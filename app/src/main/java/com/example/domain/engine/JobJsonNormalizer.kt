package com.example.domain.engine

import com.example.domain.model.JobDomain
import com.example.domain.model.JobSource
import org.json.JSONArray
import org.json.JSONObject

object JobJsonNormalizer {

    private val WRAPPER_KEYS = listOf("jobs", "data", "postings", "results", "items")

    private val TITLE_ALIASES = listOf("title", "job_title", "role", "position", "jobRole", "job_name")
    private val COMPANY_ALIASES = listOf("company", "company_name", "employer", "org", "organization")
    private val ABOUT_ALIASES = listOf("about_job", "description", "job_description", "details", "summary", "jobSummary", "desc")
    private val LOCATION_ALIASES = listOf("location", "job_location", "city", "work_location", "place")
    private val EXPERIENCE_ALIASES = listOf("experience_required", "experience", "exp", "years_of_experience", "req_exp")
    private val URL_ALIASES = listOf("url", "job_url", "link", "apply_url")
    private val SALARY_ALIASES = listOf("salary", "compensation", "pay", "ctc", "salary_range", "package")
    private val EXTRA_LIST_FIELDS = listOf(
        "responsibilities" to "Responsibilities",
        "must_have_skills" to "Must-Have Skills",
        "requirements" to "Requirements",
        "qualifications" to "Qualifications",
        "skills" to "Skills"
    )

    fun normalizeJsonPayload(rawJson: String, defaultSource: String = JobSource.MANUAL_IMPORT.displayName): List<JobDomain> {
        val trimmed = rawJson.trim()
        if (trimmed.isBlank()) return emptyList()

        val objects = mutableListOf<JSONObject>()
        val parsedOk = runCatching {
            when {
                trimmed.startsWith("[") -> {
                    val arr = JSONArray(trimmed)
                    for (i in 0 until arr.length()) {
                        arr.optJSONObject(i)?.let { objects.add(it) }
                    }
                }
                trimmed.startsWith("{") -> {
                    val root = JSONObject(trimmed)
                    var unwrapped = false
                    for (wrapper in WRAPPER_KEYS) {
                        val child = root.opt(wrapper)
                        if (child is JSONArray) {
                            for (i in 0 until child.length()) {
                                child.optJSONObject(i)?.let { objects.add(it) }
                            }
                            unwrapped = true
                            break
                        } else if (child is JSONObject) {
                            // Support nested wrapper e.g. { "data": { "jobs": [...] } }
                            var deepFound = false
                            for (innerKey in WRAPPER_KEYS) {
                                val innerArr = child.optJSONArray(innerKey)
                                if (innerArr != null) {
                                    for (i in 0 until innerArr.length()) {
                                        innerArr.optJSONObject(i)?.let { objects.add(it) }
                                    }
                                    deepFound = true
                                    break
                                }
                            }
                            if (!deepFound) objects.add(child)
                            unwrapped = true
                            break
                        }
                    }
                    if (!unwrapped) {
                        objects.add(root)
                    }
                }
                else -> return emptyList()
            }
        }.isSuccess

        if (!parsedOk) return emptyList()
        return objects.mapNotNull { normalizeSingleObject(it, defaultSource) }
    }

    fun normalizeSingleObject(obj: JSONObject, defaultSource: String = JobSource.MANUAL_IMPORT.displayName): JobDomain? {
        val title = firstString(obj, TITLE_ALIASES)
        val company = firstString(obj, COMPANY_ALIASES)
        if (title.isBlank() && company.isBlank()) return null

        val finalTitle = title.ifBlank { "Untitled Role" }
        val finalCompany = company.ifBlank { "Unknown Company" }
        val location = firstString(obj, LOCATION_ALIASES).ifBlank { "Not specified" }
        val experience = firstString(obj, EXPERIENCE_ALIASES)
        val url = firstString(obj, URL_ALIASES)
        val salary = extractSalary(obj)
        val baseAbout = firstString(obj, ABOUT_ALIASES)

        val mergedAbout = buildString {
            if (baseAbout.isNotBlank()) append(baseAbout.trim())
            for ((fieldKey, heading) in EXTRA_LIST_FIELDS) {
                val value = obj.opt(fieldKey) ?: continue
                val items = extractStringList(value)
                if (items.isNotEmpty()) {
                    if (isNotEmpty()) append("\n\n")
                    append("$heading:\n")
                    items.forEach { append("- $it\n") }
                }
            }
        }.trim()

        val sources = mutableListOf<String>()
        val rawSources = obj.opt("sources") ?: obj.opt("source")
        when (rawSources) {
            is JSONArray -> {
                for (i in 0 until rawSources.length()) {
                    rawSources.optString(i)?.takeIf { it.isNotBlank() }?.let { sources.add(it) }
                }
            }
            is String -> if (rawSources.isNotBlank()) sources.add(rawSources)
        }
        if (sources.isEmpty()) sources.add(defaultSource)

        val dedupKey = obj.optString("dedupKey").takeIf { it.isNotBlank() }
            ?: DedupHasher.computeDedupKey(finalTitle, finalCompany, location)

        val existingScore = if (obj.has("matchScore") && !obj.isNull("matchScore")) {
            obj.optInt("matchScore", -1).takeIf { it in 0..10 }
        } else null

        val existingAts = if (obj.has("atsScore") && !obj.isNull("atsScore")) {
            obj.optInt("atsScore", -1).takeIf { it in 0..100 }
        } else null

        return JobDomain(
            dedupKey = dedupKey,
            externalId = obj.optString("externalId").ifBlank { obj.optString("job_id").ifBlank { obj.optString("id") } },
            title = finalTitle,
            company = finalCompany,
            location = location,
            experienceRequired = experience,
            salary = salary,
            aboutJob = mergedAbout,
            url = url,
            sources = sources.distinct(),
            matchScore = existingScore,
            matchExplanation = obj.optString("matchExplanation"),
            isRecommended = (existingScore ?: 0) > 6,
            atsScore = existingAts
        )
    }

    fun exportJobsToJson(jobs: List<JobDomain>): String {
        val arr = JSONArray()
        jobs.forEach { job ->
            val o = JSONObject().apply {
                put("dedupKey", job.dedupKey)
                put("externalId", job.externalId)
                put("title", job.title)
                put("company", job.company)
                put("location", job.location)
                put("experience_required", job.experienceRequired)
                put("salary", job.salary)
                put("about_job", job.aboutJob)
                put("url", job.url)
                put("sources", JSONArray(job.sources))
                if (job.matchScore != null) put("matchScore", job.matchScore)
                put("matchExplanation", job.matchExplanation)
                put("isRecommended", job.isRecommended)
                if (job.atsScore != null) put("atsScore", job.atsScore)
                put("inputTokens", job.inputTokens)
                put("outputTokens", job.outputTokens)
                put("costUsd", job.costUsd)
            }
            arr.put(o)
        }
        return JSONObject().apply {
            put("exportedAt", System.currentTimeMillis())
            put("count", jobs.size)
            put("jobs", arr)
        }.toString(2)
    }

    private fun firstString(obj: JSONObject, aliases: List<String>): String {
        for (alias in aliases) {
            if (!obj.has(alias) || obj.isNull(alias)) continue
            val value = obj.opt(alias)
            val str = when (value) {
                is String -> value.trim()
                is Number -> value.toString()
                is JSONObject -> {
                    value.optString("name")
                        .ifBlank { value.optString("text") }
                        .ifBlank { value.optString("formatted") }
                        .ifBlank { value.optString("summary") }
                }
                else -> ""
            }
            if (str.isNotBlank()) return str
        }
        return ""
    }

    private fun extractSalary(obj: JSONObject): String {
        for (alias in SALARY_ALIASES) {
            if (!obj.has(alias) || obj.isNull(alias)) continue
            val value = obj.opt(alias)
            val formatted = flattenSalaryValue(value)
            if (formatted.isNotBlank()) return formatted
        }
        return ""
    }

    private fun flattenSalaryValue(value: Any?): String {
        return when (value) {
            is String -> value.trim()
            is Number -> value.toString()
            is JSONObject -> {
                val direct = listOf("formatted", "summary", "text", "display")
                    .firstNotNullOfOrNull { k -> value.optString(k).takeIf { it.isNotBlank() } }
                if (direct != null) return direct

                val payNested = value.opt("pay")
                if (payNested != null) {
                    val nestedResult = flattenSalaryValue(payNested)
                    if (nestedResult.isNotBlank()) return nestedResult
                }

                val currency = value.optString("currency").ifBlank { value.optString("payCurrency") }
                val min = value.opt("min")?.toString()?.takeIf { it != "null" && it.isNotBlank() }
                    ?: value.opt("p10")?.toString()?.takeIf { it != "null" && it.isNotBlank() }
                val max = value.opt("max")?.toString()?.takeIf { it != "null" && it.isNotBlank() }
                    ?: value.opt("p90")?.toString()?.takeIf { it != "null" && it.isNotBlank() }
                val mid = value.opt("p50")?.toString()?.takeIf { it != "null" && it.isNotBlank() }
                when {
                    min != null && max != null -> "$currency $min - $max".trim()
                    mid != null -> "$currency $mid".trim()
                    min != null -> "$currency $min+".trim()
                    else -> ""
                }
            }
            else -> ""
        }
    }

    private fun extractStringList(value: Any): List<String> {
        return when (value) {
            is JSONArray -> (0 until value.length()).mapNotNull { idx ->
                if (value.isNull(idx)) return@mapNotNull null
                val item = value.opt(idx)
                if (item == null || item === JSONObject.NULL) return@mapNotNull null
                when (item) {
                    is String -> item.trim().takeIf { it.isNotBlank() }
                    is JSONObject -> item.optString("text").ifBlank { item.optString("name") }.takeIf { it.isNotBlank() }
                    else -> item.toString().trim().takeIf { it.isNotBlank() }
                }
            }
            is String -> value.split("\n", ";").map { it.trim() }.filter { it.isNotBlank() }
            else -> emptyList()
        }
    }
}
