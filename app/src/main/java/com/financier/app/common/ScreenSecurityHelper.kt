package com.financier.app.common

import android.app.Activity
import android.app.Dialog
import android.view.Window
import android.view.WindowManager
import androidx.appcompat.app.AlertDialog

/**
 * Applies FLAG_SECURE to prevent screenshots, screen recordings, and sensitive Recents previews.
 */
object ScreenSecurityHelper {

    fun applySecureWindow(activity: Activity) {
        applySecureFlags(activity.window)
    }

    fun applySecureFlags(window: Window?) {
        window?.setFlags(
            WindowManager.LayoutParams.FLAG_SECURE,
            WindowManager.LayoutParams.FLAG_SECURE
        )
    }

    fun <T : Dialog> secure(dialog: T): T = dialog.apply {
        applySecureFlags(window)
    }

    fun showSecure(builder: AlertDialog.Builder): AlertDialog {
        val dialog = builder.create()
        applySecureFlags(dialog.window)
        dialog.show()
        return dialog
    }

    fun showSecure(builder: android.app.AlertDialog.Builder): android.app.AlertDialog {
        val dialog = builder.create()
        applySecureFlags(dialog.window)
        dialog.show()
        return dialog
    }
}
