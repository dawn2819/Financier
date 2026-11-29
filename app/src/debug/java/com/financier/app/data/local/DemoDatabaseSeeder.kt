package com.financier.app.data.local

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import com.financier.app.common.CategoryCatalog
import com.financier.app.common.SecurityUtils

/**
 * Debug-only sample data seeder so demo credentials never exist in release builds.
 */
object DemoDatabaseSeeder {

    fun seedIfNewDebugDatabase(db: SupportSQLiteDatabase) {
        val countCursor = db.query("SELECT COUNT(*) FROM users")
        val existingUsers = countCursor.use {
            if (it.moveToFirst()) it.getInt(0) else 0
        }
        if (existingUsers > 0) return

        val now = System.currentTimeMillis()
        val userValues = ContentValues().apply {
            put("username", "dawn")
            put("display_name", "Dawn")
            put("password_hash", SecurityUtils.hashPassword("dawn123"))
            put("role", "admin")
            put("avatar_color", "#7046D2")
            putNull("avatar_path")
            put("created_at", now)
        }
        val userId = db.insert("users", SQLiteDatabase.CONFLICT_ABORT, userValues)
        CategoryCatalog.seedDefaultsViaSql(db, userId, now)

        val cashValues = ContentValues().apply {
            put("user_id", userId)
            put("name", "Tiền mặt")
            put("account_type", "CASH")
            put("initial_balance", 0.0)
            put("currency", "VND")
            put("color_hex", "#7046D2")
            put("icon", "account_balance_wallet")
            put("is_active", 1)
            putNull("card_last4")
            put("is_linked", 0)
            putNull("wallet_type")
            put("created_at", now)
        }
        val cashId = db.insert("financial_accounts", SQLiteDatabase.CONFLICT_ABORT, cashValues)

        val bankValues = ContentValues().apply {
            put("user_id", userId)
            put("name", "Tài khoản ngân hàng")
            put("account_type", "BANK")
            put("initial_balance", 0.0)
            put("currency", "VND")
            put("color_hex", "#659CEB")
            put("icon", "account_balance")
            put("is_active", 1)
            putNull("card_last4")
            put("is_linked", 0)
            putNull("wallet_type")
            put("created_at", now)
        }
        db.insert("financial_accounts", SQLiteDatabase.CONFLICT_ABORT, bankValues)

        val settingsValues = ContentValues().apply {
            put("user_id", userId)
            put("language", "vi")
            put("currency", "VND")
            put("dark_mode", 1)
            put("notifications_on", 1)
            put("biometric_enabled", 0)
            put("selected_account_id", cashId)
        }
        db.insert("app_settings", SQLiteDatabase.CONFLICT_REPLACE, settingsValues)

        val oneDayMs = 86_400_000L
        val sampleTransactions = listOf(
            Triple(10_000_000.0, "INCOME", Pair("income", "Lương tháng 5")) to (now - oneDayMs),
            Triple(150_000.0, "EXPENSE", Pair("food", "Cơm trưa")) to (now - 2 * oneDayMs),
            Triple(50_000.0, "EXPENSE", Pair("transport", "Grab")) to (now - 2 * oneDayMs),
            Triple(500_000.0, "EXPENSE", Pair("shopping", "Mua đồ")) to (now - 3 * oneDayMs),
            Triple(200_000.0, "EXPENSE", Pair("food", "Siêu thị")) to (now - 4 * oneDayMs)
        )
        for ((txInfo, dateMs) in sampleTransactions) {
            val catIdCursor = db.query(
                "SELECT id FROM categories WHERE user_id = ? AND type = ? AND code = ? LIMIT 1",
                arrayOf<Any>(userId, txInfo.second, txInfo.third.first)
            )
            val catId = catIdCursor.use { if (it.moveToFirst()) it.getLong(0) else null }
            val txValues = ContentValues().apply {
                put("user_id", userId)
                put("account_id", cashId)
                put("amount", txInfo.first)
                put("type", txInfo.second)
                put("category", txInfo.third.first)
                if (catId != null) put("category_id", catId) else putNull("category_id")
                put("note", txInfo.third.second)
                put("date_ms", dateMs)
                put("is_sms_synced", 0)
                put("version", 1)
                put("created_at", now)
            }
            db.insert("transactions", SQLiteDatabase.CONFLICT_ABORT, txValues)
        }

        val dueDate = now + 7 * 24 * 3600 * 1000L
        val sampleInvoices = listOf(
            Triple("EVN-2024", "Tiền điện sinh hoạt EVN Kỳ 10/2026", Pair("bills", 450_000.0)),
            Triple("NHA-P302", "Tiền thuê nhà P.302 Tháng 10", Pair("housing", 3_500_000.0))
        )
        for ((code, title, catAndAmount) in sampleInvoices) {
            val invValues = ContentValues().apply {
                put("creator_id", userId)
                put("creator_username", "dawn")
                put("bill_code", code)
                put("target_username", "ALL")
                put("title", title)
                put("category", catAndAmount.first)
                put("amount", catAndAmount.second)
                put("status", "UNPAID")
                put("due_date_ms", dueDate)
                putNull("paid_at_ms")
                putNull("paid_by_user_id")
                put("created_at", now)
            }
            db.insert("invoices", SQLiteDatabase.CONFLICT_ABORT, invValues)
        }
    }
}
