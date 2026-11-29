package com.financier.app.common

import android.content.Context
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.financier.app.R
import com.financier.app.data.local.AppDatabase
import com.financier.app.data.local.entity.UserEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Shared UI prompt for confirming the signed-in owner's account password
 * with FLAG_SECURE and persistent AuthVault lockout enforcement.
 */
object ProfileAuthHelper {

    fun promptOwnerPassword(
        context: Context,
        lifecycleOwner: LifecycleOwner,
        userId: Long,
        title: String,
        message: String,
        positiveLabel: String,
        onVerified: (UserEntity) -> Unit,
        onCancelOrFail: () -> Unit = {}
    ) {
        if (!SessionManager.isSessionUnlocked(context) || userId <= 0L) {
            Toast.makeText(context, R.string.p2p_session_locked_error, Toast.LENGTH_SHORT).show()
            onCancelOrFail()
            return
        }

        val scope = AuthVault.profileLockoutScope(userId)
        val initialRemaining = try {
            AuthVault.getRemainingLockoutMs(context, scope)
        } catch (_: SecureStorageException) {
            Toast.makeText(context, R.string.keystore_unavailable_error, Toast.LENGTH_LONG).show()
            onCancelOrFail()
            return
        }
        if (initialRemaining > 0L) {
            Toast.makeText(
                context,
                ProfilePasswordVerifier.formatLockoutMessage(context, initialRemaining),
                Toast.LENGTH_LONG
            ).show()
            onCancelOrFail()
            return
        }

        val pad = (16 * context.resources.displayMetrics.density).toInt()
        val input = EditText(context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            hint = context.getString(R.string.password_hint)
            setSingleLine(true)
        }
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }

        var handledOutcome = false
        val dialog = AlertDialog.Builder(context)
            .setTitle(title)
            .setMessage(message)
            .setView(container)
            .setPositiveButton(positiveLabel) { _, _ ->
                handledOutcome = true
                val enteredPassword = input.text?.toString().orEmpty()
                lifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                    val db = AppDatabase.getDatabase(context)
                    val result = ProfilePasswordVerifier.verifyOwnerPassword(
                        context = context,
                        userDao = db.userDao(),
                        userId = userId,
                        enteredPassword = enteredPassword
                    )
                    withContext(Dispatchers.Main) {
                        when (result) {
                            is ProfilePasswordVerifier.Result.Verified -> onVerified(result.user)
                            is ProfilePasswordVerifier.Result.LockedOut -> {
                                Toast.makeText(
                                    context,
                                    ProfilePasswordVerifier.formatLockoutMessage(context, result.remainingMs),
                                    Toast.LENGTH_LONG
                                ).show()
                                onCancelOrFail()
                            }
                            is ProfilePasswordVerifier.Result.Invalid -> {
                                val err = if (result.lockoutMs > 0L) {
                                    ProfilePasswordVerifier.formatLockoutMessage(context, result.lockoutMs)
                                } else {
                                    context.getString(R.string.error_invalid_credentials)
                                }
                                Toast.makeText(context, err, Toast.LENGTH_LONG).show()
                                onCancelOrFail()
                            }
                            ProfilePasswordVerifier.Result.UserUnavailable -> {
                                Toast.makeText(context, R.string.error_invalid_credentials, Toast.LENGTH_SHORT).show()
                                onCancelOrFail()
                            }
                            ProfilePasswordVerifier.Result.StorageError -> {
                                Toast.makeText(context, R.string.keystore_unavailable_error, Toast.LENGTH_LONG).show()
                                onCancelOrFail()
                            }
                        }
                    }
                }
            }
            .setNegativeButton(R.string.cancel) { _, _ ->
                handledOutcome = true
                onCancelOrFail()
            }
            .setOnCancelListener {
                if (!handledOutcome) {
                    handledOutcome = true
                    onCancelOrFail()
                }
            }
            .create()

        ScreenSecurityHelper.applySecureFlags(dialog.window)
        dialog.show()
    }
}
