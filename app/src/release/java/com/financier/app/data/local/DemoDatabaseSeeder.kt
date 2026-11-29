package com.financier.app.data.local

import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Release builds never seed shared demo accounts, sample transactions, or demo invoices.
 */
object DemoDatabaseSeeder {

    @Suppress("UNUSED_PARAMETER")
    fun seedIfNewDebugDatabase(db: SupportSQLiteDatabase) {
        // Intentionally empty in release.
    }
}
