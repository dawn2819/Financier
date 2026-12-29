package com.financier.app.ui.reports

import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.financier.app.R
import com.financier.app.common.CategoryCatalog
import com.financier.app.common.CurrencyFormatter
import com.financier.app.common.ScreenSecurityHelper
import com.financier.app.common.SessionManager
import com.financier.app.databinding.FragmentReportsBinding
import com.github.mikephil.charting.components.XAxis
import com.github.mikephil.charting.data.BarData
import com.github.mikephil.charting.data.BarDataSet
import com.github.mikephil.charting.data.BarEntry
import com.github.mikephil.charting.data.Entry
import com.github.mikephil.charting.data.LineData
import com.github.mikephil.charting.data.LineDataSet
import com.github.mikephil.charting.data.PieData
import com.github.mikephil.charting.data.PieDataSet
import com.github.mikephil.charting.data.PieEntry
import com.github.mikephil.charting.formatter.IndexAxisValueFormatter
import com.github.mikephil.charting.formatter.PercentFormatter
import com.github.mikephil.charting.formatter.ValueFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ReportsFragment : Fragment() {
    private var _binding: FragmentReportsBinding? = null
    private val binding get() = _binding!!
    private lateinit var viewModel: ReportsViewModel
    private lateinit var breakdownAdapter: CategoryBreakdownAdapter
    private var currentCurrency = "VND"
    private var hasCreatedViewModel = false
    private var shouldReloadOnResume = false
    private var isComparisonExpanded = false

    private val createPdfLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.CreateDocument("application/pdf")
    ) { uri ->
        uri ?: return@registerForActivityResult
        exportReportToUri(uri = uri, isPdf = true)
    }

    private val createCsvLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.CreateDocument("text/csv")
    ) { uri ->
        uri ?: return@registerForActivityResult
        exportReportToUri(uri = uri, isPdf = false)
    }

    private fun exportReportToUri(uri: android.net.Uri, isPdf: Boolean) {
        val ctx = requireContext()
        val appCtx = ctx.applicationContext
        if (!SessionManager.isSessionUnlocked(appCtx) || SessionManager.getUserId(appCtx) <= 0L) {
            android.widget.Toast.makeText(ctx, R.string.p2p_session_locked_error, android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        val filterLabel = currentFilterLabel()
        val exportCurrency = currentCurrency
        val income = viewModel.totalIncome.value ?: 0.0
        val expense = viewModel.totalExpense.value ?: 0.0
        val categories = viewModel.categorySpending.value.orEmpty()

        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            try {
                if (!SessionManager.isSessionUnlocked(appCtx) || SessionManager.getUserId(appCtx) <= 0L) {
                    return@launch
                }
                appCtx.contentResolver.openOutputStream(uri)?.use { outputStream ->
                    if (isPdf) {
                        ReportExportHelper.exportToPdf(appCtx, outputStream, filterLabel, exportCurrency, income, expense, categories)
                    } else {
                        ReportExportHelper.exportToCsv(outputStream, filterLabel, exportCurrency, income, expense, categories)
                    }
                } ?: throw IllegalStateException("Unable to open the selected file")
                withContext(Dispatchers.Main) {
                    val uiCtx = context ?: return@withContext
                    if (isAdded) {
                        android.widget.Toast.makeText(
                            uiCtx,
                            if (isPdf) R.string.pdf_export_success else R.string.csv_export_success,
                            android.widget.Toast.LENGTH_LONG
                        ).show()
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    val uiCtx = context ?: return@withContext
                    if (isAdded) {
                        android.widget.Toast.makeText(
                            uiCtx,
                            getString(
                                if (isPdf) R.string.pdf_export_failed else R.string.csv_export_failed,
                                e.message ?: "Unknown error"
                            ),
                            android.widget.Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentReportsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val userId = SessionManager.getUserId(requireContext())
        viewModel = ViewModelProvider(
            this,
            ReportsViewModel.Factory(requireContext(), userId)
        )[ReportsViewModel::class.java]
        if (!hasCreatedViewModel) {
            hasCreatedViewModel = true
            shouldReloadOnResume = false
        }

        setupCharts()
        setupFilters()
        setupBreakdownList()
        setupComparisonToggle()
        observeData()

        parentFragmentManager.setFragmentResultListener("financier_ledger_changed", viewLifecycleOwner) { _, _ ->
            viewModel.loadData()
        }

        binding.btnExportPdf.setOnClickListener { confirmAndLaunchExport(isPdf = true) }
        binding.btnExportCsv.setOnClickListener { confirmAndLaunchExport(isPdf = false) }
    }

    private fun confirmAndLaunchExport(isPdf: Boolean) {
        val ctx = requireContext()
        if (!SessionManager.isSessionUnlocked(ctx) || SessionManager.getUserId(ctx) <= 0L) {
            android.widget.Toast.makeText(ctx, R.string.p2p_session_locked_error, android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        val periodLabel = currentFilterLabel()
        ScreenSecurityHelper.showSecure(
            androidx.appcompat.app.AlertDialog.Builder(ctx)
                .setTitle(if (isPdf) R.string.export_pdf else R.string.export_csv)
                .setMessage(getString(R.string.report_export_confirm_message, periodLabel, currentCurrency))
                .setPositiveButton(R.string.continue_action) { _, _ ->
                    val sdf = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault())
                    if (isPdf) {
                        createPdfLauncher.launch("financier_report_${sdf.format(Date())}.pdf")
                    } else {
                        createCsvLauncher.launch("financier_report_${sdf.format(Date())}.csv")
                    }
                }
                .setNegativeButton(R.string.cancel, null)
        )
    }

    private fun setupCharts() {
        val ctx = requireContext()
        val mutedColor = ContextCompat.getColor(ctx, R.color.on_surface_variant)
        val onSurfaceColor = ContextCompat.getColor(ctx, R.color.on_surface)
        val gridColor = ContextCompat.getColor(ctx, R.color.outline_variant)

        binding.pieChart.apply {
            setNoDataText(getString(R.string.reports_no_data))
            setNoDataTextColor(mutedColor)
            setUsePercentValues(true)
            description.isEnabled = false
            isDrawHoleEnabled = true
            holeRadius = 60f
            transparentCircleRadius = 64f
            setHoleColor(Color.TRANSPARENT)
            setTransparentCircleColor(Color.TRANSPARENT)
            legend.isEnabled = false
            setDrawEntryLabels(true)
            setEntryLabelColor(onSurfaceColor)
            setEntryLabelTextSize(9.5f)
            setBackgroundColor(Color.TRANSPARENT)
            setExtraOffsets(18f, 10f, 18f, 10f)
        }

        binding.lineChartTrend.apply {
            setNoDataText(getString(R.string.reports_no_data))
            setNoDataTextColor(mutedColor)
            description.isEnabled = false
            legend.isEnabled = false
            setDrawGridBackground(false)
            setScaleEnabled(false)
            setPinchZoom(false)
            setBackgroundColor(Color.TRANSPARENT)
            axisRight.isEnabled = false
            axisLeft.apply {
                isEnabled = true
                setDrawAxisLine(false)
                setDrawGridLines(true)
                this.gridColor = gridColor
                textColor = mutedColor
                textSize = 10f
                axisMinimum = 0f
                setLabelCount(5, true)
                valueFormatter = object : ValueFormatter() {
                    override fun getFormattedValue(value: Float): String =
                        CurrencyFormatter.formatShort(value.toDouble(), currentCurrency)
                }
            }
            xAxis.apply {
                position = XAxis.XAxisPosition.BOTTOM
                setDrawGridLines(false)
                setDrawAxisLine(false)
                textColor = mutedColor
                textSize = 10f
                granularity = 1f
            }
            setExtraOffsets(0f, 6f, 4f, 4f)
        }

        binding.barChart.apply {
            setNoDataText(getString(R.string.reports_no_data))
            setNoDataTextColor(mutedColor)
            description.isEnabled = false
            legend.isEnabled = true
            legend.textColor = mutedColor
            legend.textSize = 10f
            setDrawGridBackground(false)
            setDrawBarShadow(false)
            setScaleEnabled(false)
            setPinchZoom(false)
            setBackgroundColor(Color.TRANSPARENT)
            axisRight.isEnabled = false
            axisLeft.apply {
                isEnabled = true
                setDrawAxisLine(false)
                setDrawGridLines(true)
                this.gridColor = gridColor
                textColor = mutedColor
                textSize = 10f
                valueFormatter = object : ValueFormatter() {
                    override fun getFormattedValue(value: Float): String =
                        CurrencyFormatter.formatShort(value.toDouble(), currentCurrency)
                }
            }
            xAxis.apply {
                position = XAxis.XAxisPosition.BOTTOM
                setDrawGridLines(false)
                setDrawAxisLine(false)
                textColor = mutedColor
                textSize = 10f
                granularity = 1f
            }
            setExtraOffsets(0f, 8f, 0f, 8f)
        }
    }

    private fun currentFilterLabel(): String = when (viewModel.filter.value ?: TimeFilter.MONTH) {
        TimeFilter.DAY -> getString(R.string.filter_day)
        TimeFilter.WEEK -> getString(R.string.filter_week)
        TimeFilter.MONTH -> getString(R.string.filter_month)
        TimeFilter.YEAR -> getString(R.string.filter_year)
    }

    private fun setupFilters() {
        val filterMap = listOf(
            binding.chipWeek to TimeFilter.WEEK,
            binding.chipMonth to TimeFilter.MONTH,
            binding.chipYear to TimeFilter.YEAR
        )
        filterMap.forEach { (btn, filter) ->
            btn.setOnClickListener { viewModel.setFilter(filter) }
        }
        viewModel.filter.observe(viewLifecycleOwner) { current ->
            val ctx = context ?: return@observe
            val effectiveFilter = if (current == TimeFilter.DAY) TimeFilter.WEEK else current
            val activeBg = ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.surface))
            val inactiveBg = ColorStateList.valueOf(Color.TRANSPARENT)
            val activeText = ContextCompat.getColor(ctx, R.color.primary)
            val inactiveText = ContextCompat.getColor(ctx, R.color.on_surface_variant)
            filterMap.forEach { (btn, filter) ->
                val selected = effectiveFilter == filter
                btn.backgroundTintList = if (selected) activeBg else inactiveBg
                btn.setTextColor(if (selected) activeText else inactiveText)
            }
        }
    }

    private fun setupComparisonToggle() {
        updateComparisonToggleUi()
        binding.rowComparisonToggle.setOnClickListener {
            isComparisonExpanded = !isComparisonExpanded
            updateComparisonToggleUi()
            if (isComparisonExpanded) {
                binding.barChart.invalidate()
            }
        }
    }

    private fun updateComparisonToggleUi() {
        if (_binding == null) return
        binding.layoutComparisonContent.visibility = if (isComparisonExpanded) View.VISIBLE else View.GONE
        binding.tvComparisonToggleLabel.setText(
            if (isComparisonExpanded) R.string.reports_hide_comparison else R.string.reports_show_comparison
        )
        binding.ivComparisonChevron.rotation = if (isComparisonExpanded) 90f else 0f
    }

    private fun setupBreakdownList() {
        breakdownAdapter = CategoryBreakdownAdapter()
        binding.rvCategoryBreakdown.layoutManager = LinearLayoutManager(requireContext())
        binding.rvCategoryBreakdown.adapter = breakdownAdapter
    }

    private fun observeData() {
        viewModel.currency.observe(viewLifecycleOwner) { currency ->
            currentCurrency = currency
            breakdownAdapter.currency = currency
            renderSummaryBars()
        }

        viewModel.totalIncome.observe(viewLifecycleOwner) {
            renderSummaryBars()
        }

        viewModel.totalExpense.observe(viewLifecycleOwner) {
            renderSummaryBars()
        }

        viewModel.categorySpending.observe(viewLifecycleOwner) { items ->
            updatePieChart(items)
            breakdownAdapter.submitList(items)
        }

        viewModel.weeklyTrend.observe(viewLifecycleOwner) { trend ->
            updateLineChart(trend)
        }

        viewModel.monthlyComparison.observe(viewLifecycleOwner) { data ->
            updateBarChart(data)
        }
    }

    private fun renderSummaryBars() {
        if (_binding == null) return
        val income = viewModel.totalIncome.value ?: 0.0
        val expense = viewModel.totalExpense.value ?: 0.0
        binding.tvTotalIncome.text = "+${CurrencyFormatter.format(income, currentCurrency)}"
        binding.tvTotalExpense.text = "-${CurrencyFormatter.format(expense, currentCurrency)}"
        binding.tvTopCategoriesSubtitle.text = getString(
            R.string.reports_share_of_spent,
            CurrencyFormatter.formatShort(expense, currentCurrency)
        )
        binding.tvTrendSubtitle.text = getString(R.string.reports_trend_sub, currentCurrency)

        val maxVal = maxOf(income, expense).coerceAtLeast(1.0)
        binding.progressIncomeRatio.progress = ((income / maxVal) * 100.0).toInt().coerceIn(0, 100)
        binding.progressExpenseRatio.progress = ((expense / maxVal) * 100.0).toInt().coerceIn(0, 100)

        val net = income - expense
        binding.tvNetCashFlow.text = if (net > 0.0) {
            "+${CurrencyFormatter.format(net, currentCurrency)}"
        } else {
            CurrencyFormatter.format(net, currentCurrency)
        }
        val color = if (net >= 0.0) R.color.finance_income else R.color.error
        binding.tvNetCashFlow.setTextColor(ContextCompat.getColor(requireContext(), color))
    }

    private fun updatePieChart(items: List<CategorySpending>) {
        if (items.isEmpty()) {
            binding.pieChart.clear()
            binding.pieChart.centerText = getString(R.string.reports_no_data)
            binding.pieChart.setCenterTextColor(ContextCompat.getColor(requireContext(), R.color.on_surface_variant))
            binding.pieChart.setCenterTextSize(12f)
            binding.pieChart.invalidate()
            return
        }

        val entries = items.map { item ->
            val label = if (item.percentage >= 5f) {
                item.displayName.ifBlank { item.category }
            } else {
                ""
            }
            PieEntry(item.percentage, label)
        }
        val colors = items.map { item ->
            val hex = CategoryCatalog.validColorOrDefault(item.colorHex)
            try { Color.parseColor(hex) } catch (_: Exception) { Color.GRAY }
        }

        val dataSet = PieDataSet(entries, "").apply {
            setColors(colors)
            setDrawValues(false)
            xValuePosition = PieDataSet.ValuePosition.OUTSIDE_SLICE
            setUsingSliceColorAsValueLineColor(true)
            valueLineWidth = 1.2f
            valueLinePart1Length = 0.25f
            valueLinePart2Length = 0.32f
            valueLinePart1OffsetPercentage = 85f
            valueFormatter = PercentFormatter(binding.pieChart)
            sliceSpace = 2f
        }

        binding.pieChart.data = PieData(dataSet)
        val totalShort = CurrencyFormatter.formatShort(items.sumOf { it.amount }, currentCurrency)
        binding.pieChart.centerText = "$totalShort\n${getString(R.string.reports_spent_center)}"
        binding.pieChart.setCenterTextColor(ContextCompat.getColor(requireContext(), R.color.on_surface))
        binding.pieChart.setCenterTextSize(13f)
        if (!viewModel.hasPlayedPieAnimation) {
            viewModel.hasPlayedPieAnimation = true
            binding.pieChart.animateY(650)
        } else {
            binding.pieChart.invalidate()
        }
    }

    private fun updateLineChart(trend: List<Pair<String, Float>>) {
        if (trend.isEmpty()) {
            binding.lineChartTrend.clear()
            binding.lineChartTrend.invalidate()
            return
        }
        val entries = trend.mapIndexed { idx, pair -> Entry(idx.toFloat(), pair.second) }
        val labels = trend.map { it.first }
        val primaryColor = ContextCompat.getColor(requireContext(), R.color.primary)

        val dataSet = LineDataSet(entries, "").apply {
            mode = LineDataSet.Mode.LINEAR
            color = primaryColor
            lineWidth = 2.5f
            setCircleColor(primaryColor)
            circleRadius = 4f
            setDrawCircleHole(false)
            setDrawValues(false)
            setDrawFilled(false)
        }
        binding.lineChartTrend.apply {
            this.data = LineData(dataSet)
            xAxis.valueFormatter = IndexAxisValueFormatter(labels)
            xAxis.labelCount = labels.size
            invalidate()
        }
    }

    private fun updateBarChart(data: List<MonthlyComparison>) {
        if (data.isEmpty()) {
            binding.barChart.clear()
            binding.barChart.invalidate()
            return
        }

        val incomeEntries = data.mapIndexed { i, it -> BarEntry(i.toFloat(), it.income.toFloat()) }
        val expenseEntries = data.mapIndexed { i, it -> BarEntry(i.toFloat(), it.expense.toFloat()) }
        val labels = data.map { it.label }

        val incomeDataSet = BarDataSet(incomeEntries, getString(R.string.income)).apply {
            color = ContextCompat.getColor(requireContext(), R.color.finance_income)
            setDrawValues(false)
        }
        val expenseDataSet = BarDataSet(expenseEntries, getString(R.string.expenses)).apply {
            color = ContextCompat.getColor(requireContext(), R.color.error)
            setDrawValues(false)
        }

        binding.barChart.apply {
            this.data = BarData(incomeDataSet, expenseDataSet).apply { barWidth = 0.35f }
            xAxis.valueFormatter = IndexAxisValueFormatter(labels)
            xAxis.labelCount = labels.size
            xAxis.setCenterAxisLabels(true)
            xAxis.axisMinimum = 0f
            xAxis.axisMaximum = data.size.toFloat()
            groupBars(0f, 0.2f, 0.05f)
            if (!viewModel.hasPlayedBarAnimation) {
                viewModel.hasPlayedBarAnimation = true
                animateY(650)
            } else {
                invalidate()
            }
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
            viewModel.loadData()
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
