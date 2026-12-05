package com.example.domain.auth

data class CountryCodeOption(
    val iso: String,
    val name: String,
    val dialCode: String
)

enum class PasswordStrengthLevel(val label: String, val fraction: Float) {
    EMPTY("", 0f),
    WEAK("Weak", 0.30f),
    FAIR("Fair", 0.65f),
    STRONG("Strong", 1.0f)
}

data class PasswordStrengthEvaluation(
    val level: PasswordStrengthLevel,
    val isValid: Boolean,
    val hint: String
)

object AuthValidators {
    private val EMAIL_REGEX = Regex("^[A-Za-z0-9+_.-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$")

    val COUNTRY_CODES: List<CountryCodeOption> = listOf(
        CountryCodeOption("IN", "India", "+91"),
        CountryCodeOption("US", "United States", "+1"),
        CountryCodeOption("GB", "United Kingdom", "+44"),
        CountryCodeOption("AE", "UAE", "+971"),
        CountryCodeOption("SG", "Singapore", "+65"),
        CountryCodeOption("AU", "Australia", "+61"),
        CountryCodeOption("DE", "Germany", "+49"),
        CountryCodeOption("CA", "Canada", "+1"),
        CountryCodeOption("FR", "France", "+33"),
        CountryCodeOption("JP", "Japan", "+81")
    )

    fun validateFullName(raw: String): String? {
        val trimmed = raw.trim()
        return when {
            trimmed.isEmpty() -> "Full name is required."
            trimmed.length < 2 -> "Enter at least 2 characters."
            trimmed.length > 80 -> "Name is too long (max 80 characters)."
            else -> null
        }
    }

    fun validateEmail(raw: String): String? {
        val trimmed = raw.trim()
        return when {
            trimmed.isEmpty() -> "Email address is required."
            !EMAIL_REGEX.matches(trimmed) -> "Enter a valid email address (e.g., name@domain.com)."
            else -> null
        }
    }

    fun normalizePhone(dialCode: String, localDigits: String): String {
        val cleanDial = dialCode.trim().let { if (it.startsWith("+")) it else "+$it" }
        val digitsOnly = localDigits.filter { it.isDigit() }
        return "$cleanDial$digitsOnly"
    }

    fun validatePhone(dialCode: String, localDigits: String): String? {
        val digitsOnly = localDigits.filter { it.isDigit() }
        return when {
            digitsOnly.isEmpty() -> "Phone number is required."
            digitsOnly.length < 7 || digitsOnly.length > 15 -> "Enter a valid phone number (7–15 digits)."
            dialCode.isBlank() -> "Select a country code."
            else -> null
        }
    }

    fun evaluatePasswordStrength(password: String): PasswordStrengthEvaluation {
        if (password.isEmpty()) {
            return PasswordStrengthEvaluation(
                level = PasswordStrengthLevel.EMPTY,
                isValid = false,
                hint = "Min 8 chars with uppercase, lowercase, number, and symbol."
            )
        }
        val hasMinLen = password.length >= 8
        val hasUpper = password.any { it.isUpperCase() }
        val hasLower = password.any { it.isLowerCase() }
        val hasDigit = password.any { it.isDigit() }
        val hasSymbol = password.any { !it.isLetterOrDigit() }

        val criteriaMet = listOf(hasMinLen, hasUpper, hasLower, hasDigit, hasSymbol).count { it }
        val missing = buildList {
            if (!hasMinLen) add("8+ chars")
            if (!hasUpper) add("uppercase")
            if (!hasLower) add("lowercase")
            if (!hasDigit) add("number")
            if (!hasSymbol) add("symbol")
        }

        return when {
            criteriaMet <= 2 -> PasswordStrengthEvaluation(
                level = PasswordStrengthLevel.WEAK,
                isValid = false,
                hint = "Weak — add: ${missing.joinToString(", ")}"
            )
            !hasMinLen || criteriaMet < 4 -> PasswordStrengthEvaluation(
                level = PasswordStrengthLevel.FAIR,
                isValid = false,
                hint = "Almost there — add: ${missing.joinToString(", ")}"
            )
            criteriaMet == 4 -> PasswordStrengthEvaluation(
                level = PasswordStrengthLevel.FAIR,
                isValid = true,
                hint = "Good password (optional: add ${missing.joinToString(", ")} for Strong)"
            )
            else -> PasswordStrengthEvaluation(
                level = PasswordStrengthLevel.STRONG,
                isValid = true,
                hint = "Strong password"
            )
        }
    }

    fun maskIdentifier(identifier: String, isEmail: Boolean): String {
        val trimmed = identifier.trim()
        if (isEmail) {
            val at = trimmed.indexOf('@')
            if (at <= 1) return trimmed
            val local = trimmed.substring(0, at)
            val domain = trimmed.substring(at)
            val visible = local.take(2)
            return "$visible${"*".repeat((local.length - 2).coerceAtLeast(2))}$domain"
        }
        if (trimmed.length <= 4) return trimmed
        val prefix = trimmed.take(3)
        val suffix = trimmed.takeLast(3)
        return "$prefix****$suffix"
    }
}
