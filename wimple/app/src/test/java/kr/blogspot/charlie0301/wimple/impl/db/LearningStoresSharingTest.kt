package kr.blogspot.charlie0301.wimple.impl.db

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** The learning stores are written from many places at once: the listener, the screens, backups. */
@RunWith(RobolectricTestRunner::class)
class LearningStoresSharingTest {

    private val ctx: Context = RuntimeEnvironment.getApplication()

    @Test
    fun manyHandlersWritingAtOnce_loseNothing_andFailNothing() {
        MerchantMappingDBHandler(ctx, "sharing_test.db").clear()
        ExtractionExampleDBHandler(ctx).clear()
        val failure = AtomicReference<Throwable?>(null)
        val pool = Executors.newFixedThreadPool(6)
        repeat(60) { i ->
            pool.execute {
                try {
                    MerchantMappingDBHandler(ctx, "sharing_test.db")
                        .upsert("가게$i", "expense", "expenses", "x4${i % 3}", "assets", "x1")
                    ExtractionExampleDBHandler(ctx).upsert("[KB] 가게$i ${i}000원", "expense", "가게$i", (i + 1) * 1000L)
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                }
            }
        }
        pool.shutdown()
        assertTrue(pool.awaitTermination(60, TimeUnit.SECONDS))

        failure.get()?.let { throw AssertionError("a write failed", it) }
        assertEquals(60, MerchantMappingDBHandler(ctx, "sharing_test.db").findAll().size)
        assertEquals(60, ExtractionExampleDBHandler(ctx).findAll().size)
    }

    @Test
    fun aClosedStore_opensAgainForTheNextHandler() {
        val store = MerchantMappingDBHandler(ctx, "sharing_test.db")
        store.upsert("다이소", "expense", "expenses", "x41", "assets", "x1")
        store.close()

        assertEquals("x41", MerchantMappingDBHandler(ctx, "sharing_test.db").find("다이소", "expense")?.lAccountId)
    }
}
