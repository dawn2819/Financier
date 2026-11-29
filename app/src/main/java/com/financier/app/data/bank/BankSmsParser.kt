package com.financier.app.data.bank

import com.financier.app.common.MoneyValidator
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.SimpleDateFormat
import java.util.Locale

data class ParsedBankTransaction(
    val amount: Double,
    val type: String, // "INCOME" | "EXPENSE"
    val currency: String = "VND", // "VND" | "USD"
    val note: String,
    val dateMs: Long,
    val bankName: String
)

object BankSmsParser {
    private val bankSenderPatterns = listOf(
        Regex("(^|[^A-Z0-9])(VCB|VIETCOMBANK)([^A-Z0-9]|$)"),
        Regex("(^|[^A-Z0-9])(TCB|TECHCOMBANK)([^A-Z0-9]|$)"),
        Regex("(^|[^A-Z0-9])(MB|MBBANK)([^A-Z0-9]|$)"),
        Regex("(^|[^A-Z0-9])ACB([^A-Z0-9]|$)"),
        Regex("(^|[^A-Z0-9])(VPB|VPBANK)([^A-Z0-9]|$)"),
        Regex("(^|[^A-Z0-9])BIDV([^A-Z0-9]|$)"),
        Regex("(^|[^A-Z0-9])(AGR|AGRIBANK)([^A-Z0-9]|$)"),
        Regex("(^|[^A-Z0-9])(VTB|VIETINBANK)([^A-Z0-9]|$)"),
        Regex("(^|[^A-Z0-9])(TPB|TPBANK)([^A-Z0-9]|$)")
    )

    // Matches signed delta with explicit currency indicator to reject phone numbers/dates/ambiguous bare integers.
    private val SIGNED_AMOUNT_REGEX = Regex(
        """(?:([+-])\s*\$\s*([\d,\.]+)(?![A-Za-z0-9]))|(?:([+-])\s*([\d,\.]+)\s*(USD|usd|VND|VNĐ|vnd|vnđ|đ|Đ|d|D)(?![A-Za-z0-9]))"""
    )

    fun parse(sender: String, body: String): ParsedBankTransaction? {
        if (!isBankSender(sender)) return null
        val cleanBody = body.replace("\r\n", " ").replace("\n", " ").trim()
        if (cleanBody.isEmpty()) return null
        val normalizedSender = sender.uppercase(Locale.ROOT)

        // 1. Detect Bank
        val bankName = when {
            normalizedSender.contains("VCB") || normalizedSender.contains("VIETCOMBANK") -> "Vietcombank"
            normalizedSender.contains("TCB") || normalizedSender.contains("TECHCOMBANK") -> "Techcombank"
            normalizedSender.contains("MB") || normalizedSender.contains("MBBANK") -> "MB Bank"
            normalizedSender.contains("ACB") -> "ACB"
            normalizedSender.contains("VPB") || normalizedSender.contains("VPBANK") -> "VPBank"
            normalizedSender.contains("BIDV") -> "BIDV"
            normalizedSender.contains("AGR") || normalizedSender.contains("AGRIBANK") -> "Agribank"
            normalizedSender.contains("VTB") || normalizedSender.contains("VIETINBANK") -> "VietinBank"
            normalizedSender.contains("TPB") || normalizedSender.contains("TPBANK") -> "TPBank"
            else -> return null
        }

        // 2. Extract sign, currency, and exact decimal amount
        val amountMatch = SIGNED_AMOUNT_REGEX.find(cleanBody) ?: return null
        val isDollarPrefix = amountMatch.groupValues[1].isNotEmpty()
        val sign = if (isDollarPrefix) amountMatch.groupValues[1] else amountMatch.groupValues[3]
        val rawNumber = if (isDollarPrefix) amountMatch.groupValues[2] else amountMatch.groupValues[4]
        val currency = when {
            isDollarPrefix || amountMatch.groupValues[5].equals("USD", ignoreCase = true) -> "USD"
            else -> "VND"
        }

        val parsedDecimal = parseStrictBankAmount(rawNumber, currency) ?: return null
        val check = MoneyValidator.validatePositiveAmount(parsedDecimal.toDouble(), currency)
        if (check !is MoneyValidator.ValidationResult.Valid) return null
        val type = if (sign == "+") "INCOME" else "EXPENSE"

        // 3. Extract description
        val descKeywords = listOf("ND:", "GD:", "Noi dung:", "Noi dung GD:", "Mota:", "nội dung:")
        var note = ""
        for (keyword in descKeywords) {
            val idx = cleanBody.indexOf(keyword, ignoreCase = true)
            if (idx != -1) {
                note = cleanBody.substring(idx + keyword.length).trim()
                break
            }
        }
        if (note.isEmpty()) {
            note = "Giao dịch qua SMS ngân hàng $bankName"
        }

        // 4. Extract Date
        val dateRegex = Regex("(\\d{2}[/-]\\d{2}[/-]\\d{4}|\\d{2}[/-]\\d{2})")
        val dateMatch = dateRegex.find(cleanBody)
        var dateMs = System.currentTimeMillis()
        if (dateMatch != null) {
            val dateStr = dateMatch.groupValues[1]
            try {
                val format = if (dateStr.contains("/")) {
                    if (dateStr.length == 5) SimpleDateFormat("dd/MM", Locale.getDefault())
                    else SimpleDateFormat("dd/MM/yyyy", Locale.getDefault())
                } else {
                    if (dateStr.length == 5) SimpleDateFormat("dd-MM", Locale.getDefault())
                    else SimpleDateFormat("dd-MM-yyyy", Locale.getDefault())
                }
                format.parse(dateStr)?.let {
                    dateMs = it.time
                    if (dateStr.length == 5) {
                        val cal = java.util.Calendar.getInstance()
                        val currentYear = cal.get(java.util.Calendar.YEAR)
                        cal.time = it
                        cal.set(java.util.Calendar.YEAR, currentYear)
                        dateMs = cal.timeInMillis
                    }
                }
            } catch (_: Exception) {
            }
        }

        return ParsedBankTransaction(
            amount = check.decimal.toDouble(),
            type = type,
            currency = currency,
            note = note.take(200),
            dateMs = dateMs,
            bankName = bankName
        )
    }

    internal fun parseStrictBankAmount(rawToken: String, currency: String): BigDecimal? {
        val token = rawToken.trim()
        if (token.isEmpty() || token.length > 24) return null
        if (!token.first().isDigit() || !token.last().isDigit()) return null
        if (token.contains("..") || token.contains(",,") || token.contains(".,") || token.contains(",.")) return null

        val hasComma = token.contains(',')
        val hasDot = token.contains('.')

        val normalized = when {
            hasComma && hasDot -> {
                val lastComma = token.lastIndexOf(',')
                val lastDot = token.lastIndexOf('.')
                val decIdx = maxOf(lastComma, lastDot)
                val decSep = token[decIdx]
                val grpSep = if (decSep == '.') ',' else '.'
                val intPart = token.substring(0, decIdx)
                val fracPart = token.substring(decIdx + 1)
                if (intPart.contains(decSep)) return null
                if (!fracPart.matches(Regex("^\\d{1,2}$"))) return null
                val grpRegex = Regex("^\\d{1,3}(${Regex.escape(grpSep.toString())}\\d{3})+$")
                if (!intPart.matches(grpRegex)) return null
                "${intPart.replace(grpSep.toString(), "")}.$fracPart"
            }
            hasComma -> {
                when {
                    token.matches(Regex("^\\d{1,3}(,\\d{3})+$")) -> token.replace(",", "")
                    token.matches(Regex("^\\d+,\\d{1,2}$")) -> token.replace(',', '.')
                    else -> return null
                }
            }
            hasDot -> {
                when {
                    // Dot thousands grouping in VND (e.g. 150.000 VND); reject ambiguous 1.500 USD.
                    currency == "VND" && token.matches(Regex("^\\d{1,3}(\\.\\d{3})+$")) -> token.replace(".", "")
                    token.matches(Regex("^\\d+\\.\\d{1,2}$")) -> token
                    else -> return null
                }
            }
            else -> {
                if (!token.matches(Regex("^\\d+$"))) return null
                token
            }
        }

        val bd = try {
            BigDecimal(normalized).stripTrailingZeros()
        } catch (_: NumberFormatException) {
            return null
        }

        val allowedScale = MoneyValidator.scaleForCurrency(currency)
        val actualScale = bd.scale().coerceAtLeast(0)
        if (actualScale > allowedScale) return null
        return bd.setScale(allowedScale, RoundingMode.UNNECESSARY)
    }

    fun isBankSender(sender: String): Boolean {
        val normalized = sender.uppercase(Locale.ROOT)
        return bankSenderPatterns.any { it.containsMatchIn(normalized) }
    }
}
