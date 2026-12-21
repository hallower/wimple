package kr.blogspot.charlie0301.wimple.impl.db

import kr.blogspot.charlie0301.wimple.model.Entry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * The cache handlers share one database. A handler that is dropped (the app recreates
 * them, and two ItemDBHandlers replace each other's static) must not close the live
 * database under the others, which the old finalizer did.
 */
@RunWith(RobolectricTestRunner::class)
class DatabaseHandlerLifecycleTest {

    private fun entry(id: String) = Entry(JSONObject("""{"entry_id":"$id","l_account":"expenses","l_account_id":"x41",
        "r_account":"assets","r_account_id":"x1","item":"점심","money":"10000","memo":"","app_id":"140","entry_date":"20261220"}"""))

    @Test
    fun droppedHandlers_doNotCloseTheSharedDatabase() {
        val ctx = RuntimeEnvironment.getApplication()
        val entries = EntryDBHandler(ctx)
        entries.clean()
        entries.insert(entry("e1"))

        // Handlers created and dropped, as the app does when it recreates them.
        repeat(20) { ItemDBHandler(ctx, "frequentitems"); ItemDBHandler(ctx, "monthlyitems") }
        System.gc()
        System.runFinalization()
        Thread.sleep(50)

        assertEquals(listOf("e1"), entries.allEntrys.map { it.id })
        entries.insert(entry("e2"))
        assertEquals(2, EntryDBHandler(ctx).allEntrys.size)
    }
}
