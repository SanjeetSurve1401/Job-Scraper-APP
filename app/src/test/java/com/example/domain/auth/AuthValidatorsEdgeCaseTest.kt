package com.example.domain.auth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AuthValidatorsEdgeCaseTest {

    @Test
    fun `validateEmail accepts valid emails including plus tags, subdomains, and outer whitespace`() {
        val validEmails = listOf(
            "user@example.com",
            "first.last+jobpulse@sub.domain.co.in",
            "  UPPER_CASE-123@Example.ORG  ",
            "a@b.io"
        )
        for (email in validEmails) {
            assertNull("Expected valid email: '$email'", AuthValidators.validateEmail(email))
        }
    }

    @Test
    fun `validateEmail rejects blank, whitespace, and malformed email addresses`() {
        assertEquals("Email address is required.", AuthValidators.validateEmail(""))
        assertEquals("Email address is required.", AuthValidators.validateEmail("   \t\n "))

        val invalidEmails = listOf(
            "plainaddress",
            "@missinglocal.com",
            "missingdomain@",
            "user@domain",
            "user@domain.c",
            "user name@example.com",
            "user@@example.com",
            "user@domain.com!"
        )
        for (email in invalidEmails) {
            val error = AuthValidators.validateEmail(email)
            assertNotNull("Expected validation error for '$email'", error)
            assertTrue(error!!.contains("valid email", ignoreCase = true))
        }
    }

    @Test
    fun `validatePhone enforces 7 to 15 digit bounds, strips formatting, and rejects blank inputs`() {
        assertEquals("Phone number is required.", AuthValidators.validatePhone("+91", ""))
        assertEquals("Phone number is required.", AuthValidators.validatePhone("+91", "   ---() "))
        assertNotNull("6 digits must fail", AuthValidators.validatePhone("+91", "123456"))
        assertNull("7 digits minimum boundary must pass", AuthValidators.validatePhone("+91", "1234567"))
        assertNull("Formatted 10-digit number must pass", AuthValidators.validatePhone("+1", "(555) 234-5678"))
        assertNull("15 digits maximum boundary must pass", AuthValidators.validatePhone("+44", "123456789012345"))
        assertNotNull("16 digits must fail", AuthValidators.validatePhone("+44", "1234567890123456"))

        assertEquals("Select a country code.", AuthValidators.validatePhone("", "9876543210"))
        assertEquals("Select a country code.", AuthValidators.validatePhone("   ", "9876543210"))
    }

    @Test
    fun `normalizePhone prefixes plus sign when missing and strips non-digit separators`() {
        assertEquals("+919876543210", AuthValidators.normalizePhone("91", "98765-43210"))
        assertEquals("+15551234567", AuthValidators.normalizePhone("  +1 ", "(555) 123-4567"))
    }

    @Test
    fun `validateFullName enforces required, min 2, and max 80 trimmed character boundaries`() {
        assertEquals("Full name is required.", AuthValidators.validateFullName(""))
        assertEquals("Full name is required.", AuthValidators.validateFullName("    "))
        assertNotNull("Single char must fail", AuthValidators.validateFullName("A"))
        assertNotNull("Single char with padding must fail", AuthValidators.validateFullName("  A  "))
        assertNull("2 chars must pass", AuthValidators.validateFullName("Al"))
        assertNull("80 chars must pass", AuthValidators.validateFullName("A".repeat(80)))
        assertNull("80 chars with outer spaces must pass after trim", AuthValidators.validateFullName("  ${"A".repeat(80)}  "))
        assertNotNull("81 chars must fail", AuthValidators.validateFullName("A".repeat(81)))
    }

    @Test
    fun `evaluatePasswordStrength transitions cleanly across EMPTY, WEAK, invalid FAIR, valid FAIR, and STRONG`() {
        val empty = AuthValidators.evaluatePasswordStrength("")
        assertEquals(PasswordStrengthLevel.EMPTY, empty.level)
        assertFalse(empty.isValid)

        val whitespaceOnly = AuthValidators.evaluatePasswordStrength("        ")
        assertEquals(PasswordStrengthLevel.WEAK, whitespaceOnly.level)
        assertFalse(whitespaceOnly.isValid)

        val weakLower = AuthValidators.evaluatePasswordStrength("abcdefgh")
        assertEquals(PasswordStrengthLevel.WEAK, weakLower.level)
        assertFalse(weakLower.isValid)

        val shortAllClasses = AuthValidators.evaluatePasswordStrength("Ab1!")
        assertEquals(PasswordStrengthLevel.FAIR, shortAllClasses.level)
        assertFalse("Passwords shorter than 8 chars must remain invalid", shortAllClasses.isValid)

        val fairMissingTwo = AuthValidators.evaluatePasswordStrength("Abcdefgh")
        assertEquals(PasswordStrengthLevel.FAIR, fairMissingTwo.level)
        assertFalse(fairMissingTwo.isValid)

        val fairValid = AuthValidators.evaluatePasswordStrength("Abcdefg1")
        assertEquals(PasswordStrengthLevel.FAIR, fairValid.level)
        assertTrue(fairValid.isValid)

        val strong = AuthValidators.evaluatePasswordStrength("Abcdef1!")
        assertEquals(PasswordStrengthLevel.STRONG, strong.level)
        assertTrue(strong.isValid)
    }

    @Test
    fun `maskIdentifier masks emails and phones safely across short and standard boundary lengths`() {
        assertEquals("jo******@example.com", AuthValidators.maskIdentifier("  john.doe@example.com ", isEmail = true))
        assertEquals("ab**@example.com", AuthValidators.maskIdentifier("ab@example.com", isEmail = true))
        assertEquals("a@example.com", AuthValidators.maskIdentifier("a@example.com", isEmail = true))
        assertEquals("no-at-sign", AuthValidators.maskIdentifier("no-at-sign", isEmail = true))

        assertEquals("+91****210", AuthValidators.maskIdentifier(" +919876543210 ", isEmail = false))
        assertEquals("1234", AuthValidators.maskIdentifier("1234", isEmail = false))
        assertEquals("", AuthValidators.maskIdentifier("   ", isEmail = false))
    }

    @Test
    fun `COUNTRY_CODES exposes non-empty unique ISO entries with plus-prefixed dial codes`() {
        assertTrue(AuthValidators.COUNTRY_CODES.isNotEmpty())
        val isos = AuthValidators.COUNTRY_CODES.map { it.iso }
        assertEquals("ISO country codes must be unique", isos.size, isos.toSet().size)
        assertTrue(AuthValidators.COUNTRY_CODES.all { it.dialCode.startsWith("+") && it.name.isNotBlank() })
    }
}
