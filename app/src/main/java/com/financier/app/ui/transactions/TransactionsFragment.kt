package com.financier.app.ui.transactions

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.widget.addTextChangedListener
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.paging.LoadState
import androidx.recyclerview.widget.LinearLayoutManager
import com.financier.app.R
import com.financier.app.common.CurrencyFormatter
import com.financier.app.common.ScreenPerfTracker
import com.financier.app.common.ScreenSecurityHelper
import com.financier.app.common.SessionManager
import com.financier.app.data.local.entity.CategoryEntity
import com.financier.app.data.local.entity.FinancialAccountEntity
import com.financier.app.data.repository.LedgerRepository
import com.financier.app.data.repository.TransactionFilterCriteria
import com.financier.app.data.repository.TransactionPeriod
import com.financier.app.databinding.FragmentTransactionsBinding
import com.financier.app.widget.FinanceWidgetProvider
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.util.Locale

class TransactionsFragment : Fragment() {
    private var _binding: FragmentTransactionsBinding? = null
    private val binding get() = _binding!!
    private lateinit var viewModel: TransactionsViewModel
    private lateinit var adapter: TransactionPagingAdapter

    private var selectedType = "ALL"
    private var selectedPeriod: TransactionPeriod = TransactionPeriod.ALL
    private var selectedDay: Triple<Int, Int, Int>? = null
    private var selectedAccountId = -1L
    private var selectedCategoryId: Long? = null
    private var availableAccounts: List<FinancialAccountEntity> = emptyList()
    private var availableCategories: List<CategoryEntity> = emptyList()

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentTransactionsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val userId = SessionManager.getUserId(requireContext())
        viewModel = ViewModelProvider(
            this,
            TransactionsViewModel.Factory(requireContext(), userId)
        )[TransactionsViewModel::class.java]

        if (savedInstanceState != null && savedInstanceState.getBoolean(STATE_HAS_SAVED_FILTERS, false)) {
            restoreFilterStateFromBundle(savedInstanceState)
        } else {
            viewModel.applyInitialTypeIfUnset(arguments?.getString("filterType"))
        }

        setupRecyclerView()
        setupSearchAndPills()
        setupFiltersSheetTrigger()
        registerFragmentResultListeners()
        observeViewModel()

        binding.fab.setOnClickListener {
            AddTransactionBottomSheet.newInstance().show(parentFragmentManager, "add_tx")
        }
    }

    private fun restoreFilterStateFromBundle(savedInstanceState: Bundle) {
        val restoredType = savedInstanceState.getString(STATE_TYPE, "ALL")
        val restoredPeriod = savedInstanceState.getString(STATE_PERIOD)
            ?.let { runCatching { TransactionPeriod.valueOf(it) }.getOrNull() }
            ?: TransactionPeriod.ALL
        val restoredDay = if (savedInstanceState.getBoolean(STATE_HAS_DAY, false)) {
            Triple(
                savedInstanceState.getInt(STATE_DAY_YEAR, 0),
                savedInstanceState.getInt(STATE_DAY_MONTH, 0),
                savedInstanceState.getInt(STATE_DAY_OF_MONTH, 0)
            ).takeIf { it.first > 0 && it.second in 1..12 && it.third in 1..31 }
        } else {
            null
        }
        val restoredAccountId = savedInstanceState.getLong(STATE_ACCOUNT_ID, -1L)
        val restoredCategoryId = savedInstanceState.getLong(STATE_CATEGORY_ID, -1L)
            .takeIf { it > 0L }

        viewModel.setFilterType(restoredType)
        viewModel.applyFilters(restoredPeriod, restoredDay, restoredAccountId, restoredCategoryId)
    }

    private fun setupRecyclerView() {
        adapter = TransactionPagingAdapter(
            currency = "VND",
            onItemClick = { tx ->
                TransactionDetailsBottomSheet.newInstance(tx.id).show(parentFragmentManager, "tx_detail")
            },
            onEditClick = { tx ->
                viewLifecycleOwner.lifecycleScope.launch {
                    val isP2p = viewModel.isP2pTransaction(tx.id)
                    val uiCtx = context ?: return@launch
                    if (!isAdded) return@launch
                    if (isP2p || tx.isSmsSynced || tx.linkType != null) {
                        Toast.makeText(uiCtx, R.string.transaction_immutable_error, Toast.LENGTH_LONG).show()
                        return@launch
                    }
                    AddTransactionBottomSheet.newInstance(tx).show(parentFragmentManager, "edit_tx")
                }
            },
            onDeleteClick = { tx ->
                viewLifecycleOwner.lifecycleScope.launch {
                    val isP2p = viewModel.isP2pTransaction(tx.id)
                    val uiCtx = context ?: return@launch
                    if (!isAdded) return@launch
                    if (!isP2p && tx.linkType != null) {
                        Toast.makeText(uiCtx, R.string.transaction_immutable_error, Toast.LENGTH_LONG).show()
                        return@launch
                    }
                    val titleRes = if (isP2p) R.string.reverse_p2p_title else R.string.delete_transaction_title
                    val msgRes = if (isP2p) R.string.reverse_p2p_message else R.string.delete_transaction_message
                    val appCtx = uiCtx.applicationContext
                    ScreenSecurityHelper.showSecure(
                        MaterialAlertDialogBuilder(uiCtx)
                            .setTitle(titleRes)
                            .setMessage(msgRes)
                            .setPositiveButton(R.string.delete) { _, _ ->
                                viewModel.deleteOrReverseTransaction(tx) { outcome ->
                                    val callbackCtx = context ?: return@deleteOrReverseTransaction
                                    if (!isAdded) return@deleteOrReverseTransaction
                                    when (outcome) {
                                        LedgerRepository.DeleteTxOutcome.Deleted -> {
                                            FinanceWidgetProvider.updateAll(appCtx)
                                        }
                                        is LedgerRepository.DeleteTxOutcome.ReversedP2p -> {
                                            FinanceWidgetProvider.updateAll(appCtx)
                                            Toast.makeText(
                                                callbackCtx,
                                                getString(R.string.reverse_p2p_success, outcome.reversalTxCode),
                                                Toast.LENGTH_LONG
                                            ).show()
                                        }
                                        LedgerRepository.DeleteTxOutcome.NotAllowedOrAlreadyReversed -> {
                                            Toast.makeText(
                                                callbackCtx,
                                                R.string.reverse_p2p_denied,
                                                Toast.LENGTH_SHORT
                                            ).show()
                                        }
                                    }
                                }
                            }
                            .setNegativeButton(R.string.cancel, null)
                    )
                }
            }
        ).apply { actionsEnabled = true }

        binding.rvTransactions.layoutManager = LinearLayoutManager(requireContext())
        binding.rvTransactions.adapter = adapter
        ScreenPerfTracker.attachRecyclerViewScrollTracking(activity, binding.rvTransactions)

        adapter.addLoadStateListener { loadStates ->
            if (_binding == null) return@addLoadStateListener
            val isNotLoading = loadStates.refresh is LoadState.NotLoading
            val isEmpty = isNotLoading && adapter.itemCount == 0
            binding.tvEmpty.visibility = if (isEmpty) View.VISIBLE else View.GONE
            if (isNotLoading) {
                activity?.let { ScreenPerfTracker.setInteractionState(it, "idle") }
            }
        }
    }

    private fun setupSearchAndPills() {
        val currentQuery = viewModel.filterCriteria.value?.query.orEmpty()
        if (binding.etSearch.text?.toString().orEmpty() != currentQuery) {
            binding.etSearch.setText(currentQuery)
        }
        binding.etSearch.addTextChangedListener { text ->
            val next = text?.toString().orEmpty()
            if (next != viewModel.filterCriteria.value?.query.orEmpty()) {
                activity?.let { ScreenPerfTracker.setInteractionState(it, "searching") }
                viewModel.search(next)
            }
        }

        binding.btnTypeAll.setOnClickListener { viewModel.setFilterType("ALL") }
        binding.btnTypeIncome.setOnClickListener { viewModel.setFilterType("INCOME") }
        binding.btnTypeExpense.setOnClickListener { viewModel.setFilterType("EXPENSE") }
    }

    private fun registerFragmentResultListeners() {
        parentFragmentManager.setFragmentResultListener(
            TransactionFiltersBottomSheet.REQUEST_KEY,
            viewLifecycleOwner
        ) { _, bundle ->
            when (bundle.getString(TransactionFiltersBottomSheet.EXTRA_ACTION)) {
                TransactionFiltersBottomSheet.ACTION_MANAGE_CATEGORIES -> {
                    val initialCatType = if (selectedType.equals("INCOME", ignoreCase = true)) {
                        "INCOME"
                    } else {
                        "EXPENSE"
                    }
                    ManageCategoriesBottomSheet.newInstance(initialCatType)
                        .show(parentFragmentManager, "manage_categories")
                }
                TransactionFiltersBottomSheet.ACTION_RESET -> {
                    viewModel.clearFilters()
                }
                TransactionFiltersBottomSheet.ACTION_APPLY -> {
                    val period = bundle.getString(TransactionFiltersBottomSheet.EXTRA_PERIOD)
                        ?.let { runCatching { TransactionPeriod.valueOf(it) }.getOrNull() }
                        ?: TransactionPeriod.ALL
                    val hasDay = bundle.getBoolean(TransactionFiltersBottomSheet.EXTRA_HAS_DAY, false)
                    val pickedDay = if (hasDay) {
                        Triple(
                            bundle.getInt(TransactionFiltersBottomSheet.EXTRA_DAY_YEAR, 0),
                            bundle.getInt(TransactionFiltersBottomSheet.EXTRA_DAY_MONTH, 0),
                            bundle.getInt(TransactionFiltersBottomSheet.EXTRA_DAY_OF_MONTH, 0)
                        ).takeIf { it.first > 0 && it.second in 1..12 && it.third in 1..31 }
                    } else {
                        null
                    }
                    val accountId = bundle.getLong(TransactionFiltersBottomSheet.EXTRA_ACCOUNT_ID, -1L)
                    val categoryId = bundle.getLong(TransactionFiltersBottomSheet.EXTRA_CATEGORY_ID, -1L)
                        .takeIf { it > 0L }
                    viewModel.applyFilters(period, pickedDay, accountId, categoryId)
                }
            }
        }

        parentFragmentManager.setFragmentResultListener(
            ManageCategoriesBottomSheet.REQUEST_CATEGORIES_CHANGED,
            viewLifecycleOwner
        ) { _, _ ->
            viewModel.filterCriteria.value?.let { updateActiveFilterBadge(it) }
        }
    }

    private fun observeViewModel() {
        viewModel.filterCriteria.observe(viewLifecycleOwner) { criteria ->
            selectedType = criteria.type
            selectedPeriod = criteria.period
            selectedDay = criteria.selectedDay
            selectedAccountId = criteria.accountId
            selectedCategoryId = criteria.categoryId
            refreshTypePillStyles()
            updateActiveFilterBadge(criteria)
        }

        viewModel.currency.observe(viewLifecycleOwner) { targetCurrency ->
            adapter.updateDisplayCurrency(targetCurrency)
        }

        viewModel.accountCurrencyMap.observe(viewLifecycleOwner) { map ->
            adapter.updateAccountCurrencyMap(map)
        }

        viewModel.accounts.observe(viewLifecycleOwner) { accounts ->
            availableAccounts = accounts.orEmpty()
            if (selectedAccountId != -1L && availableAccounts.none { it.id == selectedAccountId }) {
                viewModel.setFilterAccount(-1L)
            }
            viewModel.filterCriteria.value?.let { updateActiveFilterBadge(it) }
        }

        viewModel.categories.observe(viewLifecycleOwner) { cats ->
            availableCategories = cats.orEmpty()
            adapter.updateCategories(availableCategories)
            val currentCatId = selectedCategoryId
            if (currentCatId != null && availableCategories.none { it.id == currentCatId }) {
                viewModel.setFilterCategory(null)
            } else if (currentCatId != null) {
                viewModel.setFilterCategoryById(currentCatId)
            }
            viewModel.filterCriteria.value?.let { updateActiveFilterBadge(it) }
        }

        viewModel.selectedDaySummary.observe(viewLifecycleOwner) { summary ->
            if (summary == null) {
                binding.layoutCalendarDaySummary.visibility = View.GONE
                return@observe
            }
            binding.layoutCalendarDaySummary.visibility = View.VISIBLE
            val (y, m, d) = summary.day
            binding.tvCalendarDayLabel.text = String.format(Locale.getDefault(), "%02d/%02d/%04d", d, m, y)
            val inStr = CurrencyFormatter.formatShort(summary.income, summary.currency)
            val outStr = CurrencyFormatter.formatShort(summary.expense, summary.currency)
            binding.tvCalendarDayTotals.text = "+$inStr  ·  -$outStr"
        }

        binding.btnClearCalendarDay.setOnClickListener {
            viewModel.clearCalendarDay()
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.pagedTransactions.collectLatest { pagingData ->
                    adapter.submitData(pagingData)
                }
            }
        }
    }

    private fun refreshTypePillStyles() {
        val ctx = context ?: return
        val activeText = ContextCompat.getColor(ctx, R.color.on_primary)
        val inactiveText = ContextCompat.getColor(ctx, R.color.on_surface)

        val mapping = listOf(
            binding.btnTypeAll to "ALL",
            binding.btnTypeIncome to "INCOME",
            binding.btnTypeExpense to "EXPENSE"
        )
        mapping.forEach { (pill, type) ->
            val selected = selectedType.equals(type, ignoreCase = true)
            pill.setBackgroundResource(if (selected) R.drawable.bg_canva_pill_primary else R.drawable.bg_canva_pill_surface)
            pill.setTextColor(if (selected) activeText else inactiveText)
        }
    }

    private fun setupFiltersSheetTrigger() {
        binding.btnOpenFilters.setOnClickListener {
            val criteria = viewModel.filterCriteria.value
            TransactionFiltersBottomSheet.newInstance(
                period = criteria?.period ?: selectedPeriod,
                day = criteria?.selectedDay ?: selectedDay,
                accountId = criteria?.accountId ?: selectedAccountId,
                categoryId = criteria?.categoryId ?: selectedCategoryId
            ).show(parentFragmentManager, "tx_filters")
        }

        binding.tvActiveFilterBadge.setOnClickListener {
            viewModel.clearFilters()
        }
    }

    private fun updateActiveFilterBadge(criteria: TransactionFilterCriteria) {
        if (_binding == null) return
        val parts = mutableListOf<String>()
        val day = criteria.selectedDay
        if (day != null && criteria.period == TransactionPeriod.SELECTED_DAY) {
            parts.add(String.format(Locale.getDefault(), "%02d/%02d", day.third, day.second))
        } else if (criteria.period != TransactionPeriod.ALL) {
            val label = when (criteria.period) {
                TransactionPeriod.LAST_7_DAYS -> getString(R.string.last_7_days)
                TransactionPeriod.MONTH -> getString(R.string.filter_this_month)
                TransactionPeriod.LAST_30_DAYS -> getString(R.string.filter_last_30_days)
                TransactionPeriod.YEAR -> getString(R.string.filter_year)
                else -> ""
            }
            if (label.isNotEmpty()) parts.add(label)
        }
        if (criteria.accountId != -1L) {
            availableAccounts.firstOrNull { it.id == criteria.accountId }?.name?.let { parts.add(it) }
        }
        if (criteria.categoryId != null) {
            availableCategories.firstOrNull { it.id == criteria.categoryId }?.name?.let { parts.add(it) }
        }

        if (parts.isEmpty()) {
            binding.tvActiveFilterBadge.visibility = View.GONE
            binding.btnOpenFilters.setBackgroundResource(R.drawable.bg_canva_pill_surface)
        } else {
            binding.tvActiveFilterBadge.visibility = View.VISIBLE
            binding.tvActiveFilterBadge.text = "${parts.joinToString(" · ")} ✕"
            binding.btnOpenFilters.setBackgroundResource(R.drawable.bg_canva_pill_rose)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        val criteria = if (::viewModel.isInitialized) viewModel.filterCriteria.value else null
        val typeToSave = criteria?.type ?: selectedType
        val periodToSave = criteria?.period ?: selectedPeriod
        val dayToSave = criteria?.selectedDay ?: selectedDay
        val accountToSave = criteria?.accountId ?: selectedAccountId
        val categoryToSave = criteria?.categoryId ?: selectedCategoryId

        outState.putBoolean(STATE_HAS_SAVED_FILTERS, true)
        outState.putString(STATE_TYPE, typeToSave)
        outState.putString(STATE_PERIOD, periodToSave.name)
        outState.putBoolean(STATE_HAS_DAY, dayToSave != null)
        dayToSave?.let { (y, m, d) ->
            outState.putInt(STATE_DAY_YEAR, y)
            outState.putInt(STATE_DAY_MONTH, m)
            outState.putInt(STATE_DAY_OF_MONTH, d)
        }
        outState.putLong(STATE_ACCOUNT_ID, accountToSave)
        outState.putLong(STATE_CATEGORY_ID, categoryToSave ?: -1L)
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    companion object {
        private const val STATE_HAS_SAVED_FILTERS = "tx_has_saved_filters"
        private const val STATE_TYPE = "tx_state_type"
        private const val STATE_PERIOD = "tx_state_period"
        private const val STATE_HAS_DAY = "tx_state_has_day"
        private const val STATE_DAY_YEAR = "tx_state_day_year"
        private const val STATE_DAY_MONTH = "tx_state_day_month"
        private const val STATE_DAY_OF_MONTH = "tx_state_day_of_month"
        private const val STATE_ACCOUNT_ID = "tx_state_account_id"
        private const val STATE_CATEGORY_ID = "tx_state_category_id"
    }
}
