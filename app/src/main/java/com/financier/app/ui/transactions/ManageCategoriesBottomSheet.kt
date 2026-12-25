package com.financier.app.ui.transactions

import android.app.Dialog
import android.graphics.Color
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.financier.app.R
import com.financier.app.common.CategoryCatalog
import com.financier.app.common.ScreenSecurityHelper
import com.financier.app.common.SessionManager
import com.financier.app.data.local.AppDatabase
import com.financier.app.data.local.entity.CategoryEntity
import com.financier.app.data.repository.LedgerRepository
import com.financier.app.databinding.DialogManageCategoriesBinding
import com.financier.app.databinding.ItemManageCategoryBinding
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ManageCategoriesBottomSheet(
    private val initialType: String = "EXPENSE",
    private val onCategoriesChanged: (() -> Unit)? = null
) : BottomSheetDialogFragment() {

    private var _binding: DialogManageCategoriesBinding? = null
    private val binding get() = _binding!!
    private var selectedType = if (initialType.equals("INCOME", true)) "INCOME" else "EXPENSE"
    private lateinit var adapter: CategoryListAdapter

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog =
        ScreenSecurityHelper.secure(super.onCreateDialog(savedInstanceState))

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = DialogManageCategoriesBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        adapter = CategoryListAdapter(
            onRenameClick = { cat -> showRenameDialog(cat) },
            onArchiveToggleClick = { cat -> toggleArchive(cat) }
        )
        binding.rvManageCategories.layoutManager = LinearLayoutManager(requireContext())
        binding.rvManageCategories.adapter = adapter

        binding.btnTabExpense.setOnClickListener { switchTab("EXPENSE") }
        binding.btnTabIncome.setOnClickListener { switchTab("INCOME") }
        binding.btnAddCategory.setOnClickListener { showCreateCategoryDialog() }

        switchTab(selectedType)
    }

    private fun switchTab(type: String) {
        selectedType = type
        val isExpense = type == "EXPENSE"
        if (isExpense) {
            binding.btnTabExpense.setBackgroundColor(resources.getColor(R.color.primary, null))
            binding.btnTabExpense.setTextColor(resources.getColor(R.color.on_primary, null))
            binding.btnTabIncome.setBackgroundColor(Color.TRANSPARENT)
            binding.btnTabIncome.setTextColor(resources.getColor(R.color.on_surface_variant, null))
        } else {
            binding.btnTabIncome.setBackgroundColor(resources.getColor(R.color.primary, null))
            binding.btnTabIncome.setTextColor(resources.getColor(R.color.on_primary, null))
            binding.btnTabExpense.setBackgroundColor(Color.TRANSPARENT)
            binding.btnTabExpense.setTextColor(resources.getColor(R.color.on_surface_variant, null))
        }
        loadCategories()
    }

    private fun loadCategories() {
        val ctx = requireContext()
        val userId = SessionManager.getUserId(ctx)
        if (userId <= 0L) return
        val db = AppDatabase.getDatabase(ctx)
        lifecycleScope.launch(Dispatchers.IO) {
            CategoryCatalog.ensureDefaultsForUser(db.categoryDao(), userId, ctx)
            val list = db.categoryDao().getAllCategoriesByTypeSync(userId, selectedType)
                .filter { !it.code.equals("transfer", ignoreCase = true) }
            withContext(Dispatchers.Main) {
                if (isAdded && _binding != null) {
                    adapter.submitList(list)
                }
            }
        }
    }

    private fun showCreateCategoryDialog() {
        val ctx = requireContext()
        val userId = SessionManager.getUserId(ctx)
        if (!SessionManager.isSessionUnlocked(ctx) || userId <= 0L) {
            Toast.makeText(ctx, R.string.p2p_session_locked_error, Toast.LENGTH_SHORT).show()
            return
        }

        val etName = EditText(ctx).apply {
            hint = getString(R.string.category_name_hint)
            maxLines = 1
        }
        val iconChoices = CategoryCatalog.ICON_CHOICES
        val iconLabels = iconChoices.map { it.key.replaceFirstChar { ch -> ch.uppercase() } }
        val spinnerIcon = Spinner(ctx).apply {
            this.adapter = ArrayAdapter(ctx, android.R.layout.simple_spinner_dropdown_item, iconLabels)
        }
        val colors = CategoryCatalog.COLOR_CHOICES
        val spinnerColor = Spinner(ctx).apply {
            this.adapter = ArrayAdapter(ctx, android.R.layout.simple_spinner_dropdown_item, colors)
        }

        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(56, 24, 56, 16)
            addView(etName)
            addView(spinnerIcon)
            addView(spinnerColor)
        }

        ScreenSecurityHelper.showSecure(
            MaterialAlertDialogBuilder(ctx)
                .setTitle(R.string.category_add_dialog_title)
                .setView(container)
                .setPositiveButton(R.string.save) { _, _ ->
                    val name = etName.text?.toString()?.trim().orEmpty()
                    if (name.isBlank()) {
                        Toast.makeText(ctx, R.string.category_name_required, Toast.LENGTH_SHORT).show()
                        return@setPositiveButton
                    }
                    val iconKey = iconChoices[spinnerIcon.selectedItemPosition.coerceIn(0, iconChoices.lastIndex)].key
                    val colorHex = colors[spinnerColor.selectedItemPosition.coerceIn(0, colors.lastIndex)]
                    lifecycleScope.launch(Dispatchers.IO) {
                        val outcome = LedgerRepository.createCategory(
                            db = AppDatabase.getDatabase(ctx),
                            userId = userId,
                            name = name,
                            type = selectedType,
                            iconKey = iconKey,
                            colorHex = colorHex
                        )
                        withContext(Dispatchers.Main) {
                            if (!isAdded) return@withContext
                            when (outcome) {
                                is LedgerRepository.CategoryOpResult.Success -> {
                                    loadCategories()
                                    onCategoriesChanged?.invoke()
                                    parentFragmentManager.setFragmentResult("financier_ledger_changed", Bundle.EMPTY)
                                }
                                LedgerRepository.CategoryOpResult.DuplicateNameOrCode ->
                                    Toast.makeText(ctx, R.string.category_duplicate_error, Toast.LENGTH_SHORT).show()
                                else ->
                                    Toast.makeText(ctx, R.string.category_name_required, Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                }
                .setNegativeButton(R.string.cancel, null)
        )
    }

    private fun showRenameDialog(cat: CategoryEntity) {
        val ctx = requireContext()
        val userId = SessionManager.getUserId(ctx)
        if (!SessionManager.isSessionUnlocked(ctx) || userId <= 0L) return

        val etName = EditText(ctx).apply {
            setText(cat.name)
            setSelection(cat.name.length)
            maxLines = 1
        }
        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(56, 24, 56, 16)
            addView(etName)
        }

        ScreenSecurityHelper.showSecure(
            MaterialAlertDialogBuilder(ctx)
                .setTitle(R.string.category_rename_action)
                .setView(container)
                .setPositiveButton(R.string.save) { _, _ ->
                    val newName = etName.text?.toString()?.trim().orEmpty()
                    if (newName.isBlank()) {
                        Toast.makeText(ctx, R.string.category_name_required, Toast.LENGTH_SHORT).show()
                        return@setPositiveButton
                    }
                    lifecycleScope.launch(Dispatchers.IO) {
                        val outcome = LedgerRepository.renameOrUpdateCategory(
                            db = AppDatabase.getDatabase(ctx),
                            userId = userId,
                            categoryId = cat.id,
                            newName = newName
                        )
                        withContext(Dispatchers.Main) {
                            if (!isAdded) return@withContext
                            when (outcome) {
                                is LedgerRepository.CategoryOpResult.Success -> {
                                    loadCategories()
                                    onCategoriesChanged?.invoke()
                                    parentFragmentManager.setFragmentResult("financier_ledger_changed", Bundle.EMPTY)
                                }
                                LedgerRepository.CategoryOpResult.DuplicateNameOrCode ->
                                    Toast.makeText(ctx, R.string.category_duplicate_error, Toast.LENGTH_SHORT).show()
                                else -> Unit
                            }
                        }
                    }
                }
                .setNegativeButton(R.string.cancel, null)
        )
    }

    private fun toggleArchive(cat: CategoryEntity) {
        val ctx = requireContext()
        val userId = SessionManager.getUserId(ctx)
        if (!SessionManager.isSessionUnlocked(ctx) || userId <= 0L) return
        lifecycleScope.launch(Dispatchers.IO) {
            LedgerRepository.setCategoryArchived(
                db = AppDatabase.getDatabase(ctx),
                userId = userId,
                categoryId = cat.id,
                archived = !cat.isArchived
            )
            withContext(Dispatchers.Main) {
                if (isAdded) {
                    loadCategories()
                    onCategoriesChanged?.invoke()
                    parentFragmentManager.setFragmentResult("financier_ledger_changed", Bundle.EMPTY)
                }
            }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    private class CategoryListAdapter(
        private val onRenameClick: (CategoryEntity) -> Unit,
        private val onArchiveToggleClick: (CategoryEntity) -> Unit
    ) : RecyclerView.Adapter<CategoryListAdapter.VH>() {

        private var items: List<CategoryEntity> = emptyList()

        fun submitList(list: List<CategoryEntity>) {
            items = list
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val b = ItemManageCategoryBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return VH(b)
        }

        override fun onBindViewHolder(holder: VH, position: Int) = holder.bind(items[position])
        override fun getItemCount() = items.size

        inner class VH(private val binding: ItemManageCategoryBinding) : RecyclerView.ViewHolder(binding.root) {
            fun bind(item: CategoryEntity) {
                val ctx = binding.root.context
                binding.tvCatName.text = item.name
                binding.tvCatStatus.text = if (item.isArchived) {
                    ctx.getString(R.string.category_archived_tag)
                } else if (item.isDefault) {
                    ctx.getString(R.string.category_default_tag)
                } else {
                    ctx.getString(R.string.category_custom_tag)
                }
                binding.ivCatIcon.setImageResource(CategoryCatalog.iconResForKey(item.iconKey))
                try {
                    val color = Color.parseColor(CategoryCatalog.validColorOrDefault(item.colorHex))
                    binding.ivCatIcon.setColorFilter(color)
                } catch (_: Exception) {}

                binding.btnArchiveToggle.text = ctx.getString(
                    if (item.isArchived) R.string.category_restore_action else R.string.category_archive_action
                )
                binding.btnRename.setOnClickListener { onRenameClick(item) }
                binding.btnArchiveToggle.setOnClickListener { onArchiveToggleClick(item) }
            }
        }
    }
}
