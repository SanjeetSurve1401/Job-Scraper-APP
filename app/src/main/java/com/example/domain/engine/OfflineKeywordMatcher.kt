package com.example.domain.engine

import com.example.domain.model.JobDomain
import com.example.domain.model.MatchScoreResult
import kotlin.math.roundToInt

/**
 * Free, zero-API-call on-device CV-to-Job keyword & skill match scorer.
 * Produces deterministic 1–10 match scores with matched-skill explanations so Scrape Only mode
 * ranks jobs immediately in the Matches tab with zero network traffic and zero HTTP 429 risk.
 */
object OfflineKeywordMatcher {

    private val STOP_WORDS = setOf(
        "the", "and", "for", "with", "that", "this", "from", "your", "have", "will", "are", "was",
        "were", "been", "being", "about", "into", "over", "after", "under", "between", "through",
        "during", "before", "above", "below", "work", "working", "team", "role", "position", "company",
        "experience", "years", "year", "yrs", "skills", "skill", "strong", "good", "excellent",
        "knowledge", "ability", "using", "based", "including", "required", "preferred", "responsibilities",
        "requirements", "looking", "seeking", "join", "build", "building", "develop", "developing",
        "engineer", "engineering", "software", "senior", "junior", "associate", "lead", "intern",
        "pune", "india", "remote", "hybrid", "onsite", "full", "time", "job", "jobs", "apply", "must"
    )

    private val TECH_SKILL_LEXICON = listOf(
        // QA / Testing
        "selenium", "playwright", "cypress", "appium", "restassured", "rest assured", "postman",
        "jmeter", "testng", "junit", "cucumber", "bdd", "tdd", "qa", "sdet", "manual testing",
        "automation testing", "api testing", "regression testing", "smoke testing", "sanity testing",
        "functional testing", "performance testing", "load testing", "security testing", "mobile testing",
        "uat", "stlc", "sdlc", "bug tracking", "defect", "test cases", "test plan", "test automation",
        "jira", "testrail", "zephyr", "xray", "bugzilla", "soapui", "charles", "burp", "k6", "gatling",
        "katalon", "robot framework", "pytest", "mocha", "chai", "jest", "vitest", "espresso", "xcuitest",
        // Languages
        "java", "kotlin", "python", "javascript", "typescript", "c#", "csharp", "c++", "go", "golang",
        "rust", "ruby", "php", "swift", "dart", "scala", "groovy", "bash", "shell", "sql", "html", "css",
        // Web / Mobile / Backend
        "android", "ios", "flutter", "react native", "jetpack compose", "react", "angular", "vue",
        "next.js", "nextjs", "node.js", "nodejs", "express", "spring", "spring boot", "django", "flask",
        "fastapi", "graphql", "rest", "microservices", "kafka", "rabbitmq", "redis", "elasticsearch",
        // Databases
        "mysql", "postgresql", "postgres", "mongodb", "sqlite", "oracle", "dynamodb", "firebase", "firestore",
        // DevOps / Cloud / CI-CD
        "git", "github", "gitlab", "bitbucket", "jenkins", "github actions", "ci/cd", "cicd", "docker",
        "kubernetes", "k8s", "aws", "azure", "gcp", "terraform", "ansible", "linux", "unix", "maven", "gradle",
        // Agile & Data
        "agile", "scrum", "kanban", "confluence", "figma", "power bi", "tableau", "excel", "pandas",
        "numpy", "spark", "hadoop", "tensorflow", "pytorch", "machine learning", "llm", "ai"
    )

    private val TOKEN_REGEX = Regex("""[a-z0-9+#.]{2,}""")

    fun scoreJob(
        cvText: String,
        job: JobDomain,
        targetRole: String = ""
    ): MatchScoreResult {
        val cvLower = cvText.lowercase()
        val jobTitleLower = job.title.lowercase()
        val jobBodyLower = "${job.title} ${job.aboutJob}".lowercase()
        val roleLower = targetRole.lowercase()

        // 1. Curated technical skill matching
        val cvSkills = if (cvLower.isNotBlank()) {
            TECH_SKILL_LEXICON.filter { containsTerm(cvLower, it) }.toSet()
        } else {
            emptySet()
        }
        val jdSkills = TECH_SKILL_LEXICON.filter { containsTerm(jobBodyLower, it) }.toSet()
        val matchedSkills = (cvSkills intersect jdSkills).toList().sorted()
        val missingSkills = (jdSkills - cvSkills).toList().sorted()

        // 2. Role/title token alignment
        val roleSource = roleLower.ifBlank { extractTopRoleLine(cvLower) }
        val roleTokens = tokenizeMeaningful(roleSource)
        val titleTokens = tokenizeMeaningful(jobTitleLower)
        val bodyTokens = tokenizeMeaningful(jobBodyLower)

        val titleOverlapRatio = if (roleTokens.isNotEmpty()) {
            val hits = roleTokens.count { tok ->
                tok in titleTokens || jobTitleLower.contains(tok)
            }
            hits.toDouble() / roleTokens.size.toDouble()
        } else {
            0.5
        }

        // 3. Skill overlap ratio (falls back to general meaningful token overlap when JD has few lexicon hits)
        val skillRatio = when {
            jdSkills.isNotEmpty() && cvSkills.isNotEmpty() -> {
                matchedSkills.size.toDouble() / jdSkills.size.toDouble()
            }
            cvLower.isNotBlank() && bodyTokens.isNotEmpty() -> {
                val cvTokens = tokenizeMeaningful(cvLower)
                val shared = (cvTokens intersect bodyTokens).size
                (shared.toDouble() / minOf(bodyTokens.size, 25).coerceAtLeast(1)).coerceIn(0.0, 1.0)
            }
            else -> titleOverlapRatio
        }

        // 4. Calibrate composite score (1..10)
        val isSparseJd = job.aboutJob.trim().length < 80
        val composite = if (isSparseJd) {
            // When LinkedIn/Glassdoor card had a short snippet, lean on title alignment + any detected skills
            (titleOverlapRatio * 0.70) + (skillRatio * 0.30)
        } else {
            (titleOverlapRatio * 0.35) + (skillRatio * 0.65)
        }

        // Boost slightly when 4+ strong technical skills match directly
        val strongMatchBonus = when {
            matchedSkills.size >= 6 -> 0.14
            matchedSkills.size >= 4 -> 0.08
            matchedSkills.size >= 2 -> 0.04
            else -> 0.0
        }

        val calibratedScore = (1.5 + ((composite + strongMatchBonus).coerceIn(0.0, 1.0) * 8.5))
            .roundToInt()
            .coerceIn(1, 10)

        val explanation = buildString {
            append("Offline Match (0 AI calls)")
            if (matchedSkills.isNotEmpty()) {
                append(" • Matched: ")
                append(matchedSkills.take(6).joinToString(", "))
            } else if (titleOverlapRatio >= 0.5) {
                append(" • Strong title alignment with '${targetRole.ifBlank { job.title }}'")
            } else {
                append(" • Low keyword overlap with active CV")
            }
            if (missingSkills.isNotEmpty() && matchedSkills.size < 5) {
                append(" • Missing: ")
                append(missingSkills.take(3).joinToString(", "))
            }
        }

        return MatchScoreResult(
            score = calibratedScore,
            explanation = explanation,
            inputTokens = 0,
            outputTokens = 0,
            costUsd = 0.0
        )
    }

    fun extractKeywordBreakdown(cvText: String, jobText: String): Pair<List<String>, List<String>> {
        val cvLower = cvText.lowercase()
        val jobLower = jobText.lowercase()
        val cvSkills = if (cvLower.isNotBlank()) {
            TECH_SKILL_LEXICON.filter { containsTerm(cvLower, it) }.toSet()
        } else {
            emptySet()
        }
        val jdSkills = TECH_SKILL_LEXICON.filter { containsTerm(jobLower, it) }.toSet()
        val matched = (cvSkills intersect jdSkills).toList().sorted()
        val missing = (jdSkills - cvSkills).toList().sorted()
        return matched to missing
    }

    private fun extractTopRoleLine(cvLower: String): String {
        return cvLower.lineSequence()
            .map { it.trim() }
            .filter { it.length in 6..80 }
            .take(3)
            .joinToString(" ")
    }

    private fun tokenizeMeaningful(text: String): Set<String> {
        return TOKEN_REGEX.findAll(text)
            .map { it.value.trim('.') }
            .filter { it.length >= 2 && it !in STOP_WORDS && !it.all(Char::isDigit) }
            .toSet()
    }

    private fun containsTerm(haystack: String, term: String): Boolean {
        val escaped = Regex.escape(term)
        return Regex("(?<![a-z0-9])$escaped(?![a-z0-9])").containsMatchIn(haystack)
    }
}
