package com.financier.app.ui.dashboard

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.LinearLayoutManager
import com.financier.app.R
import com.financier.app.common.AvatarBitmapCache
import com.financier.app.common.CurrencyFormatter
import com.financier.app.common.ScreenPerfTracker
import com.financier.app.common.ScreenSecurityHelper
import com.financier.app.common.SessionManager
import com.financier.app.data.local.AppDatabase
import com.financier.app.data.local.entity.TransactionEntity
import com.financier.app.data.repository.LedgerRepository
import com.financier.app.databinding.FragmentDashboardBinding
import com.financier.app.ui.services.P2PTransferBottomSheet
import com.financier.app.ui.transactions.AddTransactionBottomSheet
import com.financier.app.ui.transactions.TransactionAdapter
import com.financier.app.ui.transactions.TransactionDetailsBottomSheet
import com.financier.app.widget.FinanceWidgetProvider
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

class DashboardFragment : Fragment() {

    private var _binding: FragmentDashboardBinding? = null
    private val binding get() = _binding!!
    private lateinit var viewModel: DashboardViewModel
    private lateinit var transactionAdapter: TransactionAdapter
    private var shouldReloadOnResume = false
    private var currentCurrency = "VND"

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentDashboardBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val userId = SessionManager.getUserId(requireContext())
        viewModel = ViewModelProvider(
            this,
            DashboardViewModel.Factory(requireContext(), userId)
        )[DashboardViewModel::class.java]

        setupGreeting()
        setupRecyclerView()
        setupClickListeners()
        observeData()

        parentFragmentManager.setFragmentResultListener("financier_ledger_changed", viewLifecycleOwner) { _, _ ->
            viewModel.loadData()
        }
    }

    private fun setupGreeting() {
        val ctx = requireContext()
        val name = SessionManager.getDisplayName(ctx)
        val cal = Calendar.getInstance()
        val hour = cal.get(Calendar.HOUR_OF_DAY)
        val greeting = when {
            hour < 12 -> getString(R.string.good_morning, name)
            hour < 18 -> getString(R.string.good_afternoon, name)
            else -> getString(R.string.good_evening, name)
        }
        binding.tvGreeting.text = greeting
        binding.tvGreetingSub.text = SimpleDateFormat("EEE, d MMM", Locale.getDefault()).format(cal.time)
        AvatarBitmapCache.bindAvatar(
            imageView = binding.ivAvatar,
            avatarPath = SessionManager.getAvatarPath(ctx),
            sizeDp = 40,
            fallbackRes = R.drawable.ic_default_avatar,
            scope = viewLifecycleOwner.lifecycleScope
        )
    }

    private fun setupRecyclerView() {
        transactionAdapter = TransactionAdapter(
            currency = "VND",
            showDateHeaders = false,
            onItemClick = { tx ->
                TransactionDetailsBottomSheet.newInstance(tx.id).show(parentFragmentManager, "tx_detail")
            },
            onEditClick = { tx -> handleEditTransaction(tx) },
            onDeleteClick = { tx -> handleDeleteTransaction(tx) }
        ).apply {
            actionsEnabled = true
        }
        binding.rvRecentTransactions.apply {
            layoutManager = LinearLayoutManager(requireContext())
            adapter = transactionAdapter
            isNestedScrollingEnabled = false
        }
        ScreenPerfTracker.attachRecyclerViewScrollTracking(activity, binding.rvRecentTransactions)
    }

    private fun handleEditTransaction(tx: TransactionEntity) {
        val ctx = context ?: return
        val appCtx = ctx.applicationContext
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            val isP2p = AppDatabase.getDatabase(appCtx).p2pTransferDao().findByTransactionId(tx.id) != null
            withContext(Dispatchers.Main) {
                val uiCtx = context ?: return@withContext
                if (!isAdded) return@withContext
                if (isP2p || tx.isSmsSynced || tx.linkType != null) {
                    Toast.makeText(uiCtx, R.string.transaction_immutable_error, Toast.LENGTH_LONG).show()
                    return@withContext
                }
                AddTransactionBottomSheet.newInstance(tx).show(parentFragmentManager, "edit_tx")
            }
        }
    }

    private fun handleDeleteTransaction(tx: TransactionEntity) {
        val ctx = context ?: return
        val appCtx = ctx.applicationContext
        val userId = SessionManager.getUserId(appCtx)
        if (!SessionManager.isSessionUnlocked(appCtx) || tx.userId != userId) return

        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            val db = AppDatabase.getDatabase(appCtx)
            val isP2p = db.p2pTransferDao().findByTransactionId(tx.id) != null
            withContext(Dispatchers.Main) {
                val uiCtx = context ?: return@withContext
                if (!isAdded) return@withContext
                if (!isP2p && tx.linkType != null) {
                    Toast.makeText(uiCtx, R.string.transaction_immutable_error, Toast.LENGTH_LONG).show()
                    return@withContext
                }
                val titleRes = if (isP2p) R.string.reverse_p2p_title else R.string.delete_transaction_title
                val msgRes = if (isP2p) R.string.reverse_p2p_message else R.string.delete_transaction_message
                ScreenSecurityHelper.showSecure(
                    MaterialAlertDialogBuilder(uiCtx)
                        .setTitle(titleRes)
                        .setMessage(msgRes)
                        .setPositiveButton(R.string.delete) { _, _ ->
                            viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                                val outcome = LedgerRepository.deleteOrReverseTransaction(db, userId, tx.id, appCtx)
                                withContext(Dispatchers.Main) {
                                    val callbackCtx = context ?: return@withContext
                                    if (!isAdded) return@withContext
                                    when (outcome) {
                                        LedgerRepository.DeleteTxOutcome.Deleted -> {
                                            FinanceWidgetProvider.updateAll(appCtx)
                                            viewModel.loadData()
                                        }
                                        is LedgerRepository.DeleteTxOutcome.ReversedP2p -> {
                                            FinanceWidgetProvider.updateAll(appCtx)
                                            viewModel.loadData()
                                            Toast.makeText(
                                                callbackCtx,
                                                getString(R.string.reverse_p2p_success, outcome.reversalTxCode),
                                                Toast.LENGTH_LONG
                                            ).show()
                                        }
                                        LedgerRepository.DeleteTxOutcome.NotAllowedOrAlreadyReversed -> {
                                            Toast.makeText(
                                                callbackCtx,
                                                R.string.reverse_p2p_denied,
                                                Toast.LENGTH_SHORT
                                            ).show()
                                        }
                                    }
                                }
                            }
                        }
                        .setNegativeButton(R.string.cancel, null)
                )
            }
        }
    }

    private fun setupClickListeners() {
        binding.btnOpenAi.setOnClickListener {
            findNavController().navigate(R.id.action_dashboard_to_ai)
        }

        binding.ivAvatar.setOnClickListener {
            findNavController().navigate(R.id.profileFragment)
        }

        binding.cardBalance.setOnClickListener {
            findNavController().navigate(R.id.manageAccountsFragment)
        }

        binding.tvViewAll.setOnClickListener {
            findNavController().navigate(R.id.transactionsFragment)
        }

        binding.btnQuickAddTransaction.setOnClickListener {
            AddTransactionBottomSheet.newInstance().show(parentFragmentManager, "add_tx")
        }

        binding.cardBudgetStat.setOnClickListener {
            findNavController().navigate(R.id.action_dashboard_to_budget)
        }

        binding.btnQuickSend.setOnClickListener {
            P2PTransferBottomSheet.newInstance().show(childFragmentManager, P2PTransferBottomSheet.TAG)
        }

        binding.btnQuickReceive.setOnClickListener {
            findNavController().navigate(R.id.action_dashboard_to_receive_money)
        }

        binding.btnQuickBills.setOnClickListener {
            findNavController().navigate(R.id.action_dashboard_to_bills)
        }

        binding.btnScanQr.setOnClickListener {
            findNavController().navigate(R.id.action_dashboard_to_qr_scan)
        }

        binding.rowAllServices.setOnClickListener {
            findNavController().navigate(R.id.action_dashboard_to_services)
        }

        binding.chipAccountSelector.setOnClickListener {
            val accounts = viewModel.accounts.value.orEmpty()
            val names = arrayOf(
                getString(R.string.filter_all_accounts),
                *accounts.map { it.name }.toTypedArray()
            )
            val selectedId = viewModel.selectedAccountId.value ?: -1L
            val selected = if (selectedId == -1L) 0 else {
                accounts.indexOfFirst { it.id == selectedId }.let { if (it < 0) 0 else it + 1 }
            }
            ScreenSecurityHelper.showSecure(
                AlertDialog.Builder(requireContext())
                    .setTitle(R.string.select_account)
                    .setSingleChoiceItems(names, selected) { dialog, which ->
                        viewModel.selectAccount(if (which == 0) -1L else accounts[which - 1].id)
                        dialog.dismiss()
                    }
                    .setNegativeButton(android.R.string.cancel, null)
            )
        }
    }

    private fun observeData() {
        viewModel.currency.observe(viewLifecycleOwner) { targetCurrency ->
            currentCurrency = targetCurrency
            transactionAdapter.updateDisplayCurrency(targetCurrency)
        }

        viewModel.accountCurrencyMap.observe(viewLifecycleOwner) { map ->
            transactionAdapter.updateAccountCurrencyMap(map)
        }

        viewModel.accounts.observe(viewLifecycleOwner) { accounts ->
            val count = accounts?.size ?: 0
            binding.tvAccountsBadge.text = getString(R.string.home_accounts_count, count)
        }

        viewModel.categories.observe(viewLifecycleOwner) { cats ->
            transactionAdapter.updateCategories(cats.orEmpty())
        }

        viewModel.budget.observe(viewLifecycleOwner) { (spent, limit) ->
            val ctx = context ?: return@observe
            val currency = viewModel.currency.value ?: currentCurrency
            if (limit > 0.0) {
                val percent = (spent / limit * 100.0).toInt().coerceAtLeast(0)
                binding.tvBudgetPercent.text = getString(R.string.home_budget_used, percent)
                val barColor = if (percent >= 100) R.color.error else R.color.sakura_accent
                val resolvedColor = ContextCompat.getColor(ctx, barColor)
                binding.progressBudget.setIndicatorColor(resolvedColor)
                binding.tvBudgetPercent.setTextColor(resolvedColor)
                val remaining = (limit - spent).coerceAtLeast(0.0)
                val cal = Calendar.getInstance()
                val daysLeft = (cal.getActualMaximum(Calendar.DAY_OF_MONTH) - cal.get(Calendar.DAY_OF_MONTH))
                    .coerceAtLeast(0)
                binding.tvBudgetRemaining.text = getString(
                    R.string.home_budget_left_days,
                    CurrencyFormatter.format(remaining, currency),
                    daysLeft
                )
                binding.progressBudget.progress = percent.coerceIn(0, 100)
            } else {
                binding.tvBudgetPercent.text = "—"
                binding.tvBudgetRemaining.text = getString(R.string.budget_empty_hint)
                binding.progressBudget.progress = 0
            }
        }

        viewModel.balance.observe(viewLifecycleOwner) { balance ->
            binding.tvBalance.text = CurrencyFormatter.format(balance ?: 0.0, currentCurrency)
            if (!viewModel.hasPlayedCardAnimation) {
                viewModel.hasPlayedCardAnimation = true
                animateCardEntry(binding.cardBalance)
            }
        }

        viewModel.recentTransactions.observe(viewLifecycleOwner) { transactions ->
            val recentThree = transactions.take(3)
            transactionAdapter.submitList(recentThree)
            binding.tvDashboardEmpty.visibility = if (recentThree.isEmpty()) View.VISIBLE else View.GONE
            binding.rvRecentTransactions.visibility = if (recentThree.isEmpty()) View.GONE else View.VISIBLE
        }

        viewModel.accountName.observe(viewLifecycleOwner) { name ->
            binding.chipAccountSelector.text = if (name.isNullOrBlank()) {
                "${getString(R.string.filter_all_accounts)} ▾"
            } else {
                "$name ▾"
            }
        }
    }

    private fun animateCardEntry(view: View?) {
        view ?: return
        view.alpha = 0f
        view.translationY = 24f
        view.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(420)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    override fun onPause() {
        super.onPause()
        shouldReloadOnResume = true
    }

    override fun onResume() {
        super.onResume()
        if (shouldReloadOnResume) {
            shouldReloadOnResume = false
            viewModel.loadData()
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
