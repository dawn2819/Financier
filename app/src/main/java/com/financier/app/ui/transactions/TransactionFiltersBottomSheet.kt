package com.financier.app.ui.transactions

import android.app.DatePickerDialog
import android.app.Dialog
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat
import androidx.lifecycle.lifecycleScope
import com.financier.app.R
import com.financier.app.common.CategoryCatalog
import com.financier.app.common.ScreenSecurityHelper
import com.financier.app.common.SessionManager
import com.financier.app.data.local.AppDatabase
import com.financier.app.data.local.entity.CategoryEntity
import com.financier.app.data.local.entity.FinancialAccountEntity
import com.financier.app.data.repository.TransactionPeriod
import com.financier.app.databinding.BottomsheetTransactionFiltersBinding
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.chip.Chip
import com.google.android.material.shape.CornerFamily
import com.google.android.material.shape.MaterialShapeDrawable
import com.google.android.material.shape.ShapeAppearanceModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Calendar
import java.util.Locale

class TransactionFiltersBottomSheet : BottomSheetDialogFragment() {

    private var _binding: BottomsheetTransactionFiltersBinding? = null
    private val binding get() = _binding!!

    private var workingPeriod: TransactionPeriod = TransactionPeriod.ALL
    private var workingDay: Triple<Int, Int, Int>? = null
    private var workingAccountId: Long = -1L
    private var workingCategoryId: Long? = null

    private var accounts: List<FinancialAccountEntity> = emptyList()
    private var categories: List<CategoryEntity> = emptyList()

    companion object {
        const val REQUEST_KEY = "tx_filters_result"
        const val ACTION_MANAGE_CATEGORIES = "tx_filters_manage_categories"
        const val ACTION_APPLY = "tx_filters_apply"
        const val ACTION_RESET = "tx_filters_reset"

        const val EXTRA_ACTION = "extra_action"
        const val EXTRA_PERIOD = "extra_period"
        const val EXTRA_HAS_DAY = "extra_has_day"
        const val EXTRA_DAY_YEAR = "extra_day_year"
        const val EXTRA_DAY_MONTH = "extra_day_month"
        const val EXTRA_DAY_OF_MONTH = "extra_day_of_month"
        const val EXTRA_ACCOUNT_ID = "extra_account_id"
        const val EXTRA_CATEGORY_ID = "extra_category_id"

        private const val ARG_PERIOD = "arg_period"
        private const val ARG_HAS_DAY = "arg_has_day"
        private const val ARG_DAY_YEAR = "arg_day_year"
        private const val ARG_DAY_MONTH = "arg_day_month"
        private const val ARG_DAY_OF_MONTH = "arg_day_of_month"
        private const val ARG_ACCOUNT_ID = "arg_account_id"
        private const val ARG_CATEGORY_ID = "arg_category_id"

        fun newInstance(
            period: TransactionPeriod = TransactionPeriod.ALL,
            day: Triple<Int, Int, Int>? = null,
            accountId: Long = -1L,
            categoryId: Long? = null
        ): TransactionFiltersBottomSheet {
            return TransactionFiltersBottomSheet().apply {
                arguments = Bundle().apply {
                    putString(ARG_PERIOD, period.name)
                    putBoolean(ARG_HAS_DAY, day != null)
                    day?.let { (y, m, d) ->
                        putInt(ARG_DAY_YEAR, y)
                        putInt(ARG_DAY_MONTH, m)
                        putInt(ARG_DAY_OF_MONTH, d)
                    }
                    putLong(ARG_ACCOUNT_ID, accountId)
                    putLong(ARG_CATEGORY_ID, categoryId ?: -1L)
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val state = savedInstanceState ?: arguments
        workingPeriod = state?.getString(ARG_PERIOD)
            ?.let { runCatching { TransactionPeriod.valueOf(it) }.getOrNull() }
            ?: TransactionPeriod.ALL
        workingDay = if (state?.getBoolean(ARG_HAS_DAY, false) == true) {
            Triple(
                state.getInt(ARG_DAY_YEAR, 0),
                state.getInt(ARG_DAY_MONTH, 0),
                state.getInt(ARG_DAY_OF_MONTH, 0)
            ).takeIf { it.first > 0 && it.second in 1..12 && it.third in 1..31 }
        } else null
        workingAccountId = state?.getLong(ARG_ACCOUNT_ID, -1L) ?: -1L
        workingCategoryId = state?.getLong(ARG_CATEGORY_ID, -1L)?.takeIf { it > 0L }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(ARG_PERIOD, workingPeriod.name)
        outState.putBoolean(ARG_HAS_DAY, workingDay != null)
        workingDay?.let { (y, m, d) ->
            outState.putInt(ARG_DAY_YEAR, y)
            outState.putInt(ARG_DAY_MONTH, m)
            outState.putInt(ARG_DAY_OF_MONTH, d)
        }
        outState.putLong(ARG_ACCOUNT_ID, workingAccountId)
        outState.putLong(ARG_CATEGORY_ID, workingCategoryId ?: -1L)
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog =
        ScreenSecurityHelper.secure(super.onCreateDialog(savedInstanceState))

    override fun onStart() {
        super.onStart()
        val ctx = context ?: return
        val bottomSheet = dialog?.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet) ?: return
        val radius = 28f * resources.displayMetrics.density
        val shape = ShapeAppearanceModel.builder()
            .setTopLeftCorner(CornerFamily.ROUNDED, radius)
            .setTopRightCorner(CornerFamily.ROUNDED, radius)
            .build()
        bottomSheet.background = MaterialShapeDrawable(shape).apply {
            fillColor = ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.background))
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomsheetTransactionFiltersBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        setupPeriodChips()
        setupAccountChips()
        setupCategoryChips()
        updatePickedDateText()
        loadAccountsAndCategories()

        binding.rowPickDate.setOnClickListener {
            val ctx = context ?: return@setOnClickListener
            val cal = Calendar.getInstance()
            workingDay?.let { (y, m1, d) ->
                cal.set(y, m1 - 1, d)
            }
            DatePickerDialog(
                ctx,
                { _, y, m0, d ->
                    if (_binding == null) return@DatePickerDialog
                    workingDay = Triple(y, m0 + 1, d)
                    workingPeriod = TransactionPeriod.SELECTED_DAY
                    binding.cgPeriod.clearCheck()
                    updatePickedDateText()
                },
                cal.get(Calendar.YEAR),
                cal.get(Calendar.MONTH),
                cal.get(Calendar.DAY_OF_MONTH)
            ).show()
        }

        binding.btnManageCategoriesFilter.setOnClickListener {
            parentFragmentManager.setFragmentResult(
                REQUEST_KEY,
                Bundle().apply { putString(EXTRA_ACTION, ACTION_MANAGE_CATEGORIES) }
            )
            dismiss()
        }

        binding.btnResetFilters.setOnClickListener {
            workingPeriod = TransactionPeriod.ALL
            workingDay = null
            workingAccountId = -1L
            workingCategoryId = null
            parentFragmentManager.setFragmentResult(
                REQUEST_KEY,
                Bundle().apply {
                    putString(EXTRA_ACTION, ACTION_RESET)
                    putString(EXTRA_PERIOD, TransactionPeriod.ALL.name)
                    putBoolean(EXTRA_HAS_DAY, false)
                    putLong(EXTRA_ACCOUNT_ID, -1L)
                    putLong(EXTRA_CATEGORY_ID, -1L)
                }
            )
            dismiss()
        }

        binding.btnApplyFilters.setOnClickListener {
            val finalPeriod = if (workingDay != null) TransactionPeriod.SELECTED_DAY else workingPeriod
            parentFragmentManager.setFragmentResult(
                REQUEST_KEY,
                Bundle().apply {
                    putString(EXTRA_ACTION, ACTION_APPLY)
                    putString(EXTRA_PERIOD, finalPeriod.name)
                    putBoolean(EXTRA_HAS_DAY, workingDay != null)
                    workingDay?.let { (y, m, d) ->
                        putInt(EXTRA_DAY_YEAR, y)
                        putInt(EXTRA_DAY_MONTH, m)
                        putInt(EXTRA_DAY_OF_MONTH, d)
                    }
                    putLong(EXTRA_ACCOUNT_ID, workingAccountId)
                    putLong(EXTRA_CATEGORY_ID, workingCategoryId ?: -1L)
                }
            )
            dismiss()
        }
    }

    private fun loadAccountsAndCategories() {
        val appCtx = requireContext().applicationContext
        val userId = SessionManager.getUserId(appCtx)
        if (userId <= 0L) return

        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            val db = AppDatabase.getDatabase(appCtx)
            val loadedAccounts = db.financialAccountDao().getAccountsByUserSync(userId)
            CategoryCatalog.ensureDefaultsForUser(db.categoryDao(), userId, appCtx)
            val loadedCategories = db.categoryDao().getCategoriesForUserSync(userId)
            withContext(Dispatchers.Main) {
                if (!isAdded || _binding == null) return@withContext
                accounts = loadedAccounts
                categories = loadedCategories
                setupAccountChips()
                setupCategoryChips()
            }
        }
    }

    private fun setupPeriodChips() {
        val map = mapOf(
            binding.chipPeriodAll.id to TransactionPeriod.ALL,
            binding.chipPeriod7d.id to TransactionPeriod.LAST_7_DAYS,
            binding.chipPeriodMonth.id to TransactionPeriod.MONTH,
            binding.chipPeriod30d.id to TransactionPeriod.LAST_30_DAYS,
            binding.chipPeriodYear.id to TransactionPeriod.YEAR
        )
        listOf(
            binding.chipPeriodAll,
            binding.chipPeriod7d,
            binding.chipPeriodMonth,
            binding.chipPeriod30d,
            binding.chipPeriodYear
        ).forEach { styleFilterChip(it) }

        binding.cgPeriod.setOnCheckedStateChangeListener(null)
        if (workingDay == null) {
            val checkedId = map.entries.firstOrNull { it.value == workingPeriod }?.key ?: binding.chipPeriodAll.id
            binding.cgPeriod.check(checkedId)
        } else {
            binding.cgPeriod.clearCheck()
        }

        binding.cgPeriod.setOnCheckedStateChangeListener { _, checkedIds ->
            val id = checkedIds.firstOrNull() ?: return@setOnCheckedStateChangeListener
            workingPeriod = map[id] ?: TransactionPeriod.ALL
            workingDay = null
            updatePickedDateText()
        }
    }

    private fun setupAccountChips() {
        val group = binding.cgAccount
        group.setOnCheckedStateChangeListener(null)
        group.removeAllViews()
        val allId = View.generateViewId()
        group.addView(buildDynamicChip(allId, getString(R.string.filter_all_accounts), -1L))

        val idToAccount = mutableMapOf(allId to -1L)
        accounts.forEach { acc ->
            val cid = View.generateViewId()
            idToAccount[cid] = acc.id
            group.addView(buildDynamicChip(cid, acc.name, acc.id))
        }

        val checkedChipId = idToAccount.entries.firstOrNull { it.value == workingAccountId }?.key ?: allId
        group.check(checkedChipId)
        group.setOnCheckedStateChangeListener { _, checkedIds ->
            val cid = checkedIds.firstOrNull() ?: return@setOnCheckedStateChangeListener
            workingAccountId = idToAccount[cid] ?: -1L
        }
    }

    private fun setupCategoryChips() {
        val group = binding.cgCategory
        group.setOnCheckedStateChangeListener(null)
        group.removeAllViews()
        val allId = View.generateViewId()
        group.addView(buildDynamicChip(allId, getString(R.string.filter_all_categories), null))

        val idToCategory = mutableMapOf<Int, Long?>(allId to null)
        categories.forEach { cat ->
            val cid = View.generateViewId()
            idToCategory[cid] = cat.id
            val label = if (cat.isArchived) "${cat.name} (${getString(R.string.category_archived_tag)})" else cat.name
            group.addView(buildDynamicChip(cid, label, cat.id))
        }

        val checkedChipId = idToCategory.entries.firstOrNull { it.value == workingCategoryId }?.key ?: allId
        group.check(checkedChipId)
        group.setOnCheckedStateChangeListener { _, checkedIds ->
            val cid = checkedIds.firstOrNull() ?: return@setOnCheckedStateChangeListener
            workingCategoryId = idToCategory[cid]
        }
    }

    private fun buildDynamicChip(chipId: Int, label: String, tagValue: Any?): Chip {
        return Chip(requireContext()).apply {
            id = chipId
            text = label
            tag = tagValue
            isCheckable = true
            isCheckedIconVisible = false
            shapeAppearanceModel = shapeAppearanceModel.toBuilder()
                .setAllCornerSizes(20f * resources.displayMetrics.density)
                .build()
            styleFilterChip(this)
        }
    }

    private fun styleFilterChip(chip: Chip) {
        val ctx = context ?: return
        val states = arrayOf(
            intArrayOf(android.R.attr.state_checked),
            intArrayOf()
        )
        val bgColors = intArrayOf(
            ContextCompat.getColor(ctx, R.color.primary),
            ContextCompat.getColor(ctx, R.color.surface)
        )
        val textColors = intArrayOf(
            ContextCompat.getColor(ctx, R.color.on_primary),
            ContextCompat.getColor(ctx, R.color.on_surface)
        )
        val strokeColors = intArrayOf(
            ContextCompat.getColor(ctx, R.color.primary),
            ContextCompat.getColor(ctx, R.color.canva_stroke)
        )
        chip.isCheckedIconVisible = false
        chip.chipBackgroundColor = ColorStateList(states, bgColors)
        chip.setTextColor(ColorStateList(states, textColors))
        chip.chipStrokeColor = ColorStateList(states, strokeColors)
        chip.chipStrokeWidth = resources.displayMetrics.density
        ResourcesCompat.getFont(ctx, R.font.inter_medium)?.let { chip.typeface = it }
    }

    private fun updatePickedDateText() {
        val day = workingDay
        binding.tvPickedDate.text = if (day == null) {
            getString(R.string.tx_date_change)
        } else {
            String.format(Locale.getDefault(), "%02d/%02d/%04d", day.third, day.second, day.first)
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
