package com.financier.app.ui.budget

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModelProvider
import androidx.recyclerview.widget.LinearLayoutManager
import com.financier.app.common.CurrencyFormatter
import com.financier.app.common.ScreenSecurityHelper
import com.financier.app.common.SessionManager
import com.financier.app.databinding.FragmentBudgetBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder

class BudgetFragment : Fragment() {
    private var _binding: FragmentBudgetBinding? = null
    private val binding get() = _binding!!
    private lateinit var viewModel: BudgetViewModel
    private lateinit var adapter: BudgetAdapter
    private var currentCurrency = "VND"
    private var skipInitialResumeReload = false

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentBudgetBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val userId = SessionManager.getUserId(requireContext())
        viewModel = ViewModelProvider(this, BudgetViewModel.Factory(requireContext(), userId))[BudgetViewModel::class.java]
        skipInitialResumeReload = true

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
                    .setTitle(com.financier.app.R.string.delete_budget_title)
                    .setMessage(getString(com.financier.app.R.string.delete_budget_message, item.categoryDisplayName))
                    .setPositiveButton(com.financier.app.R.string.delete) { _, _ -> viewModel.deleteBudget(item.budget) }
                    .setNegativeButton(com.financier.app.R.string.cancel, null)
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
        }

        viewModel.totalSpent.observe(viewLifecycleOwner) { spent ->
            binding.tvSpent.text = CurrencyFormatter.format(spent ?: 0.0, currentCurrency)
            val total = viewModel.totalBudget.value ?: 0.0
            val remaining = total - (spent ?: 0.0)
            binding.tvRemaining.text = CurrencyFormatter.format(remaining.coerceAtLeast(0.0), currentCurrency)
        }

        viewModel.overallPercentage.observe(viewLifecycleOwner) { pct ->
            val percent = pct ?: 0
            binding.progressOverall.progress = percent.coerceIn(0, 100)
            val stateColor = when {
                percent >= 100 -> com.financier.app.R.color.error
                percent >= 80 -> com.financier.app.R.color.warning
                else -> com.financier.app.R.color.finance_income
            }
            binding.progressOverall.setIndicatorColor(resources.getColor(stateColor, null))
        }

        viewModel.projectedSpend.observe(viewLifecycleOwner) { projected ->
            if (projected == null) {
                binding.tvProjectedSpend.setText(com.financier.app.R.string.projected_spend_unavailable)
                binding.tvProjectedSpend.setTextColor(resources.getColor(com.financier.app.R.color.on_surface_variant, null))
                return@observe
            }
            val estimate = projected
            val budget = viewModel.totalBudget.value ?: 0.0
            val text = if (budget > 0.0 && estimate > budget) {
                getString(com.financier.app.R.string.projected_spend_over_budget, CurrencyFormatter.format(estimate, currentCurrency))
            } else {
                getString(com.financier.app.R.string.projected_spend, CurrencyFormatter.format(estimate, currentCurrency))
            }
            binding.tvProjectedSpend.text = text
            binding.tvProjectedSpend.setTextColor(
                resources.getColor(
                    if (budget > 0.0 && estimate > budget) com.financier.app.R.color.error
                    else com.financier.app.R.color.on_surface_variant,
                    null
                )
            )
        }

        viewModel.budgetItems.observe(viewLifecycleOwner) { items ->
            adapter.submitList(items)
            binding.tvEmpty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
            binding.rvBudgets.visibility = if (items.isEmpty()) View.GONE else View.VISIBLE
        }
    }

    override fun onResume() {
        super.onResume()
        if (skipInitialResumeReload) {
            skipInitialResumeReload = false
            return
        }
        viewModel.loadBudgets()
    }

    override fun onDestroyView() { super.onDestroyView(); _binding = null }
}
