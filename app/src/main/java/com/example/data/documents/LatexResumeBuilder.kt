package com.example.data.documents

import com.example.domain.model.TailoredCvData

/**
 * Generates a complete Rezume-style LaTeX document (`tailored_resume.tex`) using
 * \resumeSectionType, \resumeQuadHeading, \resumeTrioHeading, and \resumeItem macros
 * with full LaTeX special-character escaping.
 */
object LatexResumeBuilder {

    fun escapeLatex(input: String): String {
        if (input.isEmpty()) return ""
        val sb = StringBuilder(input.length + 16)
        for (ch in input) {
            when (ch) {
                '\\' -> sb.append("\\textbackslash{}")
                '&' -> sb.append("\\&")
                '%' -> sb.append("\\%")
                '$' -> sb.append("\\$")
                '#' -> sb.append("\\#")
                '_' -> sb.append("\\_")
                '{' -> sb.append("\\{")
                '}' -> sb.append("\\}")
                '~' -> sb.append("\\textasciitilde{}")
                '^' -> sb.append("\\textasciicircum{}")
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    fun buildTex(cv: TailoredCvData): String = buildString {
        val c = cv.contactInfo
        val contactLine = listOfNotNull(
            c.location.takeIf { it.isNotBlank() }?.let(::escapeLatex),
            c.phone.takeIf { it.isNotBlank() }?.let(::escapeLatex),
            c.email.takeIf { it.isNotBlank() }?.let { "\\href{mailto:${escapeLatex(it)}}{${escapeLatex(it)}}" },
            c.linkedin.takeIf { it.isNotBlank() }?.let { "\\href{${normalizeUrl(it)}}{LinkedIn}" },
            c.github.takeIf { it.isNotBlank() }?.let { "\\href{${normalizeUrl(it)}}{GitHub}" }
        ).joinToString(" $|$ ")

        appendLine("""\documentclass[a4paper,10pt]{article}""")
        appendLine("""\usepackage[left=0.5in,right=0.5in,top=0.5in,bottom=0.5in]{geometry}""")
        appendLine("""\usepackage{enumitem}""")
        appendLine("""\usepackage{xcolor}""")
        appendLine("""\usepackage[hidelinks]{hyperref}""")
        appendLine("""\usepackage{tabularx}""")
        appendLine("""\definecolor{accentblue}{HTML}{0044CC}""")
        appendLine("""\pagestyle{empty}""")
        appendLine()
        appendLine("""\newcommand{\resumeSectionType}[1]{%""")
        appendLine("""  \vspace{6pt}\noindent{\large\bfseries\color{accentblue}\MakeUppercase{#1}}\par""")
        appendLine("""  \vspace{-2pt}\noindent\rule{\linewidth}{0.7pt}\vspace{4pt}""")
        appendLine("""}""")
        appendLine("""\newcommand{\resumeQuadHeading}[4]{%""")
        appendLine("""  \vspace{2pt}\noindent\begin{tabular*}{\linewidth}{@{\extracolsep{\fill}} l r}""")
        appendLine("""    \textbf{#1} & \textbf{#2} \\""")
        appendLine("""    \textit{#3} & \textit{#4} \\""")
        appendLine("""  \end{tabular*}\vspace{-4pt}""")
        appendLine("""}""")
        appendLine("""\newcommand{\resumeTrioHeading}[3]{%""")
        appendLine("""  \vspace{2pt}\noindent\begin{tabular*}{\linewidth}{@{\extracolsep{\fill}} l r}""")
        appendLine("""    \textbf{#1} $|$ \textit{#2} & \textbf{#3} \\""")
        appendLine("""  \end{tabular*}\vspace{-4pt}""")
        appendLine("""}""")
        appendLine("""\newcommand{\resumeItem}[1]{\item\small #1}""")
        appendLine()
        appendLine("""\begin{document}""")
        appendLine()
        appendLine("""\begin{center}""")
        appendLine("""  {\Huge\bfseries ${escapeLatex(c.name.ifBlank { "Candidate Name" })}} \\[4pt]""")
        if (c.headline.isNotBlank()) {
            appendLine("""  {\normalsize\color{accentblue} ${escapeLatex(c.headline)}} \\[3pt]""")
        }
        if (contactLine.isNotBlank()) {
            appendLine("""  {\small $contactLine}""")
        }
        appendLine("""\end{center}""")

        if (cv.professionalSummary.isNotBlank()) {
            appendLine()
            appendLine("""\resumeSectionType{Professional Summary}""")
            appendLine("""\noindent\small ${escapeLatex(cv.professionalSummary)}""")
        }

        if (cv.skills.isNotEmpty()) {
            appendLine()
            appendLine("""\resumeSectionType{Technical Skills}""")
            appendLine("""\begin{itemize}[leftmargin=0.15in, itemsep=1pt, parsep=0pt]""")
            cv.skills.forEach { (category, items) ->
                val joined = items.joinToString(", ") { escapeLatex(it) }
                appendLine("""  \resumeItem{\textbf{${escapeLatex(category)}:} $joined}""")
            }
            appendLine("""\end{itemize}""")
        }

        if (cv.workExperience.isNotEmpty()) {
            appendLine()
            appendLine("""\resumeSectionType{Work Experience}""")
            cv.workExperience.forEach { exp ->
                appendLine(
                    """\resumeQuadHeading{${escapeLatex(exp.company)}}{${escapeLatex(exp.dates)}}{${escapeLatex(exp.role)}}{${escapeLatex(exp.location)}}"""
                )
                if (exp.bullets.isNotEmpty()) {
                    appendLine("""\begin{itemize}[leftmargin=0.2in, itemsep=1pt, parsep=0pt]""")
                    exp.bullets.forEach { b -> appendLine("""  \resumeItem{${escapeLatex(b)}}""") }
                    appendLine("""\end{itemize}""")
                }
            }
        }

        if (cv.projects.isNotEmpty()) {
            appendLine()
            appendLine("""\resumeSectionType{Projects}""")
            cv.projects.forEach { proj ->
                appendLine(
                    """\resumeTrioHeading{${escapeLatex(proj.name)}}{${escapeLatex(proj.techStack)}}{${escapeLatex(proj.dates)}}"""
                )
                if (proj.bullets.isNotEmpty()) {
                    appendLine("""\begin{itemize}[leftmargin=0.2in, itemsep=1pt, parsep=0pt]""")
                    proj.bullets.forEach { b -> appendLine("""  \resumeItem{${escapeLatex(b)}}""") }
                    appendLine("""\end{itemize}""")
                }
            }
        }

        if (cv.education.isNotEmpty()) {
            appendLine()
            appendLine("""\resumeSectionType{Education}""")
            cv.education.forEach { edu ->
                appendLine(
                    """\resumeQuadHeading{${escapeLatex(edu.institution)}}{${escapeLatex(edu.dates)}}{${escapeLatex(edu.degree)}}{${escapeLatex(edu.location)}}"""
                )
                if (edu.details.isNotBlank()) {
                    appendLine("""\begin{itemize}[leftmargin=0.2in, itemsep=1pt, parsep=0pt]""")
                    appendLine("""  \resumeItem{${escapeLatex(edu.details)}}""")
                    appendLine("""\end{itemize}""")
                }
            }
        }

        if (cv.certifications.isNotEmpty()) {
            appendLine()
            appendLine("""\resumeSectionType{Certifications}""")
            appendLine("""\begin{itemize}[leftmargin=0.2in, itemsep=1pt, parsep=0pt]""")
            cv.certifications.forEach { cert ->
                appendLine("""  \resumeItem{${escapeLatex(cert)}}""")
            }
            appendLine("""\end{itemize}""")
        }

        appendLine()
        appendLine("""\end{document}""")
    }

    private fun normalizeUrl(url: String): String {
        val trimmed = url.trim()
        return if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) trimmed else "https://$trimmed"
    }
}
