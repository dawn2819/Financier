package com.financier.app.ui.auth

import android.app.Dialog
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import androidx.room.withTransaction
import com.financier.app.R
import com.financier.app.common.CategoryCatalog
import com.financier.app.common.Constants
import com.financier.app.common.ScreenSecurityHelper
import com.financier.app.common.SecurityUtils
import com.financier.app.data.local.AppDatabase
import com.financier.app.data.local.entity.AppSettingsEntity
import com.financier.app.data.local.entity.FinancialAccountEntity
import com.financier.app.data.local.entity.UserEntity
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.button.MaterialButton
import com.google.android.material.textfield.TextInputEditText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class RegisterDialog : BottomSheetDialogFragment() {

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        return BottomSheetDialog(requireContext(), R.style.Theme_Financier).apply {
            ScreenSecurityHelper.applySecureFlags(window)
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        return inflater.inflate(R.layout.dialog_register, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val etDisplayName = view.findViewById<TextInputEditText>(R.id.et_display_name)
        val etUsername = view.findViewById<TextInputEditText>(R.id.et_reg_username)
        val etPassword = view.findViewById<TextInputEditText>(R.id.et_reg_password)
        val btnSave = view.findViewById<MaterialButton>(R.id.btn_register_save)

        btnSave.setOnClickListener {
            val appCtx = requireContext().applicationContext
            val displayName = etDisplayName.text.toString().trim()
            val username = etUsername.text.toString().trim().lowercase()
            val password = etPassword.text.toString()

            if (displayName.isEmpty() || username.isEmpty() || password.isEmpty()) {
                Toast.makeText(appCtx, R.string.error_empty_fields, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (!Constants.isValidUsername(username)) {
                Toast.makeText(appCtx, R.string.username_invalid_format, Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            if (password.length < 8) {
                Toast.makeText(appCtx, R.string.password_min_length_error, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            btnSave.isEnabled = false
            lifecycleScope.launch(Dispatchers.IO) {
                val db = AppDatabase.getDatabase(appCtx)
                val existing = db.userDao().getUserByUsername(username)
                if (existing != null) {
                    withContext(Dispatchers.Main) {
                        btnSave.isEnabled = true
                        Toast.makeText(appCtx, R.string.error_username_taken, Toast.LENGTH_SHORT).show()
                    }
                    return@launch
                }

                val user = UserEntity(
                    username = username,
                    displayName = displayName,
                    passwordHash = SecurityUtils.hashPassword(password),
                    role = "user",
                    avatarColor = "#E9789A"
                )
                db.withTransaction {
                    val newUserId = db.userDao().insertUser(user)
                    CategoryCatalog.ensureDefaultsForUser(db.categoryDao(), newUserId, appCtx)

                    // Tạo settings mặc định
                    db.settingsDao().insertSettings(AppSettingsEntity(userId = newUserId, language = "vi", currency = "VND"))

                    // Tạo tài khoản tiền mặt mặc định
                    val cashAccount = FinancialAccountEntity(
                        userId = newUserId,
                        name = "Tiền mặt",
                        accountType = "CASH",
                        colorHex = "#9A4771"
                    )
                    val cashId = db.financialAccountDao().insertAccount(cashAccount)
                    db.settingsDao().updateSettings(
                        db.settingsDao().getSettingsByUser(newUserId)!!.copy(selectedAccountId = cashId)
                    )
                }

                withContext(Dispatchers.Main) {
                    Toast.makeText(appCtx, "Đăng ký thành công! Hãy đăng nhập.", Toast.LENGTH_SHORT).show()
                    (activity as? LoginActivity)?.onRegisterSuccess(username)
                    dismissAllowingStateLoss()
                }
            }
        }
    }
}
