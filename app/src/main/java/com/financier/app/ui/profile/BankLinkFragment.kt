package com.financier.app.ui.profile

import android.Manifest
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.navigation.fragment.findNavController
import com.financier.app.R
import com.financier.app.common.ScreenSecurityHelper
import com.financier.app.common.SessionManager
import com.financier.app.data.bank.BankSmsParser
import com.financier.app.data.local.AppDatabase
import com.financier.app.data.repository.LedgerRepository
import com.financier.app.databinding.FragmentBankLinkBinding
import com.financier.app.widget.FinanceWidgetProvider
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class BankLinkFragment : Fragment() {

    private var _binding: FragmentBankLinkBinding? = null
    private val binding get() = _binding!!

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        val receiveSmsGranted = permissions[Manifest.permission.RECEIVE_SMS] ?: false
        val readSmsGranted = permissions[Manifest.permission.READ_SMS] ?: false

        if (receiveSmsGranted && readSmsGranted) {
            updateUiState(true)
            Toast.makeText(requireContext(), "Quyền SMS đã được cấp thành công!", Toast.LENGTH_SHORT).show()
        } else {
            updateUiState(false)
            Toast.makeText(requireContext(), "Quyền SMS bị từ chối.", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentBankLinkBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.btnBack.setOnClickListener {
            findNavController().navigateUp()
        }

        binding.btnGrantPermission.setOnClickListener {
            showSmsDisclosure()
        }

        binding.btnScanHistory.setOnClickListener {
            scanInboxSms()
        }

        checkSmsPermissions()
    }

    private fun checkSmsPermissions() {
        val receiveGranted = ContextCompat.checkSelfPermission(
            requireContext(), Manifest.permission.RECEIVE_SMS
        ) == PackageManager.PERMISSION_GRANTED
        val readGranted = ContextCompat.checkSelfPermission(
            requireContext(), Manifest.permission.READ_SMS
        ) == PackageManager.PERMISSION_GRANTED

        updateUiState(receiveGranted && readGranted)
    }

    private fun showSmsDisclosure() {
        val dialog = MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.sms_disclosure_title)
            .setMessage(R.string.sms_disclosure_message)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.sms_disclosure_continue) { _, _ ->
                val perms = mutableListOf(
                    Manifest.permission.RECEIVE_SMS,
                    Manifest.permission.READ_SMS
                )
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    ContextCompat.checkSelfPermission(
                        requireContext(),
                        Manifest.permission.POST_NOTIFICATIONS
                    ) != PackageManager.PERMISSION_GRANTED
                ) {
                    perms.add(Manifest.permission.POST_NOTIFICATIONS)
                }
                requestPermissionLauncher.launch(perms.toTypedArray())
            }
            .create()
        ScreenSecurityHelper.applySecureFlags(dialog.window)
        dialog.show()
    }

    private fun updateUiState(isGranted: Boolean) {
        if (isGranted) {
            binding.tvStatusDesc.text = "Quyền giám sát SMS đang hoạt động. Ứng dụng sẽ tự động phát hiện biến động số dư từ tin nhắn các ngân hàng và thêm giao dịch mới."
            binding.tvStatusDesc.setTextColor(ContextCompat.getColor(requireContext(), R.color.primary))
            binding.btnGrantPermission.visibility = View.GONE
            binding.btnScanHistory.visibility = View.VISIBLE
        } else {
            binding.tvStatusDesc.text = getString(R.string.sms_permission_required)
            binding.tvStatusDesc.setTextColor(ContextCompat.getColor(requireContext(), R.color.on_surface_variant))
            binding.btnGrantPermission.visibility = View.VISIBLE
            binding.btnScanHistory.visibility = View.GONE
        }
    }

    private fun scanInboxSms() {
        val ctx = requireContext()
        val userId = SessionManager.getUserId(ctx)
        if (!SessionManager.isSessionUnlocked(ctx) || userId <= 0L) {
            Toast.makeText(ctx, R.string.p2p_session_locked_error, Toast.LENGTH_SHORT).show()
            return
        }

        binding.btnScanHistory.isEnabled = false
        binding.btnScanHistory.text = "Đang quét..."

        lifecycleScope.launch(Dispatchers.IO) {
            val db = AppDatabase.getDatabase(ctx)
            var importedCount = 0
            var skippedUnlinkedOrAmbiguous = 0

            val uri = Uri.parse("content://sms/inbox")
            val projection = arrayOf("body", "address", "date")
            val cursor: Cursor? = try {
                ctx.contentResolver.query(uri, projection, null, null, "date DESC")
            } catch (_: SecurityException) {
                null
            }

            cursor?.use {
                val bodyIndex = it.getColumnIndexOrThrow("body")
                val addressIndex = it.getColumnIndexOrThrow("address")
                val dateIndex = it.getColumnIndexOrThrow("date")

                while (it.moveToNext()) {
                    if (!SessionManager.isSessionUnlocked(ctx) || SessionManager.getUserId(ctx) != userId) {
                        break
                    }
                    val body = it.getString(bodyIndex) ?: continue
                    val sender = it.getString(addressIndex) ?: continue
                    val timestamp = it.getLong(dateIndex)

                    if (!BankSmsParser.isBankSender(sender)) continue

                    when (LedgerRepository.importBankSms(db, userId, sender, body, timestamp, appContext = ctx)) {
                        is LedgerRepository.SmsImportResult.Imported -> importedCount++
                        is LedgerRepository.SmsImportResult.MissingLinkedAccount,
                        is LedgerRepository.SmsImportResult.AmbiguousLinkedAccounts -> skippedUnlinkedOrAmbiguous++
                        LedgerRepository.SmsImportResult.Duplicate,
                        LedgerRepository.SmsImportResult.InvalidOrUnsupported -> Unit
                    }
                }
            }

            if (importedCount > 0) {
                FinanceWidgetProvider.updateAll(ctx)
            }

            withContext(Dispatchers.Main) {
                if (!isAdded || _binding == null) return@withContext
                binding.btnScanHistory.isEnabled = true
                binding.btnScanHistory.text = getString(R.string.scan_old_sms)
                val msg = if (skippedUnlinkedOrAmbiguous > 0) {
                    getString(R.string.sms_skipped_summary, importedCount, skippedUnlinkedOrAmbiguous)
                } else {
                    getString(R.string.scan_old_sms_success, importedCount)
                }
                Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
