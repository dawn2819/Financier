package com.financier.app.ui.services

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.AbsoluteSizeSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.navigation.fragment.findNavController
import com.financier.app.R
import com.financier.app.common.AppAudio
import com.financier.app.common.CurrencyFormatter
import com.financier.app.common.ScreenSecurityHelper
import com.financier.app.common.SessionManager
import com.financier.app.data.local.AppDatabase
import com.financier.app.databinding.FragmentServicesHubBinding
import com.financier.app.databinding.LayoutServicesEnterpriseSectionBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ServicesHubFragment : Fragment() {

    private var _binding: FragmentServicesHubBinding? = null
    private val binding get() = _binding!!
    private var enterpriseBinding: LayoutServicesEnterpriseSectionBinding? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentServicesHubBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.btnBackServices.setOnClickListener {
            findNavController().popBackStack()
        }

        bindServiceCards()
        setupRows()
        setupEnterpriseSection()
    }

    override fun onResume() {
        super.onResume()
        setupEnterpriseSection()
    }

    private fun bindServiceCards() {
        setTwoLineCardText(binding.itemServiceP2p, R.string.services_send_money, R.string.services_row_send_sub)
        setTwoLineCardText(binding.btnQuickMyQr, R.string.services_receive_money, R.string.services_row_receive_sub)
        setTwoLineCardText(binding.btnViewAllBills, R.string.services_pay_bills, R.string.services_row_bills_sub)
        setTwoLineCardText(binding.btnQuickScanQr, R.string.services_scan_qr, R.string.services_row_qr_sub)
        setTwoLineCardText(binding.itemServiceBankLink, R.string.services_bank_links, R.string.services_row_bank_sub)
        setTwoLineCardText(binding.itemServiceNearby, R.string.services_nearby_atms, R.string.services_row_nearby_sub)
        setTwoLineCardText(binding.btnViewAllNews, R.string.services_financial_news, R.string.services_row_news_sub)
        setTwoLineCardText(binding.itemServiceCrypto, R.string.services_crypto_wallet, R.string.services_row_crypto_sub)
        setTwoLineCardText(binding.btnOpenEntertainment, R.string.services_entertainment, R.string.services_row_games_sub)
    }

    private fun setTwoLineCardText(
        target: TextView,
        @StringRes titleRes: Int,
        @StringRes subtitleRes: Int
    ) {
        val ctx = target.context
        val title = ctx.getString(titleRes)
        val subtitle = ctx.getString(subtitleRes)
        val titleColor = ContextCompat.getColor(ctx, R.color.on_surface)
        val subColor = ContextCompat.getColor(ctx, R.color.on_surface_variant)
        val montserratBold = ResourcesCompat.getFont(ctx, R.font.montserrat_bold)
        val interRegular = ResourcesCompat.getFont(ctx, R.font.inter_regular)

        val builder = SpannableStringBuilder()
        builder.append(title)
        if (montserratBold != null) {
            builder.setSpan(TypefaceSpan(montserratBold), 0, title.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        } else {
            builder.setSpan(StyleSpan(Typeface.BOLD), 0, title.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        builder.setSpan(AbsoluteSizeSpan(15, true), 0, title.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        builder.setSpan(ForegroundColorSpan(titleColor), 0, title.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)

        if (subtitle.isNotBlank() && subtitle != title) {
            val start = builder.length
            builder.append("\n").append(subtitle)
            if (interRegular != null) {
                builder.setSpan(TypefaceSpan(interRegular), start, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            builder.setSpan(AbsoluteSizeSpan(12, true), start, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            builder.setSpan(ForegroundColorSpan(subColor), start, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        target.text = builder
    }

    private fun setupRows() {
        binding.itemServiceP2p.setOnClickListener {
            AppAudio.playClick(requireContext())
            P2PTransferBottomSheet.newInstance().show(childFragmentManager, P2PTransferBottomSheet.TAG)
        }

        binding.btnQuickMyQr.setOnClickListener {
            AppAudio.playClick(requireContext())
            findNavController().navigate(R.id.action_services_to_receive_money)
        }

        binding.btnViewAllBills.setOnClickListener {
            AppAudio.playClick(requireContext())
            findNavController().navigate(R.id.action_services_to_bills_hub)
        }

        binding.btnQuickScanQr.setOnClickListener {
            AppAudio.playClick(requireContext())
            findNavController().navigate(R.id.action_services_to_qr)
        }

        binding.itemServiceBankLink.setOnClickListener {
            AppAudio.playClick(requireContext())
            findNavController().navigate(R.id.action_services_to_bank_link)
        }

        binding.itemServiceNearby.setOnClickListener {
            AppAudio.playClick(requireContext())
            findNavController().navigate(R.id.action_services_to_nearby)
        }

        binding.btnViewAllNews.setOnClickListener {
            AppAudio.playClick(requireContext())
            findNavController().navigate(R.id.action_services_to_news_feed)
        }

        binding.itemServiceCrypto.setOnClickListener {
            AppAudio.playClick(requireContext())
            findNavController().navigate(R.id.action_services_to_crypto)
        }

        binding.btnOpenEntertainment.setOnClickListener {
            AppAudio.playClick(requireContext())
            findNavController().navigate(R.id.action_services_to_entertainment_hub)
        }
    }

    private fun setupEnterpriseSection() {
        val ctx = context ?: return
        val isEnterpriseAdmin = SessionManager.isEnterpriseAdmin(ctx)
        if (!isEnterpriseAdmin) {
            enterpriseBinding?.root?.visibility = View.GONE
            return
        }

        val enterprise = enterpriseBinding ?: LayoutServicesEnterpriseSectionBinding.bind(
            binding.stubEnterpriseSection.inflate()
        ).also { created ->
            enterpriseBinding = created
            created.btnCreateInvoice.setOnClickListener {
                val clickCtx = context ?: return@setOnClickListener
                AppAudio.playClick(clickCtx)
                CreateInvoiceBottomSheet.newInstance().show(childFragmentManager, CreateInvoiceBottomSheet.TAG)
            }
            created.btnViewInvoices.setOnClickListener {
                val clickCtx = context ?: return@setOnClickListener
                AppAudio.playClick(clickCtx)
                showInvoiceListDialog()
            }
        }
        enterprise.root.visibility = View.VISIBLE
        updateInvoiceBadge()
    }

    private fun updateInvoiceBadge() {
        val appCtx = requireContext().applicationContext
        val userId = SessionManager.getUserId(appCtx)
        if (!SessionManager.isEnterpriseAdmin(appCtx) || userId <= 0L) return
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            val db = AppDatabase.getDatabase(appCtx)
            val count = db.invoiceDao().getInvoicesByCreatorSync(userId).size
            withContext(Dispatchers.Main) {
                if (!isAdded || _binding == null) return@withContext
                enterpriseBinding?.tvInvoiceCountBadge?.text = "$count hóa đơn"
            }
        }
    }

    private fun showInvoiceListDialog() {
        val appCtx = requireContext().applicationContext
        val userId = SessionManager.getUserId(appCtx)
        if (!SessionManager.isEnterpriseAdmin(appCtx) || userId <= 0L) return
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            val db = AppDatabase.getDatabase(appCtx)
            val invoices = db.invoiceDao().getInvoicesByCreatorSync(userId)
            val userCurrency = db.settingsDao().getSettingsByUser(userId)?.currency ?: "VND"

            withContext(Dispatchers.Main) {
                val hostCtx = context ?: return@withContext
                if (!isAdded || _binding == null) return@withContext
                if (invoices.isEmpty()) {
                    Toast.makeText(appCtx, "Chưa có hóa đơn nào được tạo", Toast.LENGTH_SHORT).show()
                    return@withContext
                }

                val items = invoices.map { inv ->
                    val statusIcon = if (inv.status == "PAID") "✓ ĐÃ THANH TOÁN" else "⏳ CHƯA THANH TOÁN"
                    val formatted = CurrencyFormatter.format(inv.amount, userCurrency)
                    "[${inv.billCode}] ${inv.title}\n• $formatted · Khách: @${inv.targetUsername}\n• Trạng thái: $statusIcon"
                }.toTypedArray()

                ScreenSecurityHelper.showSecure(
                    AlertDialog.Builder(hostCtx)
                        .setTitle("📋 Enterprise Invoices")
                        .setItems(items) { _, which ->
                            val selected = invoices[which]
                            val clipboard = appCtx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            val clip = ClipData.newPlainText("BillCode", selected.billCode)
                            clipboard?.setPrimaryClip(clip)
                            Toast.makeText(appCtx, "Copied: ${selected.billCode}", Toast.LENGTH_SHORT).show()
                        }
                        .setPositiveButton("+ New") { _, _ ->
                            if (isAdded) {
                                CreateInvoiceBottomSheet.newInstance().show(childFragmentManager, CreateInvoiceBottomSheet.TAG)
                            }
                        }
                        .setNegativeButton(R.string.cancel, null)
                )
            }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        enterpriseBinding = null
        _binding = null
    }
}
