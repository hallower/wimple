package kr.blogspot.charlie0301.wimple

import android.content.Context
import android.widget.Toast
import kr.blogspot.charlie0301.wimple.impl.BankNotifications

/** "Send now", from the settings and from the list of stored notifications. */
object BankNotificationSendNow {

    /**
     * Sends what waits and says how it went. A send that cannot start (another one is out,
     * or the ledger is not loaded yet) is said too: "Sending…" followed by nothing left the
     * user guessing.
     *
     * @param onDone runs on the main thread after a send that did start has been answered.
     */
    fun run(ctx: Context, onDone: () -> Unit = {}) {
        val app = ctx.applicationContext
        if (!BankNotifications.hasAnyUnsent(app)) {
            Toast.makeText(app, R.string.bank_noti_send_none, Toast.LENGTH_SHORT).show()
            return
        }
        val started = BankNotifications.forwardToWhooing(app) { success ->
            val msg = if (success) R.string.bank_noti_toast_sent else R.string.bank_noti_toast_send_failed
            Toast.makeText(app, msg, Toast.LENGTH_SHORT).show()
            onDone()
        }
        Toast.makeText(
            app,
            if (started) R.string.bank_noti_sending else R.string.bank_noti_send_not_started,
            Toast.LENGTH_SHORT
        ).show()
    }
}
