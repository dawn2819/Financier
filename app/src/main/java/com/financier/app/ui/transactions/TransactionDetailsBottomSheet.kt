package com.financier.app.ui.transactions

import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.financier.app.R
import com.financier.app.common.CategoryCatalog
import com.financier.app.common.CurrencyFormatter
import com.financier.app.common.DateFormatter
import com.financier.app.common.ScreenSecurityHelper
import com.financier.app.common.SessionManager
import com.financier.app.data.local.AppDatabase
import com.financier.app.data.local.entity.CategoryEntity
import com.financier.app.data.local.entity.TransactionEntity
import com.financier.app.data.repository.LedgerRepository
import com.financier.app.databinding.BottomsheetTransactionDetailsBinding
import com.financier.app.widget.FinanceWidgetProvider
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.shape.CornerFamily
import com.google.android.material.shape.MaterialShapeDrawable
import com.google.android.material.shape.ShapeAppearanceModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class TransactionDetailsBottomSheet : BottomSheetDialogFragment() {

    private var _binding: BottomsheetTransactionDetailsBinding? = null
    private val binding get() = _binding!!
    private var transactionId: Long = -1L

    companion object {
        private const val ARG_TX_ID = "transaction_id"

        fun newInstance(transactionId: Long): TransactionDetailsBottomSheet {
            return TransactionDetailsBottomSheet().apply {
                arguments = Bundle().apply {
                    putLong(ARG_TX_ID, transactionId)
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        transactionId = savedInstanceState?.getLong(ARG_TX_ID)
            ?: arguments?.getLong(ARG_TX_ID)
            ?: -1L
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putLong(ARG_TX_ID, transactionId)
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog =
        ScreenSecurityHelper.secure(super.onCreateDialog(savedInstanceState))

    override fun onStart() {
        super.onStart()
        val ctx = context ?: return
        val bottomSheet = dialog?.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet) ?: return
        val radius = 28f * resources.displayMetrics.density
        val shape = ShapeAppearanceModel.builder()
            .setTopLeftCorner(CornerFamily.ROUNDED, radius)
            .setTopRightCorner(CornerFamily.ROUNDED, radius)
            .build()
        bottomSheet.background = MaterialShapeDrawable(shape).apply {
            fillColor = ColorStateList.valueOf(ContextCompat.getColor(ctx, R.color.background))
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomsheetTransactionDetailsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.btnDetailClose.setOnClickListener { dismiss() }
        loadData()
    }

    private fun loadData() {
        if (transactionId == -1L) {
            dismiss()
            return
        }

        val appCtx = requireContext().applicationContext
        val userId = SessionManager.getUserId(appCtx)
        if (userId <= 0L) {
            dismiss()
            return
        }

        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            val db = AppDatabase.getDatabase(appCtx)
            val txEntity = db.transactionDao().getTransactionByIdForUser(transactionId, userId)
            if (txEntity == null) {
                withContext(Dispatchers.Main) {
                    if (isAdded) dismiss()
                }
                return@launch
            }

            val account = db.financialAccountDao().getAccountByIdForUser(txEntity.accountId, userId)
            val settings = db.settingsDao().getSettingsByUser(userId)
            val targetCurrency = settings?.currency ?: "VND"
            val categories = db.categoryDao().getCategoriesForUserSync(userId)
            val isP2p = db.p2pTransferDao().findByTransactionId(txEntity.id) != null

            withContext(Dispatchers.Main) {
                val ctx = context ?: return@withContext
                if (!isAdded || _binding == null) return@withContext
                bindDetails(
                    ctx = ctx,
                    tx = txEntity,
                    accountName = account?.name ?: getString(R.string.tx_detail_account),
                    accountCurrency = account?.currency ?: "VND",
                    targetCurrency = targetCurrency,
                    categories = categories,
                    isP2p = isP2p
                )
            }
        }
    }

    private fun bindDetails(
        ctx: Context,
        tx: TransactionEntity,
        accountName: String,
        accountCurrency: String,
        targetCurrency: String,
        categories: List<CategoryEntity>,
        isP2p: Boolean
    ) {
        val isIncome = tx.type == "INCOME"
        val prefix = if (isIncome) "+" else "-"
        val color = ContextCompat.getColor(
            ctx,
            if (isIncome) R.color.finance_income else R.color.error
        )

        binding.tvDetailAmount.text = "$prefix${CurrencyFormatter.format(tx.amount, accountCurrency)}"
        binding.tvDetailAmount.setTextColor(color)

        if (targetCurrency != accountCurrency) {
            val converted = CurrencyFormatter.convert(tx.amount, accountCurrency, targetCurrency)
            binding.tvDetailConvertedAmount.visibility = View.VISIBLE
            binding.tvDetailConvertedAmount.text = "(= $prefix${CurrencyFormatter.format(converted, targetCurrency)})"
        } else {
            binding.tvDetailConvertedAmount.visibility = View.GONE
        }

        val appearance = CategoryCatalog.resolveAppearance(
            context = ctx,
            categoryId = tx.categoryId,
            code = tx.category,
            type = tx.type,
            categoriesById = categories.associateBy { it.id },
            categoriesByTypeAndCode = CategoryCatalog.indexByTypeAndCode(categories)
        )
        val catLabel = if (appearance.isArchived) {
            "${appearance.displayName} (${getString(R.string.category_archived_tag)})"
        } else {
            appearance.displayName
        }

        val displayTitle = tx.note.ifEmpty { catLabel }
        val monogramChar = (appearance.displayName.trim().firstOrNull()
            ?: displayTitle.trim().firstOrNull()
            ?: '?').uppercaseChar().toString()
        binding.tvDetailMonogram.text = monogramChar
        binding.tvDetailMonogram.setBackgroundResource(
            if (isIncome) R.drawable.bg_canva_circle_mint else R.drawable.bg_canva_circle_monogram_rose
        )
        binding.tvDetailMonogram.setTextColor(
            ContextCompat.getColor(ctx, if (isIncome) R.color.finance_income else R.color.primary)
        )

        binding.tvDetailTitle.text = displayTitle
        binding.tvDetailCategory.text = catLabel
        binding.tvDetailNote.text = tx.note.ifEmpty { getString(R.string.tx_detail_none) }
        binding.tvDetailAccount.text = accountName
        binding.tvDetailTime.text = "${DateFormatter.formatTime(tx.dateMs)} · ${DateFormatter.formatDate(tx.dateMs)}"
        binding.layoutDetailSms.visibility = if (tx.isSmsSynced) View.VISIBLE else View.GONE

        val canEdit = !isP2p && !tx.isSmsSynced && tx.linkType == null
        val canDelete = tx.linkType == null || tx.linkType == LedgerRepository.LINK_P2P_SENT
        binding.btnDetailEdit.visibility = if (canEdit) View.VISIBLE else View.GONE
        binding.btnDetailDelete.visibility = if (canDelete) View.VISIBLE else View.GONE
        binding.layoutDetailActions.visibility = if (canEdit || canDelete) View.VISIBLE else View.GONE
        binding.tvDetailReadonlyHint.visibility = if (!canEdit) View.VISIBLE else View.GONE

        binding.btnDetailEdit.setOnClickListener {
            val hostManager = parentFragmentManager
            dismiss()
            AddTransactionBottomSheet.newInstance(tx).show(hostManager, "edit_tx")
        }

        binding.btnDetailDelete.setOnClickListener {
            confirmDeleteOrReverse(tx, isP2p)
        }
    }

    private fun confirmDeleteOrReverse(tx: TransactionEntity, isP2p: Boolean) {
        val ctx = context ?: return
        val appCtx = ctx.applicationContext
        val titleRes = if (isP2p) R.string.reverse_p2p_title else R.string.delete_transaction_title
        val msgRes = if (isP2p) R.string.reverse_p2p_message else R.string.delete_transaction_message
        ScreenSecurityHelper.showSecure(
            MaterialAlertDialogBuilder(ctx)
                .setTitle(titleRes)
                .setMessage(msgRes)
                .setPositiveButton(R.string.delete) { _, _ ->
                    val uid = SessionManager.getUserId(appCtx)
                    if (!SessionManager.isSessionUnlocked(appCtx) || uid <= 0L) return@setPositiveButton
                    viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                        val db = AppDatabase.getDatabase(appCtx)
                        val outcome = LedgerRepository.deleteOrReverseTransaction(db, uid, tx.id, appCtx)
                        withContext(Dispatchers.Main) {
                            if (!isAdded) return@withContext
                            when (outcome) {
                                LedgerRepository.DeleteTxOutcome.Deleted -> {
                                    FinanceWidgetProvider.updateAll(appCtx)
                                    parentFragmentManager.setFragmentResult("financier_ledger_changed", Bundle.EMPTY)
                                    dismiss()
                                }
                                is LedgerRepository.DeleteTxOutcome.ReversedP2p -> {
                                    FinanceWidgetProvider.updateAll(appCtx)
                                    parentFragmentManager.setFragmentResult("financier_ledger_changed", Bundle.EMPTY)
                                    Toast.makeText(
                                        appCtx,
                                        appCtx.getString(R.string.reverse_p2p_success, outcome.reversalTxCode),
                                        Toast.LENGTH_LONG
                                    ).show()
                                    dismiss()
                                }
                                LedgerRepository.DeleteTxOutcome.NotAllowedOrAlreadyReversed -> {
                                    Toast.makeText(appCtx, R.string.reverse_p2p_denied, Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                    }
                }
                .setNegativeButton(R.string.cancel, null)
        )
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
