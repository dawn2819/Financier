package com.financier.app.ui.transactions

import android.graphics.Color
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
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
    private var categoriesSnapshot: List<CategoryEntity> = emptyList()
    private var recyclerViewRef: RecyclerView? = null

    var actionsEnabled = false

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        super.onAttachedToRecyclerView(recyclerView)
        recyclerViewRef = recyclerView
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        super.onDetachedFromRecyclerView(recyclerView)
        recyclerViewRef = null
    }

    // Only refresh visible date headers when list membership changes after initial load.
    override fun onCurrentListChanged(previousList: MutableList<TransactionEntity>, currentList: MutableList<TransactionEntity>) {
        super.onCurrentListChanged(previousList, currentList)
        if (previousList.isEmpty() || currentList.isEmpty()) return
        val lm = recyclerViewRef?.layoutManager as? LinearLayoutManager ?: return
        val first = lm.findFirstVisibleItemPosition().coerceAtLeast(0)
        val last = lm.findLastVisibleItemPosition().coerceAtLeast(first)
        val count = (last - first + 2).coerceAtMost(currentList.size - first)
        if (count > 0) {
            notifyItemRangeChanged(first, count, PAYLOAD_DATE_HEADER)
        }
    }

    fun updateAccountCurrencyMap(map: Map<Long, String>) {
        if (map == accountCurrencyMap) return
        accountCurrencyMap = map
        notifyDataSetChanged()
    }

    fun updateDisplayCurrency(newCurrency: String) {
        if (newCurrency == currency) return
        currency = newCurrency
        notifyDataSetChanged()
    }

    fun updateCategories(categories: List<CategoryEntity>) {
        if (categories == categoriesSnapshot) return
        categoriesSnapshot = categories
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

    private fun startsDateGroup(position: Int): Boolean {
        val item = getItem(position)
        return position == 0 ||
            DateFormatter.formatDate(getItem(position - 1).dateMs) != DateFormatter.formatDate(item.dateMs)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(getItem(position), startsDateGroup(position))
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int, payloads: MutableList<Any>) {
        if (payloads.contains(PAYLOAD_DATE_HEADER)) {
            holder.bindDateHeader(getItem(position), startsDateGroup(position))
        } else {
            super.onBindViewHolder(holder, position, payloads)
        }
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
            binding.root.setOnLongClickListener { view ->
                val pos = bindingAdapterPosition
                if (!actionsEnabled || pos == RecyclerView.NO_POSITION) return@setOnLongClickListener false
                val item = getItem(pos)
                val canEdit = !item.isSmsSynced && item.linkType == null
                val canDelete = item.linkType == null || item.linkType == com.financier.app.data.repository.LedgerRepository.LINK_P2P_SENT
                if (!canEdit && !canDelete) {
                    android.widget.Toast.makeText(
                        view.context,
                        R.string.transaction_immutable_error,
                        android.widget.Toast.LENGTH_SHORT
                    ).show()
                    return@setOnLongClickListener true
                }
                android.widget.PopupMenu(view.context, view).apply {
                    if (canEdit) {
                        menu.add(0, 1, 0, binding.btnEdit.contentDescription ?: view.context.getString(R.string.edit_transaction))
                    }
                    if (canDelete) {
                        menu.add(0, 2, 1, binding.btnDelete.contentDescription ?: view.context.getString(R.string.delete))
                    }
                    setOnMenuItemClickListener {
                        if (it.itemId == 1) onEditClick(item) else onDeleteClick(item)
                        true
                    }
                }.show()
                true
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

        fun bindDateHeader(item: TransactionEntity, startsDateGroup: Boolean) {
            binding.tvTransactionDate.text = DateFormatter.formatDate(item.dateMs)
            binding.tvTransactionDate.visibility = if (startsDateGroup) android.view.View.VISIBLE else android.view.View.GONE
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
            bindDateHeader(item, startsDateGroup)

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
        private const val PAYLOAD_DATE_HEADER = "payload_date_header"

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
