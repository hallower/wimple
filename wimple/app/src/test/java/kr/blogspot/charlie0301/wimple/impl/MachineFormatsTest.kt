package kr.blogspot.charlie0301.wimple.impl

import kr.blogspot.charlie0301.wimple.impl.util.DateFormatUtils
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.Calendar
import java.util.GregorianCalendar
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * What the app sends to the server, stores in its cache or writes into a message is read by
 * a machine: plain digits and a dot for decimals, whatever language the phone is set to.
 */
@RunWith(RobolectricTestRunner::class)
class MachineFormatsTest {

    private val saved = Locale.getDefault()

    private val languages = listOf(
        Locale("fa", "IR"), Locale("ar", "EG"), Locale("th", "TH"),
        Locale.GERMANY, Locale.FRANCE, Locale.KOREA, Locale.US
    )

    private val dec21 = GregorianCalendar(2026, Calendar.DECEMBER, 21, 10, 0).timeInMillis

    @After
    fun restore() = Locale.setDefault(saved)

    @Test
    fun serverAndCacheDates_areWrittenInPlainDigits_inEveryLanguage() {
        for (l in languages) {
            Locale.setDefault(l)
            assertEquals("$l", "20261221", DateFormatUtils.getServerDateString(dec21))
            assertEquals("$l", "20261221", DateFormatUtils.getServerDateString("20261221"))
            assertEquals("$l", "20261220", DateFormatUtils.getServerDateString("20261221", -1))
            assertEquals("$l", "20261121", DateFormatUtils.getLastMonthDateString("20261221"))
            assertEquals("$l", "2026-12-21", DateFormatUtils.getDBDateFormat().format(dec21))
            assertEquals("$l", "12/21 10:00", DateFormatUtils.getSMSDateFormat().format(dec21))
        }
    }

    @Test
    fun theAmountSent_hasADotForDecimals_inEveryLanguage() {
        for (l in languages) {
            Locale.setDefault(l)
            assertEquals("$l", "12000.5000", EntryManager.formatMoney(12000.5))
            assertEquals("$l", "3000.0000", EntryManager.formatMoney(3000.0))
        }
        assertEquals("0.0000", EntryManager.formatMoney(null))
    }

    /** The parse the request threads share gives each thread its own date. */
    @Test
    fun serverDates_parsedOnManyThreadsAtOnce_stayTheirOwn() {
        val pool = Executors.newFixedThreadPool(8)
        val wrong = java.util.concurrent.atomic.AtomicInteger()
        repeat(400) { i ->
            val day = "202612" + "%02d".format(Locale.US, i % 28 + 1)
            pool.execute {
                if (DateFormatUtils.getServerDateString(day) != day) wrong.incrementAndGet()
            }
        }
        pool.shutdown()
        pool.awaitTermination(30, TimeUnit.SECONDS)
        assertEquals(0, wrong.get())
    }
}
