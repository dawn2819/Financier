package com.financier.app.common

object Constants {
    // Gemini API
    const val GEMINI_BASE_URL = "https://generativelanguage.googleapis.com/"
    const val GEMINI_HOST = "generativelanguage.googleapis.com"

    val PREFERRED_GEMINI_MODELS = listOf(
        "gemini-2.5-flash",
        "gemini-2.0-flash",
        "gemini-2.5-flash-lite"
    )

    val ALLOWED_GEMINI_MODEL_REGEX = Regex("^gemini-[a-z0-9._-]{2,64}$", RegexOption.IGNORE_CASE)
    val USERNAME_REGEX = Regex("^[a-z0-9._-]{3,32}$")
    val RESERVED_USERNAMES = setOf("all", "system", "admin", "root", "null", "none")

    fun isValidUsername(username: String): Boolean {
        val clean = username.trim().lowercase()
        return USERNAME_REGEX.matches(clean) && clean !in RESERVED_USERNAMES
    }

    // Categories (fallback constants for legacy call sites)
    val EXPENSE_CATEGORIES = listOf(
        "food", "transport", "shopping", "health",
        "entertainment", "housing", "education", "gym",
        "bills", "travel", "pets", "others"
    )
    val INCOME_CATEGORIES = listOf(
        "salary", "freelance", "investment", "gift", "others"
    )

    // Account types
    val ACCOUNT_TYPES = listOf("CASH", "BANK", "EWALLET", "SAVINGS")

    // Colors for categories
    val CATEGORY_COLORS = mapOf(
        "food" to "#E9789A",
        "transport" to "#659CEB",
        "shopping" to "#E7A14B",
        "health" to "#E66D78",
        "entertainment" to "#9B78D4",
        "housing" to "#A97965",
        "education" to "#42AEB8",
        "gym" to "#CF5D98",
        "bills" to "#DA7759",
        "travel" to "#4E9EC9",
        "pets" to "#77A95A",
        "income" to "#188B76",
        "salary" to "#188B76",
        "others" to "#788397"
    )
}
