package com.example.domain.engine

import com.example.domain.model.JobDomain
import kotlin.math.max

data class VerificationResult(
    val passed: Boolean,
    val titlePassed: Boolean,
    val locationPassed: Boolean,
    val experiencePassed: Boolean,
    val reason: String
)

class JobVerifier(
    private val strictQaIsolation: Boolean = true,
    private val customCityAliases: Map<String, List<String>> = emptyMap()
) {

    fun verify(
        job: JobDomain,
        targetRole: String,
        targetLocation: String,
        targetExperience: String
    ): VerificationResult {
        val titleOk = verifyRoleTitle(job.title, targetRole)
        val locationOk = verifyLocation(job.location, targetLocation)
        val expOk = verifyExperience(job.experienceRequired, job.aboutJob, targetExperience)

        val reasons = buildList {
            if (!titleOk) add("Role mismatch ('${job.title}' vs '$targetRole')")
            if (!locationOk) add("Location mismatch ('${job.location}' vs '$targetLocation')")
            if (!expOk) add("Experience out of range ('${job.experienceRequired.ifBlank { "extracted from JD" }}' vs '$targetExperience')")
        }

        return VerificationResult(
            passed = titleOk && locationOk && expOk,
            titlePassed = titleOk,
            locationPassed = locationOk,
            experiencePassed = expOk,
            reason = if (reasons.isEmpty()) "All 3 gates passed" else reasons.joinToString("; ")
        )
    }

    /**
     * Gate 1: Role Title Gate
     * Strips stop words, applies synonym expansion, and enforces optional strict QA vs Non-QA isolation.
     */
    fun verifyRoleTitle(jobTitle: String, targetRole: String): Boolean {
        val cleanTarget = targetRole.trim().lowercase()
        if (cleanTarget.isBlank()) return true
        val cleanJob = jobTitle.trim().lowercase()
        if (cleanJob.isBlank()) return false

        val targetIsQa = containsQaIndicator(cleanTarget)
        val jobIsQa = containsQaIndicator(cleanJob)

        if (strictQaIsolation) {
            if (targetIsQa && !jobIsQa) return false
            if (!targetIsQa && jobIsQa) return false
        }

        val targetTokens = tokenize(cleanTarget)
        val jobTokens = tokenize(cleanJob)
        if (targetTokens.isEmpty()) return true
        if (jobTokens.isEmpty()) return false

        val expandedJobTokens = expandTokensWithSynonyms(jobTokens)
        val expandedTargetGroups = targetTokens.map { token ->
            expandSingleTokenWithSynonyms(token)
        }

        val matchedGroups = expandedTargetGroups.count { group ->
            group.any { syn ->
                expandedJobTokens.contains(syn) || cleanJob.contains(syn)
            }
        }

        // Require at least 50% of meaningful role tokens (or 1 token if single-word query),
        // and if target is QA, at least one QA term already matched above.
        val minRequired = if (expandedTargetGroups.size <= 2) 1 else (expandedTargetGroups.size + 1) / 2
        return matchedGroups >= minRequired
    }

    /**
     * Gate 2: Location Gate
     * Supports remote/WFH matching, bidirectional substring match, built-in Indian regional aliases,
     * and user-defined custom city aliases.
     */
    fun verifyLocation(jobLocation: String, targetLocation: String): Boolean {
        val cleanTarget = targetLocation.trim().lowercase()
        if (cleanTarget.isBlank()) return true
        val cleanJob = jobLocation.trim().lowercase()
        if (cleanJob.isBlank()) return true // Don't reject missing location text blindly

        val remoteTokens = listOf("remote", "work from home", "wfh", "anywhere", "distributed")
        val targetWantsRemote = remoteTokens.any { cleanTarget.contains(it) }
        val jobIsRemote = remoteTokens.any { cleanJob.contains(it) }
        if (jobIsRemote) return true
        if (targetWantsRemote) return false

        if (cleanJob.contains(cleanTarget) || cleanTarget.contains(cleanJob)) return true

        val mergedAliases = buildMergedLocationAliases()
        val targetVariants = resolveLocationVariants(cleanTarget, mergedAliases)
        val jobVariants = resolveLocationVariants(cleanJob, mergedAliases)

        // Direct city/alias intersection
        if (targetVariants.cityKeys.any { it in jobVariants.cityKeys }) return true
        if (targetVariants.exactAliases.any { alias ->
                cleanJob.containsWord(alias) || alias in jobVariants.exactAliases
            }
        ) return true

        // Allow broad country/state match only when the job specifies a state/country without a conflicting city
        val jobHasDifferentKnownCity = jobVariants.cityKeys.isNotEmpty() &&
            targetVariants.cityKeys.isNotEmpty() &&
            jobVariants.cityKeys.none { it in targetVariants.cityKeys }
        if (jobHasDifferentKnownCity) return false

        if (targetVariants.regionAliases.any { region -> cleanJob.containsWord(region) }) {
            return true
        }

        return false
    }

    /**
     * Gate 3: Experience Gate
     * Parses textual seniority levels and numeric ranges ("X-Y", "X to Y", "X+", "X"),
     * falling back to 4 regex extraction patterns on `aboutJob` when `experienceRequired` is empty.
     */
    fun verifyExperience(
        experienceRequired: String,
        aboutJob: String,
        targetExperience: String
    ): Boolean {
        val targetRange = parseExperienceRange(targetExperience) ?: return true

        val explicitRange = parseExperienceRange(experienceRequired)
        val jobRange = explicitRange ?: extractExperienceRangeFromDescription(aboutJob)
            ?: return true // If job states no experience constraint at all, do not falsely reject

        return rangesOverlap(targetRange, jobRange)
    }

    fun parseExperienceRange(raw: String): IntRange? {
        val text = raw.trim().lowercase()
        if (text.isBlank()) return null

        // Range: "1-3 years", "2 - 5 yrs", "1 to 3 years"
        RANGE_REGEX.find(text)?.let { match ->
            val min = match.groupValues[1].toIntOrNull()
            val max = match.groupValues[2].toIntOrNull()
            if (min != null && max != null && min <= max) return min..max
        }

        // Minimum plus: "3+ years", "5+ yrs"
        PLUS_REGEX.find(text)?.let { match ->
            val min = match.groupValues[1].toIntOrNull()
            if (min != null) return min..(min + 10)
        }

        // Single number: "2 years", "3"
        SINGLE_NUMBER_REGEX.find(text)?.let { match ->
            val n = match.groupValues[1].toIntOrNull()
            if (n != null && n in 0..35) {
                return max(0, n - 1)..(n + 2)
            }
        }

        // Seniority keywords
        return when {
            ENTRY_KEYWORDS.any { text.contains(it) } -> 0..2
            MID_KEYWORDS.any { text.contains(it) } -> 2..5
            DIRECTOR_KEYWORDS.any { text.contains(it) } -> 8..25
            SENIOR_KEYWORDS.any { text.contains(it) } -> 5..15
            else -> null
        }
    }

    fun extractExperienceRangeFromDescription(aboutJob: String): IntRange? {
        val text = aboutJob.lowercase()
        if (text.isBlank()) return null

        // Pattern 1: "X-Y years" or "X to Y years" of experience
        JD_PATTERN_1_RANGE.find(text)?.let { m ->
            val low = m.groupValues[1].toIntOrNull()
            val high = m.groupValues[2].toIntOrNull()
            if (low != null && high != null && low <= high && high <= 35) return low..high
        }

        // Pattern 2: "X+ years" / "minimum X years" / "at least X years"
        JD_PATTERN_2_MIN_PLUS.find(text)?.let { m ->
            val low = m.groupValues[1].toIntOrNull()
            if (low != null && low in 0..30) return low..(low + 10)
        }

        // Pattern 3: "experience: X-Y" / "experience of X years"
        JD_PATTERN_3_EXPERIENCE_PREFIX.find(text)?.let { m ->
            val low = m.groupValues[1].toIntOrNull()
            val high = m.groupValues.getOrNull(2)?.toIntOrNull()
            if (low != null) {
                return if (high != null && high >= low) low..high else max(0, low - 1)..(low + 2)
            }
        }

        // Pattern 4: Seniority phrase inside JD ("0-2 years / fresher", "entry level", etc.)
        JD_PATTERN_4_SENIORITY.find(text)?.let { m ->
            return parseExperienceRange(m.value)
        }

        return null
    }

    private fun rangesOverlap(a: IntRange, b: IntRange): Boolean {
        return a.first <= b.last && b.first <= a.last
    }

    private fun containsQaIndicator(text: String): Boolean {
        return QA_INDICATORS.any { indicator -> text.containsWord(indicator) }
    }

    private fun tokenize(text: String): List<String> {
        return text
            .replace(NON_ALNUM_REGEX, " ")
            .split(WHITESPACE_REGEX)
            .map { it.trim() }
            .filter { it.isNotBlank() && it !in STOP_WORDS }
    }

    private fun expandSingleTokenWithSynonyms(token: String): Set<String> {
        val result = mutableSetOf(token)
        ROLE_SYNONYMS[token]?.let { result.addAll(it) }
        ROLE_SYNONYMS.forEach { (key, syns) ->
            if (token in syns) {
                result.add(key)
                result.addAll(syns)
            }
        }
        return result
    }

    private fun expandTokensWithSynonyms(tokens: List<String>): Set<String> {
        val out = mutableSetOf<String>()
        tokens.forEach { out.addAll(expandSingleTokenWithSynonyms(it)) }
        // Multi-word synonym check
        val joined = tokens.joinToString(" ")
        if (joined.contains("quality assurance")) {
            out.addAll(expandSingleTokenWithSynonyms("qa"))
        }
        return out
    }

    private data class LocationVariants(
        val cityKeys: Set<String>,
        val exactAliases: Set<String>,
        val regionAliases: Set<String>
    )

    private fun buildMergedLocationAliases(): Map<String, Pair<List<String>, List<String>>> {
        val map = DEFAULT_INDIAN_CITY_ALIASES.toMutableMap()
        customCityAliases.forEach { (city, aliases) ->
            val key = city.trim().lowercase()
            val cleaned = aliases.map { it.trim().lowercase() }.filter { it.isNotBlank() }
            val existing = map[key]
            if (existing != null) {
                map[key] = (existing.first + cleaned).distinct() to existing.second
            } else {
                map[key] = (listOf(key) + cleaned).distinct() to emptyList()
            }
        }
        return map
    }

    private fun resolveLocationVariants(
        rawLocation: String,
        aliasMap: Map<String, Pair<List<String>, List<String>>>
    ): LocationVariants {
        val cityKeys = mutableSetOf<String>()
        val exact = mutableSetOf<String>()
        val regions = mutableSetOf<String>()

        aliasMap.forEach { (canonicalCity, pair) ->
            val (cityAliases, regionCodes) = pair
            if (cityAliases.any { alias -> rawLocation.containsWord(alias) }) {
                cityKeys.add(canonicalCity)
                exact.addAll(cityAliases)
                regions.addAll(regionCodes)
            }
        }
        return LocationVariants(cityKeys, exact, regions)
    }

    private fun String.containsWord(term: String): Boolean {
        val escaped = Regex.escape(term)
        return Regex("(?<![a-z0-9])$escaped(?![a-z0-9])").containsMatchIn(this)
    }

    companion object {
        private val STOP_WORDS = setOf(
            "and", "or", "for", "with", "jobs", "in", "of", "the", "a", "an", "at"
        )

        private val QA_INDICATORS = listOf(
            "qa", "test", "tester", "testing", "sdet", "quality assurance", "qe", "automation test"
        )

        private val ROLE_SYNONYMS: Map<String, List<String>> = mapOf(
            "qa" to listOf("quality assurance", "testing", "tester", "test", "sdet", "qe"),
            "sdet" to listOf("qa", "quality assurance", "testing", "tester", "test", "automation"),
            "developer" to listOf("engineer", "programmer", "coder", "dev", "swe", "sde"),
            "engineer" to listOf("developer", "programmer", "coder", "swe", "sde"),
            "frontend" to listOf("front-end", "ui", "react", "angular", "vue", "web"),
            "backend" to listOf("back-end", "server", "api", "microservices"),
            "fullstack" to listOf("full-stack", "full stack"),
            "android" to listOf("mobile", "kotlin"),
            "ios" to listOf("mobile", "swift"),
            "devops" to listOf("sre", "site reliability", "platform", "cloud", "infrastructure"),
            "ml" to listOf("machine learning", "ai", "data scientist", "deep learning"),
            "software" to listOf("application", "systems", "product")
        )

        // Map: canonical city -> (city aliases, state/country aliases)
        private val DEFAULT_INDIAN_CITY_ALIASES: Map<String, Pair<List<String>, List<String>>> = mapOf(
            "pune" to (listOf("pune", "pimpri", "chinchwad", "hinjewadi", "kharadi", "baner") to listOf("maharashtra", "mh", "india", "in")),
            "mumbai" to (listOf("mumbai", "navi mumbai", "thane", "bombay") to listOf("maharashtra", "mh", "india", "in")),
            "bangalore" to (listOf("bangalore", "bengaluru", "blr", "whitefield", "electronic city") to listOf("karnataka", "ka", "india", "in")),
            "hyderabad" to (listOf("hyderabad", "secunderabad", "hyd", "cyberabad", "hitec city") to listOf("telangana", "tg", "ts", "india", "in")),
            "chennai" to (listOf("chennai", "madras", "omr") to listOf("tamil nadu", "tn", "india", "in")),
            "noida" to (listOf("noida", "greater noida") to listOf("uttar pradesh", "up", "ncr", "delhi ncr", "india", "in")),
            "gurgaon" to (listOf("gurgaon", "gurugram") to listOf("haryana", "hr", "ncr", "delhi ncr", "india", "in")),
            "delhi" to (listOf("delhi", "new delhi") to listOf("ncr", "delhi ncr", "dl", "india", "in")),
            "kolkata" to (listOf("kolkata", "calcutta") to listOf("west bengal", "wb", "india", "in")),
            "ahmedabad" to (listOf("ahmedabad", "gandhinagar") to listOf("gujarat", "gj", "india", "in"))
        )

        private val NON_ALNUM_REGEX = Regex("[^a-z0-9+]+")
        private val WHITESPACE_REGEX = Regex("\\s+")

        private val RANGE_REGEX = Regex("""(\d{1,2})\s*(?:-|–|—|to)\s*(\d{1,2})""")
        private val PLUS_REGEX = Regex("""(\d{1,2})\s*\+""")
        private val SINGLE_NUMBER_REGEX = Regex("""(?<![\d.])(\d{1,2})(?![\d.])""")

        private val ENTRY_KEYWORDS = listOf("entry", "junior", "intern", "fresher", "graduate", "trainee")
        private val MID_KEYWORDS = listOf("mid", "associate", "intermediate")
        private val SENIOR_KEYWORDS = listOf("senior", "lead", "staff", "principal", "sr")
        private val DIRECTOR_KEYWORDS = listOf("director", "executive", "vp", "head of", "chief")

        // 4 JD extraction patterns
        private val JD_PATTERN_1_RANGE = Regex(
            """(\d{1,2})\s*(?:-|–|—|to)\s*(\d{1,2})\s*\+?\s*(?:years?|yrs?)(?:\s+of)?(?:\s+\w+){0,3}\s*(?:experience|exp)?"""
        )
        private val JD_PATTERN_2_MIN_PLUS = Regex(
            """(?:minimum|min\.?|at\s+least|over)?\s*(\d{1,2})\s*\+?\s*(?:years?|yrs?)\s+(?:of\s+)?(?:\w+\s+){0,3}(?:experience|exp)"""
        )
        private val JD_PATTERN_3_EXPERIENCE_PREFIX = Regex(
            """(?:experience|exp)\s*(?::|of|required)?\s*(\d{1,2})(?:\s*(?:-|–|to)\s*(\d{1,2}))?\s*\+?\s*(?:years?|yrs?)?"""
        )
        private val JD_PATTERN_4_SENIORITY = Regex(
            """\b(?:entry[- ]level|fresher|junior|mid[- ]level|associate|senior|lead|director|executive)\b"""
        )
    }
}
