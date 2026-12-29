package com.financier.app.ui.profile

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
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
import com.financier.app.BuildConfig
import com.financier.app.R
import com.financier.app.common.AppAudio
import com.financier.app.common.AppThemePreferences
import com.financier.app.common.AuthVault
import com.financier.app.common.AvatarBitmapCache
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
import com.financier.app.databinding.BottomsheetMoreSettingsBinding
import com.financier.app.databinding.FragmentProfileBinding
import com.financier.app.ui.auth.LoginActivity
import com.financier.app.ui.transactions.ManageCategoriesBottomSheet
import com.financier.app.widget.FinanceWidgetProvider
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.switchmaterial.SwitchMaterial
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ProfileFragment : Fragment() {
    private var _binding: FragmentProfileBinding? = null
    private val binding get() = _binding!!
    private var moreSettingsBinding: BottomsheetMoreSettingsBinding? = null
    private var moreSettingsDialog: BottomSheetDialog? = null

    private var currentSettings: AppSettingsEntity? = null
    private val settingsWriteMutex = Mutex()
    private var isLoadingSettings = true
    private var isLoadingMoreSheet = false
    private var cachedHasPin = false
    private var cachedEnvLevel = DeviceEnvironmentAdvisor.AdvisoryLevel.NORMAL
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
        val appCtx = ctx.applicationContext
        val uid = SessionManager.getUserId(appCtx)
        if (!SessionManager.isSessionUnlocked(appCtx) || uid <= 0L) {
            Toast.makeText(ctx, R.string.p2p_session_locked_error, Toast.LENGTH_SHORT).show()
            return@registerForActivityResult
        }
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val db = AppDatabase.getDatabase(appCtx)
                val summary = appCtx.contentResolver.openOutputStream(uri)?.use { out ->
                    ProfileBackupManager.exportProfileBackup(
                        db = db,
                        userId = uid,
                        outputStream = out,
                        recoveryPassword = recoveryPass
                    )
                } ?: throw IllegalStateException("Unable to open destination file.")
                withContext(Dispatchers.Main) {
                    val uiCtx = context ?: return@withContext
                    if (isAdded) {
                        Toast.makeText(
                            uiCtx,
                            getString(R.string.backup_export_success, summary.transactionCount, summary.accountCount),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    val uiCtx = context ?: return@withContext
                    if (isAdded) {
                        Toast.makeText(
                            uiCtx,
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

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentProfileBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val userId = SessionManager.getUserId(requireContext())

        val ctx = requireContext()
        val displayName = SessionManager.getDisplayName(ctx)
        binding.tvDisplayName.text = displayName
        binding.tvUsername.text = "@${SessionManager.getUsername(ctx)}"
        binding.tvAppVersion.text = "${getString(R.string.profile_app_version)} ${BuildConfig.VERSION_NAME}"

        val pickAvatarClick = View.OnClickListener { pickImageLauncher.launch("image/*") }
        binding.avatarContainer.setOnClickListener(pickAvatarClick)
        binding.ivProfileAvatar.setOnClickListener(pickAvatarClick)
        binding.btnEditAvatar.setOnClickListener(pickAvatarClick)
        loadAvatar()

        loadSettings(userId)

        binding.rowManageAccounts.setOnClickListener {
            findNavController().navigate(R.id.manageAccountsFragment)
        }
        binding.rowLanguage.setOnClickListener {
            AppAudio.playClick(requireContext())
            showLanguageDialog()
        }
        binding.rowCurrency.setOnClickListener {
            AppAudio.playClick(requireContext())
            showCurrencyDialog()
        }
        binding.rowAppearance.setOnClickListener {
            AppAudio.playClick(requireContext())
            showAppearanceDialog()
        }
        binding.switchDarkMode.setOnCheckedChangeListener { _, checked ->
            if (isLoadingSettings) return@setOnCheckedChangeListener
            val chosenMode = if (checked) AppThemePreferences.DARK else AppThemePreferences.LIGHT
            AppThemePreferences.saveAndApply(requireContext(), chosenMode)
            saveSettings { it.copy(darkMode = checked) }
            binding.tvAppearance.setText(if (checked) R.string.theme_dark else R.string.theme_light)
        }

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

        binding.rowMoreSettings.setOnClickListener {
            AppAudio.playClick(requireContext())
            showMoreSettingsSheet()
        }

        updateDeviceEnvironmentStatus()
    }

    private fun showMoreSettingsSheet() {
        moreSettingsDialog?.dismiss()
        val ctx = requireContext()
        val dialog = BottomSheetDialog(ctx)
        ScreenSecurityHelper.secure(dialog)
        val sheetBinding = BottomsheetMoreSettingsBinding.inflate(layoutInflater)
        dialog.setContentView(sheetBinding.root)
        moreSettingsDialog = dialog
        moreSettingsBinding = sheetBinding

        isLoadingMoreSheet = true
        updateMoreSheetNotificationAndSoundStatus(sheetBinding, ctx)
        sheetBinding.tvAppPinStatus.setText(
            if (cachedHasPin) R.string.app_pin_status_on else R.string.app_pin_status_off
        )
        applyEnvStatusToMoreSheet(sheetBinding)
        isLoadingMoreSheet = false

        sheetBinding.btnMoreBack.setOnClickListener {
            AppAudio.playClick(ctx)
            dialog.dismiss()
        }

        sheetBinding.rowManageCategories.setOnClickListener {
            AppAudio.playClick(ctx)
            dialog.dismiss()
            ManageCategoriesBottomSheet.newInstance().show(parentFragmentManager, "manage_categories")
        }

        sheetBinding.rowNotifications.setOnClickListener {
            AppAudio.playClick(ctx)
            showNotificationsDialog(sheetBinding)
        }

        sheetBinding.rowSoundMusic.setOnClickListener {
            AppAudio.playClick(ctx)
            showSoundMusicDialog(sheetBinding)
        }

        sheetBinding.rowAppPin.setOnClickListener {
            AppAudio.playClick(ctx)
            val uid = SessionManager.getUserId(ctx)
            if (!SessionManager.isSessionUnlocked(ctx) || uid <= 0L) {
                Toast.makeText(ctx, R.string.p2p_session_locked_error, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            ProfileAuthHelper.promptOwnerPassword(
                context = ctx,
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

        sheetBinding.rowLockNow.setOnClickListener {
            AppAudio.playClick(ctx)
            dialog.dismiss()
            SessionManager.lockSession(ctx)
            FinanceWidgetProvider.updateAll(ctx)
            val intent = Intent(ctx, LoginActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
                putExtra("require_authentication", true)
            }
            startActivity(intent)
            requireActivity().finish()
        }

        sheetBinding.rowBackupExport.setOnClickListener {
            AppAudio.playClick(ctx)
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

        sheetBinding.rowBackupRestore.setOnClickListener {
            AppAudio.playClick(ctx)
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

        sheetBinding.rowDeviceEnvironment.setOnClickListener {
            AppAudio.playClick(ctx)
            showDeviceEnvironmentAdvisoryDialog()
        }

        sheetBinding.rowBankLink.setOnClickListener {
            dialog.dismiss()
            findNavController().navigate(R.id.action_profile_to_bank_link)
        }
        sheetBinding.rowNearbyAtms.setOnClickListener {
            dialog.dismiss()
            findNavController().navigate(R.id.action_profile_to_nearby_places)
        }
        sheetBinding.rowCryptoWallet.setOnClickListener {
            dialog.dismiss()
            findNavController().navigate(R.id.action_profile_to_crypto)
        }

        sheetBinding.btnSignOut.setOnClickListener {
            AppAudio.playClick(ctx)
            dialog.dismiss()
            SessionManager.clearSession(ctx)
            FinanceWidgetProvider.updateAll(ctx)
            val intent = Intent(ctx, LoginActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            }
            startActivity(intent)
            requireActivity().finish()
        }

        dialog.setOnDismissListener {
            moreSettingsBinding = null
            if (moreSettingsDialog === dialog) {
                moreSettingsDialog = null
            }
        }
        dialog.show()
    }

    private fun updateMoreSheetNotificationAndSoundStatus(
        sheetBinding: BottomsheetMoreSettingsBinding,
        ctx: android.content.Context
    ) {
        val notifOn = currentSettings?.notificationsOn ?: true
        sheetBinding.tvNotificationsStatus.setText(
            if (notifOn) R.string.app_pin_status_on else R.string.app_pin_status_off
        )
        val musicOn = AppAudio.isMusicEnabled(ctx)
        val sfxOn = AppAudio.areSoundEffectsEnabled(ctx)
        sheetBinding.tvSoundStatus.setText(
            if (musicOn || sfxOn) R.string.app_pin_status_on else R.string.app_pin_status_off
        )
    }

    private fun showNotificationsDialog(sheetBinding: BottomsheetMoreSettingsBinding) {
        val ctx = context ?: return
        val pad = (20 * resources.displayMetrics.density).toInt()
        val switchNotif = SwitchMaterial(ctx).apply {
            text = getString(R.string.notifications_sub)
            isChecked = currentSettings?.notificationsOn ?: true
            isUseMaterialThemeColors = false
        }
        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, pad / 4)
            addView(switchNotif)
        }
        switchNotif.setOnCheckedChangeListener { _, checked ->
            currentSettings = currentSettings?.copy(notificationsOn = checked)
            saveSettings(update = { it.copy(notificationsOn = checked) })
            if (moreSettingsBinding === sheetBinding) {
                updateMoreSheetNotificationAndSoundStatus(sheetBinding, ctx)
            }
            if (checked && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val granted = ContextCompat.checkSelfPermission(
                    ctx,
                    Manifest.permission.POST_NOTIFICATIONS
                ) == PackageManager.PERMISSION_GRANTED
                if (!granted) {
                    requestNotificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            }
        }
        ScreenSecurityHelper.showSecure(
            MaterialAlertDialogBuilder(ctx)
                .setTitle(R.string.notifications_label)
                .setView(container)
                .setPositiveButton(android.R.string.ok, null)
        )
    }

    private fun showSoundMusicDialog(sheetBinding: BottomsheetMoreSettingsBinding) {
        val ctx = context ?: return
        val pad = (20 * resources.displayMetrics.density).toInt()
        val switchMusic = SwitchMaterial(ctx).apply {
            text = getString(R.string.background_music)
            isChecked = AppAudio.isMusicEnabled(ctx)
            isUseMaterialThemeColors = false
        }
        val switchSfx = SwitchMaterial(ctx).apply {
            text = getString(R.string.sound_effects)
            isChecked = AppAudio.areSoundEffectsEnabled(ctx)
            isUseMaterialThemeColors = false
        }
        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, pad / 4)
            addView(switchMusic)
            addView(switchSfx)
        }
        switchMusic.setOnCheckedChangeListener { _, checked ->
            AppAudio.playClick(ctx)
            AppAudio.setMusicEnabled(ctx, checked)
            if (checked) AppAudio.startMusic(ctx) else AppAudio.pauseMusic()
            if (moreSettingsBinding === sheetBinding) {
                updateMoreSheetNotificationAndSoundStatus(sheetBinding, ctx)
            }
        }
        switchSfx.setOnCheckedChangeListener { _, checked ->
            AppAudio.playClick(ctx)
            AppAudio.setSoundEffectsEnabled(ctx, checked)
            if (moreSettingsBinding === sheetBinding) {
                updateMoreSheetNotificationAndSoundStatus(sheetBinding, ctx)
            }
        }
        ScreenSecurityHelper.showSecure(
            MaterialAlertDialogBuilder(ctx)
                .setTitle(R.string.profile_sound_music)
                .setView(container)
                .setPositiveButton(android.R.string.ok, null)
        )
    }

    private fun applyEnvStatusToMoreSheet(sheetBinding: BottomsheetMoreSettingsBinding) {
        val ctx = context ?: return
        when (cachedEnvLevel) {
            DeviceEnvironmentAdvisor.AdvisoryLevel.ROOT_SUSPECTED -> {
                sheetBinding.tvDeviceEnvironmentStatus.setText(R.string.device_env_status_root)
                sheetBinding.tvDeviceEnvironmentStatus.setTextColor(ContextCompat.getColor(ctx, R.color.error))
            }
            DeviceEnvironmentAdvisor.AdvisoryLevel.DEVELOPER_OPTIONS_ONLY -> {
                sheetBinding.tvDeviceEnvironmentStatus.setText(R.string.device_env_status_dev)
                sheetBinding.tvDeviceEnvironmentStatus.setTextColor(ContextCompat.getColor(ctx, R.color.primary))
            }
            DeviceEnvironmentAdvisor.AdvisoryLevel.NORMAL -> {
                sheetBinding.tvDeviceEnvironmentStatus.setText(R.string.device_env_status_normal)
                sheetBinding.tvDeviceEnvironmentStatus.setTextColor(ContextCompat.getColor(ctx, R.color.on_surface_variant))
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
        val appCtx = ctx.applicationContext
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
                        val saved = BiometricCryptoManager.completeEnrollment(appCtx, userId, authCipher)
                        withContext(Dispatchers.Main) {
                            val uiCtx = context ?: return@withContext
                            if (!isAdded || _binding == null) return@withContext
                            if (saved) {
                                setBiometricSwitchSilently(true)
                                saveSettings(update = { it.copy(biometricEnabled = true) })
                                Toast.makeText(uiCtx, R.string.biometric_enabled_notice, Toast.LENGTH_SHORT).show()
                            } else {
                                BiometricCryptoManager.invalidateEnrollment(appCtx, userId)
                                setBiometricSwitchSilently(false)
                                Toast.makeText(uiCtx, R.string.biometric_strong_unavailable, Toast.LENGTH_LONG).show()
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
                    cachedHasPin = false
                    moreSettingsBinding?.tvAppPinStatus?.setText(R.string.app_pin_status_off)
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
            val appCtx = ctx.applicationContext
            lifecycleScope.launch(Dispatchers.IO) {
                val savedOk = try {
                    AuthVault.saveAppPin(appCtx, userId, pin)
                    true
                } catch (_: SecureStorageException) {
                    false
                }
                withContext(Dispatchers.Main) {
                    val uiCtx = context ?: return@withContext
                    if (!isAdded || _binding == null) return@withContext
                    if (savedOk) {
                        cachedHasPin = true
                        moreSettingsBinding?.tvAppPinStatus?.setText(R.string.app_pin_status_on)
                        Toast.makeText(uiCtx, R.string.app_pin_saved_notice, Toast.LENGTH_SHORT).show()
                        dialog.dismiss()
                    } else {
                        Toast.makeText(uiCtx, R.string.keystore_unavailable_error, Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private fun loadSettings(userId: Long) {
        val appCtx = context?.applicationContext ?: return
        isLoadingSettings = true
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            val db = AppDatabase.getDatabase(appCtx)
            val user = db.userDao().getUserById(userId)
            val settings = db.settingsDao().getSettingsByUser(userId)
            val accountCount = db.financialAccountDao().getAccountsByUserSync(userId).size
            val hasPin = AuthVault.hasAppPin(appCtx, userId)
            val strongAvailable = BiometricCryptoManager.canUseStrongBiometric(appCtx)
            var effectiveBiometric = settings?.biometricEnabled ?: false
            var invalidated = false
            if (effectiveBiometric) {
                when (BiometricCryptoManager.prepareUnlockCipher(appCtx, userId)) {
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
                val uiCtx = context ?: return@withContext
                if (!isAdded || _binding == null) return@withContext
                currentSettings = settings
                cachedHasPin = hasPin
                val usernameHandle = "@${SessionManager.getUsername(uiCtx)}"
                val memberSinceSuffix = user?.createdAt?.takeIf { it > 0L }?.let { createdMs ->
                    val monthYear = SimpleDateFormat("MMM yyyy", Locale.getDefault()).format(Date(createdMs))
                    " · ${getString(R.string.profile_member_since, monthYear)}"
                }.orEmpty()
                binding.tvUsername.text = "$usernameHandle$memberSinceSuffix"
                binding.tvAccountsLinkedCount.text = getString(R.string.home_accounts_count, accountCount)
                moreSettingsBinding?.tvAppPinStatus?.setText(
                    if (hasPin) R.string.app_pin_status_on else R.string.app_pin_status_off
                )
                settings?.let {
                    binding.switchBiometric.isChecked = effectiveBiometric
                    binding.tvCurrency.text = it.currency
                    binding.tvLanguage.text = if (it.language == "vi") {
                        getString(R.string.lang_vietnamese)
                    } else {
                        getString(R.string.lang_english)
                    }
                } ?: run {
                    binding.switchBiometric.isChecked = false
                }
                if (invalidated) {
                    Toast.makeText(uiCtx, R.string.biometric_invalidated_notice, Toast.LENGTH_LONG).show()
                }
                val appearance = AppThemePreferences.selectedMode(uiCtx) ?: settings?.let {
                    if (it.darkMode) AppThemePreferences.DARK else AppThemePreferences.LIGHT
                } ?: AppThemePreferences.SYSTEM
                binding.tvAppearance.text = when (appearance) {
                    AppThemePreferences.DARK -> getString(R.string.theme_dark)
                    AppThemePreferences.LIGHT -> getString(R.string.theme_light)
                    else -> getString(R.string.theme_system)
                }
                val isNightActive = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                    Configuration.UI_MODE_NIGHT_YES
                binding.switchDarkMode.isChecked = appearance == AppThemePreferences.DARK ||
                    (appearance == AppThemePreferences.SYSTEM && isNightActive)
                isLoadingSettings = false
            }
        }
    }

    private fun showLanguageDialog() {
        val ctx = requireContext()
        val appCtx = ctx.applicationContext
        val options = arrayOf(getString(R.string.lang_vietnamese), getString(R.string.lang_english))
        android.app.AlertDialog.Builder(ctx)
            .setTitle(getString(R.string.language_label))
            .setItems(options) { _, which ->
                val lang = if (which == 0) "vi" else "en"
                saveSettings(
                    update = { it.copy(language = lang) },
                    onPersisted = {
                        LocaleHelper.setLocale(appCtx, lang)
                        activity?.takeIf { !it.isFinishing && !it.isDestroyed }?.recreate()
                    }
                )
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
                    val wasLoading = isLoadingSettings
                    isLoadingSettings = true
                    binding.switchDarkMode.isChecked = chosenMode == AppThemePreferences.DARK
                    isLoadingSettings = wasLoading
                    dialog.dismiss()
                }
                .setNegativeButton(R.string.cancel, null)
        )
    }

    private fun saveSettings(
        onPersisted: (() -> Unit)? = null,
        update: (AppSettingsEntity) -> AppSettingsEntity
    ): Job? {
        val appCtx = context?.applicationContext ?: return null
        val userId = SessionManager.getUserId(appCtx)
        if (userId <= 0L) return null
        return lifecycleScope.launch {
            val next = withContext(Dispatchers.IO + NonCancellable) {
                settingsWriteMutex.withLock {
                    val db = AppDatabase.getDatabase(appCtx)
                    val settings = db.settingsDao().getSettingsByUser(userId)
                        ?: AppSettingsEntity(userId = userId)
                    val updated = update(settings)
                    db.settingsDao().insertSettings(updated)
                    updated
                }
            }
            currentSettings = next
            if (isAdded) {
                onPersisted?.invoke()
            }
        }
    }

    private fun loadAvatar() {
        val ctx = context ?: return
        val displayName = SessionManager.getDisplayName(ctx).trim()
        binding.tvAvatarMonogram.text = displayName.firstOrNull { it.isLetterOrDigit() }
            ?.uppercaseChar()?.toString() ?: "F"
        val avatarPath = SessionManager.getAvatarPath(ctx)
        val hasAvatarFile = !avatarPath.isNullOrBlank() && File(avatarPath).exists()
        if (hasAvatarFile) {
            binding.ivProfileAvatar.visibility = View.VISIBLE
            AvatarBitmapCache.bindAvatar(
                imageView = binding.ivProfileAvatar,
                avatarPath = avatarPath,
                sizeDp = 64,
                fallbackRes = R.drawable.ic_default_avatar,
                scope = viewLifecycleOwner.lifecycleScope
            )
        } else {
            binding.ivProfileAvatar.visibility = View.GONE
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
                AvatarBitmapCache.invalidatePath(absolutePath)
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

        val sampleSize = AvatarBitmapCache.calculateInSampleSize(srcW, srcH, maxDimensionPx, maxDimensionPx)
        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        val decoded = context.contentResolver.openInputStream(sourceUri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, decodeOpts)
        } ?: return false

        var scaled: Bitmap? = null
        return try {
            val longest = maxOf(decoded.width, decoded.height)
            scaled = if (longest > maxDimensionPx) {
                val scale = maxDimensionPx.toFloat() / longest.toFloat()
                val targetW = (decoded.width * scale).toInt().coerceAtLeast(1)
                val targetH = (decoded.height * scale).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(decoded, targetW, targetH, true).also {
                    if (it !== decoded && !decoded.isRecycled) decoded.recycle()
                }
            } else {
                decoded
            }
            FileOutputStream(destFile).use { out ->
                scaled.compress(Bitmap.CompressFormat.JPEG, 88, out)
            }
            true
        } finally {
            if (!decoded.isRecycled) decoded.recycle()
            val s = scaled
            if (s != null && s !== decoded && !s.isRecycled) s.recycle()
        }
    }

    private fun updateDeviceEnvironmentStatus() {
        val appCtx = context?.applicationContext ?: return
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.Default) {
            val assessment = DeviceEnvironmentAdvisor.assess(appCtx)
            withContext(Dispatchers.Main) {
                cachedEnvLevel = assessment.level
                moreSettingsBinding?.let { applyEnvStatusToMoreSheet(it) }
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

    override fun onDestroyView() {
        moreSettingsDialog?.dismiss()
        moreSettingsDialog = null
        moreSettingsBinding = null
        super.onDestroyView()
        _binding = null
    }
}
