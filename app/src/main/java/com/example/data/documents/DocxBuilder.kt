package com.example.data.documents

import com.example.domain.model.TailoredCoverLetterData
import com.example.domain.model.TailoredCvData
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Lightweight native OOXML (.docx) builder writing standards-compliant WordprocessingML ZIP packages
 * without bundling heavy desktop Apache POI jars.
 */
object DocxBuilder {

    fun writeCvDocx(cv: TailoredCvData, outputFile: File) {
        val bodyXml = buildString {
            val c = cv.contactInfo
            // Candidate Name
            append(paragraph(c.name.ifBlank { "Candidate Name" }, sizeHalfPt = 36, bold = true, colorHex = "111827", align = "left", spaceAfter = 40))
            if (c.headline.isNotBlank()) {
                append(paragraph(c.headline, sizeHalfPt = 22, bold = true, colorHex = "0044CC", spaceAfter = 60))
            }
            val contactLine = listOf(c.location, c.phone, c.email, c.linkedin, c.github)
                .filter { it.isNotBlank() }
                .joinToString("  |  ")
            if (contactLine.isNotBlank()) {
                append(paragraph(contactLine, sizeHalfPt = 18, colorHex = "374151", spaceAfter = 140))
            }

            if (cv.professionalSummary.isNotBlank()) {
                append(sectionHeading("PROFESSIONAL SUMMARY", "0044CC"))
                append(paragraph(cv.professionalSummary, sizeHalfPt = 20, colorHex = "1F2937", spaceAfter = 100))
            }

            if (cv.skills.isNotEmpty()) {
                append(sectionHeading("TECHNICAL SKILLS", "0044CC"))
                cv.skills.forEach { (cat, items) ->
                    append(keyValueParagraph("$cat: ", items.joinToString(", "), sizeHalfPt = 19))
                }
            }

            if (cv.workExperience.isNotEmpty()) {
                append(sectionHeading("WORK EXPERIENCE", "0044CC"))
                cv.workExperience.forEach { exp ->
                    append(twoColumnRow(exp.company, exp.dates, bold = true, italic = false, colorHex = "111827"))
                    val roleLeft = listOf(exp.role, exp.location).filter { it.isNotBlank() }.joinToString(" — ")
                    if (roleLeft.isNotBlank()) {
                        append(paragraph(roleLeft, sizeHalfPt = 19, italic = true, colorHex = "374151", spaceAfter = 40))
                    }
                    exp.bullets.forEach { bullet ->
                        append(bulletParagraph(bullet, sizeHalfPt = 19))
                    }
                }
            }

            if (cv.projects.isNotEmpty()) {
                append(sectionHeading("PROJECTS", "0044CC"))
                cv.projects.forEach { proj ->
                    val title = listOf(proj.name, proj.techStack).filter { it.isNotBlank() }.joinToString(" | ")
                    append(twoColumnRow(title, proj.dates, bold = true, italic = false, colorHex = "111827"))
                    proj.bullets.forEach { bullet ->
                        append(bulletParagraph(bullet, sizeHalfPt = 19))
                    }
                }
            }

            if (cv.education.isNotEmpty()) {
                append(sectionHeading("EDUCATION", "0044CC"))
                cv.education.forEach { edu ->
                    append(twoColumnRow(edu.institution, edu.dates, bold = true, italic = false, colorHex = "111827"))
                    val sub = listOf(edu.degree, edu.location, edu.details).filter { it.isNotBlank() }.joinToString(" — ")
                    if (sub.isNotBlank()) {
                        append(paragraph(sub, sizeHalfPt = 19, italic = true, colorHex = "374151", spaceAfter = 60))
                    }
                }
            }

            if (cv.certifications.isNotEmpty()) {
                append(sectionHeading("CERTIFICATIONS", "0044CC"))
                cv.certifications.forEach { cert ->
                    append(bulletParagraph(cert, sizeHalfPt = 19))
                }
            }
        }

        // A4 (11906 x 16838 twips), 0.5 inch margins (720 twips)
        writeDocxZip(outputFile, bodyXml, marginTwips = 720)
    }

    fun writeCoverLetterDocx(cl: TailoredCoverLetterData, contactLine: String, outputFile: File) {
        val bodyXml = buildString {
            if (cl.senderName.isNotBlank()) {
                append(paragraph(cl.senderName, sizeHalfPt = 32, bold = true, colorHex = "1A365D", spaceAfter = 40))
            }
            if (contactLine.isNotBlank()) {
                append(paragraph(contactLine, sizeHalfPt = 18, colorHex = "4A5568", spaceAfter = 180))
            }
            if (cl.date.isNotBlank()) {
                append(paragraph(cl.date, sizeHalfPt = 20, colorHex = "2D3748", spaceAfter = 100))
            }
            append(paragraph(cl.recipientName, sizeHalfPt = 20, bold = true, colorHex = "1A365D", spaceAfter = 20))
            if (cl.companyName.isNotBlank()) {
                append(paragraph(cl.companyName, sizeHalfPt = 20, colorHex = "2D3748", spaceAfter = 140))
            }
            if (cl.subject.isNotBlank()) {
                append(paragraph("Subject: ${cl.subject}", sizeHalfPt = 21, bold = true, colorHex = "1A365D", spaceAfter = 140))
            }
            append(paragraph(cl.salutation, sizeHalfPt = 21, colorHex = "2D3748", spaceAfter = 120))
            if (cl.openingParagraph.isNotBlank()) {
                append(paragraph(cl.openingParagraph, sizeHalfPt = 21, colorHex = "2D3748", spaceAfter = 120))
            }
            cl.bodyParagraphs.forEach { p ->
                append(paragraph(p, sizeHalfPt = 21, colorHex = "2D3748", spaceAfter = 120))
            }
            if (cl.closingParagraph.isNotBlank()) {
                append(paragraph(cl.closingParagraph, sizeHalfPt = 21, colorHex = "2D3748", spaceAfter = 160))
            }
            append(paragraph(cl.signOff, sizeHalfPt = 21, colorHex = "2D3748", spaceAfter = 40))
            append(paragraph(cl.senderName, sizeHalfPt = 22, bold = true, colorHex = "1A365D", spaceAfter = 40))
        }

        // A4, 0.75 inch margins (1080 twips)
        writeDocxZip(outputFile, bodyXml, marginTwips = 1080)
    }

    private fun writeDocxZip(outputFile: File, bodyInnerXml: String, marginTwips: Int) {
        outputFile.parentFile?.mkdirs()
        val documentXml = """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
              <w:body>
                $bodyInnerXml
                <w:sectPr>
                  <w:pgSz w:w="11906" w:h="16838"/>
                  <w:pgMar w:top="$marginTwips" w:right="$marginTwips" w:bottom="$marginTwips" w:left="$marginTwips" w:header="450" w:footer="450" w:gutter="0"/>
                </w:sectPr>
              </w:body>
            </w:document>
        """.trimIndent()

        ZipOutputStream(FileOutputStream(outputFile)).use { zos ->
            putEntry(zos, "[Content_Types].xml", CONTENT_TYPES_XML)
            putEntry(zos, "_rels/.rels", ROOT_RELS_XML)
            putEntry(zos, "word/_rels/document.xml.rels", DOC_RELS_XML)
            putEntry(zos, "word/document.xml", documentXml)
        }
    }

    private fun putEntry(zos: ZipOutputStream, name: String, content: String) {
        zos.putNextEntry(ZipEntry(name))
        zos.write(content.toByteArray(Charsets.UTF_8))
        zos.closeEntry()
    }

    private fun sectionHeading(title: String, colorHex: String): String = """
        <w:p>
          <w:pPr>
            <w:spacing w:before="160" w:after="60"/>
            <w:pBdr><w:bottom w:val="single" w:sz="8" w:space="2" w:color="111827"/></w:pBdr>
          </w:pPr>
          <w:r>
            <w:rPr><w:b/><w:color w:val="$colorHex"/><w:sz w:val="22"/><w:rFonts w:ascii="Calibri" w:hAnsi="Calibri"/></w:rPr>
            <w:t>${xmlEscape(title.uppercase())}</w:t>
          </w:r>
        </w:p>
    """.trimIndent()

    private fun paragraph(
        text: String,
        sizeHalfPt: Int = 20,
        bold: Boolean = false,
        italic: Boolean = false,
        colorHex: String = "1F2937",
        align: String = "left",
        spaceAfter: Int = 80
    ): String = """
        <w:p>
          <w:pPr>
            <w:jc w:val="$align"/>
            <w:spacing w:after="$spaceAfter" w:line="260" w:lineRule="auto"/>
          </w:pPr>
          <w:r>
            <w:rPr>
              ${if (bold) "<w:b/>" else ""}
              ${if (italic) "<w:i/>" else ""}
              <w:color w:val="$colorHex"/>
              <w:sz w:val="$sizeHalfPt"/>
              <w:rFonts w:ascii="Calibri" w:hAnsi="Calibri"/>
            </w:rPr>
            <w:t xml:space="preserve">${xmlEscape(text)}</w:t>
          </w:r>
        </w:p>
    """.trimIndent()

    private fun keyValueParagraph(key: String, value: String, sizeHalfPt: Int): String = """
        <w:p>
          <w:pPr><w:spacing w:after="50" w:line="250" w:lineRule="auto"/></w:pPr>
          <w:r>
            <w:rPr><w:b/><w:color w:val="111827"/><w:sz w:val="$sizeHalfPt"/><w:rFonts w:ascii="Calibri" w:hAnsi="Calibri"/></w:rPr>
            <w:t xml:space="preserve">${xmlEscape(key)}</w:t>
          </w:r>
          <w:r>
            <w:rPr><w:color w:val="1F2937"/><w:sz w:val="$sizeHalfPt"/><w:rFonts w:ascii="Calibri" w:hAnsi="Calibri"/></w:rPr>
            <w:t xml:space="preserve">${xmlEscape(value)}</w:t>
          </w:r>
        </w:p>
    """.trimIndent()

    private fun bulletParagraph(text: String, sizeHalfPt: Int): String = """
        <w:p>
          <w:pPr>
            <w:ind w:left="360" w:hanging="180"/>
            <w:spacing w:after="45" w:line="250" w:lineRule="auto"/>
          </w:pPr>
          <w:r>
            <w:rPr><w:color w:val="1F2937"/><w:sz w:val="$sizeHalfPt"/><w:rFonts w:ascii="Calibri" w:hAnsi="Calibri"/></w:rPr>
            <w:t xml:space="preserve">•  ${xmlEscape(text)}</w:t>
          </w:r>
        </w:p>
    """.trimIndent()

    private fun twoColumnRow(left: String, right: String, bold: Boolean, italic: Boolean, colorHex: String): String = """
        <w:p>
          <w:pPr>
            <w:tabs><w:tab w:val="right" w:pos="10466"/></w:tabs>
            <w:spacing w:before="80" w:after="20"/>
          </w:pPr>
          <w:r>
            <w:rPr>
              ${if (bold) "<w:b/>" else ""}
              ${if (italic) "<w:i/>" else ""}
              <w:color w:val="$colorHex"/>
              <w:sz w:val="20"/>
              <w:rFonts w:ascii="Calibri" w:hAnsi="Calibri"/>
            </w:rPr>
            <w:t xml:space="preserve">${xmlEscape(left)}</w:t>
          </w:r>
          <w:r><w:tab/></w:r>
          <w:r>
            <w:rPr>
              ${if (bold) "<w:b/>" else ""}
              <w:color w:val="4B5563"/>
              <w:sz w:val="19"/>
              <w:rFonts w:ascii="Calibri" w:hAnsi="Calibri"/>
            </w:rPr>
            <w:t xml:space="preserve">${xmlEscape(right)}</w:t>
          </w:r>
        </w:p>
    """.trimIndent()

    private fun xmlEscape(text: String): String = text
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")

    private const val CONTENT_TYPES_XML = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
  <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
  <Default Extension="xml" ContentType="application/xml"/>
  <Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>
</Types>"""

    private const val ROOT_RELS_XML = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/>
</Relationships>"""

    private const val DOC_RELS_XML = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"/>"""
}
