package com.financier.app.ui.transactions

import android.app.Dialog
import android.content.res.ColorStateList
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
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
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
import com.google.android.material.shape.CornerFamily
import com.google.android.material.shape.MaterialShapeDrawable
import com.google.android.material.shape.ShapeAppearanceModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ManageCategoriesBottomSheet : BottomSheetDialogFragment() {

    private var _binding: DialogManageCategoriesBinding? = null
    private val binding get() = _binding!!
    private var selectedType = "EXPENSE"
    private lateinit var adapter: CategoryListAdapter

    companion object {
        const val REQUEST_CATEGORIES_CHANGED = "manage_categories_changed"
        private const val ARG_INITIAL_TYPE = "arg_initial_type"
        private const val STATE_SELECTED_TYPE = "state_selected_type"

        fun newInstance(initialType: String = "EXPENSE"): ManageCategoriesBottomSheet {
            return ManageCategoriesBottomSheet().apply {
                arguments = Bundle().apply {
                    putString(
                        ARG_INITIAL_TYPE,
                        if (initialType.equals("INCOME", ignoreCase = true)) "INCOME" else "EXPENSE"
                    )
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val raw = savedInstanceState?.getString(STATE_SELECTED_TYPE)
            ?: arguments?.getString(ARG_INITIAL_TYPE)
            ?: "EXPENSE"
        selectedType = if (raw.equals("INCOME", ignoreCase = true)) "INCOME" else "EXPENSE"
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_SELECTED_TYPE, selectedType)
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
        val ctx = context ?: return
        val isExpense = type == "EXPENSE"
        val primaryColor = ContextCompat.getColor(ctx, R.color.primary)
        val onPrimaryColor = ContextCompat.getColor(ctx, R.color.on_primary)
        val inactiveColor = ContextCompat.getColor(ctx, R.color.on_surface_variant)

        if (isExpense) {
            binding.btnTabExpense.backgroundTintList = ColorStateList.valueOf(primaryColor)
            binding.btnTabExpense.setTextColor(onPrimaryColor)
            binding.btnTabIncome.backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
            binding.btnTabIncome.setTextColor(inactiveColor)
        } else {
            binding.btnTabIncome.backgroundTintList = ColorStateList.valueOf(primaryColor)
            binding.btnTabIncome.setTextColor(onPrimaryColor)
            binding.btnTabExpense.backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
            binding.btnTabExpense.setTextColor(inactiveColor)
        }
        loadCategories()
    }

    private fun loadCategories() {
        val appCtx = requireContext().applicationContext
        val userId = SessionManager.getUserId(appCtx)
        if (userId <= 0L) return
        val typeToLoad = selectedType
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            val db = AppDatabase.getDatabase(appCtx)
            CategoryCatalog.ensureDefaultsForUser(db.categoryDao(), userId, appCtx)
            val list = db.categoryDao().getAllCategoriesByTypeSync(userId, typeToLoad)
                .filter { !it.code.equals("transfer", ignoreCase = true) }
            withContext(Dispatchers.Main) {
                if (isAdded && _binding != null && selectedType == typeToLoad) {
                    adapter.submitList(list)
                }
            }
        }
    }

    private fun notifyCategoriesChanged() {
        if (!isAdded) return
        parentFragmentManager.setFragmentResult(REQUEST_CATEGORIES_CHANGED, Bundle.EMPTY)
        parentFragmentManager.setFragmentResult("financier_ledger_changed", Bundle.EMPTY)
    }

    private fun showCreateCategoryDialog() {
        val ctx = context ?: return
        val appCtx = ctx.applicationContext
        val userId = SessionManager.getUserId(appCtx)
        if (!SessionManager.isSessionUnlocked(appCtx) || userId <= 0L) {
            Toast.makeText(appCtx, R.string.p2p_session_locked_error, Toast.LENGTH_SHORT).show()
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
                        Toast.makeText(appCtx, R.string.category_name_required, Toast.LENGTH_SHORT).show()
                        return@setPositiveButton
                    }
                    val iconKey = iconChoices[spinnerIcon.selectedItemPosition.coerceIn(0, iconChoices.lastIndex)].key
                    val colorHex = colors[spinnerColor.selectedItemPosition.coerceIn(0, colors.lastIndex)]
                    val typeForCreate = selectedType
                    viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                        val outcome = LedgerRepository.createCategory(
                            db = AppDatabase.getDatabase(appCtx),
                            userId = userId,
                            name = name,
                            type = typeForCreate,
                            iconKey = iconKey,
                            colorHex = colorHex
                        )
                        withContext(Dispatchers.Main) {
                            if (!isAdded || _binding == null) return@withContext
                            when (outcome) {
                                is LedgerRepository.CategoryOpResult.Success -> {
                                    loadCategories()
                                    notifyCategoriesChanged()
                                }
                                LedgerRepository.CategoryOpResult.DuplicateNameOrCode ->
                                    Toast.makeText(appCtx, R.string.category_duplicate_error, Toast.LENGTH_SHORT).show()
                                else ->
                                    Toast.makeText(appCtx, R.string.category_name_required, Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                }
                .setNegativeButton(R.string.cancel, null)
        )
    }

    private fun showRenameDialog(cat: CategoryEntity) {
        val ctx = context ?: return
        val appCtx = ctx.applicationContext
        val userId = SessionManager.getUserId(appCtx)
        if (!SessionManager.isSessionUnlocked(appCtx) || userId <= 0L) return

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
                        Toast.makeText(appCtx, R.string.category_name_required, Toast.LENGTH_SHORT).show()
                        return@setPositiveButton
                    }
                    viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                        val outcome = LedgerRepository.renameOrUpdateCategory(
                            db = AppDatabase.getDatabase(appCtx),
                            userId = userId,
                            categoryId = cat.id,
                            newName = newName
                        )
                        withContext(Dispatchers.Main) {
                            if (!isAdded || _binding == null) return@withContext
                            when (outcome) {
                                is LedgerRepository.CategoryOpResult.Success -> {
                                    loadCategories()
                                    notifyCategoriesChanged()
                                }
                                LedgerRepository.CategoryOpResult.DuplicateNameOrCode ->
                                    Toast.makeText(appCtx, R.string.category_duplicate_error, Toast.LENGTH_SHORT).show()
                                else -> Unit
                            }
                        }
                    }
                }
                .setNegativeButton(R.string.cancel, null)
        )
    }

    private fun toggleArchive(cat: CategoryEntity) {
        val appCtx = requireContext().applicationContext
        val userId = SessionManager.getUserId(appCtx)
        if (!SessionManager.isSessionUnlocked(appCtx) || userId <= 0L) return
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            LedgerRepository.setCategoryArchived(
                db = AppDatabase.getDatabase(appCtx),
                userId = userId,
                categoryId = cat.id,
                archived = !cat.isArchived
            )
            withContext(Dispatchers.Main) {
                if (isAdded && _binding != null) {
                    loadCategories()
                    notifyCategoriesChanged()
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
    ) : ListAdapter<CategoryEntity, CategoryListAdapter.VH>(DIFF) {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val b = ItemManageCategoryBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return VH(b)
        }

        override fun onBindViewHolder(holder: VH, position: Int) = holder.bind(getItem(position))

        companion object {
            private val DIFF = object : DiffUtil.ItemCallback<CategoryEntity>() {
                override fun areItemsTheSame(a: CategoryEntity, b: CategoryEntity) = a.id == b.id
                override fun areContentsTheSame(a: CategoryEntity, b: CategoryEntity) = a == b
            }
        }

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
                binding.ivCatIcon.setColorFilter(ContextCompat.getColor(ctx, R.color.primary))

                binding.btnArchiveToggle.text = ctx.getString(
                    if (item.isArchived) R.string.category_restore_action else R.string.category_archive_action
                )
                binding.btnRename.setOnClickListener { onRenameClick(item) }
                binding.btnArchiveToggle.setOnClickListener { onArchiveToggleClick(item) }
            }
        }
    }
}
