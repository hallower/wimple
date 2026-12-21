package kr.blogspot.charlie0301.wimple.impl

import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.text.DecimalFormat

/**
 * Dense synthetic test corpus for bank/card notification parsing (no personal data).
 *
 * Every known notification layout is a template; each template is filled with every
 * combination of the value pools below (amounts, merchants, dates, masked numbers). The
 * expected fields are known by construction, so each generated notification checks:
 *  - the prefilter lets it through (transactions) or stops it (marketing / failure notices),
 *  - rule extraction gets the amount, kind and merchant right.
 *
 * Add a layout here whenever a new bank / card format is supported. All failures are
 * collected and reported together, grouped by layout.
 */
@RunWith(RobolectricTestRunner::class)
class SyntheticNotificationCorpusTest {

    // -------------------- value pools --------------------

    private val amounts = listOf(1L, 990L, 1_000L, 12_345L, 300_000L, 1_234_567L, 98_765_432L)

    /** Single-token merchants: safe for layouts where the counterparty is the last word. */
    private val singleTokenMerchants = listOf(
        "KT통신요금", "월드비전", "전자의료비", "GS25역삼점", "스타벅스강남R점", "CU중계2호점",
        "쿠팡(주)", "카카오T일반택시_0", "NETFLIX.COM", "올리브영명동점", "다이소", "Uber"
    )

    /** Merchants with spaces and punctuation, for layouts that delimit the merchant. */
    private val anyMerchants = singleTokenMerchants + listOf(
        "삼성웰스토리(주)서울R&D", "카페&펍 연무장 던던 동대문점", "Apple Store", "파리바게뜨(중계점)",
        "(주)화영유통", "롯데쇼핑(주) 노원점", "SK 에너지 강변주유소"
    )

    private val dates = listOf("01/02 00:00", "12/31 23:59", "8/5 9:07")
    private val cardTails = listOf("1*2*", "9*9*")

    private val won = DecimalFormat("#,###")
    private fun w(n: Long) = won.format(n)

    // -------------------- layouts --------------------

    private class Case(val layout: String, val title: String, val text: String,
                       val kind: String, val merchant: String?, val amount: Long)

    private fun layouts(): List<Case> {
        val out = ArrayList<Case>()
        fun add(layout: String, title: String, text: String, kind: String, merchant: String?, amount: Long) =
            out.add(Case(layout, title, text, kind, merchant, amount))

        for (a in amounts) for (d in dates) {
            for (m in anyMerchants) for (t in cardTails) {
                // 하나카드 push
                add("hana_card_push", "(결제) ${w(a)}원",
                    "$m / 신용(일시불,$t) / ${d.replace('/', '.')} / 누적이용금액 ${w(a + 1_000_000)}원",
                    "expense", m, a)
                add("hana_card_push_check", "(결제) ${w(a)}원",
                    "$m / 체크 / ${d.replace('/', '.')}", "expense", m, a)
                // 하나카드 Web발신 SMS
                add("hana_card_sms", "하나카드",
                    "[Web발신] 금액 ${w(a)}원\n카드 하나$t\n손님명 홍*동\n거래종류 신용\n거래구분 일시불\n사용처 $m\n거래시간 $d\n누적금액 ${w(a + 5)}원",
                    "expense", m, a)
                // 우리카드 승인내역
                add("woori_card", "승인내역",
                    "[일시불.승인(${t.filter(Char::isDigit)}${t.filter(Char::isDigit)})]$d\n${w(a)}원 / 누적:${w(a + 10)}원\n$m",
                    "expense", m, a)
                // 현대카드
                add("hyundai_card", "현대카드",
                    "홍길동 님, 현대 ZERO 승인 ${w(a)}원 일시불, $d \r\n$m \r\n누적${w(a + 7)}원",
                    "expense", m, a)
            }
            for (m in anyMerchants) {
                // 네이버페이 등 간편결제
                add("easy_pay", "네이버페이", "${m}에서 ${w(a)}원 결제되었습니다. (결제 수단: 카드 간편결제)",
                    "expense", m, a)
                // 페이스페이
                add("face_pay_bar", "${w(a)}원 결제", "페이스페이 (SC은행) | $m", "expense", m, a)
                add("face_pay_dot", "${w(a)}원 결제", "페이스페이 (원더카드, 일시불) · $m", "expense", m, a)
                // 카카오뱅크
                add("kakao_out", "출금 ${w(a)}원", "입출금통장(1234) → $m\r\n잔액 ${w(a)}원", "expense", m, a)
                add("kakao_in", "입금 ${w(a)}원", "$m → 입출금통장(1234)\r\n잔액 ${w(a)}원", "income", m, a)
                // 케이뱅크
                add("kbank_in", "케이뱅크", "입금 ${w(a)}원\n$m | 생활통장(9876)\n잔액 ${w(a)}원", "income", m, a)
            }
            for (m in singleTokenMerchants) {
                // MG새마을금고
                add("mg_out", "MG새마을금고", "[출금] ${w(a)}원 1234-56-78****-9 잔액 ${w(a + 3)}원 $d $m",
                    "expense", m, a)
                add("mg_in", "MG새마을금고", "[입금] ${w(a)}원 1234-56-78****-9 잔액 ${w(a + 3)}원 $d $m",
                    "income", m, a)
                // SC제일은행
                add("sc_out", "SC제일은행", "[출금] ${w(a)}원 $m　　　　 567201**16계좌\n잔액 ${w(a + 3)}원 $d",
                    "expense", m, a)
                // 우리WON뱅킹
                add("woori_out", "우리WON뱅킹 입출금알림",
                    "[출금] $m ${w(a)}원 012-123456-02-***계좌 잔액 ${w(a + 3)}원 $d:47", "expense", m, a)
                // 하나은행
                add("hana_bank_in", "", "입금 ${w(a)}원 $m         잔액 ${w(a + 3)}원\n$d 890-******-02468",
                    "income", m, a)
                // Issuers from the Whooing input-format catalog (structure only, our own values):
                // KB Pay, BNK경남은행 (amount without 원), 한국투자증권, 토스뱅크.
                add("kb_pay", "KB Pay", "[KB Pay] 신용 1*2* $d ${w(a)}원 $m 승인", "expense", m, a)
                add("bnk_gyeongnam_out", "BNK경남은행",
                    "[BNK경남은행]\nBNK 경남은행\n$d\n${w(a)} 출금\n계좌 207xxxx123456\n내용 $m", "expense", m, a)
                add("korea_invest_in", "한국투자증권",
                    "[Web발신]\n[한국투자]11:11\n12****3456\n이체입금\n${w(a)}원\n(잔액${w(a + 3)})\n$m", "income", m, a)
                add("toss_bank_out", "토스뱅크", "[토스뱅크] ${w(a)}원 출금 내 토스뱅크 통장 → $m", "expense", m, a)
                // 송금 앱 (verb only)
                add("send_verb", "토스", "${m}님께 ${w(a)}원 송금했어요", "expense", null, a)
            }
        }
        return out
    }

    /** Non-transactions that must never reach classification. */
    private fun nonTransactions(): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        for (a in amounts) {
            out += "하나카드" to "이번 달 카드 청구서가 도착했습니다. 결제예정금액 ${w(a)}원"
            out += "우리카드" to "[승인거절] ${w(a)}원 한도초과"
            out += "MG새마을금고" to "잔액부족으로 ${w(a)}원 자동이체 출금이 되지 않았습니다"
            out += "현대카드" to "선착순 쿠폰 오픈! 최대 ${w(a)}원 할인"
            out += "하나은행" to "환율통지 USD 1,380원"
            out += "카카오뱅크" to "결제 실패 ${w(a)}원"
        }
        return out
    }

    // -------------------- checks --------------------

    // -------------------- mutations seen in real notifications --------------------

    private class Mutation(val name: String, val apply: (String) -> String)

    private val mutations = listOf(
        Mutation("crlf") { it.replace("\r\n", "\n").replace("\n", "\r\n") },
        Mutation("trailing_spaces") { it.lines().joinToString("\n") { l -> "$l  " } },
        // LRM / zero-width space ride along on some apps' pushes (네이버페이 "\u200e…").
        Mutation("invisible") { "\u200e" + it.replace(" / ", " /\u200b ") },
        // Some OEM notification texts arrive with decomposed Hangul.
        Mutation("nfd") { java.text.Normalizer.normalize(it, java.text.Normalizer.Form.NFD) },
        Mutation("fullwidth_digits") { it.map { c -> if (c in '0'..'9') (c - '0' + 0xFF10).toChar() else c }.joinToString("") },
        Mutation("space_before_won") { it.replace(Regex("(\\d)원"), "$1 원") },
    )

    @Test
    fun everyLayout_survivesRealWorldMutations() {
        val failures = LinkedHashMap<String, MutableList<String>>()
        var total = 0
        // One merchant/amount/date sample per layout keeps this pass fast; the clean pass above
        // already covers the value combinations.
        val samples = layouts().groupBy { it.layout }.values.flatMap { cs -> cs.filterIndexed { i, _ -> i % 97 == 0 } }
        for (c in samples) for (m in mutations) {
            total++
            val mc = Case(c.layout, m.apply(c.title), m.apply(c.text), c.kind, c.merchant, c.amount)
            val problem = check(mc) ?: continue
            failures.getOrPut("${c.layout}+${m.name}") { ArrayList() }.add(problem)
        }
        val report = failures.entries.joinToString("\n\n") { (k, list) ->
            "$k: ${list.size} failures, e.g.\n  " + list.take(2).joinToString("\n  ")
        }
        println("synthetic mutations: $total notifications, ${failures.values.sumOf { it.size }} failures")
        assertTrue("mutation failures ($total cases)\n$report", failures.isEmpty())
    }

    @Test
    fun everyLayout_extractsAmountKindAndMerchant() {
        val failures = LinkedHashMap<String, MutableList<String>>()
        val cases = layouts()
        for (c in cases) {
            val problem = check(c) ?: continue
            failures.getOrPut(c.layout) { ArrayList() }.add(problem)
        }
        val report = failures.entries.joinToString("\n\n") { (layout, list) ->
            "$layout: ${list.size} failures, e.g.\n  " + list.take(3).joinToString("\n  ")
        }
        println("synthetic corpus: ${cases.size} notifications, ${failures.values.sumOf { it.size }} failures")
        assertTrue("synthetic corpus failures (${cases.size} cases)\n$report", failures.isEmpty())
    }

    private fun check(c: Case): String? {
        val where = "[${c.title}] ${c.text.replace("\n", "⏎").replace("\r", "")}"
        BankNotificationClassifier.nonTransactionReason(c.title, c.text)?.let {
            return "prefiltered ($it): $where"
        }
        val r = RuleBasedExtractor.extract(c.title, c.text) ?: return "no extraction: $where"
        if (r.fields.amount.toLong() != c.amount) return "amount ${r.fields.amount.toLong()} != ${c.amount}: $where"
        if (r.fields.kind != c.kind) return "kind ${r.fields.kind} != ${c.kind}: $where"
        if (c.merchant != null && r.fields.merchant != c.merchant) {
            return "merchant \"${r.fields.merchant}\" != \"${c.merchant}\" (${r.merchantRule}): $where"
        }
        return null
    }

    @Test
    fun nonTransactions_arePrefiltered() {
        val leaked = nonTransactions().filter { (t, b) -> BankNotificationClassifier.nonTransactionReason(t, b) == null }
        assertTrue("not prefiltered:\n" + leaked.joinToString("\n") { "[${it.first}] ${it.second}" }, leaked.isEmpty())
    }
}
