package com.example.domain.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

data class CvProfile(
    val id: Long = 0L,
    val label: String,
    val rawText: String,
    val fullName: String = "",
    val email: String = "",
    val phone: String = "",
    val linkedinUrl: String = "",
    val githubUrl: String = "",
    val location: String = "",
    val headline: String = "",
    val educationSummary: String = "",
    val certificationsSummary: String = "",
    val isActive: Boolean = false,
    val cvHash: String = "",
    val updatedAt: Long = System.currentTimeMillis()
) {
    fun buildAugmentedCvText(): String = buildString {
        val headerParts = listOfNotNull(
            fullName.takeIf { it.isNotBlank() }?.let { "Name: $it" },
            headline.takeIf { it.isNotBlank() }?.let { "Headline: $it" },
            email.takeIf { it.isNotBlank() }?.let { "Email: $it" },
            phone.takeIf { it.isNotBlank() }?.let { "Phone: $it" },
            location.takeIf { it.isNotBlank() }?.let { "Current Location: $it" },
            linkedinUrl.takeIf { it.isNotBlank() }?.let { "LinkedIn: $it" },
            githubUrl.takeIf { it.isNotBlank() }?.let { "GitHub: $it" }
        )
        if (headerParts.isNotEmpty()) {
            appendLine("=== CANDIDATE PROFILE ===")
            headerParts.forEach { appendLine(it) }
            if (educationSummary.isNotBlank()) appendLine("Education: $educationSummary")
            if (certificationsSummary.isNotBlank()) appendLine("Certifications: $certificationsSummary")
            appendLine()
        }
        appendLine("=== MASTER CV CONTENT ===")
        append(rawText)
    }
}

@Serializable
data class MatchScoreResult(
    val score: Int,
    val explanation: String,
    val inputTokens: Int = 0,
    val outputTokens: Int = 0,
    val costUsd: Double = 0.0
)

@Serializable
data class ContactInfo(
    val name: String = "",
    val email: String = "",
    val phone: String = "",
    val location: String = "",
    val linkedin: String = "",
    val github: String = "",
    val headline: String = ""
)

@Serializable
data class WorkExperienceItem(
    val company: String = "",
    val role: String = "",
    val location: String = "",
    val dates: String = "",
    val bullets: List<String> = emptyList()
)

@Serializable
data class ProjectItem(
    val name: String = "",
    val techStack: String = "",
    val dates: String = "",
    val bullets: List<String> = emptyList()
)

@Serializable
data class EducationItem(
    val institution: String = "",
    val degree: String = "",
    val location: String = "",
    val dates: String = "",
    val details: String = ""
)

@Serializable
data class TailoredCvData(
    @SerialName("contact_info") val contactInfo: ContactInfo = ContactInfo(),
    @SerialName("professional_summary") val professionalSummary: String = "",
    val skills: Map<String, List<String>> = emptyMap(),
    @SerialName("work_experience") val workExperience: List<WorkExperienceItem> = emptyList(),
    val projects: List<ProjectItem> = emptyList(),
    val education: List<EducationItem> = emptyList(),
    val certifications: List<String> = emptyList()
)

@Serializable
data class TailoredCoverLetterData(
    @SerialName("recipient_name") val recipientName: String = "Hiring Manager",
    @SerialName("company_name") val companyName: String = "",
    val date: String = "",
    val subject: String = "",
    val salutation: String = "Dear Hiring Manager,",
    @SerialName("opening_paragraph") val openingParagraph: String = "",
    @SerialName("body_paragraphs") val bodyParagraphs: List<String> = emptyList(),
    @SerialName("closing_paragraph") val closingParagraph: String = "",
    @SerialName("sign_off") val signOff: String = "Sincerely,",
    @SerialName("sender_name") val senderName: String = ""
)

@Serializable
data class AtsScoreResult(
    val atsScore: Int,
    val matchedKeywords: List<String> = emptyList(),
    val missingKeywords: List<String> = emptyList(),
    val inputTokens: Int = 0,
    val outputTokens: Int = 0,
    val costUsd: Double = 0.0
)

data class TailoredBundleInfo(
    val dedupKey: String,
    val folderName: String,
    val folderPath: String,
    val jobTitle: String,
    val company: String,
    val matchScore: Int?,
    val atsScore: Int?,
    val cvPdfPath: String?,
    val cvDocxPath: String?,
    val resumeTexPath: String?,
    val coverLetterPdfPath: String?,
    val coverLetterDocxPath: String?,
    val jobDetailsJsonPath: String?,
    val updatedAt: Long
)
