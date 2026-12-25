package com.financier.app.ui.dashboard

import android.animation.ObjectAnimator
import android.graphics.Color
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModelProvider
import androidx.appcompat.app.AlertDialog
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.LinearLayoutManager
import com.financier.app.R
import com.financier.app.common.CurrencyFormatter
import com.financier.app.common.ScreenSecurityHelper
import com.financier.app.common.SessionManager
import com.financier.app.databinding.FragmentDashboardBinding
import com.financier.app.ui.transactions.TransactionAdapter
import com.financier.app.ui.transactions.TransactionDetailsBottomSheet
import com.financier.app.ui.transactions.AddTransactionBottomSheet
import com.github.mikephil.charting.components.XAxis
import com.github.mikephil.charting.data.BarData
import com.github.mikephil.charting.data.BarDataSet
import com.github.mikephil.charting.data.BarEntry
import com.github.mikephil.charting.formatter.IndexAxisValueFormatter
import java.util.Calendar

class DashboardFragment : Fragment() {

    private var _binding: FragmentDashboardBinding? = null
    private val binding get() = _binding!!
    private lateinit var viewModel: DashboardViewModel
    private lateinit var transactionAdapter: TransactionAdapter
    private var isFirstLoad = true
    private var hasAnimatedCard = false
    private var hasAnimatedChart = false
    private var currentCurrency = "VND"

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View {
        _binding = FragmentDashboardBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val userId = SessionManager.getUserId(requireContext())
        viewModel = ViewModelProvider(
            this, DashboardViewModel.Factory(requireContext(), userId)
        )[DashboardViewModel::class.java]

        setupGreeting()
        setupRecyclerView()
        setupChart()
        setupClickListeners()
        observeData()

        parentFragmentManager.setFragmentResultListener("financier_ledger_changed", viewLifecycleOwner) { _, _ ->
            viewModel.loadData()
        }
    }

    private fun setupGreeting() {
        val name = SessionManager.getDisplayName(requireContext())
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        val greeting = when {
            hour < 12 -> getString(R.string.good_morning, name)
            hour < 18 -> getString(R.string.good_afternoon, name)
            else -> getString(R.string.good_evening, name)
        }
        binding.tvGreeting.text = greeting
    }

    private fun setupRecyclerView() {
        transactionAdapter = TransactionAdapter(
            currency = "VND",
            onItemClick = { tx ->
                TransactionDetailsBottomSheet.newInstance(tx.id).show(parentFragmentManager, "tx_detail")
            },
            onEditClick = { /* unused on dashboard */ },
            onDeleteClick = { /* unused on dashboard */ }
        )
        binding.rvRecentTransactions.apply {
            layoutManager = LinearLayoutManager(requireContext())
            adapter = transactionAdapter
            isNestedScrollingEnabled = false
        }
    }

    private fun setupChart() {
        val chart = binding.chartTrend
        chart.apply {
            description.isEnabled = false
            legend.isEnabled = false
            setDrawGridBackground(false)
            setDrawBarShadow(false)
            setScaleEnabled(false)
            setPinchZoom(false)
            setBackgroundColor(Color.TRANSPARENT)
            axisRight.isEnabled = false
            axisLeft.apply {
                isEnabled = false
                setDrawGridLines(false)
            }
            xAxis.apply {
                position = XAxis.XAxisPosition.BOTTOM
                setDrawGridLines(false)
                textColor = androidx.core.content.ContextCompat.getColor(requireContext(), R.color.on_surface_variant)
                textSize = 10f
                granularity = 1f
            }
            setExtraOffsets(0f, 8f, 0f, 8f)
        }
    }

    private fun setupClickListeners() {
        binding.tvViewAll.setOnClickListener {
            findNavController().navigate(R.id.transactionsFragment)
        }

        binding.btnQuickAddTransaction.setOnClickListener {
            AddTransactionBottomSheet().show(parentFragmentManager, "add_tx")
        }

        binding.chipAccountSelector.setOnClickListener {
            val accounts = viewModel.accounts.value.orEmpty()
            val names = arrayOf(
                getString(R.string.filter_all_accounts),
                *accounts.map { it.name }.toTypedArray()
            )
            val selectedId = viewModel.selectedAccountId.value ?: -1L
            val selected = if (selectedId == -1L) 0 else
                accounts.indexOfFirst { it.id == selectedId }.let { if (it < 0) 0 else it + 1 }
            ScreenSecurityHelper.showSecure(
                AlertDialog.Builder(requireContext())
                    .setTitle(R.string.select_account)
                    .setSingleChoiceItems(names, selected) { dialog, which ->
                        viewModel.selectAccount(if (which == 0) -1L else accounts[which - 1].id)
                        dialog.dismiss()
                    }
                    .setNegativeButton(android.R.string.cancel, null)
            )
        }

        // Avatar click → navigate to Profile
        binding.ivAvatar.setOnClickListener {
            findNavController().navigate(R.id.profileFragment)
        }

        // Notification bell → refresh data with animation
        binding.btnNotification.setOnClickListener {
            // Spin animation on bell
            ObjectAnimator.ofFloat(binding.btnNotification, "rotation", 0f, 20f, -20f, 15f, -15f, 0f).apply {
                duration = 500
                start()
            }
            viewModel.loadData()
        }

        // Scan QR code
        binding.btnScanQr.setOnClickListener {
            findNavController().navigate(R.id.action_dashboard_to_qr_scan)
        }

        binding.cardIncome.setOnClickListener {
            val bundle = Bundle().apply { putString("filterType", "INCOME") }
            findNavController().navigate(R.id.transactionsFragment, bundle)
        }

        binding.cardExpense.setOnClickListener {
            val bundle = Bundle().apply { putString("filterType", "EXPENSE") }
            findNavController().navigate(R.id.transactionsFragment, bundle)
        }
    }

    private fun observeData() {
        viewModel.currency.observe(viewLifecycleOwner) { targetCurrency ->
            currentCurrency = targetCurrency
            transactionAdapter.updateDisplayCurrency(targetCurrency)
        }

        viewModel.accountCurrencyMap.observe(viewLifecycleOwner) { map ->
            transactionAdapter.updateAccountCurrencyMap(map)
        }

        viewModel.categories.observe(viewLifecycleOwner) { cats ->
            transactionAdapter.updateCategories(cats.orEmpty())
        }

        viewModel.budget.observe(viewLifecycleOwner) { (spent, limit) ->
            val currency = viewModel.currency.value ?: currentCurrency
            if (limit > 0.0) {
                val percent = (spent / limit * 100.0).toInt().coerceAtLeast(0)
                binding.tvBudgetPercent.text = "$percent%"
                binding.tvBudgetRemaining.text = CurrencyFormatter.format(limit - spent, currency)
                binding.progressBudget.progress = percent.coerceIn(0, 100)
            } else {
                binding.tvBudgetPercent.text = "—"
                binding.tvBudgetRemaining.text = "—"
                binding.progressBudget.progress = 0
            }
        }

        viewModel.balance.observe(viewLifecycleOwner) { balance ->
            binding.tvBalance.text = CurrencyFormatter.format(balance ?: 0.0, currentCurrency)
            // Animate balance card once on initial display
            if (!hasAnimatedCard) {
                hasAnimatedCard = true
                animateCardEntry(binding.tvBalance.parent.parent as? View)
            }
        }

        viewModel.monthlyIncome.observe(viewLifecycleOwner) { income ->
            binding.tvIncome.text = "+${CurrencyFormatter.format(income ?: 0.0, currentCurrency)}"
        }

        viewModel.monthlyExpense.observe(viewLifecycleOwner) { expense ->
            binding.tvExpense.text = "-${CurrencyFormatter.format(expense ?: 0.0, currentCurrency)}"
        }

        viewModel.dailySpending.observe(viewLifecycleOwner) { daily ->
            binding.tvDailySpending.text = CurrencyFormatter.format(daily ?: 0.0, currentCurrency)
        }

        viewModel.recentTransactions.observe(viewLifecycleOwner) { transactions ->
            val animateInitial = isFirstLoad
            transactionAdapter.submitList(transactions) {
                if (animateInitial && _binding != null) {
                    binding.rvRecentTransactions.scheduleLayoutAnimation()
                }
            }
            binding.tvDashboardEmpty.visibility = if (transactions.isEmpty()) View.VISIBLE else View.GONE
            binding.rvRecentTransactions.visibility = if (transactions.isEmpty()) View.GONE else View.VISIBLE
            if (isFirstLoad) {
                isFirstLoad = false
            }
        }

        viewModel.weeklyTrend.observe(viewLifecycleOwner) { trendData ->
            updateChart(trendData)
        }

        viewModel.accountName.observe(viewLifecycleOwner) { name ->
            binding.chipAccountSelector.text = if (name.isNullOrBlank()) {
                getString(R.string.filter_all_accounts)
            } else name
        }
    }

    private fun animateCardEntry(view: View?) {
        view ?: return
        view.alpha = 0f
        view.translationY = 30f
        view.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(500)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    private fun updateChart(data: List<Pair<String, Float>>) {
        if (data.isEmpty()) return

        val entries = data.mapIndexed { index, pair ->
            BarEntry(index.toFloat(), pair.second)
        }
        val labels = data.map { it.first }

        val dataSet = BarDataSet(entries, "").apply {
            color = androidx.core.content.ContextCompat.getColor(requireContext(), R.color.primary)
            setDrawValues(false)
            highLightColor = androidx.core.content.ContextCompat.getColor(requireContext(), R.color.primary_fixed_dim)
        }

        binding.chartTrend.apply {
            this.data = BarData(dataSet).apply {
                barWidth = 0.5f
            }
            xAxis.valueFormatter = IndexAxisValueFormatter(labels)
            xAxis.labelCount = labels.size
            if (!hasAnimatedChart) {
                hasAnimatedChart = true
                animateY(800)
            } else {
                invalidate()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // Refresh data khi quay lại Dashboard (sau khi thêm giao dịch)
        if (!isFirstLoad) {
            viewModel.loadData()
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        isFirstLoad = true
        hasAnimatedCard = false
        hasAnimatedChart = false
        _binding = null
    }
}
