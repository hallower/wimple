package kr.blogspot.charlie0301.wimple.impl

import android.content.Context
import androidx.preference.PreferenceManager
import kr.blogspot.charlie0301.wimple.BankNotificationListener
import kr.blogspot.charlie0301.wimple.impl.util.GenAiAvailability
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/** Review fixes B2, B3 and B5: the local-review screens' gating decisions. */
@RunWith(RobolectricTestRunner::class)
class LocalReviewGatesTest {

    private val ctx: Context get() = RuntimeEnvironment.getApplication()
    private val prefs get() = PreferenceManager.getDefaultSharedPreferences(ctx)

    @After
    fun tearDown() {
        prefs.edit().clear().apply()
    }

    // ---------- B3 ----------

    @Test
    fun accessRequest_refused_isClearedAndDoesNotContinue() {
        prefs.edit().putBoolean(BankNotificationListener.KEY_BANK_NOTI_ACCESS_REQUESTED, true).apply()
        assertFalse(LocalReviewGates.consumeAccessRequest(prefs, granted = false))
        assertFalse(prefs.getBoolean(BankNotificationListener.KEY_BANK_NOTI_ACCESS_REQUESTED, false))
        // Granting access later, for another reason, must not start the enable flow.
        assertFalse(LocalReviewGates.consumeAccessRequest(prefs, granted = true))
    }

    @Test
    fun accessRequest_granted_continuesOnce() {
        prefs.edit().putBoolean(BankNotificationListener.KEY_BANK_NOTI_ACCESS_REQUESTED, true).apply()
        assertTrue(LocalReviewGates.consumeAccessRequest(prefs, granted = true))
        assertFalse(LocalReviewGates.consumeAccessRequest(prefs, granted = true))
    }

    @Test
    fun accessRequest_neverMade_doesNothing() {
        assertFalse(LocalReviewGates.consumeAccessRequest(prefs, granted = true))
    }

    // ---------- B2 ----------

    @Test
    fun emptyQueue_isExplainedByNoApps_onlyWhileFeatureOnWithNoneSelected() {
        assertFalse(LocalReviewGates.emptyBecauseNoApps(prefs))
        prefs.edit().putBoolean(BankNotificationListener.KEY_BANK_NOTI_LOCAL_REVIEW, true).apply()
        assertTrue(LocalReviewGates.emptyBecauseNoApps(prefs))
        prefs.edit().putStringSet(BankNotificationListener.KEY_BANK_NOTI_APPS, setOf("com.kakaobank.channel")).apply()
        assertFalse(LocalReviewGates.emptyBecauseNoApps(prefs))
    }

    // ---------- B5 ----------

    @Test
    fun gate_knownStatus_admitsAtOnce() {
        var refreshes = 0
        val gate = LocalReviewGates.AvailabilityGate { refreshes++ }
        assertTrue(gate.admit(GenAiAvailability.Status.AVAILABLE) { })
        assertTrue(gate.admit(GenAiAvailability.Status.UNAVAILABLE) { })
        assertEquals(0, refreshes)
    }

    @Test
    fun gate_unknownStatus_refusesEveryAttemptUntilTheOneRefreshCompletes() {
        var complete: (() -> Unit)? = null
        var refreshes = 0
        val gate = LocalReviewGates.AvailabilityGate { onComplete -> refreshes++; complete = onComplete }
        var ready = 0

        assertFalse(gate.admit(GenAiAvailability.Status.UNKNOWN) { ready++ })
        // A [재시도] tap while the check is in flight: still refused, no second refresh.
        assertFalse(gate.admit(GenAiAvailability.Status.UNKNOWN) { ready++ })
        assertEquals(1, refreshes)
        assertTrue(gate.refreshing)
        assertEquals(0, ready)

        complete!!()
        assertFalse(gate.refreshing)
        assertEquals(1, ready)
        assertTrue(gate.admit(GenAiAvailability.Status.UNAVAILABLE) { ready++ })
    }

    @Test
    fun gate_stillUnknownAfterRefresh_startsAnotherRefreshNextTime() {
        var complete: (() -> Unit)? = null
        var refreshes = 0
        val gate = LocalReviewGates.AvailabilityGate { onComplete -> refreshes++; complete = onComplete }
        gate.admit(GenAiAvailability.Status.UNKNOWN) { }
        complete!!()
        assertFalse(gate.admit(GenAiAvailability.Status.UNKNOWN) { })
        assertEquals(2, refreshes)
    }
}
