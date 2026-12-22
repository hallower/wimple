package kr.blogspot.charlie0301.wimple.impl

import android.content.Context
import kotlinx.coroutines.runBlocking
import kr.blogspot.charlie0301.wimple.impl.db.ExtractionExampleDBHandler
import kr.blogspot.charlie0301.wimple.impl.db.MerchantMappingDBHandler
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class ClassificationBackupManagerTest {

    private lateinit var context: Context
    private lateinit var mappingHandler: MerchantMappingDBHandler
    private lateinit var exampleHandler: ExtractionExampleDBHandler

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        mappingHandler = MerchantMappingDBHandler(context)
        exampleHandler = ExtractionExampleDBHandler(context)
        mappingHandler.clear()
        exampleHandler.clear()
    }

    @After
    fun tearDown() {
        mappingHandler.clear()
        exampleHandler.clear()
        ClassificationBackupManager.currentUserId = { WimpleImpl.getInstance()?.userID?.takeIf { it.isNotBlank() } }
        androidx.preference.PreferenceManager.getDefaultSharedPreferences(context).edit()
            .remove(ClassificationBackupManager.KEY_BACKUP_ENABLED)
            .apply()
    }

    // -------------------- explicit opt-in gate --------------------

    @Test
    fun isEnabled_defaultsToFalse() {
        assertEquals(false, ClassificationBackupManager.isEnabled(context))
    }

    @Test
    fun isEnabled_reflectsPreferenceValue() {
        androidx.preference.PreferenceManager.getDefaultSharedPreferences(context).edit()
            .putBoolean(ClassificationBackupManager.KEY_BACKUP_ENABLED, true)
            .apply()
        assertEquals(true, ClassificationBackupManager.isEnabled(context))
    }

    @Test
    fun backupNow_noOpsWhenNotExplicitlyEnabled() = runBlocking {
        mappingHandler.upsert("GS25 강남점", "expense", "expenses", "x101", "assets", "x201")

        val result = ClassificationBackupManager.backupNow(context)

        assertEquals(false, result)
    }

    @Test
    fun backupIfDue_doesNotThrowWhenNotEnabled() = runBlocking {
        // Silent no-op is the whole point — must not throw regardless of storage support on
        // whatever SDK level Robolectric simulates.
        ClassificationBackupManager.backupIfDue(context)
    }

    /**
     * The backup lies unencrypted in the shared Documents folder and survives an uninstall.
     * It used to hold the text of every confirmed bank notification: balances, parts of
     * account numbers, the names of the people money was sent to.
     */
    @Test
    fun theBackup_holdsTheMappings_andNoNotificationText() {
        mappingHandler.upsert("GS25 강남점", "expense", "expenses", "x101", "assets", "x201", now = 1000L)
        exampleHandler.upsert("[KB카드] GS25 강남점 12,000원 출금 잔액 3,456,789원 123-**-4567 홍길동", "expense",
            "GS25 강남점", 12000L, now = 1000L, notificationTitle = "KB국민카드 홍길동님")

        val json = ClassificationBackupManager.buildBackupJson(context)

        assertTrue(json.contains("gs25 강남점"))
        assertTrue(json.contains("merchantMappings"))
        for (secret in listOf("extractionExamples", "notificationText", "3,456,789", "123-**-4567", "홍길동")) {
            assertFalse(secret, json.contains(secret))
        }
    }

    /** A file written by an earlier version: its notification texts stay out of the phone. */
    @Test
    fun restore_ofAnOlderBackup_takesTheMappings_andLeavesItsNotificationTexts() = runBlocking {
        val old = """{"version":1,"merchantMappings":[
              {"merchantNorm":"다이소","kind":"expense","lAccountType":"expenses",
               "lAccountId":"x102","rAccountType":"assets","rAccountId":"x201","lastUsed":1000,"hitCount":1}
            ],"extractionExamples":[
              {"notificationText":"다이소 5,000원 잔액 1,000,000원","notificationTitle":"KB","kind":"expense",
               "merchant":"다이소","amount":5000,"lastUsed":1000,"hitCount":1}]}"""

        val r = ClassificationBackupManager.restore(context, old)!!

        assertEquals(1, r.mappingsRestored)
        assertTrue(exampleHandler.findAll().isEmpty())
        assertEquals(1, ClassificationBackupManager.rowCount(old))
    }

    /** The files this install wrote earlier are rewritten without the texts. */
    @Test
    fun anOlderBackupFile_isRewrittenWithoutItsNotificationTexts() {
        val old = """{"version":1,"whooingUserId":"u1","merchantMappings":[{"merchantNorm":"다이소"}],
            "extractionExamples":[{"notificationText":"잔액 1,000,000원","notificationTitle":"KB"}]}"""

        val cleaned = ClassificationBackupManager.withoutNotificationTexts(old)!!

        assertFalse(cleaned.contains("잔액"))
        assertFalse(cleaned.contains("extractionExamples"))
        assertTrue(cleaned.contains("다이소"))
        assertEquals("u1", ClassificationBackupManager.backupUserId(cleaned))
        assertNull("nothing to remove", ClassificationBackupManager.withoutNotificationTexts(cleaned))
        assertNull("not a backup: left alone", ClassificationBackupManager.withoutNotificationTexts("not json"))
    }

    /** MediaStore has no change time for a file written a moment ago: "1970-01-01" was shown. */
    @Test
    fun backupTime_ofAFileMediaStoreHasNotStampedYet_isTheTimeWeWroteIt() {
        assertEquals(5_000L, ClassificationBackupManager.backupTime(5L, 9_000L))
        assertEquals(9_000L, ClassificationBackupManager.backupTime(0L, 9_000L))
        assertNull(ClassificationBackupManager.backupTime(0L, 0L))
    }

    /** Examples alone are nothing to back up: the file would hold no row. */
    @Test
    fun examplesAlone_areNothingToBackUp() {
        exampleHandler.upsert("[KB카드] GS25 강남점 12,000원 출금", "expense", "GS25 강남점", 12000L)
        assertFalse(ClassificationBackupManager.hasLearnedData(context))
    }

    @Test
    fun backupThenRestore_roundTripsOnAFreshInstall() = runBlocking {
        mappingHandler.upsert("GS25 강남점", "expense", "expenses", "x101", "assets", "x201", now = 1000L)
        exampleHandler.upsert("[KB카드] GS25 강남점 12,000원 출금", "expense", "GS25 강남점", 12000L, now = 2000L)
        val json = ClassificationBackupManager.buildBackupJson(context)

        // Simulate a fresh install: the local stores are empty when restore runs.
        mappingHandler.clear()
        exampleHandler.clear()

        val result = ClassificationBackupManager.restore(context, json)

        assertNotNull(result)
        assertEquals(1, result!!.mappingsRestored)

        val mapping = mappingHandler.find("GS25 강남점", "expense")
        assertNotNull(mapping)
        assertEquals("x101", mapping!!.lAccountId)

        assertTrue("the examples are not in a backup", exampleHandler.findAll().isEmpty())
    }

    @Test
    fun restore_mergesWithoutErasingLocallyLearnedRows() = runBlocking {
        // Locally learned more (hit_count 2) than the backup being restored (hit_count 1) —
        // the local row must survive untouched.
        mappingHandler.upsert("GS25 강남점", "expense", "expenses", "x999", "assets", "x888", now = 9000L)
        mappingHandler.upsert("GS25 강남점", "expense", "expenses", "x999", "assets", "x888", now = 9000L)

        val staleBackup = """
            {"version":1,"exportedAt":0,"merchantMappings":[
              {"merchantNorm":"gs25 강남점","kind":"expense","lAccountType":"expenses",
               "lAccountId":"x101","rAccountType":"assets","rAccountId":"x201",
               "lastUsed":1000,"hitCount":1}
            ],"extractionExamples":[]}
        """.trimIndent()

        ClassificationBackupManager.restore(context, staleBackup)

        val mapping = mappingHandler.find("GS25 강남점", "expense")
        assertNotNull(mapping)
        assertEquals("x999", mapping!!.lAccountId)
    }

    @Test
    fun backup_carriesPairHistory_andRestoreBringsItBack() = runBlocking {
        mappingHandler.upsert("김철수", "expense", "expenses", "x1", "assets", "x9", now = 5000L)
        mappingHandler.upsert("김철수", "expense", "expenses", "x2", "assets", "x9", now = 6000L)
        val json = ClassificationBackupManager.buildBackupJson(context)
        assertEquals(2, org.json.JSONObject(json).getJSONArray("merchantPairs").length())

        mappingHandler.clear()
        assertEquals(0, mappingHandler.pairHistory().size)
        ClassificationBackupManager.restore(context, json)
        assertEquals(2, mappingHandler.pairHistory().size)
        assertEquals(2, mappingHandler.distinctPairCount("김철수", now = 7000L))
    }

    @Test
    fun restore_countsOnlyRowsActuallyWritten() = runBlocking {
        mappingHandler.upsert("GS25 강남점", "expense", "expenses", "x999", "assets", "x888", now = 9000L)
        val backup = """
            {"version":1,"exportedAt":0,"merchantMappings":[
              {"merchantNorm":"gs25 강남점","kind":"expense","lAccountType":"expenses",
               "lAccountId":"x101","rAccountType":"assets","rAccountId":"x201","lastUsed":1000,"hitCount":1},
              {"merchantNorm":"다이소","kind":"expense","lAccountType":"expenses",
               "lAccountId":"x102","rAccountType":"assets","rAccountId":"x201","lastUsed":1000,"hitCount":1}
            ],"extractionExamples":[]}
        """.trimIndent()
        val r = ClassificationBackupManager.restore(context, backup)!!
        assertEquals(1, r.mappingsRestored)
        assertEquals(1, r.mappingsSkipped)
        assertEquals(1, r.skipped)
        assertFalse(r.otherUser)
    }

    @Test
    fun backupNow_writesNothingWhenNothingIsLearned() = runBlocking {
        // An empty file would overwrite the real backup of a user who logged out and back in.
        androidx.preference.PreferenceManager.getDefaultSharedPreferences(context).edit()
            .putBoolean(ClassificationBackupManager.KEY_BACKUP_ENABLED, true)
            .apply()
        ClassificationBackupManager.currentUserId = { "user-a" }

        assertFalse(ClassificationBackupManager.hasLearnedData(context))
        assertEquals(false, ClassificationBackupManager.backupNow(context))
        assertEquals(false, ClassificationBackupManager.backupBeforeWipe(context))
    }

    @Test
    fun backupBeforeWipe_refusesWithoutAUser() {
        // A backup without an owner could be restored into any account.
        androidx.preference.PreferenceManager.getDefaultSharedPreferences(context).edit()
            .putBoolean(ClassificationBackupManager.KEY_BACKUP_ENABLED, true)
            .apply()
        mappingHandler.upsert("GS25 강남점", "expense", "expenses", "x101", "assets", "x201")
        ClassificationBackupManager.currentUserId = { null }

        assertTrue(ClassificationBackupManager.hasLearnedData(context))
        assertEquals(false, ClassificationBackupManager.backupBeforeWipe(context))
    }

    @Test
    fun backupFileName_isPerUser_andSafeForTheFileSystem() {
        assertEquals("wimple_classification_backup.json", ClassificationBackupManager.backupDisplayName(null))
        assertEquals("wimple_classification_backup_12345.json", ClassificationBackupManager.backupDisplayName("12345"))
        assertEquals(
            "wimple_classification_backup_a_b_c.json",
            ClassificationBackupManager.backupDisplayName("a/b:c")
        )
    }

    @Test
    fun rowCount_countsMappings_andZeroForJunk() {
        mappingHandler.upsert("GS25 강남점", "expense", "expenses", "x101", "assets", "x201")
        exampleHandler.upsert("[KB카드] GS25 강남점 12,000원 출금", "expense", "GS25 강남점", 12000L)
        val json = ClassificationBackupManager.buildBackupJson(context)

        assertEquals(1, ClassificationBackupManager.rowCount(json))
        assertEquals(0, ClassificationBackupManager.rowCount("""{"merchantMappings":[]}"""))
        assertEquals(0, ClassificationBackupManager.rowCount("not json"))
    }

    @Test
    fun backup_recordsTheUser_andRestoreRefusesAnotherUsersBackup() = runBlocking {
        ClassificationBackupManager.currentUserId = { "user-a" }
        mappingHandler.upsert("GS25 강남점", "expense", "expenses", "x101", "assets", "x201", now = 1000L)
        val json = ClassificationBackupManager.buildBackupJson(context)
        assertEquals("user-a", ClassificationBackupManager.backupUserId(json))
        mappingHandler.clear()

        ClassificationBackupManager.currentUserId = { "user-b" }
        val refused = ClassificationBackupManager.restore(context, json)!!
        assertTrue(refused.otherUser)
        assertEquals(0, refused.mappingsRestored)
        assertNull(mappingHandler.find("GS25 강남점", "expense"))

        ClassificationBackupManager.currentUserId = { "user-a" }
        val ok = ClassificationBackupManager.restore(context, json)!!
        assertFalse(ok.otherUser)
        assertEquals(1, ok.mappingsRestored)
    }

    @Test
    fun restore_backupWithoutUser_isAcceptedByAnyUser() = runBlocking {
        ClassificationBackupManager.currentUserId = { "user-b" }
        val legacy = """{"version":1,"exportedAt":0,"merchantMappings":[
              {"merchantNorm":"다이소","kind":"expense","lAccountType":"expenses",
               "lAccountId":"x102","rAccountType":"assets","rAccountId":"x201","lastUsed":1000,"hitCount":1}
            ],"extractionExamples":[]}"""
        val r = ClassificationBackupManager.restore(context, legacy)!!
        assertFalse(r.otherUser)
        assertEquals(1, r.mappingsRestored)
    }

    @Test
    fun restore_putsTheMappingsBackInTheLedgerTheyWereLearnedIn() = runBlocking {
        val wimple = WimpleImpl.getInstance()
        val before = wimple.defaultSectionID
        try {
            wimple.setDefaultSectionID("s1")
            MerchantMappingDBHandler(context).upsert("GS25 강남점", "expense", "expenses", "x101", "assets", "x201", now = 1000L)
            val json = ClassificationBackupManager.buildBackupJson(context)
            MerchantMappingDBHandler.clearAll(context)

            // Restored while another ledger is open.
            wimple.setDefaultSectionID("s2")
            val r = ClassificationBackupManager.restore(context, json)!!
            assertEquals(1, r.mappingsRestored)
            assertNull("x101 is some other account in this ledger",
                MerchantMappingDBHandler(context).find("GS25 강남점", "expense"))

            wimple.setDefaultSectionID("s1")
            assertEquals("x101", MerchantMappingDBHandler(context).find("GS25 강남점", "expense")?.lAccountId)
        } finally {
            MerchantMappingDBHandler.clearAll(context)
            wimple.setDefaultSectionID(before)
        }
    }

    /**
     * Learned in two ledgers: the backup used to hold only the one in use, and a reinstall
     * lost the other ledger's mappings.
     */
    @Test
    fun backup_keepsEveryLedger_andRestoreReturnsEachToItsOwn() = runBlocking {
        val wimple = WimpleImpl.getInstance()
        val before = wimple.defaultSectionID
        try {
            wimple.setDefaultSectionID("s1")
            MerchantMappingDBHandler(context).upsert("GS25 강남점", "expense", "expenses", "x101", "assets", "x201", now = 1000L)
            wimple.setDefaultSectionID("s2")
            MerchantMappingDBHandler(context).upsert("스타벅스", "expense", "expenses", "x102", "assets", "x202", now = 2000L)
            assertTrue(ClassificationBackupManager.hasLearnedData(context))

            // The backup is written while s1 is open.
            wimple.setDefaultSectionID("s1")
            val json = ClassificationBackupManager.buildBackupJson(context)
            assertEquals(2, ClassificationBackupManager.rowCount(json))
            MerchantMappingDBHandler.clearAll(context)

            val r = ClassificationBackupManager.restore(context, json)!!
            assertEquals(2, r.mappingsRestored)
            assertEquals("x101", MerchantMappingDBHandler(context).find("GS25 강남점", "expense")?.lAccountId)
            assertNull(MerchantMappingDBHandler(context).find("스타벅스", "expense"))
            wimple.setDefaultSectionID("s2")
            assertEquals("x102", MerchantMappingDBHandler(context).find("스타벅스", "expense")?.lAccountId)
            assertEquals(1, MerchantMappingDBHandler(context).pairHistory().size)
            assertNull(MerchantMappingDBHandler(context).find("GS25 강남점", "expense"))
        } finally {
            MerchantMappingDBHandler.clearAll(context)
            wimple.setDefaultSectionID(before)
        }
    }

    @Test
    fun restore_malformedJson_returnsNull() = runBlocking {
        val result = ClassificationBackupManager.restore(context, "not json")
        assertNull(result)
    }
}
