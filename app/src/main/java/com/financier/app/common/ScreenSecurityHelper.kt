package com.financier.app.common

import android.app.Activity
import android.app.Dialog
import android.view.Window
import android.view.WindowManager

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
}
