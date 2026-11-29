package com.financier.app.receiver

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Telephony
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.financier.app.R
import com.financier.app.common.CurrencyFormatter
import com.financier.app.common.SessionManager
import com.financier.app.data.bank.BankSmsParser
import com.financier.app.data.local.AppDatabase
import com.financier.app.data.repository.LedgerRepository
import com.financier.app.widget.FinanceWidgetProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class SmsReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return

        val appContext = context.applicationContext
        // Postpone auto-import when the profile session is locked or signed out.
        if (!SessionManager.isSessionUnlocked(appContext)) return
        val userId = SessionManager.getUserId(appContext)
        if (userId <= 0L) return

        val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent).orEmpty()
        val bankMessages = messages.mapNotNull { msg ->
            val sender = msg.displayOriginatingAddress ?: return@mapNotNull null
            val body = msg.displayMessageBody ?: return@mapNotNull null
            if (!BankSmsParser.isBankSender(sender)) return@mapNotNull null
            Triple(sender, body, msg.timestampMillis)
        }
        if (bankMessages.isEmpty()) return

        val pendingResult = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                if (!SessionManager.isSessionUnlocked(appContext) ||
                    SessionManager.getUserId(appContext) != userId
                ) {
                    return@launch
                }

                val db = AppDatabase.getDatabase(appContext)
                var importedAny = false
                for ((sender, body, timestamp) in bankMessages) {
                    if (!SessionManager.isSessionUnlocked(appContext) ||
                        SessionManager.getUserId(appContext) != userId
                    ) {
                        break
                    }
                    val outcome = LedgerRepository.importBankSms(
                        db = db,
                        userId = userId,
                        sender = sender,
                        rawBody = body,
                        timestampMs = timestamp,
                        appContext = appContext
                    )
                    if (outcome is LedgerRepository.SmsImportResult.Imported) {
                        importedAny = true
                        showNotificationAfterCommit(
                            context = appContext,
                            bankName = outcome.bankName,
                            amount = outcome.amount,
                            currency = outcome.currency,
                            type = outcome.type
                        )
                    }
                }
                if (importedAny) {
                    FinanceWidgetProvider.updateAll(appContext)
                }
            } catch (_: Exception) {
                // Fail safely without crashing background receiver.
            } finally {
                pendingResult.finish()
            }
        }
    }

    internal fun canPostNotifications(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    private fun showNotificationAfterCommit(
        context: Context,
        bankName: String,
        amount: Double,
        currency: String,
        type: String
    ) {
        if (!canPostNotifications(context)) return
        val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                "bank_sync_channel",
                "Bank Sync Alerts",
                NotificationManager.IMPORTANCE_DEFAULT
            )
            notificationManager.createNotificationChannel(channel)
        }

        val amountStr = CurrencyFormatter.format(amount, currency)
        val contentText = if (type == "INCOME") {
            "Tự động thêm giao dịch thu nhập từ $bankName: +$amountStr"
        } else {
            "Tự động thêm giao dịch chi tiêu từ $bankName: -$amountStr"
        }

        val builder = NotificationCompat.Builder(context, "bank_sync_channel")
            .setSmallIcon(R.drawable.ic_nav_reports)
            .setContentTitle("Đã đồng bộ ngân hàng")
            .setContentText(contentText)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)

        try {
            notificationManager.notify((System.currentTimeMillis() and 0x7FFFFFFF).toInt(), builder.build())
        } catch (_: SecurityException) {
            // Permission revoked concurrently.
        }
    }
}
