package com.financier.app.ui.ai

import android.content.Context
import androidx.lifecycle.*
import com.financier.app.R
import com.financier.app.common.CategoryCatalog
import com.financier.app.common.DateFormatter
import com.financier.app.common.MoneyValidator
import com.financier.app.common.SessionManager
import com.financier.app.data.local.AppDatabase
import com.financier.app.data.local.entity.AiActionDraftEntity
import com.financier.app.data.repository.AiActionManager
import com.financier.app.data.repository.AiRepository
import com.financier.app.data.repository.ModelDiscoveryResult
import com.financier.app.widget.FinanceWidgetProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale
import java.util.TimeZone

data class ChatMessage(
    val text: String,
    val isUser: Boolean,
    val timestamp: Long = System.currentTimeMillis()
)

class AiChatViewModel(private val context: Context, private val userId: Long) : ViewModel() {

    private val appContext = context.applicationContext
    private val db: AppDatabase by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { AppDatabase.getDatabase(appContext) }
    private val aiRepo = AiRepository()

    private val _chatMessages = MutableLiveData<List<ChatMessage>>(emptyList())
    val chatMessages: LiveData<List<ChatMessage>> = _chatMessages

    private val _isLoading = MutableLiveData(false)
    val isLoading: LiveData<Boolean> = _isLoading

    private val _pendingDraft = MutableLiveData<AiActionDraftEntity?>()
    val pendingDraft: LiveData<AiActionDraftEntity?> = _pendingDraft

    private val _actionFeedback = MutableLiveData<Pair<String, Boolean>?>() // msg to ledgerChanged
    val actionFeedback: LiveData<Pair<String, Boolean>?> = _actionFeedback

    private val _suggestedSwitchLocal = MutableLiveData(false)
    val suggestedSwitchLocal: LiveData<Boolean> = _suggestedSwitchLocal

    @Volatile
    private var boundSessionToken: String = ""

    init {
        resetGreeting()
        viewModelScope.launch(Dispatchers.IO) {
            val token = SessionManager.getSessionToken(appContext)
            boundSessionToken = token
            aiRepo.syncSession(userId, token)
        }
    }

    private fun resetGreeting() {
        _chatMessages.value = listOf(
            ChatMessage(
                text = appContext.getString(R.string.ai_initial_greeting),
                isUser = false
            )
        )
    }

    fun startNewConversation() {
        aiRepo.clearHistory()
        aiRepo.syncSession(userId, boundSessionToken)
        _pendingDraft.value = null
        viewModelScope.launch(Dispatchers.IO) {
            AiActionManager.invalidateAllPendingDrafts(db, userId)
        }
        resetGreeting()
    }

    fun ensureActiveSession(): Boolean {
        if (!SessionManager.isSessionUnlocked(appContext) ||
            SessionManager.getUserId(appContext) != userId
        ) {
            invalidateSessionState()
            return false
        }
        val currentToken = SessionManager.getSessionToken(appContext)
        if (currentToken.isBlank()) {
            invalidateSessionState()
            return false
        }
        if (currentToken != boundSessionToken) {
            boundSessionToken = currentToken
            aiRepo.syncSession(userId, currentToken)
            _pendingDraft.value = null
            viewModelScope.launch(Dispatchers.IO) {
                AiActionManager.invalidateAllPendingDrafts(db, userId)
            }
            resetGreeting()
        }
        return true
    }

    private fun invalidateSessionState() {
        aiRepo.clearHistory()
        _pendingDraft.postValue(null)
        viewModelScope.launch(Dispatchers.IO) {
            AiActionManager.invalidateAllPendingDrafts(db, userId)
        }
    }

    fun sendMessage(userText: String) {
        if (_isLoading.value == true) return
        if (!ensureActiveSession()) {
            addAiMessage(appContext.getString(R.string.p2p_session_locked_error))
            return
        }

        addUserMessage(userText)
        _isLoading.value = true
        _suggestedSwitchLocal.value = false

        val expectedToken = boundSessionToken
        viewModelScope.launch(Dispatchers.IO) {
            if (!SessionManager.isSessionUnlocked(appContext) ||
                SessionManager.getUserId(appContext) != userId ||
                SessionManager.getSessionToken(appContext) != expectedToken
            ) {
                aiRepo.clearHistory()
                withContext(Dispatchers.Main) {
                    _isLoading.value = false
                }
                return@launch
            }

            val settings = db.settingsDao().getSettingsByUser(userId)
            val currency = settings?.currency ?: "VND"
            val scale = MoneyValidator.scaleForCurrency(currency)
            val accounts = db.financialAccountDao().getAllAccountsIncludingArchivedSync(userId)
            val accountCurrencies = accounts.associate { it.id to it.currency }

            CategoryCatalog.ensureDefaultsForUser(db.categoryDao(), userId, appContext)
            val categories = db.categoryDao().getCategoriesForUserSync(userId)
            val catsById = categories.associateBy { it.id }
            val catsByKey = CategoryCatalog.indexByTypeAndCode(categories)

            val tz = TimeZone.getDefault()
            val (month, year) = DateFormatter.monthYearFromTimestamp(System.currentTimeMillis(), tz)
            val monthRange = DateFormatter.monthRange(month, year, tz)

            val allTransactions = db.transactionDao().getAllTransactionsSync(userId)
            val monthlyTransactions = allTransactions.filter { monthRange.contains(it.dateMs) }

            var incomeBd = BigDecimal.ZERO
            var expenseBd = BigDecimal.ZERO
            val expensesByCat = mutableMapOf<String, BigDecimal>()
            for (tx in monthlyTransactions) {
                val fromCurrency = accountCurrencies[tx.accountId] ?: "VND"
                val amountBd = MoneyValidator.convertExact(tx.amount, fromCurrency, currency)
                if (tx.type == "INCOME") {
                    incomeBd = incomeBd.add(amountBd)
                } else if (tx.type == "EXPENSE") {
                    expenseBd = expenseBd.add(amountBd)
                    val displayName = CategoryCatalog.resolveAppearance(
                        context = appContext,
                        categoryId = tx.categoryId,
                        code = tx.category,
                        type = "EXPENSE",
                        categoriesById = catsById,
                        categoriesByTypeAndCode = catsByKey
                    ).displayName
                    expensesByCat[displayName] = (expensesByCat[displayName] ?: BigDecimal.ZERO).add(amountBd)
                }
            }

            var initBalBd = BigDecimal.ZERO
            accounts.forEach { acc ->
                initBalBd = initBalBd.add(MoneyValidator.convertExact(acc.initialBalance, acc.currency, currency))
            }
            var netTxBd = BigDecimal.ZERO
            allTransactions.forEach { tx ->
                val fromCurrency = accountCurrencies[tx.accountId] ?: "VND"
                val amtBd = MoneyValidator.convertExact(tx.amount, fromCurrency, currency)
                netTxBd = if (tx.type == "INCOME") netTxBd.add(amtBd) else netTxBd.subtract(amtBd)
            }
            val balance = initBalBd.add(netTxBd).setScale(scale, RoundingMode.HALF_UP).toDouble()
            val income = incomeBd.setScale(scale, RoundingMode.HALF_UP).toDouble()
            val expense = expenseBd.setScale(scale, RoundingMode.HALF_UP).toDouble()

            val topCategories = if (expense > 0.0) {
                expensesByCat.entries
                    .sortedByDescending { it.value }
                    .take(5)
                    .joinToString(", ") { (name, amtBd) ->
                        val share = amtBd.toDouble() / expense * 100.0
                        "$name (${String.format(Locale.getDefault(), "%.0f", share)}%)"
                    }
            } else ""

            val username = SessionManager.getUsername(appContext)
            val unpaidInvoices = try {
                db.invoiceDao().getUnpaidInvoicesForUserSync(username)
            } catch (_: Exception) {
                emptyList()
            }
            val unpaidBillsCount = unpaidInvoices.size
            val unpaidBillsTotal = unpaidInvoices.fold(BigDecimal.ZERO) { acc, inv ->
                acc.add(MoneyValidator.convertExact(inv.amount, "VND", currency))
            }.setScale(scale, RoundingMode.HALF_UP).toDouble()

            val budgets = db.budgetDao().getBudgetsByMonthSync(userId, month, year)
            val budgetSnapshots = budgets.map { b ->
                val catName = CategoryCatalog.resolveAppearance(
                    context = appContext,
                    categoryId = b.categoryId,
                    code = b.category,
                    type = "EXPENSE",
                    categoriesById = catsById,
                    categoriesByTypeAndCode = catsByKey
                ).displayName
                val convertedLimit = MoneyValidator.convertExact(b.limitAmount, b.currency, currency)
                    .setScale(scale, RoundingMode.HALF_UP).toDouble()
                "$catName: limit $convertedLimit $currency (locked ${b.limitAmount} ${b.currency}, ${b.month}/${b.year})"
            }

            val result = aiRepo.sendMessage(
                context = appContext,
                db = db,
                userMessage = userText,
                totalBalance = balance,
                monthlyIncome = income,
                monthlyExpense = expense,
                currency = currency,
                topCategories = topCategories,
                unpaidBillsCount = unpaidBillsCount,
                unpaidBillsTotal = unpaidBillsTotal,
                categories = categories,
                budgetSnapshots = budgetSnapshots
            )

            withContext(Dispatchers.Main) {
                _isLoading.value = false
                if (!SessionManager.isSessionUnlocked(appContext) ||
                    SessionManager.getUserId(appContext) != userId ||
                    SessionManager.getSessionToken(appContext) != expectedToken
                ) {
                    aiRepo.clearHistory()
                    _pendingDraft.value = null
                    return@withContext
                }
                result.onSuccess { outcome ->
                    addAiMessage(outcome.replyText)
                    if (outcome.pendingDraft != null) {
                        _pendingDraft.value = outcome.pendingDraft
                    }
                    if (outcome.suggestedSwitchToLocal) {
                        _suggestedSwitchLocal.value = true
                    }
                }
                result.onFailure {
                    addAiMessage(appContext.getString(R.string.ai_generic_retry_error))
                }
            }
        }
    }

    fun confirmActionDraft(draftId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val outcome = AiActionManager.confirmDraft(appContext, db, draftId)
            withContext(Dispatchers.Main) {
                _pendingDraft.value = null
                when (outcome) {
                    is AiActionManager.DraftConfirmResult.Executed -> {
                        FinanceWidgetProvider.updateAll(appContext)
                        val msg = appContext.getString(R.string.ai_draft_executed_success)
                        addAiMessage("✅ $msg")
                        _actionFeedback.value = msg to true
                    }
                    AiActionManager.DraftConfirmResult.Expired -> {
                        val msg = appContext.getString(R.string.ai_draft_expired_msg)
                        addAiMessage("⚠️ $msg")
                        _actionFeedback.value = msg to false
                    }
                    AiActionManager.DraftConfirmResult.VersionConflict -> {
                        val msg = appContext.getString(R.string.ai_draft_conflict_msg)
                        addAiMessage("⚠️ $msg")
                        _actionFeedback.value = msg to false
                    }
                    AiActionManager.DraftConfirmResult.AlreadyConsumedOrCancelled -> {
                        val msg = appContext.getString(R.string.ai_draft_already_used_msg)
                        _actionFeedback.value = msg to false
                    }
                    AiActionManager.DraftConfirmResult.SessionInvalidated,
                    AiActionManager.DraftConfirmResult.NotFoundOrUnauthorized -> {
                        val msg = appContext.getString(R.string.ai_draft_session_invalid_msg)
                        _actionFeedback.value = msg to false
                    }
                    is AiActionManager.DraftConfirmResult.Failed -> {
                        _actionFeedback.value = outcome.reason to false
                    }
                }
            }
        }
    }

    fun cancelActionDraft(draftId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            AiActionManager.cancelDraft(db, userId, draftId)
            withContext(Dispatchers.Main) {
                _pendingDraft.value = null
                val msg = appContext.getString(R.string.ai_draft_cancelled_msg)
                addAiMessage("❌ $msg")
                _actionFeedback.value = msg to false
            }
        }
    }

    fun refreshAvailableModels(onResult: (ModelDiscoveryResult) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val res = aiRepo.discoverAvailableModels(appContext, userId)
            withContext(Dispatchers.Main) {
                onResult(res)
            }
        }
    }

    fun clearDraftBanner() {
        _pendingDraft.value = null
    }

    fun consumeFeedback() {
        _actionFeedback.value = null
    }

    fun clearSuggestedSwitch() {
        _suggestedSwitchLocal.value = false
    }

    private fun addUserMessage(text: String) {
        val current = _chatMessages.value?.toMutableList() ?: mutableListOf()
        current.add(ChatMessage(text, isUser = true))
        _chatMessages.value = current
    }

    private fun addAiMessage(text: String) {
        val current = _chatMessages.value?.toMutableList() ?: mutableListOf()
        current.add(ChatMessage(text, isUser = false))
        _chatMessages.value = current
    }

    class Factory(private val context: Context, private val userId: Long) : ViewModelProvider.Factory {
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            @Suppress("UNCHECKED_CAST")
            return AiChatViewModel(context, userId) as T
        }
    }
}
