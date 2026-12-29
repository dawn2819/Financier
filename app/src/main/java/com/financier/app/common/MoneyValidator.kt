package com.financier.app.common

import java.math.BigDecimal
import java.math.RoundingMode

/**
 * Validates monetary inputs across all write gates (isFinite, domain, currency scale, ceiling)
 * and provides exact BigDecimal arithmetic for ledger balances and currency conversions.
 */
object MoneyValidator {

    val SUPPORTED_CURRENCIES: Set<String> = setOf("VND", "USD")

    private val VND_MAX = BigDecimal("1000000000000") // 1e12 VND
    private val USD_MAX = BigDecimal("100000000.00")  // 1e8 USD
    private val USD_TO_VND_RATE = BigDecimal("25000")

    sealed class ValidationResult {
        data class Valid(val decimal: BigDecimal, val currency: String) : ValidationResult()
        data class Invalid(val reason: String, val currency: String) : ValidationResult()
    }

    fun normalizeCurrency(currency: String?): String? {
        val norm = currency?.trim()?.uppercase() ?: return null
        return if (norm in SUPPORTED_CURRENCIES) norm else null
    }

    fun scaleForCurrency(currency: String): Int = when (currency.uppercase()) {
        "USD" -> 2
        else -> 0
    }

    fun maxAmountForCurrency(currency: String): BigDecimal = when (currency.uppercase()) {
        "USD" -> USD_MAX
        else -> VND_MAX
    }

    fun validatePositiveAmount(amount: Double, currency: String?): ValidationResult {
        val normCurrency = normalizeCurrency(currency)
            ?: return ValidationResult.Invalid("Unsupported currency", currency.orEmpty())
        val decimal = toCheckedDecimal(amount, normCurrency)
            ?: return ValidationResult.Invalid("Amount fails finite/scale check", normCurrency)
        if (decimal <= BigDecimal.ZERO) {
            return ValidationResult.Invalid("Amount must be positive", normCurrency)
        }
        if (decimal > maxAmountForCurrency(normCurrency)) {
            return ValidationResult.Invalid("Amount exceeds limit", normCurrency)
        }
        return ValidationResult.Valid(decimal, normCurrency)
    }

    fun validateInitialBalance(amount: Double, currency: String?): ValidationResult {
        val normCurrency = normalizeCurrency(currency)
            ?: return ValidationResult.Invalid("Unsupported currency", currency.orEmpty())
        val decimal = toCheckedDecimal(amount, normCurrency)
            ?: return ValidationResult.Invalid("Initial balance fails finite/scale check", normCurrency)
        if (decimal < BigDecimal.ZERO) {
            return ValidationResult.Invalid("Initial balance cannot be negative", normCurrency)
        }
        if (decimal > maxAmountForCurrency(normCurrency)) {
            return ValidationResult.Invalid("Initial balance exceeds limit", normCurrency)
        }
        return ValidationResult.Valid(decimal, normCurrency)
    }

    fun parsePositiveAmountString(raw: String?, currency: String?): BigDecimal? {
        val normCurrency = normalizeCurrency(currency) ?: return null
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.length > 24) return null
        // Reject scientific notation, NaN, Infinity, or signs.
        if (!trimmed.matches(Regex("^\\d+(?:\\.\\d+)?$"))) return null
        val decimal = try {
            BigDecimal(trimmed).stripTrailingZeros()
        } catch (_: NumberFormatException) {
            return null
        }
        val maxScale = scaleForCurrency(normCurrency)
        val effectiveScale = decimal.scale().coerceAtLeast(0)
        if (effectiveScale > maxScale) return null
        val scaled = decimal.setScale(maxScale, RoundingMode.UNNECESSARY)
        if (scaled <= BigDecimal.ZERO || scaled > maxAmountForCurrency(normCurrency)) return null
        return scaled
    }

    fun toCheckedDecimal(amount: Double, normCurrency: String): BigDecimal? {
        if (amount.isNaN() || !amount.isFinite()) return null
        val bd = try {
            BigDecimal.valueOf(amount).stripTrailingZeros()
        } catch (_: NumberFormatException) {
            return null
        }
        val maxScale = scaleForCurrency(normCurrency)
        val effectiveScale = bd.scale().coerceAtLeast(0)
        if (effectiveScale > maxScale) return null
        return bd.setScale(maxScale, RoundingMode.UNNECESSARY)
    }

    fun sumDecimals(values: Iterable<Double>, currency: String): BigDecimal {
        val scale = scaleForCurrency(currency)
        var acc = BigDecimal.ZERO.setScale(scale, RoundingMode.UNNECESSARY)
        for (value in values) {
            if (!value.isNaN() && value.isFinite()) {
                acc = acc.add(BigDecimal.valueOf(value))
            }
        }
        return acc.setScale(scale, RoundingMode.HALF_UP)
    }

    fun convertExact(amount: Double, fromCurrency: String, toCurrency: String): BigDecimal {
        if (amount.isNaN() || !amount.isFinite()) return BigDecimal.ZERO
        return convertExact(BigDecimal.valueOf(amount), fromCurrency, toCurrency)
    }

    /**
     * Converts an exact [BigDecimal] monetary amount from [fromCurrency] to [toCurrency]
     * without intermediate Double rounding, rounded to [toCurrency]'s scale with HALF_UP.
     */
    fun convertExact(amount: BigDecimal, fromCurrency: String, toCurrency: String): BigDecimal {
        val from = normalizeCurrency(fromCurrency) ?: return amount
        val to = normalizeCurrency(toCurrency) ?: return amount
        val targetScale = scaleForCurrency(to)
        if (from == to) return amount.setScale(targetScale, RoundingMode.HALF_UP)
        return when {
            from == "USD" && to == "VND" ->
                amount.multiply(USD_TO_VND_RATE).setScale(targetScale, RoundingMode.HALF_UP)
            from == "VND" && to == "USD" ->
                amount.divide(USD_TO_VND_RATE, targetScale, RoundingMode.HALF_UP)
            else -> amount.setScale(targetScale, RoundingMode.HALF_UP)
        }
    }
}
