package kr.blogspot.charlie0301.wimple.impl.util

import android.app.Application
import android.os.Looper
import androidx.preference.PreferenceManager
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kr.blogspot.charlie0301.wimple.BankNotificationListener
import kr.blogspot.charlie0301.wimple.impl.util.GenAiAvailability.DownloadEvent
import kr.blogspot.charlie0301.wimple.impl.util.GenAiAvailability.Status
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.atomic.AtomicInteger

/**
 * A phone that supports the on-device model but has not fetched it yet. Nothing used to ask
 * for the download, so such a phone stayed without AI for good.
 */
@RunWith(RobolectricTestRunner::class)
class GenAiModelDownloadTest {

    private lateinit var app: Application

    /** Stands in for the phone's model service. */
    private class FakeBackend(@Volatile var status: Status) : GenAiAvailability.Backend {
        val downloads = AtomicInteger()
        val statusChecks = AtomicInteger()
        @Volatile var events = Channel<DownloadEvent>(Channel.UNLIMITED)
        @Volatile var checkFails = false
        @Volatile var downloadThrows = false

        override suspend fun checkStatus(): Status {
            statusChecks.incrementAndGet()
            if (checkFails) throw IllegalStateException("no model service")
            return status
        }

        override fun download(): Flow<DownloadEvent> {
            downloads.incrementAndGet()
            if (downloadThrows) throw IllegalStateException("download refused")
            return events.receiveAsFlow()
        }
    }

    private lateinit var phone: FakeBackend

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        PreferenceManager.getDefaultSharedPreferences(app).edit().clear().commit()
        GenAiAvailability.resetForTest()
        phone = FakeBackend(Status.DOWNLOADABLE)
        GenAiAvailability.backend = phone
    }

    @After
    fun tearDown() {
        phone.events.close()
        GenAiAvailability.resetForTest()
    }

    private fun prefs() = PreferenceManager.getDefaultSharedPreferences(app)

    private fun featureOn(on: Boolean = true) {
        prefs().edit().putBoolean(BankNotificationListener.KEY_BANK_NOTI_LOCAL_REVIEW, on).commit()
    }

    private fun cached(status: Status) {
        prefs().edit().putString(GenAiAvailability.KEY_CACHED_STATUS, status.name).commit()
    }

    private fun waitUntil(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) fail("timed out waiting for: $what")
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
    }

    private fun waitForStatus(status: Status) =
        waitUntil("cached status $status, is ${GenAiAvailability.check(app)}") { GenAiAvailability.check(app) == status }

    /** Long enough for a download that was wrongly started to show up. */
    private fun settle() {
        Thread.sleep(200)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun featureOn_andTheModelMissing_startsTheDownload_andFollowsItToTheEnd() {
        featureOn()
        cached(Status.DOWNLOADABLE)

        GenAiAvailability.ensureModel(app)
        waitUntil("download asked for") { phone.downloads.get() == 1 }

        phone.events.trySend(DownloadEvent.STARTED)
        waitForStatus(Status.DOWNLOADING)
        phone.events.trySend(DownloadEvent.PROGRESS)
        phone.events.trySend(DownloadEvent.COMPLETED)
        waitForStatus(Status.AVAILABLE)

        phone.events.close()
        settle()
        assertEquals("a finished download is not second-guessed", Status.AVAILABLE, GenAiAvailability.check(app))
        assertEquals(1, phone.downloads.get())
    }

    @Test
    fun featureOff_neverDownloads() {
        featureOn(false)
        cached(Status.DOWNLOADABLE)

        GenAiAvailability.ensureModel(app)
        settle()

        assertEquals(0, phone.downloads.get())
        assertEquals(Status.DOWNLOADABLE, GenAiAvailability.check(app))
    }

    @Test
    fun onlyAMissingModel_isDownloaded() {
        featureOn()
        for (status in listOf(Status.AVAILABLE, Status.UNAVAILABLE, Status.UNKNOWN, Status.DOWNLOADING)) {
            cached(status)
            GenAiAvailability.ensureModel(app)
        }
        settle()

        assertEquals(0, phone.downloads.get())
    }

    @Test
    fun manyScreensAsking_startOneDownload() {
        featureOn()
        cached(Status.DOWNLOADABLE)

        repeat(5) { GenAiAvailability.ensureModel(app) }
        waitUntil("download asked for") { phone.downloads.get() >= 1 }
        phone.events.trySend(DownloadEvent.STARTED)
        waitForStatus(Status.DOWNLOADING)
        repeat(5) { GenAiAvailability.ensureModel(app) }
        settle()

        assertEquals(1, phone.downloads.get())
    }

    /** The settings screen and the launch suggestion check availability; that is the trigger. */
    @Test
    fun checkingAvailability_withTheFeatureOn_startsTheDownload() {
        featureOn()

        var reported: Status? = null
        GenAiAvailability.refresh(app) { reported = it }
        waitUntil("refresh answer") { reported != null }

        assertEquals(Status.DOWNLOADABLE, reported)
        waitUntil("download asked for") { phone.downloads.get() == 1 }
    }

    @Test
    fun checkingAvailability_withTheFeatureOff_onlyChecks() {
        var reported: Status? = null
        GenAiAvailability.refresh(app) { reported = it }
        waitUntil("refresh answer") { reported != null }
        settle()

        assertEquals(Status.DOWNLOADABLE, GenAiAvailability.check(app))
        assertEquals(0, phone.downloads.get())
    }

    @Test
    fun aFailedDownload_goesBackToThePhonesAnswer_andTheNextCallTriesAgain() {
        featureOn()
        cached(Status.DOWNLOADABLE)

        GenAiAvailability.ensureModel(app)
        waitUntil("download asked for") { phone.downloads.get() == 1 }
        phone.events.trySend(DownloadEvent.STARTED)
        waitForStatus(Status.DOWNLOADING)
        phone.events.trySend(DownloadEvent.FAILED)
        phone.events.close()
        waitForStatus(Status.DOWNLOADABLE)

        phone.events = Channel(Channel.UNLIMITED)
        waitUntil("second download asked for") {
            GenAiAvailability.ensureModel(app)
            phone.downloads.get() == 2
        }
        phone.events.trySend(DownloadEvent.COMPLETED)
        waitForStatus(Status.AVAILABLE)
    }

    @Test
    fun aDownloadThatCannotStart_leavesTheModelMissing_andDoesNotCrash() {
        featureOn()
        cached(Status.DOWNLOADABLE)
        phone.downloadThrows = true

        GenAiAvailability.ensureModel(app)
        waitUntil("status asked again after the failure") { phone.statusChecks.get() == 1 }
        settle()

        assertEquals(Status.DOWNLOADABLE, GenAiAvailability.check(app))
    }

    @Test
    fun aFailedDownload_onAPhoneThatStopsAnswering_isNotLeftSayingDownloading() {
        featureOn()
        cached(Status.DOWNLOADABLE)

        GenAiAvailability.ensureModel(app)
        waitUntil("download asked for") { phone.downloads.get() == 1 }
        phone.events.trySend(DownloadEvent.STARTED)
        waitForStatus(Status.DOWNLOADING)
        phone.checkFails = true
        phone.events.close()

        waitForStatus(Status.DOWNLOADABLE)
    }

    /** The phone itself reports the download as still running after ours was cut short. */
    @Test
    fun aDownloadCutShort_whileThePhoneKeepsDownloading_showsDownloading() {
        featureOn()
        cached(Status.DOWNLOADABLE)

        GenAiAvailability.ensureModel(app)
        waitUntil("download asked for") { phone.downloads.get() == 1 }
        phone.status = Status.DOWNLOADING
        phone.events.close()

        waitForStatus(Status.DOWNLOADING)
    }

    @Test
    fun theDevOverride_neverDownloads() {
        featureOn()
        cached(Status.DOWNLOADABLE)
        prefs().edit().putBoolean(GenAiAvailability.KEY_DEV_OVERRIDE, true).commit()

        GenAiAvailability.ensureModel(app)
        settle()

        assertEquals(0, phone.downloads.get())
    }

    /** One failed check (the service busy or restarting) used to turn the AI off. */
    @Test
    fun aFailedCheck_onAPhoneThatAnsweredBefore_keepsThatAnswer() {
        cached(Status.AVAILABLE)
        phone.checkFails = true

        var reported: Status? = null
        GenAiAvailability.refresh(app) { reported = it }
        waitUntil("refresh answer") { reported != null }

        assertEquals(Status.AVAILABLE, reported)
        assertEquals(Status.AVAILABLE, GenAiAvailability.check(app))
    }

    @Test
    fun aPhoneWithoutTheModelService_isReportedAsUnavailable() {
        phone.checkFails = true
        featureOn()

        var reported: Status? = null
        GenAiAvailability.refresh(app) { reported = it }
        waitUntil("refresh answer") { reported != null }
        settle()

        assertEquals(Status.UNAVAILABLE, reported)
        assertEquals(0, phone.downloads.get())
    }
}
