package com.financier.app.common

/**
 * Sanitizes card metadata so at most the last 4 digits are retained.
 */
object CardAccountSanitizer {

    fun extractLast4Digits(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val digits = raw.filter { it.isDigit() }
        if (digits.isEmpty()) return null
        return digits.takeLast(4)
    }

    fun isValidOptionalLast4(raw: String): Boolean {
        if (raw.isEmpty()) return true
        return raw.length == 4 && raw.all { it.isDigit() }
    }
}
