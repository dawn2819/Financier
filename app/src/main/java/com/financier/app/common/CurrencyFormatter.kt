package com.financier.app.common

import java.math.BigDecimal
import java.text.NumberFormat
import java.util.Locale

object CurrencyFormatter {

    fun convert(amount: Double, from: String, to: String): Double {
        return MoneyValidator.convertExact(amount, from, to).toDouble()
    }

    fun format(amount: Double, currency: String): String {
        val safeAmount = if (amount.isNaN() || !amount.isFinite()) 0.0 else amount
        val scaled = try {
            val scale = MoneyValidator.scaleForCurrency(currency)
            BigDecimal.valueOf(safeAmount).setScale(scale, java.math.RoundingMode.HALF_UP)
        } catch (_: Exception) {
            BigDecimal.ZERO
        }
        return when (currency) {
            "VND" -> {
                val formatter = NumberFormat.getNumberInstance(Locale("vi", "VN"))
                formatter.maximumFractionDigits = 0
                "${formatter.format(scaled)} ₫"
            }
            "USD" -> {
                val formatter = NumberFormat.getCurrencyInstance(Locale.US)
                formatter.format(scaled)
            }
            else -> "${scaled.toLong()} ₫"
        }
    }

    fun formatShort(amount: Double, currency: String): String {
        val safeAmount = if (amount.isNaN() || !amount.isFinite()) 0.0 else amount
        return when {
            safeAmount >= 1_000_000_000 -> "${String.format(Locale.US, "%.1f", safeAmount / 1_000_000_000)}T ${getCurrencySymbol(currency)}"
            safeAmount >= 1_000_000 -> "${String.format(Locale.US, "%.1f", safeAmount / 1_000_000)}Tr ${getCurrencySymbol(currency)}"
            safeAmount >= 1_000 -> "${String.format(Locale.US, "%.1f", safeAmount / 1_000)}K ${getCurrencySymbol(currency)}"
            else -> format(safeAmount, currency)
        }
    }

    fun getCurrencySymbol(currency: String): String = when (currency) {
        "VND" -> "₫"
        "USD" -> "$"
        else -> "₫"
    }

    /** Format raw number with thousands separators (no currency symbol) */
    fun formatRaw(amount: Long): String {
        val formatter = NumberFormat.getNumberInstance(Locale("vi", "VN"))
        formatter.maximumFractionDigits = 0
        return formatter.format(amount)
    }
}
