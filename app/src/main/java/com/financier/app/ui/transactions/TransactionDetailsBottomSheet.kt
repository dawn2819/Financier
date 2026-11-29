package com.financier.app.ui.transactions

import android.app.Dialog
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.lifecycle.lifecycleScope
import com.financier.app.R
import com.financier.app.common.CategoryCatalog
import com.financier.app.common.CurrencyFormatter
import com.financier.app.common.DateFormatter
import com.financier.app.common.ScreenSecurityHelper
import com.financier.app.common.SessionManager
import com.financier.app.data.local.AppDatabase
import com.financier.app.data.local.entity.CategoryEntity
import com.financier.app.databinding.BottomsheetTransactionDetailsBinding
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class TransactionDetailsBottomSheet : BottomSheetDialogFragment() {

    private var _binding: BottomsheetTransactionDetailsBinding? = null
    private val binding get() = _binding!!
    private var transactionId: Long = -1L

    companion object {
        private const val ARG_TX_ID = "transaction_id"

        fun newInstance(transactionId: Long): TransactionDetailsBottomSheet {
            val args = Bundle().apply {
                putLong(ARG_TX_ID, transactionId)
            }
            return TransactionDetailsBottomSheet().apply {
                arguments = args
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        transactionId = arguments?.getLong(ARG_TX_ID) ?: -1L
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog =
        ScreenSecurityHelper.secure(super.onCreateDialog(savedInstanceState))

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View {
        _binding = BottomsheetTransactionDetailsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.btnDetailClose.setOnClickListener {
            dismiss()
        }

        loadData()
    }

    private fun loadData() {
        if (transactionId == -1L) {
            dismiss()
            return
        }

        val db = AppDatabase.getDatabase(requireContext())
        lifecycleScope.launch(Dispatchers.IO) {
            val userId = withContext(Dispatchers.Main) {
                SessionManager.getUserId(requireContext())
            }
            val txEntity = db.transactionDao().getTransactionByIdForUser(transactionId, userId)
            if (txEntity == null) {
                withContext(Dispatchers.Main) { if (isAdded) dismiss() }
                return@launch
            }

            val account = db.financialAccountDao().getAccountByIdForUser(txEntity.accountId, userId)
            val settings = db.settingsDao().getSettingsByUser(userId)
            val targetCurrency = settings?.currency ?: "VND"
            val categories = db.categoryDao().getCategoriesForUserSync(userId)

            withContext(Dispatchers.Main) {
                if (!isAdded || _binding == null) return@withContext
                bindDetails(
                    tx = txEntity,
                    accountName = account?.name ?: "Tài khoản",
                    accountCurrency = account?.currency ?: "VND",
                    targetCurrency = targetCurrency,
                    categories = categories
                )
            }
        }
    }

    private fun bindDetails(
        tx: com.financier.app.data.local.entity.TransactionEntity,
        accountName: String,
        accountCurrency: String,
        targetCurrency: String,
        categories: List<CategoryEntity>
    ) {
        val isIncome = tx.type == "INCOME"
        val prefix = if (isIncome) "+" else "-"
        val color = androidx.core.content.ContextCompat.getColor(
            requireContext(),
            if (isIncome) R.color.cat_income else R.color.error
        )

        // Format amount in account's original currency
        binding.tvDetailAmount.text = "$prefix${CurrencyFormatter.format(tx.amount, accountCurrency)}"
        binding.tvDetailAmount.setTextColor(color)

        // If target currency differs from account's original currency, display converted amount
        if (targetCurrency != accountCurrency) {
            val converted = CurrencyFormatter.convert(tx.amount, accountCurrency, targetCurrency)
            binding.tvDetailConvertedAmount.visibility = View.VISIBLE
            binding.tvDetailConvertedAmount.text = "(= $prefix${CurrencyFormatter.format(converted, targetCurrency)})"
        } else {
            binding.tvDetailConvertedAmount.visibility = View.GONE
        }

        // Bind other fields using dynamic CategoryEntity resolution
        val appearance = CategoryCatalog.resolveAppearance(
            context = requireContext(),
            categoryId = tx.categoryId,
            code = tx.category,
            type = tx.type,
            categoriesById = categories.associateBy { it.id },
            categoriesByTypeAndCode = CategoryCatalog.indexByTypeAndCode(categories)
        )
        binding.tvDetailCategory.text = if (appearance.isArchived) {
            "${appearance.displayName} (${getString(R.string.category_archived_tag)})"
        } else {
            appearance.displayName
        }
        binding.tvDetailNote.text = tx.note.ifEmpty { "Không có" }
        binding.tvDetailAccount.text = accountName
        binding.tvDetailTime.text = "${DateFormatter.formatTime(tx.dateMs)} • ${DateFormatter.formatDate(tx.dateMs)}"

        // SMS Badge
        binding.layoutDetailSms.visibility = if (tx.isSmsSynced) View.VISIBLE else View.GONE
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
