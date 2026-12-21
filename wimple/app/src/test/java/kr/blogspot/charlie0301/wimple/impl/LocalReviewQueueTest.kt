package kr.blogspot.charlie0301.wimple.impl

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class LocalReviewQueueTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        LocalReviewQueue.clear(context)
    }

    // -------------------- size limit --------------------

    private fun fill(count: Int, firstTime: Long = 1_000L) {
        repeat(count) { LocalReviewQueue.add(context, "com.bank", "Bank", "title", "${it + 1}원 출금", firstTime + it) }
    }

    @Test
    fun aFullQueue_keepsEveryRow_untilTheLimit() {
        fill(LocalReviewQueue.MAX_ITEMS)

        assertEquals(LocalReviewQueue.MAX_ITEMS, LocalReviewQueue.count(context))
        assertEquals("1원 출금", LocalReviewQueue.getAll(context).first().text)
        assertEquals(0, LocalReviewQueue.takeDroppedCount(context))
    }

    @Test
    fun addingPastTheLimit_dropsTheOldest_andKeepsTheNewest() {
        fill(LocalReviewQueue.MAX_ITEMS)

        val result = LocalReviewQueue.add(context, "com.bank", "Bank", "title", "새 알림", 9_000_000L)
        LocalReviewQueue.add(context, "com.bank", "Bank", "title", "더 새 알림", 9_000_001L)

        assertTrue(result.added)
        assertEquals(LocalReviewQueue.MAX_ITEMS, result.count)
        val rows = LocalReviewQueue.getAll(context)
        assertEquals(LocalReviewQueue.MAX_ITEMS, rows.size)
        assertEquals("the two oldest made room", "3원 출금", rows.first().text)
        assertEquals("더 새 알림", rows.last().text)
        assertEquals("새 알림", rows[rows.size - 2].text)
    }

    @Test
    fun droppedRows_areCounted_andReportedOnce() {
        fill(LocalReviewQueue.MAX_ITEMS + 3)

        assertEquals(3, LocalReviewQueue.takeDroppedCount(context))
        assertEquals("asking resets it", 0, LocalReviewQueue.takeDroppedCount(context))
    }

    @Test
    fun aRowBeingBooked_isNeverDroppedForRoom() {
        fill(LocalReviewQueue.MAX_ITEMS)
        val oldest = LocalReviewQueue.getAll(context).first()
        LocalReviewQueue.setBooking(context, oldest.id, 5_000L)

        LocalReviewQueue.add(context, "com.bank", "Bank", "title", "새 알림", 9_000_000L)

        val rows = LocalReviewQueue.getAll(context)
        assertEquals(LocalReviewQueue.MAX_ITEMS, rows.size)
        assertEquals("its answer still has to find it", oldest.id, rows.first().id)
        assertEquals("the next oldest went instead", "3원 출금", rows[1].text)
    }

    @Test
    fun clearingTheQueue_alsoForgetsTheDroppedCount() {
        fill(LocalReviewQueue.MAX_ITEMS + 1)

        LocalReviewQueue.clear(context)

        assertEquals(0, LocalReviewQueue.takeDroppedCount(context))
    }

    @Test
    fun find_returnsTheStoredRow_andNullOnceItIsGone() {
        val added = LocalReviewQueue.add(context, "com.bank", "Bank", "title", "12,000원 출금", 1000L)
        val row = LocalReviewQueue.getAll(context).single()
        assertTrue(added.added)

        assertEquals(row, LocalReviewQueue.find(context, row.id))
        LocalReviewQueue.setClassification(context, row.id, "{}")
        assertEquals("{}", LocalReviewQueue.find(context, row.id)?.classificationJson)
        LocalReviewQueue.removeById(context, row.id)
        assertEquals(null, LocalReviewQueue.find(context, row.id))
    }

    @Test
    fun add_skipsImmediateDuplicateNotification() {
        val first = LocalReviewQueue.add(
            context,
            pkg = "com.bank.app",
            appLabel = "테스트은행",
            title = "입금",
            text = "1,000원",
            time = 1000L
        )
        val duplicate = LocalReviewQueue.add(
            context,
            pkg = "com.bank.app",
            appLabel = "테스트은행",
            title = "입금",
            text = "1,000원",
            time = 2000L
        )

        assertTrue(first.added)
        assertFalse(duplicate.added)
        assertEquals(1, LocalReviewQueue.count(context))
    }

    /** Two identical purchases minutes apart: the second used to be dropped as a repost. */
    @Test
    fun add_theSameWordingMinutesLater_isASecondTransaction() {
        LocalReviewQueue.add(context, "com.bank.app", "테스트은행", "출금", "3,000원 편의점알파", 1_000L)
        val second = LocalReviewQueue.add(context, "com.bank.app", "테스트은행", "출금", "3,000원 편의점알파", 301_000L)

        assertTrue(second.added)
        assertEquals(2, LocalReviewQueue.count(context))
    }

    /** Booked (gone from the queue), then posted again by the system: it could be booked twice. */
    @Test
    fun add_aRepostOfARowAlreadyHandled_isNotQueuedAgain() {
        LocalReviewQueue.add(context, "com.bank.app", "테스트은행", "출금", "3,000원 편의점알파", 1_000L)
        LocalReviewQueue.removeById(context, LocalReviewQueue.getAll(context).single().id)

        val again = LocalReviewQueue.add(context, "com.bank.app", "테스트은행", "출금", "3,000원 편의점알파", 1_000L)

        assertFalse(again.added)
        assertEquals(0, LocalReviewQueue.count(context))
    }

    @Test
    fun add_assignsStableUniqueIdsPerItem() {
        LocalReviewQueue.add(context, "com.bank.one", "은행1", "입금", "1,000원", 1000L)
        LocalReviewQueue.add(context, "com.bank.two", "은행2", "출금", "2,000원", 2000L)

        val items = LocalReviewQueue.getAll(context)
        assertEquals(2, items.size)
        assertNotEquals(items[0].id, items[1].id)
        assertTrue(items[0].id.isNotEmpty())
    }

    @Test
    fun removeById_removesOnlyTargetedItem() {
        LocalReviewQueue.add(context, "com.bank.one", "은행1", "입금", "1,000원", 1000L)
        LocalReviewQueue.add(context, "com.bank.two", "은행2", "출금", "2,000원", 2000L)

        val targetId = LocalReviewQueue.getAll(context)[0].id
        val removed = LocalReviewQueue.removeById(context, targetId)

        assertTrue(removed)
        val remaining = LocalReviewQueue.getAll(context)
        assertEquals(1, remaining.size)
        assertEquals("com.bank.two", remaining[0].packageName)
    }

    @Test
    fun removeById_returnsFalseForUnknownId() {
        LocalReviewQueue.add(context, "com.bank.one", "은행1", "입금", "1,000원", 1000L)

        val removed = LocalReviewQueue.removeById(context, "nonexistent-id")

        assertFalse(removed)
        assertEquals(1, LocalReviewQueue.count(context))
    }

    @Test
    fun clear_emptiesQueue() {
        LocalReviewQueue.add(context, "com.bank.one", "은행1", "입금", "1,000원", 1000L)
        LocalReviewQueue.add(context, "com.bank.two", "은행2", "출금", "2,000원", 2000L)

        LocalReviewQueue.clear(context)

        assertEquals(0, LocalReviewQueue.count(context))
        assertTrue(LocalReviewQueue.getAll(context).isEmpty())
    }
}
