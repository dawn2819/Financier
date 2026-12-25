package com.financier.app.data.repository

import android.content.Context
import androidx.room.withTransaction
import com.financier.app.common.CategoryCatalog
import com.financier.app.common.DateFormatter
import com.financier.app.common.MoneyValidator
import com.financier.app.common.SecurityUtils
import com.financier.app.common.SessionManager
import com.financier.app.data.local.AppDatabase
import com.financier.app.data.local.entity.AiActionAuditEntity
import com.financier.app.data.local.entity.AiActionDraftEntity
import com.financier.app.data.local.entity.CategoryEntity
import java.text.Normalizer
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/**
 * Manages normalized AI action drafts with strict profile/session binding, 5-minute TTL,
 * optimistic source version verification, atomic single-use confirmation in Room transactions,
 * and privacy-safe audit logs.
 */
object AiActionManager {

    const val DRAFT_TTL_MS = 5 * 60 * 1000L

    sealed class DraftConfirmResult {
        data class Executed(
            val actionType: String,
            val targetId: Long,
            val alerts: List<BudgetAlertManager.PendingBudgetAlert>
        ) : DraftConfirmResult()

        object NotFoundOrUnauthorized : DraftConfirmResult()
        object SessionInvalidated : DraftConfirmResult()
        object AlreadyConsumedOrCancelled : DraftConfirmResult()
        object Expired : DraftConfirmResult()
        object VersionConflict : DraftConfirmResult()
        data class Failed(val reason: String) : DraftConfirmResult()
    }

    suspend fun createNormalizedDraft(
        context: Context,
        db: AppDatabase,
        userId: Long,
        sessionToken: String,
        proposal: AiGuardrails.ProposedAction,
        nowMs: Long = System.currentTimeMillis()
    ): AiActionDraftEntity? {
        if (userId <= 0L || sessionToken.isBlank()) return null
        if (proposal.actionType !in AiGuardrails.ALLOWED_ACTION_TYPES) return null

        return db.withTransaction {
            val settings = db.settingsDao().getSettingsByUser(userId)
            val prefCurrency = settings?.currency ?: "VND"
            val accounts = db.financialAccountDao().getAccountsByUserSync(userId).filter { it.isActive }
            val defaultAccount = settings?.selectedAccountId?.let { selId -> accounts.firstOrNull { it.id == selId } }
                ?: accounts.firstOrNull()
                ?: return@withTransaction null

            CategoryCatalog.ensureDefaultsForUser(db.categoryDao(), userId, context)
            val allCategories = db.categoryDao().getCategoriesForUserSync(userId)

            val sessionHash = SecurityUtils.sha256Hex(sessionToken)
            val draftId = UUID.randomUUID().toString()

            when (proposal.actionType) {
                AiGuardrails.ACTION_ADD_MANUAL_TRANSACTION -> {
                    val txType = if (proposal.txType.equals("INCOME", true)) "INCOME" else "EXPENSE"
                    val amountCheck = MoneyValidator.validatePositiveAmount(proposal.amount, defaultAccount.currency)
                    if (amountCheck !is MoneyValidator.ValidationResult.Valid) return@withTransaction null

                    val matchedCat = matchCategory(allCategories, txType, proposal.category)
                        ?: matchCategory(allCategories, txType, "others")
                        ?: return@withTransaction null

                    val draft = AiActionDraftEntity(
                        draftId = draftId,
                        userId = userId,
                        sessionTokenHash = sessionHash,
                        actionType = AiGuardrails.ACTION_ADD_MANUAL_TRANSACTION,
                        status = "PENDING",
                        txType = txType,
                        accountId = defaultAccount.id,
                        accountName = defaultAccount.name,
                        currency = defaultAccount.currency,
                        categoryId = matchedCat.id,
                        categoryCode = matchedCat.code,
                        categoryName = matchedCat.name,
                        amount = amountCheck.decimal.toDouble(),
                        oldLimitAmount = null,
                        note = AiGuardrails.scrubSecrets(proposal.note).take(AiGuardrails.MAX_NOTE_LENGTH),
                        dateMs = nowMs,
                        budgetId = null,
                        budgetMonth = null,
                        budgetYear = null,
                        targetVersion = 0,
                        createdAt = nowMs,
                        expiresAt = nowMs + DRAFT_TTL_MS
                    )
                    db.aiActionDao().insertDraft(draft)
                    draft
                }

                AiGuardrails.ACTION_ADJUST_BUDGET -> {
                    val inputCheck = MoneyValidator.validatePositiveAmount(proposal.amount, prefCurrency)
                    if (inputCheck !is MoneyValidator.ValidationResult.Valid) return@withTransaction null

                    val matchedCat = matchCategory(allCategories, "EXPENSE", proposal.category)
                        ?.takeIf { !it.code.equals("transfer", ignoreCase = true) }
                        ?: return@withTransaction null

                    val (curMonth, curYear) = DateFormatter.monthYearFromTimestamp(nowMs, TimeZone.getDefault())
                    val month = proposal.month ?: curMonth
                    val year = proposal.year ?: curYear
                    val existingBudget = db.budgetDao().getBudgetByCategoryOrId(userId, matchedCat.id, matchedCat.code, month, year)
                    val lockedCurrency = existingBudget?.currency?.let { MoneyValidator.normalizeCurrency(it) } ?: prefCurrency
                    val targetAmountBd = MoneyValidator.convertExact(
                        inputCheck.decimal.toDouble(),
                        prefCurrency,
                        lockedCurrency
                    ).setScale(MoneyValidator.scaleForCurrency(lockedCurrency), java.math.RoundingMode.HALF_UP)
                    val lockedCheck = MoneyValidator.validatePositiveAmount(targetAmountBd.toDouble(), lockedCurrency)
                    if (lockedCheck !is MoneyValidator.ValidationResult.Valid) return@withTransaction null

                    val draft = AiActionDraftEntity(
                        draftId = draftId,
                        userId = userId,
                        sessionTokenHash = sessionHash,
                        actionType = AiGuardrails.ACTION_ADJUST_BUDGET,
                        status = "PENDING",
                        txType = null,
                        accountId = null,
                        accountName = null,
                        currency = lockedCurrency,
                        categoryId = matchedCat.id,
                        categoryCode = matchedCat.code,
                        categoryName = matchedCat.name,
                        amount = lockedCheck.decimal.toDouble(),
                        oldLimitAmount = existingBudget?.limitAmount,
                        note = "",
                        dateMs = nowMs,
                        budgetId = existingBudget?.id,
                        budgetMonth = month,
                        budgetYear = year,
                        targetVersion = existingBudget?.version ?: 0,
                        createdAt = nowMs,
                        expiresAt = nowMs + DRAFT_TTL_MS
                    )
                    db.aiActionDao().insertDraft(draft)
                    draft
                }

                else -> null
            }
        }
    }

    suspend fun confirmDraft(
        context: Context,
        db: AppDatabase,
        draftId: String,
        expectedUserId: Long = SessionManager.getUserId(context),
        expectedSessionToken: String = SessionManager.getSessionToken(context),
        nowMs: Long = System.currentTimeMillis(),
        checkSessionUnlocked: Boolean = true
    ): DraftConfirmResult {
        if (checkSessionUnlocked && !SessionManager.isSessionUnlocked(context)) {
            return DraftConfirmResult.SessionInvalidated
        }
        if (expectedUserId <= 0L || expectedSessionToken.isBlank() || draftId.isBlank()) {
            return DraftConfirmResult.SessionInvalidated
        }

        val tokenHash = SecurityUtils.sha256Hex(expectedSessionToken)
        var pendingAlerts: List<BudgetAlertManager.PendingBudgetAlert> = emptyList()

        val result = db.withTransaction {
            val draft = db.aiActionDao().getDraftByIdForUser(draftId, expectedUserId)
                ?: return@withTransaction DraftConfirmResult.NotFoundOrUnauthorized

            if (draft.sessionTokenHash != tokenHash) {
                if (draft.status == "PENDING") {
                    db.aiActionDao().updatePendingDraftStatus(draftId, expectedUserId, "INVALIDATED")
                }
                insertAudit(db, expectedUserId, draft.actionType, draftId, null, nowMs, "SESSION_INVALIDATED")
                return@withTransaction DraftConfirmResult.SessionInvalidated
            }

            if (draft.status != "PENDING") {
                insertAudit(db, expectedUserId, draft.actionType, draftId, null, nowMs, "REJECTED")
                return@withTransaction DraftConfirmResult.AlreadyConsumedOrCancelled
            }

            if (nowMs > draft.expiresAt) {
                db.aiActionDao().updatePendingDraftStatus(draftId, expectedUserId, "EXPIRED")
                insertAudit(db, expectedUserId, draft.actionType, draftId, null, nowMs, "EXPIRED")
                return@withTransaction DraftConfirmResult.Expired
            }

            when (draft.actionType) {
                AiGuardrails.ACTION_ADD_MANUAL_TRANSACTION -> {
                    val accountId = draft.accountId
                        ?: return@withTransaction DraftConfirmResult.Failed("Missing account")
                    val account = db.financialAccountDao().getAccountByIdForUser(accountId, expectedUserId)
                        ?.takeIf { it.isActive }
                        ?: return@withTransaction DraftConfirmResult.Failed("Account unavailable")

                    if (!account.currency.equals(draft.currency, ignoreCase = true)) {
                        return@withTransaction DraftConfirmResult.VersionConflict
                    }

                    val updatedCount = db.aiActionDao().markDraftConsumedIfPending(draftId, expectedUserId, nowMs)
                    if (updatedCount != 1) {
                        insertAudit(db, expectedUserId, draft.actionType, draftId, null, nowMs, "REJECTED")
                        return@withTransaction DraftConfirmResult.AlreadyConsumedOrCancelled
                    }

                    val txType = draft.txType ?: "EXPENSE"
                    val txOutcome = LedgerRepository.saveManualTransactionInTx(
                        db = db,
                        userId = expectedUserId,
                        accountId = account.id,
                        amount = draft.amount,
                        type = txType,
                        category = draft.categoryCode,
                        note = draft.note,
                        dateMs = draft.dateMs,
                        categoryId = draft.categoryId,
                        appContext = context.applicationContext
                    )
                    if (txOutcome !is LedgerRepository.ManualTxOutcome.Saved) {
                        throw IllegalStateException("Manual tx save failed for draft $draftId")
                    }
                    pendingAlerts = txOutcome.alerts
                    insertAudit(db, expectedUserId, draft.actionType, draftId, txOutcome.transactionId, nowMs, "EXECUTED")
                    DraftConfirmResult.Executed(draft.actionType, txOutcome.transactionId, txOutcome.alerts)
                }

                AiGuardrails.ACTION_ADJUST_BUDGET -> {
                    val month = draft.budgetMonth ?: return@withTransaction DraftConfirmResult.Failed("Missing month")
                    val year = draft.budgetYear ?: return@withTransaction DraftConfirmResult.Failed("Missing year")
                    val currentBudget = db.budgetDao().getBudgetByCategoryOrId(
                        expectedUserId,
                        draft.categoryId,
                        draft.categoryCode,
                        month,
                        year
                    )
                    val currentVersion = currentBudget?.version ?: 0
                    if (currentBudget?.id != draft.budgetId ||
                        currentVersion != draft.targetVersion ||
                        currentBudget?.limitAmount != draft.oldLimitAmount ||
                        (currentBudget != null && !currentBudget.currency.equals(draft.currency, ignoreCase = true))
                    ) {
                        db.aiActionDao().updatePendingDraftStatus(draftId, expectedUserId, "INVALIDATED")
                        insertAudit(db, expectedUserId, draft.actionType, draftId, currentBudget?.id, nowMs, "VERSION_CONFLICT")
                        return@withTransaction DraftConfirmResult.VersionConflict
                    }

                    val updatedCount = db.aiActionDao().markDraftConsumedIfPending(draftId, expectedUserId, nowMs)
                    if (updatedCount != 1) {
                        insertAudit(db, expectedUserId, draft.actionType, draftId, null, nowMs, "REJECTED")
                        return@withTransaction DraftConfirmResult.AlreadyConsumedOrCancelled
                    }

                    val (budgetId, alerts) = LedgerRepository.saveOrUpdateBudgetInTx(
                        db = db,
                        userId = expectedUserId,
                        categoryCode = draft.categoryCode,
                        categoryId = draft.categoryId,
                        limit = draft.amount,
                        month = month,
                        year = year,
                        appContext = context.applicationContext,
                        inputCurrency = draft.currency
                    )
                    val targetId = budgetId ?: throw IllegalStateException("Budget adjustment failed")
                    pendingAlerts = alerts
                    insertAudit(db, expectedUserId, draft.actionType, draftId, targetId, nowMs, "EXECUTED")
                    DraftConfirmResult.Executed(draft.actionType, targetId, alerts)
                }

                else -> DraftConfirmResult.Failed("Unsupported action type")
            }
        }

        if (result is DraftConfirmResult.Executed && pendingAlerts.isNotEmpty()) {
            BudgetAlertManager.dispatchPostCommitNotifications(context.applicationContext, db, expectedUserId, pendingAlerts)
        }
        return result
    }

    suspend fun cancelDraft(
        db: AppDatabase,
        userId: Long,
        draftId: String,
        nowMs: Long = System.currentTimeMillis()
    ) {
        if (userId <= 0L || draftId.isBlank()) return
        db.withTransaction {
            val draft = db.aiActionDao().getDraftByIdForUser(draftId, userId) ?: return@withTransaction
            val updated = db.aiActionDao().updatePendingDraftStatus(draftId, userId, "CANCELLED")
            if (updated == 1) {
                insertAudit(db, userId, draft.actionType, draftId, null, nowMs, "CANCELLED")
            }
        }
    }

    suspend fun invalidateAllPendingDrafts(
        db: AppDatabase,
        userId: Long,
        nowMs: Long = System.currentTimeMillis()
    ) {
        if (userId <= 0L) return
        db.withTransaction {
            val pending = db.aiActionDao().getPendingDraftsForUserSync(userId)
            if (pending.isNotEmpty()) {
                db.aiActionDao().invalidateAllPendingForUser(userId)
                pending.forEach { d ->
                    insertAudit(db, userId, d.actionType, d.draftId, null, nowMs, "SESSION_INVALIDATED")
                }
            }
        }
    }

    private suspend fun insertAudit(
        db: AppDatabase,
        userId: Long,
        actionType: String,
        draftId: String,
        targetInternalId: Long?,
        timestampMs: Long,
        outcome: String
    ) {
        db.aiActionDao().insertAuditLog(
            AiActionAuditEntity(
                userId = userId,
                actionType = actionType,
                draftId = draftId,
                targetInternalId = targetInternalId,
                timestampMs = timestampMs,
                outcome = outcome
            )
        )
    }

    /**
     * Parses clear structured requests in On-Device mode into normalized action proposals
     * (never writing directly without user native confirmation).
     */
    fun tryExtractLocalProposal(
        rawMessage: String,
        categories: List<CategoryEntity>
    ): AiGuardrails.ProposedAction? {
        val norm = normalizeText(rawMessage)
        val amount = extractNumericAmount(norm) ?: return null

        val isBudgetIntent = norm.contains("ngan sach") || norm.contains("han muc") || norm.contains("budget")
        if (isBudgetIntent && (norm.contains("giam") || norm.contains("tang") || norm.contains("dat") || norm.contains("doi") || norm.contains("set") || norm.contains("adjust"))) {
            val cat = categories.firstOrNull {
                it.type == "EXPENSE" && !it.isArchived && norm.contains(normalizeText(it.name))
            } ?: categories.firstOrNull {
                it.type == "EXPENSE" && !it.isArchived && norm.contains(it.code.lowercase(Locale.US))
            } ?: return null
            val cal = Calendar.getInstance()
            return AiGuardrails.ProposedAction(
                actionType = AiGuardrails.ACTION_ADJUST_BUDGET,
                amount = amount,
                category = cat.name,
                month = cal.get(Calendar.MONTH) + 1,
                year = cal.get(Calendar.YEAR)
            )
        }

        val isAddExpense = norm.contains("them chi") || norm.contains("ghi chi") || norm.contains("add expense")
        val isAddIncome = norm.contains("them thu") || norm.contains("ghi thu") || norm.contains("add income")
        if (isAddExpense || isAddIncome) {
            val type = if (isAddIncome) "INCOME" else "EXPENSE"
            val matched = categories.firstOrNull {
                it.type == type && !it.isArchived && norm.contains(normalizeText(it.name))
            } ?: categories.firstOrNull {
                it.type == type && !it.isArchived && norm.contains(it.code.lowercase(Locale.US))
            } ?: categories.firstOrNull { it.type == type && it.code == "others" && !it.isArchived }
                ?: return null
            return AiGuardrails.ProposedAction(
                actionType = AiGuardrails.ACTION_ADD_MANUAL_TRANSACTION,
                txType = type,
                amount = amount,
                category = matched.name,
                note = AiGuardrails.scrubSecrets(rawMessage).take(60)
            )
        }

        return null
    }

    private fun extractNumericAmount(norm: String): Double? {
        val kMatch = Regex("\\b(\\d+(?:[.,]\\d+)?)\\s*(k|nghin|ngan)\\b").find(norm)
        if (kMatch != null) {
            val base = kMatch.groupValues[1].replace(",", ".").toDoubleOrNull() ?: return null
            return base * 1_000.0
        }
        val mMatch = Regex("\\b(\\d+(?:[.,]\\d+)?)\\s*(m|tr|trieu)\\b").find(norm)
        if (mMatch != null) {
            val base = mMatch.groupValues[1].replace(",", ".").toDoubleOrNull() ?: return null
            return base * 1_000_000.0
        }
        val plainMatch = Regex("\\b(\\d{3,12}(?:[.,]\\d{1,2})?)\\b").find(norm) ?: return null
        val cleaned = plainMatch.groupValues[1]
            .replace(Regex("(?<=\\d)[.,](?=\\d{3}(?:\\D|$))"), "")
            .replace(",", ".")
        return cleaned.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }
    }

    private fun matchCategory(
        categories: List<CategoryEntity>,
        type: String,
        requestedNameOrCode: String
    ): CategoryEntity? {
        val targetNorm = normalizeText(requestedNameOrCode)
        val active = categories.filter { it.type.equals(type, ignoreCase = true) && !it.isArchived }
        return active.firstOrNull { normalizeText(it.name) == targetNorm }
            ?: active.firstOrNull { it.code.equals(requestedNameOrCode.trim(), ignoreCase = true) }
            ?: active.firstOrNull { normalizeText(it.name).contains(targetNorm) && targetNorm.length >= 3 }
    }

    private fun normalizeText(text: String): String {
        val temp = Normalizer.normalize(text, Normalizer.Form.NFD)
        return Regex("\\p{InCombiningDiacriticalMarks}+").replace(temp, "")
            .lowercase(Locale.US)
            .replace("đ", "d")
            .trim()
    }
}
