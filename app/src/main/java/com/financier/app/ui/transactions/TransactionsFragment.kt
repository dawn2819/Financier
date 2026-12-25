package com.financier.app.ui.transactions

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.core.widget.addTextChangedListener
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.financier.app.R
import com.financier.app.common.CurrencyFormatter
import com.financier.app.common.ScreenSecurityHelper
import com.financier.app.common.SessionManager
import com.financier.app.data.local.entity.CategoryEntity
import com.financier.app.data.local.entity.FinancialAccountEntity
import com.financier.app.data.repository.LedgerRepository
import com.financier.app.data.repository.TransactionPeriod
import com.financier.app.databinding.FragmentTransactionsBinding
import com.financier.app.widget.FinanceWidgetProvider
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import java.util.Locale

class TransactionsFragment : Fragment() {
    private var _binding: FragmentTransactionsBinding? = null
    private val binding get() = _binding!!
    private lateinit var viewModel: TransactionsViewModel
    private lateinit var adapter: TransactionAdapter

    private var selectedPeriod: TransactionPeriod = TransactionPeriod.ALL
    private var selectedAccountId = -1L
    private var selectedCategory: CategoryEntity? = null
    private var availableAccounts: List<FinancialAccountEntity> = emptyList()
    private var availableCategories: List<CategoryEntity> = emptyList()
    private var calendarExpanded = false

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentTransactionsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val userId = SessionManager.getUserId(requireContext())
        viewModel = ViewModelProvider(this, TransactionsViewModel.Factory(requireContext(), userId))[TransactionsViewModel::class.java]

        val filterType = arguments?.getString("filterType") ?: "ALL"
        viewModel.setFilterType(filterType)

        adapter = TransactionAdapter(
            currency = "VND",
            onItemClick = { tx ->
                TransactionDetailsBottomSheet.newInstance(tx.id).show(parentFragmentManager, "tx_detail")
            },
            onEditClick = { tx ->
                lifecycleScope.launch {
                    val isP2p = viewModel.isP2pTransaction(tx.id)
                    if (!isAdded) return@launch
                    if (isP2p || tx.isSmsSynced || tx.linkType != null) {
                        Toast.makeText(requireContext(), R.string.transaction_immutable_error, Toast.LENGTH_LONG).show()
                        return@launch
                    }
                    val sheet = AddTransactionBottomSheet()
                    sheet.editTransaction = tx
                    sheet.show(parentFragmentManager, "edit_tx")
                }
            },
            onDeleteClick = { tx ->
                lifecycleScope.launch {
                    val isP2p = viewModel.isP2pTransaction(tx.id)
                    if (!isAdded) return@launch
                    if (!isP2p && tx.linkType != null) {
                        Toast.makeText(requireContext(), R.string.transaction_immutable_error, Toast.LENGTH_LONG).show()
                        return@launch
                    }
                    val titleRes = if (isP2p) R.string.reverse_p2p_title else R.string.delete_transaction_title
                    val msgRes = if (isP2p) R.string.reverse_p2p_message else R.string.delete_transaction_message
                    ScreenSecurityHelper.showSecure(
                        MaterialAlertDialogBuilder(requireContext())
                            .setTitle(titleRes)
                            .setMessage(msgRes)
                            .setPositiveButton(R.string.delete) { _, _ ->
                                viewModel.deleteOrReverseTransaction(tx) { outcome ->
                                    if (!isAdded) return@deleteOrReverseTransaction
                                    when (outcome) {
                                        LedgerRepository.DeleteTxOutcome.Deleted -> {
                                            FinanceWidgetProvider.updateAll(requireContext())
                                        }
                                        is LedgerRepository.DeleteTxOutcome.ReversedP2p -> {
                                            FinanceWidgetProvider.updateAll(requireContext())
                                            Toast.makeText(
                                                requireContext(),
                                                getString(R.string.reverse_p2p_success, outcome.reversalTxCode),
                                                Toast.LENGTH_LONG
                                            ).show()
                                        }
                                        LedgerRepository.DeleteTxOutcome.NotAllowedOrAlreadyReversed -> {
                                            Toast.makeText(requireContext(), R.string.reverse_p2p_denied, Toast.LENGTH_SHORT).show()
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

        binding.etSearch.addTextChangedListener { text ->
            viewModel.search(text.toString())
        }
        setupCalendarControls()
        setupAdvancedFilters()

        viewModel.currency.observe(viewLifecycleOwner) { targetCurrency ->
            adapter.updateDisplayCurrency(targetCurrency)
        }

        viewModel.accountCurrencyMap.observe(viewLifecycleOwner) { map ->
            adapter.updateAccountCurrencyMap(map)
        }

        viewModel.accounts.observe(viewLifecycleOwner) { accounts ->
            availableAccounts = accounts.orEmpty()
            if (selectedAccountId != -1L && availableAccounts.none { it.id == selectedAccountId }) {
                selectedAccountId = -1L
                viewModel.setFilterAccount(-1L)
            }
            updateAccountFilterLabel()
        }

        viewModel.categories.observe(viewLifecycleOwner) { cats ->
            availableCategories = cats.orEmpty()
            adapter.updateCategories(availableCategories)
            selectedCategory?.let { chosen ->
                val refreshed = availableCategories.firstOrNull { it.id == chosen.id }
                selectedCategory = refreshed
                viewModel.setFilterCategory(refreshed)
            }
            updateCategoryFilterLabel()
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

        viewModel.transactions.observe(viewLifecycleOwner) { list ->
            adapter.submitList(list)
            binding.tvEmpty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
        }

        binding.fab.setOnClickListener {
            AddTransactionBottomSheet().show(parentFragmentManager, "add_tx")
        }
    }

    private fun setupCalendarControls() {
        binding.btnToggleCalendar.setOnClickListener {
            calendarExpanded = !calendarExpanded
            binding.cardCalendarBrowser.visibility = if (calendarExpanded) View.VISIBLE else View.GONE
            binding.btnToggleCalendar.setText(
                if (calendarExpanded) R.string.calendar_hide_action else R.string.calendar_show_action
            )
        }

        binding.calendarView.setOnDateChangeListener { _, year, month0Based, dayOfMonth ->
            selectedPeriod = TransactionPeriod.SELECTED_DAY
            viewModel.selectCalendarDay(year, month0Based + 1, dayOfMonth)
            updatePeriodLabel()
        }

        binding.btnClearCalendarDay.setOnClickListener {
            selectedPeriod = TransactionPeriod.ALL
            viewModel.clearCalendarDay()
            updatePeriodLabel()
        }
    }

    private fun setupAdvancedFilters() {
        binding.btnFilterPeriod.setOnClickListener {
            val periods = listOf(
                TransactionPeriod.ALL,
                TransactionPeriod.LAST_7_DAYS,
                TransactionPeriod.MONTH,
                TransactionPeriod.LAST_30_DAYS,
                TransactionPeriod.YEAR
            )
            val labels = arrayOf(
                getString(R.string.filter_all_time),
                getString(R.string.last_7_days),
                getString(R.string.filter_this_month),
                getString(R.string.filter_last_30_days),
                getString(R.string.filter_year)
            )
            val checked = periods.indexOf(selectedPeriod).coerceAtLeast(0)
            MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.filter_period)
                .setSingleChoiceItems(labels, checked) { dialog, which ->
                    selectedPeriod = periods[which]
                    viewModel.setFilterPeriod(selectedPeriod)
                    updatePeriodLabel()
                    dialog.dismiss()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
        binding.btnFilterAccount.setOnClickListener { showAccountFilterDialog() }
        binding.btnFilterCategory.setOnClickListener { showCategoryFilterDialog() }
        updatePeriodLabel()
    }

    private fun updatePeriodLabel() {
        binding.btnFilterPeriod.text = when (selectedPeriod) {
            TransactionPeriod.ALL -> getString(R.string.filter_all_time)
            TransactionPeriod.SELECTED_DAY -> getString(R.string.filter_selected_day)
            TransactionPeriod.LAST_7_DAYS -> getString(R.string.last_7_days)
            TransactionPeriod.MONTH -> getString(R.string.filter_this_month)
            TransactionPeriod.LAST_30_DAYS -> getString(R.string.filter_last_30_days)
            TransactionPeriod.YEAR -> getString(R.string.filter_year)
        }
    }

    private fun showAccountFilterDialog() {
        val allAccountsLabel = getString(R.string.filter_all_accounts)
        val labels = arrayOf(allAccountsLabel, *availableAccounts.map { it.name }.toTypedArray())
        val selectedIndex = if (selectedAccountId == -1L) 0
        else availableAccounts.indexOfFirst { it.id == selectedAccountId }.let { if (it < 0) 0 else it + 1 }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.filter_select_account)
            .setSingleChoiceItems(labels, selectedIndex) { dialog, which ->
                selectedAccountId = if (which == 0) -1L else availableAccounts[which - 1].id
                viewModel.setFilterAccount(selectedAccountId)
                updateAccountFilterLabel()
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showCategoryFilterDialog() {
        val allLabel = getString(R.string.filter_all_categories)
        val categoryChoices = availableCategories
        val itemLabels = arrayOf(
            allLabel,
            *categoryChoices.map { cat ->
                val typeTag = if (cat.type == "INCOME") getString(R.string.income_type) else getString(R.string.expense)
                if (cat.isArchived) {
                    "${cat.name} ($typeTag · ${getString(R.string.category_archived_tag)})"
                } else {
                    "${cat.name} ($typeTag)"
                }
            }.toTypedArray()
        )
        val selectedIndex = if (selectedCategory == null) 0
        else categoryChoices.indexOfFirst { it.id == selectedCategory?.id }.let { if (it < 0) 0 else it + 1 }

        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.filter_select_category)
            .setSingleChoiceItems(itemLabels, selectedIndex) { dialog, which ->
                selectedCategory = if (which == 0) null else categoryChoices[which - 1]
                viewModel.setFilterCategory(selectedCategory)
                updateCategoryFilterLabel()
                dialog.dismiss()
            }
            .setNeutralButton(R.string.manage_categories_action) { _, _ ->
                ManageCategoriesBottomSheet().show(parentFragmentManager, "manage_categories")
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun updateAccountFilterLabel() {
        binding.btnFilterAccount.text = if (selectedAccountId == -1L) {
            getString(R.string.filter_all_accounts)
        } else {
            availableAccounts.firstOrNull { it.id == selectedAccountId }?.name
                ?: getString(R.string.filter_all_accounts)
        }
    }

    private fun updateCategoryFilterLabel() {
        binding.btnFilterCategory.text = selectedCategory?.name
            ?: getString(R.string.filter_all_categories)
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
