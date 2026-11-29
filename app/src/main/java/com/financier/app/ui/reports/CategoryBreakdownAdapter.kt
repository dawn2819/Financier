package com.financier.app.ui.reports

import android.graphics.Color
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.financier.app.common.CategoryCatalog
import com.financier.app.common.CurrencyFormatter
import com.financier.app.databinding.ItemCategoryBreakdownBinding

class CategoryBreakdownAdapter : RecyclerView.Adapter<CategoryBreakdownAdapter.ViewHolder>() {

    private var items: List<CategorySpending> = emptyList()

    var currency: String = "VND"
        set(value) {
            field = value
            notifyDataSetChanged()
        }

    fun submitList(list: List<CategorySpending>) {
        items = list
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemCategoryBreakdownBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) = holder.bind(items[position])
    override fun getItemCount() = items.size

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
            binding.tvPercentage.text = "${String.format("%.1f", item.percentage)}%"

            try {
                binding.viewColorDot.background?.mutate()?.setTint(getCachedColor(colorHex))
            } catch (_: Exception) {}
        }
    }
}
