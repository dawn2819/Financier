package com.financier.app.ui.transactions

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.paging.PagingDataAdapter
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
import com.financier.app.data.repository.LedgerRepository
import com.financier.app.databinding.ItemTransactionBinding
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Shared metadata state and date-group header computation reused by both
 * [TransactionAdapter] (Dashboard recent list) and [TransactionPagingAdapter] (Transactions history).
 */
internal class TransactionDisplayState(
    initialCurrency: String,
    initialAccountCurrencyMap: Map<Long, String>
) {
    var currency: String = initialCurrency
        private set
    var accountCurrencyMap: Map<Long, String> = initialAccountCurrencyMap
        private set
    var categoriesById: Map<Long, CategoryEntity> = emptyMap()
        private set
    var categoriesByTypeAndCode: Map<String, CategoryEntity> = emptyMap()
        private set
    private var categoriesSnapshot: List<CategoryEntity> = emptyList()

    fun updateAccountCurrencyMap(map: Map<Long, String>): Boolean {
        if (map == accountCurrencyMap) return false
        accountCurrencyMap = map
        return true
    }

    fun updateDisplayCurrency(newCurrency: String): Boolean {
        if (newCurrency == currency) return false
        currency = newCurrency
        return true
    }

    fun updateCategories(categories: List<CategoryEntity>): Boolean {
        if (categories == categoriesSnapshot) return false
        categoriesSnapshot = categories
        categoriesById = categories.associateBy { it.id }
        categoriesByTypeAndCode = CategoryCatalog.indexByTypeAndCode(categories)
        return true
    }
}

class TransactionViewHolder internal constructor(
    private val binding: ItemTransactionBinding,
    private val state: TransactionDisplayState,
    private val actionsEnabled: Boolean,
    private val itemProvider: (Int) -> TransactionEntity?,
    private val onItemClick: (TransactionEntity) -> Unit,
    private val onEditClick: (TransactionEntity) -> Unit,
    private val onDeleteClick: (TransactionEntity) -> Unit
) : RecyclerView.ViewHolder(binding.root) {

    private val standaloneGapPx = (binding.root.resources.displayMetrics.density * 8f + 0.5f).toInt()

    init {
        binding.cardTransaction.setOnClickListener {
            val pos = bindingAdapterPosition
            if (pos != RecyclerView.NO_POSITION) {
                itemProvider(pos)?.let(onItemClick)
            }
        }
        binding.cardTransaction.setOnLongClickListener { view ->
            val pos = bindingAdapterPosition
            if (!actionsEnabled || pos == RecyclerView.NO_POSITION) return@setOnLongClickListener false
            val item = itemProvider(pos) ?: return@setOnLongClickListener false
            val canEdit = !item.isSmsSynced && item.linkType == null
            val canDelete = item.linkType == null || item.linkType == LedgerRepository.LINK_P2P_SENT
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
                    menu.add(0, 1, 0, view.context.getString(R.string.edit_transaction))
                }
                if (canDelete) {
                    menu.add(0, 2, 1, view.context.getString(R.string.delete))
                }
                setOnMenuItemClickListener {
                    if (it.itemId == 1) onEditClick(item) else onDeleteClick(item)
                    true
                }
            }.show()
            true
        }
    }

    fun bindGroupChrome(
        item: TransactionEntity,
        startsDateGroup: Boolean,
        endsDateGroup: Boolean,
        showDateHeaders: Boolean = true
    ) {
        if (!showDateHeaders) {
            binding.tvTransactionDate.visibility = View.GONE
            binding.cardTransaction.setBackgroundResource(R.drawable.bg_tx_group_single)
            binding.viewDivider.visibility = View.GONE
        } else {
            binding.tvTransactionDate.text = DateFormatter.formatDate(item.dateMs)
            binding.tvTransactionDate.visibility = if (startsDateGroup) View.VISIBLE else View.GONE

            val cardBgRes = when {
                startsDateGroup && endsDateGroup -> R.drawable.bg_tx_group_single
                startsDateGroup -> R.drawable.bg_tx_group_top
                endsDateGroup -> R.drawable.bg_tx_group_bottom
                else -> R.drawable.bg_tx_group_middle
            }
            binding.cardTransaction.setBackgroundResource(cardBgRes)
            binding.viewDivider.visibility = if (endsDateGroup) View.GONE else View.VISIBLE
        }

        val lp = binding.cardTransaction.layoutParams as? ViewGroup.MarginLayoutParams
        if (lp != null) {
            val targetBottomMargin = if (showDateHeaders) 0 else standaloneGapPx
            if (lp.bottomMargin != targetBottomMargin) {
                lp.bottomMargin = targetBottomMargin
                binding.cardTransaction.layoutParams = lp
            }
        }
    }

    fun bindMonogram(isIncome: Boolean, displayTitle: String, categoryLabel: String) {
        val ctx = binding.root.context
        val trimmedTitle = displayTitle.trim()
        val initialChar = trimmedTitle.firstOrNull { it.isLetterOrDigit() }
            ?: trimmedTitle.firstOrNull()
            ?: categoryLabel.trim().firstOrNull { it.isLetterOrDigit() }
            ?: 'T'
        binding.tvCategoryMonogram.text = initialChar.uppercaseChar().toString()
        binding.tvCategoryMonogram.backgroundTintList = null
        binding.tvCategoryMonogram.setBackgroundResource(
            if (isIncome) R.drawable.bg_canva_circle_mint else R.drawable.bg_canva_circle_monogram_rose
        )
        binding.tvCategoryMonogram.setTextColor(
            ContextCompat.getColor(ctx, if (isIncome) R.color.finance_income else R.color.primary)
        )
    }

    fun bind(
        item: TransactionEntity,
        startsDateGroup: Boolean,
        endsDateGroup: Boolean,
        showDateHeaders: Boolean = true
    ) {
        val ctx = binding.root.context
        binding.ivSmsBadge.visibility = if (item.isSmsSynced) View.VISIBLE else View.GONE

        val appearance = CategoryCatalog.resolveAppearance(
            context = ctx,
            categoryId = item.categoryId,
            code = item.category,
            type = item.type,
            categoriesById = state.categoriesById,
            categoriesByTypeAndCode = state.categoriesByTypeAndCode
        )
        val categoryLabel = if (appearance.isArchived) {
            "${appearance.displayName} (${ctx.getString(R.string.category_archived_tag)})"
        } else {
            appearance.displayName
        }

        val displayTitle = item.note.ifBlank { categoryLabel }
        binding.tvTransactionName.text = displayTitle
        binding.tvCategory.text = "$categoryLabel · ${TransactionAdapter.formatDayMonth(item.dateMs)}"
        bindGroupChrome(item, startsDateGroup, endsDateGroup, showDateHeaders)

        val isIncome = item.type == "INCOME"
        val prefix = if (isIncome) "+" else "-"
        val amountColor = ContextCompat.getColor(
            ctx,
            if (isIncome) R.color.finance_income else R.color.error
        )

        val accountCurrency = state.accountCurrencyMap[item.accountId] ?: "VND"
        val displayCurrency = state.currency
        val displayAmount = CurrencyFormatter.convert(item.amount, accountCurrency, displayCurrency)

        binding.tvAmount.text = "$prefix${CurrencyFormatter.format(displayAmount, displayCurrency)}"
        binding.tvAmount.setTextColor(amountColor)

        bindMonogram(isIncome, displayTitle, categoryLabel)
    }

    companion object {
        internal const val PAYLOAD_DATE_HEADER = "payload_date_header"
        internal const val PAYLOAD_METADATA = "payload_metadata"

        val DIFF_CALLBACK = object : DiffUtil.ItemCallback<TransactionEntity>() {
            override fun areItemsTheSame(a: TransactionEntity, b: TransactionEntity) = a.id == b.id
            override fun areContentsTheSame(a: TransactionEntity, b: TransactionEntity) = a == b
        }

        internal fun startsDateGroup(item: TransactionEntity, prevItem: TransactionEntity?): Boolean =
            prevItem == null || !DateFormatter.isSameLocalDay(prevItem.dateMs, item.dateMs)

        internal fun endsDateGroup(item: TransactionEntity, nextItem: TransactionEntity?): Boolean =
            nextItem == null || !DateFormatter.isSameLocalDay(item.dateMs, nextItem.dateMs)
    }
}

class TransactionAdapter(
    currency: String,
    accountCurrencyMap: Map<Long, String> = emptyMap(),
    showDateHeaders: Boolean = true,
    private val onItemClick: (TransactionEntity) -> Unit,
    private val onEditClick: (TransactionEntity) -> Unit,
    private val onDeleteClick: (TransactionEntity) -> Unit
) : ListAdapter<TransactionEntity, TransactionViewHolder>(TransactionViewHolder.DIFF_CALLBACK) {

    private val state = TransactionDisplayState(currency, accountCurrencyMap)
    private var recyclerViewRef: RecyclerView? = null

    var actionsEnabled = false

    var showDateHeaders: Boolean = showDateHeaders
        set(value) {
            if (field == value) return
            field = value
            if (itemCount > 0) {
                val rv = recyclerViewRef
                if (rv != null) {
                    rv.post {
                        if (recyclerViewRef === rv && !rv.isComputingLayout && itemCount > 0) {
                            notifyItemRangeChanged(0, itemCount, TransactionViewHolder.PAYLOAD_DATE_HEADER)
                        }
                    }
                } else {
                    notifyItemRangeChanged(0, itemCount, TransactionViewHolder.PAYLOAD_DATE_HEADER)
                }
            }
        }

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        super.onAttachedToRecyclerView(recyclerView)
        recyclerViewRef = recyclerView
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        super.onDetachedFromRecyclerView(recyclerView)
        if (recyclerViewRef === recyclerView) {
            recyclerViewRef = null
        }
    }

    override fun onCurrentListChanged(previousList: MutableList<TransactionEntity>, currentList: MutableList<TransactionEntity>) {
        super.onCurrentListChanged(previousList, currentList)
        if (!showDateHeaders || previousList.isEmpty() || currentList.isEmpty()) return
        val rv = recyclerViewRef ?: return
        val lm = rv.layoutManager as? LinearLayoutManager ?: return
        val first = lm.findFirstVisibleItemPosition().coerceAtLeast(0)
        val last = lm.findLastVisibleItemPosition().coerceAtLeast(first)
        val count = (last - first + 2).coerceAtMost(currentList.size - first)
        if (count > 0) {
            rv.post {
                if (recyclerViewRef === rv && !rv.isComputingLayout && itemCount > first) {
                    val safeCount = count.coerceAtMost(itemCount - first)
                    if (safeCount > 0) {
                        notifyItemRangeChanged(first, safeCount, TransactionViewHolder.PAYLOAD_DATE_HEADER)
                    }
                }
            }
        }
    }

    fun updateAccountCurrencyMap(map: Map<Long, String>) {
        if (state.updateAccountCurrencyMap(map) && itemCount > 0) {
            notifyItemRangeChanged(0, itemCount, TransactionViewHolder.PAYLOAD_METADATA)
        }
    }

    fun updateDisplayCurrency(newCurrency: String) {
        if (state.updateDisplayCurrency(newCurrency) && itemCount > 0) {
            notifyItemRangeChanged(0, itemCount, TransactionViewHolder.PAYLOAD_METADATA)
        }
    }

    fun updateCategories(categories: List<CategoryEntity>) {
        if (state.updateCategories(categories) && itemCount > 0) {
            notifyItemRangeChanged(0, itemCount, TransactionViewHolder.PAYLOAD_METADATA)
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): TransactionViewHolder {
        val binding = ItemTransactionBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return TransactionViewHolder(
            binding = binding,
            state = state,
            actionsEnabled = actionsEnabled,
            itemProvider = { pos -> if (pos in 0 until itemCount) getItem(pos) else null },
            onItemClick = onItemClick,
            onEditClick = onEditClick,
            onDeleteClick = onDeleteClick
        )
    }

    private fun startsDateGroupAt(position: Int, item: TransactionEntity): Boolean {
        val prev = if (position > 0) getItem(position - 1) else null
        return TransactionViewHolder.startsDateGroup(item, prev)
    }

    private fun endsDateGroupAt(position: Int, item: TransactionEntity): Boolean {
        val next = if (position + 1 < itemCount) getItem(position + 1) else null
        return TransactionViewHolder.endsDateGroup(item, next)
    }

    override fun onBindViewHolder(holder: TransactionViewHolder, position: Int) {
        val item = getItem(position)
        holder.bind(item, startsDateGroupAt(position, item), endsDateGroupAt(position, item), showDateHeaders)
    }

    override fun onBindViewHolder(holder: TransactionViewHolder, position: Int, payloads: MutableList<Any>) {
        val item = getItem(position)
        when {
            payloads.contains(TransactionViewHolder.PAYLOAD_METADATA) ->
                holder.bind(item, startsDateGroupAt(position, item), endsDateGroupAt(position, item), showDateHeaders)
            payloads.contains(TransactionViewHolder.PAYLOAD_DATE_HEADER) ->
                holder.bindGroupChrome(item, startsDateGroupAt(position, item), endsDateGroupAt(position, item), showDateHeaders)
            else -> super.onBindViewHolder(holder, position, payloads)
        }
    }

    companion object {
        private val dayMonthFormatThreadLocal = object : ThreadLocal<Pair<Locale, SimpleDateFormat>>() {
            override fun initialValue(): Pair<Locale, SimpleDateFormat> {
                val locale = Locale.getDefault()
                return locale to SimpleDateFormat("dd MMM", locale)
            }
        }

        fun getCategoryInfo(ctx: Context, category: String): Triple<Int, String, String> {
            val appearance = CategoryCatalog.resolveAppearance(ctx, null, category, null)
            return Triple(appearance.iconRes, appearance.displayName, appearance.colorHex)
        }

        fun formatTime(ms: Long): String = DateFormatter.formatTime(ms)

        fun formatDate(ms: Long): String = DateFormatter.formatDate(ms)

        fun formatDayMonth(ms: Long, timeZone: TimeZone = TimeZone.getDefault()): String {
            val currentLocale = Locale.getDefault()
            var pair = dayMonthFormatThreadLocal.get()
            if (pair == null || pair.first != currentLocale) {
                pair = currentLocale to SimpleDateFormat("dd MMM", currentLocale)
                dayMonthFormatThreadLocal.set(pair)
            }
            pair.second.timeZone = timeZone
            return pair.second.format(Date(ms))
        }
    }
}

class TransactionPagingAdapter(
    currency: String,
    accountCurrencyMap: Map<Long, String> = emptyMap(),
    private val onItemClick: (TransactionEntity) -> Unit,
    private val onEditClick: (TransactionEntity) -> Unit,
    private val onDeleteClick: (TransactionEntity) -> Unit
) : PagingDataAdapter<TransactionEntity, TransactionViewHolder>(TransactionViewHolder.DIFF_CALLBACK) {

    private val state = TransactionDisplayState(currency, accountCurrencyMap)
    var actionsEnabled = true

    fun updateAccountCurrencyMap(map: Map<Long, String>) {
        if (state.updateAccountCurrencyMap(map) && itemCount > 0) {
            notifyItemRangeChanged(0, itemCount, TransactionViewHolder.PAYLOAD_METADATA)
        }
    }

    fun updateDisplayCurrency(newCurrency: String) {
        if (state.updateDisplayCurrency(newCurrency) && itemCount > 0) {
            notifyItemRangeChanged(0, itemCount, TransactionViewHolder.PAYLOAD_METADATA)
        }
    }

    fun updateCategories(categories: List<CategoryEntity>) {
        if (state.updateCategories(categories) && itemCount > 0) {
            notifyItemRangeChanged(0, itemCount, TransactionViewHolder.PAYLOAD_METADATA)
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): TransactionViewHolder {
        val binding = ItemTransactionBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return TransactionViewHolder(
            binding = binding,
            state = state,
            actionsEnabled = actionsEnabled,
            itemProvider = { pos -> if (pos in 0 until itemCount) peek(pos) else null },
            onItemClick = onItemClick,
            onEditClick = onEditClick,
            onDeleteClick = onDeleteClick
        )
    }

    private fun startsDateGroupAt(position: Int, item: TransactionEntity): Boolean {
        val prev = if (position > 0) peek(position - 1) else null
        return TransactionViewHolder.startsDateGroup(item, prev)
    }

    private fun endsDateGroupAt(position: Int, item: TransactionEntity): Boolean {
        val next = if (position + 1 < itemCount) peek(position + 1) else null
        return TransactionViewHolder.endsDateGroup(item, next)
    }

    override fun onBindViewHolder(holder: TransactionViewHolder, position: Int) {
        val item = getItem(position) ?: return
        holder.bind(item, startsDateGroupAt(position, item), endsDateGroupAt(position, item))
    }

    override fun onBindViewHolder(holder: TransactionViewHolder, position: Int, payloads: MutableList<Any>) {
        val item = peek(position) ?: return super.onBindViewHolder(holder, position, payloads)
        when {
            payloads.contains(TransactionViewHolder.PAYLOAD_METADATA) ->
                holder.bind(item, startsDateGroupAt(position, item), endsDateGroupAt(position, item))
            payloads.contains(TransactionViewHolder.PAYLOAD_DATE_HEADER) ->
                holder.bindGroupChrome(item, startsDateGroupAt(position, item), endsDateGroupAt(position, item))
            else -> super.onBindViewHolder(holder, position, payloads)
        }
    }
}
