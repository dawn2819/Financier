package com.financier.app.ui.profile

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.navigation.fragment.findNavController
import com.financier.app.R
import com.financier.app.common.AppAudio
import com.financier.app.common.AppThemePreferences
import com.financier.app.common.AuthVault
import com.financier.app.common.BiometricCryptoManager
import com.financier.app.common.DeviceEnvironmentAdvisor
import com.financier.app.common.LocaleHelper
import com.financier.app.common.ProfileAuthHelper
import com.financier.app.common.ScreenSecurityHelper
import com.financier.app.common.SecureStorageException
import com.financier.app.common.SessionManager
import com.financier.app.data.backup.BackupUiHelper
import com.financier.app.data.backup.ProfileBackupManager
import com.financier.app.data.local.AppDatabase
import com.financier.app.data.local.entity.AppSettingsEntity
import com.financier.app.databinding.FragmentProfileBinding
import com.financier.app.ui.auth.LoginActivity
import com.financier.app.ui.transactions.ManageCategoriesBottomSheet
import com.financier.app.widget.FinanceWidgetProvider
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

class ProfileFragment : Fragment() {
    private var _binding: FragmentProfileBinding? = null
    private val binding get() = _binding!!
    private var currentSettings: AppSettingsEntity? = null
    private var isLoadingSettings = true // Prevent toggle listeners firing during load
    private var pendingBackupRecoveryPassword: String? = null

    private val requestNotificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted && isAdded) {
            Toast.makeText(
                requireContext(),
                R.string.notifications_permission_denied_notice,
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private val pickImageLauncher = registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        uri?.let { handleAvatarSelected(it) }
    }

    private val createBackupLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri: Uri? ->
        val recoveryPass = pendingBackupRecoveryPassword
        pendingBackupRecoveryPassword = null
        if (uri == null || recoveryPass.isNullOrEmpty()) return@registerForActivityResult
        val ctx = requireContext()
        val uid = SessionManager.getUserId(ctx)
        if (!SessionManager.isSessionUnlocked(ctx) || uid <= 0L) {
            Toast.makeText(ctx, R.string.p2p_session_locked_error, Toast.LENGTH_SHORT).show()
            return@registerForActivityResult
        }
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val db = AppDatabase.getDatabase(ctx.applicationContext)
                val summary = ctx.contentResolver.openOutputStream(uri)?.use { out ->
                    ProfileBackupManager.exportProfileBackup(
                        db = db,
                        userId = uid,
                        outputStream = out,
                        recoveryPassword = recoveryPass
                    )
                } ?: throw IllegalStateException("Unable to open destination file.")
                withContext(Dispatchers.Main) {
                    if (isAdded) {
                        Toast.makeText(
                            ctx,
                            getString(R.string.backup_export_success, summary.transactionCount, summary.accountCount),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    if (isAdded) {
                        Toast.makeText(
                            ctx,
                            getString(R.string.backup_export_failed, e.message ?: "Unknown error"),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }
    }

    private val openBackupLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        uri ?: return@registerForActivityResult
        val ctx = requireContext()
        if (!SessionManager.isSessionUnlocked(ctx) || SessionManager.getUserId(ctx) <= 0L) {
            Toast.makeText(ctx, R.string.p2p_session_locked_error, Toast.LENGTH_SHORT).show()
            return@registerForActivityResult
        }
        BackupUiHelper.startRestoreFlow(ctx, viewLifecycleOwner, uri) { result ->
            if (!isAdded) return@startRestoreFlow
            val restoredDialog = MaterialAlertDialogBuilder(ctx)
                .setTitle(R.string.backup_restore_done_title)
                .setMessage(
                    getString(
                        R.string.backup_restore_done_msg,
                        result.username,
                        result.importedAccounts,
                        result.importedTransactions
                    )
                )
                .setPositiveButton(android.R.string.ok, null)
                .create()
            ScreenSecurityHelper.applySecureFlags(restoredDialog.window)
            restoredDialog.show()
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentProfileBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val userId = SessionManager.getUserId(requireContext())

        // Load user info
        binding.tvDisplayName.text = SessionManager.getDisplayName(requireContext())
        binding.tvUsername.text = "@${SessionManager.getUsername(requireContext())}"

        binding.ivProfileAvatar.setOnClickListener {
            pickImageLauncher.launch("image/*")
        }
        loadAvatar()

        // Load settings (sets isLoadingSettings = false when done)
        loadSettings(userId)

        // Language switcher
        binding.rowLanguage.setOnClickListener { AppAudio.playClick(requireContext()); showLanguageDialog() }

        // Currency switcher
        binding.rowCurrency.setOnClickListener { AppAudio.playClick(requireContext()); showCurrencyDialog() }
        binding.rowAppearance.setOnClickListener { AppAudio.playClick(requireContext()); showAppearanceDialog() }

        // Manage accounts — navigate to ManageAccountsFragment
        binding.rowManageAccounts.setOnClickListener {
            findNavController().navigate(R.id.manageAccountsFragment)
        }

        // Manage dynamic categories (Income + Expense)
        binding.rowManageCategories.setOnClickListener {
            AppAudio.playClick(requireContext())
            ManageCategoriesBottomSheet().show(parentFragmentManager, "manage_categories")
        }

        // Export encrypted profile backup (recent auth + recovery passphrase + SAF CreateDocument)
        binding.rowBackupExport.setOnClickListener {
            AppAudio.playClick(requireContext())
            val ctx = requireContext()
            val uid = SessionManager.getUserId(ctx)
            if (!SessionManager.isSessionUnlocked(ctx) || uid <= 0L) {
                Toast.makeText(ctx, R.string.p2p_session_locked_error, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            ProfileAuthHelper.promptOwnerPassword(
                context = ctx,
                lifecycleOwner = viewLifecycleOwner,
                userId = uid,
                title = getString(R.string.backup_export_title),
                message = getString(R.string.backup_auth_required_msg),
                positiveLabel = getString(R.string.continue_action),
                onVerified = {
                    if (!isAdded || _binding == null) return@promptOwnerPassword
                    BackupUiHelper.promptExportRecoveryPassword(ctx) { recoveryPass ->
                        pendingBackupRecoveryPassword = recoveryPass
                        val username = SessionManager.getUsername(ctx).ifBlank { "profile" }
                        val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US)
                            .format(java.util.Date())
                        createBackupLauncher.launch("financier_${username}_$stamp.fnbak")
                    }
                }
            )
        }

        // Restore encrypted profile backup into a new isolated profile (recent auth + SAF OpenDocument)
        binding.rowBackupRestore.setOnClickListener {
            AppAudio.playClick(requireContext())
            val ctx = requireContext()
            val uid = SessionManager.getUserId(ctx)
            if (!SessionManager.isSessionUnlocked(ctx) || uid <= 0L) {
                Toast.makeText(ctx, R.string.p2p_session_locked_error, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            ProfileAuthHelper.promptOwnerPassword(
                context = ctx,
                lifecycleOwner = viewLifecycleOwner,
                userId = uid,
                title = getString(R.string.backup_restore_title),
                message = getString(R.string.backup_auth_required_msg),
                positiveLabel = getString(R.string.continue_action),
                onVerified = {
                    if (isAdded && _binding != null) {
                        openBackupLauncher.launch(arrayOf("*/*"))
                    }
                }
            )
        }

        // Bank SMS Link
        binding.rowBankLink.setOnClickListener {
            findNavController().navigate(R.id.action_profile_to_bank_link)
        }

        binding.rowNearbyAtms.setOnClickListener {
            findNavController().navigate(R.id.action_profile_to_nearby_places)
        }

        binding.rowCryptoWallet.setOnClickListener {
            findNavController().navigate(R.id.action_profile_to_crypto)
        }

        // App PIN management (owner password required)
        binding.rowAppPin.setOnClickListener {
            AppAudio.playClick(requireContext())
            val uid = SessionManager.getUserId(requireContext())
            if (!SessionManager.isSessionUnlocked(requireContext()) || uid <= 0L) {
                Toast.makeText(requireContext(), R.string.p2p_session_locked_error, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            ProfileAuthHelper.promptOwnerPassword(
                context = requireContext(),
                lifecycleOwner = viewLifecycleOwner,
                userId = uid,
                title = getString(R.string.app_pin_manage_title),
                message = getString(R.string.app_pin_verify_password_msg),
                positiveLabel = getString(android.R.string.ok),
                onVerified = {
                    if (isAdded && _binding != null) {
                        showManageAppPinDialog(uid)
                    }
                }
            )
        }

        // Manual immediate lock
        binding.rowLockNow.setOnClickListener {
            AppAudio.playClick(requireContext())
            val ctx = requireContext()
            SessionManager.lockSession(ctx)
            FinanceWidgetProvider.updateAll(ctx)
            val intent = Intent(ctx, LoginActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
                putExtra("require_authentication", true)
            }
            startActivity(intent)
            requireActivity().finish()
        }

        // Sign out
        binding.btnSignOut.setOnClickListener {
            AppAudio.playClick(requireContext())
            val ctx = requireContext()
            SessionManager.clearSession(ctx)
            FinanceWidgetProvider.updateAll(ctx)
            val intent = Intent(ctx, LoginActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            }
            startActivity(intent)
            requireActivity().finish()
        }

        // Notifications toggle (handles runtime POST_NOTIFICATIONS on Android 13+)
        binding.switchNotifications.setOnCheckedChangeListener { _, checked ->
            if (!isLoadingSettings) {
                saveSettings { it.copy(notificationsOn = checked) }
                if (checked && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    val granted = ContextCompat.checkSelfPermission(
                        requireContext(),
                        Manifest.permission.POST_NOTIFICATIONS
                    ) == PackageManager.PERMISSION_GRANTED
                    if (!granted) {
                        requestNotificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                }
            }
        }

        // Device environment advisory (S13: purely advisory, never blocks ledger)
        updateDeviceEnvironmentStatus()
        binding.rowDeviceEnvironment.setOnClickListener {
            AppAudio.playClick(requireContext())
            showDeviceEnvironmentAdvisoryDialog()
        }

        // Strong Biometric (Class 3 + CryptoObject) toggle
        binding.switchBiometric.setOnCheckedChangeListener { _, checked ->
            if (isLoadingSettings) return@setOnCheckedChangeListener
            val ctx = requireContext()
            val uid = SessionManager.getUserId(ctx)
            if (!checked) {
                BiometricCryptoManager.invalidateEnrollment(ctx, uid)
                saveSettings { it.copy(biometricEnabled = false) }
                Toast.makeText(ctx, R.string.biometric_disabled_notice, Toast.LENGTH_SHORT).show()
                return@setOnCheckedChangeListener
            }

            if (!SessionManager.isSessionUnlocked(ctx) || uid <= 0L) {
                setBiometricSwitchSilently(false)
                Toast.makeText(ctx, R.string.p2p_session_locked_error, Toast.LENGTH_SHORT).show()
                return@setOnCheckedChangeListener
            }

            if (!BiometricCryptoManager.canUseStrongBiometric(ctx)) {
                setBiometricSwitchSilently(false)
                Toast.makeText(ctx, R.string.biometric_strong_unavailable, Toast.LENGTH_LONG).show()
                return@setOnCheckedChangeListener
            }

            ProfileAuthHelper.promptOwnerPassword(
                context = ctx,
                lifecycleOwner = viewLifecycleOwner,
                userId = uid,
                title = getString(R.string.biometric_enable_confirm_title),
                message = getString(R.string.biometric_enable_confirm_message),
                positiveLabel = getString(android.R.string.ok),
                onVerified = {
                    if (isAdded && _binding != null) {
                        beginStrongBiometricEnrollment(uid)
                    }
                },
                onCancelOrFail = {
                    if (isAdded && _binding != null) {
                        setBiometricSwitchSilently(false)
                    }
                }
            )
        }

        binding.switchBackgroundMusic.setOnCheckedChangeListener { _, checked ->
            if (!isLoadingSettings) {
                AppAudio.playClick(requireContext())
                AppAudio.setMusicEnabled(requireContext(), checked)
                if (checked) AppAudio.startMusic(requireContext()) else AppAudio.pauseMusic()
            }
        }

        binding.switchSoundEffects.setOnCheckedChangeListener { _, checked ->
            if (!isLoadingSettings) {
                AppAudio.playClick(requireContext())
                AppAudio.setSoundEffectsEnabled(requireContext(), checked)
            }
        }
    }

    private fun setBiometricSwitchSilently(checked: Boolean) {
        val currentBinding = _binding ?: return
        val wasLoading = isLoadingSettings
        isLoadingSettings = true
        currentBinding.switchBiometric.isChecked = checked
        isLoadingSettings = wasLoading
    }

    private fun beginStrongBiometricEnrollment(userId: Long) {
        val ctx = requireContext()
        val cipher = BiometricCryptoManager.prepareEnrollmentCipher(userId)
        if (cipher == null) {
            setBiometricSwitchSilently(false)
            Toast.makeText(ctx, R.string.biometric_strong_unavailable, Toast.LENGTH_LONG).show()
            return
        }

        val executor = ContextCompat.getMainExecutor(ctx)
        val prompt = BiometricPrompt(
            this,
            executor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    super.onAuthenticationSucceeded(result)
                    val authCipher = result.cryptoObject?.cipher
                    lifecycleScope.launch(Dispatchers.IO) {
                        val saved = BiometricCryptoManager.completeEnrollment(ctx, userId, authCipher)
                        withContext(Dispatchers.Main) {
                            if (!isAdded || _binding == null) return@withContext
                            if (saved) {
                                setBiometricSwitchSilently(true)
                                saveSettings { it.copy(biometricEnabled = true) }
                                Toast.makeText(ctx, R.string.biometric_enabled_notice, Toast.LENGTH_SHORT).show()
                            } else {
                                BiometricCryptoManager.invalidateEnrollment(ctx, userId)
                                setBiometricSwitchSilently(false)
                                Toast.makeText(ctx, R.string.biometric_strong_unavailable, Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    super.onAuthenticationError(errorCode, errString)
                    if (!isAdded || _binding == null) return
                    BiometricCryptoManager.invalidateEnrollment(ctx, userId)
                    setBiometricSwitchSilently(false)
                    if (errorCode != BiometricPrompt.ERROR_NEGATIVE_BUTTON &&
                        errorCode != BiometricPrompt.ERROR_USER_CANCELED
                    ) {
                        Toast.makeText(ctx, errString, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        )

        val promptInfo = BiometricPrompt.PromptInfo.Builder()
            .setTitle(getString(R.string.biometric_enable_confirm_title))
            .setSubtitle(getString(R.string.biometric_subtitle))
            .setNegativeButtonText(getString(R.string.cancel))
            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
            .build()

        try {
            prompt.authenticate(promptInfo, BiometricPrompt.CryptoObject(cipher))
        } catch (_: Exception) {
            BiometricCryptoManager.invalidateEnrollment(ctx, userId)
            setBiometricSwitchSilently(false)
            Toast.makeText(ctx, R.string.biometric_strong_unavailable, Toast.LENGTH_LONG).show()
        }
    }

    private fun showManageAppPinDialog(userId: Long) {
        val ctx = requireContext()
        val hasPin = AuthVault.hasAppPin(ctx, userId)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val pinInput = EditText(ctx).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            hint = getString(R.string.app_pin_enter_new_hint)
            setSingleLine(true)
        }
        val confirmInput = EditText(ctx).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            hint = getString(R.string.app_pin_confirm_new_hint)
            setSingleLine(true)
        }
        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(pinInput)
            addView(confirmInput)
        }

        val builder = AlertDialog.Builder(ctx)
            .setTitle(getString(if (hasPin) R.string.app_pin_change_action else R.string.app_pin_set_action))
            .setView(container)
            .setPositiveButton(android.R.string.ok, null)
            .setNegativeButton(R.string.cancel, null)

        if (hasPin) {
            builder.setNeutralButton(R.string.app_pin_remove_action) { _, _ ->
                try {
                    AuthVault.clearAppPin(ctx, userId)
                    binding.tvAppPinStatus.setText(R.string.app_pin_status_off)
                    Toast.makeText(ctx, R.string.app_pin_removed_notice, Toast.LENGTH_SHORT).show()
                } catch (_: SecureStorageException) {
                    Toast.makeText(ctx, R.string.keystore_unavailable_error, Toast.LENGTH_LONG).show()
                }
            }
        }

        val dialog = builder.create()
        ScreenSecurityHelper.applySecureFlags(dialog.window)
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val pin = pinInput.text?.toString()?.trim().orEmpty()
            val confirm = confirmInput.text?.toString()?.trim().orEmpty()
            if (!AuthVault.isValidPinFormat(pin)) {
                Toast.makeText(ctx, R.string.app_pin_format_error, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (pin != confirm) {
                Toast.makeText(ctx, R.string.app_pin_mismatch_error, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            lifecycleScope.launch(Dispatchers.IO) {
                val savedOk = try {
                    AuthVault.saveAppPin(ctx, userId, pin)
                    true
                } catch (_: SecureStorageException) {
                    false
                }
                withContext(Dispatchers.Main) {
                    if (!isAdded || _binding == null) return@withContext
                    if (savedOk) {
                        binding.tvAppPinStatus.setText(R.string.app_pin_status_on)
                        Toast.makeText(ctx, R.string.app_pin_saved_notice, Toast.LENGTH_SHORT).show()
                        dialog.dismiss()
                    } else {
                        Toast.makeText(ctx, R.string.keystore_unavailable_error, Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private fun loadSettings(userId: Long) {
        isLoadingSettings = true
        lifecycleScope.launch(Dispatchers.IO) {
            val ctx = requireContext()
            val db = AppDatabase.getDatabase(ctx)
            val settings = db.settingsDao().getSettingsByUser(userId)
            val hasPin = AuthVault.hasAppPin(ctx, userId)
            val strongAvailable = BiometricCryptoManager.canUseStrongBiometric(ctx)
            var effectiveBiometric = settings?.biometricEnabled ?: false
            var invalidated = false
            if (effectiveBiometric) {
                when (BiometricCryptoManager.prepareUnlockCipher(ctx, userId)) {
                    is BiometricCryptoManager.UnlockCipherResult.Ready -> {
                        effectiveBiometric = strongAvailable
                    }
                    BiometricCryptoManager.UnlockCipherResult.Invalidated -> {
                        effectiveBiometric = false
                        invalidated = true
                        settings?.let { db.settingsDao().insertSettings(it.copy(biometricEnabled = false)) }
                    }
                    BiometricCryptoManager.UnlockCipherResult.Unavailable -> {
                        effectiveBiometric = false
                    }
                }
            }
            withContext(Dispatchers.Main) {
                if (!isAdded || _binding == null) return@withContext
                currentSettings = settings
                binding.tvAppPinStatus.setText(
                    if (hasPin) R.string.app_pin_status_on else R.string.app_pin_status_off
                )
                binding.switchBackgroundMusic.isChecked = AppAudio.isMusicEnabled(ctx)
                binding.switchSoundEffects.isChecked = AppAudio.areSoundEffectsEnabled(ctx)
                settings?.let {
                    binding.switchNotifications.isChecked = it.notificationsOn
                    binding.switchBiometric.isChecked = effectiveBiometric
                    binding.tvCurrency.text = it.currency
                    binding.tvLanguage.text = if (it.language == "vi")
                        getString(R.string.lang_vietnamese)
                    else
                        getString(R.string.lang_english)
                } ?: run {
                    binding.switchBiometric.isChecked = false
                }
                if (invalidated) {
                    Toast.makeText(ctx, R.string.biometric_invalidated_notice, Toast.LENGTH_LONG).show()
                }
                val appearance = AppThemePreferences.selectedMode(ctx) ?: settings?.let {
                    if (it.darkMode) AppThemePreferences.DARK else AppThemePreferences.LIGHT
                } ?: AppThemePreferences.SYSTEM
                binding.tvAppearance.text = when (appearance) {
                    AppThemePreferences.DARK -> getString(R.string.theme_dark)
                    AppThemePreferences.LIGHT -> getString(R.string.theme_light)
                    else -> getString(R.string.theme_system)
                }
                isLoadingSettings = false
            }
        }
    }

    private fun showLanguageDialog() {
        val options = arrayOf(getString(R.string.lang_vietnamese), getString(R.string.lang_english))
        android.app.AlertDialog.Builder(requireContext())
            .setTitle(getString(R.string.language_label))
            .setItems(options) { _, which ->
                val lang = if (which == 0) "vi" else "en"
                saveSettings { it.copy(language = lang) }
                LocaleHelper.setLocale(requireContext(), lang)
                requireActivity().recreate()
            }.show()
    }

    private fun showCurrencyDialog() {
        val options = arrayOf("VND (₫)", "USD ($)")
        android.app.AlertDialog.Builder(requireContext())
            .setTitle(getString(R.string.currency_label))
            .setItems(options) { _, which ->
                val currency = if (which == 0) "VND" else "USD"
                binding.tvCurrency.text = currency
                saveSettings { it.copy(currency = currency) }
            }.show()
    }

    private fun showAppearanceDialog() {
        val options = arrayOf(
            getString(R.string.theme_system),
            getString(R.string.theme_light),
            getString(R.string.theme_dark)
        )
        val modes = arrayOf(AppThemePreferences.SYSTEM, AppThemePreferences.LIGHT, AppThemePreferences.DARK)
        val selected = AppThemePreferences.selectedMode(requireContext())
        val checked = modes.indexOf(selected).takeIf { it >= 0 } ?: 0
        ScreenSecurityHelper.showSecure(
            android.app.AlertDialog.Builder(requireContext())
                .setTitle(R.string.appearance_title)
                .setSingleChoiceItems(options, checked) { dialog, which ->
                    val chosenMode = modes[which]
                    AppThemePreferences.saveAndApply(requireContext(), chosenMode)
                    saveSettings { it.copy(darkMode = chosenMode != AppThemePreferences.LIGHT) }
                    binding.tvAppearance.text = options[which]
                    dialog.dismiss()
                }
                .setNegativeButton(R.string.cancel, null)
        )
    }

    private fun saveSettings(update: (AppSettingsEntity) -> AppSettingsEntity) {
        val userId = SessionManager.getUserId(requireContext())
        lifecycleScope.launch(Dispatchers.IO) {
            val db = AppDatabase.getDatabase(requireContext())
            val settings = db.settingsDao().getSettingsByUser(userId)
                ?: AppSettingsEntity(userId = userId)
            db.settingsDao().insertSettings(update(settings))
        }
    }

    private fun loadAvatar() {
        val ctx = context ?: return
        val path = SessionManager.getAvatarPath(ctx)
        if (path.isNullOrBlank()) {
            binding.ivProfileAvatar.setImageResource(R.drawable.ic_default_avatar)
            return
        }
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            val file = File(path)
            val bitmap = if (file.exists()) {
                runCatching { decodeSampledBitmap(file, 512) }.getOrNull()
            } else null
            withContext(Dispatchers.Main) {
                if (!isAdded || _binding == null) return@withContext
                if (bitmap != null) {
                    binding.ivProfileAvatar.setImageBitmap(bitmap)
                } else {
                    binding.ivProfileAvatar.setImageResource(R.drawable.ic_default_avatar)
                }
            }
        }
    }

    private fun handleAvatarSelected(uri: Uri) {
        val appCtx = requireContext().applicationContext
        val userId = SessionManager.getUserId(appCtx)
        if (userId <= 0L) return
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            try {
                val avatarFile = File(appCtx.filesDir, "avatar_${userId}.jpg")
                val wroteCompressed = saveDownsampledAvatarJpeg(appCtx, uri, avatarFile, maxDimensionPx = 512)
                if (!wroteCompressed) return@launch

                val absolutePath = avatarFile.absolutePath
                SessionManager.saveAvatarPath(appCtx, absolutePath)

                val db = AppDatabase.getDatabase(appCtx)
                val user = db.userDao().getUserById(userId)
                if (user != null) {
                    db.userDao().updateUser(user.copy(avatarPath = absolutePath))
                }

                withContext(Dispatchers.Main) {
                    if (isAdded && _binding != null) loadAvatar()
                }
            } catch (_: Exception) {
                // Fail safely without emitting storage/file paths to logcat.
            }
        }
    }

    private fun saveDownsampledAvatarJpeg(
        context: android.content.Context,
        sourceUri: Uri,
        destFile: File,
        maxDimensionPx: Int
    ): Boolean {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(sourceUri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, bounds)
        } ?: return false

        val srcW = bounds.outWidth
        val srcH = bounds.outHeight
        if (srcW <= 0 || srcH <= 0) return false

        var sampleSize = 1
        while ((srcW / sampleSize) > maxDimensionPx * 2 || (srcH / sampleSize) > maxDimensionPx * 2) {
            sampleSize *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        val decoded = context.contentResolver.openInputStream(sourceUri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, decodeOpts)
        } ?: return false

        val longest = maxOf(decoded.width, decoded.height)
        val scaled = if (longest > maxDimensionPx) {
            val scale = maxDimensionPx.toFloat() / longest.toFloat()
            val targetW = (decoded.width * scale).toInt().coerceAtLeast(1)
            val targetH = (decoded.height * scale).toInt().coerceAtLeast(1)
            Bitmap.createScaledBitmap(decoded, targetW, targetH, true).also {
                if (it !== decoded) decoded.recycle()
            }
        } else {
            decoded
        }
        return try {
            FileOutputStream(destFile).use { out ->
                scaled.compress(Bitmap.CompressFormat.JPEG, 88, out)
            }
            true
        } finally {
            scaled.recycle()
        }
    }

    private fun decodeSampledBitmap(file: File, maxDimensionPx: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val srcW = bounds.outWidth
        val srcH = bounds.outHeight
        if (srcW <= 0 || srcH <= 0) return null
        var sampleSize = 1
        while ((srcW / sampleSize) > maxDimensionPx * 2 || (srcH / sampleSize) > maxDimensionPx * 2) {
            sampleSize *= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        return BitmapFactory.decodeFile(file.absolutePath, opts)
    }

    private fun updateDeviceEnvironmentStatus() {
        val appCtx = context?.applicationContext ?: return
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.Default) {
            val assessment = DeviceEnvironmentAdvisor.assess(appCtx)
            withContext(Dispatchers.Main) {
                val currentBinding = _binding ?: return@withContext
                val ctx = context ?: return@withContext
                when (assessment.level) {
                    DeviceEnvironmentAdvisor.AdvisoryLevel.ROOT_SUSPECTED -> {
                        currentBinding.tvDeviceEnvironmentStatus.setText(R.string.device_env_status_root)
                        currentBinding.tvDeviceEnvironmentStatus.setTextColor(
                            ContextCompat.getColor(ctx, R.color.error)
                        )
                    }
                    DeviceEnvironmentAdvisor.AdvisoryLevel.DEVELOPER_OPTIONS_ONLY -> {
                        currentBinding.tvDeviceEnvironmentStatus.setText(R.string.device_env_status_dev)
                        currentBinding.tvDeviceEnvironmentStatus.setTextColor(
                            ContextCompat.getColor(ctx, R.color.primary)
                        )
                    }
                    DeviceEnvironmentAdvisor.AdvisoryLevel.NORMAL -> {
                        currentBinding.tvDeviceEnvironmentStatus.setText(R.string.device_env_status_normal)
                        currentBinding.tvDeviceEnvironmentStatus.setTextColor(
                            ContextCompat.getColor(ctx, R.color.on_surface_variant)
                        )
                    }
                }
            }
        }
    }

    private fun showDeviceEnvironmentAdvisoryDialog() {
        val appCtx = context?.applicationContext ?: return
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.Default) {
            val assessment = DeviceEnvironmentAdvisor.assess(appCtx)
            withContext(Dispatchers.Main) {
                if (!isAdded || _binding == null) return@withContext
                val ctx = requireContext()
                val devState = when (assessment.developerOptionsEnabled) {
                    true -> getString(R.string.device_env_value_enabled)
                    false -> getString(R.string.device_env_value_disabled)
                    null -> getString(R.string.device_env_value_unknown)
                }
                val rootState = if (assessment.rootIndicatorsDetected) {
                    "${getString(R.string.device_env_status_root)} (${assessment.matchedRootSignals.size})"
                } else {
                    getString(R.string.device_env_status_normal)
                }
                ScreenSecurityHelper.showSecure(
                    MaterialAlertDialogBuilder(ctx)
                        .setTitle(R.string.device_env_dialog_title)
                        .setMessage(getString(R.string.device_env_dialog_body, devState, rootState))
                        .setPositiveButton(android.R.string.ok, null)
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (_binding != null && isAdded) {
            updateDeviceEnvironmentStatus()
        }
    }

    override fun onDestroyView() { super.onDestroyView(); _binding = null }
}
