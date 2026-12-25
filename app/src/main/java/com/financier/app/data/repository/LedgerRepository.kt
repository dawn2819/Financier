package com.financier.app.data.repository

import android.content.Context
import androidx.room.withTransaction
import com.financier.app.common.CategoryCatalog
import com.financier.app.common.MoneyValidator
import com.financier.app.common.SecurityUtils
import com.financier.app.data.bank.BankSmsParser
import com.financier.app.data.local.AppDatabase
import com.financier.app.data.local.entity.BankSmsLogEntity
import com.financier.app.data.local.entity.BudgetEntity
import com.financier.app.data.local.entity.CategoryEntity
import com.financier.app.data.local.entity.FinancialAccountEntity
import com.financier.app.data.local.entity.InvoiceEntity
import com.financier.app.data.local.entity.P2pTransferEntity
import com.financier.app.data.local.entity.TransactionEntity
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale
import java.util.UUID

/**
 * Unified transactional ledger write gateway enforcing ownership, finite decimal scale checks,
 * same-currency rules, idempotency keys, optimistic version checks, dynamic category binding,
 * budget threshold evaluation, and unambiguous linked-account resolution.
 */
object LedgerRepository {

    private const val SMS_DEDUP_WINDOW_MS = 120_000L
    const val LINK_P2P_SENT = "P2P_SENT"
    const val LINK_P2P_RECEIVED = "P2P_RECEIVED"
    const val LINK_P2P_REVERSAL_SENT = "P2P_REVERSAL_SENT"
    const val LINK_P2P_REVERSAL_RECEIVED = "P2P_REVERSAL_RECEIVED"
    const val LINK_BILL_PAYMENT = "BILL_PAYMENT"
    const val LINK_BILL_RECEIPT = "BILL_RECEIPT"

    enum class P2pRejectReason {
        INVALID_REQUEST,
        INVALID_AMOUNT,
        RECIPIENT_NOT_FOUND,
        SELF_TRANSFER,
        ACCOUNT_NOT_FOUND
    }

    sealed class P2pTransferResult {
        data class Success(
            val txCode: String,
            val currency: String,
            val amount: Double,
            val recipientDisplayName: String,
            val recipientUsername: String,
            val senderAccountName: String,
            val timestampMs: Long,
            val idempotentReplay: Boolean
        ) : P2pTransferResult()

        data class CurrencyMismatch(val expectedCurrency: String) : P2pTransferResult()
        data class InsufficientFunds(val available: BigDecimal, val currency: String) : P2pTransferResult()
        data class Rejected(val reason: P2pRejectReason) : P2pTransferResult()
    }

    sealed class BillPayResult {
        data class Success(
            val account: FinancialAccountEntity,
            val paidAmount: Double,
            val timestampMs: Long,
            val alerts: List<BudgetAlertManager.PendingBudgetAlert> = emptyList()
        ) : BillPayResult()

        object InvalidAmount : BillPayResult()
        object VndAccountRequired : BillPayResult()
        data class InsufficientFunds(val available: BigDecimal, val currency: String) : BillPayResult()
        object AccessDeniedOrAlreadyPaid : BillPayResult()
    }

    sealed class SmsImportResult {
        data class Imported(
            val transactionId: Long,
            val account: FinancialAccountEntity,
            val bankName: String,
            val amount: Double,
            val type: String,
            val currency: String,
            val alerts: List<BudgetAlertManager.PendingBudgetAlert> = emptyList()
        ) : SmsImportResult()

        object Duplicate : SmsImportResult()
        object InvalidOrUnsupported : SmsImportResult()
        data class MissingLinkedAccount(val bankName: String, val currency: String) : SmsImportResult()
        data class AmbiguousLinkedAccounts(val bankName: String, val currency: String) : SmsImportResult()
    }

    sealed class ManualTxOutcome {
        data class Saved(
            val transactionId: Long,
            val alerts: List<BudgetAlertManager.PendingBudgetAlert>
        ) : ManualTxOutcome()

        object VersionConflict : ManualTxOutcome()
        object ImmutableLinkedTransaction : ManualTxOutcome()
        data class Failed(val reason: String) : ManualTxOutcome()
    }

    sealed class DeleteTxOutcome {
        object Deleted : DeleteTxOutcome()
        data class ReversedP2p(val reversalTxCode: String) : DeleteTxOutcome()
        object NotAllowedOrAlreadyReversed : DeleteTxOutcome()
    }

    sealed class CategoryOpResult {
        data class Success(val category: CategoryEntity) : CategoryOpResult()
        object Deleted : CategoryOpResult()
        object InUseArchiveOnly : CategoryOpResult()
        object DuplicateNameOrCode : CategoryOpResult()
        data class Invalid(val message: String) : CategoryOpResult()
    }

    private class DuplicateAbortException : RuntimeException()
    private class InsufficientFundsAbortException(
        val available: BigDecimal,
        val currency: String
    ) : RuntimeException()

    fun computeAccountBalance(
        account: FinancialAccountEntity,
        transactions: List<TransactionEntity>
    ): BigDecimal {
        val scale = MoneyValidator.scaleForCurrency(account.currency)
        var bal = BigDecimal.valueOf(account.initialBalance)
        for (tx in transactions) {
            if (!tx.amount.isFinite()) continue
            val delta = BigDecimal.valueOf(tx.amount)
            bal = if (tx.type == "INCOME") bal.add(delta) else bal.subtract(delta)
        }
        return bal.setScale(scale, RoundingMode.HALF_UP)
    }

    private suspend fun resolveOrEnsureCategoryInTx(
        db: AppDatabase,
        userId: Long,
        type: String,
        requestedCategoryId: Long?,
        requestedCode: String,
        appContext: Context? = null
    ): CategoryEntity {
        val cleanType = if (type.equals("INCOME", ignoreCase = true)) "INCOME" else "EXPENSE"
        val categoryDao = db.categoryDao()
        CategoryCatalog.ensureDefaultsForUser(categoryDao, userId, appContext)

        if (requestedCategoryId != null && requestedCategoryId > 0L) {
            val found = categoryDao.getCategoryByIdForUser(requestedCategoryId, userId)
            if (found != null && found.type.equals(cleanType, ignoreCase = true)) {
                return found
            }
        }

        val cleanCode = requestedCode.trim().lowercase(Locale.US).ifBlank { "others" }
        categoryDao.getCategoryByCodeForUser(userId, cleanType, cleanCode)?.let { return it }

        val custom = CategoryEntity(
            userId = userId,
            code = cleanCode,
            name = cleanCode.replaceFirstChar { it.uppercase() },
            type = cleanType,
            iconKey = if (cleanType == "INCOME") "income" else "others",
            colorHex = if (cleanType == "INCOME") "#188B76" else "#788397",
            isDefault = false,
            isArchived = false,
            sortOrder = 200
        )
        val insertedId = categoryDao.insertCategory(custom)
        return custom.copy(id = insertedId)
    }

    suspend fun saveManualTransaction(
        db: AppDatabase,
        userId: Long,
        accountId: Long,
        amount: Double,
        type: String,
        category: String,
        note: String,
        dateMs: Long,
        existingTransactionId: Long? = null,
        categoryId: Long? = null,
        expectedVersion: Int? = null,
        appContext: Context? = null
    ): Result<Long> {
        return when (
            val outcome = saveManualTransactionWithOutcome(
                db = db,
                userId = userId,
                accountId = accountId,
                amount = amount,
                type = type,
                category = category,
                note = note,
                dateMs = dateMs,
                existingTransactionId = existingTransactionId,
                categoryId = categoryId,
                expectedVersion = expectedVersion,
                appContext = appContext
            )
        ) {
            is ManualTxOutcome.Saved -> Result.success(outcome.transactionId)
            ManualTxOutcome.VersionConflict -> Result.failure(IllegalStateException("Version conflict"))
            ManualTxOutcome.ImmutableLinkedTransaction -> Result.failure(IllegalStateException("Immutable transaction"))
            is ManualTxOutcome.Failed -> Result.failure(IllegalArgumentException(outcome.reason))
        }
    }

    suspend fun saveManualTransactionWithOutcome(
        db: AppDatabase,
        userId: Long,
        accountId: Long,
        amount: Double,
        type: String,
        category: String,
        note: String,
        dateMs: Long,
        existingTransactionId: Long? = null,
        categoryId: Long? = null,
        expectedVersion: Int? = null,
        appContext: Context? = null
    ): ManualTxOutcome {
        if (userId <= 0L || (type != "INCOME" && type != "EXPENSE")) {
            return ManualTxOutcome.Failed("Invalid transaction owner or type")
        }

        val outcome = db.withTransaction {
            saveManualTransactionInTx(
                db = db,
                userId = userId,
                accountId = accountId,
                amount = amount,
                type = type,
                category = category,
                note = note,
                dateMs = dateMs,
                existingTransactionId = existingTransactionId,
                categoryId = categoryId,
                expectedVersion = expectedVersion,
                appContext = appContext
            )
        }

        if (appContext != null && outcome is ManualTxOutcome.Saved && outcome.alerts.isNotEmpty()) {
            BudgetAlertManager.dispatchPostCommitNotifications(appContext, db, userId, outcome.alerts)
        }
        return outcome
    }

    internal suspend fun saveManualTransactionInTx(
        db: AppDatabase,
        userId: Long,
        accountId: Long,
        amount: Double,
        type: String,
        category: String,
        note: String,
        dateMs: Long,
        existingTransactionId: Long? = null,
        categoryId: Long? = null,
        expectedVersion: Int? = null,
        appContext: Context? = null
    ): ManualTxOutcome {
        val account = db.financialAccountDao().getAccountByIdForUser(accountId, userId)
            ?.takeIf { it.isActive }
            ?: return ManualTxOutcome.Failed("Account not accessible")

        val checked = MoneyValidator.validatePositiveAmount(amount, account.currency)
        if (checked !is MoneyValidator.ValidationResult.Valid) {
            return ManualTxOutcome.Failed("Invalid amount")
        }

        val resolvedCategory = resolveOrEnsureCategoryInTx(
            db = db,
            userId = userId,
            type = type,
            requestedCategoryId = categoryId,
            requestedCode = category,
            appContext = appContext
        )

        val cleanNote = note.trim().take(250)
        val txDao = db.transactionDao()

        return if (existingTransactionId != null && existingTransactionId > 0L) {
            val existing = txDao.getTransactionByIdForUser(existingTransactionId, userId)
                ?: return ManualTxOutcome.Failed("Transaction not found for user")

            if (existing.linkType != null ||
                db.p2pTransferDao().findByTransactionId(existing.id) != null ||
                existing.isSmsSynced
            ) {
                return ManualTxOutcome.ImmutableLinkedTransaction
            }
            if (expectedVersion != null && existing.version != expectedVersion) {
                return ManualTxOutcome.VersionConflict
            }

            val updated = existing.copy(
                accountId = account.id,
                amount = checked.decimal.toDouble(),
                type = type,
                category = resolvedCategory.code,
                categoryId = resolvedCategory.id,
                note = cleanNote,
                dateMs = dateMs,
                version = existing.version + 1
            )
            txDao.updateTransaction(updated)

            val alerts = if (type == "EXPENSE" || existing.type == "EXPENSE") {
                BudgetAlertManager.evaluateInTransaction(
                    db = db,
                    userId = userId,
                    affectedTimestamps = listOf(existing.dateMs, dateMs)
                )
            } else {
                emptyList()
            }
            ManualTxOutcome.Saved(updated.id, alerts)
        } else {
            val id = txDao.insertTransaction(
                TransactionEntity(
                    userId = userId,
                    accountId = account.id,
                    amount = checked.decimal.toDouble(),
                    type = type,
                    category = resolvedCategory.code,
                    categoryId = resolvedCategory.id,
                    note = cleanNote,
                    dateMs = dateMs,
                    isSmsSynced = false,
                    version = 1
                )
            )
            val alerts = if (type == "EXPENSE") {
                BudgetAlertManager.evaluateInTransaction(
                    db = db,
                    userId = userId,
                    affectedTimestamps = listOf(dateMs)
                )
            } else {
                emptyList()
            }
            ManualTxOutcome.Saved(id, alerts)
        }
    }

    suspend fun deleteOrReverseTransaction(
        db: AppDatabase,
        userId: Long,
        transactionId: Long,
        appContext: Context? = null,
        timestampMs: Long = System.currentTimeMillis()
    ): DeleteTxOutcome {
        if (userId <= 0L || transactionId <= 0L) return DeleteTxOutcome.NotAllowedOrAlreadyReversed

        var postCommitAlerts: List<BudgetAlertManager.PendingBudgetAlert> = emptyList()
        val outcome = db.withTransaction {
            val existing = db.transactionDao().getTransactionByIdForUser(transactionId, userId)
                ?: return@withTransaction DeleteTxOutcome.NotAllowedOrAlreadyReversed

            val p2p = db.p2pTransferDao().findByTransactionId(existing.id)
            if (p2p != null) {
                if (p2p.status == "REVERSED" || p2p.senderUserId != userId) {
                    return@withTransaction DeleteTxOutcome.NotAllowedOrAlreadyReversed
                }
                val senderAcc = db.financialAccountDao().getAccountByIdForUser(p2p.senderAccountId, p2p.senderUserId)
                val recipientAcc = db.financialAccountDao().getAccountByIdForUser(p2p.recipientAccountId, p2p.recipientUserId)
                if (senderAcc == null || recipientAcc == null) {
                    return@withTransaction DeleteTxOutcome.NotAllowedOrAlreadyReversed
                }

                val senderIncomeCat = resolveOrEnsureCategoryInTx(db, p2p.senderUserId, "INCOME", null, "transfer", appContext)
                val recipientExpenseCat = resolveOrEnsureCategoryInTx(db, p2p.recipientUserId, "EXPENSE", null, "transfer", appContext)

                val revCode = "REV-${p2p.txCode}"
                db.transactionDao().insertTransaction(
                    TransactionEntity(
                        userId = p2p.senderUserId,
                        accountId = senderAcc.id,
                        amount = p2p.amount,
                        type = "INCOME",
                        category = senderIncomeCat.code,
                        categoryId = senderIncomeCat.id,
                        note = "Đảo giao dịch P2P ${p2p.txCode}",
                        dateMs = timestampMs,
                        linkType = LINK_P2P_REVERSAL_SENT,
                        linkId = revCode,
                        version = 1
                    )
                )
                db.transactionDao().insertTransaction(
                    TransactionEntity(
                        userId = p2p.recipientUserId,
                        accountId = recipientAcc.id,
                        amount = p2p.amount,
                        type = "EXPENSE",
                        category = recipientExpenseCat.code,
                        categoryId = recipientExpenseCat.id,
                        note = "Thu hồi giao dịch P2P ${p2p.txCode}",
                        dateMs = timestampMs,
                        linkType = LINK_P2P_REVERSAL_RECEIVED,
                        linkId = revCode,
                        version = 1
                    )
                )
                db.p2pTransferDao().updateTransferStatus(p2p.id, "REVERSED")
                postCommitAlerts = BudgetAlertManager.evaluateInTransaction(db, userId, listOf(existing.dateMs, timestampMs))
                return@withTransaction DeleteTxOutcome.ReversedP2p(revCode)
            }

            if (existing.linkType != null) {
                return@withTransaction DeleteTxOutcome.NotAllowedOrAlreadyReversed
            }

            val deleted = db.transactionDao().deleteByIdForUser(existing.id, userId)
            if (deleted <= 0) {
                return@withTransaction DeleteTxOutcome.NotAllowedOrAlreadyReversed
            }
            if (existing.type == "EXPENSE") {
                postCommitAlerts = BudgetAlertManager.evaluateInTransaction(db, userId, listOf(existing.dateMs))
            }
            DeleteTxOutcome.Deleted
        }

        if (appContext != null && postCommitAlerts.isNotEmpty()) {
            BudgetAlertManager.dispatchPostCommitNotifications(appContext, db, userId, postCommitAlerts)
        }
        return outcome
    }

    suspend fun saveOrUpdateBudget(
        db: AppDatabase,
        userId: Long,
        categoryCode: String,
        categoryId: Long?,
        limit: Double,
        month: Int,
        year: Int,
        appContext: Context? = null,
        inputCurrency: String? = null
    ): List<BudgetAlertManager.PendingBudgetAlert> {
        if (userId <= 0L || month !in 1..12) return emptyList()
        val alerts = db.withTransaction {
            saveOrUpdateBudgetInTx(
                db = db,
                userId = userId,
                categoryCode = categoryCode,
                categoryId = categoryId,
                limit = limit,
                month = month,
                year = year,
                appContext = appContext,
                inputCurrency = inputCurrency
            ).second
        }
        if (appContext != null && alerts.isNotEmpty()) {
            BudgetAlertManager.dispatchPostCommitNotifications(appContext, db, userId, alerts)
        }
        return alerts
    }

    internal suspend fun saveOrUpdateBudgetInTx(
        db: AppDatabase,
        userId: Long,
        categoryCode: String,
        categoryId: Long?,
        limit: Double,
        month: Int,
        year: Int,
        appContext: Context? = null,
        inputCurrency: String? = null
    ): Pair<Long?, List<BudgetAlertManager.PendingBudgetAlert>> {
        val targetCurrency = db.settingsDao().getSettingsByUser(userId)?.currency ?: "VND"
        val sourceCurrency = MoneyValidator.normalizeCurrency(inputCurrency) ?: targetCurrency
        val validInput = MoneyValidator.validatePositiveAmount(limit, sourceCurrency)
        if (validInput !is MoneyValidator.ValidationResult.Valid) return null to emptyList()

        val cat = resolveOrEnsureCategoryInTx(db, userId, "EXPENSE", categoryId, categoryCode, appContext)
        val existing = db.budgetDao().getBudgetByCategoryOrId(userId, cat.id, cat.code, month, year)
        val savedBudgetId = if (existing != null) {
            val lockedCurrency = MoneyValidator.normalizeCurrency(existing.currency) ?: targetCurrency
            val convertedLimitBd = MoneyValidator.convertExact(
                validInput.decimal.toDouble(),
                sourceCurrency,
                lockedCurrency
            ).setScale(MoneyValidator.scaleForCurrency(lockedCurrency), java.math.RoundingMode.HALF_UP)
            val validLocked = MoneyValidator.validatePositiveAmount(convertedLimitBd.toDouble(), lockedCurrency)
            if (validLocked !is MoneyValidator.ValidationResult.Valid) return null to emptyList()
            db.budgetDao().updateBudget(
                existing.copy(
                    category = cat.code,
                    categoryId = cat.id,
                    limitAmount = validLocked.decimal.toDouble(),
                    currency = lockedCurrency,
                    version = existing.version + 1
                )
            )
            existing.id
        } else {
            db.budgetDao().insertBudget(
                BudgetEntity(
                    userId = userId,
                    category = cat.code,
                    categoryId = cat.id,
                    limitAmount = validInput.decimal.toDouble(),
                    currency = sourceCurrency,
                    month = month,
                    year = year,
                    version = 1
                )
            )
        }
        val alerts = BudgetAlertManager.evaluateInTransaction(
            db = db,
            userId = userId,
            affectedTimestamps = emptyList(),
            explicitPeriods = listOf(month to year)
        )
        return savedBudgetId to alerts
    }

    suspend fun createCategory(
        db: AppDatabase,
        userId: Long,
        name: String,
        type: String,
        iconKey: String,
        colorHex: String
    ): CategoryOpResult {
        if (userId <= 0L) return CategoryOpResult.Invalid("Invalid user")
        val cleanName = name.trim().take(40)
        if (cleanName.isBlank()) return CategoryOpResult.Invalid("Name required")
        val cleanType = if (type.equals("INCOME", ignoreCase = true)) "INCOME" else "EXPENSE"

        return db.withTransaction {
            CategoryCatalog.ensureDefaultsForUser(db.categoryDao(), userId)
            val existing = db.categoryDao().getAllCategoriesByTypeSync(userId, cleanType)
            if (existing.any { it.name.equals(cleanName, ignoreCase = true) }) {
                return@withTransaction CategoryOpResult.DuplicateNameOrCode
            }
            val suffix = UUID.randomUUID().toString().replace("-", "").take(6)
            val code = CategoryCatalog.slugFromName(cleanName, suffix)
            val maxOrder = existing.maxOfOrNull { it.sortOrder } ?: 0
            val entity = CategoryEntity(
                userId = userId,
                code = code,
                name = cleanName,
                type = cleanType,
                iconKey = CategoryCatalog.ICON_CHOICES.firstOrNull { it.key == iconKey }?.key ?: "others",
                colorHex = CategoryCatalog.validColorOrDefault(colorHex),
                isDefault = false,
                isArchived = false,
                sortOrder = maxOrder + 1
            )
            val id = db.categoryDao().insertCategory(entity)
            CategoryOpResult.Success(entity.copy(id = id))
        }
    }

    suspend fun renameOrUpdateCategory(
        db: AppDatabase,
        userId: Long,
        categoryId: Long,
        newName: String,
        newIconKey: String? = null,
        newColorHex: String? = null
    ): CategoryOpResult {
        if (userId <= 0L || categoryId <= 0L) return CategoryOpResult.Invalid("Invalid arguments")
        val cleanName = newName.trim().take(40)
        if (cleanName.isBlank()) return CategoryOpResult.Invalid("Name required")

        return db.withTransaction {
            val target = db.categoryDao().getCategoryByIdForUser(categoryId, userId)
                ?: return@withTransaction CategoryOpResult.Invalid("Category not found")
            val sameType = db.categoryDao().getAllCategoriesByTypeSync(userId, target.type)
            if (sameType.any { it.id != target.id && it.name.equals(cleanName, ignoreCase = true) }) {
                return@withTransaction CategoryOpResult.DuplicateNameOrCode
            }
            val updated = target.copy(
                name = cleanName,
                iconKey = newIconKey ?: target.iconKey,
                colorHex = if (newColorHex != null) CategoryCatalog.validColorOrDefault(newColorHex) else target.colorHex
            )
            db.categoryDao().updateCategory(updated)
            CategoryOpResult.Success(updated)
        }
    }

    suspend fun setCategoryArchived(
        db: AppDatabase,
        userId: Long,
        categoryId: Long,
        archived: Boolean
    ): CategoryOpResult {
        if (userId <= 0L || categoryId <= 0L) return CategoryOpResult.Invalid("Invalid arguments")
        return db.withTransaction {
            val target = db.categoryDao().getCategoryByIdForUser(categoryId, userId)
                ?: return@withTransaction CategoryOpResult.Invalid("Category not found")
            val updated = target.copy(isArchived = archived)
            db.categoryDao().updateCategory(updated)
            CategoryOpResult.Success(updated)
        }
    }

    suspend fun deleteUnusedCategory(
        db: AppDatabase,
        userId: Long,
        categoryId: Long
    ): CategoryOpResult {
        if (userId <= 0L || categoryId <= 0L) return CategoryOpResult.Invalid("Invalid arguments")
        return db.withTransaction {
            val target = db.categoryDao().getCategoryByIdForUser(categoryId, userId)
                ?: return@withTransaction CategoryOpResult.Invalid("Category not found")
            val txCount = db.categoryDao().countTransactionsUsingCategory(userId, target.id, target.type, target.code)
            val budgetCount = db.categoryDao().countBudgetsUsingCategory(userId, target.id, target.code)
            if (txCount > 0 || budgetCount > 0 || target.isDefault) {
                return@withTransaction CategoryOpResult.InUseArchiveOnly
            }
            db.categoryDao().deleteCategoryByIdForUser(target.id, userId)
            CategoryOpResult.Deleted
        }
    }

    suspend fun executeP2pTransfer(
        db: AppDatabase,
        senderUserId: Long,
        recipientUsername: String,
        senderAccountId: Long,
        amount: Double,
        note: String,
        clientRequestId: String,
        timestampMs: Long = System.currentTimeMillis(),
        appContext: Context? = null
    ): P2pTransferResult {
        val trimmedReqId = clientRequestId.trim()
        if (senderUserId <= 0L || trimmedReqId.isEmpty()) {
            return P2pTransferResult.Rejected(P2pRejectReason.INVALID_REQUEST)
        }

        var postCommitAlerts: List<BudgetAlertManager.PendingBudgetAlert> = emptyList()
        val result = db.withTransaction {
            val existing = db.p2pTransferDao().findByRequestId(trimmedReqId)
            if (existing != null) {
                if (existing.senderUserId != senderUserId) {
                    return@withTransaction P2pTransferResult.Rejected(P2pRejectReason.INVALID_REQUEST)
                }
                val recipientUser = db.userDao().getUserById(existing.recipientUserId)
                val senderAcc = db.financialAccountDao().getAccountByIdForUser(existing.senderAccountId, senderUserId)
                return@withTransaction P2pTransferResult.Success(
                    txCode = existing.txCode,
                    currency = existing.currency,
                    amount = existing.amount,
                    recipientDisplayName = recipientUser?.displayName ?: recipientUsername,
                    recipientUsername = recipientUser?.username ?: recipientUsername,
                    senderAccountName = senderAcc?.name ?: "",
                    timestampMs = existing.createdAt,
                    idempotentReplay = true
                )
            }

            val senderAccount = db.financialAccountDao().getAccountByIdForUser(senderAccountId, senderUserId)
                ?.takeIf { it.isActive }
                ?: return@withTransaction P2pTransferResult.Rejected(P2pRejectReason.ACCOUNT_NOT_FOUND)

            val amountCheck = MoneyValidator.validatePositiveAmount(amount, senderAccount.currency)
            if (amountCheck !is MoneyValidator.ValidationResult.Valid) {
                return@withTransaction P2pTransferResult.Rejected(P2pRejectReason.INVALID_AMOUNT)
            }
            val cleanAmountDecimal = amountCheck.decimal
            val cleanAmount = cleanAmountDecimal.toDouble()

            val cleanRecipientName = recipientUsername.removePrefix("@").trim().lowercase()
            val recipient = db.userDao().getUserByUsername(cleanRecipientName)
                ?: return@withTransaction P2pTransferResult.Rejected(P2pRejectReason.RECIPIENT_NOT_FOUND)
            if (recipient.id == senderUserId) {
                return@withTransaction P2pTransferResult.Rejected(P2pRejectReason.SELF_TRANSFER)
            }

            val senderTxs = db.transactionDao().getTransactionsForAccountSync(senderUserId, senderAccount.id)
            val available = computeAccountBalance(senderAccount, senderTxs)
            if (available < cleanAmountDecimal) {
                return@withTransaction P2pTransferResult.InsufficientFunds(available, senderAccount.currency)
            }

            val recipientAccount = db.financialAccountDao().getAccountsByUserSync(recipient.id)
                .firstOrNull { it.currency.equals(senderAccount.currency, ignoreCase = true) }
                ?: return@withTransaction P2pTransferResult.CurrencyMismatch(senderAccount.currency)

            val senderCat = resolveOrEnsureCategoryInTx(db, senderUserId, "EXPENSE", null, "transfer", appContext)
            val recipientCat = resolveOrEnsureCategoryInTx(db, recipient.id, "INCOME", null, "transfer", appContext)

            val senderUser = db.userDao().getUserById(senderUserId)
            val cleanNote = note.trim().ifEmpty { "Chuyển tiền nội bộ" }.take(200)
            val txCode = "FN${timestampMs % 100_000_000L}"
            val senderTxId = db.transactionDao().insertTransaction(
                TransactionEntity(
                    userId = senderUserId,
                    accountId = senderAccount.id,
                    amount = cleanAmount,
                    type = "EXPENSE",
                    category = senderCat.code,
                    categoryId = senderCat.id,
                    note = "Chuyển tiền tới @${recipient.username}: $cleanNote",
                    dateMs = timestampMs,
                    linkType = LINK_P2P_SENT,
                    linkId = txCode,
                    version = 1
                )
            )
            val recipientTxId = db.transactionDao().insertTransaction(
                TransactionEntity(
                    userId = recipient.id,
                    accountId = recipientAccount.id,
                    amount = cleanAmount,
                    type = "INCOME",
                    category = recipientCat.code,
                    categoryId = recipientCat.id,
                    note = "Nhận tiền từ @${senderUser?.username ?: "Financier"}: $cleanNote",
                    dateMs = timestampMs,
                    linkType = LINK_P2P_RECEIVED,
                    linkId = txCode,
                    version = 1
                )
            )
            db.p2pTransferDao().insertTransfer(
                P2pTransferEntity(
                    clientRequestId = trimmedReqId,
                    senderUserId = senderUserId,
                    recipientUserId = recipient.id,
                    senderAccountId = senderAccount.id,
                    recipientAccountId = recipientAccount.id,
                    currency = senderAccount.currency,
                    amount = cleanAmount,
                    note = cleanNote,
                    txCode = txCode,
                    status = "COMPLETED",
                    senderTxId = senderTxId,
                    recipientTxId = recipientTxId,
                    createdAt = timestampMs
                )
            )

            postCommitAlerts = BudgetAlertManager.evaluateInTransaction(db, senderUserId, listOf(timestampMs))

            P2pTransferResult.Success(
                txCode = txCode,
                currency = senderAccount.currency,
                amount = cleanAmount,
                recipientDisplayName = recipient.displayName,
                recipientUsername = recipient.username,
                senderAccountName = senderAccount.name,
                timestampMs = timestampMs,
                idempotentReplay = false
            )
        }

        if (appContext != null && postCommitAlerts.isNotEmpty()) {
            BudgetAlertManager.dispatchPostCommitNotifications(appContext, db, senderUserId, postCommitAlerts)
        }
        return result
    }

    suspend fun executeBillPayment(
        db: AppDatabase,
        payerUserId: Long,
        payerUsername: String,
        preferredAccountId: Long?,
        title: String,
        category: String,
        code: String,
        amount: Double,
        invoice: InvoiceEntity?,
        timestampMs: Long = System.currentTimeMillis(),
        appContext: Context? = null
    ): BillPayResult {
        if (payerUserId <= 0L || payerUsername.isBlank()) {
            return BillPayResult.AccessDeniedOrAlreadyPaid
        }
        val check = MoneyValidator.validatePositiveAmount(amount, "VND")
        if (check !is MoneyValidator.ValidationResult.Valid) {
            return BillPayResult.InvalidAmount
        }
        val validatedDecimal = check.decimal
        val validatedAmount = validatedDecimal.toDouble()

        val result = try {
            db.withTransaction {
                if (invoice != null) {
                    val updated = db.invoiceDao().markInvoicePaidIfAllowed(
                        invoiceId = invoice.id,
                        username = payerUsername,
                        paidByUserId = payerUserId,
                        paidAtMs = timestampMs
                    )
                    if (updated != 1) {
                        return@withTransaction BillPayResult.AccessDeniedOrAlreadyPaid
                    }
                }

                val userAccounts = db.financialAccountDao().getAccountsByUserSync(payerUserId)
                val vndAccount = if (preferredAccountId != null) {
                    userAccounts.firstOrNull { it.id == preferredAccountId && it.currency.equals("VND", true) }
                } else {
                    userAccounts.firstOrNull { it.currency.equals("VND", true) }
                } ?: throw IllegalStateException("VND_ACCOUNT_MISSING")

                val txs = db.transactionDao().getTransactionsForAccountSync(payerUserId, vndAccount.id)
                val available = computeAccountBalance(vndAccount, txs)
                if (available < validatedDecimal) {
                    throw InsufficientFundsAbortException(available, vndAccount.currency)
                }

                val expenseCat = resolveOrEnsureCategoryInTx(db, payerUserId, "EXPENSE", null, category, appContext)
                db.transactionDao().insertTransaction(
                    TransactionEntity(
                        userId = payerUserId,
                        accountId = vndAccount.id,
                        amount = validatedAmount,
                        type = "EXPENSE",
                        category = expenseCat.code,
                        categoryId = expenseCat.id,
                        note = "Thanh toán $title ($code)",
                        dateMs = timestampMs,
                        linkType = LINK_BILL_PAYMENT,
                        linkId = code,
                        version = 1
                    )
                )

                if (invoice != null && invoice.creatorId != payerUserId) {
                    val creatorVndAccount = db.financialAccountDao().getAccountsByUserSync(invoice.creatorId)
                        .firstOrNull { it.currency.equals("VND", true) }
                    if (creatorVndAccount != null) {
                        val creatorCat = resolveOrEnsureCategoryInTx(db, invoice.creatorId, "INCOME", null, "income", appContext)
                        db.transactionDao().insertTransaction(
                            TransactionEntity(
                                userId = invoice.creatorId,
                                accountId = creatorVndAccount.id,
                                amount = validatedAmount,
                                type = "INCOME",
                                category = creatorCat.code,
                                categoryId = creatorCat.id,
                                note = "Thu cước hóa đơn $code từ @$payerUsername",
                                dateMs = timestampMs,
                                linkType = LINK_BILL_RECEIPT,
                                linkId = code,
                                version = 1
                            )
                        )
                    }
                }

                val alerts = BudgetAlertManager.evaluateInTransaction(db, payerUserId, listOf(timestampMs))
                BillPayResult.Success(vndAccount, validatedAmount, timestampMs, alerts)
            }
        } catch (e: InsufficientFundsAbortException) {
            BillPayResult.InsufficientFunds(e.available, e.currency)
        } catch (e: IllegalStateException) {
            if (e.message == "VND_ACCOUNT_MISSING") BillPayResult.VndAccountRequired else throw e
        }

        if (appContext != null && result is BillPayResult.Success && result.alerts.isNotEmpty()) {
            BudgetAlertManager.dispatchPostCommitNotifications(appContext, db, payerUserId, result.alerts)
        }
        return result
    }

    suspend fun importBankSms(
        db: AppDatabase,
        userId: Long,
        sender: String,
        rawBody: String,
        timestampMs: Long,
        appContext: Context? = null
    ): SmsImportResult {
        if (userId <= 0L) return SmsImportResult.InvalidOrUnsupported
        val parsed = BankSmsParser.parse(sender, rawBody) ?: return SmsImportResult.InvalidOrUnsupported

        val normalizedBody = rawBody.replace("\r\n", "\n").trim()
        val bodyFingerprint = "sha256:${SecurityUtils.sha256Hex("sms_body_v1|$normalizedBody")}"
        val dedupKey = SecurityUtils.sha256Hex("${userId}|${sender.trim().uppercase()}|$normalizedBody|$timestampMs")

        val result = try {
            db.withTransaction {
                val recentCount = db.bankSmsLogDao().countRecentDuplicate(
                    userId = userId,
                    smsBody = bodyFingerprint,
                    minTs = timestampMs - SMS_DEDUP_WINDOW_MS,
                    maxTs = timestampMs + SMS_DEDUP_WINDOW_MS
                )
                if (recentCount > 0 || db.bankSmsLogDao().countByDedupKey(userId, dedupKey) > 0) {
                    return@withTransaction SmsImportResult.Duplicate
                }

                val linkedBankAccounts = db.financialAccountDao().getLinkedBankAccountsSync(userId)
                val resolution = resolveLinkedBankAccount(linkedBankAccounts, parsed.bankName, parsed.currency, rawBody)
                val targetAccount = when (resolution) {
                    is AccountResolution.Matched -> resolution.account
                    AccountResolution.Missing -> return@withTransaction SmsImportResult.MissingLinkedAccount(parsed.bankName, parsed.currency)
                    AccountResolution.Ambiguous -> return@withTransaction SmsImportResult.AmbiguousLinkedAccounts(parsed.bankName, parsed.currency)
                }

                val check = MoneyValidator.validatePositiveAmount(parsed.amount, targetAccount.currency)
                if (check !is MoneyValidator.ValidationResult.Valid) {
                    return@withTransaction SmsImportResult.InvalidOrUnsupported
                }

                val defaultCode = if (parsed.type == "INCOME") "income" else "others"
                val cat = resolveOrEnsureCategoryInTx(db, userId, parsed.type, null, defaultCode, appContext)
                val txId = db.transactionDao().insertTransaction(
                    TransactionEntity(
                        userId = userId,
                        accountId = targetAccount.id,
                        amount = check.decimal.toDouble(),
                        type = parsed.type,
                        category = cat.code,
                        categoryId = cat.id,
                        note = "[${parsed.bankName}] ${parsed.note}".take(250),
                        dateMs = parsed.dateMs,
                        isSmsSynced = true,
                        version = 1
                    )
                )

                val insertedLogId = db.bankSmsLogDao().insertLog(
                    BankSmsLogEntity(
                        userId = userId,
                        smsBody = bodyFingerprint,
                        sender = sender.trim(),
                        timestamp = timestampMs,
                        transactionId = txId,
                        dedupKey = dedupKey
                    )
                )
                if (insertedLogId <= 0L) {
                    throw DuplicateAbortException()
                }

                val alerts = if (parsed.type == "EXPENSE") {
                    BudgetAlertManager.evaluateInTransaction(db, userId, listOf(parsed.dateMs))
                } else {
                    emptyList()
                }

                SmsImportResult.Imported(
                    transactionId = txId,
                    account = targetAccount,
                    bankName = parsed.bankName,
                    amount = check.decimal.toDouble(),
                    type = parsed.type,
                    currency = targetAccount.currency,
                    alerts = alerts
                )
            }
        } catch (_: DuplicateAbortException) {
            SmsImportResult.Duplicate
        }

        if (appContext != null && result is SmsImportResult.Imported && result.alerts.isNotEmpty()) {
            BudgetAlertManager.dispatchPostCommitNotifications(appContext, db, userId, result.alerts)
        }
        return result
    }

    internal sealed class AccountResolution {
        data class Matched(val account: FinancialAccountEntity) : AccountResolution()
        object Missing : AccountResolution()
        object Ambiguous : AccountResolution()
    }

    internal fun resolveLinkedBankAccount(
        linkedBankAccounts: List<FinancialAccountEntity>,
        bankName: String,
        currency: String,
        smsBody: String
    ): AccountResolution {
        val candidates = linkedBankAccounts.filter { acc ->
            acc.isActive &&
                acc.isLinked &&
                acc.accountType == "BANK" &&
                acc.currency.equals(currency, ignoreCase = true) &&
                acc.name.contains(bankName, ignoreCase = true)
        }
        if (candidates.isEmpty()) return AccountResolution.Missing
        if (candidates.size == 1) return AccountResolution.Matched(candidates.first())

        val matchedByLast4 = candidates.filter { acc ->
            val last4 = acc.cardLast4?.trim().orEmpty()
            last4.length == 4 && Regex("(?<!\\d)${Regex.escape(last4)}(?!\\d)").containsMatchIn(smsBody)
        }
        return if (matchedByLast4.size == 1) {
            AccountResolution.Matched(matchedByLast4.first())
        } else {
            AccountResolution.Ambiguous
        }
    }
}
