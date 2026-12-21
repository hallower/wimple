package kr.blogspot.charlie0301.wimple.impl

import android.content.SharedPreferences
import kr.blogspot.charlie0301.wimple.BankNotificationListener
import kr.blogspot.charlie0301.wimple.impl.util.GenAiAvailability

/**
 * Decisions the local-review screens make, kept out of the Activity/Fragment so they can be
 * unit-tested: whether a notification-access round trip should continue the enable flow,
 * whether the empty review queue is explained by an empty bank-app list, and whether a
 * classification pass may run before on-device AI availability is known.
 */
object LocalReviewGates {

    /**
     * Consumes the "notification access requested" flag set before sending the user to the
     * system settings. Returns true only when the flag was set AND access is now granted,
     * i.e. the enable flow should continue. The flag is cleared either way, so a refusal
     * cannot start the flow unasked on a later visit (review fix B3).
     */
    fun consumeAccessRequest(prefs: SharedPreferences, granted: Boolean): Boolean {
        val requested = prefs.getBoolean(BankNotificationListener.KEY_BANK_NOTI_ACCESS_REQUESTED, false)
        if (!requested) return false
        prefs.edit().putBoolean(BankNotificationListener.KEY_BANK_NOTI_ACCESS_REQUESTED, false).apply()
        return granted
    }

    /** The feature is on but no bank app is watched, so the queue can never fill (B2). */
    fun emptyBecauseNoApps(prefs: SharedPreferences): Boolean {
        val on = prefs.getBoolean(BankNotificationListener.KEY_BANK_NOTI_LOCAL_REVIEW, false)
        val apps = prefs.getStringSet(BankNotificationListener.KEY_BANK_NOTI_APPS, emptySet()) ?: emptySet()
        return on && apps.isEmpty()
    }

    /**
     * Gate in front of a classification pass (B5). While availability is UNKNOWN every
     * attempt is refused, and at most one refresh is in flight; when it completes [onReady]
     * runs once so the caller can try again with the now-known status.
     */
    class AvailabilityGate(private val refresh: (onComplete: () -> Unit) -> Unit) {
        var refreshing = false
            private set

        fun admit(status: GenAiAvailability.Status, onReady: () -> Unit): Boolean {
            if (status != GenAiAvailability.Status.UNKNOWN) return true
            if (!refreshing) {
                refreshing = true
                refresh {
                    refreshing = false
                    onReady()
                }
            }
            return false
        }
    }
}
