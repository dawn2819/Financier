package com.financier.app.ui.reports

import android.graphics.Color
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.financier.app.common.CategoryCatalog
import com.financier.app.common.CurrencyFormatter
import com.financier.app.databinding.ItemCategoryBreakdownBinding
import kotlin.math.roundToInt

class CategoryBreakdownAdapter :
    ListAdapter<CategorySpending, CategoryBreakdownAdapter.ViewHolder>(DIFF_CALLBACK) {

    var currency: String = "VND"
        set(value) {
            if (field == value) return
            field = value
            if (itemCount > 0) notifyItemRangeChanged(0, itemCount, PAYLOAD_CURRENCY)
        }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemCategoryBreakdownBinding.inflate(LayoutInflater.from(parent.context), parent, false)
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

    private val colorCache = java.util.concurrent.ConcurrentHashMap<String, Int>()

    private fun getCachedColor(colorStr: String): Int {
        return colorCache.getOrPut(colorStr) { Color.parseColor(colorStr) }
    }

    inner class ViewHolder(private val binding: ItemCategoryBreakdownBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(item: CategorySpending) {
            val ctx = binding.root.context
            val fallback = CategoryCatalog.resolveAppearance(ctx, item.categoryId, item.category, "EXPENSE")
            val name = item.displayName.ifBlank { fallback.displayName }
            val colorHex = CategoryCatalog.validColorOrDefault(item.colorHex.ifBlank { fallback.colorHex })

            binding.tvCategoryName.text = name
            binding.tvAmount.text = CurrencyFormatter.formatShort(item.amount, currency)
            binding.tvPercentage.text = "${item.percentage.roundToInt()}%"

            binding.root.setOnClickListener {
                android.widget.Toast.makeText(
                    ctx,
                    "$name · ${CurrencyFormatter.format(item.amount, currency)}",
                    android.widget.Toast.LENGTH_SHORT
                ).show()
            }

            try {
                binding.viewColorDot.background?.mutate()?.setTint(getCachedColor(colorHex))
            } catch (_: Exception) {}
        }
    }

    companion object {
        private const val PAYLOAD_CURRENCY = "payload_currency"

        private val DIFF_CALLBACK = object : DiffUtil.ItemCallback<CategorySpending>() {
            override fun areItemsTheSame(a: CategorySpending, b: CategorySpending) =
                a.categoryId == b.categoryId && a.category == b.category

            override fun areContentsTheSame(a: CategorySpending, b: CategorySpending) = a == b
        }
    }
}
