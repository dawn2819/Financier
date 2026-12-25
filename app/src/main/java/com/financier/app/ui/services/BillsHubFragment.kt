package com.financier.app.ui.services

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.navigation.fragment.findNavController
import com.financier.app.R
import com.financier.app.common.AppAudio
import com.financier.app.common.CurrencyFormatter
import com.financier.app.common.MoneyValidator
import com.financier.app.common.ScreenSecurityHelper
import com.financier.app.common.SessionManager
import com.financier.app.data.local.AppDatabase
import com.financier.app.data.local.entity.FinancialAccountEntity
import com.financier.app.data.local.entity.InvoiceEntity
import com.financier.app.data.repository.LedgerRepository
import com.financier.app.databinding.FragmentBillsHubBinding
import com.financier.app.widget.FinanceWidgetProvider
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class BillsHubFragment : Fragment() {

    private var _binding: FragmentBillsHubBinding? = null
    private val binding get() = _binding!!

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentBillsHubBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.toolbar.setNavigationOnClickListener {
            AppAudio.playClick(requireContext())
            findNavController().navigateUp()
        }

        setupQuickServiceCards()
        setupLookupButton()
        loadBills()
    }

    override fun onResume() {
        super.onResume()
        loadBills()
    }

    private fun setupQuickServiceCards() {
        binding.cardBillElectric.setOnClickListener {
            AppAudio.playClick(requireContext())
            showCategoryPayDialog("Tiền điện EVN", "bills", "Mã khách hàng EVN (vd: EVN-2024):", 450000.0, "EVN-2024")
        }

        binding.cardBillWater.setOnClickListener {
            AppAudio.playClick(requireContext())
            showCategoryPayDialog("Tiền nước sinh hoạt", "bills", "Mã danh bộ nước:", 125000.0, "WAT-102")
        }

        binding.cardBillRent.setOnClickListener {
            AppAudio.playClick(requireContext())
            showCategoryPayDialog("Tiền nhà / Phòng trọ", "housing", "Mã phòng / Hóa đơn thuê:", 3500000.0, "NHA-P302")
        }

        binding.cardBillInternet.setOnClickListener {
            AppAudio.playClick(requireContext())
            showCategoryPayDialog("Internet & Truyền hình", "bills", "Mã hợp đồng mạng:", 220000.0, "NET-5501")
        }

        binding.cardPhoneTopup.setOnClickListener {
            AppAudio.playClick(requireContext())
            showPhoneTopupDialog()
        }

        binding.cardBillEducation.setOnClickListener {
            AppAudio.playClick(requireContext())
            showCategoryPayDialog("Học phí & Khóa học", "education", "Mã sinh viên / học viên:", 1500000.0, "EDU-9812")
        }

        binding.cardBillShopping.setOnClickListener {
            AppAudio.playClick(requireContext())
            confirmAndPayDirect("Đi chợ & Siêu thị", "shopping", "HD-SHOP", 300000.0, null)
        }

        binding.cardBillTransport.setOnClickListener {
            AppAudio.playClick(requireContext())
            confirmAndPayDirect("Xăng xe & Đi lại", "transport", "HD-GAS", 100000.0, null)
        }
    }

    private fun setupLookupButton() {
        binding.btnLookupBill.setOnClickListener {
            AppAudio.playClick(requireContext())
            val code = binding.etBillCode.text?.toString()?.trim().orEmpty()
            if (code.isBlank()) {
                Toast.makeText(requireContext(), "Vui lòng nhập mã hóa đơn cần tra cứu", Toast.LENGTH_SHORT).show()
                binding.etBillCode.requestFocus()
                return@setOnClickListener
            }
            lookupAndPayBill(code, allowGenericFallback = false)
        }
    }

    private fun loadBills() {
        val ctx = requireContext()
        val userId = SessionManager.getUserId(ctx)
        val username = SessionManager.getUsername(ctx).trim()
        if (!SessionManager.isSessionUnlocked(ctx) || userId <= 0L || username.isEmpty()) {
            renderBills(emptyList(), emptyList())
            return
        }
        lifecycleScope.launch(Dispatchers.IO) {
            val db = AppDatabase.getDatabase(ctx)
            val userInvoices = try {
                db.invoiceDao().getVisibleInvoicesForUserSync(username, userId)
            } catch (_: Exception) {
                emptyList()
            }

            val unpaid = userInvoices.filter { it.status == "UNPAID" }
            val paid = userInvoices.filter { it.status == "PAID" }

            withContext(Dispatchers.Main) {
                if (_binding == null) return@withContext
                renderBills(unpaid, paid)
            }
        }
    }

    private fun renderBills(unpaid: List<InvoiceEntity>, paid: List<InvoiceEntity>) {
        binding.containerUnpaidBills.removeAllViews()
        binding.containerPaidBills.removeAllViews()

        binding.tvUnpaidCountBadge.text = "${unpaid.size} cần đóng"
        binding.tvNoUnpaidBills.visibility = if (unpaid.isEmpty()) View.VISIBLE else View.GONE

        val inflater = LayoutInflater.from(requireContext())

        // Render Unpaid Bills
        unpaid.forEach { inv ->
            val itemView = inflater.inflate(R.layout.item_bill_card, binding.containerUnpaidBills, false)
            bindBillView(itemView, inv, isUnpaid = true)
            binding.containerUnpaidBills.addView(itemView)
        }

        // Render Paid Bills
        paid.forEach { inv ->
            val itemView = inflater.inflate(R.layout.item_bill_card, binding.containerPaidBills, false)
            bindBillView(itemView, inv, isUnpaid = false)
            binding.containerPaidBills.addView(itemView)
        }
    }

    private fun bindBillView(itemView: View, invoice: InvoiceEntity, isUnpaid: Boolean) {
        val ivIcon = itemView.findViewById<ImageView>(R.id.iv_bill_icon)
        val tvTitle = itemView.findViewById<TextView>(R.id.tv_bill_title)
        val tvCodeAndCreator = itemView.findViewById<TextView>(R.id.tv_bill_code_and_creator)
        val tvStatus = itemView.findViewById<TextView>(R.id.tv_bill_status)
        val tvAmount = itemView.findViewById<TextView>(R.id.tv_bill_amount)
        val btnAction = itemView.findViewById<MaterialButton>(R.id.btn_pay_now)

        tvTitle.text = invoice.title
        tvCodeAndCreator.text = "Mã: ${invoice.billCode} · Đơn vị: @${invoice.creatorUsername}"
        tvAmount.text = CurrencyFormatter.format(invoice.amount, "VND")

        // Icon based on category
        val iconRes = when {
            invoice.category.contains("housing", true) || invoice.title.contains("nhà", true) -> R.drawable.ic_cat_housing
            invoice.title.contains("điện", true) || invoice.category.contains("electric", true) -> R.drawable.ic_cat_bills
            invoice.title.contains("nước", true) || invoice.category.contains("water", true) -> R.drawable.ic_cat_health
            invoice.title.contains("internet", true) -> R.drawable.ic_cat_entertainment
            invoice.category.contains("education", true) -> R.drawable.ic_cat_education
            else -> R.drawable.ic_cat_bills
        }
        ivIcon.setImageResource(iconRes)

        if (isUnpaid) {
            tvStatus.text = "Chưa đóng"
            tvStatus.setTextColor(ContextCompat.getColor(requireContext(), R.color.error))
            btnAction.text = "Thanh toán"
            btnAction.visibility = View.VISIBLE
            btnAction.setOnClickListener {
                AppAudio.playClick(requireContext())
                confirmAndPayDirect(invoice.title, invoice.category, invoice.billCode, invoice.amount, invoice)
            }
        } else {
            val dateStr = invoice.paidAtMs?.let {
                SimpleDateFormat("HH:mm dd/MM/yyyy", Locale.getDefault()).format(Date(it))
            } ?: "Đã hoàn tất"
            tvStatus.text = "✓ Đã thanh toán"
            tvStatus.setTextColor(ContextCompat.getColor(requireContext(), R.color.tertiary))
            tvCodeAndCreator.text = "Mã: ${invoice.billCode} · $dateStr"
            btnAction.text = "Xem chi tiết"
            btnAction.setOnClickListener {
                AppAudio.playClick(requireContext())
                ScreenSecurityHelper.showSecure(
                    AlertDialog.Builder(requireContext())
                        .setTitle("Chi tiết hóa đơn")
                        .setMessage(
                            "Dịch vụ: ${invoice.title}\n" +
                            "Mã hóa đơn: ${invoice.billCode}\n" +
                            "Số tiền: ${CurrencyFormatter.format(invoice.amount, "VND")}\n" +
                            "Đơn vị phát hành: @${invoice.creatorUsername}\n" +
                            "Trạng thái: Đã thanh toán thành công\n" +
                            "Thời gian: $dateStr"
                        )
                        .setPositiveButton("Đóng", null)
                )
            }
        }
    }

    private fun showCategoryPayDialog(
        serviceName: String,
        category: String,
        hint: String,
        suggestedAmount: Double,
        defaultCode: String
    ) {
        val input = EditText(requireContext()).apply {
            this.hint = hint
            setText(defaultCode)
            setPadding(48, 36, 48, 36)
        }

        ScreenSecurityHelper.showSecure(
            AlertDialog.Builder(requireContext())
                .setTitle("⚡ Thanh toán $serviceName")
                .setView(input)
                .setPositiveButton("Tiếp tục") { _, _ ->
                    val code = input.text.toString().trim().ifEmpty { defaultCode }
                    lookupAndPayBill(code, serviceName, category, suggestedAmount, allowGenericFallback = true)
                }
                .setNegativeButton("Hủy", null)
        )
    }

    private fun lookupAndPayBill(
        code: String,
        fallbackTitle: String = "Thanh toán hóa đơn",
        fallbackCategory: String = "bills",
        fallbackAmount: Double = 450000.0,
        allowGenericFallback: Boolean = false
    ) {
        val ctx = requireContext()
        val username = SessionManager.getUsername(ctx).trim()
        if (!SessionManager.isSessionUnlocked(ctx) || username.isEmpty()) {
            Toast.makeText(ctx, R.string.p2p_session_locked_error, Toast.LENGTH_SHORT).show()
            return
        }
        lifecycleScope.launch(Dispatchers.IO) {
            val db = AppDatabase.getDatabase(ctx)
            val invoice = db.invoiceDao().getPayableInvoiceByCode(code, username)
            val blockedForeignInvoice = invoice == null && db.invoiceDao().invoiceCodeExists(code)

            withContext(Dispatchers.Main) {
                if (!isAdded) return@withContext
                if (invoice != null) {
                    if (invoice.status == "PAID") {
                        ScreenSecurityHelper.showSecure(
                            AlertDialog.Builder(ctx)
                                .setTitle("ℹ️ Hóa đơn đã đóng")
                                .setMessage("Hóa đơn [${invoice.billCode}] '${invoice.title}' đã được thanh toán hoàn tất trước đó.")
                                .setPositiveButton("Đóng", null)
                        )
                        return@withContext
                    }
                    confirmAndPayDirect(invoice.title, invoice.category, invoice.billCode, invoice.amount, invoice)
                } else if (!allowGenericFallback || blockedForeignInvoice) {
                    Toast.makeText(ctx, R.string.bills_access_denied, Toast.LENGTH_LONG).show()
                } else {
                    confirmAndPayDirect(fallbackTitle, fallbackCategory, code, fallbackAmount, null)
                }
            }
        }
    }

    private fun confirmAndPayDirect(
        title: String,
        category: String,
        code: String,
        amount: Double,
        invoice: InvoiceEntity?
    ) {
        val ctx = requireContext()
        val userId = SessionManager.getUserId(ctx)
        if (!SessionManager.isSessionUnlocked(ctx) || userId <= 0L) {
            Toast.makeText(ctx, R.string.p2p_session_locked_error, Toast.LENGTH_SHORT).show()
            return
        }
        val check = MoneyValidator.validatePositiveAmount(amount, "VND")
        if (check !is MoneyValidator.ValidationResult.Valid) {
            Toast.makeText(ctx, getString(R.string.error_invalid_amount, "VND"), Toast.LENGTH_LONG).show()
            return
        }
        lifecycleScope.launch(Dispatchers.IO) {
            val db = AppDatabase.getDatabase(ctx)
            val accounts = db.financialAccountDao().getAccountsByUserSync(userId)
            val vndAccount = accounts.firstOrNull { it.currency.equals("VND", ignoreCase = true) }

            withContext(Dispatchers.Main) {
                if (!isAdded) return@withContext
                if (vndAccount == null) {
                    Toast.makeText(ctx, R.string.bills_vnd_account_required, Toast.LENGTH_LONG).show()
                    return@withContext
                }

                val creatorStr = if (invoice != null) "\nĐơn vị phát hành: @${invoice.creatorUsername}" else ""
                ScreenSecurityHelper.showSecure(
                    AlertDialog.Builder(ctx)
                        .setTitle("Xác nhận thanh toán")
                        .setMessage(
                            "Dịch vụ: $title\n" +
                            "Mã hóa đơn: $code$creatorStr\n" +
                            "Số tiền cước: ${CurrencyFormatter.format(amount, vndAccount.currency)}\n" +
                            "Tài khoản trích: ${vndAccount.name}\n" +
                            "Phí dịch vụ: Miễn phí (0 ₫)"
                        )
                        .setPositiveButton("Thanh toán ngay") { _, _ ->
                            executeBillPayment(vndAccount, title, category, code, amount, invoice)
                        }
                        .setNegativeButton("Hủy", null)
                )
            }
        }
    }

    private fun executeBillPayment(
        account: FinancialAccountEntity,
        title: String,
        category: String,
        code: String,
        amount: Double,
        invoice: InvoiceEntity?
    ) {
        val ctx = requireContext()
        val userId = SessionManager.getUserId(ctx)
        val username = SessionManager.getUsername(ctx).trim()
        if (!SessionManager.isSessionUnlocked(ctx) || userId <= 0L || username.isEmpty()) {
            Toast.makeText(ctx, R.string.p2p_session_locked_error, Toast.LENGTH_SHORT).show()
            return
        }

        lifecycleScope.launch(Dispatchers.IO) {
            val db = AppDatabase.getDatabase(ctx)
            if (!SessionManager.isSessionUnlocked(ctx) || SessionManager.getUserId(ctx) != userId) {
                withContext(Dispatchers.Main) {
                    if (isAdded) Toast.makeText(ctx, R.string.p2p_session_locked_error, Toast.LENGTH_SHORT).show()
                }
                return@launch
            }
            val result = LedgerRepository.executeBillPayment(
                db = db,
                payerUserId = userId,
                payerUsername = username,
                preferredAccountId = account.id,
                title = title,
                category = category,
                code = code,
                amount = amount,
                invoice = invoice,
                appContext = ctx
            )

            withContext(Dispatchers.Main) {
                if (!isAdded) return@withContext
                when (result) {
                    is LedgerRepository.BillPayResult.Success -> {
                        AppAudio.playClick(ctx)
                        FinanceWidgetProvider.updateAll(ctx)
                        loadBills()

                        ScreenSecurityHelper.showSecure(
                            AlertDialog.Builder(ctx)
                                .setTitle("🎉 Thanh toán thành công!")
                                .setMessage("Đã thanh toán hóa đơn $title với số tiền ${CurrencyFormatter.format(result.paidAmount, result.account.currency)}.")
                                .setPositiveButton("Hoàn tất", null)
                        )
                    }
                    LedgerRepository.BillPayResult.InvalidAmount -> {
                        Toast.makeText(ctx, getString(R.string.error_invalid_amount, "VND"), Toast.LENGTH_LONG).show()
                    }
                    LedgerRepository.BillPayResult.VndAccountRequired -> {
                        Toast.makeText(ctx, R.string.bills_vnd_account_required, Toast.LENGTH_LONG).show()
                    }
                    is LedgerRepository.BillPayResult.InsufficientFunds -> {
                        Toast.makeText(ctx, R.string.p2p_insufficient_funds, Toast.LENGTH_LONG).show()
                    }
                    LedgerRepository.BillPayResult.AccessDeniedOrAlreadyPaid -> {
                        Toast.makeText(ctx, R.string.bills_access_denied, Toast.LENGTH_LONG).show()
                        loadBills()
                    }
                }
            }
        }
    }

    private fun showPhoneTopupDialog() {
        val phoneInput = EditText(requireContext()).apply {
            hint = "Nhập số điện thoại (vd: 0912345678)"
            inputType = android.text.InputType.TYPE_CLASS_PHONE
            setPadding(48, 36, 48, 36)
        }

        val denominations = arrayOf("50.000 ₫", "100.000 ₫", "200.000 ₫", "500.000 ₫")
        val amounts = doubleArrayOf(50000.0, 100000.0, 200000.0, 500000.0)

        ScreenSecurityHelper.showSecure(
            AlertDialog.Builder(requireContext())
                .setTitle("📱 Nạp tiền điện thoại")
                .setView(phoneInput)
                .setItems(denominations) { _, which ->
                    val phone = phoneInput.text.toString().trim().ifEmpty { "0988888888" }
                    confirmAndPayDirect("Nạp ĐT $phone", "bills", phone, amounts[which], null)
                }
                .setNegativeButton("Hủy", null)
        )
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
