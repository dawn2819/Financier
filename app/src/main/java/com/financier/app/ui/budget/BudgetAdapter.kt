package com.financier.app.ui.budget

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
import com.financier.app.data.repository.BudgetAlertManager
import com.financier.app.databinding.ItemBudgetBinding

class BudgetAdapter(
    private val onDeleteClick: (BudgetItem) -> Unit
) : ListAdapter<BudgetItem, BudgetAdapter.ViewHolder>(DIFF) {

    var currency: String = "VND"
        set(value) {
            field = value
            notifyDataSetChanged()
        }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemBudgetBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) = holder.bind(getItem(position))

    private val colorCache = java.util.concurrent.ConcurrentHashMap<String, Int>()

    private fun getCachedColor(colorStr: String): Int {
        return colorCache.getOrPut(colorStr) { Color.parseColor(colorStr) }
    }

    inner class ViewHolder(private val binding: ItemBudgetBinding) :
        RecyclerView.ViewHolder(binding.root) {

        init {
            binding.root.setOnLongClickListener {
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) {
                    onDeleteClick(getItem(pos))
                    true
                } else {
                    false
                }
            }
        }

        fun bind(item: BudgetItem) {
            val ctx = binding.root.context
            val iconRes = CategoryCatalog.iconResForKey(item.iconKey)
            val colorHex = CategoryCatalog.validColorOrDefault(item.colorHex)
            val displayName = if (item.isArchived) {
                "${item.categoryDisplayName} (${ctx.getString(R.string.category_archived_tag)})"
            } else {
                item.categoryDisplayName
            }

            binding.ivCategoryIcon.setImageResource(iconRes)
            binding.tvCategoryName.text = displayName
            binding.tvSpentOfLimit.text =
                "${CurrencyFormatter.formatShort(item.spent, currency)} / ${CurrencyFormatter.formatShort(item.budget.limitAmount, currency)}"

            val difference = item.budget.limitAmount - item.spent
            binding.tvRemainingAmount.text = when {
                item.overageAmount > 0.0 ->
                    ctx.getString(R.string.budget_over_by_alert, CurrencyFormatter.formatShort(item.overageAmount, currency))
                item.alertLevel >= BudgetAlertManager.THRESHOLD_LIMIT ->
                    ctx.getString(R.string.budget_status_limit_reached)
                item.alertLevel >= BudgetAlertManager.THRESHOLD_EARLY ->
                    ctx.getString(
                        R.string.budget_status_early_warning,
                        CurrencyFormatter.formatShort(difference.coerceAtLeast(0.0), currency)
                    )
                else ->
                    ctx.getString(R.string.budget_item_remaining, CurrencyFormatter.formatShort(difference.coerceAtLeast(0.0), currency))
            }

            binding.tvPercentage.text = "${item.percentage}%"
            binding.progressBudget.progress = item.progressPercent

            val indicatorColor = when {
                item.alertLevel >= BudgetAlertManager.THRESHOLD_LIMIT -> ContextCompat.getColor(ctx, R.color.error)
                item.alertLevel >= BudgetAlertManager.THRESHOLD_EARLY -> ContextCompat.getColor(ctx, R.color.warning)
                else -> ContextCompat.getColor(ctx, R.color.finance_income)
            }
            binding.progressBudget.setIndicatorColor(indicatorColor)
            binding.tvPercentage.setTextColor(indicatorColor)
            binding.tvRemainingAmount.setTextColor(indicatorColor)

            try {
                binding.ivCategoryIcon.setColorFilter(getCachedColor(colorHex))
            } catch (_: Exception) {}
        }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<BudgetItem>() {
            override fun areItemsTheSame(a: BudgetItem, b: BudgetItem) = a.budget.id == b.budget.id
            override fun areContentsTheSame(a: BudgetItem, b: BudgetItem) = a == b
        }
    }
}
