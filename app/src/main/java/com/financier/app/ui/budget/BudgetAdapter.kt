package com.financier.app.ui.budget

import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.financier.app.R
import com.financier.app.common.CurrencyFormatter
import com.financier.app.data.repository.BudgetAlertManager
import com.financier.app.databinding.ItemBudgetBinding

class BudgetAdapter(
    private val onDeleteClick: (BudgetItem) -> Unit
) : ListAdapter<BudgetItem, BudgetAdapter.ViewHolder>(DIFF) {

    var currency: String = "VND"
        set(value) {
            if (field == value) return
            field = value
            if (itemCount > 0) notifyItemRangeChanged(0, itemCount, PAYLOAD_CURRENCY)
        }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemBudgetBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) = holder.bind(getItem(position))

    override fun onBindViewHolder(holder: ViewHolder, position: Int, payloads: MutableList<Any>) {
        if (payloads.contains(PAYLOAD_CURRENCY)) {
            holder.bind(getItem(position))
        } else {
            super.onBindViewHolder(holder, position, payloads)
        }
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
            val displayName = if (item.isArchived) {
                "${item.categoryDisplayName} (${ctx.getString(R.string.category_archived_tag)})"
            } else {
                item.categoryDisplayName
            }

            val monogramInitial = item.categoryDisplayName.trim()
                .firstOrNull()?.uppercaseChar()?.toString() ?: "B"
            binding.tvCategoryMonogram.text = monogramInitial
            binding.tvCategoryName.text = displayName

            val baseSubtitle = ctx.getString(
                R.string.budget_spent_of,
                CurrencyFormatter.format(item.spent, currency),
                CurrencyFormatter.format(item.convertedLimit, currency)
            )
            val isNearOrOver = item.alertLevel >= BudgetAlertManager.THRESHOLD_EARLY
            val errorColor = ContextCompat.getColor(ctx, R.color.error)
            val primaryColor = ContextCompat.getColor(ctx, R.color.primary)

            binding.tvSpentOfLimit.text = when {
                item.overageAmount > 0.0 -> {
                    val alertSuffix = " · ${
                        ctx.getString(
                            R.string.budget_over_by,
                            CurrencyFormatter.formatShort(item.overageAmount, currency)
                        )
                    }"
                    buildAlertSubtitle(baseSubtitle, alertSuffix, errorColor)
                }
                item.alertLevel >= BudgetAlertManager.THRESHOLD_LIMIT -> {
                    buildAlertSubtitle(baseSubtitle, ctx.getString(R.string.budget_near_limit_inline), errorColor)
                }
                isNearOrOver -> {
                    buildAlertSubtitle(baseSubtitle, ctx.getString(R.string.budget_near_limit_inline), errorColor)
                }
                else -> baseSubtitle
            }

            binding.tvPercentage.text = "${item.percentage}%"
            binding.progressBudget.progress = item.progressPercent

            val indicatorColor = if (isNearOrOver) {
                errorColor
            } else {
                ContextCompat.getColor(ctx, R.color.sakura_accent)
            }
            val pctColor = if (isNearOrOver) errorColor else primaryColor

            binding.progressBudget.setIndicatorColor(indicatorColor)
            binding.tvPercentage.setTextColor(pctColor)
            binding.tvCategoryMonogram.setBackgroundResource(
                if (isNearOrOver) R.drawable.bg_canva_circle_error else R.drawable.bg_canva_circle_monogram_rose
            )
            binding.tvCategoryMonogram.setTextColor(if (isNearOrOver) errorColor else primaryColor)
        }

        private fun buildAlertSubtitle(base: String, suffix: String, color: Int): CharSequence {
            return SpannableStringBuilder(base).apply {
                val start = length
                append(suffix)
                setSpan(ForegroundColorSpan(color), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(StyleSpan(Typeface.BOLD), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
    }

    companion object {
        private const val PAYLOAD_CURRENCY = "payload_currency"

        private val DIFF = object : DiffUtil.ItemCallback<BudgetItem>() {
            override fun areItemsTheSame(a: BudgetItem, b: BudgetItem) = a.budget.id == b.budget.id
            override fun areContentsTheSame(a: BudgetItem, b: BudgetItem) = a == b
        }
    }
}
