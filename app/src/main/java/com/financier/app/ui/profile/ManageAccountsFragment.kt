package com.financier.app.ui.profile

import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModelProvider
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.LinearLayoutManager
import com.financier.app.R
import com.financier.app.common.CardAccountSanitizer
import com.financier.app.common.CurrencyFormatter
import com.financier.app.common.ScreenSecurityHelper
import com.financier.app.common.SessionManager
import com.financier.app.data.local.entity.FinancialAccountEntity
import com.financier.app.databinding.FragmentManageAccountsBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder

class ManageAccountsFragment : Fragment() {
    private var _binding: FragmentManageAccountsBinding? = null
    private val binding get() = _binding!!
    private lateinit var viewModel: ManageAccountsViewModel
    private lateinit var adapter: AccountAdapter

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentManageAccountsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val userId = SessionManager.getUserId(requireContext())
        viewModel = ViewModelProvider(
            this,
            ManageAccountsViewModel.Factory(requireContext(), userId)
        )[ManageAccountsViewModel::class.java]

        setupRecyclerView()

        binding.btnBack.setOnClickListener {
            findNavController().popBackStack()
        }

        binding.btnAddAccount.setOnClickListener {
            AddAccountDialog { name, type, currency, cardLast4, isLinked, walletType ->
                val colors = listOf("#9A4771", "#E9789A", "#659CEB", "#E7A14B", "#42AEB8", "#9B78D4")
                viewModel.addAccount(name, type, currency, colors.random(), cardLast4, isLinked, walletType)
            }.show(parentFragmentManager, "add_account")
        }

        viewModel.accounts.observe(viewLifecycleOwner) { accounts ->
            viewModel.refreshSummary(accounts)
        }

        viewModel.summaryState.observe(viewLifecycleOwner) { summary ->
            adapter.submitList(summary.items)
            binding.tvEmpty.visibility = if (summary.items.isEmpty()) View.VISIBLE else View.GONE
            binding.rvAccounts.visibility = if (summary.items.isEmpty()) View.GONE else View.VISIBLE
            binding.tvTotalAccountsBalance.text =
                CurrencyFormatter.format(summary.totalConverted, summary.displayCurrency)
            binding.tvAccountsSummary.text = getString(
                R.string.accounts_hero_summary,
                summary.items.size,
                summary.displayCurrency
            )
        }
    }

    override fun onResume() {
        super.onResume()
        if (::viewModel.isInitialized) {
            viewModel.refreshSummary()
        }
    }

    private fun setupRecyclerView() {
        adapter = AccountAdapter(
            onDeleteClick = { account ->
                val ctx = requireContext()
                ScreenSecurityHelper.showSecure(
                    MaterialAlertDialogBuilder(ctx)
                        .setTitle(R.string.account_delete_title)
                        .setMessage(getString(R.string.account_delete_message_safe, account.name))
                        .setPositiveButton(R.string.continue_action) { _, _ ->
                            viewModel.deleteOrArchiveAccount(account) { outcome ->
                                if (!isAdded) return@deleteOrArchiveAccount
                                when (outcome) {
                                    ManageAccountsViewModel.AccountRemoveOutcome.ARCHIVED ->
                                        Toast.makeText(ctx, R.string.account_archived_notice, Toast.LENGTH_LONG).show()
                                    ManageAccountsViewModel.AccountRemoveOutcome.DELETED ->
                                        Toast.makeText(ctx, R.string.account_deleted_notice, Toast.LENGTH_SHORT).show()
                                    ManageAccountsViewModel.AccountRemoveOutcome.DENIED -> Unit
                                }
                            }
                        }
                        .setNegativeButton(R.string.cancel, null)
                )
            },
            onAccountClick = { account ->
                if (account.accountType == "BANK" || account.accountType == "CREDIT_CARD") {
                    showEditBankCardDialog(account)
                }
            }
        )
        binding.rvAccounts.layoutManager = LinearLayoutManager(requireContext())
        binding.rvAccounts.adapter = adapter
    }

    private fun showEditBankCardDialog(account: FinancialAccountEntity) {
        val ctx = requireContext()
        val density = resources.displayMetrics.density
        val hPad = (20 * density).toInt()
        val topPad = (8 * density).toInt()
        val bottomPad = (4 * density).toInt()
        val etLast4 = EditText(ctx).apply {
            hint = getString(R.string.account_last4_hint)
            inputType = InputType.TYPE_CLASS_NUMBER
            filters = arrayOf(InputFilter.LengthFilter(4))
            setText(account.cardLast4.orEmpty())
        }
        val cbLinked = CheckBox(ctx).apply {
            text = getString(R.string.account_sms_linked_checkbox)
            isChecked = account.isLinked
            visibility = if (account.accountType == "BANK") View.VISIBLE else View.GONE
        }
        val layout = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(hPad, topPad, hPad, bottomPad)
            addView(etLast4)
            addView(cbLinked)
        }
        val dialog = MaterialAlertDialogBuilder(ctx)
            .setTitle("${account.name} (${getString(R.string.account_manage_sms_title)})")
            .setView(layout)
            .setPositiveButton(R.string.save, null)
            .setNegativeButton(R.string.cancel, null)
            .create()
        dialog.setOnShowListener {
            ScreenSecurityHelper.applySecureFlags(dialog.window)
            dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val rawLast4 = etLast4.text?.toString()?.trim().orEmpty()
                if (!CardAccountSanitizer.isValidOptionalLast4(rawLast4)) {
                    Toast.makeText(ctx, R.string.card_last4_max_error, Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                viewModel.updateAccountBankSettings(
                    account = account,
                    isLinked = if (account.accountType == "BANK") cbLinked.isChecked else account.isLinked,
                    cardLast4 = rawLast4.ifEmpty { null }
                )
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
