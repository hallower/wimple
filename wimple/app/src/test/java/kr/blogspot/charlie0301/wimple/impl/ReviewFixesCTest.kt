package kr.blogspot.charlie0301.wimple.impl

import kr.blogspot.charlie0301.wimple.BankNotificationListener
import kr.blogspot.charlie0301.wimple.impl.BankNotificationClassifier.Source
import kr.blogspot.charlie0301.wimple.impl.BankNotificationClassifier.State
import kr.blogspot.charlie0301.wimple.model.Account
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Review fixes C1–C7 (medium priority) on the classification cascade. */
@RunWith(RobolectricTestRunner::class)
class ReviewFixesCTest {

    private fun item(id: String, time: Long, pkg: String, label: String, title: String, text: String) =
        LocalReviewQueue.ReviewItem(id = id, time = time, packageName = pkg, appLabel = label, title = title, text = text)

    private fun account(what: String, id: String, title: String) = Account(what, id, "account", title, "", "", "", "")

    // ---------- C1: movement verbs are directions when pairing ----------

    @Test
    fun pairing_twoSentTransfersOfTheSameAmount_doNotPair() {
        val a = item("a", 1_000_000L, "viva.republica.toss", "토스", "", "홍길동님께 50,000원 송금했어요")
        val b = item("b", 1_060_000L, "viva.republica.toss", "토스", "", "김철수님께 50,000원 송금했어요")
        assertNull(BankNotificationClassifier.findTransferPartner(a, listOf(a, b)))
    }

    @Test
    fun pairing_sentAndReceivedOfTheSameAmount_pair() {
        val a = item("a", 1_000_000L, "viva.republica.toss", "토스", "", "홍길동님께 50,000원 송금했어요")
        val b = item("b", 1_060_000L, "com.kbankwith.smartbank", "케이뱅크", "", "50,000원 받았어요")
        assertEquals("b", BankNotificationClassifier.findTransferPartner(a, listOf(a, b))?.id)
    }

    @Test
    fun pairing_bankWithdrawalAndPayTopUp_pair_andTheTopUpIsTheInflowLeg() {
        val bank = item("a", 1_000_000L, "com.smg.spbs", "MG새마을금고", "", "[출금] 50,000원 1234-56-78****-9 잔액 1,000원 12/21 09:00 토스")
        val pay = item("b", 1_030_000L, "viva.republica.toss", "토스", "", "토스머니 50,000원 충전 완료")
        assertEquals("b", BankNotificationClassifier.findTransferPartner(bank, listOf(bank, pay))?.id)
        assertTrue(BankNotificationClassifier.isInflowOrReceived("${pay.title} ${pay.text}"))
        assertTrue(BankNotificationClassifier.isOutflowOrSent("${bank.title} ${bank.text}"))
    }

    @Test
    fun pairing_depositNamingTheSender_isStillADeposit() {
        val t = "[입금] 50,000원 송금인 홍길동"
        assertTrue(BankNotificationClassifier.isInflowOrReceived(t))
        assertFalse(BankNotificationClassifier.isOutflowOrSent(t))
        assertTrue(BankNotificationClassifier.isInflowOrReceived("홍길동님이 50,000원 보냈어요"))
    }

    // ---------- C2: the receiver's pre-filter normalizes the text ----------

    @Test
    fun prefilter_fullWidthDigits_passAsATransaction() {
        assertTrue(BankNotificationListener.looksLikeTransaction("", "[출금] １２，０００원 잔액 ３０，０００원 홍길동"))
    }

    @Test
    fun prefilter_decomposedHangulKeyword_passesAsATransaction() {
        val decomposed = java.text.Normalizer.normalize("출금 12,000원", java.text.Normalizer.Form.NFD)
        assertTrue(BankNotificationListener.looksLikeTransaction("", decomposed))
    }

    // ---------- C3: layout words never become the counterparty ----------

    @Test
    fun counterparty_layoutWordAtTheEnd_isSkipped() {
        assertNull(BankNotificationClassifier.counterpartyFromBody("(결제) 3,500원 신용(일시불,1*2*) 12.21 07:36 누적이용금액"))
        assertEquals("홍길동", BankNotificationClassifier.counterpartyFromBody("[출금] 10,000원 1234-56-78****-9 잔액 5,000원 12/21 09:00 홍길동 안내"))
    }

    // ---------- C4: short category keywords need boundaries ----------

    @Test
    fun keyword_ktx_isNotTelecom_butKtIs() {
        val telecom = account("expenses", "x55", "통신비")
        assertNull(BankNotificationClassifier.inferCategoryByKeyword("KTX 승차권 59,800원 승인", "expense", listOf(telecom)))
        assertEquals("x55", BankNotificationClassifier.inferCategoryByKeyword("KT 요금 33,000원 출금", "expense", listOf(telecom))?.id)
    }

    @Test
    fun keyword_smartStore_isNotAMart_butHanaroMartIs() {
        val mart = account("expenses", "x48", "마트")
        assertNull(BankNotificationClassifier.inferCategoryByKeyword("스마트스토어 12,000원 승인", "expense", listOf(mart)))
        assertEquals("x48", BankNotificationClassifier.inferCategoryByKeyword("하나로마트 12,000원 승인", "expense", listOf(mart))?.id)
    }

    @Test
    fun keyword_cup_isNotAConvenienceStore() {
        val store = account("expenses", "x41", "편의점")
        assertNull(BankNotificationClassifier.inferCategoryByKeyword("CUPID 5,000원 승인", "expense", listOf(store)))
        assertEquals("x41", BankNotificationClassifier.inferCategoryByKeyword("CU 강남점 5,000원 승인", "expense", listOf(store))?.id)
    }

    // ---------- C5: a sibling account at the notifying bank is not a counterparty ----------

    @Test
    fun transfer_sameBankSibling_isNotPickedFromTheBankNameAlone() {
        val source = account("assets", "x1", "우리은행주012")
        val sibling = account("assets", "x2", "우리은행적금")
        val other = account("assets", "x3", "새마을금고1234")
        val extracted = BankNotificationClassifier.ExtractedFields("expense", null, 50_000.0)
        val onlyBankName = item("a", 0L, "com.wooribank.smart.npib", "우리WON뱅킹", "",
            "[출금] 50,000원 1002-012-******* 잔액 1,000,000원 12/21 09:00 우리은행 홍길동")
        assertNull(BankNotificationClassifier.detectTransfer(onlyBankName, extracted, listOf(source, sibling), mutableListOf()))

        val namesOtherBank = item("b", 0L, "com.wooribank.smart.npib", "우리WON뱅킹", "",
            "[출금] 50,000원 1002-012-******* 잔액 1,000,000원 12/21 09:00 새마을금고 홍길동")
        val r = BankNotificationClassifier.detectTransfer(namesOtherBank, extracted, listOf(source, sibling, other), mutableListOf())
        assertNotNull(r)
        assertEquals("x3", r!!.leftAccountId)
        assertEquals("x1", r.rightAccountId)
    }

    @Test
    fun transfer_sameBankSibling_isNotPickedWhenTheSourceIsTheSavingsAccount() {
        val savings = account("assets", "x2", "우리은행적금")
        val main = account("assets", "x1", "우리은행주012")
        val extracted = BankNotificationClassifier.ExtractedFields("expense", null, 50_000.0)
        // The notifying account carries no number the text names, so the bank name alone
        // must not make the other 우리은행 account the counterparty.
        val item = item("c", 0L, "com.wooribank.smart.npib", "우리WON뱅킹", "",
            "[출금] 50,000원 우리은행적금 잔액 1,000,000원 12/21 09:00 우리은행 홍길동")
        assertNull(BankNotificationClassifier.detectTransfer(item, extracted, listOf(savings, main), mutableListOf()))
    }

    // ---------- C6: tail rules stop at the next separator, amounts are never merchants ----------

    @Test
    fun ruleExtractor_tailAfterAmountSegment_takesOnlyTheMerchant() {
        val (m, rule) = RuleBasedExtractor.merchant("원더카드 | 승인 12,000원 · 스타벅스")
        assertEquals("스타벅스", m)
        assertEquals("dot_tail", rule)
    }

    @Test
    fun ruleExtractor_amountSegment_isNotAMerchant() {
        val (m, _) = RuleBasedExtractor.merchant("페이스페이 (SC은행) | 승인 12,000원")
        assertNotEquals("승인 12,000원", m)
        assertTrue(m == null || !m.contains("원"))
    }

    // ---------- C7: AMBIGUOUS never carries READY-grade confidence ----------

    @Test
    fun confidence_ambiguousAtOne_isCappedBelowReady() {
        val r = BankNotificationClassifier.Result(state = State.AMBIGUOUS, source = Source.TRANSFER, confidence = 1.0)
        assertEquals(BankNotificationClassifier.THRESHOLD_AMBIGUOUS, BankNotificationClassifier.consistentConfidence(r).confidence, 0.0)
        val ready = BankNotificationClassifier.Result(state = State.READY, source = Source.MAPPING, confidence = 1.0)
        assertEquals(1.0, BankNotificationClassifier.consistentConfidence(ready).confidence, 0.0)
    }
}
