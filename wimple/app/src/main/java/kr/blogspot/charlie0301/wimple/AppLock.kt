package kr.blogspot.charlie0301.wimple

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.preference.PreferenceManager
import androidx.annotation.VisibleForTesting
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity

/**
 * The app lock: asks the phone's owner to prove who they are before the ledger opens.
 *
 * Fingerprint or face is accepted, and so is the phone's own PIN, pattern or password. The
 * second part matters: with biometrics alone, deleting every fingerprint from the phone left
 * no way into the app at all.
 *
 * A phone with neither biometrics nor a screen lock cannot ask anything. Removing them takes
 * the phone's credential, so only the owner can bring the phone to that state, and the app
 * then lets them in instead of locking them out for good.
 */
object AppLock {

    private const val AUTHENTICATORS =
        BiometricManager.Authenticators.BIOMETRIC_WEAK or BiometricManager.Authenticators.DEVICE_CREDENTIAL

    /** Prompt errors that mean "this phone has nothing to authenticate with". */
    private val NO_LOCK_ERRORS = setOf(
        BiometricPrompt.ERROR_NO_BIOMETRICS,
        BiometricPrompt.ERROR_HW_NOT_PRESENT,
        BiometricPrompt.ERROR_NO_DEVICE_CREDENTIAL
    )

    sealed class Outcome {
        /** The owner proved who they are. */
        object Passed : Outcome()

        /** The phone has neither biometrics nor a screen lock, so nothing could be asked. */
        object NoDeviceLock : Outcome()

        /** Cancelled, locked out, or otherwise not proven. [reason] is the system's wording. */
        data class Failed(val reason: CharSequence) : Outcome()
    }

    /** What the system prompt reports back. */
    interface Listener {
        fun onSucceeded()
        fun onError(code: Int, message: CharSequence)
    }

    private val defaultDeviceCheck: (Context) -> Int =
        { BiometricManager.from(it).canAuthenticate(AUTHENTICATORS) }

    private val defaultPrompter: (FragmentActivity, CharSequence, CharSequence, Listener) -> Unit =
        { activity, title, subtitle, listener ->
            // No negative button: with the device credential allowed the system supplies its
            // own way out, and setting one makes the builder throw.
            val info = BiometricPrompt.PromptInfo.Builder()
                .setTitle(title)
                .setSubtitle(subtitle)
                .setAllowedAuthenticators(AUTHENTICATORS)
                .build()
            BiometricPrompt(activity, ContextCompat.getMainExecutor(activity),
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                        listener.onError(errorCode, errString)
                    }

                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                        listener.onSucceeded()
                    }
                }).authenticate(info)
        }

    /** Answers [BiometricManager.canAuthenticate] for the lock's authenticators. */
    @Volatile
    @VisibleForTesting
    var deviceCheck: (Context) -> Int = defaultDeviceCheck

    /** Shows the system prompt. Replaced in tests, where no system prompt exists. */
    @Volatile
    @VisibleForTesting
    var prompter: (FragmentActivity, CharSequence, CharSequence, Listener) -> Unit = defaultPrompter

    /**
     * Set once the owner has passed the lock in this process. A new process starts locked:
     * Android may bring back the last screen after it killed the app, without the launch
     * screen that asks.
     */
    @Volatile
    var unlocked = false
        private set

    fun markUnlocked() {
        unlocked = true
    }

    /**
     * What another app asked for (a shared page) while the lock had to ask first. The launch
     * screen takes it along and opens it once the owner has passed. Held here, in this
     * process, not in the launch screen's intent, which any app can send.
     */
    private var afterUnlock: Intent? = null

    fun openAfterUnlock(intent: Intent) {
        afterUnlock = intent
    }

    fun takeAfterUnlock(): Intent? = afterUnlock.also { afterUnlock = null }

    /** True while the lock is on and the owner has not passed it in this process. */
    fun mustAsk(context: Context): Boolean = !unlocked &&
        PreferenceManager.getDefaultSharedPreferences(context.applicationContext)
            .getBoolean(SettingsFragment.KEY_BIOMETRIC_OPTION, false)

    /**
     * Call first in onCreate, in place of super.onCreate, of every screen that shows the
     * ledger. While the lock must ask, the screen starts empty (its saved fragments are not
     * brought back), hands over to the launch screen and closes; returns true then.
     * Otherwise it calls super.onCreate with [savedInstanceState] and returns false.
     */
    fun guard(activity: Activity, savedInstanceState: Bundle?, superOnCreate: (Bundle?) -> Unit): Boolean {
        if (!mustAsk(activity)) {
            superOnCreate(savedInstanceState)
            return false
        }
        superOnCreate(null)
        activity.startActivity(
            Intent(activity, SplashScreenActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        )
        activity.finish()
        return true
    }

    @VisibleForTesting
    fun resetForTest() {
        deviceCheck = defaultDeviceCheck
        prompter = defaultPrompter
        unlocked = false
        afterUnlock = null
    }

    /** True when the phone has neither biometrics nor a screen lock to ask for. */
    fun deviceHasNoLock(context: Context): Boolean = when (deviceCheck(context.applicationContext)) {
        BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED,
        BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE,
        BiometricManager.BIOMETRIC_ERROR_UNSUPPORTED -> true
        else -> false
    }

    /**
     * Asks the owner to authenticate and reports once on the main thread. Never throws: a
     * prompt that cannot even be shown is reported as [Outcome.Failed].
     */
    fun authenticate(activity: FragmentActivity, subtitle: CharSequence, onOutcome: (Outcome) -> Unit) {
        if (deviceHasNoLock(activity)) {
            onOutcome(Outcome.NoDeviceLock)
            return
        }
        var reported = false
        fun report(outcome: Outcome) {
            if (reported) return
            reported = true
            onOutcome(outcome)
        }
        try {
            prompter(activity, activity.getString(R.string.biometric_title), subtitle, object : Listener {
                override fun onSucceeded() = report(Outcome.Passed)

                override fun onError(code: Int, message: CharSequence) =
                    report(if (code in NO_LOCK_ERRORS) Outcome.NoDeviceLock else Outcome.Failed(message))
            })
        } catch (e: RuntimeException) {
            report(Outcome.Failed(e.message ?: e.javaClass.simpleName))
        }
    }
}
