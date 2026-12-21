package kr.blogspot.charlie0301.wimple.impl.db

import android.content.Context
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
class MerchantMappingDBHandlerTest {

    private lateinit var context: Context
    private lateinit var handler: MerchantMappingDBHandler

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        handler = MerchantMappingDBHandler(context)
        handler.clear()
    }

    @After
    fun tearDown() {
        handler.clear()
    }

    @Test
    fun upsert_insertsNewMappingWithHitCountOne() {
        handler.upsert("GS25 강남점", "expense", "expenses", "x101", "assets", "x201", now = 1000L)

        val found = handler.find("GS25 강남점", "expense")
        assertNotNull(found)
        assertEquals("gs25 강남점", found!!.merchantNorm)
        assertEquals("expense", found.kind)
        assertEquals("x101", found.lAccountId)
        assertEquals("x201", found.rAccountId)
        assertEquals(1000L, found.lastUsed)
        assertEquals(1, found.hitCount)
    }

    @Test
    fun upsert_secondCallWithOtherAccounts_overwritesAccountsAndRestartsHitCount() {
        // Issue #26: hit_count counts confirmations of the current account pair.
        handler.upsert("GS25 강남점", "expense", "expenses", "x101", "assets", "x201", now = 1000L)
        handler.upsert("GS25 강남점", "expense", "expenses", "x102", "assets", "x202", now = 2000L)

        val found = handler.find("GS25 강남점", "expense")
        assertNotNull(found)
        assertEquals("x102", found!!.lAccountId)
        assertEquals("x202", found.rAccountId)
        assertEquals(2000L, found.lastUsed)
        assertEquals(1, found.hitCount)
    }

    @Test
    fun upsert_secondCallWithSameAccounts_incrementsHitCount() {
        handler.upsert("GS25 강남점", "expense", "expenses", "x101", "assets", "x201", now = 1000L)
        handler.upsert("GS25 강남점", "expense", "expenses", "x101", "assets", "x201", now = 2000L)
        handler.upsert("GS25 강남점", "expense", "expenses", "x101", "assets", "x201", now = 3000L)

        val found = handler.find("GS25 강남점", "expense")
        assertEquals(3, found!!.hitCount)
        assertEquals(3000L, found.lastUsed)
    }

    @Test
    fun upsert_distinctKindsAtSameMerchantStoredSeparately() {
        handler.upsert("GS25 강남점", "expense", "expenses", "x101", "assets", "x201")
        handler.upsert("GS25 강남점", "income", "assets", "x201", "income", "x301")

        val expense = handler.find("GS25 강남점", "expense")
        val income = handler.find("GS25 강남점", "income")
        assertNotNull(expense)
        assertNotNull(income)
        assertEquals("x101", expense!!.lAccountId)
        assertEquals("x301", income!!.rAccountId)
    }

    @Test
    fun find_returnsNullWhenMissing() {
        assertNull(handler.find("Unknown Merchant", "expense"))
    }

    @Test
    fun normalize_collapsesWhitespaceAndLowercases() {
        handler.upsert("GS25  강남점 ", "expense", "expenses", "x101", "assets", "x201")

        // Lookup with different spacing / case should hit the same row.
        val found = handler.find("gs25 강남점", "expense")
        assertNotNull(found)
        assertEquals(1, found!!.hitCount)

        // Sanity: a different store does NOT collide.
        assertNull(handler.find("GS25 역삼점", "expense"))
    }

    @Test
    fun normalize_unifiesFullwidthAndHalfwidth() {
        // Fullwidth ASCII (FF21..FF5A range) sometimes appears via Korean IME composition or
        // copy-paste from receipt printers. NFKC collapses them.
        handler.upsert("ＧＳ２５ 강남점", "expense", "expenses", "x101", "assets", "x201")

        val found = handler.find("GS25 강남점", "expense")
        assertNotNull("fullwidth → halfwidth should collide", found)
        assertEquals(1, found!!.hitCount)
    }

    @Test
    fun normalize_stripsZeroWidthCharacters() {
        // Build with Kotlin Unicode escapes so the source stays grep-able rather than
        // embedding the actual invisible characters. Cover all four invisibles we strip:
        // ZWSP (U+200B), ZWNJ (U+200C), ZWJ (U+200D), BOM (U+FEFF) — exactly what rides
        // along on copy-paste from web-rendered notifications.
        val withInvisibles = "GS25​‌‍﻿ 강남점"
        handler.upsert(withInvisibles, "expense", "expenses", "x101", "assets", "x201")

        val found = handler.find("GS25 강남점", "expense")
        assertNotNull("invisibles should be stripped", found)
        assertEquals(1, found!!.hitCount)
    }

    @Test
    fun normalize_bracketsBecomeSpaces() {
        // Parens around the branch name should still collide with space-separated form,
        // since brackets get rewritten to whitespace before the collapse step.
        handler.upsert("GS25(강남점)", "expense", "expenses", "x101", "assets", "x201")

        val found = handler.find("GS25 강남점", "expense")
        assertNotNull("bracketed branch should collide with spaced form", found)
        assertEquals(1, found!!.hitCount)

        // But different branches inside brackets stay distinct — content survives, only
        // the bracket characters become spaces.
        assertNull(handler.find("GS25(역삼점)", "expense"))
    }

    @Test
    fun normalize_trimsLeadingAndTrailingPunctuation() {
        // "·이마트" / "이마트 " / "이마트." all collide once edge punctuation is trimmed,
        // while interior punctuation is preserved.
        handler.upsert("·이마트.", "expense", "expenses", "x101", "assets", "x201")

        assertNotNull(handler.find("이마트", "expense"))
        assertNotNull(handler.find(" 이마트 ", "expense"))
        // Interior dot survives — different merchants stay distinct.
        assertNull(handler.find("이.마.트", "expense"))
    }

    @Test
    fun normalize_doesNotMergeStoreSuffixes() {
        // Conservative normalize must NOT collapse "이마트" and "이마트 강남점" — that's a
        // policy change tracked separately as #2-B (brand/branch split).
        handler.upsert("이마트", "expense", "expenses", "x101", "assets", "x201")

        assertNull(handler.find("이마트 강남점", "expense"))
        assertNull(handler.find("이마트(주)", "expense"))
    }

    @Test
    fun upsert_blankInputsAreIgnored() {
        handler.upsert("   ", "expense", "expenses", "x101", "assets", "x201")
        handler.upsert("GS25 강남점", "", "expenses", "x101", "assets", "x201")

        assertEquals(0, handler.findAll().size)
    }

    @Test
    fun delete_removesMatchingRow() {
        handler.upsert("GS25 강남점", "expense", "expenses", "x101", "assets", "x201")
        handler.upsert("CU 신촌점", "expense", "expenses", "x102", "assets", "x202")

        val removed = handler.delete("GS25 강남점", "expense")

        assertTrue(removed)
        assertNull(handler.find("GS25 강남점", "expense"))
        assertNotNull(handler.find("CU 신촌점", "expense"))
    }

    @Test
    fun delete_returnsFalseForMissing() {
        assertFalse(handler.delete("Unknown", "expense"))
    }

    @Test
    fun findAll_orderedByLastUsedDescending() {
        handler.upsert("A", "expense", "expenses", "x101", "assets", "x201", now = 1000L)
        handler.upsert("B", "expense", "expenses", "x101", "assets", "x201", now = 3000L)
        handler.upsert("C", "expense", "expenses", "x101", "assets", "x201", now = 2000L)

        val all = handler.findAll()
        assertEquals(listOf("b", "c", "a"), all.map { it.merchantNorm })
    }

    // -------------------- restore (Task 5: 백업/복원) --------------------

    @Test
    fun restore_insertsNewRowFaithfullyWithoutBumpingHitCount() {
        handler.restore(
            MerchantMappingDBHandler.Mapping(
                merchantNorm = "gs25 강남점", kind = "expense",
                lAccountType = "expenses", lAccountId = "x101",
                rAccountType = "assets", rAccountId = "x201",
                lastUsed = 5000L, hitCount = 7
            )
        )

        val found = handler.find("GS25 강남점", "expense")
        assertNotNull(found)
        assertEquals(5000L, found!!.lastUsed)
        assertEquals(7, found.hitCount)
    }

    @Test
    fun restore_doesNotOverwriteWhenLocalIsNewer() {
        // Locally confirmed later (last_used 9000) than the backup row (last_used 1000).
        handler.upsert("GS25 강남점", "expense", "expenses", "x999", "assets", "x888", now = 9000L)
        repeat(4) { handler.upsert("GS25 강남점", "expense", "expenses", "x999", "assets", "x888", now = 9000L) }
        assertEquals(5, handler.find("GS25 강남점", "expense")!!.hitCount)

        handler.restore(
            MerchantMappingDBHandler.Mapping(
                merchantNorm = "gs25 강남점", kind = "expense",
                lAccountType = "expenses", lAccountId = "x101",
                rAccountType = "assets", rAccountId = "x201",
                lastUsed = 1000L, hitCount = 2
            )
        )

        val found = handler.find("GS25 강남점", "expense")!!
        assertEquals("x999", found.lAccountId)
        assertEquals(5, found.hitCount)
    }

    @Test
    fun restore_keepsRecentCorrection_overOlderBackupWithHigherHitCount() {
        // The user corrected the accounts (hit_count restarts at 1) after the backup, which
        // still holds the old pair confirmed 7 times. The correction must survive.
        handler.upsert("GS25 강남점", "expense", "expenses", "x999", "assets", "x888", now = 9000L)
        handler.restore(
            MerchantMappingDBHandler.Mapping(
                merchantNorm = "gs25 강남점", kind = "expense",
                lAccountType = "expenses", lAccountId = "x101",
                rAccountType = "assets", rAccountId = "x201",
                lastUsed = 5000L, hitCount = 7
            )
        )
        val found = handler.find("GS25 강남점", "expense")!!
        assertEquals("x999", found.lAccountId)
        assertEquals(1, found.hitCount)
    }

    // -------------------- pair history (issue #26 stage 4) --------------------

    @Test
    fun pairHistory_countsOnlyRecentPairs_andGoesWithTheLastMapping() {
        val day = 24L * 3600 * 1000
        val now = 400L * day
        handler.upsert("김철수", "expense", "expenses", "x1", "assets", "x9", now = now - 300 * day)
        handler.upsert("김철수", "expense", "expenses", "x2", "assets", "x9", now = now - 10 * day)
        handler.upsert("김철수", "transfer", "assets", "x3", "assets", "x9", now = now - 5 * day)
        assertEquals("the pair from 300 days ago is outside the window", 2, handler.distinctPairCount("김철수", now))
        assertEquals(3, handler.pairHistory().size)

        handler.delete("김철수", "expense")
        assertEquals("a transfer mapping remains, so the history stays", 3, handler.pairHistory().size)
        handler.delete("김철수", "transfer")
        assertEquals("last mapping gone → history gone", 0, handler.pairHistory().size)
    }

    @Test
    fun openingAnOldPairTable_addsTheLastUsedColumn() {
        // A device that ran stage 4 before this change has the pair table without last_used.
        val ctx = org.robolectric.RuntimeEnvironment.getApplication()
        val name = "old_pairs.db"
        ctx.deleteDatabase(name)
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(ctx.getDatabasePath(name), null).use { db ->
            db.version = 1
            db.execSQL("CREATE TABLE merchant_pair_history (merchant_norm TEXT NOT NULL, l_account_id TEXT NOT NULL, r_account_id TEXT NOT NULL, PRIMARY KEY (merchant_norm, l_account_id, r_account_id))")
            db.execSQL("INSERT INTO merchant_pair_history VALUES ('old', 'x1', 'x9')")
        }
        val h = MerchantMappingDBHandler(ctx, name)
        val migratedAt = System.currentTimeMillis()
        val now = migratedAt + 1000L
        h.upsert("old", "expense", "expenses", "x2", "assets", "x9", now = now)
        val rows = h.pairHistory().sortedBy { it.lAccountId }
        assertEquals(2, rows.size)
        assertTrue("pre-existing row is dated from the migration, not 0", rows[0].lastUsed >= migratedAt)
        assertEquals(now, rows[1].lastUsed)
        assertEquals("both pairs still count after the upgrade", 2, h.distinctPairCount("old", now = now))
        assertEquals("and age out together", 0, h.distinctPairCount("old", now = now + MerchantMappingDBHandler.PAIR_WINDOW_MS + 1))
    }

    @Test
    fun restorePair_keepsTheNewerLastUsed() {
        handler.upsert("GS25", "expense", "expenses", "x1", "assets", "x9", now = 5000L)
        handler.restorePair(MerchantMappingDBHandler.PairRow("gs25", "x1", "x9", 1000L))
        assertEquals(5000L, handler.pairHistory().single().lastUsed)
        handler.restorePair(MerchantMappingDBHandler.PairRow("gs25", "x1", "x9", 9000L))
        assertEquals(9000L, handler.pairHistory().single().lastUsed)
        handler.restorePair(MerchantMappingDBHandler.PairRow("gs25", "x2", "x9", 100L))
        assertEquals(2, handler.pairHistory().size)
    }

    @Test
    fun restore_overwritesWhenBackupIsNewer() {
        handler.upsert("GS25 강남점", "expense", "expenses", "x999", "assets", "x888", now = 1000L)
        assertEquals(1, handler.find("GS25 강남점", "expense")!!.hitCount)

        handler.restore(
            MerchantMappingDBHandler.Mapping(
                merchantNorm = "gs25 강남점", kind = "expense",
                lAccountType = "expenses", lAccountId = "x101",
                rAccountType = "assets", rAccountId = "x201",
                lastUsed = 5000L, hitCount = 7
            )
        )

        val found = handler.find("GS25 강남점", "expense")!!
        assertEquals("x101", found.lAccountId)
        assertEquals(7, found.hitCount)
    }

    @Test
    fun clear_emptiesTable() {
        handler.upsert("GS25 강남점", "expense", "expenses", "x101", "assets", "x201")
        handler.upsert("CU 신촌점", "expense", "expenses", "x102", "assets", "x202")

        handler.clear()

        assertEquals(0, handler.findAll().size)
    }
}
