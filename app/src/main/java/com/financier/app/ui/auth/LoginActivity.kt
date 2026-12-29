package com.financier.app.ui.auth

import android.animation.ObjectAnimator
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.financier.app.MainActivity
import com.financier.app.R
import com.financier.app.common.AppThemePreferences
import com.financier.app.common.AuthVault
import com.financier.app.common.BiometricCryptoManager
import com.financier.app.common.LocaleHelper
import com.financier.app.common.ScreenSecurityHelper
import com.financier.app.common.SecureStorageException
import com.financier.app.common.SecurityUtils
import com.financier.app.common.SessionManager
import com.financier.app.data.backup.BackupUiHelper
import com.financier.app.data.local.AppDatabase
import com.financier.app.data.local.DatabaseKeyException
import com.financier.app.data.news.NewsUrlPolicy
import com.financier.app.databinding.ActivityLoginBinding
import com.financier.app.widget.FinanceWidgetProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.ceil

class LoginActivity : AppCompatActivity() {

    private lateinit var binding: ActivityLoginBinding
    @Volatile
    private var db: AppDatabase? = null

    private var isDatabaseInitializing = true
    private var isLockedSessionMode = false
    private var isPinUnlockMode = false
    private var isSecureStorageBlocked = false
    private var isDbRecoveryMode = false
    private var lockedUserId = -1L
    private var lockedUsername = ""
    private var lockedUserHasPin = false
    private var strongBiometricAvailable = false

    private val openRestoreBackupLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        uri ?: return@registerForActivityResult
        BackupUiHelper.startRestoreFlow(
            context = this,
            lifecycleOwner = this,
            backupUri = uri,
            allowResetCorruptedDatabase = isDbRecoveryMode
        ) { result ->
            android.widget.Toast.makeText(
                this,
                getString(
                    R.string.backup_restore_done_msg,
                    result.username,
                    result.importedAccounts,
                    result.importedTransactions
                ),
                android.widget.Toast.LENGTH_LONG
            ).show()
            onRegisterSuccess(result.username)
        }
    }

    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(LocaleHelper.applyCurrentLocale(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val splashScreen = installSplashScreen()
        super.onCreate(savedInstanceState)
        splashScreen.setKeepOnScreenCondition { isDatabaseInitializing }
        ScreenSecurityHelper.applySecureWindow(this)
        AppThemePreferences.apply(this)

        binding = ActivityLoginBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupListeners()
        setLoading(true)
        binding.tvRegister.isEnabled = false
        binding.tvRegister.alpha = 0.4f
        binding.tvRestoreBackup.isEnabled = false
        binding.tvRestoreBackup.alpha = 0.4f
        initializeStorageAndDatabase()
    }

    private fun initializeStorageAndDatabase() {
        lifecycleScope.launch(Dispatchers.IO) {
            val healthy = SessionManager.isSecureStorageHealthy(this@LoginActivity)
            if (!healthy) {
                withContext(Dispatchers.Main) {
                    if (isFinishing || isDestroyed) return@withContext
                    isDatabaseInitializing = false
                    isSecureStorageBlocked = true
                    binding.progressBar.visibility = View.GONE
                    binding.btnLogin.isEnabled = false
                    binding.tvRegister.isEnabled = false
                    binding.tvRegister.alpha = 0.4f
                    binding.tvRestoreBackup.isEnabled = false
                    binding.tvRestoreBackup.alpha = 0.4f
                    showError(getString(R.string.keystore_unavailable_error))
                }
                return@launch
            }

            try {
                val openedDb = AppDatabase.getDatabase(applicationContext)
                withContext(Dispatchers.Main) {
                    if (isFinishing || isDestroyed) return@withContext
                    db = openedDb
                    isDatabaseInitializing = false
                    isDbRecoveryMode = false
                    setLoading(false)
                    binding.tvRegister.isEnabled = true
                    binding.tvRegister.alpha = 1f
                    binding.tvRestoreBackup.isEnabled = true
                    binding.tvRestoreBackup.alpha = 1f
                    evaluateSessionState()
                }
            } catch (_: DatabaseKeyException) {
                withContext(Dispatchers.Main) {
                    if (isFinishing || isDestroyed) return@withContext
                    isDatabaseInitializing = false
                    isDbRecoveryMode = true
                    binding.progressBar.visibility = View.GONE
                    binding.btnLogin.isEnabled = false
                    binding.tvRegister.isEnabled = false
                    binding.tvRegister.alpha = 0.4f
                    binding.tvRestoreBackup.isEnabled = true
                    binding.tvRestoreBackup.alpha = 1f
                    showError(getString(R.string.db_recovery_required_error))
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (isDatabaseInitializing) return
        if (!SessionManager.isSecureStorageHealthy(this)) {
            isSecureStorageBlocked = true
            binding.btnLogin.isEnabled = false
            binding.tvRegister.isEnabled = false
            binding.tvRegister.alpha = 0.4f
            binding.tvRestoreBackup.isEnabled = false
            binding.tvRestoreBackup.alpha = 0.4f
            showError(getString(R.string.keystore_unavailable_error))
            return
        }
        if (isDbRecoveryMode) return
        if (isLockedSessionMode && SessionManager.isLoggedIn(this)) {
            SessionManager.requiresReauthentication(this)
        }
    }

    private fun evaluateSessionState() {
        if (!SessionManager.isLoggedIn(this)) {
            enterFullLoginMode()
            playEntryAnimation()
            return
        }

        val userId = SessionManager.getUserId(this)
        val username = SessionManager.getUsername(this)
        val requiresAuthentication = intent.getBooleanExtra("require_authentication", false) ||
            SessionManager.requiresReauthentication(this)

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val activeDb = requireDatabase()
                val user = activeDb.userDao().getUserById(userId)
                val revoked = user == null ||
                    SessionManager.revokeDemoSessionIfInvalid(this@LoginActivity, user.role, user.passwordHash)
                if (revoked) {
                    SessionManager.clearSession(this@LoginActivity)
                    withContext(Dispatchers.Main) {
                        FinanceWidgetProvider.updateAll(this@LoginActivity)
                        enterFullLoginMode()
                        playEntryAnimation()
                    }
                    return@launch
                }

                val settings = activeDb.settingsDao().getSettingsByUser(userId)
                val biometricEnabled = settings?.biometricEnabled ?: false
                val hasPin = AuthVault.hasAppPin(this@LoginActivity, userId)
                val bioReady = biometricEnabled && BiometricCryptoManager.isProfileBiometricReady(this@LoginActivity, userId)

                withContext(Dispatchers.Main) {
                    AppThemePreferences.apply(this@LoginActivity, settings?.darkMode)

                    if (!requiresAuthentication && SessionManager.isSessionUnlocked(this@LoginActivity)) {
                        SessionManager.clearBackgroundedAt(this@LoginActivity)
                        goToMain()
                        return@withContext
                    }

                    SessionManager.lockSession(this@LoginActivity)
                    FinanceWidgetProvider.updateAll(this@LoginActivity)
                    enterLockedMode(
                        userId = userId,
                        username = username,
                        hasPin = hasPin,
                        biometricReady = bioReady
                    )
                    playEntryAnimation()

                    if (bioReady && AuthVault.getRemainingLockoutMs(
                            this@LoginActivity,
                            AuthVault.profileLockoutScope(userId)
                        ) == 0L
                    ) {
                        showBiometricPrompt()
                    } else {
                        focusCredentialField()
                    }
                }
            } catch (_: SecureStorageException) {
                withContext(Dispatchers.Main) {
                    binding.btnLogin.isEnabled = false
                    showError(getString(R.string.keystore_unavailable_error))
                }
            } catch (_: Exception) {
                withContext(Dispatchers.Main) {
                    enterFullLoginMode()
                    playEntryAnimation()
                    showError(getString(R.string.error_generic))
                }
            }
        }
    }

    private fun enterFullLoginMode() {
        isLockedSessionMode = false
        isPinUnlockMode = false
        lockedUserId = -1L
        lockedUsername = ""
        lockedUserHasPin = false
        strongBiometricAvailable = false

        binding.tvAppName.text = getString(R.string.login_brand_title)
        binding.tilUsername.visibility = View.VISIBLE
        binding.tilPassword.visibility = View.VISIBLE
        binding.layoutPinUnlock.visibility = View.GONE
        binding.layoutRegisterPrompt.visibility = View.VISIBLE
        binding.tvRestoreBackup.visibility = View.VISIBLE
        binding.etUsername.isEnabled = true
        binding.etUsername.setText("")
        binding.etPassword.setText("")
        updatePinDotsUi("")
        configureCredentialInput(pinMode = false)
        binding.tvLoginSubtitle.text = getString(R.string.login_subtitle)
        binding.btnLogin.text = getString(R.string.btn_login)
        binding.btnBiometricUnlock.visibility = View.GONE
        binding.layoutUnlockActions.visibility = View.GONE
        binding.tvError.visibility = View.GONE
    }

    private fun enterLockedMode(
        userId: Long,
        username: String,
        hasPin: Boolean,
        biometricReady: Boolean
    ) {
        isLockedSessionMode = true
        lockedUserId = userId
        lockedUsername = username
        lockedUserHasPin = hasPin
        strongBiometricAvailable = biometricReady
        isPinUnlockMode = hasPin

        binding.tvAppName.text = getString(R.string.auth_locked_title)
        binding.etUsername.setText(username)
        binding.etUsername.isEnabled = false
        binding.layoutRegisterPrompt.visibility = View.GONE
        binding.tvRestoreBackup.visibility = View.GONE
        binding.etPassword.setText("")
        updatePinDotsUi("")
        configureCredentialInput(pinMode = isPinUnlockMode)
        applyLockedInputModeUi()
        binding.tvError.visibility = View.GONE
        binding.btnLogin.text = getString(R.string.unlock_button)
        binding.layoutUnlockActions.visibility = View.VISIBLE
        binding.tvTogglePinPassword.visibility = if (hasPin) View.VISIBLE else View.GONE
        binding.tvUnlockActionSep.visibility = if (hasPin) View.VISIBLE else View.GONE
        updateLockedSubtitleAndToggle()
    }

    private fun applyLockedInputModeUi() {
        val showPinPad = isLockedSessionMode && isPinUnlockMode
        binding.layoutPinUnlock.visibility = if (showPinPad) View.VISIBLE else View.GONE
        binding.tilUsername.visibility = View.GONE
        binding.tilPassword.visibility = if (showPinPad) View.GONE else View.VISIBLE
        binding.btnBiometricUnlock.visibility = if (!showPinPad && strongBiometricAvailable) View.VISIBLE else View.GONE
        binding.btnPinBiometric.visibility = if (strongBiometricAvailable) View.VISIBLE else View.INVISIBLE
        binding.btnPinBiometric.isEnabled = strongBiometricAvailable
    }

    private fun updateLockedSubtitleAndToggle() {
        if (isPinUnlockMode) {
            binding.tvLoginSubtitle.text = getString(R.string.auth_signed_in_as, lockedUsername)
            binding.tvTogglePinPassword.text = getString(R.string.unlock_use_password)
        } else {
            binding.tvLoginSubtitle.text = getString(R.string.reauthentication_password_prompt)
            binding.tvTogglePinPassword.text = getString(R.string.unlock_use_pin)
        }
    }

    private fun configureCredentialInput(pinMode: Boolean) {
        binding.tilPassword.hint = getString(
            if (pinMode) R.string.unlock_with_pin_hint else R.string.password_hint
        )
        binding.etPassword.inputType = if (pinMode) {
            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        } else {
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        binding.etPassword.setText("")
    }

    private fun updatePinDotsUi(pin: String) {
        val dots = listOf(
            binding.pinDot0, binding.pinDot1, binding.pinDot2,
            binding.pinDot3, binding.pinDot4, binding.pinDot5
        )
        val count = pin.length
        dots.forEachIndexed { index, dot ->
            dot.setBackgroundResource(
                if (index < count) R.drawable.bg_canva_pin_dot_filled else R.drawable.bg_canva_pin_dot_empty
            )
        }
    }

    private fun focusCredentialField() {
        if (isLockedSessionMode && isPinUnlockMode) return
        binding.etPassword.post {
            binding.etPassword.requestFocus()
            val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(binding.etPassword, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun showBiometricPrompt() {
        val userId = lockedUserId
        if (userId <= 0L) return

        val remainingMs = try {
            AuthVault.getRemainingLockoutMs(this, AuthVault.profileLockoutScope(userId))
        } catch (_: SecureStorageException) {
            showError(getString(R.string.keystore_unavailable_error))
            return
        }
        if (remainingMs > 0L) {
            showLockoutError(remainingMs)
            return
        }

        val cipherResult = BiometricCryptoManager.prepareUnlockCipher(this, userId)
        val cipher = when (cipherResult) {
            is BiometricCryptoManager.UnlockCipherResult.Ready -> cipherResult.cipher
            BiometricCryptoManager.UnlockCipherResult.Invalidated -> {
                strongBiometricAvailable = false
                binding.btnBiometricUnlock.visibility = View.GONE
                lifecycleScope.launch(Dispatchers.IO) {
                    val activeDb = requireDatabase()
                    val currentSettings = activeDb.settingsDao().getSettingsByUser(userId)
                    if (currentSettings != null && currentSettings.biometricEnabled) {
                        activeDb.settingsDao().updateSettings(currentSettings.copy(biometricEnabled = false))
                    }
                }
                showError(getString(R.string.biometric_invalidated_notice))
                focusCredentialField()
                return
            }
            BiometricCryptoManager.UnlockCipherResult.Unavailable -> {
                strongBiometricAvailable = false
                binding.btnBiometricUnlock.visibility = View.GONE
                focusCredentialField()
                return
            }
        }

        val executor = ContextCompat.getMainExecutor(this)
        val biometricPrompt = BiometricPrompt(
            this,
            executor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    super.onAuthenticationError(errorCode, errString)
                    if (errorCode != BiometricPrompt.ERROR_NEGATIVE_BUTTON &&
                        errorCode != BiometricPrompt.ERROR_USER_CANCELED
                    ) {
                        showError(getString(R.string.biometric_failed_fallback_pw))
                    }
                    focusCredentialField()
                }

                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    super.onAuthenticationSucceeded(result)
                    val verified = BiometricCryptoManager.verifyUnlockResult(
                        this@LoginActivity,
                        userId,
                        result.cryptoObject?.cipher
                    )
                    if (!verified) {
                        val lockMs = AuthVault.recordFailedAttempt(
                            this@LoginActivity,
                            AuthVault.profileLockoutScope(userId)
                        )
                        if (lockMs > 0L) {
                            showLockoutError(lockMs)
                        } else {
                            showError(getString(R.string.biometric_invalidated_notice))
                        }
                        focusCredentialField()
                        return
                    }

                    try {
                        AuthVault.resetAttempts(this@LoginActivity, AuthVault.profileLockoutScope(userId))
                        SessionManager.unlockSession(this@LoginActivity)
                        FinanceWidgetProvider.updateAll(this@LoginActivity)
                        goToMain()
                    } catch (_: SecureStorageException) {
                        showError(getString(R.string.keystore_unavailable_error))
                    }
                }

                override fun onAuthenticationFailed() {
                    super.onAuthenticationFailed()
                    val lockMs = runCatching {
                        AuthVault.recordFailedAttempt(this@LoginActivity, AuthVault.profileLockoutScope(userId))
                    }.getOrDefault(0L)
                    if (lockMs > 0L) {
                        showLockoutError(lockMs)
                    } else {
                        showError(getString(R.string.biometric_failed_fallback_pw))
                    }
                }
            }
        )

        val promptInfo = BiometricPrompt.PromptInfo.Builder()
            .setTitle(getString(R.string.biometric_title))
            .setSubtitle(getString(R.string.biometric_subtitle))
            .setNegativeButtonText(
                getString(if (lockedUserHasPin) R.string.unlock_use_pin else R.string.biometric_negative_button)
            )
            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
            .build()

        try {
            biometricPrompt.authenticate(promptInfo, BiometricPrompt.CryptoObject(cipher))
        } catch (_: Exception) {
            focusCredentialField()
        }
    }

    private fun setupListeners() {
        binding.etUsername.doAfterTextChanged { binding.tvError.visibility = View.GONE }
        binding.etPassword.doAfterTextChanged { binding.tvError.visibility = View.GONE }

        binding.etPassword.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                attemptLoginOrUnlock()
                true
            } else {
                false
            }
        }

        binding.btnLogin.setOnClickListener { attemptLoginOrUnlock() }

        binding.btnBiometricUnlock.setOnClickListener {
            if (isLockedSessionMode && strongBiometricAvailable) {
                showBiometricPrompt()
            }
        }

        binding.tvTogglePinPassword.setOnClickListener {
            if (!isLockedSessionMode || !lockedUserHasPin) return@setOnClickListener
            isPinUnlockMode = !isPinUnlockMode
            updatePinDotsUi("")
            configureCredentialInput(pinMode = isPinUnlockMode)
            applyLockedInputModeUi()
            updateLockedSubtitleAndToggle()
            binding.tvError.visibility = View.GONE
            if (!isPinUnlockMode) {
                focusCredentialField()
            }
        }

        val pinDigitButtons = listOf(
            binding.btnPin0 to "0",
            binding.btnPin1 to "1",
            binding.btnPin2 to "2",
            binding.btnPin3 to "3",
            binding.btnPin4 to "4",
            binding.btnPin5 to "5",
            binding.btnPin6 to "6",
            binding.btnPin7 to "7",
            binding.btnPin8 to "8",
            binding.btnPin9 to "9"
        )
        pinDigitButtons.forEach { (btn, digit) ->
            btn.setOnClickListener {
                if (!isLockedSessionMode || !isPinUnlockMode) return@setOnClickListener
                val current = binding.etPassword.text?.toString().orEmpty()
                if (current.length < 12) {
                    val updated = current + digit
                    binding.etPassword.setText(updated)
                    updatePinDotsUi(updated)
                }
            }
        }
        binding.btnPinBackspace.setOnClickListener {
            if (!isLockedSessionMode || !isPinUnlockMode) return@setOnClickListener
            val current = binding.etPassword.text?.toString().orEmpty()
            if (current.isNotEmpty()) {
                val updated = current.dropLast(1)
                binding.etPassword.setText(updated)
                updatePinDotsUi(updated)
            }
        }
        binding.btnPinBiometric.setOnClickListener {
            if (isLockedSessionMode && strongBiometricAvailable) {
                showBiometricPrompt()
            }
        }

        binding.tvSwitchAccount.setOnClickListener {
            SessionManager.clearSession(this)
            FinanceWidgetProvider.updateAll(this)
            enterFullLoginMode()
            binding.etUsername.requestFocus()
        }

        binding.tvRegister.setOnClickListener {
            if (isSecureStorageBlocked || isDbRecoveryMode) return@setOnClickListener
            RegisterDialog().show(supportFragmentManager, "register")
        }

        binding.tvRestoreBackup.setOnClickListener {
            if (isSecureStorageBlocked) return@setOnClickListener
            openRestoreBackupLauncher.launch(arrayOf("*/*"))
        }
    }

    fun onRegisterSuccess(registeredUsername: String) {
        if (isDbRecoveryMode) {
            setLoading(true)
            lifecycleScope.launch(Dispatchers.IO) {
                try {
                    val recoveredDb = AppDatabase.getDatabase(applicationContext)
                    withContext(Dispatchers.Main) {
                        if (isFinishing || isDestroyed) return@withContext
                        db = recoveredDb
                        isDbRecoveryMode = false
                        setLoading(false)
                        binding.tvRegister.isEnabled = true
                        binding.tvRegister.alpha = 1f
                        finishRegisterSuccessUi(registeredUsername)
                    }
                } catch (_: DatabaseKeyException) {
                    withContext(Dispatchers.Main) {
                        if (isFinishing || isDestroyed) return@withContext
                        binding.progressBar.visibility = View.GONE
                        binding.btnLogin.isEnabled = false
                        showError(getString(R.string.db_recovery_required_error))
                    }
                }
            }
            return
        }
        finishRegisterSuccessUi(registeredUsername)
    }

    private fun finishRegisterSuccessUi(registeredUsername: String) {
        if (isLockedSessionMode) {
            SessionManager.clearSession(this)
            enterFullLoginMode()
        }
        binding.etUsername.setText(registeredUsername)
        binding.etPassword.setText("")
        binding.tvError.visibility = View.GONE
        focusCredentialField()
    }

    private fun attemptLoginOrUnlock() {
        if (isDatabaseInitializing || isSecureStorageBlocked || isDbRecoveryMode) return
        if (isLockedSessionMode && isPinUnlockMode) {
            attemptPinUnlock()
        } else {
            attemptPasswordLogin()
        }
    }

    private fun attemptPinUnlock() {
        val pin = binding.etPassword.text?.toString()?.trim().orEmpty()
        if (pin.isEmpty()) {
            showError(getString(R.string.error_empty_fields))
            shakeErrorView()
            return
        }
        val userId = lockedUserId
        if (userId <= 0L) {
            enterFullLoginMode()
            return
        }

        val scope = AuthVault.profileLockoutScope(userId)
        val remainingMs = try {
            AuthVault.getRemainingLockoutMs(this, scope)
        } catch (_: SecureStorageException) {
            showError(getString(R.string.keystore_unavailable_error))
            return
        }
        if (remainingMs > 0L) {
            showLockoutError(remainingMs)
            shakeErrorView()
            return
        }

        setLoading(true)
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val activeDb = requireDatabase()
                val user = activeDb.userDao().getUserById(userId)
                if (user == null || SessionManager.revokeDemoSessionIfInvalid(this@LoginActivity, user.role, user.passwordHash)) {
                    SessionManager.clearSession(this@LoginActivity)
                    withContext(Dispatchers.Main) {
                        setLoading(false)
                        enterFullLoginMode()
                        showError(getString(R.string.error_invalid_credentials))
                    }
                    return@launch
                }

                val pinValid = AuthVault.verifyAppPin(this@LoginActivity, userId, pin)
                withContext(Dispatchers.Main) {
                    setLoading(false)
                    if (pinValid) {
                        AuthVault.resetAttempts(this@LoginActivity, scope)
                        SessionManager.unlockSession(this@LoginActivity)
                        applyUserSettings(user.id)
                        FinanceWidgetProvider.updateAll(this@LoginActivity)
                        goToMain()
                    } else {
                        val lockMs = AuthVault.recordFailedAttempt(this@LoginActivity, scope)
                        if (lockMs > 0L) showLockoutError(lockMs) else showError(getString(R.string.error_invalid_credentials))
                        shakeErrorView()
                    }
                }
            } catch (_: SecureStorageException) {
                withContext(Dispatchers.Main) {
                    setLoading(false)
                    showError(getString(R.string.keystore_unavailable_error))
                }
            } catch (_: Exception) {
                withContext(Dispatchers.Main) {
                    setLoading(false)
                    showError(getString(R.string.error_generic))
                }
            }
        }
    }

    private fun attemptPasswordLogin() {
        val username = binding.etUsername.text.toString().trim().lowercase()
        val password = binding.etPassword.text.toString()

        if (username.isEmpty() || password.isEmpty()) {
            showError(getString(R.string.error_empty_fields))
            shakeErrorView()
            return
        }

        val usernameScope = AuthVault.usernameLockoutScope(username)
        val usernameRemaining = try {
            AuthVault.getRemainingLockoutMs(this, usernameScope)
        } catch (_: SecureStorageException) {
            showError(getString(R.string.keystore_unavailable_error))
            return
        }
        if (usernameRemaining > 0L) {
            showLockoutError(usernameRemaining)
            shakeErrorView()
            return
        }

        setLoading(true)

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val activeDb = requireDatabase()
                // Strict lookup by exact entered username only — no fallback to prior userId.
                val user = activeDb.userDao().getUserByUsername(username)
                if (user == null) {
                    val lockMs = AuthVault.recordFailedAttempt(this@LoginActivity, usernameScope)
                    withContext(Dispatchers.Main) {
                        setLoading(false)
                        if (lockMs > 0L) showLockoutError(lockMs) else showError(getString(R.string.error_invalid_credentials))
                        shakeErrorView()
                    }
                    return@launch
                }

                val profileScope = AuthVault.profileLockoutScope(user.id)
                val profileRemaining = AuthVault.getRemainingLockoutMs(this@LoginActivity, profileScope)
                if (profileRemaining > 0L) {
                    withContext(Dispatchers.Main) {
                        setLoading(false)
                        showLockoutError(profileRemaining)
                        shakeErrorView()
                    }
                    return@launch
                }

                val passwordValid = SecurityUtils.verifyPassword(password, user.passwordHash)
                if (!passwordValid) {
                    val profileLockMs = AuthVault.recordFailedAttempt(this@LoginActivity, profileScope)
                    val userLockMs = AuthVault.recordFailedAttempt(this@LoginActivity, usernameScope)
                    val effectiveLockMs = maxOf(profileLockMs, userLockMs)
                    withContext(Dispatchers.Main) {
                        setLoading(false)
                        if (effectiveLockMs > 0L) showLockoutError(effectiveLockMs)
                        else showError(getString(R.string.error_invalid_credentials))
                        shakeErrorView()
                    }
                    return@launch
                }

                // Upgrade legacy SHA-256 hash to PBKDF2-HMAC-SHA-256 only after verifying password.
                if (SecurityUtils.needsHashUpgrade(user.passwordHash)) {
                    activeDb.userDao().updateUser(user.copy(passwordHash = SecurityUtils.hashPassword(password)))
                }

                AuthVault.resetAttempts(this@LoginActivity, profileScope)
                AuthVault.resetAttempts(this@LoginActivity, usernameScope)

                val previousUserId = SessionManager.getUserId(this@LoginActivity)
                if (previousUserId > 0L && previousUserId != user.id) {
                    SessionManager.clearSession(this@LoginActivity)
                }

                SessionManager.saveSession(
                    context = this@LoginActivity,
                    userId = user.id,
                    username = user.username,
                    displayName = user.displayName,
                    role = user.role,
                    avatarColor = user.avatarColor,
                    avatarPath = user.avatarPath
                )

                applyUserSettings(user.id)

                withContext(Dispatchers.Main) {
                    setLoading(false)
                    FinanceWidgetProvider.updateAll(this@LoginActivity)
                    goToMain()
                }
            } catch (_: SecureStorageException) {
                withContext(Dispatchers.Main) {
                    setLoading(false)
                    showError(getString(R.string.keystore_unavailable_error))
                }
            } catch (_: Exception) {
                withContext(Dispatchers.Main) {
                    setLoading(false)
                    showError(getString(R.string.error_generic))
                }
            }
        }
    }

    private suspend fun requireDatabase(): AppDatabase =
        db ?: withContext(Dispatchers.IO) {
            AppDatabase.getDatabase(applicationContext).also { db = it }
        }

    private suspend fun applyUserSettings(userId: Long) {
        val settings = withContext(Dispatchers.IO) {
            requireDatabase().settingsDao().getSettingsByUser(userId)
        }
        settings?.let {
            withContext(Dispatchers.Main) {
                AppThemePreferences.apply(this@LoginActivity, it.darkMode)
            }
            LocaleHelper.setLocale(this, it.language)
        }
    }

    private fun showLockoutError(remainingMs: Long) {
        val seconds = ceil(remainingMs / 1000.0).toLong().coerceAtLeast(1L)
        showError(getString(R.string.lockout_wait_seconds, seconds))
    }

    private fun playEntryAnimation() {
        binding.root.post {
            binding.root.alpha = 0f
            ObjectAnimator.ofFloat(binding.root, "alpha", 0f, 1f).apply {
                duration = 600
                interpolator = DecelerateInterpolator()
                start()
            }
        }
    }

    private fun showError(msg: String) {
        binding.tvError.text = msg
        binding.tvError.visibility = View.VISIBLE
    }

    private fun shakeErrorView() {
        ObjectAnimator.ofFloat(binding.tvError, "translationX", 0f, 15f, -15f, 10f, -10f, 5f, -5f, 0f).apply {
            duration = 400
            start()
        }
    }

    private fun setLoading(loading: Boolean) {
        binding.progressBar.visibility = if (loading) View.VISIBLE else View.GONE
        binding.btnLogin.isEnabled = !loading
        binding.btnLogin.alpha = if (loading) 0.6f else 1f
    }

    private fun goToMain() {
        SessionManager.clearBackgroundedAt(this)
        val mainIntent = Intent(this, MainActivity::class.java).apply {
            val target = this@LoginActivity.intent?.getStringExtra("navigate_to")
            if (target in ALLOWED_NAVIGATION_TARGETS) {
                putExtra("navigate_to", target)
                if (target == "article_reader") {
                    val url = this@LoginActivity.intent?.getStringExtra("article_url")
                    if (NewsUrlPolicy.isAllowedArticleUrl(url)) {
                        putExtra("article_url", url)
                        putExtra("article_title", this@LoginActivity.intent?.getStringExtra("article_title")?.take(200))
                    }
                }
            }
        }
        startActivity(mainIntent)
        overridePendingTransition(R.anim.slide_in_right, R.anim.slide_out_left)
        finish()
    }

    companion object {
        private val ALLOWED_NAVIGATION_TARGETS = setOf(
            "article_reader", "news", "bills", "services", "receive_money", "entertainment"
        )
    }
}
