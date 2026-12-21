package kr.blogspot.charlie0301.wimple.impl

import java.text.Normalizer

/**
 * Issue #26: AI-free replacement for the extract step of [BankNotificationClassifier].
 *
 * Pulls (kind, merchant, amount) out of a bank/card notification with format rules. Unlike the
 * model it is deterministic: the same notification always yields the same merchant, so a
 * mapping learned from one confirmation is hit again by the next notification of that merchant.
 *
 * - amount: [BankNotificationClassifier.extractAmountFromText] on title + body (title first,
 *   balance / cumulative figures skipped, "KRW n" supported).
 * - kind: direction markers only (출금/결제/승인 → expense, 입금/환급/캐시백 → income); a card
 *   purchase without a marker is an expense. Whether an outflow is really a transfer is left
 *   to the later cascade stages (pairing, mapping, own-account detection).
 * - merchant: per-format rules below, then [BankNotificationClassifier.counterpartyFromBody].
 */
internal object RuleBasedExtractor {

    data class Extraction(
        val fields: BankNotificationClassifier.ExtractedFields,
        /** Which rule produced the merchant, for the classification log. */
        val merchantRule: String
    )

    private class MerchantRule(val name: String, val regex: Regex)

    private val ML = setOf(RegexOption.MULTILINE)

    // Order matters: labelled fields first, then structural formats, then card bodies.
    private val MERCHANT_RULES = listOf(
        // 하나카드 Web발신: "사용처 브라이트에너지파트"
        MerchantRule("labelled", Regex("""사용처\s+(.+)$""", ML)),
        // BNK경남은행: "내용 홍길동카페"
        MerchantRule("labelled_content", Regex("""^내용\s+(.+?)\s*$""", ML)),
        // KB Pay: "[KB Pay] 신용 1*2* 11/20 15:15 22,222원 홍길동카페 승인"
        MerchantRule("amount_then_approved", Regex("""[0-9,]+\s*원\s+(.+?)\s+승인\s*$""", ML)),
        // 네이버페이 등 간편결제: "평창(하)휴게소에서 6,000원 결제되었습니다."
        MerchantRule("easy_pay", Regex("""^(.+?)에서\s*[0-9,]+\s*원\s*결제""", ML)),
        // 카카오뱅크 출금: "입출금통장(4321) → 코인원"
        MerchantRule("arrow_out", Regex("""\(\d+\)\s*→\s*(.+?)\s*$""", ML)),
        // 카카오뱅크 입금: "프렌즈 체크카드 캐시백 → 입출금통장(4321)"
        MerchantRule("arrow_in", Regex("""^(.+?)\s*→\s*\S*\(\d+\)""", ML)),
        // 케이뱅크: "홍길동 | 생활통장(8765)"
        MerchantRule("bar_account", Regex("""^(.+?)\s*\|\s*\S*\(\d+\)""", ML)),
        // 페이스페이: "페이스페이 (SC은행) | 엘보넬(ele bonheur)" / "… · 카페 연무장점"
        // The capture ends at the line's last separator-free segment, so "원더카드 | 승인
        // 12,000원 · 스타벅스" yields "스타벅스", not the whole tail.
        MerchantRule("bar_tail", Regex("""\|\s*([^|·\n]+?)\s*$""", ML)),
        MerchantRule("dot_tail", Regex("""·\s*([^|·\n]+?)\s*$""", ML)),
        // 해외 승인: ".../승인/KRW 13,745/AliExpress.com         London ..."
        MerchantRule("overseas", Regex("""/KRW\s*[0-9,]+/(\S+)""")),
        // 현대카드: "… 승인 335,000원 3개월, 8/24 21:42 \r\nTeslaMotors \r\n누적…"
        MerchantRule("card_next_line", Regex("""승인\s*[0-9,]+\s*원[^\n]*\n\s*(.+?)\s*$""", ML)),
        // 우리카드 승인내역: "…원 / 누적:571,508원\n씨제이대한통운"
        MerchantRule("card_last_line", Regex("""누적:\s*[0-9,]+\s*원\s*\n\s*(.+?)\s*$""", ML)),
        // 하나카드 (결제): "삼성웰스토리(주)서울R&D / 신용(일시불,2*0*) / 08.24 12:35 / 누적…"
        MerchantRule("card_slash", Regex("""^(.+?)\s*/\s*(?:신용|체크)""", ML)),
    )

    private val ACCOUNT_SUFFIX_REGEX = Regex("""\s*\S*통장\(\d+\)""")
    private val LETTER_REGEX = Regex("[A-Za-z가-힣]")
    // A segment that still carries an amount is layout, not a merchant ("승인 12,000원").
    private val AMOUNT_IN_SEGMENT_REGEX = Regex("""\d[\d,]*\s*원|KRW\s*\d""")
    // Stage 4 (offline replay): label words of the notification layout that the counterparty
    // fallback picked up as a "merchant". "누적이용금액" is in every 하나카드 body, so a mapping
    // learned on it matched every later card notification by body_contains.
    private val STOP_WORDS = setOf(
        "누적이용금액", "이용금액", "누적", "안내", "알림", "잔액", "승인", "결제", "취소", "입금",
        "출금", "이체", "일시불", "신용", "체크", "체크카드", "해외", "해외결제", "할부", "거래"
    )
    private val STOP_PARTS = listOf("매출취소", "이용금액", "결제금액", "승인금액")

    /** Layout words that are never a merchant (rule engine). */
    fun isStopWord(raw: String): Boolean {
        val k = Normalizer.normalize(raw, Normalizer.Form.NFKC).replace(Regex("\\s+"), "").lowercase()
        return k in STOP_WORDS || STOP_PARTS.any { k.contains(it) }
    }

    // Stage 4: notifications that state the movement as a verb instead of 입금/출금
    // ("홍길동님께 12,000원 송금했어요", "12,000원 받았어요", "페이머니 50,000원 충전").
    // "홍길동님이 50,000원 보냈어요": the other person sent, so this side received.
    private val RECEIVE_VERB_REGEX = Regex("받았|받기 완료|받으셨|님이[^\\n]{0,20}보냈")
    private val SEND_VERB_REGEX = Regex("송금|보냈|보내기 완료|충전")

    /** Kind from a movement verb: received → income; sent / topped up → expense. */
    internal fun verbKind(s: String): String? = when {
        RECEIVE_VERB_REGEX.containsMatchIn(s) -> "income"
        SEND_VERB_REGEX.containsMatchIn(s) -> "expense"
        else -> null
    }

    private val INVISIBLE_REGEX = Regex("[\\u200B-\\u200F\\u2068\\u2069\\uFEFF]")

    fun extract(title: String, text: String): Extraction? {
        val t = clean(title)
        val b = clean(text)
        val amount = BankNotificationClassifier.extractAmountFromText("$t\n$b") ?: return null
        val kind = BankNotificationClassifier.kindFromDirection(t, b)
            ?: (if (BankNotificationClassifier.isCardTransaction(t, b)) "expense" else null)
            ?: verbKind("$t\n$b")
            ?: return null
        val (merchant, rule) = merchant(b)
        return Extraction(BankNotificationClassifier.ExtractedFields(kind, merchant, amount), rule)
    }

    /** Merchant / counterparty and the name of the rule that found it ("none" when absent). */
    fun merchant(body: String): Pair<String?, String> {
        val b = clean(body)
        for (rule in MERCHANT_RULES) {
            val raw = rule.regex.find(b)?.groupValues?.get(1) ?: continue
            val v = raw.replace(ACCOUNT_SUFFIX_REGEX, "").trim()
            if (v.isNotEmpty() && LETTER_REGEX.containsMatchIn(v) && !AMOUNT_IN_SEGMENT_REGEX.containsMatchIn(v) &&
                !BankNotificationClassifier.isUnlearnableMerchant(v) && !isStopWord(v)
            ) return v to rule.name
        }
        val counterparty = BankNotificationClassifier.counterpartyFromBody(b)?.takeUnless { isStopWord(it) }
        return counterparty to (if (counterparty != null) "counterparty" else "none")
    }

    private fun clean(s: String): String =
        Normalizer.normalize(s.replace(INVISIBLE_REGEX, ""), Normalizer.Form.NFKC)
            .replace("\r\n", "\n").replace('\r', '\n')
}
