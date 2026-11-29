package com.financier.app.ui.budget

import android.app.Dialog
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import androidx.lifecycle.lifecycleScope
import com.financier.app.R
import com.financier.app.common.CategoryCatalog
import com.financier.app.common.MoneyValidator
import com.financier.app.common.ScreenSecurityHelper
import com.financier.app.common.SessionManager
import com.financier.app.data.local.AppDatabase
import com.financier.app.data.local.entity.CategoryEntity
import com.financier.app.databinding.DialogAddBudgetBinding
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class AddBudgetDialog(
    private val currency: String = "VND",
    private val onSave: (categoryCode: String, categoryId: Long?, limit: Double) -> Unit
) : BottomSheetDialogFragment() {

    private var _binding: DialogAddBudgetBinding? = null
    private val binding get() = _binding!!
    private var availableCategories: List<CategoryEntity> = emptyList()

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog =
        ScreenSecurityHelper.secure(super.onCreateDialog(savedInstanceState))

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = DialogAddBudgetBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val ctx = requireContext()
        binding.tilAmount.prefixText = if (currency == "USD") "$ " else "₫ "

        val userId = SessionManager.getUserId(ctx)
        val db = AppDatabase.getDatabase(ctx)
        lifecycleScope.launch(Dispatchers.IO) {
            CategoryCatalog.ensureDefaultsForUser(db.categoryDao(), userId, ctx)
            val cats = db.categoryDao().getActiveCategoriesByTypeSync(userId, "EXPENSE")
                .filter { !it.code.equals("transfer", ignoreCase = true) }
            withContext(Dispatchers.Main) {
                if (!isAdded || _binding == null) return@withContext
                availableCategories = cats
                val names = cats.map { it.name }
                val adapter = ArrayAdapter(ctx, android.R.layout.simple_dropdown_item_1line, names)
                binding.dropdownCategory.setAdapter(adapter)
            }
        }

        binding.btnSaveBudget.setOnClickListener {
            val selectedName = binding.dropdownCategory.text?.toString().orEmpty()
            val selectedCategory = availableCategories.firstOrNull { it.name == selectedName }
            val amountStr = binding.etAmount.text?.toString()?.trim().orEmpty()
            val validAmount = MoneyValidator.parsePositiveAmountString(amountStr, currency)

            if (selectedCategory == null) {
                binding.tilCategory.error = getString(R.string.budget_select_category_error)
                return@setOnClickListener
            }
            binding.tilCategory.error = null
            if (validAmount == null) {
                binding.tilAmount.error = getString(R.string.error_invalid_amount, currency)
                return@setOnClickListener
            }

            binding.tilAmount.error = null
            onSave(selectedCategory.code, selectedCategory.id, validAmount.toDouble())
            dismiss()
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
