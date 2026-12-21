package kr.blogspot.charlie0301.wimple

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.View
import java.util.*

class PaymentNoticeActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContentView(R.layout.activity_payment_notice)

        val settings = applicationContext.getSharedPreferences(SETTING_KEY, Context.MODE_PRIVATE)
        if (isSnoozed(applicationContext)) {
            Log.d("PaymentNoticeActivity", "within 12 hours, user clicked no more payment notice activity.")
            finish()
            return
        }

        findViewById<View>(R.id.fullscreen_go_to_payment).setOnClickListener {
            val i = Intent(Intent.ACTION_VIEW)
            i.data = Uri.parse(paymentURL)
            startActivity(i)
            finish()
        }

        findViewById<View>(R.id.fullscreen_close).setOnClickListener {
            settings.edit().putLong(NOMORE_TIME, System.currentTimeMillis()).apply()

            finish()
        }
    }

    /** Back closes the notice as the close button does: it came straight back with the next request. */
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        applicationContext.getSharedPreferences(SETTING_KEY, Context.MODE_PRIVATE).edit()
            .putLong(NOMORE_TIME, System.currentTimeMillis()).apply()
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    companion object {

        private const val paymentURL = "https://whooing.com/#account/payment"
        private const val SETTING_KEY = "wimple.settings"
        private const val NOMORE_TIME = "nomoretime"
        private const val SNOOZE_MS = 12L * 60 * 60 * 1000

        /**
         * Whether the user closed the notice less than 12 hours ago. The old check took
         * "closed at some time" for "closed recently", so one close silenced the notice for
         * good, across restarts and accounts.
         */
        @JvmStatic
        fun isSnoozed(context: Context): Boolean {
            val closedAt = context.applicationContext
                .getSharedPreferences(SETTING_KEY, Context.MODE_PRIVATE).getLong(NOMORE_TIME, 0L)
            if (closedAt == 0L) return false
            val elapsed = System.currentTimeMillis() - closedAt
            // A clock set back makes the close lie in the future: not a reason to stay silent.
            return elapsed in 0 until SNOOZE_MS
        }
    }

}
