package com.financier.app.data.backup

import android.content.Context
import android.net.Uri
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.financier.app.R
import com.financier.app.common.Constants
import com.financier.app.common.CurrencyFormatter
import com.financier.app.common.ScreenSecurityHelper
import com.financier.app.data.local.AppDatabase
import com.financier.app.data.local.DatabaseKeyException
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object BackupUiHelper {

    fun promptExportRecoveryPassword(
        context: Context,
        onConfirmed: (String) -> Unit
    ) {
        val etPass1 = EditText(context).apply {
            hint = context.getString(R.string.backup_recovery_pass_hint, ProfileBackupManager.MIN_RECOVERY_PASSWORD_LEN)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val etPass2 = EditText(context).apply {
            hint = context.getString(R.string.backup_recovery_pass_confirm_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val layout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(56, 20, 56, 12)
            addView(etPass1)
            addView(etPass2)
        }

        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(R.string.backup_export_title)
            .setMessage(R.string.backup_export_password_warning)
            .setView(layout)
            .setPositiveButton(R.string.continue_action, null)
            .setNegativeButton(R.string.cancel, null)
            .create()

        dialog.setOnShowListener {
            ScreenSecurityHelper.applySecureFlags(dialog.window)
            dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val p1 = etPass1.text?.toString().orEmpty()
                val p2 = etPass2.text?.toString().orEmpty()
                if (p1.length < ProfileBackupManager.MIN_RECOVERY_PASSWORD_LEN) {
                    Toast.makeText(
                        context,
                        context.getString(R.string.backup_recovery_pass_short, ProfileBackupManager.MIN_RECOVERY_PASSWORD_LEN),
                        Toast.LENGTH_SHORT
                    ).show()
                    return@setOnClickListener
                }
                if (p1 != p2) {
                    Toast.makeText(context, R.string.backup_recovery_pass_mismatch, Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                dialog.dismiss()
                onConfirmed(p1)
            }
        }
        dialog.show()
    }

    fun startRestoreFlow(
        context: Context,
        lifecycleOwner: LifecycleOwner,
        backupUri: Uri,
        allowResetCorruptedDatabase: Boolean = false,
        onRestored: (ProfileBackupManager.RestoreCommitResult) -> Unit
    ) {
        val etRecovery = EditText(context).apply {
            hint = context.getString(R.string.backup_restore_enter_pass_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val layout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(56, 20, 56, 12)
            addView(etRecovery)
        }

        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(R.string.backup_restore_title)
            .setMessage(R.string.backup_restore_enter_pass_msg)
            .setView(layout)
            .setPositiveButton(R.string.continue_action, null)
            .setNegativeButton(R.string.cancel, null)
            .create()

        dialog.setOnShowListener {
            ScreenSecurityHelper.applySecureFlags(dialog.window)
            val btnOk = dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)
            btnOk.setOnClickListener {
                val pass = etRecovery.text?.toString().orEmpty()
                if (pass.isBlank()) {
                    Toast.makeText(context, R.string.error_empty_fields, Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                btnOk.isEnabled = false
                lifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                    try {
                        val preview = context.contentResolver.openInputStream(backupUri)?.use { stream ->
                            ProfileBackupManager.stageBackupFromStream(context, stream, pass)
                        } ?: throw BackupException("Unable to open the selected backup file.")
                        withContext(Dispatchers.Main) {
                            dialog.dismiss()
                            showStagedPreviewAndCommitDialog(
                                context = context,
                                lifecycleOwner = lifecycleOwner,
                                preview = preview,
                                allowResetCorruptedDatabase = allowResetCorruptedDatabase,
                                onRestored = onRestored
                            )
                        }
                    } catch (e: Exception) {
                        withContext(Dispatchers.Main) {
                            btnOk.isEnabled = true
                            Toast.makeText(
                                context,
                                context.getString(R.string.backup_restore_verify_failed, e.message ?: "Invalid file"),
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }
            }
        }
        dialog.show()
    }

    private fun showStagedPreviewAndCommitDialog(
        context: Context,
        lifecycleOwner: LifecycleOwner,
        preview: ProfileBackupManager.StagedBackupPreview,
        allowResetCorruptedDatabase: Boolean,
        onRestored: (ProfileBackupManager.RestoreCommitResult) -> Unit
    ) {
        val dateStr = if (preview.exportedAtMs > 0L) {
            SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault()).format(Date(preview.exportedAtMs))
        } else {
            "-"
        }
        val totalsText = if (preview.totalsByCurrency.isEmpty()) {
            "0"
        } else {
            preview.totalsByCurrency.entries.joinToString("\n") { (cur, amt) ->
                "• $cur: ${CurrencyFormatter.format(amt.toDouble(), cur)}"
            }
        }

        val etUsername = EditText(context).apply {
            hint = context.getString(R.string.username_hint)
            setText(preview.originalUsername)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        }
        val etNewPassword = EditText(context).apply {
            hint = context.getString(R.string.backup_restore_new_pw_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val etConfirmPassword = EditText(context).apply {
            hint = context.getString(R.string.backup_restore_confirm_pw_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }

        val layout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(56, 16, 56, 12)
            addView(etUsername)
            addView(etNewPassword)
            addView(etConfirmPassword)
        }

        val summaryMessage = context.getString(
            R.string.backup_restore_preview_msg,
            preview.displayName,
            preview.originalUsername,
            dateStr,
            preview.accountCount,
            preview.categoryCount,
            preview.transactionCount,
            preview.budgetCount,
            totalsText
        )

        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(R.string.backup_restore_preview_title)
            .setMessage(summaryMessage)
            .setView(layout)
            .setPositiveButton(R.string.backup_restore_confirm_action, null)
            .setNegativeButton(R.string.cancel) { _, _ ->
                ProfileBackupManager.discardStagedBackup(context, preview.stagingId)
            }
            .setOnCancelListener {
                ProfileBackupManager.discardStagedBackup(context, preview.stagingId)
            }
            .create()

        dialog.setOnShowListener {
            ScreenSecurityHelper.applySecureFlags(dialog.window)
            val btnCommit = dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)
            btnCommit.setOnClickListener {
                val username = etUsername.text?.toString()?.trim()?.lowercase(Locale.US).orEmpty()
                val pw1 = etNewPassword.text?.toString().orEmpty()
                val pw2 = etConfirmPassword.text?.toString().orEmpty()
                if (!Constants.isValidUsername(username)) {
                    Toast.makeText(context, R.string.username_invalid_format, Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }
                if (pw1.length < 8) {
                    Toast.makeText(context, R.string.password_min_length_error, Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                if (pw1 != pw2) {
                    Toast.makeText(context, R.string.backup_recovery_pass_mismatch, Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }

                btnCommit.isEnabled = false
                lifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                    try {
                        val db = AppDatabase.getDatabase(context.applicationContext)
                        val result = ProfileBackupManager.commitStagedRestore(
                            context = context.applicationContext,
                            db = db,
                            stagingId = preview.stagingId,
                            targetUsername = username,
                            newAccountPassword = pw1
                        )
                        withContext(Dispatchers.Main) {
                            dialog.dismiss()
                            onRestored(result)
                        }
                    } catch (e: DatabaseKeyException) {
                        withContext(Dispatchers.Main) {
                            btnCommit.isEnabled = true
                            if (!allowResetCorruptedDatabase) {
                                Toast.makeText(
                                    context,
                                    e.message ?: context.getString(R.string.error_generic),
                                    Toast.LENGTH_LONG
                                ).show()
                            } else {
                                promptConfirmResetAndRestore(
                                    context = context,
                                    lifecycleOwner = lifecycleOwner,
                                    parentDialog = dialog,
                                    stagingId = preview.stagingId,
                                    username = username,
                                    newPassword = pw1,
                                    onRestored = onRestored
                                )
                            }
                        }
                    } catch (e: Exception) {
                        withContext(Dispatchers.Main) {
                            btnCommit.isEnabled = true
                            Toast.makeText(
                                context,
                                e.message ?: context.getString(R.string.error_generic),
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }
            }
        }
        dialog.show()
    }

    private fun promptConfirmResetAndRestore(
        context: Context,
        lifecycleOwner: LifecycleOwner,
        parentDialog: androidx.appcompat.app.AlertDialog,
        stagingId: String,
        username: String,
        newPassword: String,
        onRestored: (ProfileBackupManager.RestoreCommitResult) -> Unit
    ) {
        val confirmDialog = MaterialAlertDialogBuilder(context)
            .setTitle(R.string.db_reset_recovery_confirm_title)
            .setMessage(R.string.db_reset_recovery_confirm_msg)
            .setPositiveButton(R.string.db_reset_recovery_confirm_action) { _, _ ->
                lifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                    try {
                        val appCtx = context.applicationContext
                        AppDatabase.resetCorruptedStorageForRecovery(appCtx)
                        val freshDb = AppDatabase.getDatabase(appCtx)
                        val result = ProfileBackupManager.commitStagedRestore(
                            context = appCtx,
                            db = freshDb,
                            stagingId = stagingId,
                            targetUsername = username,
                            newAccountPassword = newPassword
                        )
                        withContext(Dispatchers.Main) {
                            parentDialog.dismiss()
                            onRestored(result)
                        }
                    } catch (e: Exception) {
                        withContext(Dispatchers.Main) {
                            Toast.makeText(
                                context,
                                e.message ?: context.getString(R.string.error_generic),
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .create()
        ScreenSecurityHelper.applySecureFlags(confirmDialog.window)
        confirmDialog.show()
    }
}
