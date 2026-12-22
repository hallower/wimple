package kr.blogspot.charlie0301.wimple.impl

import android.content.Context
import android.util.Log
import androidx.annotation.VisibleForTesting
import com.google.mlkit.genai.prompt.Generation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kr.blogspot.charlie0301.wimple.impl.db.ExtractionExampleDBHandler
import kr.blogspot.charlie0301.wimple.impl.db.MerchantMappingDBHandler
import kr.blogspot.charlie0301.wimple.impl.util.DateFormatUtils
import kr.blogspot.charlie0301.wimple.impl.util.GenAiAvailability
import kr.blogspot.charlie0301.wimple.model.Account
import kr.blogspot.charlie0301.wimple.model.Entry
import kr.blogspot.charlie0301.wimple.model.Item
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.max

/**
 * Two-step classifier that turns a captured bank notification into a suggested transaction.
 *
 * 1. **Extract**: ML Kit Prompt API call asks Gemini Nano to parse the Korean notification
 *    body into `(kind, merchant, amount)` as JSON.
 * 2. **Mapping cascade**: look up `(merchant_norm, kind)` in [MerchantMappingDBHandler]; on
 *    hit and the referenced accounts still exist, return [State.READY] with confidence 1.0.
 * 3. **Similarity cascade**: on miss, gather candidates from [WimpleImpl.getCachedEntries],
 *    feed a JSON list of them to Gemini Nano, and ask which is the closest analogue. Map
 *    the model's confidence into READY / AMBIGUOUS / UNPARSED bands and use the matched
 *    entry's left/right accounts as the suggestion.
 *
 * All AI failures (parser errors, AICore unavailable, candidate id not in EntryDB,
 * suggested account no longer in AccountDB) collapse to a `Result` with what we know so
 * far — extraction usually still succeeds even if the similarity step doesn't, so the user
 * sees the merchant and amount even on UNPARSED rows.
 */
object BankNotificationClassifier {

    private const val LOG_TAG = "BankNotiClassifier"
    /**
     * Cap on candidates fed to the AI similarity step. Dropped from an earlier 30 because
     * Gemini Nano's effective attention budget can't reliably reason over a long candidate
     * list — past ~10 entries lost-in-the-middle starts to dominate and confidence
     * calibration drifts. The pre-filter in [pickCandidates] is now responsible for getting
     * the right merchant/amount neighbors into the top 10.
     */
    private const val MAX_CANDIDATES = 10
    /**
     * Cap on multi-shot examples injected into the extract prompt. Three is enough for
     * format diversity (typically expense + income + transfer) without crowding the small
     * Gemini Nano context window — adding more risks pushing the live notification or
     * schema/rules out of the model's effective attention.
     */
    private const val MAX_EXTRACT_SHOTS = 3

    // Confidence thresholds, mirrored from the design doc. Above READY we offer one-tap
    // confirmation; in the AMBIGUOUS band the user gets a candidate picker; below
    // AMBIGUOUS we treat similarity as too weak to seed the form and fall back to manual.
    //
    // THRESHOLD_AMBIGUOUS was raised from 0.5 → 0.7 because "medium" confidence
    // (CONFIDENCE_MEDIUM = 0.65) dominated the dev-log output and contained both
    // genuine close-but-not-exact matches AND post-hallucination near-misses. After
    // [grounding_check] removes the obvious hallucinations, the residual medium
    // results were still wrong often enough that surfacing them as a candidate
    // picker was lower-utility than asking the user to enter the row manually.
    // Net effect: similarity now produces only READY (high) or UNPARSED (medium/low);
    // AMBIGUOUS remains in the enum and is reachable only if the model regresses to
    // a numeric confidence in [0.7, 0.8).
    private const val THRESHOLD_READY = 0.8
    internal const val THRESHOLD_AMBIGUOUS = 0.7

    // Discrete confidence mapping. We ask the model for "high"/"medium"/"low" instead of a
    // continuous 0.0–1.0 score because small on-device models calibrate ordinal labels much
    // more reliably than continuous values. The numeric scores below land each label inside
    // its target band (READY ≥ 0.8, AMBIGUOUS ≥ 0.5, otherwise UNPARSED) without changing
    // downstream consumers that reason about a Double.
    private const val CONFIDENCE_HIGH = 0.9
    private const val CONFIDENCE_MEDIUM = 0.65
    private const val CONFIDENCE_LOW = 0.3

    // English ↔ Korean kind label tables. Wire format (DB / Result.kind / merchant mapping
    // key) stays English so existing rows in MerchantMappingDBHandler / Entry.kind survive
    // unchanged. The Korean variants are used ONLY to talk to the model — small models
    // cope better when the schema and live notification share a language, so we display
    // shots and ask for responses in Korean and convert back at the parser boundary.
    private val KIND_EN_TO_KO = mapOf(
        "expense" to "지출",
        "income" to "수입",
        "transfer" to "이체"
    )
    private val KIND_KO_TO_EN = KIND_EN_TO_KO.entries.associate { (en, ko) -> ko to en }

    private fun kindToKorean(en: String): String = KIND_EN_TO_KO[en] ?: en

    /**
     * Pulls the first KRW-suffixed integer from a bank-notification body. Used as a
     * regex fallback by [BankNotificationReviewActivity.openManualEntry] when the AI
     * couldn't return a structured amount — the user shouldn't have to retype an amount
     * that's already sitting in the original text.
     *
     * Heuristic: take the FIRST match. Korean bank notifications conventionally lead
     * with the transaction amount, then state the account balance afterward (e.g.,
     * "결제 12,000원 ... 잔액 234,567원"). Picking the first occurrence usually
     * surfaces the transaction; the user can override on the form. Picking the largest
     * would systematically prefer balance over transaction.
     *
     * Pattern allows comma-grouped (12,000) or plain (12000) integers immediately
     * before "원", with optional whitespace between. Returns null if no match or the
     * parsed value isn't positive.
     */
    fun extractAmountFromText(text: String?): Double? {
        if (text.isNullOrBlank()) return null
        // Skip "...원" figures labelled as a running balance / cumulative total / credit
        // limit rather than the transaction amount. Hana card bodies end with
        // "누적이용금액 6,007,183원" and most bank bodies carry "잔액 ...원"; taking the first
        // raw "원" match would surface those instead of the real amount — which for card
        // apps lives in the title ("(결제) 19,900원"). Callers pass title + body so the
        // title's transaction amount is reached before the body's cumulative/balance line.
        for (m in AMOUNT_REGEX.findAll(text)) {
            if (precededByBalanceLabel(text, m.range.first)) continue
            val v = m.groupValues[1].replace(",", "").toDoubleOrNull()
            if (v != null && v > 0.0) return v
        }
        // Overseas-transaction notifications ("금액 KRW83,300") state the amount with a
        // leading "KRW" currency code instead of a trailing "원" — the pattern above never
        // matches those bodies, so this notification type silently fell through to no amount
        // at all. Fall back to a currency-code-prefixed match.
        KRW_PREFIXED_AMOUNT_REGEX.find(text)?.let { m ->
            val v = m.groupValues[1].replace(",", "").toDoubleOrNull()
            if (v != null && v > 0.0) return v
        }
        // Last resort: a line that is only "1,234 출금" / "1,234 입금" (BNK경남은행 layout, no
        // "원"). Line-anchored so times and account numbers elsewhere can't match.
        MARKER_LINE_AMOUNT_REGEX.find(text)?.let { m ->
            val v = m.groupValues[1].replace(",", "").toDoubleOrNull()
            if (v != null && v > 0.0) return v
        }
        return null
    }

    private val MARKER_LINE_AMOUNT_REGEX =
        Regex("""^\s*(\d{1,3}(?:,\d{3})+|\d+)\s*(?:출금|입금)\s*$""", RegexOption.MULTILINE)

    private val AMOUNT_REGEX = Regex("""(\d{1,3}(?:,\d{3})+|\d+)\s*원""")
    private val KRW_PREFIXED_AMOUNT_REGEX = Regex("""KRW\s*(\d{1,3}(?:,\d{3})+|\d+)""")

    // Labels marking a "원" figure as a balance / cumulative total / limit rather than the
    // transaction amount. Checked in the text immediately preceding the matched number.
    // "잔여" / "잔여한도" covers 일부 농협·우리은행 포맷("잔여한도 2,000,000원").
    // "누적이용" covers 하나카드 본문 꼬리 ("누적이용금액 6,007,183원") — the broader "누적"
    // already matches it, but the explicit entry documents the intent.
    private val BALANCE_LABEL_REGEX = Regex("누적|잔액|한도|이용가능|사용가능|가용|잔여|잔여한도|누적이용")
    // 15-char window instead of the previous 10: some bank bodies insert extra spaces between
    // the label and the number ("잔액  234,567원"), which could push the label outside the old window.
    private const val BALANCE_LABEL_LOOKBEHIND = 15

    private fun precededByBalanceLabel(haystack: String, numStart: Int): Boolean {
        val from = maxOf(0, numStart - BALANCE_LABEL_LOOKBEHIND)
        return BALANCE_LABEL_REGEX.containsMatchIn(haystack.substring(from, numStart))
    }

    // "...원"-suffixed pattern above doesn't cover currency-code-prefixed bodies that hana
    // card issues for overseas transactions — either the foreign-currency amount
    // ("USD 62.99") or the KRW-converted amount stated as "금액 KRW83,300" (no "원").
    // Used only by the prefilter to detect the presence of *any* monetary amount; the
    // regex group set is intentionally limited to the currency codes seen on this
    // device's bank notifications.
    private val FOREIGN_AMOUNT_REGEX = Regex("""(?:USD|JPY|EUR|CNY|GBP|KRW)\s*\d[\d,]*""")

    // Plain integer groups (with optional comma grouping). Used by the grounding
    // check to verify the AI's extracted amount actually appears somewhere in the
    // notification text — independent of currency suffix, since the model may
    // return either the KRW number or the foreign-currency number depending on
    // which one shows up in the body.
    private val NUMBER_GROUP_REGEX = Regex("""\d{1,3}(?:,\d{3})+|\d+""")

    // Phrases that have appeared in misfiring noise notifications on real device
    // dev-log captures. Containing any of these is treated as a strong signal that
    // the notification is marketing/news/UI rather than a transaction, even when
    // an amount-looking number is present elsewhere in the body (e.g. "환율통지"
    // bodies quote the FX rate as "1500원"). Extend cautiously: each entry here
    // permanently suppresses notifications containing it.
    private val NON_TX_PHRASES = listOf(
        "증시리뷰",
        "모닝브리핑",
        "채팅상담",
        "럭키볼",
        "환율통지",
        "기준환율 안내",
        "카드 청구서가 도착",
        "청구서를 지금 바로 확인",
        "이용대금명세서",
        "결제 금액 할인",
        "결제예정금액",
        "결제 예정 금액",
        "청구예정",
        // Transaction failure / rejection alerts — not real movements
        "결제 실패",
        "결제실패",
        "승인거절",
        "승인 거절",
        "한도초과",
        "잔액부족",
        "잔액이 부족",
        // Marketing / coupon pushes
        "쿠폰 받아요",
        "선착순 쿠폰",
        "쿠폰 오픈",
        // Legally-mandated ad label (정보통신망법) on Korean marketing push/SMS — e.g.
        // "(광고)원데이20 멀티비타민 미네랄 2,900원". Without this, a promo price tag plus
        // the word "적립식" (savings-style investing) matching the "적립" TX keyword let one
        // through as a fully-hallucinated fake expense in the dev log.
        "(광고)"
    )

    // "매출취소" used to sit in NON_TX_PHRASES, but real device captures showed it also
    // appears in genuine refund-deposit notifications ("입금 2,967원 하나매출취소 잔액
    // 2,587원") — those carry an explicit 입금/출금 marker and a grounded amount, so
    // they're real transactions, not the marketing-style "매출취소 안내" push the phrase
    // was meant to catch. Suppressed via [nonTransactionReason] only when no direction
    // marker accompanies it.
    private const val MAECHUL_CHWISO_PHRASE = "매출취소"

    /**
     * Cheap structural check applied before any AI call. Returns a short reason
     * string when the notification looks like marketing/news/UI rather than a
     * transaction, or null when the row should proceed to the AI cascade.
     *
     * Two signals:
     *   1. **No monetary amount anywhere.** Korean bank transaction notifications
     *      always include the amount as "...원" or as a currency-prefixed group
     *      like "JPY 1,800". Absent → not a transaction.
     *   2. **Known non-transaction phrases.** See [NON_TX_PHRASES].
     */
    internal fun nonTransactionReason(title: String, text: String): String? {
        val combined = prefilterForm("$title $text")
        if (!AMOUNT_REGEX.containsMatchIn(combined)
            && !FOREIGN_AMOUNT_REGEX.containsMatchIn(combined)
            && !MARKER_LINE_AMOUNT_REGEX.containsMatchIn(combined)
        ) {
            return "no monetary amount in body"
        }
        val phrase = NON_TX_PHRASES.firstOrNull { combined.contains(it) }
        if (phrase != null) return "matches non-transaction phrase \"$phrase\""
        if (combined.contains(MAECHUL_CHWISO_PHRASE) &&
            !OUTFLOW_MARKER_REGEX.containsMatchIn(combined) &&
            !INFLOW_MARKER_REGEX.containsMatchIn(combined)
        ) {
            return "matches non-transaction phrase \"$MAECHUL_CHWISO_PHRASE\" (no direction marker)"
        }
        // A real transaction always names the movement (입금/출금/결제/승인/이체/충전/취소…) or
        // shows an account→account arrow. Price/FX/news alerts carry a "...원" figure but none
        // of these and would otherwise reach extract + mapping and become a confident fake
        // transaction (e.g. "삼성전자 -5.05% 현재 291,750원" → fake 291,750 income).
        if (!TX_KEYWORD_REGEX.containsMatchIn(combined)) {
            return "no transaction keyword (입금/출금/결제/승인/이체…)"
        }
        return null
    }

    /**
     * Composes decomposed Hangul (NFC) and turns fullwidth digits / commas into ASCII, so a
     * notification that arrives as "１２,０００원" or in jamo isn't dropped for "no amount" /
     * "no keyword" (found by SyntheticNotificationCorpusTest). Deliberately not NFKC: that
     * would also rewrite ideographic spaces and other compatibility characters, changing
     * which phrases match for notifications that are classified correctly today. Already-NFC
     * ASCII text comes back unchanged.
     */
    private fun prefilterForm(s: String): String {
        val nfc = java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFC)
        if (nfc.none { it in '\uFF0C'..'\uFF19' }) return nfc
        return nfc.map { c ->
            when (c) {
                in '\uFF10'..'\uFF19' -> '0' + (c - '\uFF10')
                '\uFF0C' -> ','
                else -> c
            }
        }.joinToString("")
    }

    // Movement keywords that mark a notification as an actual transaction, built from the
    // bank/card formats on this device. The arrow covers transfer notifications phrased as
    // "입출금통장(4321) → 홍길동" with no explicit 입금/출금 word.
    private val TX_KEYWORD_REGEX = Regex(
        "입금|출금|결제|승인|이체|송금|환급|적립|충전|인출|환전|캐시백|취소|신용|일시불|할부|→|->"
    )

    // Explicit direction markers. Outflow is compatible with expense OR transfer; inflow with
    // income OR transfer — so [directionConflicts] only flags a hard contradiction
    // (outflow⇒income, inflow⇒expense), never the expense-vs-transfer ambiguity.
    internal val OUTFLOW_MARKER_REGEX = Regex("출금|결제|승인|인출")
    internal val INFLOW_MARKER_REGEX = Regex("입금|환급|적립|캐시백|환불")

    /** A payment reversal: card cancellation, easy-pay "결제 … 취소", refund notices. */
    internal val CANCEL_REGEX = Regex("취소|환불")

    // Words that contain a direction marker without stating a direction. "입출금" (as in
    // "입출금통장", "우리WON뱅킹 입출금알림") contains "출금", so a 입금 notification from a
    // 입출금통장 read as BOTH inflow and outflow — which broke paired-transfer detection and
    // flipped left/right on account-direct matches. "세입금" (서울시세입금) contains "입금".
    private val DIRECTION_NOISE = listOf("입출금" to "", "세입금" to "세금")

    /** [text] with direction-neutral words masked out. Every direction check goes through this. */
    internal fun directionText(text: String): String {
        var out = text
        for ((from, to) in DIRECTION_NOISE) out = out.replace(from, to)
        return out
    }

    internal fun isOutflow(text: String): Boolean = OUTFLOW_MARKER_REGEX.containsMatchIn(directionText(text))
    internal fun isInflow(text: String): Boolean = INFLOW_MARKER_REGEX.containsMatchIn(directionText(text))

    /**
     * Card purchase or card cancellation notification (title "(결제)…/…승인", body
     * "신용/체크/일시불"). These are merchant transactions, never one leg of a transfer.
     */
    internal fun isCardTransaction(title: String, text: String): Boolean =
        (title.contains("결제") || title.contains("승인") ||
            text.contains("신용") || text.contains("체크") || text.contains("일시불")) &&
            !"$title $text".contains("이체")

    /**
     * Card payment cancellation ("(결제취소) -22,000원", "승인취소"). Booked as the reverse of
     * the original purchase, never as another expense.
     */
    internal fun isCardCancellation(title: String, text: String): Boolean =
        isCardTransaction(title, text) && "$title $text".contains("취소")

    /**
     * Any payment reversal, card or not ("쿠팡에서 결제한 12,000원이 취소되었습니다",
     * "환불 완료 12,000원"). Such a row is never booked as another expense and never
     * auto-confirmed; see [applyCancellation].
     */
    internal fun isCancellation(title: String, text: String): Boolean =
        CANCEL_REGEX.containsMatchIn("$title $text")

    // Easy-pay apps re-announce a purchase that the card company also notifies about
    // ("…에서 4,000원 결제되었습니다. (결제 수단: 카드 간편결제)").
    private val EASY_PAY_LABEL_REGEX =
        Regex("네이버페이|카카오페이|토스페이|페이코|PAYCO|삼성페이|스마일페이|SSG페이|쿠팡페이|L\\.pay", RegexOption.IGNORE_CASE)

    internal fun isEasyPayNotification(item: LocalReviewQueue.ReviewItem): Boolean =
        item.text.contains("간편결제") || EASY_PAY_LABEL_REGEX.containsMatchIn(item.appLabel)

    /** Entry title used for a transfer between the user's own accounts. */
    const val TRANSFER_MERCHANT = "계좌이체"

    private const val PAIR_WINDOW_MS = 10 * 60 * 1000L
    private const val PAIR_AMOUNT_TOLERANCE = 0.01

    private fun amountOf(item: LocalReviewQueue.ReviewItem): Double? =
        extractAmountFromText("${item.title}\n${item.text}")

    // Pairing direction: a notification that says the movement with a verb ("송금했어요",
    // "받았어요") has a direction too, so two same-amount 송금 alerts are never one transfer.
    // A pay-money top-up ("50,000원 충전") is the receiving leg of a bank withdrawal. An
    // explicit 입금/출금 marker wins over a verb ("[입금] … 송금인 홍길동" is a deposit).
    internal fun isOutflowOrSent(text: String): Boolean =
        isOutflow(text) || (!isInflow(text) && !TOPUP_REGEX.containsMatchIn(text) && RuleBasedExtractor.verbKind(text) == "expense")
    internal fun isInflowOrReceived(text: String): Boolean =
        isInflow(text) || (!isOutflow(text) && (TOPUP_REGEX.containsMatchIn(text) || RuleBasedExtractor.verbKind(text) == "income"))
    private val TOPUP_REGEX = Regex("충전")

    private fun sameAmount(a: Double, b: Double): Boolean =
        max(a, b) > 0.0 && abs(a - b) <= max(a, b) * PAIR_AMOUNT_TOLERANCE

    /**
     * The other leg of a transfer between the user's own accounts: a notification in [queue]
     * within 10 minutes, with the same amount (±1%) and the opposite direction (or both
     * without a direction marker). Card and easy-pay notifications never pair. Nearest in
     * time wins. Shared by the classifier and the review screen so both agree on pairs.
     */
    fun findTransferPartner(
        item: LocalReviewQueue.ReviewItem,
        queue: List<LocalReviewQueue.ReviewItem>,
        itemAmount: Double? = null
    ): LocalReviewQueue.ReviewItem? {
        if (isCardTransaction(item.title, item.text) || isEasyPayNotification(item)) return null
        val amt = itemAmount ?: amountOf(item) ?: return null
        val itemText = "${item.title} ${item.text}"
        val itemOut = isOutflowOrSent(itemText)
        val itemIn = isInflowOrReceived(itemText)
        return queue.asSequence()
            .filter { it.id != item.id }
            .filter { abs(it.time - item.time) <= PAIR_WINDOW_MS }
            .filter { !isCardTransaction(it.title, it.text) && !isEasyPayNotification(it) }
            .filter { other ->
                val otherText = "${other.title} ${other.text}"
                val otherOut = isOutflowOrSent(otherText)
                val otherIn = isInflowOrReceived(otherText)
                (itemOut && !itemIn && otherIn && !otherOut) ||
                    (itemIn && !itemOut && otherOut && !otherIn) ||
                    (!itemOut && !itemIn && !otherOut && !otherIn)
            }
            .filter { other -> amountOf(other)?.let { sameAmount(it, amt) } == true }
            .minByOrNull { abs(it.time - item.time) }
    }

    /**
     * For an easy-pay notification, the card company's notification of the same purchase
     * (same amount, within 10 minutes, from another app). Non-null means confirming [item]
     * would book the purchase twice.
     */
    fun findCardDuplicate(
        item: LocalReviewQueue.ReviewItem,
        queue: List<LocalReviewQueue.ReviewItem>
    ): LocalReviewQueue.ReviewItem? {
        if (!isEasyPayNotification(item)) return null
        val amt = amountOf(item) ?: return null
        return queue.firstOrNull { other ->
            other.id != item.id &&
                other.packageName != item.packageName &&
                abs(other.time - item.time) <= PAIR_WINDOW_MS &&
                isCardTransaction(other.title, other.text) &&
                !isCardCancellation(other.title, other.text) &&
                amountOf(other)?.let { sameAmount(it, amt) } == true
        }
    }

    // ---- Merchant names that must never key a learned mapping or extraction shot ----------
    // Seen in the device's mapping DB: the bank/app name ("mg새마을금고" → 용돈, so every MG
    // withdrawal auto-confirmed as 용돈), account names ("입출금통장", "모임통장"), the
    // fallback label "계좌이체", and parse debris ("11.19", "신일 / 신용", masked numbers).
    private val GENERIC_MERCHANTS = setOf(
        "계좌이체", "이체", "입금", "출금", "결제", "송금", "입출금", "자동이체", "타행이체", "통장"
    )
    // A bare institution name: short prefix + institution suffix ("mg새마을금고", "우리won뱅킹",
    // "현대카드", "네이버페이"). Longer or multi-word names ("저축보험 새마을금고",
    // "하나카드납입_새마을금고") are user-chosen descriptions and stay learnable.
    private val BANK_NAME_REGEX =
        Regex("^[a-z가-힣]{0,6}(은행|뱅크|뱅킹|금고|카드|증권|페이)$")
    private val LONG_DIGIT_RUN_REGEX = Regex("\\d{6,}")
    private val LETTER_REGEX = Regex("[a-zA-Z가-힣]")

    /** Normalized comparison form: NFKC, lowercase, no whitespace. */
    private fun merchantKey(s: String): String =
        MerchantMappingDBHandler.normalize(s).replace(" ", "")

    /**
     * True when [merchant] names a bank/card/account or is parse debris rather than a real
     * counterparty. Context-free rules only — safe to run over stored rows.
     */
    fun isUnlearnableMerchant(merchant: String?): Boolean {
        if (merchant.isNullOrBlank()) return true
        val key = merchantKey(merchant)
        if (key.isBlank() || !LETTER_REGEX.containsMatchIn(key)) return true
        if (key.contains('*') || key.contains('/')) return true
        if (LONG_DIGIT_RUN_REGEX.containsMatchIn(key)) return true
        if (key in GENERIC_MERCHANTS || key.endsWith("통장")) return true
        val multiWord = MerchantMappingDBHandler.normalize(merchant).contains(' ')
        return !multiWord && BANK_NAME_REGEX.matches(key)
    }

    /**
     * [isUnlearnableMerchant] plus context: the notifying app's own label, or one of the
     * user's own asset/liability account titles (or their bank tokens).
     */
    fun isUnlearnableMerchant(
        merchant: String?,
        appLabel: String?,
        accounts: Collection<Account>
    ): Boolean {
        if (isUnlearnableMerchant(merchant)) return true
        val key = merchantKey(merchant!!)
        if (!appLabel.isNullOrBlank() && key == merchantKey(appLabel)) return true
        return accounts.any { acc ->
            (acc.what == "assets" || acc.what == "liabilities") &&
                (key == merchantKey(acc.title) ||
                    accountBankTokens(acc.title).any { key == merchantKey(it) })
        }
    }

    private val COUNTERPARTY_DROP_REGEX = Regex(
        "\\[[^]]*]" +                                   // [입금] / [출금]
            "|잔액\\s*[\\d,.]+\\s*원?" +                    // balance
            "|[\\d,]+\\s*원" +                              // amounts
            "|\\d{1,2}/\\d{1,2}(\\s+\\d{1,2}:\\d{2}(:\\d{2})?)?" + // 12/20 09:54(:18)
            "|\\S*\\d[\\d*\\-]*\\*[\\d*\\-]*\\S*" +          // masked account numbers
            "|\\d{2,}-[\\d\\-]+"                            // plain account numbers
    )

    /**
     * Best-effort counterparty from a bank body that carries no merchant field, e.g. MG
     * "[출금] 446,000원 1234-56-78****-9 잔액 7,536,063원 11/24 20:23 홍길동" → "홍길동".
     * Returns the last remaining token that has letters and isn't itself unlearnable.
     */
    internal fun counterpartyFromBody(text: String): String? {
        val cleaned = java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFKC)
            .replace(COUNTERPARTY_DROP_REGEX, " ")
        return cleaned.split(Regex("\\s+"))
            .map { it.trim('-', '－', ',', '.', '|') }
            .filter { it.isNotBlank() && LETTER_REGEX.containsMatchIn(it) }
            .filterNot { it == "계좌" || it.endsWith("계좌") || isUnlearnableMerchant(it) || RuleBasedExtractor.isStopWord(it) }
            .lastOrNull()
    }

    /**
     * True when the extracted [kind] hard-contradicts an explicit direction marker in the
     * notification: an outflow ("[출금]"/결제/승인) extracted as 수입, or an inflow ("[입금]")
     * extracted as 지출. False for transfer (valid either way) and when both or neither marker
     * is present. Callers use this to refuse a confidence-1.0 mapping short-circuit and to keep
     * a direction-flipped row out of READY — the user's own ledger treats 출금 as expense or
     * transfer (never income), so an 출금→income extraction is always wrong.
     */
    @VisibleForTesting
    internal fun directionConflicts(title: String, text: String, kind: String): Boolean {
        val combined = "$title $text"
        val isCancel = CANCEL_REGEX.containsMatchIn(combined)
        val isExplicitCardPayment = !isCancel && (title.contains("결제") || title.contains("승인") || text.contains("신용(일시불"))
        if (isExplicitCardPayment && kind == "income") return true

        val outflow = isOutflow(combined)
        val inflow = isInflow(combined)
        return when (kind) {
            "income" -> outflow && !inflow
            "expense" -> inflow && !outflow
            else -> false
        }
    }

    /**
     * Returns [kind] unchanged unless it [directionConflicts] with an explicit marker in the
     * notification, in which case the marker wins — e.g. a 카드 "…승인" charge the model
     * mislabels "수입" is corrected to "expense" (신한카드 승인 alerts flip this way in
     * roughly a third of real dev-log captures). Used once in [doClassify] so every downstream
     * suggestion (account-direct, AI similarity, the manual-review pre-fill) sees the
     * corrected kind instead of only blocking the mapping auto-confirm.
     */
    @VisibleForTesting
    internal fun correctedKind(title: String, text: String, kind: String): String {
        if (!directionConflicts(title, text, kind)) return kind
        val combined = "$title $text"
        val isCancel = CANCEL_REGEX.containsMatchIn(combined)
        val isExplicitCardPayment = !isCancel && (title.contains("결제") || title.contains("승인") || text.contains("신용(일시불"))
        if (isExplicitCardPayment) return "expense"

        return if (isOutflow(combined)) "expense" else "income"
    }

    // --- Inter-account transfer detection (방안 D) --------------------------------------
    // Korean bank notifications name the *notifying* account by a number fragment that also
    // shows up in the user's Whooing account title (새마을금고**1234**, 우리은행주**012**,
    // 하나카드_하나**7*6***). When the counterparty is ANOTHER own account — named by its bank
    // token ("하나카드", "우리은행") or its own number in the body — the row is a transfer
    // between the user's accounts, not an expense/income. Surfaced as a suggestion only
    // (State.AMBIGUOUS): the left/right convention below is a best guess the user confirms on
    // the prefilled manual form, so a swap is harmless. Name-only counterparties ("홍길동")
    // don't resolve and fall through to the existing cascade unchanged.

    private val DIGIT_RUN_REGEX = Regex("""\d+""")
    private val MASKED_CARD_REGEX = Regex("""\d\*\d\*""")
    private val LEADING_HANGUL_REGEX = Regex("""^[가-힣]+""")
    // Task 2: 알림 본문에서 2자 이상 한글 단어 추출 — 계좌명 역방향 매칭에 사용 (수협, 농협 등 2자 금융사 포함)
    private val HANGUL_WORD_REGEX = Regex("""[가-힣]{2,}""")
    // 2자 단어 완화 시 오탐을 방지하기 위한 일반 금융/상태 단어 제외 목록
    private val COMMON_NON_BANK_WORDS = setOf(
        "입금", "출금", "결제", "승인", "이체", "송금", "잔액", "누적", "한도",
        "통장", "계좌", "신용", "체크", "일시", "할부", "취소", "환급", "적립"
    )

    // 이슈 1: AI merchant가 null일 때 알림 원문에서 직접 추출하는 금융 용어 목록.
    // 우선순위 순서로 나열 — 가장 구체적인 용어를 먼저 검사한다.
    private val BANKING_TERM_FALLBACK = listOf(
        "결산이자", "이자수입", "이자", "배당금", "배당",
        "캐시백", "적립금", "포인트적립", "환급금", "환급",
        "수수료환급", "수수료", "보험료", "월급", "급여",
        "용돈", "생활비", "퇴직금", "상여금", "성과급"
    )

    private fun accountNumberFragments(title: String): List<String> {
        val out = ArrayList<String>()
        DIGIT_RUN_REGEX.findAll(title).forEach { if (it.value.length >= 3) out.add(it.value) }
        MASKED_CARD_REGEX.findAll(title).forEach { out.add(it.value) }
        return out
    }

    // A 4+ digit / masked fragment matches anywhere; a 3-digit fragment must sit in an
    // account-number context (next to '-' or '*') so it doesn't collide with an amount.
    // A 3-digit fragment may also lead a masked account number: SC제일은행 bodies show
    // "567890**12계좌" for the account the user titled "SC은행567".
    private val MASKED_NUMBER_TAIL_REGEX = Regex("""^\d*\*""")

    private fun numberFragmentAppears(text: String, frag: String): Boolean {
        var idx = text.indexOf(frag)
        while (idx >= 0) {
            val left = if (idx > 0) text[idx - 1] else ' '
            val right = if (idx + frag.length < text.length) text[idx + frag.length] else ' '
            val leadsMaskedNumber = !left.isDigit() &&
                MASKED_NUMBER_TAIL_REGEX.containsMatchIn(text.substring(idx + frag.length))
            if (frag.length >= 4 || frag.contains('*') || leadsMaskedNumber ||
                left == '-' || left == '*' || right == '-' || right == '*') return true
            idx = text.indexOf(frag, idx + 1)
        }
        return false
    }

    // 계좌명 토큰 생성 시 제외할 일반 금융/계좌 분류 단어 목록 ("적금", "예금" 등이 뱅크 토큰으로 추출되어 "누적금액" 등과 오매칭 방지)
    private val GENERIC_ACCOUNT_WORDS = setOf(
        "적금", "예금", "청약", "대출", "보험", "통장", "자산", "부채", "계좌",
        "신용", "체크", "카드", "저축", "머니", "페이", "포인트", "누적", "잔액", "비상금"
    )
    private val BALANCE_MASK_REGEX = Regex("""(?:누적이용금액|누적금액|누적이용|누적|잔액|잔여한도|이용한도|사용가능액|가용한도)\s*[\d,]*\s*원?""")

    // Leading-Hangul bank tokens of a title, used to spot the account named as a transfer
    // counterparty. "하나카드_하나7*8*" → ["하나카드"]. This user suffixes bank accounts with
    // "주" before the number ("우리은행주012", "하나은행주890"), which the notification body
    // doesn't carry, so we also emit the 주-stripped form ("우리은행", "하나은행").
    internal fun accountBankTokens(title: String): List<String> {
        val lead = LEADING_HANGUL_REGEX.find(title)?.value ?: return emptyList()
        val out = ArrayList<String>()
        // 2자 이상 허용: "수협", "농협", "축협", "신협", "토스" 등 2글자 금융사 이름 지원 (일반 단어 제외)
        if (lead.length >= 2 && lead !in GENERIC_ACCOUNT_WORDS) out.add(lead)
        val stripped = lead.removeSuffix("주")
        if (stripped.length >= 2 && stripped != lead && stripped !in GENERIC_ACCOUNT_WORDS) out.add(stripped)
        return out
    }

    // 하나은행 prints the pre-migration number after the current one: "890-******-02468(구)567***98765".
    // The old number belongs to no live account and its "567" collided with "SC은행567".
    private val OLD_ACCOUNT_NUMBER_REGEX = Regex("""\(구\)\s*[\d*\-]+""")

    internal fun withoutOldAccountNumbers(text: String): String =
        text.replace(OLD_ACCOUNT_NUMBER_REGEX, " ")

    private fun firstNumberMatchIndex(text: String, acc: Account): Int =
        accountNumberFragments(acc.title)
            .filter { numberFragmentAppears(text, it) }
            .minOfOrNull { text.indexOf(it) } ?: -1

    /**
     * Several accounts can match by number fragment (a 3-digit "567" next to a mask, a
     * "890-"). Prefer the account of the bank that sent the notification, then the number
     * printed first — instead of whichever comes first in the account list.
     */
    private fun resolveAccountByNumber(rawText: String, pool: List<Account>, appLabel: String? = null): Account? {
        val text = withoutOldAccountNumbers(rawText)
        val hits = pool.mapNotNull { acc ->
            firstNumberMatchIndex(text, acc).takeIf { it >= 0 }?.let { acc to it }
        }
        if (hits.size <= 1) return hits.firstOrNull()?.first
        val label = appLabel.orEmpty()
        return hits.sortedWith(
            compareByDescending<Pair<Account, Int>> { (acc, _) ->
                label.isNotEmpty() && accountBankTokens(acc.title).any { label.contains(it) || it.contains(label) }
            }.thenBy { it.second }
        ).first().first
    }

    /**
     * Task 2: 알림 텍스트에서 한글 단어(2자+)를 추출해 계좌 제목의 뱅크 토큰과 교차 매칭.
     * 계좌 번호가 알림에 명시되지 않아도 "수협카드 승인", "카카오뱅크 입금" 등의 표현으로
     * 계좌를 특정할 수 있도록 하는 3차 폴백이다.
     * 오탐 방지를 위해 계좌 토큰이 텍스트에 포함되는 방향(단방향)만 허용한다.
     */
    private fun resolveAccountByHangulToken(text: String, pool: List<Account>): Account? {
        val textWords = hangulWords(text)
        if (textWords.isEmpty()) return null
        return pool.firstOrNull { acc ->
            val tokens = accountBankTokens(acc.title)
            tokens.isNotEmpty() && textWords.any { word -> tokens.any { tok -> word.contains(tok) } }
        }
    }

    /** The 2+ letter Hangul words of [text] that can name a bank (generic words dropped). */
    private fun hangulWords(text: String): List<String> =
        HANGUL_WORD_REGEX.findAll(text).map { it.value }
            .filterNot { it in COMMON_NON_BANK_WORDS || it in GENERIC_ACCOUNT_WORDS }
            .toList()

    /**
     * 알림(제목 및 본문)에서 번호 또는 한글 토큰을 통해 등록된 자산/부채 계좌를 조회한다.
     */
    fun resolveAccount(
        item: LocalReviewQueue.ReviewItem,
        accounts: Collection<Account>
    ): Account? {
        val pool = accounts.filter { it.what == "assets" || it.what == "liabilities" }
        if (pool.isEmpty()) return null
        val textWithoutBalance = "${item.title} ${item.text}".replace(BALANCE_MASK_REGEX, " ")
        return resolveAccountByNumber(item.text, pool, item.appLabel)
            ?: resolveAccountByNumber(item.title, pool, item.appLabel)
            ?: resolveAccountByHangulToken(textWithoutBalance, pool)
    }

    /**
     * Detect a transfer between two of the user's own asset/liability accounts. Returns a
     * suggestion-only [Result] (State.AMBIGUOUS, never READY) or null to fall through to the AI
     * similarity step. Fires only when the notifying account resolves by number AND a DIFFERENT
     * own account is named (by bank token or a second account number) — the high-precision
     * subset.
     */
    @VisibleForTesting
    internal fun detectTransfer(
        item: LocalReviewQueue.ReviewItem,
        extracted: ExtractedFields,
        accounts: Collection<Account>,
        stages: MutableList<AiClassificationLog.Stage>
    ): Result? {
        val pool = accounts.filter { it.what == "assets" || it.what == "liabilities" }
        if (pool.size < 2) return null

        val combinedText = "${item.title} ${item.text}"
        val isCancel = combinedText.contains("취소")
        val isExplicitCardPayment = !isCancel && (
            item.title.contains("결제") || item.title.contains("승인") ||
            item.text.contains("신용") || item.text.contains("체크") || item.text.contains("일시불")
        )
        // 명시적 카드 가맹점 결제는 가맹점 지출 거래이므로 계좌 간 이체 탐지 대상에서 제외한다.
        if (isExplicitCardPayment && !combinedText.contains("이체")) {
            return null
        }

        // Task 2: 계좌 매칭 개선 — 본문 → 제목 → 한글 토큰 순으로 폴백
        val source = resolveAccount(item, pool) ?: return null

        // 누적금액, 잔액 등의 문구를 마스킹하여 "누적금액" 속 "적금" 등이 뱅크 토큰과 오매칭되는 것을 방지
        val rawCombined = "$combinedText ${extracted.merchant.orEmpty()}"
        val combined = rawCombined.replace(BALANCE_MASK_REGEX, " ")

        // The notifying bank's name is in every one of its alerts, so it says nothing about
        // a sibling account at the same bank ("우리은행 적금" for a 우리은행 withdrawal): only a
        // bank token the source account doesn't share counts here. A sibling can still be
        // named by its number fragment or its full title below.
        val sourceTokens = accountBankTokens(source.title)
        // "우리은행" is the source's bank whether the source is "우리은행주012" or "우리은행적금".
        fun ownBank(token: String) = sourceTokens.any { it.contains(token) || token.contains(it) }
        val counterparty = pool.firstOrNull { acc ->
            acc.id != source.id && accountBankTokens(acc.title).any { !ownBank(it) && combined.contains(it) }
        } ?: pool.firstOrNull { acc ->
            acc.id != source.id && accountNumberFragments(acc.title).any { numberFragmentAppears(withoutOldAccountNumbers(item.text), it) }
        } ?: run {
            // Task 2: 상대 계좌도 한글 토큰으로 폴백 — only on tokens that are not the source's bank
            val words = hangulWords(combined)
            pool.firstOrNull { acc ->
                acc.id != source.id && accountBankTokens(acc.title).any { tok ->
                    !ownBank(tok) && words.any { it.contains(tok) }
                }
            }
        } ?: return null

        val markerSrc = "${item.title} ${item.text}"
        val outflow = isOutflow(markerSrc)
        val inflow = isInflow(markerSrc)
        // Outflow: money leaves the source → counterparty on the left (차변), source on the
        // right (대변). Inflow: the reverse. Default to the outflow shape when ambiguous.
        val (left, right) = if (inflow && !outflow) source to counterparty else counterparty to source

        stages.add(
            AiClassificationLog.Stage(
                "transfer_detect",
                "source=${source.title} counterparty=${counterparty.title} merchant=\"${extracted.merchant}\"",
                "TRANSFER between own accounts resolved -> AMBIGUOUS"
            )
        )
        return Result(
            state = State.AMBIGUOUS,
            kind = "transfer",
            merchant = extracted.merchant ?: "계좌이체",
            amount = extracted.amount,
            leftAccountId = left.id,
            leftAccountTitle = left.title,
            rightAccountId = right.id,
            rightAccountTitle = right.title,
            source = Source.TRANSFER,
            confidence = THRESHOLD_AMBIGUOUS
        )
    }

    // --- Task 3a: Cross-queue paired transfer detection --------------------------------
    // 동일 큐 내 ±10분 / ±1% 금액의 알림 쌍을 이체로 추정한다.
    // 계좌 번호·토큰으로 두 계좌를 특정할 수 있으면 계좌 쌍도 제안하고, 그렇지 않으면
    // kind="transfer" AMBIGUOUS만 설정해 사용자가 수동 입력으로 완료하도록 유도한다.

    /**
     * Runs before the mapping lookup: a learned mapping keyed on a bank name or the user's
     * own name ("MG새마을금고" → 용돈, "홍길동" → 기타수입) used to short-circuit to READY and
     * hide that the notification is one leg of a transfer. Always AMBIGUOUS — the review
     * screen books the pair once via [이체 합치기]; confirming each leg would book it twice.
     */
    @VisibleForTesting
    internal fun detectPairedTransfer(
        item: LocalReviewQueue.ReviewItem,
        queue: List<LocalReviewQueue.ReviewItem>,
        extracted: ExtractedFields,
        accounts: Collection<Account>,
        stages: MutableList<AiClassificationLog.Stage>
    ): Result? {
        val partner = findTransferPartner(item, queue, amountOf(item) ?: extracted.amount) ?: return null
        val itemText = "${item.title} ${item.text}"
        val itemOutflow = isOutflowOrSent(itemText)
        val itemInflow = isInflowOrReceived(itemText)

        val pool = accounts.filter { it.what == "assets" || it.what == "liabilities" }
        // 계좌 특정 시도: 양쪽 모두 resolve 되면 계좌 쌍까지 제안
        val srcAcc = if (pool.size >= 2) resolveAccount(item, pool) else null
        val dstAcc = if (pool.size >= 2 && srcAcc != null) resolveAccount(partner, pool.filter { it.id != srcAcc.id }) else null

        stages.add(
            AiClassificationLog.Stage(
                "paired_transfer",
                "item.time=${item.time} partner.id=${partner.id} partner.time=${partner.time}",
                "PAIRED — same amount(±1%) within 10 min; src=${srcAcc?.title} dst=${dstAcc?.title}"
            )
        )

        return if (srcAcc != null && dstAcc != null) {
            // Whooing 규칙: 입금 받는 계좌 = left (차변 자산 증가), 입금 한 계좌 = right (대변 자산 감소)
            val (left, right) = if (itemInflow && !itemOutflow) srcAcc to dstAcc else dstAcc to srcAcc
            Result(
                state = State.AMBIGUOUS,
                kind = "transfer",
                merchant = TRANSFER_MERCHANT,
                amount = extracted.amount,
                leftAccountId = left.id,
                leftAccountTitle = left.title,
                rightAccountId = right.id,
                rightAccountTitle = right.title,
                source = Source.TRANSFER,
                confidence = 1.0
            )
        } else {
            // 계좌 특정 불가 — kind만 transfer로 설정해 수동 입력 폼을 유도
            Result(
                state = State.AMBIGUOUS,
                kind = "transfer",
                merchant = TRANSFER_MERCHANT,
                amount = extracted.amount,
                source = Source.TRANSFER,
                confidence = THRESHOLD_AMBIGUOUS
            )
        }
    }

    // --- Step 2.7 (Issue 5): Account/card name and number direct matching ---------------
    // detectTransfer/detectPairedTransfer가 실패한 후 AI 유사도 이전에 실행된다.
    // 알림 텍스트에서 등록 계좌/카드의 이름 토큰이나 번호 접미사가 발견되면 AMBIGUOUS
    // 결과를 반환해 AI 유사도가 잘못된 계좌를 고르는 상황을 방지한다.
    // 1-account case: 명시된 계좌를 LEFT에 배치하고 반대 쪽은 사용자 확인에 맡긴다.
    // 2-account case: detectTransfer와 동일한 출/입금 방향 로직으로 양쪽을 배치한다.

    @VisibleForTesting
    internal fun detectByAccountDirect(
        item: LocalReviewQueue.ReviewItem,
        extracted: ExtractedFields,
        accounts: Collection<Account>,
        stages: MutableList<AiClassificationLog.Stage>
    ): Result? {
        val pool = accounts.filter { it.what == "assets" || it.what == "liabilities" }
        if (pool.isEmpty()) return null

        val haystack = withoutOldAccountNumbers("${item.title} ${item.text}")

        fun scoreAccount(acc: Account): Double {
            if (haystack.contains(acc.title)) return 1.0
            val tokens = accountBankTokens(acc.title)
            if (tokens.isNotEmpty() && tokens.any { haystack.contains(it) }) return 0.85
            val frags = accountNumberFragments(acc.title)
            if (frags.isNotEmpty() && frags.any { numberFragmentAppears(haystack, it) }) return 0.8
            return 0.0
        }

        data class Hit(val acc: Account, val score: Double)

        val hits = pool.map { Hit(it, scoreAccount(it)) }
            .filter { it.score >= 0.8 }
            .sortedByDescending { it.score }

        if (hits.isEmpty()) {
            stages.add(AiClassificationLog.Stage(
                "account_direct", "name+number scan (pool=${pool.size})", "no match"
            ))
            return null
        }

        val outflow = isOutflow(haystack)
        val inflow = isInflow(haystack)
        if (!outflow && !inflow) {
            stages.add(AiClassificationLog.Stage(
                "account_direct",
                "match: ${hits.first().acc.title} (${hits.first().score})",
                "no direction marker — skip"
            ))
            return null
        }

        val hitAccounts = hits.map { it.acc }
        val left: Account?
        val right: Account?
        if (hits.size >= 2) {
            // 두 계좌 모두 매칭 — detectTransfer와 동일 방향 로직 적용.
            // 번호로 매칭된 계좌 = 알림을 보낸 은행 자체 계좌(source), 나머지 = 상대방.
            val src = resolveAccountByNumber(haystack, hitAccounts, item.appLabel) ?: hits.first().acc
            val cp = hitAccounts.firstOrNull { it.id != src.id }
            if (inflow && !outflow) { left = src; right = cp } else { left = cp; right = src }
        } else {
            // 계좌 한 개만 매칭 — 지출/수입 방향에 따라 좌우를 정한다. Whooing 복식부기 규칙상
            // 지출은 l_account="expenses"/r_account="assets|liabilities", 수입은 그 반대이므로
            // 매칭된 계좌(자산/부채)는 지출일 때 오른쪽(대변), 수입일 때 왼쪽(차변)에 와야 한다.
            // 반대편(카테고리 또는 출처 계좌)은 사용자가 확인 시 입력한다.
            val acc = hits.first().acc
            if (inflow && !outflow) {
                left = acc
                right = null
            } else {
                left = null
                right = acc
            }
        }

        stages.add(AiClassificationLog.Stage(
            "account_direct",
            "matches: ${hits.joinToString { "${it.acc.title}(${it.score})" }}",
            "AMBIGUOUS left=${left?.title ?: "?"} right=${right?.title ?: "?"}"
        ))

        return Result(
            state = State.AMBIGUOUS,
            kind = extracted.kind,
            merchant = extracted.merchant,
            amount = extracted.amount,
            leftAccountId = left?.id,
            leftAccountTitle = left?.title,
            rightAccountId = right?.id,
            rightAccountTitle = right?.title,
            source = Source.ACCOUNT_DIRECT,
            confidence = hits.first().score
        )
    }

    // --- Step 2.7b: text-based category inference (Task: "?" 카테고리 제거) --------------
    // detectByAccountDirect가 계좌(은행/카드) 쪽만 특정하고 카테고리(지출/수입 계정) 쪽을
    // 못 채웠을 때, findSimilarityMatch(과거 거래 유사도)까지 실패하면 이전에는 그대로
    // "?"로 남겼다. 아래 두 폴백은 과거 거래 이력 없이 알림 문구 자체에서 카테고리를
    // 추론한다: 먼저 저렴한 키워드 사전으로 시도하고, 그마저 실패하면 사용자의 카테고리
    // 계정 목록을 후보로 준 AI 호출로 한 번 더 시도한다.

    /** 카테고리 폴백에서 AI 추측을 받아들이는 최소 신뢰도. 결과는 항상 AMBIGUOUS로 남아
     *  사용자가 검토하므로, high뿐 아니라 medium도 "?"보다는 유용하다. */
    private const val CATEGORY_FILL_MIN_CONFIDENCE = CONFIDENCE_MEDIUM

    // 알림 본문에 흔히 등장하는 가맹점/서비스 키워드 → 사용자의 카테고리 계정 제목에서
    // 찾아볼 검색어 목록. 사용자가 계정 이름을 자유롭게 짓기 때문에 정확한 카테고리
    // 이름을 알 수 없다 — 검색어가 계정 제목에 부분일치하면 그 계정을 채택한다.
    // 우선순위 순서로 나열: 더 구체적인 패턴을 먼저 검사한다.
    private val CATEGORY_KEYWORD_MAP: List<Pair<Regex, List<String>>> = listOf(
        Regex("GS25|(?<![A-Za-z])CU(?![A-Za-z])|세븐일레븐|이마트24|미니스톱|편의점") to listOf("편의점", "생활"),
        Regex("스타벅스|이디야|투썸|커피|카페") to listOf("카페", "커피"),
        Regex("배달의민족|요기요|쿠팡이츠|배달") to listOf("배달", "외식", "식비"),
        Regex("이마트|홈플러스|롯데마트|코스트코|(?<!스)마트") to listOf("마트", "장보기", "생활"),
        Regex("주유소|GS칼텍스|SK에너지|오일뱅크|현대오일") to listOf("주유", "차량", "교통"),
        Regex("지하철|버스|택시|카카오\\s?T|티머니") to listOf("교통"),
        Regex("넷플릭스|유튜브\\s?프리미엄|왓챠|디즈니\\+|멜론|스포티파이") to listOf("구독"),
        Regex("병원|의원|약국|한의원") to listOf("의료", "병원", "약국"),
        Regex("한국전력|전기요금|도시가스|수도요금|가스요금|관리비") to listOf("공과금", "관리비", "주거"),
        // "KT" alone would also hit KTX, "CU" would hit CUP; both need letter boundaries.
        Regex("(?<![A-Za-z])KT(?![A-Za-z])|SKT|LG\\s?U\\+|통신비|알뜰폰") to listOf("통신"),
        Regex("보험료|보험") to listOf("보험")
    )

    private fun categoryPool(kind: String, accounts: Collection<Account>): List<Account> {
        val wanted = if (kind == "income") "income" else "expenses"
        return accounts.filter { it.what == wanted }
    }

    @VisibleForTesting
    internal fun inferCategoryByKeyword(
        haystack: String,
        kind: String,
        accounts: Collection<Account>
    ): Account? {
        val pool = categoryPool(kind, accounts)
        if (pool.isEmpty()) return null
        for ((pattern, keywords) in CATEGORY_KEYWORD_MAP) {
            if (!pattern.containsMatchIn(haystack)) continue
            val hit = pool.firstOrNull { acc -> keywords.any { acc.title.contains(it) } }
            if (hit != null) return hit
        }
        return null
    }

    /**
     * Ask Gemini Nano to pick the best-fit category account directly from the user's own
     * expense/income account list — no past-entry similarity required, so this also covers a
     * brand-new merchant with zero transaction history. Result is a suggestion only (caller
     * keeps the row AMBIGUOUS); confidence below [CATEGORY_FILL_MIN_CONFIDENCE] is discarded.
     */
    private suspend fun aiCategoryClassify(
        item: LocalReviewQueue.ReviewItem,
        extracted: ExtractedFields,
        kind: String,
        accounts: Collection<Account>,
        stages: MutableList<AiClassificationLog.Stage>
    ): Account? {
        val pool = categoryPool(kind, accounts)
        if (pool.isEmpty()) return null

        val candidateBlock = JSONArray().apply {
            pool.forEach { acc ->
                put(JSONObject().apply {
                    put("id", acc.id)
                    put("title", acc.title)
                })
            }
        }.toString()

        val prompt = buildString {
            append("한국어 은행 알림을 사용자의 ")
            append(if (kind == "income") "수입" else "지출")
            append(" 카테고리 목록 중 가장 알맞은 하나에 배정하세요. ")
            append("과거 거래 기록은 없으니 가맹점·거래 내용만 보고 판단합니다.\n\n")
            append("응답 스키마 (마크다운 코드 펜스나 설명 없이 JSON만):\n")
            append("{\"category_id\":\"<후보 id 또는 빈 문자열>\",\"confidence\":\"high\"|\"medium\"|\"low\"}\n\n")
            append("판정 규칙 (보수적으로 — 확실하지 않으면 low):\n")
            append("- high/medium: 가맹점·거래 내용과 카테고리 이름이 의미상 명확히 연결됨.\n")
            append("- low 또는 판단 불가: category_id 는 빈 문자열로.\n\n")
            append("알림:\n")
            if (!extracted.merchant.isNullOrBlank()) append("- 가맹점: ").append(extracted.merchant).append('\n')
            append("- 금액: ").append(extracted.amount.toLong()).append('\n')
            append("- 원문: ").append(item.text).append("\n\n")
            append("카테고리 후보 (JSON 배열, 같은 형식의 id 를 그대로 응답에 사용):\n")
            append(candidateBlock).append('\n')
            append("JSON:")
        }
        val response = generate(prompt)
        stages.add(AiClassificationLog.Stage("category_classify", prompt, response))
        if (response == null) return null
        val json = parseJson(response) ?: return null

        val rawId = json.optStringOrNull("category_id") ?: return null
        if (rawId.isBlank()
            || rawId.equals("null", ignoreCase = true)
            || rawId.equals("none", ignoreCase = true)) return null
        val confidence = parseConfidenceLevel(json) ?: return null
        if (confidence < CATEGORY_FILL_MIN_CONFIDENCE) return null
        return pool.firstOrNull { it.id == rawId }
    }

    // --- Monthly (recurring) transaction matching (방안 F) ------------------------------
    // The user pre-plans recurring transactions (관리비, 구독, 대출이자, 보험…) as Whooing
    // "monthly items", each carrying a due date, amount and a canonical left/right account
    // pair. When a notification lands on/near a monthly item's due day for a matching amount,
    // it's that month's occurrence — book it with the monthly item's own accounts (ground
    // truth the user set), using the notification's actual amount.

    // A payment moves around weekends and holidays, so up to four days either side count.
    private const val MONTHLY_DATE_WINDOW_DAYS = 4
    // When several items fit, one this close to its due day is preferred over the rest.
    private const val MONTHLY_NEAR_DAYS = 2
    private const val MONTHLY_AMOUNT_TOLERANCE = 0.05

    // dayOfMonth / dayDiffWrap moved to DateFormatUtils so the monthly-item list ordering
    // (TransactionListFragment) can share the exact same circular-day metric.
    private fun dayOfMonth(epochMs: Long): Int = DateFormatUtils.dayOfMonth(epochMs)

    private fun dayDiffWrap(a: Int, b: Int): Int = DateFormatUtils.dayDiffWrap(a, b)

    private fun kindFromAccountTypes(leftType: String?, rightType: String?): String {
        val l = leftType.orEmpty(); val r = rightType.orEmpty()
        return when {
            l == "income" || r == "income" -> "income"
            l == "expenses" || r == "expenses" -> "expense"
            else -> "transfer"
        }
    }

    /**
     * Match the notification against the user's cached monthly items by due-day (±window) and
     * amount (±tolerance). On a single confident match return a READY result built from the
     * monthly item's canonical account pair + the notification's actual amount. Several
     * candidates are narrowed by [singleMonthly]; none, or still several → null (fall
     * through). The matched item's accounts must still be live.
     */
    private fun fitsMonthly(mi: Item, epochMs: Long, amount: Double): Boolean {
        val amt = mi.amount ?: 0.0
        val due = mi.date ?: 0L
        return amt > 0.0 && due > 0L &&
            DateFormatUtils.daysToNearestDueDay(epochMs, dayOfMonth(due)) <= MONTHLY_DATE_WINDOW_DAYS &&
            abs(amt - amount) <= max(amt, amount) * MONTHLY_AMOUNT_TOLERANCE
    }

    /**
     * The one item meant when several fit: the only one the notification names, else the only
     * one within [MONTHLY_NEAR_DAYS] of its due day. Null when neither settles it.
     */
    private fun singleMonthly(
        matches: List<Item>,
        item: LocalReviewQueue.ReviewItem,
        extracted: ExtractedFields
    ): Item? {
        val named = matches.filter { monthlyNameClue(item, extracted, it) != null }
        val pool = named.ifEmpty { matches }
        return pool.singleOrNull() ?: pool.singleOrNull {
            DateFormatUtils.daysToNearestDueDay(item.time, dayOfMonth(it.date ?: 0L)) <= MONTHLY_NEAR_DAYS
        }
    }

    /**
     * The monthly item a merged transfer looks like: a transfer between the same accounts
     * (an account that could not be read, null, is not compared), with a similar amount and
     * due day. Nearest due day first, then nearest amount. A suggestion only.
     */
    fun findMonthlyTransfer(
        monthlies: Collection<Item>,
        epochMs: Long,
        amount: Double,
        inflowAccountId: String?,
        outflowAccountId: String?
    ): Item? = monthlies
        .filter { kindFromAccountTypes(it.leftAccount, it.rightAccount) == "transfer" }
        .filter { inflowAccountId == null || it.leftAccountID == inflowAccountId }
        .filter { outflowAccountId == null || it.rightAccountID == outflowAccountId }
        .filter { fitsMonthly(it, epochMs, amount) }
        .minWithOrNull(compareBy(
            { DateFormatUtils.daysToNearestDueDay(epochMs, dayOfMonth(it.date ?: 0L)) },
            { abs((it.amount ?: 0.0) - amount) }
        ))

    /**
     * Maps known banking app packages to a short bank keyword that should appear in at least
     * one account title of any monthly item associated with that bank. Used by detectMonthly
     * to reject cross-bank false positives (e.g. 카카오뱅크 notification matching a
     * 새마을금고 monthly item when neither account involves 카카오뱅크).
     */
    private fun bankKeywordFromPackage(pkg: String): String? = when {
        "kakaobank" in pkg  -> "카카오"
        "hanabank" in pkg   -> "하나"
        "smg" in pkg        -> "새마을"
        "kbcard" in pkg || "kbstar" in pkg -> "KB"
        "shinhan" in pkg    -> "신한"
        "wooribank" in pkg || "woori" in pkg -> "우리"
        "nonghyup" in pkg || ".nh." in pkg  -> "농협"
        "ibk" in pkg        -> "IBK"
        "scbank" in pkg     -> "SC"
        "busanbank" in pkg  -> "부산"
        "dgb" in pkg        -> "대구"
        else -> null
    }

    private fun detectMonthly(
        item: LocalReviewQueue.ReviewItem,
        extracted: ExtractedFields,
        accounts: Collection<Account>,
        stages: MutableList<AiClassificationLog.Stage>
    ): Result? {
        val monthlies: Collection<Item> =
            environment.monthlyItems()
        if (monthlies.isEmpty()) return null

        // Skip MONTHLY for self-transfer notifications: "A → B" format indicates money moving
        // between the user's own accounts (e.g. 세이프박스 savings, 입출금통장 sweeps).
        // These coincidentally match monthly items when amounts happen to be equal.
        val combined = "${item.title} ${item.text}"
        if (combined.contains("→")) {
            stages.add(
                AiClassificationLog.Stage(
                    "monthly_precheck",
                    "text contains '→'",
                    "SKIP — self-transfer pattern; not a regular billing notification"
                )
            )
            return null
        }

        val notiDay = dayOfMonth(item.time)
        val appBankKeyword = bankKeywordFromPackage(item.packageName)
        val matches = monthlies.filter { mi ->
            if (!fitsMonthly(mi, item.time, extracted.amount)) return@filter false
            // Bank-app guard: if we can identify the notification's bank, at least one of the
            // monthly item's accounts must mention that bank. Prevents 카카오뱅크 notifications
            // from matching 새마을금고-only monthly items when amounts coincidentally agree.
            if (appBankKeyword != null) {
                val lTitle = accounts.firstOrNull { it.id == mi.leftAccountID }?.title.orEmpty()
                val rTitle = accounts.firstOrNull { it.id == mi.rightAccountID }?.title.orEmpty()
                if (!lTitle.contains(appBankKeyword) && !rTitle.contains(appBankKeyword)) return@filter false
            }
            true
        }
        if (matches.isEmpty()) return null
        val mi = singleMonthly(matches, item, extracted)
        if (mi == null) {
            stages.add(
                AiClassificationLog.Stage(
                    "monthly_match",
                    "notiDay=$notiDay amount=${extracted.amount.toLong()} appBank=$appBankKeyword",
                    "AMBIGUOUS — ${matches.size} monthly candidates; skipping auto-match"
                )
            )
            return null
        }
        val lAcc = accounts.firstOrNull { it.id == mi.leftAccountID } ?: return null
        val rAcc = accounts.firstOrNull { it.id == mi.rightAccountID } ?: return null
        // Amount and due day alone are a coincidence waiting to happen (any 9,900원 charge
        // around the 13th). Auto-confirm only when the notification also names the monthly
        // item (merchant clue) or one of its accounts (bank/card clue); otherwise suggest
        // the pair but leave the row for the user to confirm.
        val clue = monthlyClue(item, extracted, mi, lAcc, rAcc, appBankKeyword)
        val ready = clue != null
        stages.add(
            AiClassificationLog.Stage(
                "monthly_match",
                "notiDay=$notiDay amount=${extracted.amount.toLong()} appBank=$appBankKeyword",
                "MATCH '${mi.item}' (due day ${dayOfMonth(mi.date ?: 0L)}, plan ${mi.amount?.toLong()}) " +
                    if (ready) "clue=$clue → READY" else "no merchant/bank clue → AMBIGUOUS"
            )
        )
        return Result(
            state = if (ready) State.READY else State.AMBIGUOUS,
            kind = kindFromAccountTypes(mi.leftAccount, mi.rightAccount),
            merchant = mi.item.ifBlank { extracted.merchant },
            amount = extracted.amount,
            leftAccountId = lAcc.id,
            leftAccountTitle = lAcc.title,
            rightAccountId = rAcc.id,
            rightAccountTitle = rAcc.title,
            source = Source.MONTHLY,
            confidence = if (ready) 1.0 else THRESHOLD_AMBIGUOUS
        )
    }

    private val MONTHLY_NAME_SPLIT_REGEX = Regex("[\\s_()/,.\\-\\[\\]]+")
    // Prefixes users put on monthly item names; they describe the item, not the payee.
    private val MONTHLY_GENERIC_WORDS = setOf("구독", "이체", "납입", "자동이체", "정기", "월", "요금", "보험")

    /**
     * What ties the notification to [mi] beyond amount and due day, or null when nothing does.
     * A merchant clue: a word of the item name (e.g. "에스케이쉴더스" of "구독_에스케이쉴더스")
     * appears in the notification, or the extracted merchant appears in the item name.
     * A bank clue: the notifying app is the bank of one of the item's accounts, or the
     * notification names one of those accounts ("하나카드" for "하나카드_하나5*6*").
     */
    internal fun monthlyClue(
        item: LocalReviewQueue.ReviewItem,
        extracted: ExtractedFields,
        mi: Item,
        lAcc: Account,
        rAcc: Account,
        appBankKeyword: String?
    ): String? {
        monthlyNameClue(item, extracted, mi)?.let { return it }
        if (appBankKeyword != null) return "app bank '$appBankKeyword'"
        val haystack = "${item.appLabel} ${item.title} ${item.text}".lowercase()
        for (acc in listOf(lAcc, rAcc)) {
            accountBankTokens(acc.title).firstOrNull { it.lowercase() in haystack }
                ?.let { return "account '$it' in text" }
        }
        return null
    }

    /** The merchant clue of [monthlyClue] alone: the notification names the item itself. */
    private fun monthlyNameClue(
        item: LocalReviewQueue.ReviewItem,
        extracted: ExtractedFields,
        mi: Item
    ): String? {
        val haystack = "${item.appLabel} ${item.title} ${item.text}".lowercase()
        val itemName = mi.item.orEmpty()
        // Two Latin letters ("kt" of "핸드폰(KT)") match inside too many words; Hangul pairs are fine.
        val nameWords = itemName.lowercase().split(MONTHLY_NAME_SPLIT_REGEX)
            .filter { it.length >= 2 && it !in MONTHLY_GENERIC_WORDS && !(it.length == 2 && it.all { c -> c in 'a'..'z' }) }
        nameWords.firstOrNull { it in haystack }?.let { return "item name '$it' in text" }
        val merchant = extracted.merchant?.trim()?.lowercase().orEmpty()
        if (merchant.length >= 2 && merchant in itemName.lowercase()) return "merchant '$merchant' in item name"
        return null
    }

    /**
     * Strict numeric check: the AI's extracted amount must appear as an integer
     * group somewhere in title+body. Comma grouping is normalized away on both
     * sides so "21,000" in the body matches an extracted 21000.
     */
    private fun amountAppearsInSource(amount: Double, haystack: String): Boolean {
        val target = amount.toLong()
        // Require at least one occurrence that ISN'T a balance/cumulative figure, so a model
        // that returns 누적이용금액/잔액 instead of the transaction amount fails grounding and
        // collapses to UNPARSED rather than auto-confirming the wrong number.
        return NUMBER_GROUP_REGEX.findAll(haystack).any { m ->
            m.value.replace(",", "").toLongOrNull() == target &&
                !precededByBalanceLabel(haystack, m.range.first)
        }
    }

    /**
     * Lenient string check: direct substring first (covers the common case), then
     * token-overlap fallback so legitimate AI normalization like "GS25강남점" →
     * "GS25 강남점" still grounds. Returns true if any 2+ char token from the
     * extracted merchant string appears in the source.
     */
    private fun merchantAppearsInSource(merchant: String, haystack: String): Boolean {
        val low = haystack.lowercase()
        if (low.contains(merchant.lowercase())) return true
        val tokens = tokenize(merchant)
        return tokens.isNotEmpty() && tokens.any { low.contains(it) }
    }

    /** Kind implied by an explicit one-way direction marker, or null when there isn't one. */
    internal fun kindFromDirection(title: String, text: String): String? {
        val combined = "$title $text"
        val out = isOutflow(combined)
        val inn = isInflow(combined)
        return when {
            out && !inn -> "expense"
            inn && !out -> "income"
            combined.contains("이체") -> "transfer"
            else -> null
        }
    }

    /** Accept either Korean (preferred — what the prompt asks for) or English (defensive
     *  — small models occasionally regress to the schema literal). Returns the canonical
     *  English form, or null if the value isn't a recognized kind. */
    private fun parseKindLabel(raw: String): String? {
        val trimmed = raw.trim()
        KIND_KO_TO_EN[trimmed]?.let { return it }
        val lower = trimmed.lowercase()
        return if (lower == "expense" || lower == "income" || lower == "transfer") lower else null
    }

    enum class State { READY, AMBIGUOUS, UNPARSED, ERROR }
    enum class Source { MAPPING, AI_SIMILARITY, TRANSFER, MONTHLY, ACCOUNT_DIRECT, NONE }

    data class Result(
        val state: State,
        val kind: String? = null,
        val merchant: String? = null,
        val amount: Double? = null,
        val leftAccountId: String? = null,
        val leftAccountTitle: String? = null,
        val rightAccountId: String? = null,
        val rightAccountTitle: String? = null,
        val source: Source = Source.NONE,
        val confidence: Double = 0.0,
        val bestMatchEntryId: String? = null,
        /** Card payment cancellation: accounts are reversed and the row is never learned. */
        val refund: Boolean = false,
        /** [ClassifierEngine.wire] of the engine that produced this result (issue #26). */
        val engine: String? = null,
        /** Why a row has no booking suggestion: [REASON_PREFILTER], [REASON_EXTRACT_FAILED], [REASON_NO_MAPPING]. */
        val reason: String? = null
    ) {
        /** Merchant, amount and both accounts are known — enough to book without the form. */
        val isComplete: Boolean
            get() = !merchant.isNullOrBlank() && (amount ?: 0.0) > 0.0 &&
                !leftAccountId.isNullOrBlank() && !rightAccountId.isNullOrBlank()

        fun toJson(): String = JSONObject().apply {
            put("state", state.name)
            kind?.let { put("kind", it) }
            merchant?.let { put("merchant", it) }
            amount?.let { put("amount", it) }
            leftAccountId?.let { put("left_account_id", it) }
            leftAccountTitle?.let { put("left_account_title", it) }
            rightAccountId?.let { put("right_account_id", it) }
            rightAccountTitle?.let { put("right_account_title", it) }
            put("source", source.name)
            put("confidence", confidence)
            bestMatchEntryId?.let { put("best_match_entry_id", it) }
            if (refund) put("refund", true)
            engine?.let { put("engine", it) }
            reason?.let { put("reason", it) }
        }.toString()

        companion object {
            fun fromJson(raw: String?): Result? {
                if (raw.isNullOrBlank()) return null
                return try {
                    val o = JSONObject(raw)
                    Result(
                        state = State.valueOf(o.optString("state", "ERROR")),
                        kind = o.optStringOrNull("kind"),
                        merchant = o.optStringOrNull("merchant"),
                        amount = if (o.has("amount")) o.optDouble("amount") else null,
                        leftAccountId = o.optStringOrNull("left_account_id"),
                        leftAccountTitle = o.optStringOrNull("left_account_title"),
                        rightAccountId = o.optStringOrNull("right_account_id"),
                        rightAccountTitle = o.optStringOrNull("right_account_title"),
                        source = runCatching {
                            Source.valueOf(o.optString("source", "NONE"))
                        }.getOrDefault(Source.NONE),
                        confidence = o.optDouble("confidence", 0.0),
                        bestMatchEntryId = o.optStringOrNull("best_match_entry_id"),
                        refund = o.optBoolean("refund", false),
                        engine = o.optStringOrNull("engine"),
                        reason = o.optStringOrNull("reason")
                    )
                } catch (_: Exception) {
                    null
                }
            }
        }
    }

    /**
     * Run the full cascade for one notification. Suspend; safe to call from a foreground
     * Activity coroutine. Background callers will hit `BACKGROUND_USE_BLOCKED` from ML Kit
     * and end up with [State.ERROR].
     */
    suspend fun classify(
        ctx: Context,
        item: LocalReviewQueue.ReviewItem,
        engine: ClassifierEngine = ClassifierEngineSelector.current(ctx)
    ): Result = classifyInternal(ctx, item, skipMonthly = false, engine = engine)

    /**
     * Task 4: re-run the cascade with the monthly-item match (Step 2.4, [detectMonthly])
     * disabled, so a user who explicitly rejects a [Source.MONTHLY] auto-match and asks to
     * enter the row by hand gets a suggestion derived from the notification text itself
     * (mapping → transfer → account-direct → AI similarity) instead of the monthly item's
     * fixed account pair leaking into the manual-entry prefill. Not used on the main
     * classification pass — only called on demand when the user overrides a monthly match.
     */
    suspend fun classifyForManualEntry(
        ctx: Context,
        item: LocalReviewQueue.ReviewItem,
        engine: ClassifierEngine = ClassifierEngineSelector.current(ctx)
    ): Result = classifyInternal(ctx, item, skipMonthly = true, engine = engine)

    /**
     * A row the user still has to confirm never carries READY-grade confidence: several
     * stages (account-direct on a full title match, a paired transfer with both accounts
     * resolved, a mapping demoted by a direction conflict or cancellation) produced
     * AMBIGUOUS at 1.0, which read as "certain" in the log and the UI while the state said
     * otherwise. The state is the decision; the confidence is capped to agree with it.
     */
    internal fun consistentConfidence(r: Result): Result =
        if (r.state == State.AMBIGUOUS && r.confidence >= THRESHOLD_READY) r.copy(confidence = THRESHOLD_AMBIGUOUS) else r

    private suspend fun classifyInternal(
        ctx: Context,
        item: LocalReviewQueue.ReviewItem,
        skipMonthly: Boolean,
        engine: ClassifierEngine
    ): Result {
        val started = System.currentTimeMillis()
        val stages = mutableListOf<AiClassificationLog.Stage>()
        suspend fun runWith(e: ClassifierEngine): Result = try {
            applyCancellation(item, doClassify(ctx, item, stages, skipMonthly, e), stages)
                .copy(engine = e.wire)
        } catch (c: CancellationException) {
            // The review screen cancels the in-flight pass on pause / retry. A cancelled run
            // is NOT a failure — rethrow so it isn't recorded as a State.ERROR log entry. (This
            // is what produced the "same notification ×6 ERROR" storm: a foldable config-change
            // recreated the activity, cancelling and restarting the pass repeatedly, and each
            // cancellation was being caught below and logged as ERROR.)
            throw c
        } catch (t: Throwable) {
            Log.w(LOG_TAG, "classify failed for ${item.id}", t)
            Result(state = State.ERROR, engine = e.wire)
        }
        var result = consistentConfidence(runWith(engine))
        // Issue #26: a phone whose model is still downloading (or never finishes) gets no
        // answer from the AI engine. Classify that row from confirmed entries instead of
        // leaving it failed. Phones with the model ready (AVAILABLE) never take this path.
        if (engine == ClassifierEngine.AI && aiModelNotReady(ctx, stages)) {
            stages.add(
                AiClassificationLog.Stage(
                    "engine_fallback",
                    "status=${GenAiAvailability.check(ctx)}",
                    "model gave no answer; classified with the rule engine"
                )
            )
            result = consistentConfidence(runWith(ClassifierEngine.RULE))
        }
        // Issue #26 shadow mode (debug builds, dev toggle): classify the same notification
        // with the rule engine afterwards, on its own coroutine, so it can't delay or change
        // this result. Only the main pass — the manual-entry re-run is not a new prediction.
        if (result.engine == ClassifierEngine.AI.wire && !skipMonthly && ShadowMode.isEnabled(ctx)) {
            ShadowMode.launch(ctx, item, result)
        }
        // Persist the run for the dev log regardless of outcome — the failure cases
        // (UNPARSED / ERROR) are exactly what we'd want to inspect to tune prompts.
        // The log is a JSON blob rewritten on every run (up to ~1 MB): keep that off the UI
        // thread the review screen classifies from.
        val entry = AiClassificationLog.Entry(
            timestamp = started,
            packageName = item.packageName,
            appLabel = item.appLabel,
            notiTitle = item.title,
            notiText = item.text,
            stages = stages,
            resultJson = result.toJson(),
            durationMs = System.currentTimeMillis() - started
        )
        withContext(NonCancellable + Dispatchers.IO) { AiClassificationLog.record(ctx, entry) }
        return result
    }

    /**
     * The AI run got no answer from the model (extraction response null) on a phone whose
     * model is not ready yet. Not used on AVAILABLE phones, so their results never change.
     */
    private fun aiModelNotReady(ctx: Context, stages: List<AiClassificationLog.Stage>): Boolean {
        val status = GenAiAvailability.check(ctx)
        if (status != GenAiAvailability.Status.DOWNLOADABLE &&
            status != GenAiAvailability.Status.DOWNLOADING) return false
        return stages.any { it.label == "extract" && it.response == null }
    }

    private suspend fun doClassify(
        ctx: Context,
        item: LocalReviewQueue.ReviewItem,
        stages: MutableList<AiClassificationLog.Stage>,
        skipMonthly: Boolean = false,
        engine: ClassifierEngine = ClassifierEngine.AI,
        mappingHandler: MerchantMappingDBHandler = MerchantMappingDBHandler(ctx)
    ): Result = withContext(Dispatchers.IO) {
        // Pre-filter: skip notifications that aren't transactions before any AI call.
        // The monitored bank apps interleave real transaction alerts with marketing,
        // morning-brief news, chat replies, FX-rate notices, and bill-due reminders.
        // Running Gemini Nano on these wastes battery and — more dangerously — invites
        // fully-hallucinated (merchant, amount, kind) tuples that downstream mapping
        // gladly turns into a confident fake transaction. See the on-device dev log
        // for the misfire patterns that seeded the phrase list below.
        val skipReason = nonTransactionReason(item.title, item.text)
        if (skipReason != null) {
            stages.add(
                AiClassificationLog.Stage(
                    "prefilter",
                    "title=\"${item.title}\" text=\"${item.text.take(120)}\"",
                    "SKIP — $skipReason; classification not attempted"
                )
            )
            return@withContext Result(state = State.UNPARSED, reason = REASON_PREFILTER)
        }

        val rawExtracted = when (engine) {
            ClassifierEngine.AI -> extractFields(ctx, item, stages)
            ClassifierEngine.RULE -> ruleExtract(item, stages)
        } ?: return@withContext Result(state = State.UNPARSED, reason = REASON_EXTRACT_FAILED)

        // The extracted kind sometimes flips against an explicit 입금/출금 marker (the small
        // model mislabels, or copies a shot's kind) — seen most often on 신한카드 "…승인"
        // notifications, where the model mislabels the card charge as income roughly a third
        // of the time. The user's ledger never books an 출금 as income, so on conflict we
        // overwrite kind with the direction the marker actually states (see [correctedKind]),
        // rather than just blocking the mapping short-circuit and letting every later stage
        // (account-direct, AI similarity, the manual-review pre-fill) keep showing the wrong
        // label.
        val fixedKind = correctedKind(item.title, item.text, rawExtracted.kind)
        val dirConflict = fixedKind != rawExtracted.kind
        val kindFixed = if (dirConflict) rawExtracted.copy(kind = fixedKind) else rawExtracted
        if (dirConflict) {
            stages.add(
                AiClassificationLog.Stage(
                    "direction_check",
                    "kind=\"${rawExtracted.kind}\" vs 입금/출금 markers in source",
                    "CONFLICT — corrected kind \"${rawExtracted.kind}\" → \"${kindFixed.kind}\" to match direction marker"
                )
            )
        }

        val accounts = environment.accounts()

        // Bank bodies without a merchant field (MG, SC) make the model return the bank name
        // or the account name as merchant. Swap in the counterparty printed in the body
        // ("… 11/24 20:23 홍길동") so neither the mapping nor the entry title is the bank.
        val extracted = if (kindFixed.merchant != null &&
            isUnlearnableMerchant(kindFixed.merchant, item.appLabel, accounts)
        ) {
            val counterparty = counterpartyFromBody(item.text)
            stages.add(
                AiClassificationLog.Stage(
                    "merchant_check",
                    "merchant=\"${kindFixed.merchant}\" names a bank/account, not a counterparty",
                    "replaced with \"${counterparty ?: "(none)"}\" from body"
                )
            )
            kindFixed.copy(merchant = counterparty)
        } else kindFixed

        // Step 1.5: the other leg of a transfer is in the queue. Checked before the mapping
        // so a learned mapping can't hide a transfer behind a READY expense.
        detectPairedTransfer(item, LocalReviewQueue.getAll(ctx), extracted, accounts, stages)
            ?.let { return@withContext it }

        // Step 2: mapping lookup.
        // RULE: exact → kind fallback → mapping key printed in the body (see ruleMappingLookup).
        val ruleHit = if (engine == ClassifierEngine.RULE) {
            ruleMappingLookup(mappingHandler, item, extracted, accounts, OwnerNames.names(ctx))
        } else null
        val mapping = if (engine == ClassifierEngine.RULE) ruleHit?.mapping else extracted.merchant
            ?.takeUnless { isUnlearnableMerchant(it, item.appLabel, accounts) }
            ?.let { mappingHandler.find(it, extracted.kind) }
        val mappedExtracted = ruleHit?.let {
            extracted.copy(kind = it.mapping.kind, merchant = extracted.merchant ?: it.mapping.merchantNorm)
        } ?: extracted
        // Resolve account liveness once so the dev log and the decision branch agree on the
        // same view of the cache (cachedAccounts is a snapshot already by .orEmpty() above).
        val mappingLAcc = mapping?.let { m -> accounts.firstOrNull { it.id == m.lAccountId } }
        val mappingRAcc = mapping?.let { m -> accounts.firstOrNull { it.id == m.rAccountId } }
        stages.add(
            AiClassificationLog.Stage(
                "mapping_lookup",
                "find(merchant=\"${extracted.merchant}\", kind=\"${extracted.kind}\")" +
                    (if (engine == ClassifierEngine.RULE) " rule=${ruleHit?.method ?: "miss"}" else ""),
                describeMappingLookup(extracted, mapping, mappingLAcc, mappingRAcc)
            )
        )
        if (mapping != null && mappingLAcc != null && mappingRAcc != null && !dirConflict) {
            var hit = mappingResult(mappedExtracted, mappingLAcc, mappingRAcc)
            // RULE: one confirmation can be a one-off (a person paid for two different things);
            // only a pair confirmed RULE_READY_MIN_CONFIRMS times is offered as one-tap READY.
            if (engine == ClassifierEngine.RULE && mapping.hitCount < RULE_READY_MIN_CONFIRMS &&
                hit.state == State.READY
            ) {
                hit = hit.copy(state = State.AMBIGUOUS)
                stages.add(AiClassificationLog.Stage(
                    "rule_confirm_count",
                    "hit_count=${mapping.hitCount} < $RULE_READY_MIN_CONFIRMS",
                    "READY → AMBIGUOUS"
                ))
            }
            return@withContext checkNotifyingAccount(item, hit, accounts, stages)
        }
        if (mapping != null) {
            Log.d(LOG_TAG, "mapping accounts no longer in cache; falling back to similarity")
        }

        // Step 2.4: monthly (recurring) match (방안 F). The user's monthly items carry the
        // canonical account pair, so a due-day + amount match is authoritative — checked before
        // the transfer heuristic and AI similarity. Skipped when the caller explicitly wants a
        // text-only re-classification (Task 4: manual-entry override of a rejected monthly
        // match) so the fixed monthly account pair can't resurface.
        if (!skipMonthly) {
            detectMonthly(item, extracted, accounts, stages)?.let { return@withContext it }
        }

        // Step 2.5: inter-account transfer detection (방안 D). Suggestion-only; runs only when
        // no confident mapping auto-confirmed above, so it never downgrades a good mapping.
        detectTransfer(item, extracted, accounts, stages)?.let { return@withContext it }

        // Step 2.7 (Issue 5): 알림 텍스트에서 등록 계좌/카드 이름·번호 직접 매칭.
        // AI 유사도가 잘못된 계좌를 고르기 전에 명시된 계좌를 먼저 특정한다.
        val accountDirectResult = detectByAccountDirect(item, extracted, accounts, stages)
        if (accountDirectResult != null) {
            val needsLeft = accountDirectResult.leftAccountId == null
            val needsRight = accountDirectResult.rightAccountId == null
            if (!needsLeft && !needsRight) {
                // Both sides already identified (e.g. own-account transfer) — nothing left
                // to infer, no need to spend an AI call.
                return@withContext accountDirectResult
            }

            // Only the bank/card side is known; the expense/income category (the other
            // side) is still open. Previously the cascade returned here directly, so the
            // category never got a guess and the review screen showed "?" for it even
            // though AI similarity — the only stage that infers a category — was never
            // given the chance to run. Run it now and fill in just the missing side,
            // keeping the account-direct side (matched by name/number in the text) as-is.
            // Three-step fallback chain, cheapest first: past-entry similarity → keyword
            // dictionary → AI category classification against the user's own account list.
            // Each step only runs if the previous one came up empty, so the common case
            // (similarity hits) pays no extra cost.
            val similar = if (engine == ClassifierEngine.AI) {
                findSimilarityMatch(item, extracted, accounts, stages)
            } else null
            var categoryAcc = similar?.let { if (needsLeft) it.leftAccount else it.rightAccount }
            // 입금(income)의 경우 카테고리는 반드시 income 계정이어야 한다
            if (extracted.kind == "income" && categoryAcc?.what != "income") {
                categoryAcc = null
            } else if (extracted.kind == "expense" && categoryAcc?.what != "expenses") {
                categoryAcc = null
            }
            var fillMethod = if (categoryAcc != null) "similarity=${similar?.confidence}" else null
            // Task 7: only a same-merchant similarity match at READY-grade confidence is
            // trustworthy enough to skip human review entirely — the keyword dictionary and
            // AI category guess below are lower-precision and always leave the row AMBIGUOUS.
            val filledByHighConfidenceSimilarity =
                categoryAcc != null && (similar?.confidence ?: 0.0) >= THRESHOLD_READY

            if (categoryAcc == null) {
                val haystack = "${item.title} ${item.text}"
                categoryAcc = inferCategoryByKeyword(haystack, extracted.kind, accounts)
                if (categoryAcc != null) fillMethod = "keyword dictionary"
            }
            if (categoryAcc == null && engine == ClassifierEngine.AI) {
                categoryAcc = aiCategoryClassify(item, extracted, extracted.kind, accounts, stages)
                if (categoryAcc != null) fillMethod = "AI category classification"
            }

            // Task 7: promote to READY (one-tap confirm) when the account side matched with
            // READY-grade confidence (the candidate pool is already filtered to ≥0.8, same as
            // THRESHOLD_READY) AND the category side came from a high-confidence similarity
            // match — not the keyword/AI fallbacks, which have no comparable confidence signal.
            // A direction conflict never promotes, matching the AI_SIMILARITY and MAPPING paths
            // elsewhere in this cascade. Real device log evidence: every ACCOUNT_DIRECT row this
            // condition would have covered was a fully-correct classification that otherwise had
            // no one-tap path and required the full manual-entry form regardless.
            val promoteToReady = !dirConflict &&
                filledByHighConfidenceSimilarity &&
                accountDirectResult.confidence >= THRESHOLD_READY

            stages.add(
                AiClassificationLog.Stage(
                    "account_direct_category_fill",
                    "missing side=${if (needsLeft) "left" else "right"}",
                    when {
                        categoryAcc == null -> "all category fallbacks failed — leaving unresolved side unset"
                        promoteToReady -> "filled with ${categoryAcc.title} ($fillMethod) — promoted to READY"
                        else -> "filled with ${categoryAcc.title} ($fillMethod)"
                    }
                )
            )
            if (categoryAcc == null) return@withContext accountDirectResult

            return@withContext accountDirectResult.copy(
                state = if (promoteToReady) State.READY else accountDirectResult.state,
                leftAccountId = if (needsLeft) categoryAcc.id else accountDirectResult.leftAccountId,
                leftAccountTitle = if (needsLeft) categoryAcc.title else accountDirectResult.leftAccountTitle,
                rightAccountId = if (needsRight) categoryAcc.id else accountDirectResult.rightAccountId,
                rightAccountTitle = if (needsRight) categoryAcc.title else accountDirectResult.rightAccountTitle
            )
        }

        // Step 3: AI similarity (no registered account matched the notification at all).
        // RULE has no model: the row goes to manual entry with what was extracted.
        if (engine == ClassifierEngine.RULE) {
            return@withContext extractedOnly(extracted, State.UNPARSED).copy(reason = REASON_NO_MAPPING)
        }
        val similar = findSimilarityMatch(item, extracted, accounts, stages)
            ?: return@withContext extractedOnly(extracted, State.UNPARSED)

        var state = when {
            similar.confidence >= THRESHOLD_READY -> State.READY
            similar.confidence >= THRESHOLD_AMBIGUOUS -> State.AMBIGUOUS
            else -> State.UNPARSED
        }
        // A direction-conflicting row never auto-confirms — demote READY so the user reviews
        // it manually even if the similarity model was confident. Leaves AMBIGUOUS/UNPARSED.
        if (dirConflict && state == State.READY) state = State.AMBIGUOUS

        val finalLeft: Account
        val finalRight: Account
        if (extracted.kind == "income") {
            if (similar.leftAccount.what == "income" && (similar.rightAccount.what == "assets" || similar.rightAccount.what == "liabilities")) {
                finalLeft = similar.rightAccount
                finalRight = similar.leftAccount
            } else {
                finalLeft = similar.leftAccount
                finalRight = similar.rightAccount
            }
        } else {
            finalLeft = similar.leftAccount
            finalRight = similar.rightAccount
        }

        Result(
            state = state,
            kind = extracted.kind,
            merchant = extracted.merchant,
            amount = extracted.amount,
            leftAccountId = finalLeft.id,
            leftAccountTitle = finalLeft.title,
            rightAccountId = finalRight.id,
            rightAccountTitle = finalRight.title,
            source = Source.AI_SIMILARITY,
            confidence = similar.confidence,
            bestMatchEntryId = similar.entry.id
        )
    }

    private data class SimilarityMatch(
        val entry: Entry,
        val leftAccount: Account,
        val rightAccount: Account,
        val confidence: Double
    )

    /**
     * Runs candidate selection + AI similarity and resolves the winning entry's account pair
     * against the live account cache. Shared by the "no account matched at all" path and the
     * "account matched but the category side is still open" path (Step 2.7 fallthrough) so
     * both get the same category-inference behavior.
     */
    private suspend fun findSimilarityMatch(
        item: LocalReviewQueue.ReviewItem,
        extracted: ExtractedFields,
        accounts: Collection<Account>,
        stages: MutableList<AiClassificationLog.Stage>
    ): SimilarityMatch? {
        val entries = environment.entries()
        val candidates = pickCandidates(entries, extracted, MAX_CANDIDATES)
        stages.add(
            AiClassificationLog.Stage(
                "candidates",
                "pickCandidates(pool=${entries.size}, max=$MAX_CANDIDATES) " +
                    "filter: token-overlap(merchant=\"${extracted.merchant}\") + amount near ${extracted.amount.toLong()}",
                describeCandidates(entries.size, candidates)
            )
        )
        if (candidates.isEmpty()) return null

        val match = aiSimilarity(item, extracted, candidates, stages) ?: return null
        val candidateEntry = candidates.firstOrNull { it.id == match.bestMatchEntryId } ?: return null
        var lAcc = accounts.firstOrNull { it.id == candidateEntry.leftAccountID } ?: return null
        var rAcc = accounts.firstOrNull { it.id == candidateEntry.rightAccountID } ?: return null

        if (extracted.kind == "income") {
            // Whooing 회계 원칙: 입금(수익)은 왼쪽=계좌(assets), 오른쪽=수익 항목(income)
            if (lAcc.what == "income" && (rAcc.what == "assets" || rAcc.what == "liabilities")) {
                val tmp = lAcc
                lAcc = rAcc
                rAcc = tmp
            } else if (rAcc.what != "income") {
                // The matched entry is not income-shaped (an expense or transfer row that
                // happened to share tokens/amount). Only an income account the entry itself
                // names is a grounded substitute; otherwise the pair would be a guess, so the
                // row goes to manual entry instead of auto-confirming a random income account.
                val incomeAcc = accounts.firstOrNull { it.what == "income" && candidateEntry.item?.contains(it.title) == true }
                if (incomeAcc == null) {
                    stages.add(
                        AiClassificationLog.Stage(
                            "similarity_kind_mismatch",
                            "extracted kind=income, best match '${candidateEntry.item}' is " +
                                "${candidateEntry.leftAccount}/${candidateEntry.rightAccount}",
                            "REJECT — no income account named in the entry; not substituting one"
                        )
                    )
                    return null
                }
                // Left stays the entry's own account side (the one the money lands in).
                val assetSide = listOf(lAcc, rAcc).firstOrNull { it.what == "assets" || it.what == "liabilities" }
                    ?: return null
                lAcc = assetSide
                rAcc = incomeAcc
            }
        } else if (extracted.kind == "expense") {
            // Whooing 회계 원칙: 지출(비용)은 왼쪽=비용(expenses), 오른쪽=출금계좌/카드(assets/liabilities)
            if ((lAcc.what == "assets" || lAcc.what == "liabilities") && rAcc.what == "expenses") {
                val tmp = lAcc
                lAcc = rAcc
                rAcc = tmp
            }
        }

        return SimilarityMatch(candidateEntry, lAcc, rAcc, match.confidence)
    }

    // -------------------- RULE engine (issue #26) --------------------

    /**
     * Shadow mode: the rule-engine cascade against [mappingHandler] (the shadow DB), with no
     * dev-log record and no model call. Returns the result and the stages it logged.
     */
    /** The account list the cascade sees (shadow-mode learning checks merchants against it). */
    internal fun currentAccounts(): Collection<Account> = environment.accounts()

    internal suspend fun classifyShadow(
        ctx: Context,
        item: LocalReviewQueue.ReviewItem,
        mappingHandler: MerchantMappingDBHandler
    ): Pair<Result, List<AiClassificationLog.Stage>> {
        val stages = mutableListOf<AiClassificationLog.Stage>()
        val result = try {
            applyCancellation(
                item,
                doClassify(ctx, item, stages, skipMonthly = false, engine = ClassifierEngine.RULE,
                    mappingHandler = mappingHandler),
                stages
            ).copy(engine = ClassifierEngine.RULE.wire)
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            Log.w(LOG_TAG, "shadow classify failed for ${item.id}", t)
            Result(state = State.ERROR, engine = ClassifierEngine.RULE.wire)
        }
        return result to stages
    }

    const val REASON_PREFILTER = "prefilter"
    const val REASON_EXTRACT_FAILED = "extract_failed"
    const val REASON_NO_MAPPING = "no_mapping"

    /** RULE: confirmations of the same account pair needed before a mapping hit is READY. */
    internal const val RULE_READY_MIN_CONFIRMS = 2
    private const val RULE_BODY_KEY_MIN_LEN = 3
    /** RULE: a key confirmed with this many distinct account pairs is not used. */
    internal const val RULE_SPREAD_PAIRS = 3

    /**
     * Whether a confirmation of [merchant] may be learned. The AI engine keeps the existing
     * rule; the rule engine also refuses the user's own name (stage 4, see [OwnerNames]).
     */
    fun isLearnable(
        ctx: Context,
        merchant: String?,
        appLabel: String?,
        accounts: Collection<Account>,
        engine: ClassifierEngine
    ): Boolean {
        if (isUnlearnableMerchant(merchant, appLabel, accounts)) return false
        if (engine != ClassifierEngine.RULE) return true
        return !OwnerNames.isOwner(ctx, merchant) && !isRuleNoise(merchant!!, accounts)
    }

    /**
     * RULE only: a layout word ([RuleBasedExtractor.isStopWord]) or a piece of one of the
     * user's own account titles ("새마을" of 새마을금고1234, "isa" of 증권ISA078) — what the
     * rule extractor's counterparty fallback finds when the body names no merchant.
     */
    internal fun isRuleNoise(merchant: String, accounts: Collection<Account>): Boolean {
        if (RuleBasedExtractor.isStopWord(merchant)) return true
        val k = merchantKey(merchant)
        return k.length >= 2 && accounts.any {
            (it.what == "assets" || it.what == "liabilities") && merchantKey(it.title).contains(k)
        }
    }

    private fun ruleExtract(
        item: LocalReviewQueue.ReviewItem,
        stages: MutableList<AiClassificationLog.Stage>
    ): ExtractedFields? {
        val x = RuleBasedExtractor.extract(item.title, item.text)
        stages.add(
            AiClassificationLog.Stage(
                "rule_extract",
                "RuleBasedExtractor(title=\"${item.title}\")",
                if (x == null) "FAILED — no amount or direction"
                else "kind=${x.fields.kind} merchant=\"${x.fields.merchant}\" " +
                    "amount=${x.fields.amount.toLong()} (merchant rule=${x.merchantRule})"
            )
        )
        return x?.fields
    }

    internal data class RuleMappingHit(val mapping: MerchantMappingDBHandler.Mapping, val method: String)

    /**
     * RULE mapping lookup, most specific first:
     *  1. exact (merchant, kind)
     *  2. (merchant, "transfer") — an outflow the user booked as a transfer
     *  3. a learnable mapping key printed in the notification as a whole word; same kind
     *     first, then transfer, then the longest key. "관리비" does not hit "생활비관리비".
     */
    internal fun ruleMappingLookup(
        handler: MerchantMappingDBHandler,
        item: LocalReviewQueue.ReviewItem,
        extracted: ExtractedFields,
        accounts: Collection<Account>,
        owners: Set<String> = emptySet()
    ): RuleMappingHit? {
        // Stage 4: the user's own name and a key booked with RULE_SPREAD_PAIRS+ account pairs
        // name a person the user moves money with in many ways, not a merchant — no hit.
        fun usable(m: MerchantMappingDBHandler.Mapping) =
            handler.distinctPairCount(m.merchantNorm) < RULE_SPREAD_PAIRS
        val merchant = extracted.merchant
            ?.takeUnless { isUnlearnableMerchant(it, item.appLabel, accounts) }
            ?.takeUnless { OwnerNames.matches(owners, it) || isRuleNoise(it, accounts) }
        if (merchant != null) {
            handler.find(merchant, extracted.kind)?.takeIf(::usable)?.let { return RuleMappingHit(it, "exact") }
            if (extracted.kind == "expense" || extracted.kind == "income") {
                handler.find(merchant, "transfer")?.takeIf(::usable)
                    ?.let { return RuleMappingHit(it, "kind_fallback") }
            }
        }
        val body = MerchantMappingDBHandler.normalize("${item.title} ${item.text}")
        val best = handler.findAll()
            .filter { it.kind == extracted.kind || it.kind == "transfer" }
            .filter { it.merchantNorm.length >= RULE_BODY_KEY_MIN_LEN }
            .filterNot { isUnlearnableMerchant(it.merchantNorm, item.appLabel, accounts) }
            .filterNot { OwnerNames.matches(owners, it.merchantNorm) || isRuleNoise(it.merchantNorm, accounts) }
            .filter { containsWord(body, it.merchantNorm) }
            .filter(::usable)
            .sortedWith(
                compareByDescending<MerchantMappingDBHandler.Mapping> { it.kind == extracted.kind }
                    .thenByDescending { it.merchantNorm.length }
                    .thenByDescending { it.hitCount }
                    .thenBy { it.merchantNorm }
            )
            .firstOrNull() ?: return null
        return RuleMappingHit(best, "body_contains")
    }

    private fun containsWord(haystack: String, word: String): Boolean {
        var idx = haystack.indexOf(word)
        while (idx >= 0) {
            val before = if (idx > 0) haystack[idx - 1] else ' '
            val end = idx + word.length
            val after = if (end < haystack.length) haystack[end] else ' '
            if (!before.isLetterOrDigit() && !after.isLetterOrDigit()) return true
            idx = haystack.indexOf(word, idx + 1)
        }
        return false
    }

    private fun mappingResult(
        extracted: ExtractedFields,
        lAcc: Account,
        rAcc: Account
    ): Result {
        var left = lAcc
        var right = rAcc
        if (extracted.kind == "income") {
            if (left.what == "income" && (right.what == "assets" || right.what == "liabilities")) {
                left = rAcc
                right = lAcc
            }
        } else if (extracted.kind == "expense") {
            if ((left.what == "assets" || left.what == "liabilities") && right.what == "expenses") {
                left = rAcc
                right = lAcc
            }
        }
        return Result(
            state = State.READY,
            kind = extracted.kind,
            merchant = extracted.merchant,
            amount = extracted.amount,
            leftAccountId = left.id,
            leftAccountTitle = left.title,
            rightAccountId = right.id,
            rightAccountTitle = right.title,
            source = Source.MAPPING,
            confidence = 1.0
        )
    }

    /**
     * A mapping stores a whole account pair, including the bank/card side — so a merchant
     * learned on one account drags that account onto notifications from another (모임통장
     * 5678 → 카카오뱅크 4321, 우리은행 012 → SC은행567). When the notification names its own
     * account by number and the mapping put a different account on that side, use the named
     * account and leave the row for review.
     */
    @VisibleForTesting
    internal fun checkNotifyingAccount(
        item: LocalReviewQueue.ReviewItem,
        result: Result,
        accounts: Collection<Account>,
        stages: MutableList<AiClassificationLog.Stage>
    ): Result {
        val pool = accounts.filter { it.what == "assets" || it.what == "liabilities" }
        val notifier = resolveAccountByNumber(item.text, pool, item.appLabel)
            ?: resolveAccountByNumber(item.title, pool, item.appLabel)
            ?: return result
        if (notifier.id == result.leftAccountId || notifier.id == result.rightAccountId) return result

        val text = "${item.title} ${item.text}"
        val notifierOnLeft = when (result.kind) {
            "income" -> true
            "expense" -> false
            else -> isInflow(text) && !isOutflow(text)
        }
        stages.add(
            AiClassificationLog.Stage(
                "account_check",
                "mapping pair ${result.leftAccountTitle} ← ${result.rightAccountTitle}; notification names ${notifier.title}",
                "replaced ${if (notifierOnLeft) "left" else "right"} side with ${notifier.title} → AMBIGUOUS"
            )
        )
        return if (notifierOnLeft) {
            result.copy(state = State.AMBIGUOUS, leftAccountId = notifier.id, leftAccountTitle = notifier.title)
        } else {
            result.copy(state = State.AMBIGUOUS, rightAccountId = notifier.id, rightAccountTitle = notifier.title)
        }
    }

    /**
     * A card cancellation ("(결제취소) -22,000원") classifies like the original purchase —
     * same merchant, same mapping. Reverse the accounts so it books as a refund, and never
     * auto-confirm it: a READY cancellation used to book the amount as a second expense.
     */
    @VisibleForTesting
    internal fun applyCancellation(
        item: LocalReviewQueue.ReviewItem,
        result: Result,
        stages: MutableList<AiClassificationLog.Stage>
    ): Result {
        if (!isCancellation(item.title, item.text)) return result
        if (result.state == State.UNPARSED || result.state == State.ERROR) return result.copy(refund = true)
        if (result.kind == "income") {
            // Already deposit-shaped (left = the account that received the money, e.g. a
            // check-card refund "결제취소 입금 12,000원"): nothing to reverse. Still never
            // auto-booked or learned — the counterparty is the refunding merchant.
            stages.add(
                AiClassificationLog.Stage(
                    "cancellation",
                    "refund deposit",
                    "kept as income → AMBIGUOUS, not learned"
                )
            )
            return result.copy(state = State.AMBIGUOUS, refund = true)
        }
        val merchant = result.merchant?.let { if (CANCEL_REGEX.containsMatchIn(it)) it else "$it 취소" }
        stages.add(
            AiClassificationLog.Stage(
                "cancellation",
                "payment reversal notification",
                "accounts reversed (${result.rightAccountTitle} ← ${result.leftAccountTitle}) → AMBIGUOUS, not learned"
            )
        )
        return result.copy(
            state = State.AMBIGUOUS,
            merchant = merchant,
            leftAccountId = result.rightAccountId,
            leftAccountTitle = result.rightAccountTitle,
            rightAccountId = result.leftAccountId,
            rightAccountTitle = result.leftAccountTitle,
            refund = true
        )
    }

    private fun extractedOnly(extracted: ExtractedFields, state: State) = Result(
        state = state,
        kind = extracted.kind,
        merchant = extracted.merchant,
        amount = extracted.amount,
        source = Source.NONE,
        confidence = 0.0
    )

    // -------------------- AI: extract --------------------

    @VisibleForTesting
    internal data class ExtractedFields(val kind: String, val merchant: String?, val amount: Double)

    private suspend fun extractFields(
        ctx: Context,
        item: LocalReviewQueue.ReviewItem,
        stages: MutableList<AiClassificationLog.Stage>
    ): ExtractedFields? {
        // User-confirmed shots ground the model in the bank-app formats this device actually
        // sees. Failure to load (DB miss, schema migration mid-flight) collapses to zero-shot
        // — the original prompt still works, we just lose grounding.
        // Shots whose merchant is a bank/account name would teach the model to answer the bank
        // name (the prompt says to drop it), so they're skipped; over-fetch to keep 3 shots.
        val shots = try {
            ExtractionExampleDBHandler(ctx).pickShots(MAX_EXTRACT_SHOTS * 3)
                .filterNot { isUnlearnableMerchant(it.merchant) }
                .take(MAX_EXTRACT_SHOTS)
        } catch (t: Throwable) {
            Log.w(LOG_TAG, "pickShots failed; falling back to zero-shot", t)
            emptyList()
        }
        // Record what we pulled out of the example DB so the dev log shows whether a poor
        // extraction is "model failed despite good shots" or "shot pool empty / unhelpful".
        stages.add(
            AiClassificationLog.Stage(
                "shots",
                "ExtractionExampleDBHandler.pickShots(k=$MAX_EXTRACT_SHOTS)",
                describeShots(shots)
            )
        )
        // Prompt structure rationale:
        //   1. Task line in Korean — matches the live notification language and reduces the
        //      cognitive translation step the model would otherwise perform.
        //   2. Schema + rules placed BEFORE examples and the live notification. Small models
        //      anchor on the earliest instructions; putting schema last (the prior shape)
        //      meant ad-hoc parsing of the body could drift away from the required JSON.
        //   3. Examples include both Title and Body and use Korean kind labels — matching
        //      exactly the format of the live "새 알림" block below. Earlier shots only had
        //      Body, which left the model to guess whether the live Title was data or noise.
        //   4. Trailing "JSON:" cues the model to produce JSON next, similar to the
        //      few-shot pattern.
        val prompt = buildString {
            append("한국어 은행 알림에서 (분류, 가맹점, 금액)을 추출해 JSON 객체 하나만 반환하세요. ")
            append("마크다운 코드 펜스나 추가 설명 없이 JSON 한 줄만 출력합니다.\n\n")
            append("스키마:\n")
            append("{\"kind\":\"지출\"|\"수입\"|\"이체\",\"merchant\":\"<상호 문자열>\",\"amount\":<정수 KRW>}\n\n")
            append("규칙:\n")
            append("- 지출: 출금/결제/카드 사용. 수입: 입금/적립/환급. 이체: 본인 계좌 사이 이동.\n")
            append("- merchant: **현재 알림 본문에 실제로 등장하는** 가맹점 또는 거래상대방 문자열 ")
            append("(예: \"GS25 강남점\"). 은행명·카드사명·예금주명은 제거. ")
            append("본문에 가맹점/거래상대방이 명시되지 않았으면 merchant 키 자체를 생략 — 추측 금지.\n")
            append("- amount: 정수 KRW. \"12,000원\" → 12000. 본문에 명시된 숫자만 사용.\n")
            append("- 누적이용금액·잔액·이용한도는 거래금액이 아님. ")
            append("결제/승인/입금/출금 금액(흔히 제목의 \"(결제) 19,900원\")을 사용.\n")
            append("- 예시는 출력 형식만 참고할 것. 예시의 merchant/amount 값을 그대로 베끼지 말고, ")
            append("실제 값은 항상 새 알림에서만 추출한다.\n")
            append("- 정말 알 수 없는 필드만 키 자체를 생략.\n\n")
            if (shots.isNotEmpty()) {
                append("예시 — 사용자가 확정한 과거 알림과 정답 JSON:\n\n")
                for (s in shots) {
                    append("알림:\n")
                    if (s.notificationTitle.isNotBlank()) {
                        append("Title: ").append(s.notificationTitle).append('\n')
                    }
                    append("Body: ").append(s.notificationText).append('\n')
                    append("JSON: ").append(
                        JSONObject().apply {
                            put("kind", kindToKorean(s.kind))
                            put("merchant", s.merchant)
                            put("amount", s.amount)
                        }.toString()
                    ).append("\n\n")
                }
            }
            append("새 알림:\n")
            if (item.title.isNotBlank()) append("Title: ").append(item.title).append('\n')
            append("Body: ").append(item.text).append('\n')
            append("JSON:")
        }
        val response = generate(prompt)
        stages.add(AiClassificationLog.Stage("extract", prompt, response))
        if (response == null) return null
        val json = parseJson(response) ?: return null

        // Prefer Korean (what we asked for) but accept English too — the model occasionally
        // regresses to the schema literal even when the rest of the prompt is Korean.
        // An unusable kind ("_" for SC제일은행 "[출금] 40,000원 마을－홍길동") used to discard an
        // otherwise grounded extraction. The direction marker in the source decides instead.
        val kind = json.optStringOrNull("kind")?.let { parseKindLabel(it) }
            ?: kindFromDirection(item.title, item.text)?.also {
                stages.add(
                    AiClassificationLog.Stage(
                        "kind_fallback",
                        "model kind=\"${json.optStringOrNull("kind")}\" unusable",
                        "kind \"$it\" from direction marker"
                    )
                )
            }
            ?: return null
        val rawMerchant = json.optStringOrNull("merchant")?.trim()?.takeIf { it.isNotEmpty() }
        val amount = if (json.has("amount")) json.optDouble("amount", -1.0) else -1.0
        if (amount <= 0.0) return null

        // Grounding check: extracted fields must trace back to the source text.
        // Amount is mandatory — a hallucinated amount is always fatal and the item
        // is left UNPARSED for manual review.
        // Merchant is best-effort: when the AI invents a name not in the source
        // (common in non-financial or sparse notifications), we null it out rather
        // than aborting, so detectTransfer / detectPairedTransfer can still run on
        // the grounded amount.
        val haystack = "${item.title} ${item.text}"
        if (!amountAppearsInSource(amount, haystack)) {
            stages.add(
                AiClassificationLog.Stage(
                    "grounding_check",
                    "amount=${amount.toLong()} merchant=\"${rawMerchant.orEmpty()}\"",
                    "FAIL — amount=${amount.toLong()} not found in source; treating as UNPARSED"
                )
            )
            return null
        }
        val merchant: String? = if (rawMerchant == null || merchantAppearsInSource(rawMerchant, haystack)) {
            rawMerchant
        } else {
            stages.add(
                AiClassificationLog.Stage(
                    "grounding_check",
                    "merchant=\"$rawMerchant\"",
                    "merchant not found in source; nulled — amount grounded, cascade continues"
                )
            )
            null
        }

        // Fallback: when AI merchant is null (omitted or grounding-rejected), scan the source
        // text for known banking terms (이자, 배당금, 환급 …). This recovers merchant names like
        // "결산이자" that the AI misclassifies as "이체" due to few-shot contamination.
        val finalMerchant: String? = merchant ?: run {
            val found = BANKING_TERM_FALLBACK.firstOrNull { term -> haystack.contains(term) }
            if (found != null) {
                stages.add(
                    AiClassificationLog.Stage(
                        "merchant_fallback",
                        "scan for banking terms in source",
                        "found \"$found\" — using as merchant"
                    )
                )
            }
            found
        }

        return ExtractedFields(kind, finalMerchant, amount)
    }

    // -------------------- AI: similarity --------------------

    private data class MatchResult(val bestMatchEntryId: String, val confidence: Double)

    private suspend fun aiSimilarity(
        item: LocalReviewQueue.ReviewItem,
        extracted: ExtractedFields,
        candidates: List<Entry>,
        stages: MutableList<AiClassificationLog.Stage>
    ): MatchResult? {
        val candidateBlock = JSONArray().apply {
            candidates.forEach { e ->
                put(JSONObject().apply {
                    put("id", e.id)
                    put("title", e.item.orEmpty())
                    put("memo", (e.memo ?: "").take(80))
                    put("amount", e.amount ?: 0.0)
                    put("left_account", e.leftAccount.orEmpty())
                    put("right_account", e.rightAccount.orEmpty())
                })
            }
        }.toString()

        // Same restructuring rationale as the extract prompt:
        //   1. Task + schema + rules first so the model anchors on the output format before
        //      it sees any data. Small models that read instruction-then-data follow the
        //      schema more reliably than those given data first.
        //   2. Discrete confidence (high/medium/low) instead of a 0.0–1.0 score. Small
        //      on-device models calibrate ordinal labels far better than continuous values;
        //      we map back to the existing numeric thresholds at the parser boundary.
        //   3. Amount tolerance is now spelled out — earlier the candidates were pre-filtered
        //      on amount proximity but the model couldn't see that context.
        //   4. Kind label is shown in Korean to match the rest of the cascade's prompt
        //      language; candidate JSON keys stay English (id/title/amount/...) so the
        //      response's id field round-trips cleanly back into our ascii ids.
        val prompt = buildString {
            append("새 한국어 은행 알림을 가장 비슷한 과거 거래와 매칭합니다. ")
            append("매칭된 거래의 좌·우 계정을 재사용하기 위함입니다.\n\n")
            append("응답 스키마 (마크다운 코드 펜스나 설명 없이 JSON만):\n")
            append("{\"best_match_entry_id\":\"<후보 id 또는 빈 문자열>\",\"confidence\":\"high\"|\"medium\"|\"low\"}\n\n")
            append("판정 규칙 (보수적으로 — 확실하지 않으면 low 를 선택):\n")
            append("- high: 가맹점 문자열이 정확히 일치(공백/대소문자 무시 가능)하고 금액이 ±20% 이내.\n")
            append("- medium: 가맹점 토큰이 부분 일치하거나 같은 체인/브랜드이고 금액이 ±50% 이내.\n")
            append("  · 단순히 '같은 카테고리'(예: 둘 다 식비)만으로는 medium 도 부족 — low 로 답할 것.\n")
            append("- low: 위 조건을 모두 충족하지 못하거나 확신이 없는 모든 경우. ")
            append("best_match_entry_id 는 빈 문자열로.\n")
            append("- 금액이 3배 이상 다르면 high → medium, medium → low 로 한 단계 낮춤.\n\n")
            append("새 알림:\n")
            append("- 분류: ").append(kindToKorean(extracted.kind)).append('\n')
            if (!extracted.merchant.isNullOrBlank()) append("- 가맹점: ").append(extracted.merchant).append('\n')
            append("- 금액: ").append(extracted.amount.toLong()).append('\n')
            append("- 원문: ").append(item.text).append("\n\n")
            append("후보 과거 거래 (JSON 배열, 같은 형식의 id 를 그대로 응답에 사용):\n")
            append(candidateBlock).append('\n')
            append("JSON:")
        }
        val response = generate(prompt)
        stages.add(AiClassificationLog.Stage("similarity", prompt, response))
        if (response == null) return null
        val json = parseJson(response) ?: return null

        val rawId = json.optStringOrNull("best_match_entry_id") ?: return null
        // Empty string is the canonical "no match" signal we asked for; "null" / "none"
        // are common model regressions when discrete answers are pushed.
        if (rawId.isBlank()
            || rawId.equals("null", ignoreCase = true)
            || rawId.equals("none", ignoreCase = true)) return null
        // Prefer the discrete label we asked for, but fall back to a continuous score if
        // the model regressed to numeric. coerceIn keeps downstream thresholds well-defined
        // either way.
        val confidence = parseConfidenceLevel(json) ?: return null
        return MatchResult(rawId, confidence)
    }

    // -------------------- AI plumbing --------------------

    /**
     * The classifier's outside world: the account/entry/monthly-item caches owned by
     * [WimpleImpl]. Production reads the singleton; the golden-replay test swaps in fixtures.
     */
    internal interface Environment {
        fun accounts(): Collection<Account>
        fun entries(): Collection<Entry>
        fun monthlyItems(): Collection<Item>
    }

    internal object WimpleEnvironment : Environment {
        override fun accounts(): Collection<Account> = WimpleImpl.getInstance()?.cachedAccounts.orEmpty()
        override fun entries(): Collection<Entry> = WimpleImpl.getInstance()?.cachedEntries.orEmpty()
        override fun monthlyItems(): Collection<Item> =
            WimpleImpl.getInstance()?.monthlyItemDBHandler?.allItems.orEmpty()
    }

    // Test seams (issue #26 golden replay). Production values never change at runtime.
    @VisibleForTesting
    internal var environment: Environment = WimpleEnvironment
    @VisibleForTesting
    internal var modelGateway: suspend (String) -> String? = { prompt -> generateWithGeminiNano(prompt) }
    @VisibleForTesting
    internal var clock: () -> Long = { System.currentTimeMillis() }

    private suspend fun generate(prompt: String): String? = modelGateway(prompt)

    private suspend fun generateWithGeminiNano(prompt: String): String? = try {
        val model = Generation.getClient()
        val response = model.generateContent(prompt)
        response.candidates.firstOrNull()?.text
    } catch (c: CancellationException) {
        // Don't swallow cancellation as a null extract — let it propagate so the pass ends
        // cleanly instead of continuing and recording a misleading result.
        throw c
    } catch (t: Throwable) {
        Log.w(LOG_TAG, "generate failed", t)
        null
    }

    /**
     * Strip code fences and surrounding prose, then carve out the first balanced JSON object
     * substring. Models occasionally wrap output in ```json ...``` even when told not to, or
     * preface with "Here is the result:" — be defensive without trying to fix arbitrary
     * malformations.
     */
    private fun parseJson(raw: String): JSONObject? {
        val cleaned = raw
            .replace(Regex("(?i)```(?:json)?"), "")
            .replace("```", "")
            .trim()
        val start = cleaned.indexOf('{')
        val end = cleaned.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return try {
            JSONObject(cleaned.substring(start, end + 1))
        } catch (_: Exception) {
            null
        }
    }

    // -------------------- Candidate selection --------------------

    /**
     * Score entries by token overlap with the extracted merchant string and amount proximity,
     * keep the top [max] for AI similarity. The goal isn't to be the matcher — it's to keep
     * the prompt short while still including everything plausibly relevant. A merchant the
     * user has seen before will rank near the top; a totally novel merchant will surface
     * weakly-related entries that the AI can still down-weight to <0.5 confidence.
     */
    private fun pickCandidates(
        entries: Collection<Entry>,
        extracted: ExtractedFields,
        max: Int
    ): List<Entry> {
        if (entries.isEmpty()) return emptyList()
        val merchantTokens = extracted.merchant?.let { tokenize(it) }.orEmpty()
        val target = extracted.amount
        val isIncome = extracted.kind == "income"
        val isExpense = extracted.kind == "expense"
        val now = clock()

        return entries.asSequence()
            .map { e ->
                val tokens = tokenize("${e.item.orEmpty()} ${e.memo.orEmpty()}")
                val overlap = if (merchantTokens.isEmpty()) 0.0
                    else merchantTokens.intersect(tokens).size.toDouble() / merchantTokens.size
                val amount = e.amount ?: 0.0
                val amountScore = if (amount > 0.0 && target > 0.0)
                    1.0 - (abs(amount - target) / max(amount, target)).coerceIn(0.0, 1.0)
                else 0.0

                // 수입 거래는 Whooing에서 대변이 "income"이므로 수입 항목 후보 가중치
                // 지출 거래는 차변이 "expenses"이므로 지출 항목 후보 가중치
                val kindBonus = if (isIncome) {
                    if (e.rightAccount == "income" || e.leftAccount == "income") 0.5 else -0.5
                } else if (isExpense) {
                    if (e.leftAccount == "expenses" || e.rightAccount == "expenses") 0.2 else -0.2
                } else 0.0

                e to (overlap * 0.7 + amountScore * 0.3 + kindBonus + recencyBonus(e.date, now))
            }
            .filter { if (isIncome) it.second > 0.0 else true }
            .sortedByDescending { it.second }
            .take(max)
            .map { it.first }
            .toList()
    }

    /**
     * Small tie-breaker that favors recent entries now that the cache holds 3 months:
     * +0.1 within 30 days, fading linearly to 0 at 90 days. Kept well below the merchant
     * overlap weight so an older exact-merchant match still beats a recent unrelated one.
     */
    internal fun recencyBonus(entryDate: Long?, now: Long): Double {
        if (entryDate == null || entryDate <= 0L) return 0.0
        val days = (now - entryDate).toDouble() / (24 * 60 * 60 * 1000)
        return when {
            days <= 30.0 -> 0.1
            days >= 90.0 -> 0.0
            else -> 0.1 * (90.0 - days) / 60.0
        }
    }

    private fun tokenize(s: String): Set<String> =
        s.lowercase().split(Regex("[\\s,.()/\\-]+")).filter { it.length >= 2 }.toSet()

    // -------------------- Stage logging helpers --------------------
    //
    // The dev AI log surfaces every stage of the cascade. AI stages already self-record
    // (extract / similarity); these helpers format the DB-side stages (shots pulled from
    // ExtractionExampleDBHandler, mapping_lookup against MerchantMappingDBHandler, candidate
    // selection from cached entries) so the on-device log reads as a complete trace.

    private fun describeShots(shots: List<ExtractionExampleDBHandler.Example>): String {
        if (shots.isEmpty()) return "0 shots — zero-shot fallback (DB empty or pickShots failed)"
        return buildString {
            append(shots.size).append(" shots:\n")
            for (s in shots) {
                append("- [").append(s.kind).append("] hit=").append(s.hitCount)
                    .append(" merchant=").append(s.merchant)
                    .append(" amount=").append(s.amount).append('\n')
                if (s.notificationTitle.isNotBlank()) {
                    append("  title=").append(s.notificationTitle.take(60).replace('\n', ' '))
                    append('\n')
                }
                append("  body=").append(s.notificationText.take(80).replace('\n', ' '))
                if (s.notificationText.length > 80) append('…')
                append('\n')
            }
        }
    }

    private fun describeMappingLookup(
        extracted: ExtractedFields,
        mapping: MerchantMappingDBHandler.Mapping?,
        lAcc: Account?,
        rAcc: Account?
    ): String {
        if (mapping == null) return "MISS — falling back to AI similarity"
        val outcome = when {
            lAcc != null && rAcc != null -> "BOTH ACCOUNTS LIVE → READY (state short-circuits AI)"
            lAcc == null && rAcc == null -> "BOTH ACCOUNTS STALE → falling back to AI similarity"
            lAcc == null -> "LEFT ACCOUNT STALE → falling back to AI similarity"
            else -> "RIGHT ACCOUNT STALE → falling back to AI similarity"
        }
        return buildString {
            append("HIT (hit_count=").append(mapping.hitCount)
                .append(", last_used=").append(mapping.lastUsed).append(")\n")
            append("  l=").append(mapping.lAccountType).append('/').append(mapping.lAccountId).append('\n')
            append("  r=").append(mapping.rAccountType).append('/').append(mapping.rAccountId).append('\n')
            append(outcome)
        }
    }

    private fun describeCandidates(
        poolSize: Int,
        candidates: List<Entry>
    ): String {
        if (candidates.isEmpty()) {
            return "0 candidates from pool of $poolSize — UNPARSED (similarity skipped)"
        }
        return buildString {
            append(candidates.size).append(" candidates from pool of ").append(poolSize).append(":\n")
            val previewLimit = 5
            for ((idx, e) in candidates.withIndex()) {
                if (idx >= previewLimit) {
                    append("  … (+").append(candidates.size - previewLimit).append(" more)\n")
                    break
                }
                append("- ").append(e.id).append(" | ")
                    .append((e.item.orEmpty()).take(40)).append(" | ")
                    .append(e.amount?.toLong() ?: 0L).append(" | ")
                    .append(e.leftAccount.orEmpty()).append(" → ").append(e.rightAccount.orEmpty())
                    .append('\n')
            }
        }
    }

    // optString returns "" for missing keys, which collides with legitimately empty values;
    // use this to disambiguate.
    private fun JSONObject.optStringOrNull(key: String): String? =
        if (has(key) && !isNull(key)) optString(key) else null

    /**
     * Resolve the similarity prompt's confidence field to a Double. The prompt asks for
     * "high" / "medium" / "low" — those are the well-calibrated path. If the model regressed
     * and returned a number we accept that too (clamped to 0..1) so a noisy run still
     * produces a usable result rather than UNPARSED. Returns null when the field is missing
     * or unrecognized so the caller can treat the row as a parse failure.
     */
    private fun parseConfidenceLevel(json: JSONObject): Double? {
        val raw = json.opt("confidence") ?: return null
        if (raw is Number) return raw.toDouble().coerceIn(0.0, 1.0)
        val label = raw.toString().trim().lowercase()
        return when (label) {
            "high" -> CONFIDENCE_HIGH
            "medium", "med" -> CONFIDENCE_MEDIUM
            "low" -> CONFIDENCE_LOW
            else -> label.toDoubleOrNull()?.coerceIn(0.0, 1.0)
        }
    }
}
