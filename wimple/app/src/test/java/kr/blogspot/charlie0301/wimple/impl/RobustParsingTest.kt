package kr.blogspot.charlie0301.wimple.impl

import kr.blogspot.charlie0301.wimple.model.AccountState
import kr.blogspot.charlie0301.wimple.model.Budget
import kr.blogspot.charlie0301.wimple.model.Item
import kr.blogspot.charlie0301.wimple.model.Section
import kr.blogspot.charlie0301.wimple.model.UserInfo
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Answers are read on bare threads that only expect a malformed JSON. A number that is
 * missing or empty used to throw something else there and take the whole app down, for the
 * section and the user on every start.
 */
@RunWith(RobolectricTestRunner::class)
class RobustParsingTest {

    @Test
    fun aSectionWithoutItsNumbers_isStillRead() {
        val section = Section(JSONObject("""{"section_id":"s1","title":"가계부","total_assets":"","skin_id":null}"""))

        assertEquals("s1", section.id)
        assertEquals("가계부", section.title)
    }

    @Test
    fun aSectionWithItsNumbers_keepsThem() {
        val section = Section(JSONObject(
            """{"section_id":"s1","title":"가계부","total_assets":"1200.5","total_liabilities":300,"skin_id":"2","decimal_places":"2"}"""))

        // Columns 5 to 8: asset, debt, skin, decimal places.
        assertEquals(listOf("1200.5", "300.0", "2", "2"), (5..8).map { section.values.get(it) })
    }

    @Test
    fun aUserWithoutNumbers_isStillRead() {
        val user = UserInfo(JSONObject("""{"user_id":"u1","username":"홍길동","mileage":""}"""))

        assertEquals("u1", user.id)
    }

    @Test
    fun anItemWithoutAnAmount_isStillRead() {
        val item = Item(JSONObject("""{"item_id":"i1","item":"점심","money":""}"""))

        assertEquals("점심", item.item)
        assertEquals(0.0, item.amount, 0.0)
    }

    @Test
    fun anItemWithAnAmount_keepsIt() {
        val item = Item(JSONObject("""{"item_id":"i1","item":"점심","money":"10000.5"}"""))

        assertEquals(10000.5, item.amount, 0.0)
    }

    @Test
    fun aBudgetRowAndAStateRowWithoutNumbers_areStillRead() {
        assertNotNull(Budget(JSONObject("""{"account_id":"x41","budget":"","money":null}""")))
        assertNotNull(AccountState(JSONObject("""{"account_id":"x1","money":""}"""), "assets"))
    }

    /**
     * Before any section is known the id is empty, not missing: the first screen passes it
     * on, and a missing one crashed the app right after a login whose section request failed.
     */
    @Test
    fun aFreshProcess_hasAnEmptySectionId_notAMissingOne() {
        val fresh = object : WimpleImpl() {}

        assertEquals("", fresh.defaultSectionID)

        fresh.defaultSectionID = null
        assertEquals("", fresh.defaultSectionID)
    }
}
