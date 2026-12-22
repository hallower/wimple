package kr.blogspot.charlie0301.wimple

import androidx.appcompat.app.AlertDialog
import android.app.Application
import android.content.DialogInterface
import android.content.Intent
import android.os.Looper
import kr.blogspot.charlie0301.wimple.impl.AiClassificationLog
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.fakes.RoboMenuItem
import org.robolectric.shadows.ShadowDialog

/** The classification log screen: what it sends out of the phone, and when. */
@RunWith(RobolectricTestRunner::class)
class AiClassificationLogActivityTest {

    private val app: Application get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        AppLock.resetForTest()
        AiClassificationLog.clear(app)
        AiClassificationLog.record(app, AiClassificationLog.Entry(
            timestamp = 1_000L, packageName = "com.kbcard", appLabel = "KB카드",
            notiTitle = "[KB카드] 출금", notiText = "홍길동님 스타벅스 4,500원",
            stages = emptyList(), resultJson = null, durationMs = 10L))
        ShadowDialog.reset()
    }

    @After
    fun tearDown() = AiClassificationLog.clear(app)

    private fun idleMain() = shadowOf(Looper.getMainLooper()).idle()

    /**
     * The log holds the notifications themselves, and the settings say nothing leaves the
     * phone. Export went straight to the mail app; it now says what is in it first.
     */
    @Test
    fun export_saysWhatTheLogHolds_andSendsNothingUntilAgreed() {
        val activity = Robolectric.buildActivity(AiClassificationLogActivity::class.java).setup().get()

        activity.onOptionsItemSelected(RoboMenuItem(R.id.menu_export))
        idleMain()
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        assertEquals(app.getString(R.string.dev_ai_log_export_confirm), dialog.findViewById<android.widget.TextView>(android.R.id.message)!!.text.toString())
        assertNull(shadowOf(activity).nextStartedActivity)

        dialog.getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
        idleMain()
        assertNull("cancelled: nothing is sent", shadowOf(activity).nextStartedActivity)

        activity.onOptionsItemSelected(RoboMenuItem(R.id.menu_export))
        idleMain()
        (ShadowDialog.getLatestDialog() as AlertDialog).getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        idleMain()
        // Agreed: the export runs. Here the share sheet opens; where the file cannot be shared
        // (this test machine's temp folder), the user is told, and the screen stays.
        val started = shadowOf(activity).nextStartedActivity
        if (started != null) {
            assertEquals(Intent.ACTION_CHOOSER, started.action)
        } else {
            assertEquals(app.getString(R.string.dev_ai_log_export_failed),
                org.robolectric.shadows.ShadowToast.getTextOfLatestToast())
        }
    }
}
