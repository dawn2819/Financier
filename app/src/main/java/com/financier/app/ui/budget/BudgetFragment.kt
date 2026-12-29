package com.financier.app.ui.budget

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModelProvider
import androidx.recyclerview.widget.LinearLayoutManager
import com.financier.app.R
import com.financier.app.common.CurrencyFormatter
import com.financier.app.common.ScreenSecurityHelper
import com.financier.app.common.SessionManager
import com.financier.app.databinding.FragmentBudgetBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

class BudgetFragment : Fragment() {
    private var _binding: FragmentBudgetBinding? = null
    private val binding get() = _binding!!
    private lateinit var viewModel: BudgetViewModel
    private lateinit var adapter: BudgetAdapter
    private var currentCurrency = "VND"
    private var hasCreatedViewModel = false
    private var shouldReloadOnResume = false

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentBudgetBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val userId = SessionManager.getUserId(requireContext())
        viewModel = ViewModelProvider(
            this,
            BudgetViewModel.Factory(requireContext(), userId)
        )[BudgetViewModel::class.java]
        if (!hasCreatedViewModel) {
            hasCreatedViewModel = true
            shouldReloadOnResume = false
        }

        setupRecyclerView()
        setupClickListeners()
        observeData()

        parentFragmentManager.setFragmentResultListener("financier_ledger_changed", viewLifecycleOwner) { _, _ ->
            viewModel.loadBudgets()
        }
    }

    private fun setupRecyclerView() {
        adapter = BudgetAdapter(onDeleteClick = { item ->
            ScreenSecurityHelper.showSecure(
                MaterialAlertDialogBuilder(requireContext())
                    .setTitle(R.string.delete_budget_title)
                    .setMessage(getString(R.string.delete_budget_message, item.categoryDisplayName))
                    .setPositiveButton(R.string.delete) { _, _ -> viewModel.deleteBudget(item.budget) }
                    .setNegativeButton(R.string.cancel, null)
            )
        })
        binding.rvBudgets.layoutManager = LinearLayoutManager(requireContext())
        binding.rvBudgets.adapter = adapter
    }

    private fun setupClickListeners() {
        binding.btnPrevMonth.setOnClickListener { viewModel.previousMonth() }
        binding.btnNextMonth.setOnClickListener { viewModel.nextMonth() }

        binding.btnAddBudget.setOnClickListener {
            AddBudgetDialog(currency = currentCurrency) { categoryCode, categoryId, limit ->
                viewModel.addBudget(categoryCode, categoryId, limit)
            }.show(parentFragmentManager, "add_budget")
        }
    }

    private fun observeData() {
        viewModel.monthLabel.observe(viewLifecycleOwner) { label ->
            binding.tvMonthLabel.text = label
        }

        viewModel.currency.observe(viewLifecycleOwner) { currency ->
            currentCurrency = currency
            adapter.currency = currency
            viewModel.totalBudget.value?.let { total ->
                binding.tvTotalBudget.text = CurrencyFormatter.format(total, currency)
            }
            viewModel.totalSpent.value?.let { spent ->
                binding.tvSpent.text = CurrencyFormatter.format(spent, currency)
                val total = viewModel.totalBudget.value ?: 0.0
                val remaining = total - spent
                binding.tvRemaining.text = CurrencyFormatter.format(remaining.coerceAtLeast(0.0), currency)
            }
        }

        viewModel.totalBudget.observe(viewLifecycleOwner) { total ->
            binding.tvTotalBudget.text = CurrencyFormatter.format(total ?: 0.0, currentCurrency)
            refreshHeroStatus()
        }

        viewModel.totalSpent.observe(viewLifecycleOwner) { spent ->
            binding.tvSpent.text = CurrencyFormatter.format(spent ?: 0.0, currentCurrency)
            val total = viewModel.totalBudget.value ?: 0.0
            val remaining = total - (spent ?: 0.0)
            binding.tvRemaining.text = CurrencyFormatter.format(remaining.coerceAtLeast(0.0), currentCurrency)
        }

        viewModel.overallPercentage.observe(viewLifecycleOwner) { pct ->
            val percent = (pct ?: 0).coerceAtLeast(0)
            binding.progressOverall.progress = percent.coerceIn(0, 100)
            refreshHeroStatus()
        }

        viewModel.viewedMonthYear.observe(viewLifecycleOwner) {
            refreshHeroStatus()
        }

        viewModel.projectedSpend.observe(viewLifecycleOwner) {
            refreshHeroStatus()
        }

        viewModel.budgetItems.observe(viewLifecycleOwner) { items ->
            adapter.submitList(items)
            binding.tvEmpty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
            binding.rvBudgets.visibility = if (items.isEmpty()) View.GONE else View.VISIBLE
        }
    }

    private fun refreshHeroStatus() {
        if (_binding == null) return
        val percent = (viewModel.overallPercentage.value ?: 0).coerceAtLeast(0)
        val (viewedMonth, viewedYear) = viewModel.viewedMonthYear.value ?: run {
            val now = Calendar.getInstance()
            (now.get(Calendar.MONTH) + 1) to now.get(Calendar.YEAR)
        }
        val today = Calendar.getInstance()
        val daysLeft = computeDaysLeftInMonth(viewedMonth, viewedYear, today)
        val isPast = isPastMonth(viewedMonth, viewedYear, today)
        updateHeroStatusLine(percent, daysLeft, isPast, viewedMonth, viewedYear, viewModel.projectedSpend.value)
    }

    private fun updateHeroStatusLine(
        percent: Int,
        daysLeft: Int,
        isPastMonth: Boolean,
        viewedMonth: Int,
        viewedYear: Int,
        projected: Double?
    ) {
        val ctx = context ?: return
        val base = if (isPastMonth) {
            getString(R.string.budget_used_month_ended, percent)
        } else {
            val locale = Locale.getDefault()
            val cal = Calendar.getInstance(locale).apply {
                clear()
                set(Calendar.YEAR, viewedYear)
                set(Calendar.MONTH, viewedMonth - 1)
                set(Calendar.DAY_OF_MONTH, 1)
            }
            val monthName = SimpleDateFormat("LLLL", locale).format(cal.time).replaceFirstChar {
                if (it.isLowerCase()) it.titlecase(locale) else it.toString()
            }
            getString(R.string.budget_used_days_in_month, percent, daysLeft, monthName)
        }

        val total = viewModel.totalBudget.value ?: 0.0
        if (projected != null && total > 0.0 && projected > total) {
            binding.tvProjectedSpend.text = "$base · ${
                getString(
                    R.string.projected_spend_over_budget,
                    CurrencyFormatter.formatShort(projected, currentCurrency)
                )
            }"
            binding.tvProjectedSpend.setTextColor(ContextCompat.getColor(ctx, R.color.hero_expense))
        } else {
            binding.tvProjectedSpend.text = base
            binding.tvProjectedSpend.setTextColor(ContextCompat.getColor(ctx, R.color.on_hero_muted))
        }
    }

    override fun onPause() {
        super.onPause()
        shouldReloadOnResume = true
    }

    override fun onResume() {
        super.onResume()
        if (shouldReloadOnResume) {
            shouldReloadOnResume = false
            viewModel.loadBudgets()
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    companion object {
        internal fun isPastMonth(
            viewedMonth1To12: Int,
            viewedYear: Int,
            today: Calendar = Calendar.getInstance()
        ): Boolean {
            val currentYear = today.get(Calendar.YEAR)
            val currentMonth = today.get(Calendar.MONTH) + 1
            return viewedYear < currentYear || (viewedYear == currentYear && viewedMonth1To12 < currentMonth)
        }

        internal fun computeDaysLeftInMonth(
            viewedMonth1To12: Int,
            viewedYear: Int,
            today: Calendar = Calendar.getInstance()
        ): Int {
            val currentYear = today.get(Calendar.YEAR)
            val currentMonth = today.get(Calendar.MONTH) + 1
            return when {
                viewedYear < currentYear || (viewedYear == currentYear && viewedMonth1To12 < currentMonth) -> 0
                viewedYear > currentYear || (viewedYear == currentYear && viewedMonth1To12 > currentMonth) -> {
                    Calendar.getInstance(today.timeZone).apply {
                        clear()
                        set(viewedYear, viewedMonth1To12 - 1, 1)
                    }.getActualMaximum(Calendar.DAY_OF_MONTH)
                }
                else -> (today.getActualMaximum(Calendar.DAY_OF_MONTH) - today.get(Calendar.DAY_OF_MONTH))
                    .coerceAtLeast(0)
            }
        }
    }
}
