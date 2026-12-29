package com.financier.app.data.local

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Debug-only batch seeder for generating 2,000-10,000 synthetic transactions in a single SQLite
 * transaction so S0/S4 Macrobenchmark and live USB scroll benchmarks reflect realistic scale.
 */
object BenchmarkDataSeeder {

    fun seedSyntheticTransactions(
        db: SupportSQLiteDatabase,
        userId: Long,
        accountId: Long,
        count: Int = 2_000,
        nowMs: Long = System.currentTimeMillis()
    ): Int {
        if (count <= 0 || userId <= 0L || accountId <= 0L) return 0

        val categoryMap = linkedMapOf<Pair<String, String>, Long?>()
        db.query(
            "SELECT id, type, code FROM categories WHERE user_id = ?",
            arrayOf<Any>(userId)
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getLong(0)
                val type = cursor.getString(1)
                val code = cursor.getString(2)
                categoryMap[type to code] = id
            }
        }

        val templates = listOf(
            Triple("EXPENSE", "food", "Cơm trưa văn phòng"),
            Triple("EXPENSE", "food", "Cà phê sáng"),
            Triple("EXPENSE", "transport", "Grab đi làm"),
            Triple("EXPENSE", "shopping", "Siêu thị cuối tuần"),
            Triple("EXPENSE", "bills", "Hóa đơn điện nước"),
            Triple("EXPENSE", "entertainment", "Xem phim cuối tuần"),
            Triple("INCOME", "income", "Thưởng dự án")
        )
        val oneHourMs = 3_600_000L

        db.beginTransaction()
        return try {
            for (i in 0 until count) {
                val tpl = templates[i % templates.size]
                val type = tpl.first
                val code = tpl.second
                val note = "${tpl.third} #${i + 1}"
                val amount = when (code) {
                    "income" -> 1_500_000.0 + ((i % 10) * 100_000.0)
                    "bills" -> 350_000.0 + ((i % 5) * 50_000.0)
                    else -> 35_000.0 + ((i % 20) * 15_000.0)
                }
                val dateMs = nowMs - (i.toLong() * oneHourMs * 2L)
                val catId = categoryMap[type to code]

                val values = ContentValues().apply {
                    put("user_id", userId)
                    put("account_id", accountId)
                    put("amount", amount)
                    put("type", type)
                    put("category", code)
                    if (catId != null) put("category_id", catId) else putNull("category_id")
                    put("note", note)
                    put("date_ms", dateMs)
                    put("is_sms_synced", 0)
                    put("version", 1)
                    put("created_at", nowMs)
                }
                db.insert("transactions", SQLiteDatabase.CONFLICT_ABORT, values)
            }
            db.setTransactionSuccessful()
            count
        } finally {
            db.endTransaction()
        }
    }
}
