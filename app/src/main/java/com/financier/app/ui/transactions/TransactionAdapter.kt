package com.financier.app.ui.transactions

import android.graphics.Color
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.financier.app.R
import com.financier.app.common.CategoryCatalog
import com.financier.app.common.CurrencyFormatter
import com.financier.app.common.DateFormatter
import com.financier.app.data.local.entity.CategoryEntity
import com.financier.app.data.local.entity.TransactionEntity
import com.financier.app.databinding.ItemTransactionBinding
import java.util.Locale

class TransactionAdapter(
    private var currency: String,
    private var accountCurrencyMap: Map<Long, String> = emptyMap(),
    private val onItemClick: (TransactionEntity) -> Unit,
    private val onEditClick: (TransactionEntity) -> Unit,
    private val onDeleteClick: (TransactionEntity) -> Unit
) : ListAdapter<TransactionEntity, TransactionAdapter.ViewHolder>(DIFF_CALLBACK) {

    private var categoriesById: Map<Long, CategoryEntity> = emptyMap()
    private var categoriesByTypeAndCode: Map<String, CategoryEntity> = emptyMap()

    fun updateAccountCurrencyMap(map: Map<Long, String>) {
        accountCurrencyMap = map
        notifyDataSetChanged()
    }

    fun updateDisplayCurrency(newCurrency: String) {
        currency = newCurrency
        notifyDataSetChanged()
    }

    fun updateCategories(categories: List<CategoryEntity>) {
        categoriesById = categories.associateBy { it.id }
        categoriesByTypeAndCode = CategoryCatalog.indexByTypeAndCode(categories)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemTransactionBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val item = getItem(position)
        val startsDateGroup = position == 0 ||
            DateFormatter.formatDate(getItem(position - 1).dateMs) != DateFormatter.formatDate(item.dateMs)
        holder.bind(item, startsDateGroup)
    }

    private val colorCache = java.util.concurrent.ConcurrentHashMap<String, Int>()

    private fun getCachedColor(colorStr: String): Int {
        return colorCache.getOrPut(colorStr) { Color.parseColor(colorStr) }
    }

    inner class ViewHolder(private val binding: ItemTransactionBinding) :
        RecyclerView.ViewHolder(binding.root) {

        init {
            binding.root.setOnClickListener {
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) {
                    onItemClick(getItem(pos))
                }
            }
            binding.btnEdit.setOnClickListener {
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) {
                    onEditClick(getItem(pos))
                }
            }
            binding.btnDelete.setOnClickListener {
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) {
                    onDeleteClick(getItem(pos))
                }
            }
        }

        fun bind(item: TransactionEntity, startsDateGroup: Boolean) {
            val ctx = binding.root.context
            binding.ivSmsBadge.visibility = if (item.isSmsSynced) android.view.View.VISIBLE else android.view.View.GONE

            val appearance = CategoryCatalog.resolveAppearance(
                context = ctx,
                categoryId = item.categoryId,
                code = item.category,
                type = item.type,
                categoriesById = categoriesById,
                categoriesByTypeAndCode = categoriesByTypeAndCode
            )
            val categoryLabel = if (appearance.isArchived) {
                "${appearance.displayName} (${ctx.getString(R.string.category_archived_tag)})"
            } else {
                appearance.displayName
            }

            binding.tvTransactionName.text = item.note.ifEmpty { categoryLabel }
            binding.tvCategory.text = "$categoryLabel • ${DateFormatter.formatTime(item.dateMs)}"
            binding.tvTransactionDate.text = DateFormatter.formatDate(item.dateMs)
            binding.tvTransactionDate.visibility = if (startsDateGroup) android.view.View.VISIBLE else android.view.View.GONE

            val isIncome = item.type == "INCOME"
            val prefix = if (isIncome) "+" else "-"
            val amountColor = if (isIncome) {
                ContextCompat.getColor(ctx, R.color.finance_income)
            } else {
                ContextCompat.getColor(ctx, R.color.error)
            }

            val accountCurrency = accountCurrencyMap[item.accountId] ?: "VND"
            val displayAmount = CurrencyFormatter.convert(item.amount, accountCurrency, currency)

            binding.tvAmount.text = "$prefix${CurrencyFormatter.format(displayAmount, currency)}"
            binding.tvAmount.setTextColor(amountColor)

            try {
                binding.ivCategoryIcon.setBackgroundColor(getCachedColor(appearance.colorHex + "33"))
                binding.ivCategoryIcon.setColorFilter(getCachedColor(appearance.colorHex))
            } catch (_: Exception) {}

            binding.ivCategoryIcon.setImageResource(appearance.iconRes)
        }
    }

    companion object {
        private val DIFF_CALLBACK = object : DiffUtil.ItemCallback<TransactionEntity>() {
            override fun areItemsTheSame(a: TransactionEntity, b: TransactionEntity) = a.id == b.id
            override fun areContentsTheSame(a: TransactionEntity, b: TransactionEntity) = a == b
        }

        fun getCategoryInfo(ctx: android.content.Context, category: String): Triple<Int, String, String> {
            val appearance = CategoryCatalog.resolveAppearance(ctx, null, category, null)
            return Triple(appearance.iconRes, appearance.displayName, appearance.colorHex)
        }

        fun formatTime(ms: Long): String = DateFormatter.formatTime(ms)

        fun formatDate(ms: Long): String = DateFormatter.formatDate(ms)
    }
}
