package com.financier.app.ui.profile

import android.content.Context
import androidx.lifecycle.*
import com.financier.app.common.MoneyValidator
import com.financier.app.common.SessionManager
import com.financier.app.data.local.AppDatabase
import com.financier.app.data.local.entity.FinancialAccountEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class ManageAccountsViewModel(context: Context, private val userId: Long) : ViewModel() {

    private val appContext = context.applicationContext
    private val db = AppDatabase.getDatabase(appContext)
    private val accountDao = db.financialAccountDao()

    val accounts: LiveData<List<FinancialAccountEntity>> = accountDao.getAccountsByUser(userId)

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

        val sanitizedLast4 = com.financier.app.common.CardAccountSanitizer.extractLast4Digits(cardLast4)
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

    fun deleteAccount(account: FinancialAccountEntity) {
        if (!SessionManager.isSessionUnlocked(appContext) || account.userId != userId) return
        viewModelScope.launch(Dispatchers.IO) {
            accountDao.deleteAccountByIdForUser(account.id, userId)
        }
    }

    private fun getIconForType(type: String): String = when (type) {
        "CASH" -> "account_balance_wallet"
        "BANK" -> "account_balance"
        "CREDIT_CARD" -> "credit_card"
        "E_WALLET" -> "phone_android"
        else -> "account_balance_wallet"
    }

    class Factory(private val ctx: Context, private val userId: Long) : ViewModelProvider.Factory {
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            @Suppress("UNCHECKED_CAST")
            return ManageAccountsViewModel(ctx, userId) as T
        }
    }
}
