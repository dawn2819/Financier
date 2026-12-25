package com.financier.app.ui.transactions

import android.app.DatePickerDialog
import android.app.Dialog
import android.graphics.Color
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.financier.app.R
import com.financier.app.common.CategoryCatalog
import com.financier.app.common.CurrencyFormatter
import com.financier.app.common.MoneyValidator
import com.financier.app.common.ScreenSecurityHelper
import com.financier.app.common.SessionManager
import com.financier.app.data.local.AppDatabase
import com.financier.app.data.local.entity.CategoryEntity
import com.financier.app.data.local.entity.FinancialAccountEntity
import com.financier.app.data.local.entity.TransactionEntity
import com.financier.app.data.repository.LedgerRepository
import com.financier.app.databinding.BottomsheetAddTransactionBinding
import com.financier.app.databinding.ItemCategoryGridBinding
import com.financier.app.widget.FinanceWidgetProvider
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.math.BigDecimal
import java.text.SimpleDateFormat
import java.util.*

class AddTransactionBottomSheet : BottomSheetDialogFragment() {

    private var _binding: BottomsheetAddTransactionBinding? = null
    private val binding get() = _binding!!

    private var selectedType = "EXPENSE"
    private var selectedCategoryCode = "food"
    private var selectedCategoryId: Long? = null
    private var selectedDateMs = System.currentTimeMillis()
    private var currentAmountStr = "0"
    private var selectedAccountId = -1L

    private var availableAccounts: List<Pair<FinancialAccountEntity, BigDecimal>> = emptyList()
    private var allCategoriesForUser: List<CategoryEntity> = emptyList()
    private lateinit var categoryGridAdapter: DynamicCategoryGridAdapter

    /** If editing an existing transaction, set this before showing */
    var editTransaction: TransactionEntity? = null

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog =
        ScreenSecurityHelper.secure(super.onCreateDialog(savedInstanceState))

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomsheetAddTransactionBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onStart() {
        super.onStart()
        dialog?.let { dialog ->
            val bottomSheet = dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
            bottomSheet?.let { sheet ->
                val behavior = BottomSheetBehavior.from(sheet)
                behavior.state = BottomSheetBehavior.STATE_EXPANDED
                behavior.skipCollapsed = true
                val layoutParams = sheet.layoutParams
                layoutParams.height = ViewGroup.LayoutParams.MATCH_PARENT
                sheet.layoutParams = layoutParams
            }
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        editTransaction?.let { tx ->
            currentAmountStr = if (tx.amount == tx.amount.toLong().toDouble()) {
                tx.amount.toLong().toString()
            } else {
                tx.amount.toString()
            }
            selectedType = tx.type
            selectedCategoryCode = tx.category
            selectedCategoryId = tx.categoryId
            selectedDateMs = tx.dateMs
            selectedAccountId = tx.accountId
            binding.etNote.setText(tx.note)
            binding.btnSave.setText(R.string.update)
        }

        setupToggle()
        setupNumpad()
        setupCategoryGrid()
        setupSourceAccountPicker()
        setupDatePicker()
        setupSaveButton()
        updateAmountDisplay()
        updateDateDisplay()
        loadInitialAccountsAndCategories()
        animateEntrance()
    }

    private fun loadInitialAccountsAndCategories() {
        val ctx = requireContext()
        val userId = SessionManager.getUserId(ctx)
        if (userId <= 0L) return

        lifecycleScope.launch(Dispatchers.IO) {
            val db = AppDatabase.getDatabase(ctx)
            val accounts = db.financialAccountDao().getAccountsByUserSync(userId)
            val settings = db.settingsDao().getSettingsByUser(userId)

            val accountsWithBalances = accounts.map { acc ->
                val txs = db.transactionDao().getTransactionsForAccountSync(userId, acc.id)
                acc to LedgerRepository.computeAccountBalance(acc, txs)
            }

            val defaultAccId = if (selectedAccountId > 0L && accounts.any { it.id == selectedAccountId }) {
                selectedAccountId
            } else {
                settings?.selectedAccountId?.takeIf { id -> accounts.any { it.id == id } }
                    ?: accounts.firstOrNull()?.id
                    ?: -1L
            }

            CategoryCatalog.ensureDefaultsForUser(db.categoryDao(), userId, ctx)
            val categories = db.categoryDao().getCategoriesForUserSync(userId)

            withContext(Dispatchers.Main) {
                if (!isAdded || _binding == null) return@withContext
                availableAccounts = accountsWithBalances
                selectedAccountId = defaultAccId
                updateAccountDisplay()

                allCategoriesForUser = categories
                refreshVisibleCategoriesForType(preserveSelection = editTransaction != null)
            }
        }
    }

    private fun setupSourceAccountPicker() {
        binding.btnSelectAccount.setOnClickListener {
            if (availableAccounts.isEmpty()) {
                Toast.makeText(requireContext(), R.string.no_accounts_available, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val labels = availableAccounts.map { (acc, bal) ->
                "${acc.name} (${acc.currency} · ${CurrencyFormatter.formatShort(bal.toDouble(), acc.currency)})"
            }.toTypedArray()
            val selectedIndex = availableAccounts.indexOfFirst { it.first.id == selectedAccountId }.coerceAtLeast(0)
            ScreenSecurityHelper.showSecure(
                MaterialAlertDialogBuilder(requireContext())
                    .setTitle(R.string.source_account_label)
                    .setSingleChoiceItems(labels, selectedIndex) { dialog, which ->
                        selectedAccountId = availableAccounts[which].first.id
                        updateAccountDisplay()
                        dialog.dismiss()
                    }
                    .setNegativeButton(R.string.cancel, null)
            )
        }
        applySpringTouchListener(binding.btnSelectAccount)
    }

    private fun updateAccountDisplay() {
        val match = availableAccounts.firstOrNull { it.first.id == selectedAccountId }
            ?: availableAccounts.firstOrNull()
        if (match == null) {
            binding.tvSourceAccount.setText(R.string.no_accounts_available)
            binding.tvCurrencySymbol.text = "₫"
            return
        }
        selectedAccountId = match.first.id
        val balStr = CurrencyFormatter.formatShort(match.second.toDouble(), match.first.currency)
        binding.tvSourceAccount.text = "${match.first.name} (${match.first.currency} · $balStr)"
        binding.tvCurrencySymbol.text = if (match.first.currency == "USD") "$" else "₫"
    }

    private fun setupToggle() {
        binding.btnExpense.setOnClickListener { setType("EXPENSE") }
        applySpringTouchListener(binding.btnExpense)
        binding.btnIncome.setOnClickListener { setType("INCOME") }
        applySpringTouchListener(binding.btnIncome)
        setType(selectedType, refreshCategories = false)
    }

    private fun setType(type: String, refreshCategories: Boolean = true) {
        selectedType = type
        val isExpense = type == "EXPENSE"
        binding.btnExpense.isSelected = isExpense
        binding.btnIncome.isSelected = !isExpense

        if (isExpense) {
            binding.btnExpense.setBackgroundColor(resources.getColor(R.color.primary, null))
            binding.btnExpense.setTextColor(resources.getColor(R.color.on_primary, null))
            binding.btnIncome.setBackgroundColor(Color.TRANSPARENT)
            binding.btnIncome.setTextColor(resources.getColor(R.color.on_surface_variant, null))
        } else {
            binding.btnIncome.setBackgroundColor(resources.getColor(R.color.primary, null))
            binding.btnIncome.setTextColor(resources.getColor(R.color.on_primary, null))
            binding.btnExpense.setBackgroundColor(Color.TRANSPARENT)
            binding.btnExpense.setTextColor(resources.getColor(R.color.on_surface_variant, null))
        }
        if (refreshCategories && _binding != null) {
            refreshVisibleCategoriesForType(preserveSelection = false)
        }
    }

    private fun setupNumpad() {
        val numButtons = listOf(
            binding.btn0, binding.btn1, binding.btn2, binding.btn3,
            binding.btn4, binding.btn5, binding.btn6, binding.btn7,
            binding.btn8, binding.btn9
        )

        numButtons.forEachIndexed { index, btn ->
            btn.setOnClickListener { appendDigit(index.toString()) }
            applySpringTouchListener(btn)
        }
        binding.btnDot.setOnClickListener {
            if (!currentAmountStr.contains(".")) appendDigit(".")
        }
        applySpringTouchListener(binding.btnDot)
        binding.btnBackspace.setOnClickListener { deleteLastDigit() }
        applySpringTouchListener(binding.btnBackspace)
        updateAmountDisplay()
    }

    private fun appendDigit(digit: String) {
        if (currentAmountStr == "0" && digit != ".") {
            currentAmountStr = digit
        } else if (currentAmountStr.length < 15) {
            currentAmountStr += digit
        }
        updateAmountDisplay()
    }

    private fun deleteLastDigit() {
        currentAmountStr = if (currentAmountStr.length <= 1) "0" else currentAmountStr.dropLast(1)
        updateAmountDisplay()
    }

    private fun updateAmountDisplay() {
        val amount = currentAmountStr.toDoubleOrNull() ?: 0.0
        if (currentAmountStr.contains(".") || amount == 0.0) {
            binding.tvAmount.text = currentAmountStr
        } else {
            binding.tvAmount.text = CurrencyFormatter.formatRaw(amount.toLong())
        }

        binding.tvAmount.animate()
            .scaleX(1.08f)
            .scaleY(1.08f)
            .setDuration(60)
            .withEndAction {
                if (_binding != null) {
                    binding.tvAmount.animate().scaleX(1.0f).scaleY(1.0f).setDuration(100).start()
                }
            }
            .start()
    }

    private fun setupCategoryGrid() {
        categoryGridAdapter = DynamicCategoryGridAdapter { category ->
            selectedCategoryId = category.id
            selectedCategoryCode = category.code
        }
        binding.rvCategories.layoutManager = GridLayoutManager(requireContext(), 4)
        binding.rvCategories.adapter = categoryGridAdapter

        binding.btnManageCategories.setOnClickListener {
            ManageCategoriesBottomSheet(
                initialType = selectedType,
                onCategoriesChanged = { reloadCategoriesAfterManage() }
            ).show(parentFragmentManager, "manage_categories")
        }
    }

    private fun reloadCategoriesAfterManage() {
        val ctx = requireContext()
        val userId = SessionManager.getUserId(ctx)
        if (userId <= 0L) return
        lifecycleScope.launch(Dispatchers.IO) {
            val cats = AppDatabase.getDatabase(ctx).categoryDao().getCategoriesForUserSync(userId)
            withContext(Dispatchers.Main) {
                if (isAdded && _binding != null) {
                    allCategoriesForUser = cats
                    refreshVisibleCategoriesForType(preserveSelection = true)
                }
            }
        }
    }

    private fun refreshVisibleCategoriesForType(preserveSelection: Boolean) {
        val activeForType = allCategoriesForUser.filter {
            it.type.equals(selectedType, ignoreCase = true) && !it.isArchived &&
                !it.code.equals("transfer", ignoreCase = true)
        }
        val editCat = if (preserveSelection) {
            allCategoriesForUser.firstOrNull { cat ->
                cat.type.equals(selectedType, ignoreCase = true) &&
                    ((selectedCategoryId != null && cat.id == selectedCategoryId) ||
                        cat.code.equals(selectedCategoryCode, ignoreCase = true))
            }
        } else null

        val visibleList = if (editCat != null && activeForType.none { it.id == editCat.id }) {
            listOf(editCat) + activeForType
        } else {
            activeForType
        }

        val currentSelection = when {
            preserveSelection && editCat != null -> editCat
            visibleList.any { it.id == selectedCategoryId } -> visibleList.first { it.id == selectedCategoryId }
            else -> visibleList.firstOrNull()
        }
        selectedCategoryId = currentSelection?.id
        selectedCategoryCode = currentSelection?.code ?: if (selectedType == "INCOME") "salary" else "others"
        categoryGridAdapter.submit(visibleList, selectedCategoryId)
    }

    private fun setupDatePicker() {
        updateDateDisplay()
        binding.btnDate.setOnClickListener {
            val cal = Calendar.getInstance().apply { timeInMillis = selectedDateMs }
            DatePickerDialog(
                requireContext(),
                { _, year, month, day ->
                    val picked = Calendar.getInstance()
                    picked.timeInMillis = selectedDateMs
                    picked.set(Calendar.YEAR, year)
                    picked.set(Calendar.MONTH, month)
                    picked.set(Calendar.DAY_OF_MONTH, day)
                    selectedDateMs = picked.timeInMillis
                    updateDateDisplay()
                },
                cal.get(Calendar.YEAR),
                cal.get(Calendar.MONTH),
                cal.get(Calendar.DAY_OF_MONTH)
            ).show()
        }
        applySpringTouchListener(binding.btnDate)
    }

    private fun updateDateDisplay() {
        val sdf = SimpleDateFormat("dd/MM/yyyy", Locale.getDefault())
        binding.tvDate.text = sdf.format(Date(selectedDateMs))
    }

    private var isSaving = false

    private fun setupSaveButton() {
        binding.btnSave.setOnClickListener {
            if (isSaving) return@setOnClickListener
            val ctx = requireContext()
            val userId = SessionManager.getUserId(ctx)
            if (!SessionManager.isSessionUnlocked(ctx) || userId <= 0L) {
                Toast.makeText(ctx, R.string.p2p_session_locked_error, Toast.LENGTH_SHORT).show()
                dismiss()
                return@setOnClickListener
            }

            val rawAmountText = currentAmountStr.trim()
            val preliminaryNum = rawAmountText.toDoubleOrNull()
            if (preliminaryNum == null || !preliminaryNum.isFinite() || preliminaryNum <= 0.0) {
                Toast.makeText(ctx, getString(R.string.error_invalid_amount, "VND/USD"), Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val note = binding.etNote.text.toString()

            val db = AppDatabase.getDatabase(ctx)
            isSaving = true
            binding.btnSave.isEnabled = false
            lifecycleScope.launch(Dispatchers.IO) {
                try {
                    val account = if (selectedAccountId > 0L) {
                        db.financialAccountDao().getAccountByIdForUser(selectedAccountId, userId)
                    } else null
                    val resolvedAccount = account ?: db.financialAccountDao().getAccountsByUserSync(userId).firstOrNull()

                    if (resolvedAccount == null) {
                        withContext(Dispatchers.Main) {
                            if (isAdded) {
                                isSaving = false
                                binding.btnSave.isEnabled = true
                                Toast.makeText(ctx, R.string.no_accounts_available, Toast.LENGTH_SHORT).show()
                            }
                        }
                        return@launch
                    }

                    val parsedDecimal = MoneyValidator.parsePositiveAmountString(rawAmountText, resolvedAccount.currency)
                    if (parsedDecimal == null) {
                        withContext(Dispatchers.Main) {
                            if (isAdded) {
                                isSaving = false
                                binding.btnSave.isEnabled = true
                                Toast.makeText(
                                    ctx,
                                    getString(R.string.error_invalid_amount, resolvedAccount.currency),
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                        return@launch
                    }

                    val outcome = LedgerRepository.saveManualTransactionWithOutcome(
                        db = db,
                        userId = userId,
                        accountId = resolvedAccount.id,
                        amount = parsedDecimal.toDouble(),
                        type = selectedType,
                        category = selectedCategoryCode,
                        note = note,
                        dateMs = selectedDateMs,
                        existingTransactionId = editTransaction?.id,
                        categoryId = selectedCategoryId,
                        expectedVersion = editTransaction?.version,
                        appContext = ctx
                    )

                    withContext(Dispatchers.Main) {
                        if (!isAdded) return@withContext
                        isSaving = false
                        binding.btnSave.isEnabled = true
                        when (outcome) {
                            is LedgerRepository.ManualTxOutcome.Saved -> {
                                FinanceWidgetProvider.updateAll(ctx)
                                parentFragmentManager.setFragmentResult("financier_ledger_changed", Bundle.EMPTY)
                                val msg = if (editTransaction != null) "Đã cập nhật!" else "Đã lưu giao dịch!"
                                Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
                                dismiss()
                            }
                            LedgerRepository.ManualTxOutcome.VersionConflict -> {
                                Toast.makeText(ctx, R.string.transaction_version_conflict, Toast.LENGTH_LONG).show()
                                dismiss()
                            }
                            LedgerRepository.ManualTxOutcome.ImmutableLinkedTransaction -> {
                                Toast.makeText(ctx, R.string.transaction_immutable_error, Toast.LENGTH_LONG).show()
                                dismiss()
                            }
                            is LedgerRepository.ManualTxOutcome.Failed -> {
                                Toast.makeText(
                                    ctx,
                                    getString(R.string.error_invalid_amount, resolvedAccount.currency),
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    }
                } catch (e: Exception) {
                    withContext(Dispatchers.Main) {
                        if (isAdded && _binding != null) {
                            isSaving = false
                            binding.btnSave.isEnabled = true
                            Toast.makeText(ctx, R.string.error_generic, Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
        }
        applySpringTouchListener(binding.btnSave)
    }

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun applySpringTouchListener(view: View) {
        view.setOnTouchListener { v, event ->
            when (event.action) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    v.animate()
                        .scaleX(0.92f)
                        .scaleY(0.92f)
                        .setDuration(80)
                        .setInterpolator(android.view.animation.DecelerateInterpolator())
                        .start()
                }
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                    v.animate()
                        .scaleX(1.0f)
                        .scaleY(1.0f)
                        .setDuration(150)
                        .start()
                }
            }
            false
        }
    }

    private fun animateEntrance() {
        view?.let { root ->
            root.alpha = 0f
            root.translationY = 40f
            root.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(260)
                .setInterpolator(android.view.animation.DecelerateInterpolator())
                .start()
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    private class DynamicCategoryGridAdapter(
        private val onSelect: (CategoryEntity) -> Unit
    ) : RecyclerView.Adapter<DynamicCategoryGridAdapter.VH>() {

        private var items: List<CategoryEntity> = emptyList()
        private var selectedId: Long? = null

        fun submit(list: List<CategoryEntity>, selectedCategoryId: Long?) {
            items = list
            selectedId = selectedCategoryId
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val b = ItemCategoryGridBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return VH(b)
        }

        override fun onBindViewHolder(holder: VH, position: Int) = holder.bind(items[position])
        override fun getItemCount() = items.size

        inner class VH(private val binding: ItemCategoryGridBinding) : RecyclerView.ViewHolder(binding.root) {
            fun bind(item: CategoryEntity) {
                val ctx = binding.root.context
                val isSelected = item.id == selectedId
                binding.tvName.text = item.name
                binding.ivIcon.setImageResource(CategoryCatalog.iconResForKey(item.iconKey))

                val bgColor = if (isSelected) R.color.primary_container else R.color.surface_container_highest
                binding.cardCategory.setCardBackgroundColor(ContextCompat.getColor(ctx, bgColor))
                binding.cardCategory.strokeColor = if (isSelected) {
                    ContextCompat.getColor(ctx, R.color.primary)
                } else {
                    Color.TRANSPARENT
                }
                binding.root.setOnClickListener {
                    selectedId = item.id
                    onSelect(item)
                    notifyDataSetChanged()
                }
            }
        }
    }
}
