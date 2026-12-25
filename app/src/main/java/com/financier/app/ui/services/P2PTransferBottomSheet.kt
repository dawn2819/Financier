package com.financier.app.ui.services

import android.app.Dialog
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.financier.app.R
import com.financier.app.common.AppAudio
import com.financier.app.common.AuthVault
import com.financier.app.common.BiometricCryptoManager
import com.financier.app.common.CurrencyFormatter
import com.financier.app.common.MoneyValidator
import com.financier.app.common.ProfileAuthHelper
import com.financier.app.common.ProfilePasswordVerifier
import com.financier.app.common.ScreenSecurityHelper
import com.financier.app.common.SecureStorageException
import com.financier.app.common.SecurityUtils
import com.financier.app.common.SessionManager
import com.financier.app.data.local.AppDatabase
import com.financier.app.data.local.entity.FinancialAccountEntity
import com.financier.app.data.local.entity.UserEntity
import com.financier.app.data.repository.LedgerRepository
import com.financier.app.databinding.BottomsheetP2pTransferBinding
import com.financier.app.widget.FinanceWidgetProvider
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class P2PTransferBottomSheet : BottomSheetDialogFragment() {

    private var _binding: BottomsheetP2pTransferBinding? = null
    private val binding get() = _binding!!

    private var senderAccounts = listOf<FinancialAccountEntity>()
    private val accountBalances = mutableMapOf<Long, Double>()
    private var selectedAccount: FinancialAccountEntity? = null
    private var validatedRecipient: UserEntity? = null
    private var currentUser: UserEntity? = null
    private var isBiometricEnabledForProfile = false
    private var activeClientRequestId: String = SecurityUtils.generateRandomTokenHex(16)
    private var recipientSearchJob: Job? = null

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog =
        ScreenSecurityHelper.secure(super.onCreateDialog(savedInstanceState))

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = BottomsheetP2pTransferBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onStart() {
        super.onStart()
        ScreenSecurityHelper.applySecureFlags(dialog?.window)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        if (!SessionManager.isSessionUnlocked(requireContext())) {
            Toast.makeText(requireContext(), R.string.p2p_session_locked_error, Toast.LENGTH_SHORT).show()
            dismiss()
            return
        }
        loadData()
        setupListeners()
        applyInitialArguments()
    }

    private fun applyInitialArguments() {
        arguments?.let { args ->
            val recipient = args.getString(ARG_RECIPIENT)
            val amount = args.getDouble(ARG_AMOUNT, 0.0)
            val note = args.getString(ARG_NOTE)

            if (!recipient.isNullOrBlank()) {
                binding.etRecipient.setText(recipient)
                debounceRecipientCheck(recipient)
            }
            if (amount > 0.0 && amount.isFinite()) {
                binding.etAmount.setText(java.math.BigDecimal.valueOf(amount).stripTrailingZeros().toPlainString())
            }
            if (!note.isNullOrBlank()) {
                binding.etNote.setText(note)
            }
        }
    }

    private fun loadData() {
        val ctx = requireContext()
        val userId = SessionManager.getUserId(ctx)
        if (!SessionManager.isSessionUnlocked(ctx) || userId <= 0L) {
            dismiss()
            return
        }
        lifecycleScope.launch(Dispatchers.IO) {
            val db = AppDatabase.getDatabase(ctx)
            currentUser = db.userDao().getUserById(userId)
            isBiometricEnabledForProfile = db.settingsDao().getSettingsByUser(userId)?.biometricEnabled == true
            val accounts = db.financialAccountDao().getAccountsByUserSync(userId)
            val allTx = db.transactionDao().getAllTransactionsSync(userId)

            val balances = mutableMapOf<Long, Double>()
            accounts.forEach { acc ->
                val txs = allTx.filter { it.accountId == acc.id }
                balances[acc.id] = LedgerRepository.computeAccountBalance(acc, txs).toDouble()
            }

            withContext(Dispatchers.Main) {
                if (!isAdded || _binding == null) return@withContext
                senderAccounts = accounts
                accountBalances.clear()
                accountBalances.putAll(balances)
                setupAccountSpinner()
            }
        }
    }

    private fun setupAccountSpinner() {
        if (!isAdded) return
        if (senderAccounts.isEmpty()) {
            binding.tvSourceBalance.text = "Bạn chưa có tài khoản nào để chuyển"
            binding.btnConfirmTransfer.isEnabled = false
            return
        }

        val items = senderAccounts.map { acc ->
            val bal = accountBalances[acc.id] ?: 0.0
            "${acc.name} (${CurrencyFormatter.format(bal, acc.currency)})"
        }

        val adapter = ArrayAdapter(requireContext(), android.R.layout.simple_spinner_dropdown_item, items)
        binding.spinnerSourceAccount.adapter = adapter
        binding.spinnerSourceAccount.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                selectedAccount = senderAccounts[position]
                activeClientRequestId = SecurityUtils.generateRandomTokenHex(16)
                val bal = accountBalances[selectedAccount?.id] ?: 0.0
                binding.tvSourceBalance.text = "Số dư khả dụng: ${CurrencyFormatter.format(bal, selectedAccount?.currency ?: "VND")}"
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        if (senderAccounts.isNotEmpty()) {
            selectedAccount = senderAccounts[0]
            val bal = accountBalances[selectedAccount?.id] ?: 0.0
            binding.tvSourceBalance.text = "Số dư khả dụng: ${CurrencyFormatter.format(bal, selectedAccount?.currency ?: "VND")}"
        }
    }

    private fun setupListeners() {
        // Quick amount chips
        binding.chip50k.setOnClickListener {
            activeClientRequestId = SecurityUtils.generateRandomTokenHex(16)
            binding.etAmount.setText("50000")
        }
        binding.chip100k.setOnClickListener {
            activeClientRequestId = SecurityUtils.generateRandomTokenHex(16)
            binding.etAmount.setText("100000")
        }
        binding.chip200k.setOnClickListener {
            activeClientRequestId = SecurityUtils.generateRandomTokenHex(16)
            binding.etAmount.setText("200000")
        }
        binding.chip500k.setOnClickListener {
            activeClientRequestId = SecurityUtils.generateRandomTokenHex(16)
            binding.etAmount.setText("500000")
        }

        // Recipient text watcher
        binding.etRecipient.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun afterTextChanged(s: Editable?) {
                activeClientRequestId = SecurityUtils.generateRandomTokenHex(16)
                val query = s?.toString()?.trim().orEmpty()
                debounceRecipientCheck(query)
            }
        })

        val resetRequestWatcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun afterTextChanged(s: Editable?) {
                activeClientRequestId = SecurityUtils.generateRandomTokenHex(16)
            }
        }
        binding.etAmount.addTextChangedListener(resetRequestWatcher)
        binding.etNote.addTextChangedListener(resetRequestWatcher)

        // Confirm transfer button
        binding.btnConfirmTransfer.setOnClickListener {
            validateAndProceed()
        }
    }

    private fun debounceRecipientCheck(query: String) {
        recipientSearchJob?.cancel()
        val cleanQuery = query.removePrefix("@").trim()
        if (cleanQuery.isBlank()) {
            validatedRecipient = null
            binding.tvRecipientFeedback.text = "Nhập tên tài khoản để kiểm tra"
            binding.tvRecipientFeedback.setTextColor(ContextCompat.getColor(requireContext(), R.color.on_surface_variant))
            return
        }

        recipientSearchJob = lifecycleScope.launch(Dispatchers.IO) {
            delay(300) // 300ms debounce
            val db = AppDatabase.getDatabase(requireContext())
            val user = db.userDao().getUserByUsername(cleanQuery)
            withContext(Dispatchers.Main) {
                if (!isAdded) return@withContext
                val currentUserId = SessionManager.getUserId(requireContext())
                if (user == null) {
                    validatedRecipient = null
                    binding.tvRecipientFeedback.text = "⚠ Không tìm thấy người dùng '@$cleanQuery'"
                    binding.tvRecipientFeedback.setTextColor(ContextCompat.getColor(requireContext(), R.color.error))
                } else if (user.id == currentUserId) {
                    validatedRecipient = null
                    binding.tvRecipientFeedback.text = "⚠ Không thể tự chuyển tiền cho chính mình"
                    binding.tvRecipientFeedback.setTextColor(ContextCompat.getColor(requireContext(), R.color.error))
                } else {
                    validatedRecipient = user
                    binding.tvRecipientFeedback.text = "✓ Người nhận: ${user.displayName} (@${user.username})"
                    binding.tvRecipientFeedback.setTextColor(ContextCompat.getColor(requireContext(), R.color.tertiary))
                }
            }
        }
    }

    private fun validateAndProceed() {
        val recipient = validatedRecipient
        if (recipient == null) {
            Toast.makeText(requireContext(), getString(R.string.p2p_user_not_found), Toast.LENGTH_SHORT).show()
            binding.etRecipient.requestFocus()
            return
        }

        val account = selectedAccount
        if (account == null) {
            Toast.makeText(requireContext(), "Vui lòng chọn tài khoản nguồn", Toast.LENGTH_SHORT).show()
            return
        }

        val amountStr = binding.etAmount.text.toString().trim()
        val parsedAmount = MoneyValidator.parsePositiveAmountString(amountStr, account.currency)
        if (parsedAmount == null) {
            Toast.makeText(
                requireContext(),
                getString(R.string.error_invalid_amount, account.currency),
                Toast.LENGTH_LONG
            ).show()
            binding.etAmount.requestFocus()
            return
        }
        val amount = parsedAmount.toDouble()

        val available = accountBalances[account.id] ?: 0.0
        if (amount > available) {
            Toast.makeText(requireContext(), getString(R.string.p2p_insufficient_funds), Toast.LENGTH_SHORT).show()
            return
        }

        val note = binding.etNote.text.toString().trim().ifEmpty { "Chuyển tiền nội bộ" }

        authenticateAndExecute(recipient, account, amount, note)
    }

    private fun authenticateAndExecute(
        recipient: UserEntity,
        account: FinancialAccountEntity,
        amount: Double,
        note: String
    ) {
        val ctx = requireContext()
        val userId = SessionManager.getUserId(ctx)
        val expectedToken = SessionManager.getSessionToken(ctx)
        if (!SessionManager.isSessionUnlocked(ctx) || userId <= 0L || expectedToken.isBlank()) {
            Toast.makeText(ctx, R.string.p2p_session_locked_error, Toast.LENGTH_SHORT).show()
            dismiss()
            return
        }

        val scope = AuthVault.profileLockoutScope(userId)
        val remainingLockout = try {
            AuthVault.getRemainingLockoutMs(ctx, scope)
        } catch (_: SecureStorageException) {
            Toast.makeText(ctx, R.string.keystore_unavailable_error, Toast.LENGTH_LONG).show()
            return
        }
        if (remainingLockout > 0L) {
            Toast.makeText(ctx, ProfilePasswordVerifier.formatLockoutMessage(ctx, remainingLockout), Toast.LENGTH_LONG).show()
            return
        }

        if (!isBiometricEnabledForProfile || !BiometricCryptoManager.canUseStrongBiometric(ctx)) {
            showPasswordFallbackDialog(recipient, account, amount, note, expectedToken)
            return
        }

        lifecycleScope.launch(Dispatchers.IO) {
            val unlockState = BiometricCryptoManager.prepareUnlockCipher(ctx, userId)
            if (unlockState is BiometricCryptoManager.UnlockCipherResult.Invalidated) {
                val db = AppDatabase.getDatabase(ctx)
                db.settingsDao().getSettingsByUser(userId)?.let {
                    db.settingsDao().insertSettings(it.copy(biometricEnabled = false))
                }
                isBiometricEnabledForProfile = false
            }

            withContext(Dispatchers.Main) {
                if (!isAdded || _binding == null) return@withContext
                when (unlockState) {
                    is BiometricCryptoManager.UnlockCipherResult.Ready -> {
                        val executor = ContextCompat.getMainExecutor(ctx)
                        val biometricPrompt = BiometricPrompt(
                            this@P2PTransferBottomSheet,
                            executor,
                            object : BiometricPrompt.AuthenticationCallback() {
                                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                                    super.onAuthenticationSucceeded(result)
                                    val cipher = result.cryptoObject?.cipher
                                    if (!BiometricCryptoManager.verifyUnlockResult(ctx, userId, cipher)) {
                                        val lockMs = runCatching {
                                            AuthVault.recordFailedAttempt(ctx, scope)
                                        }.getOrDefault(0L)
                                        if (lockMs > 0L) {
                                            Toast.makeText(ctx, ProfilePasswordVerifier.formatLockoutMessage(ctx, lockMs), Toast.LENGTH_LONG).show()
                                        } else {
                                            Toast.makeText(ctx, R.string.biometric_invalidated_notice, Toast.LENGTH_LONG).show()
                                            showPasswordFallbackDialog(recipient, account, amount, note, expectedToken)
                                        }
                                        return
                                    }
                                    runCatching { AuthVault.resetAttempts(ctx, scope) }
                                    executeDoubleEntryTransfer(recipient, account, amount, note, userId, expectedToken)
                                }

                                override fun onAuthenticationFailed() {
                                    super.onAuthenticationFailed()
                                    val lockMs = runCatching {
                                        AuthVault.recordFailedAttempt(ctx, scope)
                                    }.getOrDefault(0L)
                                    if (lockMs > 0L) {
                                        Toast.makeText(ctx, ProfilePasswordVerifier.formatLockoutMessage(ctx, lockMs), Toast.LENGTH_LONG).show()
                                    }
                                }

                                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                                    super.onAuthenticationError(errorCode, errString)
                                    if (errorCode == BiometricPrompt.ERROR_NEGATIVE_BUTTON) {
                                        showPasswordFallbackDialog(recipient, account, amount, note, expectedToken)
                                    } else if (errorCode != BiometricPrompt.ERROR_USER_CANCELED) {
                                        Toast.makeText(ctx, errString, Toast.LENGTH_SHORT).show()
                                    }
                                }
                            }
                        )

                        val promptInfo = BiometricPrompt.PromptInfo.Builder()
                            .setTitle(getString(R.string.p2p_confirm))
                            .setSubtitle("${CurrencyFormatter.format(amount, account.currency)} → @${recipient.username} (${account.name})")
                            .setNegativeButtonText(getString(R.string.p2p_use_password))
                            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
                            .build()

                        try {
                            biometricPrompt.authenticate(promptInfo, BiometricPrompt.CryptoObject(unlockState.cipher))
                        } catch (_: Exception) {
                            showPasswordFallbackDialog(recipient, account, amount, note, expectedToken)
                        }
                    }
                    BiometricCryptoManager.UnlockCipherResult.Invalidated -> {
                        Toast.makeText(ctx, R.string.biometric_invalidated_notice, Toast.LENGTH_LONG).show()
                        showPasswordFallbackDialog(recipient, account, amount, note, expectedToken)
                    }
                    BiometricCryptoManager.UnlockCipherResult.Unavailable -> {
                        showPasswordFallbackDialog(recipient, account, amount, note, expectedToken)
                    }
                }
            }
        }
    }

    private fun showPasswordFallbackDialog(
        recipient: UserEntity,
        account: FinancialAccountEntity,
        amount: Double,
        note: String,
        expectedToken: String
    ) {
        val ctx = requireContext()
        val userId = SessionManager.getUserId(ctx)
        ProfileAuthHelper.promptOwnerPassword(
            context = ctx,
            lifecycleOwner = viewLifecycleOwner,
            userId = userId,
            title = getString(R.string.p2p_confirm),
            message = "${CurrencyFormatter.format(amount, account.currency)} → @${recipient.username} (${account.name})",
            positiveLabel = getString(R.string.p2p_confirm),
            onVerified = { verifiedUser ->
                if (isAdded && verifiedUser.id == userId) {
                    executeDoubleEntryTransfer(recipient, account, amount, note, userId, expectedToken)
                }
            }
        )
    }

    private fun executeDoubleEntryTransfer(
        recipient: UserEntity,
        account: FinancialAccountEntity,
        amount: Double,
        note: String,
        expectedUserId: Long,
        expectedToken: String
    ) {
        val ctx = requireContext()
        val requestId = activeClientRequestId
        binding.btnConfirmTransfer.isEnabled = false

        lifecycleScope.launch(Dispatchers.IO) {
            if (!SessionManager.isSessionUnlocked(ctx) ||
                SessionManager.getUserId(ctx) != expectedUserId ||
                SessionManager.getSessionToken(ctx) != expectedToken
            ) {
                withContext(Dispatchers.Main) {
                    if (isAdded && _binding != null) {
                        binding.btnConfirmTransfer.isEnabled = true
                        Toast.makeText(ctx, R.string.p2p_session_locked_error, Toast.LENGTH_SHORT).show()
                    }
                }
                return@launch
            }

            val db = AppDatabase.getDatabase(ctx)
            val result = LedgerRepository.executeP2pTransfer(
                db = db,
                senderUserId = expectedUserId,
                recipientUsername = recipient.username,
                senderAccountId = account.id,
                amount = amount,
                note = note,
                clientRequestId = requestId,
                appContext = ctx
            )

            withContext(Dispatchers.Main) {
                if (!isAdded || _binding == null) return@withContext
                binding.btnConfirmTransfer.isEnabled = true
                when (result) {
                    is LedgerRepository.P2pTransferResult.Success -> {
                        activeClientRequestId = SecurityUtils.generateRandomTokenHex(16)
                        AppAudio.playClick(ctx)
                        FinanceWidgetProvider.updateAll(ctx)

                        val formattedTime = java.text.SimpleDateFormat(
                            "HH:mm:ss dd/MM/yyyy",
                            java.util.Locale.getDefault()
                        ).format(java.util.Date(result.timestampMs))

                        ScreenSecurityHelper.showSecure(
                            AlertDialog.Builder(ctx)
                                .setTitle("🎉 Chuyển tiền thành công!")
                                .setMessage(
                                    "Số tiền: ${CurrencyFormatter.format(result.amount, result.currency)}\n" +
                                    "Người nhận: ${result.recipientDisplayName} (@${result.recipientUsername})\n" +
                                    "Tài khoản nguồn: ${result.senderAccountName}\n" +
                                    "Mã giao dịch: ${result.txCode}\n" +
                                    "Thời gian: $formattedTime\n" +
                                    "Phí giao dịch: Miễn phí (0 ₫)"
                                )
                                .setPositiveButton("Hoàn tất") { dialog, _ ->
                                    dialog.dismiss()
                                    dismiss()
                                }
                                .setCancelable(false)
                        )
                    }
                    is LedgerRepository.P2pTransferResult.CurrencyMismatch -> {
                        Toast.makeText(
                            ctx,
                            getString(R.string.p2p_currency_mismatch, result.expectedCurrency),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    is LedgerRepository.P2pTransferResult.InsufficientFunds -> {
                        Toast.makeText(ctx, R.string.p2p_insufficient_funds, Toast.LENGTH_SHORT).show()
                        loadData()
                    }
                    is LedgerRepository.P2pTransferResult.Rejected -> {
                        val msgRes = when (result.reason) {
                            LedgerRepository.P2pRejectReason.INVALID_AMOUNT ->
                                getString(R.string.error_invalid_amount, account.currency)
                            LedgerRepository.P2pRejectReason.RECIPIENT_NOT_FOUND ->
                                getString(R.string.p2p_user_not_found)
                            else -> getString(R.string.error_generic)
                        }
                        Toast.makeText(ctx, msgRes, Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    companion object {
        const val TAG = "P2PTransferBottomSheet"
        private const val ARG_RECIPIENT = "arg_recipient"
        private const val ARG_AMOUNT = "arg_amount"
        private const val ARG_NOTE = "arg_note"

        fun newInstance(
            initialRecipient: String? = null,
            initialAmount: Double? = null,
            initialNote: String? = null
        ): P2PTransferBottomSheet {
            return P2PTransferBottomSheet().apply {
                arguments = Bundle().apply {
                    if (initialRecipient != null) putString(ARG_RECIPIENT, initialRecipient)
                    if (initialAmount != null) putDouble(ARG_AMOUNT, initialAmount)
                    if (initialNote != null) putString(ARG_NOTE, initialNote)
                }
            }
        }
    }
}