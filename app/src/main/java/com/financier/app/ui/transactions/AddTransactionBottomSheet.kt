package com.financier.app.ui.transactions

import android.app.DatePickerDialog
import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ListAdapter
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
import com.google.android.material.shape.CornerFamily
import com.google.android.material.shape.MaterialShapeDrawable
import com.google.android.material.shape.ShapeAppearanceModel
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
    private var pendingNote: String = ""
    private var isKeypadVisible = false
    private var currentAccountCurrency = "VND"

    private var availableAccounts: List<Pair<FinancialAccountEntity, BigDecimal>> = emptyList()
    private var allCategoriesForUser: List<CategoryEntity> = emptyList()
    private lateinit var categoryGridAdapter: DynamicCategoryGridAdapter

    /** Prefer [newInstance] so edits survive rotation & process death; kept for backwards compatibility. */
    var editTransaction: TransactionEntity? = null

    companion object {
        private const val ARG_HAS_EDIT_TX = "arg_has_edit_tx"
        private const val ARG_EDIT_TX_ID = "arg_edit_tx_id"
        private const val ARG_EDIT_USER_ID = "arg_edit_user_id"
        private const val ARG_EDIT_ACCOUNT_ID = "arg_edit_account_id"
        private const val ARG_EDIT_AMOUNT = "arg_edit_amount"
        private const val ARG_EDIT_TYPE = "arg_edit_type"
        private const val ARG_EDIT_CATEGORY_CODE = "arg_edit_category_code"
        private const val ARG_EDIT_CATEGORY_ID = "arg_edit_category_id"
        private const val ARG_EDIT_NOTE = "arg_edit_note"
        private const val ARG_EDIT_DATE_MS = "arg_edit_date_ms"
        private const val ARG_EDIT_IS_SMS_SYNCED = "arg_edit_is_sms_synced"
        private const val ARG_EDIT_LINK_TYPE = "arg_edit_link_type"
        private const val ARG_EDIT_LINK_ID = "arg_edit_link_id"
        private const val ARG_EDIT_VERSION = "arg_edit_version"
        private const val ARG_EDIT_CREATED_AT = "arg_edit_created_at"

        private const val STATE_AMOUNT_STR = "state_amount_str"
        private const val STATE_TYPE = "state_type"
        private const val STATE_CATEGORY_CODE = "state_category_code"
        private const val STATE_CATEGORY_ID = "state_category_id"
        private const val STATE_DATE_MS = "state_date_ms"
        private const val STATE_ACCOUNT_ID = "state_account_id"
        private const val STATE_NOTE = "state_note"
        private const val STATE_KEYPAD_VISIBLE = "state_keypad_visible"

        fun newInstance(editTx: TransactionEntity? = null): AddTransactionBottomSheet {
            return AddTransactionBottomSheet().apply {
                if (editTx != null) {
                    arguments = Bundle().apply {
                        writeEditTxToBundle(this, editTx)
                    }
                }
            }
        }

        private fun writeEditTxToBundle(bundle: Bundle, tx: TransactionEntity) {
            bundle.putBoolean(ARG_HAS_EDIT_TX, true)
            bundle.putLong(ARG_EDIT_TX_ID, tx.id)
            bundle.putLong(ARG_EDIT_USER_ID, tx.userId)
            bundle.putLong(ARG_EDIT_ACCOUNT_ID, tx.accountId)
            bundle.putDouble(ARG_EDIT_AMOUNT, tx.amount)
            bundle.putString(ARG_EDIT_TYPE, tx.type)
            bundle.putString(ARG_EDIT_CATEGORY_CODE, tx.category)
            bundle.putLong(ARG_EDIT_CATEGORY_ID, tx.categoryId ?: -1L)
            bundle.putString(ARG_EDIT_NOTE, tx.note)
            bundle.putLong(ARG_EDIT_DATE_MS, tx.dateMs)
            bundle.putBoolean(ARG_EDIT_IS_SMS_SYNCED, tx.isSmsSynced)
            bundle.putString(ARG_EDIT_LINK_TYPE, tx.linkType)
            bundle.putString(ARG_EDIT_LINK_ID, tx.linkId)
            bundle.putInt(ARG_EDIT_VERSION, tx.version)
            bundle.putLong(ARG_EDIT_CREATED_AT, tx.createdAt)
        }

        private fun readEditTxFromBundle(bundle: Bundle?): TransactionEntity? {
            if (bundle == null || !bundle.getBoolean(ARG_HAS_EDIT_TX, false)) return null
            return TransactionEntity(
                id = bundle.getLong(ARG_EDIT_TX_ID, 0L),
                userId = bundle.getLong(ARG_EDIT_USER_ID, 0L),
                accountId = bundle.getLong(ARG_EDIT_ACCOUNT_ID, -1L),
                amount = bundle.getDouble(ARG_EDIT_AMOUNT, 0.0),
                type = bundle.getString(ARG_EDIT_TYPE, "EXPENSE") ?: "EXPENSE",
                category = bundle.getString(ARG_EDIT_CATEGORY_CODE, "others") ?: "others",
                categoryId = bundle.getLong(ARG_EDIT_CATEGORY_ID, -1L).takeIf { it > 0L },
                note = bundle.getString(ARG_EDIT_NOTE, "") ?: "",
                dateMs = bundle.getLong(ARG_EDIT_DATE_MS, System.currentTimeMillis()),
                isSmsSynced = bundle.getBoolean(ARG_EDIT_IS_SMS_SYNCED, false),
                linkType = bundle.getString(ARG_EDIT_LINK_TYPE),
                linkId = bundle.getString(ARG_EDIT_LINK_ID),
                version = bundle.getInt(ARG_EDIT_VERSION, 1),
                createdAt = bundle.getLong(ARG_EDIT_CREATED_AT, System.currentTimeMillis())
            )
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val restoredEditTx = readEditTxFromBundle(savedInstanceState)
            ?: readEditTxFromBundle(arguments)
            ?: editTransaction
        editTransaction = restoredEditTx

        if (savedInstanceState != null) {
            currentAmountStr = savedInstanceState.getString(STATE_AMOUNT_STR, "0") ?: "0"
            selectedType = savedInstanceState.getString(STATE_TYPE, "EXPENSE") ?: "EXPENSE"
            selectedCategoryCode = savedInstanceState.getString(STATE_CATEGORY_CODE, "food") ?: "food"
            selectedCategoryId = savedInstanceState.getLong(STATE_CATEGORY_ID, -1L).takeIf { it > 0L }
            selectedDateMs = savedInstanceState.getLong(STATE_DATE_MS, System.currentTimeMillis())
            selectedAccountId = savedInstanceState.getLong(STATE_ACCOUNT_ID, -1L)
            pendingNote = savedInstanceState.getString(STATE_NOTE, "") ?: ""
            isKeypadVisible = savedInstanceState.getBoolean(STATE_KEYPAD_VISIBLE, false)
        } else if (restoredEditTx != null) {
            currentAmountStr = if (restoredEditTx.amount == restoredEditTx.amount.toLong().toDouble()) {
                restoredEditTx.amount.toLong().toString()
            } else {
                restoredEditTx.amount.toString()
            }
            selectedType = restoredEditTx.type
            selectedCategoryCode = restoredEditTx.category
            selectedCategoryId = restoredEditTx.categoryId
            selectedDateMs = restoredEditTx.dateMs
            selectedAccountId = restoredEditTx.accountId
            pendingNote = restoredEditTx.note
            isKeypadVisible = false
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        editTransaction?.let { writeEditTxToBundle(outState, it) }
        outState.putString(STATE_AMOUNT_STR, currentAmountStr)
        outState.putString(STATE_TYPE, selectedType)
        outState.putString(STATE_CATEGORY_CODE, selectedCategoryCode)
        outState.putLong(STATE_CATEGORY_ID, selectedCategoryId ?: -1L)
        outState.putLong(STATE_DATE_MS, selectedDateMs)
        outState.putLong(STATE_ACCOUNT_ID, selectedAccountId)
        outState.putString(STATE_NOTE, _binding?.etNote?.text?.toString() ?: pendingNote)
        outState.putBoolean(STATE_KEYPAD_VISIBLE, isKeypadVisible)
    }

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
        val ctx = context ?: return
        dialog?.let { dialog ->
            val bottomSheet = dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
            bottomSheet?.let { sheet ->
                val radius = 28f * resources.displayMetrics.density
                val shape = ShapeAppearanceModel.builder()
                    .setTopLeftCorner(CornerFamily.ROUNDED, radius)
                    .setTopRightCorner(CornerFamily.ROUNDED, radius)
                    .build()
                sheet.background = MaterialShapeDrawable(shape).apply {
                    fillColor = ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.background))
                }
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

        if (pendingNote.isNotEmpty()) {
            binding.etNote.setText(pendingNote)
        }
        if (editTransaction != null) {
            binding.btnSave.setText(R.string.update)
            binding.tvSheetTitle.setText(R.string.edit_transaction)
        }

        parentFragmentManager.setFragmentResultListener(
            ManageCategoriesBottomSheet.REQUEST_CATEGORIES_CHANGED,
            viewLifecycleOwner
        ) { _, _ ->
            reloadCategoriesAfterManage()
        }

        binding.btnClose.setOnClickListener { dismiss() }

        setupToggle()
        setupNumpad()
        setupCategoryGrid()
        setupSourceAccountPicker()
        setupDatePicker()
        setupSaveButton()
        updateAmountDisplay(animate = false)
        updateDateDisplay()
        applyKeypadVisibility()
        loadInitialAccountsAndCategories()
        animateEntrance()
    }

    private fun loadInitialAccountsAndCategories() {
        val appCtx = requireContext().applicationContext
        val userId = SessionManager.getUserId(appCtx)
        if (userId <= 0L) return

        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            val db = AppDatabase.getDatabase(appCtx)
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

            CategoryCatalog.ensureDefaultsForUser(db.categoryDao(), userId, appCtx)
            val categories = db.categoryDao().getCategoriesForUserSync(userId)

            withContext(Dispatchers.Main) {
                if (!isAdded || _binding == null) return@withContext
                availableAccounts = accountsWithBalances
                selectedAccountId = defaultAccId
                updateAccountDisplay()

                allCategoriesForUser = categories
                refreshVisibleCategoriesForType(
                    preserveSelection = editTransaction != null || selectedCategoryId != null
                )
            }
        }
    }

    private fun setupSourceAccountPicker() {
        binding.btnSelectAccount.setOnClickListener {
            val ctx = context ?: return@setOnClickListener
            if (availableAccounts.isEmpty()) {
                Toast.makeText(ctx, R.string.no_accounts_available, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val labels = availableAccounts.map { (acc, bal) ->
                "${acc.name} (${acc.currency} · ${CurrencyFormatter.formatShort(bal.toDouble(), acc.currency)})"
            }.toTypedArray()
            val selectedIndex = availableAccounts.indexOfFirst { it.first.id == selectedAccountId }.coerceAtLeast(0)
            ScreenSecurityHelper.showSecure(
                MaterialAlertDialogBuilder(ctx)
                    .setTitle(R.string.source_account_label)
                    .setSingleChoiceItems(labels, selectedIndex) { dialog, which ->
                        if (_binding != null) {
                            selectedAccountId = availableAccounts[which].first.id
                            updateAccountDisplay()
                        }
                        dialog.dismiss()
                    }
                    .setNegativeButton(R.string.cancel, null)
            )
        }
        applySpringTouchListener(binding.btnSelectAccount)
    }

    private fun updateAccountDisplay() {
        val b = _binding ?: return
        val match = availableAccounts.firstOrNull { it.first.id == selectedAccountId }
            ?: availableAccounts.firstOrNull()
        if (match == null) {
            currentAccountCurrency = "VND"
            b.tvAccountMonogram.text = "?"
            b.tvSourceAccount.setText(R.string.no_accounts_available)
            b.tvAccountSubtitle.text = ""
            b.tvCurrencySymbol.text = "₫"
            updateDotButtonState()
            return
        }
        selectedAccountId = match.first.id
        currentAccountCurrency = match.first.currency
        val balStr = CurrencyFormatter.formatShort(match.second.toDouble(), match.first.currency)
        b.tvAccountMonogram.text = match.first.name.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "A"
        b.tvSourceAccount.text = match.first.name
        b.tvAccountSubtitle.text = "${match.first.currency} · ${getString(R.string.tx_available_balance, balStr)}"
        b.tvCurrencySymbol.text = if (match.first.currency == "USD") "$" else "₫"
        updateDotButtonState()
    }

    private fun updateDotButtonState() {
        val b = _binding ?: return
        val allowDot = MoneyValidator.scaleForCurrency(currentAccountCurrency) > 0
        b.btnDot.isEnabled = allowDot
        b.btnDot.alpha = if (allowDot) 1f else 0.35f
        if (!allowDot && currentAmountStr.contains(".")) {
            currentAmountStr = currentAmountStr.substringBefore(".").ifEmpty { "0" }
            updateAmountDisplay(animate = false)
        }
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

        val ctx = context ?: return
        val activeBg = ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.surface))
        val inactiveBg = ColorStateList.valueOf(Color.TRANSPARENT)
        val activeText = ContextCompat.getColor(ctx, R.color.primary)
        val inactiveText = ContextCompat.getColor(ctx, R.color.on_surface_variant)

        binding.btnExpense.backgroundTintList = if (isExpense) activeBg else inactiveBg
        binding.btnExpense.setTextColor(if (isExpense) activeText else inactiveText)
        binding.btnIncome.backgroundTintList = if (!isExpense) activeBg else inactiveBg
        binding.btnIncome.setTextColor(if (!isExpense) activeText else inactiveText)

        if (refreshCategories && _binding != null) {
            refreshVisibleCategoriesForType(preserveSelection = false)
        }
    }

    private fun setupNumpad() {
        binding.layoutAmountArea.setOnClickListener {
            isKeypadVisible = !isKeypadVisible
            if (isKeypadVisible) {
                hideSoftKeyboard()
            }
            applyKeypadVisibility()
        }
        binding.btnNumpadDone.setOnClickListener {
            isKeypadVisible = false
            applyKeypadVisibility()
        }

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
            if (MoneyValidator.scaleForCurrency(currentAccountCurrency) > 0 && !currentAmountStr.contains(".")) {
                appendDigit(".")
            }
        }
        applySpringTouchListener(binding.btnDot)
        binding.btnBackspace.setOnClickListener { deleteLastDigit() }
        applySpringTouchListener(binding.btnBackspace)
        updateDotButtonState()
    }

    private fun applyKeypadVisibility() {
        val b = _binding ?: return
        b.layoutNumpad.visibility = if (isKeypadVisible) View.VISIBLE else View.GONE
    }

    private fun hideSoftKeyboard() {
        val ctx = context ?: return
        val imm = ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(binding.root.windowToken, 0)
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

    private fun updateAmountDisplay(animate: Boolean = true) {
        val b = _binding ?: return
        val amount = currentAmountStr.toDoubleOrNull() ?: 0.0
        if (currentAmountStr.contains(".") || amount == 0.0) {
            b.tvAmount.text = currentAmountStr
        } else {
            b.tvAmount.text = CurrencyFormatter.formatRaw(amount.toLong())
        }

        if (animate) {
            b.tvAmount.animate()
                .scaleX(1.06f)
                .scaleY(1.06f)
                .setDuration(60)
                .withEndAction {
                    _binding?.tvAmount?.animate()?.scaleX(1.0f)?.scaleY(1.0f)?.setDuration(100)?.start()
                }
                .start()
        }
    }

    private fun setupCategoryGrid() {
        categoryGridAdapter = DynamicCategoryGridAdapter { category ->
            selectedCategoryId = category.id
            selectedCategoryCode = category.code
        }
        binding.rvCategories.layoutManager = GridLayoutManager(requireContext(), 4)
        binding.rvCategories.adapter = categoryGridAdapter

        binding.btnManageCategories.setOnClickListener {
            ManageCategoriesBottomSheet.newInstance(selectedType)
                .show(parentFragmentManager, "manage_categories")
        }
    }

    private fun reloadCategoriesAfterManage() {
        val appCtx = requireContext().applicationContext
        val userId = SessionManager.getUserId(appCtx)
        if (userId <= 0L) return
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            val cats = AppDatabase.getDatabase(appCtx).categoryDao().getCategoriesForUserSync(userId)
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
            val ctx = context ?: return@setOnClickListener
            val cal = Calendar.getInstance().apply { timeInMillis = selectedDateMs }
            DatePickerDialog(
                ctx,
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
        val b = _binding ?: return
        val sdf = SimpleDateFormat("dd/MM/yyyy", Locale.getDefault())
        b.tvDate.text = sdf.format(Date(selectedDateMs))
    }

    private var isSaving = false

    private fun setupSaveButton() {
        binding.btnSave.setOnClickListener {
            if (isSaving) return@setOnClickListener
            val ctx = context ?: return@setOnClickListener
            val appCtx = ctx.applicationContext
            val userId = SessionManager.getUserId(appCtx)
            if (!SessionManager.isSessionUnlocked(appCtx) || userId <= 0L) {
                Toast.makeText(appCtx, R.string.p2p_session_locked_error, Toast.LENGTH_SHORT).show()
                dismiss()
                return@setOnClickListener
            }

            val rawAmountText = currentAmountStr.trim()
            val preliminaryNum = rawAmountText.toDoubleOrNull()
            if (preliminaryNum == null || !preliminaryNum.isFinite() || preliminaryNum <= 0.0) {
                Toast.makeText(appCtx, appCtx.getString(R.string.error_invalid_amount, "VND/USD"), Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val note = binding.etNote.text.toString()
            val targetAccountId = selectedAccountId
            val txType = selectedType
            val txCatCode = selectedCategoryCode
            val txCatId = selectedCategoryId
            val txDateMs = selectedDateMs
            val editTxId = editTransaction?.id
            val editTxVersion = editTransaction?.version

            val db = AppDatabase.getDatabase(appCtx)
            isSaving = true
            binding.btnSave.isEnabled = false
            viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                try {
                    val account = if (targetAccountId > 0L) {
                        db.financialAccountDao().getAccountByIdForUser(targetAccountId, userId)
                    } else null
                    val resolvedAccount = account ?: db.financialAccountDao().getAccountsByUserSync(userId).firstOrNull()

                    if (resolvedAccount == null) {
                        withContext(Dispatchers.Main) {
                            isSaving = false
                            val b = _binding ?: return@withContext
                            b.btnSave.isEnabled = true
                            if (!isAdded) return@withContext
                            Toast.makeText(appCtx, R.string.no_accounts_available, Toast.LENGTH_SHORT).show()
                        }
                        return@launch
                    }

                    val parsedDecimal = MoneyValidator.parsePositiveAmountString(rawAmountText, resolvedAccount.currency)
                    if (parsedDecimal == null) {
                        withContext(Dispatchers.Main) {
                            isSaving = false
                            val b = _binding ?: return@withContext
                            b.btnSave.isEnabled = true
                            if (!isAdded) return@withContext
                            Toast.makeText(
                                appCtx,
                                appCtx.getString(R.string.error_invalid_amount, resolvedAccount.currency),
                                Toast.LENGTH_LONG
                            ).show()
                        }
                        return@launch
                    }

                    val outcome = LedgerRepository.saveManualTransactionWithOutcome(
                        db = db,
                        userId = userId,
                        accountId = resolvedAccount.id,
                        amount = parsedDecimal.toDouble(),
                        type = txType,
                        category = txCatCode,
                        note = note,
                        dateMs = txDateMs,
                        existingTransactionId = editTxId,
                        categoryId = txCatId,
                        expectedVersion = editTxVersion,
                        appContext = appCtx
                    )

                    withContext(Dispatchers.Main) {
                        isSaving = false
                        val b = _binding ?: return@withContext
                        b.btnSave.isEnabled = true
                        if (!isAdded) return@withContext
                        when (outcome) {
                            is LedgerRepository.ManualTxOutcome.Saved -> {
                                FinanceWidgetProvider.updateAll(appCtx)
                                parentFragmentManager.setFragmentResult("financier_ledger_changed", Bundle.EMPTY)
                                val msg = if (editTxId != null) "Đã cập nhật!" else "Đã lưu giao dịch!"
                                Toast.makeText(appCtx, msg, Toast.LENGTH_SHORT).show()
                                dismiss()
                            }
                            LedgerRepository.ManualTxOutcome.VersionConflict -> {
                                Toast.makeText(appCtx, R.string.transaction_version_conflict, Toast.LENGTH_LONG).show()
                                dismiss()
                            }
                            LedgerRepository.ManualTxOutcome.ImmutableLinkedTransaction -> {
                                Toast.makeText(appCtx, R.string.transaction_immutable_error, Toast.LENGTH_LONG).show()
                                dismiss()
                            }
                            is LedgerRepository.ManualTxOutcome.Failed -> {
                                Toast.makeText(
                                    appCtx,
                                    appCtx.getString(R.string.error_invalid_amount, resolvedAccount.currency),
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    }
                } catch (_: Exception) {
                    withContext(Dispatchers.Main) {
                        isSaving = false
                        val b = _binding ?: return@withContext
                        b.btnSave.isEnabled = true
                        if (!isAdded) return@withContext
                        Toast.makeText(appCtx, R.string.error_generic, Toast.LENGTH_SHORT).show()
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
    ) : ListAdapter<CategoryEntity, DynamicCategoryGridAdapter.VH>(DIFF) {

        private var selectedId: Long? = null

        fun submit(list: List<CategoryEntity>, selectedCategoryId: Long?) {
            val oldSelected = selectedId
            selectedId = selectedCategoryId
            submitList(list) {
                if (oldSelected != selectedCategoryId) {
                    currentList.indexOfFirst { it.id == oldSelected }.takeIf { it >= 0 }?.let {
                        notifyItemChanged(it, PAYLOAD_SELECTION)
                    }
                    currentList.indexOfFirst { it.id == selectedCategoryId }.takeIf { it >= 0 }?.let {
                        notifyItemChanged(it, PAYLOAD_SELECTION)
                    }
                }
            }
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val b = ItemCategoryGridBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return VH(b)
        }

        override fun onBindViewHolder(holder: VH, position: Int) = holder.bind(getItem(position))

        override fun onBindViewHolder(holder: VH, position: Int, payloads: MutableList<Any>) {
            if (payloads.contains(PAYLOAD_SELECTION)) {
                holder.bindSelection(getItem(position).id == selectedId)
            } else {
                super.onBindViewHolder(holder, position, payloads)
            }
        }

        inner class VH(private val binding: ItemCategoryGridBinding) : RecyclerView.ViewHolder(binding.root) {
            fun bind(item: CategoryEntity) {
                binding.tvName.text = item.name
                binding.tvMonogram.text = item.name.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "?"
                bindSelection(item.id == selectedId)
                binding.root.setOnClickListener {
                    val previousId = selectedId
                    selectedId = item.id
                    onSelect(item)
                    if (previousId != selectedId) {
                        currentList.indexOfFirst { it.id == previousId }.takeIf { it >= 0 }?.let {
                            notifyItemChanged(it, PAYLOAD_SELECTION)
                        }
                        val pos = bindingAdapterPosition
                        if (pos != RecyclerView.NO_POSITION) {
                            notifyItemChanged(pos, PAYLOAD_SELECTION)
                        }
                    }
                }
            }

            fun bindSelection(isSelected: Boolean) {
                val ctx = binding.root.context
                val density = ctx.resources.displayMetrics.density
                val bgColor = if (isSelected) R.color.primary_container else R.color.surface
                binding.cardCategory.setCardBackgroundColor(ContextCompat.getColor(ctx, bgColor))
                binding.cardCategory.strokeWidth = if (isSelected) 0 else (1f * density).toInt()
                binding.cardCategory.strokeColor = ContextCompat.getColor(ctx, R.color.canva_stroke)
                binding.tvMonogram.setBackgroundResource(
                    if (isSelected) R.drawable.bg_canva_circle_coral else R.drawable.bg_canva_circle_monogram_rose
                )
                binding.tvMonogram.setTextColor(
                    ContextCompat.getColor(ctx, if (isSelected) android.R.color.white else R.color.primary)
                )
            }
        }

        companion object {
            private const val PAYLOAD_SELECTION = "selection"

            private val DIFF = object : DiffUtil.ItemCallback<CategoryEntity>() {
                override fun areItemsTheSame(a: CategoryEntity, b: CategoryEntity) = a.id == b.id
                override fun areContentsTheSame(a: CategoryEntity, b: CategoryEntity) = a == b
            }
        }
    }
}
