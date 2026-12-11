package com.example.data.documents

import android.content.Context
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import com.example.domain.model.JobDomain
import com.example.domain.model.TailoredBundleInfo
import com.example.domain.model.TailoredCoverLetterData
import com.example.domain.model.TailoredCvData
import com.example.domain.model.TokenUsage
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class DocumentGenerator @Inject constructor(
    @ApplicationContext private val context: Context
) {

    private val bundlesRoot: File
        get() = File(context.filesDir, "tailored_bundles").apply { mkdirs() }

    fun hasCompleteBundle(dirPath: String?, atsScore: Int?): Boolean {
        if (dirPath.isNullOrBlank() || atsScore == null) return false
        val dir = File(dirPath)
        if (!dir.exists() || !dir.isDirectory) return false
        return File(dir, FILE_CV_PDF).exists() &&
            File(dir, FILE_CV_DOCX).exists() &&
            File(dir, FILE_RESUME_TEX).exists() &&
            File(dir, FILE_CL_PDF).exists() &&
            File(dir, FILE_CL_DOCX).exists() &&
            File(dir, FILE_JOB_JSON).exists()
    }

    suspend fun generateBundle(
        job: JobDomain,
        cvData: TailoredCvData,
        coverLetterData: TailoredCoverLetterData,
        atsScore: Int,
        matchedKeywords: List<String>,
        missingKeywords: List<String>,
        tokenUsage: TokenUsage
    ): File = withContext(Dispatchers.IO) {
        val safeName = buildFolderName(job)
        val folder = File(bundlesRoot, safeName).apply { mkdirs() }

        val cvPdf = File(folder, FILE_CV_PDF)
        val cvDocx = File(folder, FILE_CV_DOCX)
        val resumeTex = File(folder, FILE_RESUME_TEX)
        val clPdf = File(folder, FILE_CL_PDF)
        val clDocx = File(folder, FILE_CL_DOCX)
        val jobJson = File(folder, FILE_JOB_JSON)

        val contactLine = listOf(
            cvData.contactInfo.location,
            cvData.contactInfo.phone,
            cvData.contactInfo.email,
            cvData.contactInfo.linkedin,
            cvData.contactInfo.github
        ).filter { it.isNotBlank() }.joinToString("  |  ")

        renderCvPdf(cvData, cvPdf)
        DocxBuilder.writeCvDocx(cvData, cvDocx)
        resumeTex.writeText(LatexResumeBuilder.buildTex(cvData), Charsets.UTF_8)
        renderCoverLetterPdf(coverLetterData, contactLine, clPdf)
        DocxBuilder.writeCoverLetterDocx(coverLetterData, contactLine, clDocx)
        writeJobDetailsJson(job, atsScore, matchedKeywords, missingKeywords, tokenUsage, jobJson)

        folder
    }

    suspend fun listAllBundles(): List<TailoredBundleInfo> = withContext(Dispatchers.IO) {
        val dirs = bundlesRoot.listFiles { f -> f.isDirectory }?.sortedByDescending { it.lastModified() }
            ?: return@withContext emptyList()

        dirs.mapNotNull { dir ->
            val detailsFile = File(dir, FILE_JOB_JSON)
            val meta = runCatching {
                if (detailsFile.exists()) JSONObject(detailsFile.readText()) else null
            }.getOrNull()

            TailoredBundleInfo(
                dedupKey = meta?.optString("dedupKey").orEmpty().ifBlank { dir.name },
                folderName = dir.name,
                folderPath = dir.absolutePath,
                jobTitle = meta?.optString("title").orEmpty().ifBlank { dir.name.replace("_", " ") },
                company = meta?.optString("company").orEmpty(),
                matchScore = meta?.takeIf { it.has("matchScore") && !it.isNull("matchScore") }?.optInt("matchScore"),
                atsScore = meta?.takeIf { it.has("atsScore") && !it.isNull("atsScore") }?.optInt("atsScore"),
                cvPdfPath = File(dir, FILE_CV_PDF).takeIf { it.exists() }?.absolutePath,
                cvDocxPath = File(dir, FILE_CV_DOCX).takeIf { it.exists() }?.absolutePath,
                resumeTexPath = File(dir, FILE_RESUME_TEX).takeIf { it.exists() }?.absolutePath,
                coverLetterPdfPath = File(dir, FILE_CL_PDF).takeIf { it.exists() }?.absolutePath,
                coverLetterDocxPath = File(dir, FILE_CL_DOCX).takeIf { it.exists() }?.absolutePath,
                jobDetailsJsonPath = detailsFile.takeIf { it.exists() }?.absolutePath,
                updatedAt = dir.lastModified()
            )
        }
    }

    suspend fun createBundleZip(folderPath: String): File = withContext(Dispatchers.IO) {
        val dir = File(folderPath)
        val exportsDir = File(context.filesDir, "exports").apply { mkdirs() }
        val zipFile = File(exportsDir, "${dir.name}_kit.zip")
        ZipOutputStream(FileOutputStream(zipFile)).use { zos ->
            dir.listFiles()?.filter { it.isFile }?.forEach { file ->
                zos.putNextEntry(ZipEntry(file.name))
                FileInputStream(file).use { fis -> fis.copyTo(zos) }
                zos.closeEntry()
            }
        }
        zipFile
    }

    suspend fun deleteBundle(folderPath: String): Boolean = withContext(Dispatchers.IO) {
        if (folderPath.isBlank()) return@withContext false
        val target = File(folderPath).canonicalFile
        val root = bundlesRoot.canonicalFile
        if (!target.exists() || !target.isDirectory) return@withContext false
        if (target == root || !target.path.startsWith(root.path + File.separator)) return@withContext false
        target.deleteRecursively()
    }

    // =========================================================================
    // A4 ATS-READABLE CV PDF RENDERER (595x842 pt, 0.5" = 36pt margins)
    // =========================================================================
    private fun renderCvPdf(cv: TailoredCvData, outputFile: File) {
        val pageWidth = 595
        val pageHeight = 842
        val margin = 36f
        val contentWidth = pageWidth - margin * 2

        val pdf = PdfDocument()
        var pageNum = 1
        var page = pdf.startPage(PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNum).create())
        var canvas = page.canvas
        var y = margin

        val accentBlue = Color.parseColor("#0044CC")
        val darkText = Color.parseColor("#111827")
        val mutedText = Color.parseColor("#374151")

        val namePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = darkText
            textSize = 18f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        val headlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = accentBlue
            textSize = 10.5f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        val contactPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = mutedText
            textSize = 8.5f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
        }
        val sectionPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = accentBlue
            textSize = 10.5f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            strokeWidth = 0.8f
        }
        val boldPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = darkText
            textSize = 9.5f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        val italicPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = mutedText
            textSize = 9f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.ITALIC)
        }
        val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = darkText
            textSize = 9f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
        }

        fun ensureSpace(needed: Float) {
            if (y + needed > pageHeight - margin) {
                pdf.finishPage(page)
                pageNum++
                page = pdf.startPage(PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNum).create())
                canvas = page.canvas
                y = margin
            }
        }

        fun drawWrapped(text: String, paint: Paint, xStart: Float, maxW: Float, lineSpacing: Float = 12.5f) {
            val lines = wrapText(text, paint, maxW)
            for (line in lines) {
                ensureSpace(lineSpacing)
                canvas.drawText(line, xStart, y, paint)
                y += lineSpacing
            }
        }

        fun drawSectionHeader(title: String) {
            y += 6f
            ensureSpace(22f)
            canvas.drawText(title.uppercase(), margin, y, sectionPaint)
            y += 4f
            canvas.drawLine(margin, y, pageWidth - margin, y, dividerPaint)
            y += 12f
        }

        // 2-Column Header: Left = Name + Headline, Right = Contact Info
        val c = cv.contactInfo
        val leftStartY = y + 14f
        canvas.drawText(c.name.ifBlank { "Candidate Name" }, margin, leftStartY, namePaint)
        var leftBottom = leftStartY + 14f
        if (c.headline.isNotBlank()) {
            canvas.drawText(c.headline, margin, leftBottom, headlinePaint)
            leftBottom += 12f
        }

        val rightLines = listOfNotNull(
            listOf(c.email, c.phone).filter { it.isNotBlank() }.joinToString(" | ").takeIf { it.isNotBlank() },
            c.location.takeIf { it.isNotBlank() },
            listOf(c.linkedin, c.github).filter { it.isNotBlank() }.joinToString(" | ").takeIf { it.isNotBlank() }
        )
        var rightY = y + 8f
        rightLines.forEach { line ->
            val w = contactPaint.measureText(line)
            canvas.drawText(line, (pageWidth - margin - w).coerceAtLeast(pageWidth * 0.45f), rightY, contactPaint)
            rightY += 11f
        }
        y = maxOf(leftBottom, rightY) + 4f

        if (cv.professionalSummary.isNotBlank()) {
            drawSectionHeader("Professional Summary")
            drawWrapped(cv.professionalSummary, bodyPaint, margin, contentWidth)
        }

        if (cv.skills.isNotEmpty()) {
            drawSectionHeader("Technical Skills")
            cv.skills.forEach { (category, items) ->
                drawWrapped("$category: ${items.joinToString(", ")}", bodyPaint, margin, contentWidth)
            }
        }

        if (cv.workExperience.isNotEmpty()) {
            drawSectionHeader("Work Experience")
            cv.workExperience.forEach { exp ->
                ensureSpace(26f)
                canvas.drawText(exp.company, margin, y, boldPaint)
                val dateW = boldPaint.measureText(exp.dates)
                canvas.drawText(exp.dates, pageWidth - margin - dateW, y, boldPaint)
                y += 12f
                val subLeft = listOf(exp.role, exp.location).filter { it.isNotBlank() }.joinToString(" — ")
                if (subLeft.isNotBlank()) {
                    canvas.drawText(subLeft, margin, y, italicPaint)
                    y += 12f
                }
                exp.bullets.forEach { bullet ->
                    drawWrapped("• $bullet", bodyPaint, margin + 8f, contentWidth - 8f)
                }
                y += 4f
            }
        }

        if (cv.projects.isNotEmpty()) {
            drawSectionHeader("Projects")
            cv.projects.forEach { proj ->
                ensureSpace(20f)
                val label = listOf(proj.name, proj.techStack).filter { it.isNotBlank() }.joinToString(" | ")
                canvas.drawText(label, margin, y, boldPaint)
                val dateW = boldPaint.measureText(proj.dates)
                canvas.drawText(proj.dates, pageWidth - margin - dateW, y, boldPaint)
                y += 12f
                proj.bullets.forEach { bullet ->
                    drawWrapped("• $bullet", bodyPaint, margin + 8f, contentWidth - 8f)
                }
                y += 4f
            }
        }

        if (cv.education.isNotEmpty()) {
            drawSectionHeader("Education")
            cv.education.forEach { edu ->
                ensureSpace(24f)
                canvas.drawText(edu.institution, margin, y, boldPaint)
                val dateW = boldPaint.measureText(edu.dates)
                canvas.drawText(edu.dates, pageWidth - margin - dateW, y, boldPaint)
                y += 12f
                val sub = listOf(edu.degree, edu.location, edu.details).filter { it.isNotBlank() }.joinToString(" — ")
                if (sub.isNotBlank()) {
                    drawWrapped(sub, italicPaint, margin, contentWidth)
                }
            }
        }

        if (cv.certifications.isNotEmpty()) {
            drawSectionHeader("Certifications")
            cv.certifications.forEach { cert ->
                drawWrapped("• $cert", bodyPaint, margin + 8f, contentWidth - 8f)
            }
        }

        pdf.finishPage(page)
        FileOutputStream(outputFile).use { pdf.writeTo(it) }
        pdf.close()
    }

    // =========================================================================
    // A4 COVER LETTER PDF RENDERER (595x842 pt, 0.75" = 54pt margins, #1A365D / #2D3748)
    // =========================================================================
    private fun renderCoverLetterPdf(cl: TailoredCoverLetterData, contactLine: String, outputFile: File) {
        val pageWidth = 595
        val pageHeight = 842
        val margin = 54f
        val contentWidth = pageWidth - margin * 2

        val pdf = PdfDocument()
        var pageNum = 1
        var page = pdf.startPage(PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNum).create())
        var canvas = page.canvas
        var y = margin + 12f

        val navy = Color.parseColor("#1A365D")
        val charcoal = Color.parseColor("#2D3748")

        val headerNamePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = navy
            textSize = 17f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = charcoal
            textSize = 9f
        }
        val subjectPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = navy
            textSize = 11f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = charcoal
            textSize = 10.5f
        }
        val accentRule = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = navy
            strokeWidth = 1.5f
        }

        fun ensureSpace(needed: Float) {
            if (y + needed > pageHeight - margin) {
                pdf.finishPage(page)
                pageNum++
                page = pdf.startPage(PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNum).create())
                canvas = page.canvas
                y = margin
            }
        }

        fun drawPara(text: String, paint: Paint, lineHeight: Float = 15f, afterGap: Float = 10f) {
            if (text.isBlank()) return
            wrapText(text, paint, contentWidth).forEach { line ->
                ensureSpace(lineHeight)
                canvas.drawText(line, margin, y, paint)
                y += lineHeight
            }
            y += afterGap
        }

        if (cl.senderName.isNotBlank()) {
            canvas.drawText(cl.senderName, margin, y, headerNamePaint)
            y += 14f
        }
        if (contactLine.isNotBlank()) {
            drawPara(contactLine, subPaint, lineHeight = 12f, afterGap = 6f)
        }
        canvas.drawLine(margin, y, pageWidth - margin, y, accentRule)
        y += 20f

        drawPara(cl.date, subPaint, afterGap = 12f)
        drawPara(cl.recipientName, subjectPaint, afterGap = 2f)
        drawPara(cl.companyName, bodyPaint, afterGap = 14f)
        if (cl.subject.isNotBlank()) {
            drawPara("Re: ${cl.subject}", subjectPaint, afterGap = 14f)
        }
        drawPara(cl.salutation, bodyPaint, afterGap = 10f)
        drawPara(cl.openingParagraph, bodyPaint, afterGap = 10f)
        cl.bodyParagraphs.forEach { drawPara(it, bodyPaint, afterGap = 10f) }
        drawPara(cl.closingParagraph, bodyPaint, afterGap = 16f)
        drawPara(cl.signOff, bodyPaint, afterGap = 4f)
        drawPara(cl.senderName, subjectPaint, afterGap = 4f)

        pdf.finishPage(page)
        FileOutputStream(outputFile).use { pdf.writeTo(it) }
        pdf.close()
    }

    private fun writeJobDetailsJson(
        job: JobDomain,
        atsScore: Int,
        matchedKeywords: List<String>,
        missingKeywords: List<String>,
        tokenUsage: TokenUsage,
        outputFile: File
    ) {
        val json = JSONObject().apply {
            put("dedupKey", job.dedupKey)
            put("title", job.title)
            put("company", job.company)
            put("location", job.location)
            put("experienceRequired", job.experienceRequired)
            put("salary", job.salary)
            put("url", job.url)
            put("sources", JSONArray(job.sources))
            put("matchScore", job.matchScore)
            put("matchExplanation", job.matchExplanation)
            put("atsScore", atsScore)
            put("matchedKeywords", JSONArray(matchedKeywords))
            put("missingKeywords", JSONArray(missingKeywords))
            put("tokenUsage", JSONObject().apply {
                put("inputTokens", tokenUsage.inputTokens)
                put("outputTokens", tokenUsage.outputTokens)
                put("totalTokens", tokenUsage.totalTokens)
                put("costUsd", tokenUsage.costUsd)
            })
            put("generatedAt", System.currentTimeMillis())
        }
        outputFile.writeText(json.toString(2), Charsets.UTF_8)
    }

    private fun buildFolderName(job: JobDomain): String {
        val companySlug = job.company.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_').take(24)
        val titleSlug = job.title.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_').take(28)
        val shortHash = job.dedupKey.take(8)
        return "${companySlug.ifBlank { "company" }}_${titleSlug.ifBlank { "role" }}_$shortHash"
    }

    private fun wrapText(text: String, paint: Paint, maxWidth: Float): List<String> {
        val result = mutableListOf<String>()
        text.split("\n").forEach { paragraph ->
            val words = paragraph.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
            if (words.isEmpty()) return@forEach
            var line = StringBuilder()
            for (word in words) {
                val candidate = if (line.isEmpty()) word else "$line $word"
                if (paint.measureText(candidate) <= maxWidth) {
                    line = StringBuilder(candidate)
                } else {
                    if (line.isNotEmpty()) result.add(line.toString())
                    line = StringBuilder(word)
                }
            }
            if (line.isNotEmpty()) result.add(line.toString())
        }
        return result
    }

    companion object {
        const val FILE_CV_PDF = "tailored_cv.pdf"
        const val FILE_CV_DOCX = "tailored_cv.docx"
        const val FILE_RESUME_TEX = "tailored_resume.tex"
        const val FILE_CL_PDF = "cover_letter.pdf"
        const val FILE_CL_DOCX = "cover_letter.docx"
        const val FILE_JOB_JSON = "job_details.json"
    }
}
