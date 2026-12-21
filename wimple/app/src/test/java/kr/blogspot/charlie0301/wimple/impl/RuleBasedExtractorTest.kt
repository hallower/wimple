package kr.blogspot.charlie0301.wimple.impl

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/**
 * Issue #26: rule-based extraction over real notification formats (names replaced by 홍길동,
 * account numbers changed).
 */
@RunWith(RobolectricTestRunner::class)
class RuleBasedExtractorTest {

    private fun x(title: String, text: String) = RuleBasedExtractor.extract(title, text)

    private fun assertExtract(
        title: String, text: String, kind: String, merchant: String?, amount: Long, rule: String? = null
    ) {
        val r = x(title, text)
        requireNotNull(r) { "no extraction for $title / $text" }
        assertEquals("kind", kind, r.fields.kind)
        assertEquals("merchant", merchant, r.fields.merchant)
        assertEquals("amount", amount.toDouble(), r.fields.amount, 0.0)
        if (rule != null) assertEquals("rule", rule, r.merchantRule)
    }

    @Test fun hanaCard_payment_titleAmount_slashMerchant() = assertExtract(
        "(결제) 9,500원", "삼성웰스토리(주)서울R&D / 신용(일시불,1*2*) / 08.24 12:35 / 누적이용금액 1,406,126원",
        "expense", "삼성웰스토리(주)서울R&D", 9500, "card_slash")

    @Test fun hanaCard_webSms_labelledMerchant() = assertExtract(
        "하나카드", "[Web발신] 금액 8,683원\n카드 하나1*2*\n손님명 홍*동\n거래종류 신용\n거래구분 일시불\n사용처 브라이트에너지파트\n거래시간 10/17 00:12\n누적금액 1,681,237원",
        "expense", "브라이트에너지파트", 8683, "labelled")

    @Test fun wooriCard_approval_lastLine() = assertExtract(
        "승인내역", "[일시불.승인(1234)]08/24 22:16\n5,000원 / 누적:571,508원\n씨제이대한통운",
        "expense", "씨제이대한통운", 5000, "card_last_line")

    @Test fun hyundaiCard_approval_nextLine() = assertExtract(
        "현대카드", "홍길동 님, 현대 ZERO 승인 335,000원 3개월, 8/24 21:42 \r\nTeslaMotors \r\n누적4,402,651원",
        "expense", "TeslaMotors", 335000, "card_next_line")

    @Test fun overseasApproval_krw() = assertExtract(
        "결제", "(1*2*)홍*동님 11/20 12:26/해외/승인/KRW 13,745/AliExpress.com         London     신용 결제로 처리되었습니다.",
        "expense", "AliExpress.com", 13745, "overseas")

    @Test fun naverPay_easyPay() = assertExtract(
        "\u200e네이버페이", "\u200e평창(하)휴게소에서 6,000원 결제되었습니다. (결제 수단: 카드 간편결제)",
        "expense", "평창(하)휴게소", 6000, "easy_pay")

    @Test fun facePay_barTail() = assertExtract(
        "10,028원 결제", "페이스페이 (SC은행) | 엘보넬(ele bonheur)",
        "expense", "엘보넬(ele bonheur)", 10028, "bar_tail")

    @Test fun facePay_dotTail() = assertExtract(
        "17,700원 결제", "페이스페이 (원더카드2.0 FREE+, 일시불) · 카페&펍 연무장 던던 동대문점",
        "expense", "카페&펍 연무장 던던 동대문점", 17700, "dot_tail")

    @Test fun kakaoBank_deposit_arrowIn() = assertExtract(
        "입금 24원", "프렌즈 체크카드 캐시백 → 입출금통장(1234)\r\n잔액 24원",
        "income", "프렌즈 체크카드 캐시백", 24, "arrow_in")

    @Test fun kakaoBank_withdrawal_arrowOut() = assertExtract(
        "출금 200,000원", "입출금통장(1234) → 코인원\r\n잔액 24원",
        "expense", "코인원", 200000, "arrow_out")

    @Test fun kakaoBank_groupAccount_arrowIn() = assertExtract(
        "모임통장 입금 5,000원", "홍길동 → 모임통장(5678)",
        "income", "홍길동", 5000, "arrow_in")

    @Test fun kBank_deposit_barAccount() = assertExtract(
        "케이뱅크", "입금 300,000원\n플러스박스(급할 때 쓸 여윳돈) | 생활통장(9876)\n잔액 300,000원",
        "income", "플러스박스(급할 때 쓸 여윳돈)", 300000, "bar_account")

    @Test fun mg_withdrawal_counterpartyAtEnd() = assertExtract(
        "MG새마을금고", "[출금] 58,550원 1234-56-78****-9 잔액 7,448,697원 08/25 19:22 KT통신요금",
        "expense", "KT통신요금", 58550, "counterparty")

    @Test fun mg_deposit_counterpartyAtEnd() = assertExtract(
        "MG새마을금고", "[입금] 5,900원 1234-56-78****-9 잔액 7,049,777원 08/25 02:15 전자의료비",
        "income", "전자의료비", 5900, "counterparty")

    @Test fun sc_withdrawal_counterpartyBeforeAccount() = assertExtract(
        "SC제일은행", "[출금] 40,000원 월드비전　　　　 567201**16계좌\n잔액 145,711원 08/25 02:29",
        "expense", "월드비전", 40000)

    @Test fun sc_withdrawal_payAppIsNotAMerchant() = assertExtract(
        // Pay-app names are never learned (one name, many real merchants).
        "SC제일은행", "[출금] 21,145원 토스페이　　　　 567201**16계좌\n잔액 452,416원 08/28 16:01",
        "expense", null, 21145, "none")

    @Test fun woori_withdrawal_merchantBeforeAmount() = assertExtract(
        "우리WON뱅킹 입출금알림", "[출금] 월드비전 30,000원 012-123456-02-***계좌 잔액 23,069원 09/01 19:22:47",
        "expense", "월드비전", 30000)

    @Test fun hanaBank_deposit_ownName() = assertExtract(
        "", "입금 10,000원 홍길동         잔액 42,242원\n12/21 10:01 890-******-02468(구)567***98765",
        "income", "홍길동", 10000)

    @Test fun kakaoBank_interest_noArrow() {
        val r = x("오늘은 정기이자 받는 날!", "입출금통장(1234)에 1원이 입금되었어요.")
        requireNotNull(r)
        assertEquals("income", r.fields.kind)
        assertEquals(1.0, r.fields.amount, 0.0)
    }

    @Test fun cardCancellation_isOutflowKindWithAmount() {
        // Cancellation reversal happens later (applyCancellation); extraction keeps the card kind.
        val r = x("(결제취소) 9,000원", "편의점알파 / 신용(일시불,1*2*) / 12.21 11:00 / 누적이용금액 4,558,890원")
        requireNotNull(r)
        assertEquals("expense", r.fields.kind)
        assertEquals("편의점알파", r.fields.merchant)
        assertEquals(9000.0, r.fields.amount, 0.0)
    }

    @Test fun noAmount_isNull() = assertNull(x("하나카드", "이번 달 혜택을 확인하세요"))

    @Test fun noDirection_isNull() = assertNull(x("MG새마을금고", "잔액 1,000원 알림 설정이 변경되었습니다"))

    @Test fun bankNameIsNeverTheMerchant() {
        val r = x("MG새마을금고", "[출금] 100,000원 1234-56-78****-9 잔액 59,140원 12/20 09:55")
        requireNotNull(r)
        assertTrue("merchant=${r.fields.merchant}", r.fields.merchant == null ||
            !BankNotificationClassifier.isUnlearnableMerchant(r.fields.merchant!!))
    }

    /** Local-only: amount accuracy over the device's confirmed examples (golden-local). */
    @Test
    fun localDeviceExamples_amountAccuracyAtLeast98Percent() {
        val f = File("src/test/golden-local/ai_replay.json")
        assumeTrue("no local golden dataset", f.exists())
        val examples = JSONObject(f.readText(Charsets.UTF_8)).getJSONArray("examples")
        var total = 0
        var ok = 0
        for (i in 0 until examples.length()) {
            val e = examples.getJSONObject(i)
            // Old rows lost their title, and card amounts live only in the title.
            if (e.optString("title").isBlank()) continue
            total++
            val r = x(e.getString("title"), e.getString("text"))
            if (r != null && r.fields.amount.toLong() == e.getLong("amount")) ok++
        }
        assumeTrue("no titled examples", total > 0)
        assertTrue("amount accuracy $ok/$total", ok >= total * 0.98)
    }
}
