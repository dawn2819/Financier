package com.financier.app.ui.ai

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModelProvider
import androidx.recyclerview.widget.LinearLayoutManager
import com.financier.app.R
import com.financier.app.common.AuthVault
import com.financier.app.common.CurrencyFormatter
import com.financier.app.common.ScreenSecurityHelper
import com.financier.app.common.SecureStorageException
import com.financier.app.common.SessionManager
import com.financier.app.data.local.entity.AiActionDraftEntity
import com.financier.app.data.repository.AiGuardrails
import com.financier.app.data.repository.ModelDiscoveryResult
import com.financier.app.databinding.FragmentAiChatBinding
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.switchmaterial.SwitchMaterial
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout

class AiChatFragment : Fragment() {

    private var _binding: FragmentAiChatBinding? = null
    private val binding get() = _binding!!
    private lateinit var viewModel: AiChatViewModel
    private lateinit var chatAdapter: ChatAdapter

    private var activeDraftDialog: AlertDialog? = null
    private var shownDraftId: String? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentAiChatBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val userId = SessionManager.getUserId(requireContext())
        viewModel = ViewModelProvider(
            this,
            AiChatViewModel.Factory(requireContext(), userId)
        )[AiChatViewModel::class.java]

        setupChat()
        setupQuickChips()
        setupAiSettings()
        observeData()
        updateModeStatus()
    }

    private fun setupChat() {
        chatAdapter = ChatAdapter()
        binding.rvChat.apply {
            layoutManager = LinearLayoutManager(requireContext()).apply {
                stackFromEnd = true
            }
            adapter = chatAdapter
        }

        binding.btnSend.setOnClickListener { sendMessage() }

        binding.etInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                sendMessage()
                true
            } else {
                false
            }
        }
    }

    private fun setupQuickChips() {
        val quickChipMappings = listOf(
            binding.chipAnalyze to R.string.chip_analyze,
            binding.chipSaving to R.string.chip_saving,
            binding.chipBills to R.string.chip_bills
        )
        quickChipMappings.forEach { (chip, promptRes) ->
            chip.setOnClickListener {
                if (viewModel.isLoading.value == true) return@setOnClickListener
                binding.etInput.setText(getString(promptRes))
                sendMessage()
            }
        }
    }

    private fun setupAiSettings() {
        binding.btnAiSettings.setOnClickListener {
            showApiKeyDialog()
        }
        binding.chipAiMode.setOnClickListener {
            toggleAiMode()
        }
    }

    private fun toggleAiMode() {
        val context = requireContext()
        if (!SessionManager.isSessionUnlocked(context)) {
            Toast.makeText(context, R.string.p2p_session_locked_error, Toast.LENGTH_SHORT).show()
            return
        }
        val userId = SessionManager.getUserId(context)
        if (userId <= 0L) return

        if (isCloudActive(context, userId)) {
            AuthVault.setAiCloudMode(context, userId, enabled = false)
            updateModeStatus()
            Toast.makeText(context, R.string.ai_switched_to_local_toast, Toast.LENGTH_SHORT).show()
            return
        }

        if (!SessionManager.hasGeminiApiKey(context)) {
            Toast.makeText(context, R.string.ai_cloud_consent_need_key, Toast.LENGTH_SHORT).show()
            showApiKeyDialog(suggestEnableCloud = true)
            return
        }

        if (!AuthVault.hasAcceptedAiCloudConsent(context, userId)) {
            showCloudConsentDialog { enableCloudAfterConsent(context, userId) }
        } else {
            enableCloudAfterConsent(context, userId)
        }
    }

    private fun enableCloudAfterConsent(context: Context, userId: Long) {
        try {
            AuthVault.setAiCloudMode(context, userId, enabled = true, consentAccepted = true)
            viewModel.startNewConversation()
            updateModeStatus()
            Toast.makeText(context, R.string.ai_switched_to_cloud_toast, Toast.LENGTH_SHORT).show()
        } catch (_: SecureStorageException) {
            Toast.makeText(context, R.string.keystore_unavailable_error, Toast.LENGTH_LONG).show()
        }
    }

    private fun isCloudActive(context: Context, userId: Long): Boolean {
        if (!SessionManager.isSessionUnlocked(context) || userId <= 0L) return false
        return AuthVault.isAiCloudModeEnabled(context, userId) &&
            AuthVault.hasAcceptedAiCloudConsent(context, userId) &&
            SessionManager.hasGeminiApiKey(context)
    }

    private fun updateModeStatus() {
        if (_binding == null || !isAdded) return
        val context = requireContext()
        val userId = SessionManager.getUserId(context)
        if (isCloudActive(context, userId)) {
            val selectedModel = AuthVault.getSelectedAiModel(context, userId)
                .ifBlank { getString(R.string.ai_settings_model_auto) }
            binding.tvAiModeStatus.text = getString(R.string.ai_mode_cloud_label, selectedModel)
            binding.tvAiModeStatus.setTextColor(ContextCompat.getColor(context, R.color.primary))
            binding.chipAiMode.text = getString(R.string.ai_mode_chip_cloud)
        } else {
            binding.tvAiModeStatus.text = getString(R.string.ai_mode_on_device_label)
            binding.tvAiModeStatus.setTextColor(ContextCompat.getColor(context, R.color.on_surface_variant))
            binding.chipAiMode.text = getString(R.string.ai_mode_chip_local)
        }
    }

    override fun onResume() {
        super.onResume()
        if (::viewModel.isInitialized) {
            viewModel.ensureActiveSession()
            updateModeStatus()
        }
    }

    private fun showCloudConsentDialog(onAccepted: () -> Unit) {
        val context = requireContext()
        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(R.string.ai_cloud_consent_title)
            .setMessage(R.string.ai_cloud_consent_msg)
            .setPositiveButton(R.string.ai_cloud_consent_accept) { _, _ ->
                if (SessionManager.isSessionUnlocked(context)) {
                    onAccepted()
                }
            }
            .setNegativeButton(R.string.ai_cloud_consent_stay_local) { _, _ ->
                val userId = SessionManager.getUserId(context)
                if (userId > 0L && SessionManager.isSessionUnlocked(context)) {
                    runCatching { AuthVault.setAiCloudMode(context, userId, enabled = false) }
                }
                updateModeStatus()
            }
            .create()
        ScreenSecurityHelper.applySecureFlags(dialog.window)
        dialog.show()
    }

    private fun showApiKeyDialog(suggestEnableCloud: Boolean = false) {
        val context = requireContext()
        if (!SessionManager.isSessionUnlocked(context)) {
            Toast.makeText(context, R.string.p2p_session_locked_error, Toast.LENGTH_SHORT).show()
            return
        }
        val userId = SessionManager.getUserId(context)
        if (userId <= 0L) return

        val currentKey = SessionManager.getGeminiApiKey(context)
        val wasCloudEnabled = AuthVault.isAiCloudModeEnabled(context, userId)
        val density = resources.displayMetrics.density
        val pad = (16 * density).toInt()
        val gap = (12 * density).toInt()

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }

        val tvDesc = TextView(context).apply {
            text = getString(R.string.ai_settings_on_device_desc)
            textSize = 13f
            setTextColor(ContextCompat.getColor(context, R.color.on_surface_variant))
            setPadding(0, 0, 0, gap)
        }
        container.addView(tvDesc)

        val switchCloud = SwitchMaterial(context).apply {
            text = getString(R.string.ai_settings_cloud_switch)
            isChecked = wasCloudEnabled || suggestEnableCloud
            setPadding(0, 0, 0, gap / 2)
        }
        container.addView(switchCloud)

        val switchShareSummary = SwitchMaterial(context).apply {
            text = getString(R.string.ai_settings_share_summary_switch)
            isChecked = AuthVault.isAiShareAggregatedSummary(context, userId)
            setPadding(0, 0, 0, gap)
        }
        container.addView(switchShareSummary)

        val currentModelName = AuthVault.getSelectedAiModel(context, userId)
            .ifBlank { getString(R.string.ai_settings_model_auto) }
        val tvModel = TextView(context).apply {
            text = getString(R.string.ai_settings_model_label, currentModelName)
            textSize = 13f
            setTextColor(ContextCompat.getColor(context, R.color.on_surface))
            setPadding(0, 0, 0, gap / 2)
        }
        container.addView(tvModel)

        // Never prefill plaintext secret into EditText; mask input against shoulder-surfing.
        val input = TextInputEditText(context).apply {
            hint = getString(R.string.ai_key_new_hint)
            setText("")
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(true)
            textSize = 14f
            setTextColor(ContextCompat.getColor(context, R.color.on_surface))
        }
        val inputLayout = TextInputLayout(context).apply {
            boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
            endIconMode = TextInputLayout.END_ICON_PASSWORD_TOGGLE
            setBoxCornerRadii(12f, 12f, 12f, 12f)
            addView(input)
        }

        val btnRefreshModels = MaterialButton(
            context,
            null,
            com.google.android.material.R.attr.materialButtonOutlinedStyle
        ).apply {
            text = getString(R.string.ai_settings_refresh_models)
            textSize = 12f
            setOnClickListener {
                if (!SessionManager.isSessionUnlocked(context)) return@setOnClickListener
                val typedKey = input.text?.toString()?.trim().orEmpty()
                if (typedKey.isNotEmpty()) {
                    if (!isPlausibleApiKey(typedKey)) {
                        Toast.makeText(context, R.string.ai_settings_invalid_key_error, Toast.LENGTH_LONG).show()
                        return@setOnClickListener
                    }
                    runCatching { SessionManager.saveGeminiApiKey(context, typedKey) }
                }
                if (!SessionManager.hasGeminiApiKey(context)) {
                    Toast.makeText(context, R.string.ai_cloud_consent_need_key, Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                isEnabled = false
                text = getString(R.string.ai_settings_refreshing_models)
                viewModel.refreshAvailableModels { result ->
                    if (!isAdded) return@refreshAvailableModels
                    isEnabled = true
                    text = getString(R.string.ai_settings_refresh_models)
                    handleModelDiscoveryUi(context, userId, result, tvModel)
                }
            }
        }
        container.addView(btnRefreshModels)

        val keyHeader = TextView(context).apply {
            text = if (currentKey.isNotBlank()) {
                getString(R.string.ai_key_masked_status, maskApiKey(currentKey))
            } else {
                getString(R.string.ai_settings_key_header)
            }
            textSize = 12f
            setTextColor(ContextCompat.getColor(context, R.color.on_surface_variant))
            setPadding(0, gap, 0, gap / 2)
        }
        container.addView(keyHeader)
        container.addView(inputLayout)

        val btnOpenStudio = MaterialButton(
            context,
            null,
            com.google.android.material.R.attr.borderlessButtonStyle
        ).apply {
            text = getString(R.string.ai_settings_open_studio)
            textSize = 12f
            setOnClickListener {
                try {
                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://aistudio.google.com/app/apikey"))
                    startActivity(intent)
                } catch (e: Exception) {
                    Toast.makeText(
                        context,
                        getString(R.string.ai_settings_browser_error, e.message ?: "unknown"),
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
        container.addView(btnOpenStudio)

        val scrollView = ScrollView(context).apply { addView(container) }

        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(R.string.ai_settings_dialog_title)
            .setView(scrollView)
            .setPositiveButton(R.string.ai_settings_save_btn) { _, _ ->
                if (!SessionManager.isSessionUnlocked(context)) {
                    Toast.makeText(context, R.string.p2p_session_locked_error, Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                saveAiSettings(
                    context = context,
                    userId = userId,
                    enteredKey = input.text?.toString()?.trim().orEmpty(),
                    wantsCloud = switchCloud.isChecked,
                    shareSummary = switchShareSummary.isChecked,
                    wasCloudEnabled = wasCloudEnabled
                )
            }
            .setNegativeButton(R.string.ai_settings_clear_key_btn) { _, _ ->
                if (SessionManager.isSessionUnlocked(context)) {
                    runCatching {
                        SessionManager.saveGeminiApiKey(context, null)
                        AuthVault.saveSelectedAiModel(context, userId, null)
                        AuthVault.setAiCloudMode(context, userId, enabled = false, consentAccepted = false)
                    }
                }
                updateModeStatus()
                Toast.makeText(context, R.string.ai_settings_key_cleared_notice, Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton(R.string.ai_settings_close_btn, null)
            .create()

        ScreenSecurityHelper.applySecureFlags(dialog.window)
        dialog.show()
    }

    private fun handleModelDiscoveryUi(
        context: Context,
        userId: Long,
        result: ModelDiscoveryResult,
        tvModel: TextView
    ) {
        when (result) {
            is ModelDiscoveryResult.Success -> {
                tvModel.text = getString(R.string.ai_settings_model_label, result.selectedModel)
                updateModeStatus()
                Toast.makeText(
                    context,
                    getString(R.string.ai_settings_models_loaded, result.models.size, result.selectedModel),
                    Toast.LENGTH_SHORT
                ).show()
                if (result.models.size > 1) {
                    showModelPickerDialog(context, userId, result.models, result.selectedModel, tvModel)
                }
            }
            is ModelDiscoveryResult.HttpError -> {
                Toast.makeText(
                    context,
                    getString(R.string.ai_settings_models_http_error, result.code),
                    Toast.LENGTH_LONG
                ).show()
            }
            ModelDiscoveryResult.TlsError -> {
                Toast.makeText(context, R.string.ai_settings_models_tls_error, Toast.LENGTH_LONG).show()
            }
            is ModelDiscoveryResult.Failed -> {
                Toast.makeText(
                    context,
                    getString(R.string.ai_settings_models_error, result.reason),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun showModelPickerDialog(
        context: Context,
        userId: Long,
        models: List<String>,
        current: String,
        tvModel: TextView
    ) {
        val items = models.toTypedArray()
        val checkedIdx = models.indexOf(current).coerceAtLeast(0)
        val picker = MaterialAlertDialogBuilder(context)
            .setTitle(R.string.ai_settings_refresh_models)
            .setSingleChoiceItems(items, checkedIdx) { dialogInterface, which ->
                val chosen = items[which]
                if (SessionManager.isSessionUnlocked(context)) {
                    runCatching { AuthVault.saveSelectedAiModel(context, userId, chosen) }
                    tvModel.text = getString(R.string.ai_settings_model_label, chosen)
                    updateModeStatus()
                }
                dialogInterface.dismiss()
            }
            .setNegativeButton(R.string.ai_settings_close_btn, null)
            .create()
        ScreenSecurityHelper.applySecureFlags(picker.window)
        picker.show()
    }

    private fun saveAiSettings(
        context: Context,
        userId: Long,
        enteredKey: String,
        wantsCloud: Boolean,
        shareSummary: Boolean,
        wasCloudEnabled: Boolean
    ) {
        if (enteredKey.isNotEmpty() && !isPlausibleApiKey(enteredKey)) {
            Toast.makeText(context, R.string.ai_settings_invalid_key_error, Toast.LENGTH_LONG).show()
            return
        }

        try {
            if (enteredKey.isNotBlank()) {
                SessionManager.saveGeminiApiKey(context, enteredKey)
            }
            AuthVault.setAiShareAggregatedSummary(context, userId, shareSummary)

            val hasEffectiveKey = SessionManager.hasGeminiApiKey(context)
            if (!wantsCloud) {
                AuthVault.setAiCloudMode(context, userId, enabled = false)
                updateModeStatus()
                val msgRes = if (enteredKey.isNotBlank()) {
                    R.string.ai_settings_saved_key_notice
                } else {
                    R.string.ai_settings_saved_local_notice
                }
                Toast.makeText(context, msgRes, Toast.LENGTH_SHORT).show()
                return
            }

            if (!hasEffectiveKey) {
                AuthVault.setAiCloudMode(context, userId, enabled = false)
                updateModeStatus()
                Toast.makeText(context, R.string.ai_cloud_consent_need_key, Toast.LENGTH_SHORT).show()
                return
            }

            if (!AuthVault.hasAcceptedAiCloudConsent(context, userId)) {
                AuthVault.setAiCloudMode(context, userId, enabled = false)
                updateModeStatus()
                showCloudConsentDialog { enableCloudAfterConsent(context, userId) }
                return
            }

            AuthVault.setAiCloudMode(context, userId, enabled = true)
            if (!wasCloudEnabled) {
                viewModel.startNewConversation()
            }
            updateModeStatus()
            Toast.makeText(context, R.string.ai_settings_saved_cloud_notice, Toast.LENGTH_SHORT).show()
        } catch (_: SecureStorageException) {
            Toast.makeText(context, R.string.keystore_unavailable_error, Toast.LENGTH_LONG).show()
        }
    }

    private fun isPlausibleApiKey(key: String): Boolean {
        return key.length >= 16 && !key.any { it.isWhitespace() }
    }

    private fun maskApiKey(rawKey: String): String {
        val trimmed = rawKey.trim()
        if (trimmed.length <= 8) return "••••••••"
        return "${trimmed.take(4)}••••${trimmed.takeLast(4)}"
    }

    private fun sendMessage() {
        if (viewModel.isLoading.value == true) return
        if (!viewModel.ensureActiveSession()) {
            updateModeStatus()
            Toast.makeText(requireContext(), R.string.p2p_session_locked_error, Toast.LENGTH_SHORT).show()
            return
        }
        val text = binding.etInput.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return
        binding.etInput.setText("")
        viewModel.sendMessage(text)
    }

    private fun observeData() {
        viewModel.chatMessages.observe(viewLifecycleOwner) { messages ->
            chatAdapter.submitList(messages.toMutableList())
            if (messages.isNotEmpty()) {
                binding.rvChat.postDelayed({
                    if (_binding != null && isAdded) {
                        binding.rvChat.smoothScrollToPosition(messages.size - 1)
                    }
                }, 100)
            }
        }

        viewModel.isLoading.observe(viewLifecycleOwner) { loading ->
            binding.progressAi.visibility = if (loading) View.VISIBLE else View.GONE
            val enabled = !loading
            val alpha = if (loading) 0.5f else 1f
            binding.btnSend.isEnabled = enabled
            binding.btnSend.alpha = alpha
            binding.chipAnalyze.isEnabled = enabled
            binding.chipSaving.isEnabled = enabled
            binding.chipBills.isEnabled = enabled
        }

        viewModel.pendingDraft.observe(viewLifecycleOwner) { draft ->
            if (draft == null) {
                shownDraftId = null
                activeDraftDialog?.dismiss()
                activeDraftDialog = null
                return@observe
            }
            if (draft.draftId != shownDraftId) {
                shownDraftId = draft.draftId
                showDraftConfirmationDialog(draft)
            }
        }

        viewModel.actionFeedback.observe(viewLifecycleOwner) { feedback ->
            if (feedback == null) return@observe
            val (msg, ledgerChanged) = feedback
            if (msg.isNotBlank()) {
                Toast.makeText(requireContext(), msg, Toast.LENGTH_SHORT).show()
            }
            if (ledgerChanged) {
                parentFragmentManager.setFragmentResult("financier_ledger_changed", Bundle.EMPTY)
            }
            viewModel.consumeFeedback()
        }

        viewModel.suggestedSwitchLocal.observe(viewLifecycleOwner) { suggest ->
            if (suggest != true) return@observe
            val userId = SessionManager.getUserId(requireContext())
            if (isCloudActive(requireContext(), userId)) {
                Snackbar.make(binding.root, R.string.ai_suggest_switch_local_msg, Snackbar.LENGTH_LONG)
                    .setAction(R.string.ai_suggest_switch_local_action) {
                        val ctx = context ?: return@setAction
                        val uid = SessionManager.getUserId(ctx)
                        if (uid > 0L && SessionManager.isSessionUnlocked(ctx)) {
                            runCatching { AuthVault.setAiCloudMode(ctx, uid, enabled = false) }
                        }
                        updateModeStatus()
                        Toast.makeText(ctx, R.string.ai_switched_to_local_toast, Toast.LENGTH_SHORT).show()
                    }
                    .show()
            }
            viewModel.clearSuggestedSwitch()
        }
    }

    private fun showDraftConfirmationDialog(draft: AiActionDraftEntity) {
        activeDraftDialog?.dismiss()
        val context = requireContext()
        val remainingMinutes = (((draft.expiresAt - System.currentTimeMillis()).coerceAtLeast(60_000L)) + 59_999L) / 60_000L

        val message = when (draft.actionType) {
            AiGuardrails.ACTION_ADD_MANUAL_TRANSACTION -> {
                val txLabel = if (draft.txType == "INCOME") {
                    getString(R.string.ai_draft_tx_income)
                } else {
                    getString(R.string.ai_draft_tx_expense)
                }
                val actionLabel = getString(R.string.ai_draft_action_add_tx, txLabel)
                val walletName = draft.accountName?.takeIf { it.isNotBlank() } ?: "-"
                val amountFormatted = CurrencyFormatter.format(draft.amount, draft.currency)
                val noteDisplay = draft.note.ifBlank { "-" }
                getString(
                    R.string.ai_draft_details_add_tx,
                    actionLabel,
                    walletName,
                    draft.categoryName,
                    amountFormatted,
                    noteDisplay,
                    remainingMinutes.toInt()
                )
            }
            AiGuardrails.ACTION_ADJUST_BUDGET -> {
                val actionLabel = getString(R.string.ai_draft_action_adjust_budget)
                val currentLimitFormatted = draft.oldLimitAmount
                    ?.let { CurrencyFormatter.format(it, draft.currency) }
                    ?: "-"
                val proposedLimitFormatted = CurrencyFormatter.format(draft.amount, draft.currency)
                getString(
                    R.string.ai_draft_details_adjust_budget,
                    actionLabel,
                    draft.categoryName,
                    draft.budgetMonth ?: 1,
                    draft.budgetYear ?: 2026,
                    currentLimitFormatted,
                    proposedLimitFormatted,
                    remainingMinutes.toInt()
                )
            }
            else -> return
        }

        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(R.string.ai_draft_confirm_title)
            .setMessage(message)
            .setCancelable(false)
            .setPositiveButton(R.string.ai_draft_confirm_btn) { _, _ ->
                viewModel.confirmActionDraft(draft.draftId)
            }
            .setNegativeButton(R.string.ai_draft_cancel_btn) { _, _ ->
                viewModel.cancelActionDraft(draft.draftId)
            }
            .create()

        ScreenSecurityHelper.applySecureFlags(dialog.window)
        activeDraftDialog = dialog
        dialog.show()
    }

    override fun onDestroyView() {
        activeDraftDialog?.dismiss()
        activeDraftDialog = null
        shownDraftId = null
        super.onDestroyView()
        _binding = null
    }
}
