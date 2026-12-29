package com.financier.app.ui.profile

import android.content.Context
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.financier.app.R
import com.financier.app.common.CurrencyFormatter
import com.financier.app.data.local.entity.FinancialAccountEntity
import com.financier.app.databinding.ItemAccountBinding

class AccountAdapter(
    private val onDeleteClick: (FinancialAccountEntity) -> Unit,
    private val onAccountClick: ((FinancialAccountEntity) -> Unit)? = null
) : ListAdapter<AccountWithBalance, AccountAdapter.ViewHolder>(DIFF) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemAccountBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) = holder.bind(getItem(position))

    inner class ViewHolder(private val binding: ItemAccountBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(item: AccountWithBalance) {
            val ctx = binding.root.context
            val account = item.account
            binding.tvAccountName.text = account.name

            val badgeInitial = account.name.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "A"
            binding.tvAccountBadge.text = badgeInitial

            val details = buildList {
                add(getTypeDisplay(ctx, account.accountType))
                add(account.currency)
                if (!account.cardLast4.isNullOrBlank()) add("•••• ${account.cardLast4}")
                if (account.accountType == "BANK" && account.isLinked) add("SMS")
            }
            binding.tvAccountType.text = details.joinToString(" · ")
            binding.tvAccountBalance.text = CurrencyFormatter.format(item.balance, account.currency)
            binding.tvCurrency.text = ctx.getString(R.string.account_available_status)

            binding.root.setOnClickListener {
                onAccountClick?.invoke(account)
            }

            binding.root.setOnLongClickListener {
                onDeleteClick(account)
                true
            }
        }

        private fun getTypeDisplay(ctx: Context, type: String): String = when (type) {
            "CASH" -> ctx.getString(R.string.type_cash)
            "BANK" -> ctx.getString(R.string.type_bank)
            "CREDIT_CARD" -> "Card"
            "E_WALLET" -> ctx.getString(R.string.type_ewallet)
            else -> type
        }
    }

    companion object {
        val DIFF = object : DiffUtil.ItemCallback<AccountWithBalance>() {
            override fun areItemsTheSame(a: AccountWithBalance, b: AccountWithBalance) =
                a.account.id == b.account.id

            override fun areContentsTheSame(a: AccountWithBalance, b: AccountWithBalance) = a == b
        }
    }
}
