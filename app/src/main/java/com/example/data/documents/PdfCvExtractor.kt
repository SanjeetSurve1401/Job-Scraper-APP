package com.example.data.documents

import android.content.Context
import android.net.Uri
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

data class ExtractedCvDraft(
    val rawText: String,
    val detectedName: String,
    val detectedEmail: String,
    val detectedPhone: String,
    val detectedLinkedin: String,
    val detectedGithub: String,
    val detectedLocation: String = "",
    val detectedHeadline: String = "",
    val detectedEducation: String = "",
    val detectedCertifications: String = ""
)

@Singleton
class PdfCvExtractor @Inject constructor(
    @ApplicationContext private val context: Context
) {

    suspend fun extractFromPdfUri(uri: Uri): ExtractedCvDraft = withContext(Dispatchers.IO) {
        val rawText = context.contentResolver.openInputStream(uri)?.use { stream ->
            PDDocument.load(stream).use { doc ->
                PDFTextStripper().apply {
                    sortByPosition = true
                }.getText(doc)
            }
        }?.trim().orEmpty()

        parseMetadata(rawText)
    }

    fun parseProfileMetadata(rawText: String): ExtractedCvDraft = parseMetadata(rawText)

    companion object {
        private val EMAIL_REGEX = Regex("""[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}""")
        private val PHONE_CANDIDATE_REGEX = Regex("""(?:\+?\d{1,3}[\s.-]?)?(?:\(?\d{2,5}\)?[\s.-]?)?\d{3,5}[\s.-]?\d{3,5}(?:[\s.-]?\d{1,4})?""")
        private val LINKEDIN_REGEX = Regex("""(?:https?://)?(?:www\.)?linkedin\.com/in/[A-Za-z0-9_.-]+/?""", RegexOption.IGNORE_CASE)
        private val GITHUB_REGEX = Regex("""(?:https?://)?(?:www\.)?github\.com/[A-Za-z0-9_.-]+/?""", RegexOption.IGNORE_CASE)
        private val PIN_OR_ZIP_REGEX = Regex("""\b\d{5,6}\b""")
        private val LABELED_LOCATION_REGEX = Regex(
            """(?i)^(?:current\s+location|location|address|city|residence|based\s+in|hometown)\s*[:\-–]\s*(.+)$"""
        )

        private val SECTION_HEADERS_EDUCATION = setOf(
            "education", "educational qualification", "educational qualifications",
            "academic", "academics", "academic background", "academic qualification",
            "academic qualifications", "qualifications", "qualification", "degrees"
        )

        private val SECTION_HEADERS_CERTIFICATIONS = setOf(
            "certifications", "certification", "certificates", "certificate",
            "technical certifications", "technical certificates",
            "licenses & certifications", "licenses and certifications", "licenses",
            "certifications & licenses", "certifications and licenses",
            "licenses & certificates", "licenses and certificates",
            "courses & certifications", "courses and certifications",
            "online courses & certifications", "online courses and certifications",
            "training & certifications", "training and certifications",
            "certifications & courses", "certifications and courses", "certifications courses",
            "certifications & training", "certifications and training",
            "awards & certifications", "awards and certifications",
            "honors & certifications", "certifications & honors",
            "achievements & certifications", "certifications & achievements",
            "credentials", "credentials & certifications",
            "professional certifications", "professional certificates",
            "accredited certifications", "courses", "courses & certificates"
        )

        private val ALL_MAJOR_SECTION_HEADERS = SECTION_HEADERS_EDUCATION + SECTION_HEADERS_CERTIFICATIONS + setOf(
            "summary", "professional summary", "profile", "career summary", "objective", "career objective",
            "about", "about me", "experience", "work experience", "professional experience", "employment",
            "employment history", "career history", "internships", "internship",
            "skills", "technical skills", "core skills", "key skills", "core competencies", "technologies",
            "projects", "key projects", "personal projects", "academic projects", "selected projects",
            "achievements", "awards", "honors", "awards & honors", "awards and honors",
            "honors & awards", "honors and awards", "awards & achievements", "awards and achievements",
            "rewards & recognition", "accomplishments",
            "languages", "interests", "hobbies", "extracurricular", "extra-curricular activities",
            "activities", "volunteer",
            "publications", "patents", "references", "declaration", "personal details", "personal information",
            "contact", "contact details", "contact information", "links"
        )

        private val ADDRESS_KEYWORDS = setOf(
            "road", "rd", "street", "st", "lane", "nagar", "colony", "sector", "flat", "apt",
            "apartment", "plot", "marg", "chowk", "chawl", "building", "bldg", "phase", "block",
            "dist", "district", "tal", "taluka", "tehsil", "post", "pin", "pincode", "zip",
            "near", "opp", "opposite", "behind", "society", "park", "vihar", "enclave", "layout",
            "extension", "cross", "main", "address", "location"
        )

        private val KNOWN_LOCATIONS = setOf(
            // Indian states & union territories
            "maharashtra", "karnataka", "telangana", "tamil nadu", "tamilnadu", "gujarat", "rajasthan",
            "kerala", "delhi", "new delhi", "uttar pradesh", "madhya pradesh", "west bengal", "punjab",
            "haryana", "bihar", "odisha", "assam", "jharkhand", "chhattisgarh", "uttarakhand", "goa",
            "himachal pradesh", "andhra pradesh", "chandigarh", "puducherry",
            // Major & regional Indian cities
            "mumbai", "navi mumbai", "thane", "kalyan", "dombivli", "pune", "pimpri", "chinchwad",
            "nashik", "nagpur", "kolhapur", "satara", "sangli", "ratnagiri", "sindhudurg", "raigad",
            "solapur", "aurangabad", "chhatrapati sambhajinagar", "jalgaon", "amravati", "akola",
            "nanded", "latur", "ahmednagar", "panvel", "alibag", "chiplun", "karad", "baramati",
            "bengaluru", "bangalore", "hyderabad", "chennai", "coimbatore", "madurai", "mysuru", "mysore",
            "mangaluru", "mangalore", "hubli", "belgaum", "belagavi", "noida", "greater noida",
            "gurgaon", "gurugram", "faridabad", "ghaziabad", "kolkata", "howrah", "ahmedabad",
            "surat", "vadodara", "rajkot", "gandhinagar", "jaipur", "udaipur", "jodhpur", "indore",
            "bhopal", "kochi", "cochin", "thiruvananthapuram", "trivandrum", "kozhikode",
            "visakhapatnam", "vizag", "vijayawada", "bhubaneswar", "patna", "ranchi", "lucknow",
            "kanpur", "dehradun", "mohali", "ludhiana", "amritsar", "guwahati", "panaji", "margao",
            // Global countries & hubs
            "india", "usa", "united states", "uk", "united kingdom", "canada", "germany", "australia",
            "singapore", "uae", "dubai", "ireland", "netherlands", "london", "new york", "san francisco",
            "seattle", "austin", "toronto", "vancouver", "berlin", "sydney", "melbourne"
        )

        private val ROLE_KEYWORDS = setOf(
            "engineer", "developer", "tester", "qa", "sdet", "quality", "automation", "manual",
            "analyst", "architect", "manager", "lead", "consultant", "designer", "scientist",
            "specialist", "administrator", "devops", "sre", "android", "ios", "mobile", "web",
            "frontend", "backend", "fullstack", "full-stack", "software", "data", "cloud",
            "security", "cybersecurity", "product", "scrum", "intern", "trainee", "associate",
            "programmer", "technician", "support", "system", "network", "database", "ml", "ai"
        )

        private val HEADER_NOISE_WORDS = setOf(
            "resume", "curriculum vitae", "cv", "bio-data", "biodata", "profile"
        )

        fun parseMetadata(rawText: String): ExtractedCvDraft {
            if (rawText.isBlank()) {
                return ExtractedCvDraft("", "", "", "", "", "")
            }

            val normalizedLines = rawText
                .replace("\r\n", "\n")
                .replace('\r', '\n')
                .lines()
                .map { it.replace('\u00A0', ' ').trim() }
                .filter { it.isNotBlank() }

            val email = EMAIL_REGEX.find(rawText)?.value.orEmpty()
            val phone = extractBestPhone(rawText)
            val linkedin = LINKEDIN_REGEX.find(rawText)?.value.orEmpty()
            val github = GITHUB_REGEX.find(rawText)?.value.orEmpty()

            // Isolate header lines before the first major section heading
            val headerLines = mutableListOf<String>()
            for (line in normalizedLines) {
                if (headerLines.size >= 12) break
                if (headerLines.isNotEmpty() && isMajorSectionHeading(line)) break
                headerLines.add(line)
            }

            // 1. Extract Name cleanly and capture any trailing address/contact split from the same line
            val (detectedName, nameLineRemainders) = extractNameAndRemainders(headerLines)

            // 2. Extract Current City / Location (strictly from candidate CV header or labeled address lines)
            val detectedLocation = extractLocation(
                headerLines = headerLines,
                extraCandidates = nameLineRemainders,
                allLines = normalizedLines,
                detectedName = detectedName
            )

            // 3. Extract Target Headline
            val detectedHeadline = extractHeadline(
                headerLines = headerLines,
                extraCandidates = nameLineRemainders,
                allLines = normalizedLines,
                detectedName = detectedName,
                detectedLocation = detectedLocation
            )

            // 4. Extract Education Summary & Certifications from dedicated resume sections
            val detectedEducation = extractEducationSummary(normalizedLines)
            val detectedCertifications = extractCertifications(normalizedLines)

            return ExtractedCvDraft(
                rawText = rawText,
                detectedName = detectedName,
                detectedEmail = email,
                detectedPhone = phone,
                detectedLinkedin = linkedin,
                detectedGithub = github,
                detectedLocation = detectedLocation,
                detectedHeadline = detectedHeadline,
                detectedEducation = detectedEducation,
                detectedCertifications = detectedCertifications
            )
        }

        private fun extractBestPhone(text: String): String {
            return PHONE_CANDIDATE_REGEX.findAll(text)
                .map { it.value.trim() }
                .firstOrNull { candidate ->
                    val digits = candidate.filter(Char::isDigit)
                    // Avoid capturing 6-digit PINs or 4-8 digit year ranges like 2020-2024
                    digits.length in 10..15 && !candidate.matches(Regex("""\d{4}\s*[-–]\s*\d{4}"""))
                }
                .orEmpty()
        }

        private fun extractNameAndRemainders(headerLines: List<String>): Pair<String, List<String>> {
            val remainders = mutableListOf<String>()

            for (rawLine in headerLines.take(5)) {
                val cleanLine = rawLine.trim()
                if (cleanLine.lowercase() in HEADER_NOISE_WORDS) continue
                if (isMajorSectionHeading(cleanLine)) continue
                if (LABELED_LOCATION_REGEX.matches(cleanLine)) continue

                // Split line on pipes, bullets, tabs, em-dashes, or multi-space column gaps
                val segments = splitHeaderSegments(cleanLine)
                if (segments.isEmpty()) continue

                val firstSeg = stripContactTokens(segments.first())
                val trailingSegments = segments.drop(1)

                // Check if first segment itself merges Name + Address/City (via comma or inline known city)
                val (namePart, inlineRemainder) = separateNameFromInlineAddress(firstSeg)
                if (isValidPersonName(namePart)) {
                    if (inlineRemainder.isNotBlank()) remainders.add(inlineRemainder)
                    remainders.addAll(trailingSegments)
                    return normalizePersonName(namePart) to remainders
                }
            }

            // Fallback: first short clean line with no digits/emails/URLs
            val fallback = headerLines.firstOrNull { line ->
                val cleaned = stripContactTokens(line)
                cleaned.length in 3..42 &&
                    !cleaned.contains("@") &&
                    !cleaned.contains("http", ignoreCase = true) &&
                    cleaned.none(Char::isDigit) &&
                    cleaned.lowercase() !in HEADER_NOISE_WORDS &&
                    !looksLikeLocation(cleaned)
            }.orEmpty()

            return normalizePersonName(fallback) to remainders
        }

        private fun separateNameFromInlineAddress(segment: String): Pair<String, String> {
            val trimmed = segment.trim().trim(',', '-', '–', '|', '•')
            if (trimmed.isBlank()) return "" to ""

            // Case 1: "Sanjeet Surve, Ratnagiri, Maharashtra" or "Sanjeet Surve, Flat 12, ..."
            val commaIdx = trimmed.indexOf(',')
            if (commaIdx in 3..35) {
                val left = trimmed.substring(0, commaIdx).trim()
                val right = trimmed.substring(commaIdx + 1).trim()
                if (isValidPersonName(left) && (looksLikeLocation(right) || right.any(Char::isDigit))) {
                    return left to right
                }
            }

            // Case 2: "Sanjeet Surve - Software QA Engineer" or "Sanjeet Surve - Ratnagiri, India"
            val dashMatch = Regex("""\s+[-–—]\s+""").find(trimmed)
            if (dashMatch != null) {
                val left = trimmed.substring(0, dashMatch.range.first).trim()
                val right = trimmed.substring(dashMatch.range.last + 1).trim()
                if (isValidPersonName(left)) {
                    return left to right
                }
            }

            // Case 3: Space-separated merge like "Sanjeet Surve Ratnagiri, Maharashtra" or "Sanjeet Surve Pune India"
            val words = trimmed.split(Regex("""\s+"""))
            if (words.size >= 3) {
                for (splitAt in 2..minOf(3, words.size - 1)) {
                    val leftCandidate = words.take(splitAt).joinToString(" ")
                    val rightCandidate = words.drop(splitAt).joinToString(" ")
                    if (isValidPersonName(leftCandidate) &&
                        (looksLikeLocation(rightCandidate) || looksLikeHeadline(rightCandidate) || rightCandidate.any(Char::isDigit))
                    ) {
                        return leftCandidate to rightCandidate
                    }
                }
            }

            return trimmed to ""
        }

        private fun isValidPersonName(candidate: String): Boolean {
            val cleaned = candidate.trim()
            if (cleaned.length !in 3..42) return false
            if (cleaned.any(Char::isDigit)) return false
            if (cleaned.contains("@") || cleaned.contains("http", ignoreCase = true)) return false
            val lower = cleaned.lowercase()
            if (lower in HEADER_NOISE_WORDS) return false
            if (isMajorSectionHeading(cleaned)) return false

            val words = cleaned.split(Regex("""\s+""")).filter { it.isNotBlank() }
            if (words.size !in 2..4) return false

            // Every word should look like a name token (letters, apostrophe, dot for middle initial)
            val allNameTokens = words.all { word ->
                word.matches(Regex("""[A-Za-z][A-Za-z'.-]{0,20}"""))
            }
            if (!allNameTokens) return false

            // Reject if it contains role keywords, address keywords, or location names
            val lowerWords = words.map { it.lowercase().trimEnd('.', ',') }
            if (lowerWords.any { it in ROLE_KEYWORDS || it in ADDRESS_KEYWORDS || it in KNOWN_LOCATIONS }) {
                return false
            }
            return true
        }

        private fun normalizePersonName(name: String): String {
            val cleaned = name.trim().replace(Regex("""\s+"""), " ")
            if (cleaned.isBlank()) return ""
            // Convert ALL CAPS names like "SANJEET SURVE" to clean Title Case
            val letters = cleaned.filter(Char::isLetter)
            return if (letters.isNotEmpty() && letters.all(Char::isUpperCase)) {
                cleaned.split(" ").joinToString(" ") { part ->
                    part.lowercase().replaceFirstChar { it.titlecase() }
                }
            } else {
                cleaned
            }
        }

        private fun extractLocation(
            headerLines: List<String>,
            extraCandidates: List<String>,
            allLines: List<String>,
            detectedName: String
        ): String {
            // Priority 1: Explicit labeled address/location anywhere in top 20 lines or Personal Details
            for (line in allLines.take(25) + extractSectionLines(allLines, setOf("personal details", "personal information", "contact", "contact details"))) {
                val match = LABELED_LOCATION_REGEX.find(line)
                if (match != null) {
                    val value = cleanLocationSegment(match.groupValues[1], detectedName)
                    if (value.isNotBlank()) return value
                }
            }

            // Priority 2: Segments split from header lines (including remainders stripped from the Name line!)
            val headerCandidates = buildList {
                addAll(extraCandidates)
                headerLines.forEach { addAll(splitHeaderSegments(it)) }
            }

            // First pass: high-confidence location segments (known city/state/country or PIN/ZIP + comma)
            for (rawSeg in headerCandidates) {
                val seg = cleanLocationSegment(rawSeg, detectedName)
                if (seg.isBlank()) continue
                if (looksLikeLocation(seg) && !looksLikeHeadline(seg)) {
                    return seg
                }
            }

            // Second pass: allow segments that still have a known location token even with address words
            for (rawSeg in headerCandidates) {
                val seg = cleanLocationSegment(rawSeg, detectedName)
                if (seg.isBlank()) continue
                if (containsKnownLocation(seg)) {
                    return seg
                }
            }

            return ""
        }

        private fun cleanLocationSegment(raw: String, detectedName: String): String {
            var s = raw
                .replace(EMAIL_REGEX, " ")
                .replace(LINKEDIN_REGEX, " ")
                .replace(GITHUB_REGEX, " ")
                .replace(Regex("""https?://\S+""", RegexOption.IGNORE_CASE), " ")
            // Strip valid 10+ digit phone numbers without removing 6-digit PIN codes
            for (phoneMatch in PHONE_CANDIDATE_REGEX.findAll(s).toList().reversed()) {
                val digits = phoneMatch.value.filter(Char::isDigit)
                if (digits.length >= 10) {
                    s = s.removeRange(phoneMatch.range)
                }
            }
            if (detectedName.isNotBlank() && s.startsWith(detectedName, ignoreCase = true)) {
                s = s.substring(detectedName.length)
            }
            // Strip leading emojis / icons / punctuation / labels
            s = s.replace(Regex("""^[\p{So}\p{Cn}\s,:;|•·\-–—]+"""), "")
                .replace(Regex("""[\p{So}\p{Cn}\s,:;|•·\-–—]+$"""), "")
                .replace(Regex("""(?i)^(?:location|address|city|current\s+location|based\s+in)\s*[:\-–]\s*"""), "")
                .replace(Regex("""\s+"""), " ")
                .trim()
            if (s.length !in 3..90) return ""
            return s
        }

        private fun looksLikeLocation(text: String): Boolean {
            if (text.length !in 3..90) return false
            if (text.contains("@") || text.contains("http", ignoreCase = true)) return false
            if (containsKnownLocation(text)) return true
            val lower = text.lowercase()
            val tokens = lower.split(Regex("""[\s,.\-/]+""")).filter { it.isNotBlank() }
            if (tokens.any { it in ADDRESS_KEYWORDS }) return true
            if (PIN_OR_ZIP_REGEX.containsMatchIn(text) && text.any(Char::isLetter)) return true
            // Pattern like "City, ST" or "City, State" (short 2-part comma string without role keywords)
            val commaParts = text.split(",").map { it.trim() }.filter { it.isNotBlank() }
            if (commaParts.size in 2..3 &&
                commaParts.all { it.length in 2..28 && it.none(Char::isDigit) } &&
                tokens.none { it in ROLE_KEYWORDS }
            ) {
                return true
            }
            return false
        }

        private fun containsKnownLocation(text: String): Boolean {
            val lower = text.lowercase()
            return KNOWN_LOCATIONS.any { loc ->
                val escaped = Regex.escape(loc)
                Regex("""(?<![a-z])$escaped(?![a-z])""").containsMatchIn(lower)
            }
        }

        private fun extractHeadline(
            headerLines: List<String>,
            extraCandidates: List<String>,
            allLines: List<String>,
            detectedName: String,
            detectedLocation: String
        ): String {
            // Check header lines & remainders first for a crisp role/title line
            val candidates = buildList {
                addAll(extraCandidates)
                headerLines.forEach { line ->
                    // Keep full pipe-joined headline if the whole line looks like a role subtitle (e.g. "Software QA Engineer | Automation & API Testing")
                    val stripped = stripContactTokens(line)
                    if (stripped.isNotBlank() &&
                        !stripped.equals(detectedName, ignoreCase = true) &&
                        !stripped.equals(detectedLocation, ignoreCase = true) &&
                        looksLikeHeadline(stripped) &&
                        stripped.length <= 85
                    ) {
                        add(stripped)
                    }
                    addAll(splitHeaderSegments(line))
                }
            }

            for (raw in candidates) {
                val cleaned = stripContactTokens(raw)
                    .trim(',', '|', '•', '·', '-', '–', ' ')
                if (cleaned.length !in 4..85) continue
                if (cleaned.equals(detectedName, ignoreCase = true)) continue
                if (detectedLocation.isNotBlank() && cleaned.equals(detectedLocation, ignoreCase = true)) continue
                if (isMajorSectionHeading(cleaned)) continue
                if (looksLikeHeadline(cleaned) && !looksLikeLocation(cleaned)) {
                    return cleaned
                }
            }

            // Fallback: inspect first line of SUMMARY or EXPERIENCE for a role title
            val summaryLines = extractSectionLines(
                allLines,
                setOf("summary", "professional summary", "profile", "objective", "career objective")
            )
            val summaryFirst = summaryLines.firstOrNull().orEmpty()
            val roleFromSummary = Regex(
                """(?i)^(?:detail-oriented|results-driven|motivated|experienced|dedicated|passionate)?\s*([A-Z][A-Za-z/&+\- ]{3,45}?\b(?:Engineer|Developer|Tester|Analyst|Architect|Manager|Lead|Consultant|Designer|Scientist|Specialist|SDET|Intern))\b"""
            ).find(summaryFirst)?.groupValues?.get(1)?.trim()
            if (!roleFromSummary.isNullOrBlank()) {
                return roleFromSummary
            }

            val expLines = extractSectionLines(
                allLines,
                setOf("experience", "work experience", "professional experience", "employment")
            )
            for (line in expLines.take(4)) {
                val seg = splitHeaderSegments(line).firstOrNull()?.trim().orEmpty()
                if (seg.length in 5..65 && looksLikeHeadline(seg)) {
                    return seg
                }
            }

            return ""
        }

        private fun looksLikeHeadline(text: String): Boolean {
            if (text.length !in 4..90) return false
            if (text.contains("@") || text.contains("http", ignoreCase = true)) return false
            if (text.count { it.isDigit() } > 3) return false
            val words = text.lowercase().split(Regex("""[\s,;/|•&()\-]+""")).filter { it.isNotBlank() }
            if (words.size > 12) return false
            return words.any { it in ROLE_KEYWORDS }
        }

        private fun extractEducationSummary(allLines: List<String>): String {
            val lines = extractSectionLines(allLines, SECTION_HEADERS_EDUCATION)
                .map { cleanBulletPrefix(it) }
                .filter { it.length >= 3 }
            if (lines.isEmpty()) return ""

            val condensed = mutableListOf<String>()
            var charBudget = 0
            for (line in lines.take(6)) {
                if (charBudget + line.length > 280 && condensed.isNotEmpty()) break
                condensed.add(line)
                charBudget += line.length + 3
            }
            return condensed.joinToString("\n")
        }

        private fun extractCertifications(allLines: List<String>): String {
            val sectionLines = extractSectionLines(allLines, SECTION_HEADERS_CERTIFICATIONS)
            if (sectionLines.isEmpty()) return ""

            val candidates = mutableListOf<String>()
            for (rawLine in sectionLines) {
                val cleanedLine = cleanBulletPrefix(rawLine)
                if (cleanedLine.length < 3) continue
                // Skip obvious education/GPA/degree lines that could bleed in a 2-column PDF
                if (looksLikeEducationOnlyLine(cleanedLine)) continue

                // Split pipe / semicolon / bullet separated inline certifications on the same line
                val primaryParts = cleanedLine.split(Regex("""\s*[|•·▪;]\s*"""))
                    .map { cleanBulletPrefix(it) }
                    .filter { it.length >= 3 }

                for (part in primaryParts) {
                    val commaChunks = splitSafeCommaCertifications(part)
                    candidates.addAll(commaChunks)
                }
            }

            if (candidates.isEmpty()) return ""

            val seen = LinkedHashSet<String>()
            val deduped = mutableListOf<String>()
            var charBudget = 0
            for (item in candidates) {
                val normalized = item.trim().trimEnd(',', ';', '|', '-').replace(Regex("""\s+"""), " ")
                if (normalized.length < 3) continue
                val key = normalized.lowercase()
                if (key in seen) continue
                if (charBudget + normalized.length > 1400 && deduped.isNotEmpty()) break
                if (deduped.size >= 20) break
                seen.add(key)
                deduped.add(normalized)
                charBudget += normalized.length + 1
            }
            return deduped.joinToString("\n")
        }

        private fun splitSafeCommaCertifications(text: String): List<String> {
            val parts = text.split(",").map { it.trim() }.filter { it.isNotBlank() }
            if (parts.size <= 1) return listOf(text)
            // Keep as one entry if comma separates issuer/year like "AWS Cloud Practitioner, Amazon, 2024"
            val hasYearOrShortIssuer = parts.any { p ->
                p.matches(Regex("""\d{4}""")) || p.length <= 10
            }
            return if (!hasYearOrShortIssuer && parts.all { it.length >= 8 && it.split(Regex("""\s+""")).size >= 2 }) {
                parts
            } else {
                listOf(text)
            }
        }

        private fun looksLikeEducationOnlyLine(line: String): Boolean {
            val lower = line.lowercase()
            return Regex("""\b(cgpa|sgpa|gpa|percentage|b\.?tech|b\.?e\.?|m\.?tech|m\.?sc|b\.?sc|bachelor of|master of|high school|hsc|ssc)\b""")
                .containsMatchIn(lower)
        }

        private fun extractSectionLines(allLines: List<String>, targetHeaders: Set<String>): List<String> {
            val result = mutableListOf<String>()
            var capturing = false
            for (line in allLines) {
                val normalizedHeading = normalizeHeadingKey(line)
                if (!capturing) {
                    if (isHeadingLine(line) && normalizedHeading in targetHeaders) {
                        capturing = true
                    } else {
                        // Also check multi-column merged lines like "SKILLS    CERTIFICATIONS"
                        val segments = splitHeaderSegments(line)
                        val matchedSegIdx = segments.indexOfFirst { seg ->
                            isHeadingLine(seg) && normalizeHeadingKey(seg) in targetHeaders
                        }
                        if (matchedSegIdx >= 0) {
                            capturing = true
                        } else {
                            // Also handle inline heading like "Certifications: ISTQB CTFL, AWS CCP"
                            val colonIdx = line.indexOf(':')
                            if (colonIdx in 3..42) {
                                val prefixKey = normalizeHeadingKey(line.substring(0, colonIdx))
                                if (prefixKey in targetHeaders) {
                                    val inlineContent = line.substring(colonIdx + 1).trim()
                                    if (inlineContent.isNotBlank()) result.add(inlineContent)
                                    capturing = true
                                }
                            }
                        }
                    }
                } else {
                    if (isMajorSectionHeading(line)) {
                        if (normalizedHeading !in targetHeaders) break
                    } else {
                        // Also check if a multi-column line begins a new major section in one of its segments
                        val segments = splitHeaderSegments(line)
                        if (segments.size >= 2 && segments.any { isMajorSectionHeading(it) && normalizeHeadingKey(it) !in targetHeaders }) {
                            val certSeg = segments.firstOrNull { !isMajorSectionHeading(it) }
                            if (!certSeg.isNullOrBlank() && segments.indexOf(certSeg) < segments.indexOfFirst { isMajorSectionHeading(it) }) {
                                result.add(certSeg)
                            }
                            break
                        }
                        result.add(line)
                    }
                }
            }
            return result
        }

        private fun isMajorSectionHeading(line: String): Boolean {
            if (!isHeadingLine(line)) return false
            val key = normalizeHeadingKey(line)
            return key in ALL_MAJOR_SECTION_HEADERS
        }

        private fun isHeadingLine(line: String): Boolean {
            val trimmed = line.trim().trimEnd(':', '-', '–', '—')
            if (trimmed.length !in 3..58) return false
            if (trimmed.contains("@") || trimmed.contains("http", ignoreCase = true)) return false
            val wordCount = trimmed.split(Regex("""\s+""")).size
            return wordCount <= 6
        }

        private fun normalizeHeadingKey(line: String): String {
            return line
                .trim()
                .replace(Regex("""^[\p{So}\p{Cn}•·▪\-*\d.)\s]+"""), "")
                .trimEnd(':', '-', '–', '—', ' ')
                .lowercase()
                .replace("/", " & ")
                .replace(Regex("""\s*&\s*"""), " & ")
                .replace(Regex("""\s+"""), " ")
        }

        private fun splitHeaderSegments(line: String): List<String> {
            return line
                .split(Regex("""\s*[|•·▪]\s*|\t+|\s{2,}"""))
                .map { it.trim() }
                .filter { it.isNotBlank() }
        }

        private fun stripContactTokens(text: String): String {
            var s = text
                .replace(EMAIL_REGEX, " ")
                .replace(LINKEDIN_REGEX, " ")
                .replace(GITHUB_REGEX, " ")
                .replace(Regex("""https?://\S+""", RegexOption.IGNORE_CASE), " ")
            for (phoneMatch in PHONE_CANDIDATE_REGEX.findAll(s).toList().reversed()) {
                if (phoneMatch.value.filter(Char::isDigit).length >= 10) {
                    s = s.removeRange(phoneMatch.range)
                }
            }
            return s
                .replace(Regex("""[\p{So}\p{Cn}]"""), " ")
                .replace(Regex("""\s+"""), " ")
                .trim(' ', '|', '•', '·', '-', '–', ',', ':')
        }

        private fun cleanBulletPrefix(line: String): String {
            return line
                .replace(Regex("""^(?:[•·▪◦●►▸\-*]+|\d+[.)])\s*"""), "")
                .replace(Regex("""\s+"""), " ")
                .trim()
        }
    }
}
