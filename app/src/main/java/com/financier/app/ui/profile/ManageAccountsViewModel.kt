package com.financier.app.ui.profile

import android.content.Context
import androidx.lifecycle.*
import androidx.room.withTransaction
import com.financier.app.common.CardAccountSanitizer
import com.financier.app.common.MoneyValidator
import com.financier.app.common.SessionManager
import com.financier.app.data.local.AppDatabase
import com.financier.app.data.local.entity.FinancialAccountEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ManageAccountsViewModel(context: Context, private val userId: Long) : ViewModel() {

    enum class AccountRemoveOutcome { ARCHIVED, DELETED, DENIED }

    private val appContext = context.applicationContext
    private val db: AppDatabase by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { AppDatabase.getDatabase(appContext) }
    private val accountDao by lazy { db.financialAccountDao() }

    val accounts: LiveData<List<FinancialAccountEntity>> = liveData(Dispatchers.IO) {
        emitSource(accountDao.getAccountsByUser(userId))
    }

    fun addAccount(
        name: String,
        type: String,
        currency: String,
        colorHex: String,
        cardLast4: String? = null,
        isLinked: Boolean = false,
        walletType: String? = null
    ) {
        if (!SessionManager.isSessionUnlocked(appContext) || userId <= 0L) return
        val normCurrency = MoneyValidator.normalizeCurrency(currency) ?: return
        val initCheck = MoneyValidator.validateInitialBalance(0.0, normCurrency)
        if (initCheck !is MoneyValidator.ValidationResult.Valid) return
        val cleanName = name.trim().take(64)
        if (cleanName.isEmpty()) return

        val sanitizedLast4 = CardAccountSanitizer.extractLast4Digits(cardLast4)
        viewModelScope.launch(Dispatchers.IO) {
            accountDao.insertAccount(
                FinancialAccountEntity(
                    userId = userId,
                    name = cleanName,
                    accountType = type,
                    initialBalance = initCheck.decimal.toDouble(),
                    currency = normCurrency,
                    colorHex = colorHex,
                    icon = getIconForType(type),
                    cardLast4 = sanitizedLast4,
                    isLinked = isLinked,
                    walletType = walletType
                )
            )
        }
    }

    fun updateAccountBankSettings(
        account: FinancialAccountEntity,
        isLinked: Boolean,
        cardLast4: String?
    ) {
        if (!SessionManager.isSessionUnlocked(appContext) || account.userId != userId) return
        val sanitized = CardAccountSanitizer.extractLast4Digits(cardLast4)
        viewModelScope.launch(Dispatchers.IO) {
            accountDao.updateAccount(
                account.copy(
                    isLinked = if (account.accountType == "BANK") isLinked else account.isLinked,
                    cardLast4 = sanitized
                )
            )
        }
    }

    fun deleteAccount(account: FinancialAccountEntity) {
        deleteOrArchiveAccount(account) {}
    }

    fun deleteOrArchiveAccount(
        account: FinancialAccountEntity,
        onComplete: (AccountRemoveOutcome) -> Unit
    ) {
        if (!SessionManager.isSessionUnlocked(appContext) || account.userId != userId) {
            onComplete(AccountRemoveOutcome.DENIED)
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            val outcome = removeOrArchiveAccount(db, userId, account.id)
            withContext(Dispatchers.Main) {
                onComplete(outcome)
            }
        }
    }

    private fun getIconForType(type: String): String = when (type) {
        "CASH" -> "account_balance_wallet"
        "BANK" -> "account_balance"
        "CREDIT_CARD" -> "credit_card"
        "E_WALLET" -> "phone_android"
        else -> "account_balance_wallet"
    }

    companion object {
        internal suspend fun removeOrArchiveAccount(
            db: AppDatabase,
            userId: Long,
            accountId: Long
        ): AccountRemoveOutcome = db.withTransaction {
            val accountDao = db.financialAccountDao()
            val txCount = db.transactionDao().countTransactionsForAccount(userId, accountId)
            val p2pCount = db.p2pTransferDao().countTransfersForAccount(accountId)
            val res = if (txCount > 0 || p2pCount > 0) {
                if (accountDao.archiveAccountByIdForUser(accountId, userId) > 0) {
                    AccountRemoveOutcome.ARCHIVED
                } else AccountRemoveOutcome.DENIED
            } else {
                if (accountDao.deleteAccountByIdForUser(accountId, userId) > 0) {
                    AccountRemoveOutcome.DELETED
                } else AccountRemoveOutcome.DENIED
            }
            if (res != AccountRemoveOutcome.DENIED) {
                val settings = db.settingsDao().getSettingsByUser(userId)
                if (settings != null && settings.selectedAccountId == accountId) {
                    db.settingsDao().updateSettings(settings.copy(selectedAccountId = -1L))
                }
            }
            res
        }
    }

    class Factory(private val ctx: Context, private val userId: Long) : ViewModelProvider.Factory {
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            @Suppress("UNCHECKED_CAST")
            return ManageAccountsViewModel(ctx, userId) as T
        }
    }
}
