package kr.blogspot.charlie0301.wimple.impl

import kr.blogspot.charlie0301.wimple.model.Account
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Regression fixtures from a real device's AI classification log (2026-12-12 … 12-21), with
 * the account holder's name replaced by "홍길동". Covers transfer pairing, card-notification
 * duplicates, card cancellations and the learning guards.
 */
@RunWith(RobolectricTestRunner::class)
class BankNotificationTransferAndLearningTest {

    private fun account(what: String, id: String, title: String) =
        Account(what, id, "account", title, "", "", "", "")

    private val kakao = account("assets", "x356", "카카오뱅크주4321")
    private val mg = account("assets", "x4", "새마을금고1234")
    private val sc = account("assets", "x353", "SC은행567")
    private val woori = account("assets", "x7", "우리은행주012")
    private val hanaCard = account("liabilities", "x34", "하나카드_하나5*6*")
    private val otherIncome = account("income", "x77", "기타수입")
    private val leisure = account("expenses", "x60", "레져비")
    private val accounts = listOf(kakao, mg, sc, woori, hanaCard, otherIncome, leisure)

    private var nextId = 0
    private fun item(
        label: String, title: String, text: String, time: Long,
        pkg: String = "pkg.$label"
    ) = LocalReviewQueue.ReviewItem("id${nextId++}", time, pkg, label, title, text)

    private val t0 = 1_797_000_000_000L

    // Pair from the screenshot: 카카오뱅크 입금 + MG 출금 of the same 10,000원, 3 s apart.
    private val kakaoIn = item("카카오뱅크", "입금 10,000원", "홍길동 → 입출금통장(4321)\n잔액 45,904원", t0)
    private val mgOut = item(
        "MG새마을금고", "MG새마을금고",
        "[출금] 10,000원 1234-56-78****-9 잔액 59,115원 12/12 09:37 홍길동", t0 + 3_000
    )

    // -------------------- direction markers --------------------

    @Test
    fun ipChulgeum_isNotAnOutflowMarker() {
        // "입출금" contains "출금": the 입금 notification read as both directions.
        val text = "${kakaoIn.title} ${kakaoIn.text}"
        assertTrue(BankNotificationClassifier.isInflow(text))
        assertFalse(BankNotificationClassifier.isOutflow(text))
        val woori = "우리WON뱅킹 입출금알림 [입금] 홍길동 446,000원"
        assertTrue(BankNotificationClassifier.isInflow(woori))
        assertFalse(BankNotificationClassifier.isOutflow(woori))
    }

    @Test
    fun kindFromDirection_outflowWithoutModelKind_isExpense() {
        assertEquals(
            "expense",
            BankNotificationClassifier.kindFromDirection("SC제일은행", "[출금] 40,000원 마을－홍길동　　 567890**12계좌")
        )
    }

    // -------------------- transfer pairing --------------------

    @Test
    fun findTransferPartner_kakaoDepositFromIpchulgeumAccount_pairsWithMgWithdrawal() {
        val queue = listOf(kakaoIn, mgOut)
        assertEquals(mgOut.id, BankNotificationClassifier.findTransferPartner(kakaoIn, queue)?.id)
        assertEquals(kakaoIn.id, BankNotificationClassifier.findTransferPartner(mgOut, queue)?.id)
    }

    @Test
    fun findTransferPartner_wooriIpchulgeumAlert_pairsWithMgWithdrawal() {
        val mg446 = item(
            "MG새마을금고", "MG새마을금고",
            "[출금] 446,000원 1234-56-78****-9 잔액 7,536,063원 11/24 20:23 홍길동", t0
        )
        val woori446 = item(
            "우리WON뱅킹", "우리WON뱅킹 입출금알림",
            "[입금] 홍길동\t446,000원 012-123456-02-***계좌 잔액 779,335원 11/24 20:23:18", t0 + 1_000
        )
        assertEquals(woori446.id, BankNotificationClassifier.findTransferPartner(mg446, listOf(mg446, woori446))?.id)
    }

    @Test
    fun findTransferPartner_cardPaymentsNeverPair() {
        val card = item("하나카드", "(결제) 10,000원", "GS25 / 신용(일시불,3*9*) / 12.12 09:37", t0)
        assertNull(BankNotificationClassifier.findTransferPartner(card, listOf(card, kakaoIn)))
        assertNull(BankNotificationClassifier.findTransferPartner(kakaoIn, listOf(card, kakaoIn)))
    }

    @Test
    fun findTransferPartner_outsideTenMinutes_doesNotPair() {
        val late = mgOut.copy(id = "late", time = t0 + 11 * 60 * 1000L)
        assertNull(BankNotificationClassifier.findTransferPartner(kakaoIn, listOf(kakaoIn, late)))
    }

    @Test
    fun detectPairedTransfer_scWithdrawalAndMgDeposit_resolvesBothAccounts() {
        // SC's masked "567890**12" used to match no account; the pair stayed half-empty.
        val scOut = item("SC제일은행", "SC제일은행", "[출금] 40,000원 마을－홍길동　　 567890**12계좌\n잔액 7,675원 12/20 09:54", t0)
        val mgIn = item(
            "MG새마을금고", "MG새마을금고",
            "[입금] 40,000원 1234-56-78****-9 잔액 99,140원 12/20 09:54 홍길동", t0 + 500
        )
        val stages = mutableListOf<AiClassificationLog.Stage>()
        val result = BankNotificationClassifier.detectPairedTransfer(
            mgIn, listOf(scOut, mgIn),
            BankNotificationClassifier.ExtractedFields("income", "MG새마을금고", 40000.0),
            accounts, stages
        )
        assertNotNull(result)
        assertEquals(BankNotificationClassifier.State.AMBIGUOUS, result!!.state)
        assertEquals("transfer", result.kind)
        assertEquals(BankNotificationClassifier.TRANSFER_MERCHANT, result.merchant)
        assertEquals(mg.id, result.leftAccountId)   // receiving account
        assertEquals(sc.id, result.rightAccountId)  // sending account
    }

    @Test
    fun twoBackToBackTransfers_hanaDepositWithOldAccountNumber_resolvesToHana() {
        // 2026-12-21: MG → SC 10,000 and MG → 하나 10,000 one minute apart. 하나은행 prints the
        // old number "(구)567***98765", whose "567" matched "SC은행567" (listed before 하나).
        val hana = account("assets", "x5", "하나은행주890")
        val accs = listOf(mg, sc, hana, kakao)
        val mgOut1 = item("MG새마을금고", "MG새마을금고",
            "[출금] 10,000원 1234-56-78****-9 잔액 8,278,610원 12/21 10:00 홍길동", t0)
        val scIn = item("SC제일은행", "SC제일은행",
            "[입금] 10,000원 마을　홍길동　　 567890**12계좌\n잔액 47,675원 12/21 10:00", t0 + 3)
        val mgOut2 = item("MG새마을금고", "MG새마을금고",
            "[출금] 10,000원 1234-56-78****-9 잔액 8,268,610원 12/21 10:01 홍길동", t0 + 77_514)
        val hanaIn = item("하나은행", "",
            "입금 10,000원 홍길동         잔액 42,242원\n12/21 10:01 890-******-02468(구)567***98765", t0 + 79_084)
        val queue = listOf(mgOut1, scIn, mgOut2, hanaIn)

        assertEquals(hana.id, BankNotificationClassifier.resolveAccount(hanaIn, accs)?.id)
        assertEquals(sc.id, BankNotificationClassifier.resolveAccount(scIn, accs)?.id)

        fun paired(it: LocalReviewQueue.ReviewItem, kind: String) =
            BankNotificationClassifier.detectPairedTransfer(
                it, queue, BankNotificationClassifier.ExtractedFields(kind, null, 10000.0),
                accs, mutableListOf()
            )!!
        paired(hanaIn, "income").let { assertEquals(hana.id, it.leftAccountId); assertEquals(mg.id, it.rightAccountId) }
        paired(mgOut2, "expense").let { assertEquals(hana.id, it.leftAccountId); assertEquals(mg.id, it.rightAccountId) }
        paired(scIn, "income").let { assertEquals(sc.id, it.leftAccountId); assertEquals(mg.id, it.rightAccountId) }
        paired(mgOut1, "expense").let { assertEquals(sc.id, it.leftAccountId); assertEquals(mg.id, it.rightAccountId) }
    }

    // -------------------- easy-pay duplicates --------------------

    @Test
    fun findCardDuplicate_naverPayEchoOfHanaCardPayment_isFlagged() {
        val naver = item(
            "네이버페이", "네이버페이",
            "합정 스타약국에서 4,000원 결제되었습니다. (결제 수단: 카드 간편결제)", t0, "com.naverfin.payapp"
        )
        val card = item(
            "하나카드", "(결제) 4,000원",
            "합정스타약국 / 신용(일시불,3*9*) / 12.12 09:35 / 누적이용금액 5,824,711원", t0 + 5_000,
            "com.hanaskcard.paycla"
        )
        val queue = listOf(naver, card)
        assertEquals(card.id, BankNotificationClassifier.findCardDuplicate(naver, queue)?.id)
        // The card notification itself is the one to keep.
        assertNull(BankNotificationClassifier.findCardDuplicate(card, queue))
    }

    @Test
    fun findCardDuplicate_differentAmount_isNotFlagged() {
        val naver = item("네이버페이", "네이버페이", "이케아에서 33,700원 결제되었습니다. (결제 수단: 카드 간편결제)", t0)
        val card = item("하나카드", "(결제) 117,500원", "이케아 / 신용(일시불,2*0*)", t0 + 1_000)
        assertNull(BankNotificationClassifier.findCardDuplicate(naver, listOf(naver, card)))
    }

    // -------------------- card cancellation --------------------

    @Test
    fun applyCancellation_cardCancel_reversesAccountsAndNeverReady() {
        val cancel = item("하나카드", "(결제취소) -22,000원", "CJCGV / 신용(일시불,3*9*) / 12.18 19:28 / 누적이용금액 6,546,471원", t0)
        assertTrue(BankNotificationClassifier.isCardCancellation(cancel.title, cancel.text))
        val mapped = BankNotificationClassifier.Result(
            state = BankNotificationClassifier.State.READY, kind = "expense", merchant = "CJCGV",
            amount = 22000.0, leftAccountId = leisure.id, leftAccountTitle = leisure.title,
            rightAccountId = hanaCard.id, rightAccountTitle = hanaCard.title,
            source = BankNotificationClassifier.Source.MAPPING, confidence = 1.0
        )
        val result = BankNotificationClassifier.applyCancellation(cancel, mapped, mutableListOf())
        assertEquals(BankNotificationClassifier.State.AMBIGUOUS, result.state)
        assertEquals(hanaCard.id, result.leftAccountId)
        assertEquals(leisure.id, result.rightAccountId)
        assertEquals("CJCGV 취소", result.merchant)
        assertTrue(result.refund)
        assertTrue(BankNotificationClassifier.Result.fromJson(result.toJson())!!.refund)
    }

    @Test
    fun applyCancellation_easyPayCancel_reversesAccountsAndNeverReady() {
        // Not a card notification (no 신용/체크/일시불, title without 결제/승인), so the old
        // card-only check let it book as a second expense.
        val cancel = item("네이버페이", "네이버페이", "쿠팡에서 결제한 12,000원이 취소되었습니다.", t0)
        assertFalse(BankNotificationClassifier.isCardCancellation(cancel.title, cancel.text))
        assertTrue(BankNotificationClassifier.isCancellation(cancel.title, cancel.text))
        val mapped = BankNotificationClassifier.Result(
            state = BankNotificationClassifier.State.READY, kind = "expense", merchant = "쿠팡",
            amount = 12000.0, leftAccountId = leisure.id, leftAccountTitle = leisure.title,
            rightAccountId = hanaCard.id, rightAccountTitle = hanaCard.title,
            source = BankNotificationClassifier.Source.MAPPING, confidence = 1.0
        )
        val result = BankNotificationClassifier.applyCancellation(cancel, mapped, mutableListOf())
        assertEquals(BankNotificationClassifier.State.AMBIGUOUS, result.state)
        assertEquals(hanaCard.id, result.leftAccountId)
        assertEquals(leisure.id, result.rightAccountId)
        assertEquals("쿠팡 취소", result.merchant)
        assertTrue(result.refund)
    }

    @Test
    fun applyCancellation_refundDeposit_keepsDepositShape() {
        // A check-card refund arrives as a deposit; the result is already income-shaped
        // (left = the account that got the money). Reversing it would be wrong.
        val refund = item("하나은행", "하나은행", "체크카드 결제취소 입금 12,000원 → 입출금통장(4321)", t0)
        val income = kr.blogspot.charlie0301.wimple.model.Account("income", "x90", "account", "기타수입", "", "", "", "")
        val shaped = BankNotificationClassifier.Result(
            state = BankNotificationClassifier.State.READY, kind = "income", merchant = "결제취소",
            amount = 12000.0, leftAccountId = hanaCard.id, leftAccountTitle = hanaCard.title,
            rightAccountId = income.id, rightAccountTitle = income.title,
            source = BankNotificationClassifier.Source.ACCOUNT_DIRECT, confidence = 1.0
        )
        val result = BankNotificationClassifier.applyCancellation(refund, shaped, mutableListOf())
        assertEquals(BankNotificationClassifier.State.AMBIGUOUS, result.state)
        assertEquals(hanaCard.id, result.leftAccountId)
        assertEquals(income.id, result.rightAccountId)
        assertTrue(result.refund)
    }

    @Test
    fun refundWord_isInflow() {
        assertEquals("income", BankNotificationClassifier.kindFromDirection("쿠팡", "환불 완료 12,000원"))
    }

    @Test
    fun applyCancellation_normalPayment_isUnchanged() {
        val pay = item("하나카드", "(결제) 22,000원", "CJCGV / 신용(일시불,3*9*) / 12.18 18:56", t0)
        val r = BankNotificationClassifier.Result(BankNotificationClassifier.State.READY, merchant = "CJCGV")
        assertEquals(r, BankNotificationClassifier.applyCancellation(pay, r, mutableListOf()))
    }

    // -------------------- learning guards --------------------

    @Test
    fun isUnlearnableMerchant_bankAccountAndDebrisNames() {
        listOf(
            "MG새마을금고", "mg새마을금고", "입출금통장", "모임통장", "계좌이체", "11.19",
            "신일 / 신용", "890-******-02468 구 567***98765", "우리카드", "현대카드",
            "케이뱅크", "네이버페이", "SB1234567890123", "", null
        ).forEach { assertTrue("$it should be unlearnable", BankNotificationClassifier.isUnlearnableMerchant(it)) }
    }

    @Test
    fun isUnlearnableMerchant_realMerchantsStayLearnable() {
        listOf(
            "CJCGV", "지에스차지비주식회사", "하나카드납입_새마을금고", "카카오뱅크 이벤트 혜택",
            "삼성웰스토리(주)서울R&D", "이케아코리아(유)강동지점가구", "예금결산", "전자급여",
            "구독_에스케이쉴더스", "삼성증권_ISA", "주택청약종합저축", "저축보험(새마을금고)",
            "저축보험 새마을금고"
        ).forEach { assertFalse("$it should be learnable", BankNotificationClassifier.isUnlearnableMerchant(it)) }
    }

    @Test
    fun isUnlearnableMerchant_withContext_rejectsAppLabelAndOwnAccountNames() {
        assertTrue(BankNotificationClassifier.isUnlearnableMerchant("우리WON뱅킹", "우리WON뱅킹", accounts))
        assertTrue(BankNotificationClassifier.isUnlearnableMerchant("새마을금고1234", null, accounts))
        assertFalse(BankNotificationClassifier.isUnlearnableMerchant("CJCGV", "하나카드", accounts))
    }

    @Test
    fun counterpartyFromBody_bankBodiesWithoutMerchantField() {
        assertEquals("홍길동", BankNotificationClassifier.counterpartyFromBody(mgOut.text))
        assertEquals(
            "ISA",
            BankNotificationClassifier.counterpartyFromBody("[출금] 300,000원 1234-56-78****-9 잔액 8,288,610원 12/21 08:46 ISA")
        )
        assertNull(
            BankNotificationClassifier.counterpartyFromBody("[출금] 1,000,000원 1234-56-78****-9 잔액 9,888,610원 12/21 06:52 SB1234567890123")
        )
        assertTrue(
            BankNotificationClassifier.counterpartyFromBody("[출금] 40,000원 마을－홍길동　　 567890**12계좌\n잔액 7,675원 12/20 09:54")!!
                .contains("홍길동")
        )
    }

    // -------------------- mapping vs. notifying account --------------------

    @Test
    fun checkNotifyingAccount_mappingOnAnotherBank_usesNotifyingAccount() {
        // Mapping learned "홍길동"/income on SC; this deposit landed in 우리은행 012.
        val wooriIn = item(
            "우리WON뱅킹", "우리WON뱅킹 입출금알림",
            "[입금] 홍길동\t446,000원 012-123456-02-***계좌 잔액 779,335원 11/24 20:23:18", t0
        )
        val mapped = BankNotificationClassifier.Result(
            state = BankNotificationClassifier.State.READY, kind = "income", merchant = "홍길동",
            amount = 446000.0, leftAccountId = sc.id, leftAccountTitle = sc.title,
            rightAccountId = otherIncome.id, rightAccountTitle = otherIncome.title,
            source = BankNotificationClassifier.Source.MAPPING, confidence = 1.0
        )
        val result = BankNotificationClassifier.checkNotifyingAccount(wooriIn, mapped, accounts, mutableListOf())
        assertEquals(BankNotificationClassifier.State.AMBIGUOUS, result.state)
        assertEquals(woori.id, result.leftAccountId)
        assertEquals(otherIncome.id, result.rightAccountId)
    }

    @Test
    fun checkNotifyingAccount_mappingOnSameAccount_isUnchanged() {
        val mapped = BankNotificationClassifier.Result(
            state = BankNotificationClassifier.State.READY, kind = "expense", merchant = "가계대출이자",
            amount = 10000.0, leftAccountId = leisure.id, rightAccountId = mg.id
        )
        assertEquals(mapped, BankNotificationClassifier.checkNotifyingAccount(mgOut, mapped, accounts, mutableListOf()))
    }

    @Test
    fun resolveAccount_scMaskedNumber_matchesThreeDigitTitle() {
        val scOut = item("SC제일은행", "SC제일은행", "[출금] 40,000원 마을－홍길동　　 567890**12계좌", t0)
        assertEquals(sc.id, BankNotificationClassifier.resolveAccount(scOut, accounts)?.id)
    }

    @Test
    fun resolveAccount_threeDigitAmountPrefix_doesNotMatch() {
        val other = item("X", "입금", "440,000원 입금", t0)
        assertNull(BankNotificationClassifier.resolveAccount(other, listOf(sc)))
    }
}
