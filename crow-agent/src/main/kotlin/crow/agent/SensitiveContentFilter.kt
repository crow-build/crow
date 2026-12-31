package crow.agent

/**
 * Controls whether [SensitiveContentFilter] redacts high-risk sensitive tokens (2FA codes, money
 * amounts/account tails in financial alerts, card numbers, and raw credentials) before external
 * content is persisted or sent to a model provider (`RAVEN-R8.md` §2.1).
 *
 * Text typed directly by the person is never filtered in either mode.
 */
public enum class SensitiveFilterMode {
    /** Default: filters untrusted external inputs, tainted timer payloads, and untrusted tool outputs. */
    ExternalOnly,

    /** Disables automatic sensitive-content redaction (user opt-out in Settings). */
    Off,
}

/**
 * Category of sensitive token removed by [SensitiveContentFilter] (`RAVEN-R8.md` §2.1, review
 * decision 4).
 */
public enum class HiddenItemKind {
    /** One-time passcodes and 2FA/MFA verification codes (`[hidden:2fa-code]`). */
    OtpCode,

    /** Amounts, balances, and account/card tails in financial alerts (`[hidden:amount]` / `[hidden:account]`). */
    MoneyAmount,

    /** 13–19 digit Luhn-valid payment card numbers (`[hidden:card-number]`). */
    CardNumber,

    /** PEM private-key blocks and high-confidence API/access token prefixes (`[hidden:credential]`). */
    RawCredential,
}

/**
 * Count of sensitive tokens of a given [kind] redacted from an input (`RAVEN-R8.md` §2.1).
 *
 * Records only the category and count — matched plaintext is never stored or logged.
 */
public data class HiddenItem(
    /** Kind of sensitive content hidden. */
    val kind: HiddenItemKind,
    /** Positive number of matched tokens replaced. */
    val count: Int,
) {
    init {
        require(count > 0) { "HiddenItem count must be positive, was $count" }
    }
}

/**
 * Result of running [SensitiveContentFilter.filter] on an external text input (`RAVEN-R8.md` §2.1).
 *
 * @property text Filtered text with sensitive tokens replaced by `[hidden:...]` placeholders.
 * @property hiddenItems Aggregated counts of redacted items by [HiddenItemKind] (never plaintext).
 */
public data class SensitiveFilterResult(
    val text: String,
    val hiddenItems: List<HiddenItem> = emptyList(),
)

/**
 * Deterministic, pure-JVM, linear-time sensitive-input filter (`RAVEN-R8.md` §2.1, review decision 4).
 *
 * Redacts OTP/2FA codes, financial amounts/balances/account tails, Luhn-valid card numbers, and
 * raw credentials (PEM private keys and known API token prefixes) before external content enters
 * durable logs, quarantined readers, or outbound model requests. Matched plaintext is never
 * retained or logged; callers receive only the rewritten text and [HiddenItem] counts. Web search
 * results ([TaintSources.WEB_SEARCH]) are public, so they keep their amounts; the rest still applies.
 *
 * Every detection pass runs in strictly linear time `O(n)` with zero catastrophic backtracking and
 * is idempotent: filtering already-filtered output produces identical text with no new hidden items.
 */
public object SensitiveContentFilter {
    /** Replacement placeholder for redacted OTP / 2FA codes. */
    public const val TOKEN_OTP_CODE: String = "[hidden:2fa-code]"

    /** Replacement placeholder for redacted monetary amounts and balances. */
    public const val TOKEN_AMOUNT: String = "[hidden:amount]"

    /** Replacement placeholder for redacted account numbers, IBANs, routing numbers, CVVs, and card tails. */
    public const val TOKEN_ACCOUNT: String = "[hidden:account]"

    /** Replacement placeholder for redacted Luhn-valid payment card numbers. */
    public const val TOKEN_CARD_NUMBER: String = "[hidden:card-number]"

    /** Replacement placeholder for redacted PEM private keys and raw API/access credentials. */
    public const val TOKEN_CREDENTIAL: String = "[hidden:credential]"

    private const val OTP_KEYWORD_WINDOW_CHARS = 64
    private const val MIN_TOKEN_CREDENTIAL_LENGTH = 20
    private const val MAX_PEM_HEADER_LABEL_LENGTH = 40

    private val PLACEHOLDER_REGEX =
        Regex("""\[hidden:(?:2fa-code|amount|account|card-number|credential)]""")

    // --- Raw credentials ----------------------------------------------------------------------

    private const val PEM_BEGIN_PREFIX = "-----BEGIN "
    private const val PEM_END_PREFIX = "-----END "
    private const val PEM_KEY_SUFFIX = "PRIVATE KEY-----"

    private val API_TOKEN_REGEX =
        Regex(
            """(?<![A-Za-z0-9_])(?:sk-or-|sk-proj-|sk-ant-|sk-|ghp_|github_pat_|AIza|AKIA|xoxb-|xoxp-)[A-Za-z0-9_\-]+"""
        )

    // --- Financial context & MoneyAmount ------------------------------------------------------

    private val FINANCIAL_SOURCE_HINTS =
        listOf(
            "bank",
            "chase",
            "wellsfargo",
            "bofa",
            "citi",
            "capitalone",
            "amex",
            "americanexpress",
            "discover",
            "usbank",
            "pnc",
            "hsbc",
            "barclays",
            "monzo",
            "revolut",
            "wise",
            "transferwise",
            "nubank",
            "paypal",
            "venmo",
            "cashapp",
            "squareup.cash",
            "zelle",
            "stripe",
            "coinbase",
            "binance",
            "robinhood",
            "schwab",
            "fidelity",
            "vanguard",
            "mellat",
            "melli",
            "saderat",
            "tejarat",
            "sepah",
            "saman",
            "pasargad",
            "parsian",
            "blubank",
            "shaparak",
            "sadad",
        )

    private val STRONG_FINANCIAL_PHRASE_REGEX =
        Regex(
            """(?i)\b(?:debited|credited|wire\s+transfer|account\s+balance|available\s+balance|current\s+balance|remaining\s+balance|ending\s+balance|card\s+ending|account\s+ending|acct\s+ending|iban|routing\s+number|sort\s+code|cvv2?|cvc|atm\s+withdrawal|direct\s+deposit)\b""" +
                """|(?:مانده\s+حساب|موجودی|برداشت|واریز|انتقال\s+وجه|شماره\s+حساب|شماره\s+کارت|شبا|الرصید|سحب|ایداع|تحویل\s+بنکی|رقم\s+الحساب)"""
        )

    private val WEAK_FINANCIAL_KEYWORD_REGEX =
        Regex(
            """(?i)\b(?:balance|withdrawal|withdrawn|deposit|deposited|charged|payment|transfer|account|acct)\b""" +
                """|(?:حساب|کارت|مبلغ|البطاقه|البطاقة|حسابک)"""
        )

    private val CURRENCY_MARKER_REGEX =
        Regex(
            """(?:US\$|CA\$|A\$|C\$|NZ\$|HK\$|S\$|[$€£¥₹₽₩₺₴₦₪₫₱฿])""" +
                """|(?<![A-Za-z])(?:USD|EUR|GBP|CAD|AUD|JPY|INR|AED|SAR|QAR|KWD|BHD|OMR|TRY|IRR|IRT|CHF|TL)(?![A-Za-z])""" +
                """|(?:ریال|ريال|تومان|تومن|درهم|دينار|دولار|يورو)"""
        )

    // IBAN: compact (e.g. DE89370400440532013000) or 4-char space-separated groups.
    private val IBAN_REGEX =
        Regex(
            """(?<![A-Za-z0-9])[A-Z]{2}[0-9]{2}(?:(?: [A-Z0-9]{4}){3,7}(?: [A-Z0-9]{1,4})?|[A-Z0-9]{11,30})(?![A-Za-z0-9])"""
        )

    // Masked card/account numbers: ****4242, •••• 4242, XXXX-1234, 6037****1234, 4111-****-****-1234.
    private val MASKED_ACCOUNT_REGEX =
        Regex(
            """(?<![A-Za-z0-9۰-۹٠-٩])(?:[0-9۰-۹٠-٩]{4,6}[- ]?)?(?:[*•xX]{2,4}[- ]?){1,3}[0-9۰-۹٠-٩]{3,6}(?![0-9۰-۹٠-٩])"""
        )

    // Labeled account / card tail / routing / CVV: captures ONLY the value in group 1.
    private val LABELED_ACCOUNT_REGEX =
        Regex(
            """(?i)(?:\b(?:(?:account|acct|card)(?:[ \t]+(?:ending(?:[ \t]+in)?|number|no\.?|#))?|ending[ \t]+in|routing(?:[ \t]+(?:number|no\.?|#))?|sort[ \t]+code|iban|cvv2?|cvc)\b|(?:شماره[ \t]+)?(?:حساب|کارت|شبا)|(?:رقم[ \t]+)?(?:الحساب|حساب[كک]|حساب|البطاقة|بطاقت[كک])(?:[ \t]+المنته[يی][ \t]+بـ?)?)[ \t]*[:#.\-]?[ \t]{0,3}([0-9۰-۹٠-٩]{3,24}(?:-[0-9۰-۹٠-٩]{2,8}){0,3})(?![0-9۰-۹٠-٩])"""
        )

    // Currency-prefixed amount: $450.00, USD 1,200.50, €99,95, -£42.10.
    private val PREFIX_CURRENCY_AMOUNT_REGEX =
        Regex(
            """(?:[+-][ ]?)?(?:US\$|CA\$|A\$|C\$|NZ\$|HK\$|S\$|[$€£¥₹₽₩₺₴₦₪₫₱฿]|(?<![A-Za-z])(?:USD|EUR|GBP|CAD|AUD|JPY|INR|AED|SAR|QAR|KWD|BHD|OMR|TRY|IRR|IRT|CHF|TL)(?![A-Za-z]))[ ]?[+-]?[0-9۰-۹٠-٩]+(?:[,.\u066C\u066B][0-9۰-۹٠-٩]+)*(?![0-9۰-۹٠-٩])"""
        )

    // Currency-suffixed amount: 450.00 USD, 500,000 ریال, 250 تومان, 500 SAR, 120€.
    private val SUFFIX_CURRENCY_AMOUNT_REGEX =
        Regex(
            """(?<![A-Za-z0-9۰-۹٠-٩])[+-]?[0-9۰-۹٠-٩]+(?:[,.\u066C\u066B][0-9۰-۹٠-٩]+)*[ ]?(?:[$€£¥₹₽₩₺]|(?i:USD|EUR|GBP|CAD|AUD|JPY|INR|AED|SAR|QAR|KWD|BHD|OMR|TRY|IRR|IRT|CHF|TL|dollars?|euros?|pounds?)(?![A-Za-z])|(?:ریال|ريال|تومان|تومن|درهم|دينار|دولار|يورو))"""
        )

    // Bare number immediately following a financial amount/balance keyword: captures ONLY the number in group 1.
    private val LABELED_BARE_AMOUNT_REGEX =
        Regex(
            """(?i)(?:\b(?:balance|amount|debited|credited|withdrawn|withdrawal|deposited|deposit|charged|payment|transfer)\b|(?:مانده(?:[ \t]+حساب)?|موجود[يی]|مبلغ|برداشت|وار[يی]ز|الرص[يی]د(?:[ \t]+المتاح)?|المبلغ|سحب|[إا][يی]داع))[ \t]{0,3}(?:(?:is|of|for|:|=)[ \t]{0,3})?([+-]?[0-9۰-۹٠-٩]+(?:[,.\u066C\u066B][0-9۰-۹٠-٩]+)*)(?![0-9۰-۹٠-٩])"""
        )

    // --- OTP / 2FA codes ----------------------------------------------------------------------

    // Matched against a 1-to-1 length-preserving normalized copy (lowercase, Arabic ي/ك/أ/إ/آ -> ی/ک/ا, ZWNJ -> space).
    private val OTP_KEYWORD_REGEX =
        Regex(
            """\b(?:verification\s+code|verify\s+code|security\s+code|one[- ]time|otp|2fa|mfa|passcode|login\s+code|sign[- ]?in\s+code|auth(?:entication)?\s+code|confirm(?:ation)?\s+code|access\s+code|recovery\s+code|pin\s+code|verification\s+pin|temporary\s+code|doğrulama\s+kodu|dogrulama\s+kodu|güvenlik\s+kodu|guvenlik\s+kodu|onay\s+kodu|giriş\s+kodu|giris\s+kodu|tek\s+kullanımlık|tek\s+kullanimlik)\b""" +
                """|(?:کد\s+تایید|کد\s+ورود|رمز\s+یک\s*بار\s+مصرف|رمز\s+پویا|رمز\s+دوم|کد\s+فعال\s*سازی|کد\s+امنیتی|کد\s+احراز|رمز\s+التحقق|کود\s+التحقق|رمز\s+التاکید|کود\s+التاکید|رمز\s+الامان|کود\s+الامان|رمز\s+الدخول|کلمه\s+المرور\s+لمره\s+واحده|کلمة\s+المرور\s+لمرة\s+واحدة)"""
        )

    // Candidate OTP tokens: G-123456, 123-456 / 1234-5678, 4-8 digits, or 6-8 uppercase alphanumeric (checked for >=1 letter + >=1 digit).
    private val OTP_CANDIDATE_REGEX =
        Regex(
            """(?<![A-Za-z0-9۰-۹٠-٩])(?:G-[0-9۰-۹٠-٩]{4,8}|[0-9۰-۹٠-٩]{3}-[0-9۰-۹٠-٩]{3}|[0-9۰-۹٠-٩]{4}-[0-9۰-۹٠-٩]{4}|[0-9۰-۹٠-٩]{4,8}|[A-Z0-9]{6,8})(?![A-Za-z0-9۰-۹٠-٩])"""
        )

    /**
     * Filters sensitive tokens out of [text] according to [mode] and optional origin [source].
     *
     * When [mode] is [SensitiveFilterMode.Off] or [text] is empty, returns [text] untouched with an
     * empty [SensitiveFilterResult.hiddenItems] list.
     */
    public fun filter(
        text: String,
        source: String? = null,
        mode: SensitiveFilterMode = SensitiveFilterMode.ExternalOnly,
    ): SensitiveFilterResult {
        if (mode == SensitiveFilterMode.Off || text.isEmpty()) {
            return SensitiveFilterResult(text = text, hiddenItems = emptyList())
        }

        val counts = IntArray(HiddenItemKind.entries.size)
        var current = text

        // 1. Raw credentials first (PEM blocks & API tokens can be long; replacing them first
        //    prevents other rules from partially matching digits inside tokens and ensures
        //    idempotence for downstream proximity windows).
        val (afterPem, pemCount) = redactPemBlocks(current)
        current = afterPem
        counts[HiddenItemKind.RawCredential.ordinal] += pemCount

        val (afterTokens, tokenCount) = redactApiTokens(current)
        current = afterTokens
        counts[HiddenItemKind.RawCredential.ordinal] += tokenCount

        // 2. Luhn-valid payment card numbers (13–19 digits with optional single spaces/dashes).
        val (afterCards, cardCount) = redactCardNumbers(current)
        current = afterCards
        counts[HiddenItemKind.CardNumber.ordinal] += cardCount

        // 3. Financial amounts, balances, and account/card tails (Review decision 4: hide numbers,
        //    keep the surrounding alert text readable).
        if (isFinancialContext(current, source)) {
            val (afterMoney, moneyCount) = redactFinancialNumbers(current)
            current = afterMoney
            counts[HiddenItemKind.MoneyAmount.ordinal] += moneyCount
        }

        // 4. OTP / 2FA codes near English/Persian/Arabic/Turkish OTP keywords.
        val (afterOtp, otpCount) = redactOtpCodes(current)
        current = afterOtp
        counts[HiddenItemKind.OtpCode.ordinal] += otpCount

        val hidden =
            HiddenItemKind.entries.mapNotNull { kind ->
                val c = counts[kind.ordinal]
                if (c > 0) HiddenItem(kind, c) else null
            }
        return SensitiveFilterResult(text = current, hiddenItems = hidden)
    }

    /**
     * Merges [items] by [HiddenItemKind], summing counts and returning results in deterministic
     * enum declaration order.
     */
    public fun mergeHiddenItems(items: Iterable<HiddenItem>): List<HiddenItem> {
        val counts = IntArray(HiddenItemKind.entries.size)
        for (item in items) {
            counts[item.kind.ordinal] += item.count
        }
        return HiddenItemKind.entries.mapNotNull { kind ->
            val c = counts[kind.ordinal]
            if (c > 0) HiddenItem(kind, c) else null
        }
    }

    // --- Pass 1: Raw credentials --------------------------------------------------------------

    private fun redactPemBlocks(text: String): Pair<String, Int> {
        if (!text.contains(PEM_BEGIN_PREFIX) || !text.contains(PEM_END_PREFIX)) {
            return text to 0
        }
        val out = StringBuilder(text.length)
        var cursor = 0
        var count = 0
        var searchFrom = 0
        while (searchFrom < text.length) {
            val beginStart = text.indexOf(PEM_BEGIN_PREFIX, searchFrom)
            if (beginStart < 0) break
            val beginEnd = matchPemLineEnd(text, beginStart, PEM_BEGIN_PREFIX)
            if (beginEnd < 0) {
                searchFrom = beginStart + PEM_BEGIN_PREFIX.length
                continue
            }
            // Find the earliest valid END line after beginEnd.
            val endMatch = findNextPemEnd(text, beginEnd)
            if (endMatch == null) {
                // No valid END marker remains anywhere in text -> stop immediately (O(n)).
                break
            }
            val (endStart, endEnd) = endMatch
            // If another valid BEGIN occurs before endStart, treat the earlier BEGIN as unclosed
            // so benign text between them is not swallowed.
            val nextBegin = text.indexOf(PEM_BEGIN_PREFIX, beginEnd)
            if (nextBegin in beginEnd until endStart && matchPemLineEnd(text, nextBegin, PEM_BEGIN_PREFIX) >= 0) {
                searchFrom = nextBegin
                continue
            }
            out.append(text, cursor, beginStart)
            out.append(TOKEN_CREDENTIAL)
            count++
            cursor = endEnd
            searchFrom = endEnd
        }
        if (count == 0) return text to 0
        out.append(text, cursor, text.length)
        return out.toString() to count
    }

    private fun matchPemLineEnd(text: String, start: Int, prefix: String): Int {
        var i = start + prefix.length
        val labelLimit = minOf(text.length, i + MAX_PEM_HEADER_LABEL_LENGTH)
        while (i < labelLimit) {
            if (text.regionMatches(i, PEM_KEY_SUFFIX, 0, PEM_KEY_SUFFIX.length)) {
                return i + PEM_KEY_SUFFIX.length
            }
            val ch = text[i]
            val validLabelChar = (ch in 'A'..'Z') || (ch in '0'..'9') || ch == ' '
            if (!validLabelChar) return -1
            i++
        }
        return -1
    }

    private fun findNextPemEnd(text: String, fromIndex: Int): Pair<Int, Int>? {
        var pos = fromIndex
        while (pos < text.length) {
            val idx = text.indexOf(PEM_END_PREFIX, pos)
            if (idx < 0) return null
            val end = matchPemLineEnd(text, idx, PEM_END_PREFIX)
            if (end >= 0) return idx to end
            pos = idx + PEM_END_PREFIX.length
        }
        return null
    }

    private fun redactApiTokens(text: String): Pair<String, Int> {
        val protectedSpans = findPlaceholderSpans(text)
        var count = 0
        val out = StringBuilder(text.length)
        var cursor = 0
        for (match in API_TOKEN_REGEX.findAll(text)) {
            val start = match.range.first
            val end = match.range.last + 1
            if (overlapsAny(start, end, protectedSpans)) continue
            if (end - start < MIN_TOKEN_CREDENTIAL_LENGTH) continue
            out.append(text, cursor, start)
            out.append(TOKEN_CREDENTIAL)
            count++
            cursor = end
        }
        if (count == 0) return text to 0
        out.append(text, cursor, text.length)
        return out.toString() to count
    }

    // --- Pass 2: Luhn-valid payment card numbers ----------------------------------------------

    private class DigitRun(val start: Int, val end: Int) {
        val length: Int
            get() = end - start
    }

    private fun redactCardNumbers(text: String): Pair<String, Int> {
        val protectedSpans = findPlaceholderSpans(text)
        val runs = ArrayList<DigitRun>()
        var i = 0
        while (i < text.length) {
            if (digitValue(text[i]) >= 0) {
                val start = i
                i++
                while (i < text.length && digitValue(text[i]) >= 0) i++
                if (!overlapsAny(start, i, protectedSpans)) {
                    runs += DigitRun(start, i)
                }
            } else {
                i++
            }
        }
        if (runs.isEmpty()) return text to 0

        val digitsBuf = IntArray(19)
        val matches = ArrayList<IntRange>()
        var k = 0
        while (k < runs.size) {
            val first = runs[k]
            // Single continuous digit run.
            if (first.length > 19) {
                k++
                continue
            }
            if (first.length >= 13) {
                fillDigits(text, first.start, first.end, digitsBuf, 0)
                if (passesLuhn(digitsBuf, first.length)) {
                    matches += first.start until first.end
                    k++
                    continue
                }
            }
            // Grouped card number: up to 5 runs joined by a single consistent ' ' or '-'.
            // First group must have >= 3 digits to avoid false positives on short space-separated lists.
            if (first.length < 3) {
                k++
                continue
            }
            var totalDigits = first.length
            fillDigits(text, first.start, first.end, digitsBuf, 0)
            var expectedSep: Char? = null
            var bestEndRun = -1
            var m = k + 1
            while (m < runs.size && m - k < 5) {
                val prev = runs[m - 1]
                val curr = runs[m]
                if (curr.start - prev.end != 1) break
                val sep = text[prev.end]
                if (sep != ' ' && sep != '-') break
                if (expectedSep == null) {
                    expectedSep = sep
                } else if (sep != expectedSep) {
                    break
                }
                // Non-final groups must have >= 3 digits; check previous group if m > k + 1.
                if (m > k + 1 && prev.length < 3) break
                if (totalDigits + curr.length > 19) break
                fillDigits(text, curr.start, curr.end, digitsBuf, totalDigits)
                totalDigits += curr.length
                if (totalDigits >= 13 && passesLuhn(digitsBuf, totalDigits)) {
                    bestEndRun = m
                }
                m++
            }
            if (bestEndRun >= 0) {
                matches += first.start until runs[bestEndRun].end
                k = bestEndRun + 1
            } else {
                k++
            }
        }

        if (matches.isEmpty()) return text to 0
        val out = StringBuilder(text.length)
        var cursor = 0
        for (range in matches) {
            out.append(text, cursor, range.first)
            out.append(TOKEN_CARD_NUMBER)
            cursor = range.last + 1
        }
        out.append(text, cursor, text.length)
        return out.toString() to matches.size
    }

    private fun fillDigits(text: String, start: Int, end: Int, dest: IntArray, destOffset: Int) {
        var outIdx = destOffset
        for (idx in start until end) {
            dest[outIdx++] = digitValue(text[idx])
        }
    }

    internal fun passesLuhn(digits: IntArray, count: Int): Boolean {
        if (count < 13 || count > 19) return false
        var allZero = true
        var sum = 0
        var doubleIt = false
        for (idx in count - 1 downTo 0) {
            var d = digits[idx]
            if (d != 0) allZero = false
            if (doubleIt) {
                d *= 2
                if (d > 9) d -= 9
            }
            sum += d
            doubleIt = !doubleIt
        }
        return !allZero && sum % 10 == 0
    }

    // --- Pass 3: Financial amounts, balances, and account/card tails --------------------------

    private fun isFinancialContext(text: String, source: String?): Boolean {
        // This pass keeps the person's own bank alerts from a model. A search reads public pages,
        // where the amounts are prices, rates and fees: often the very thing they asked for.
        if (source == TaintSources.WEB_SEARCH) return false
        if (source != null) {
            val lowerSource = source.lowercase()
            if (FINANCIAL_SOURCE_HINTS.any { it in lowerSource }) return true
        }
        val normalized = normalizeForKeywordMatch(text)
        if (STRONG_FINANCIAL_PHRASE_REGEX.containsMatchIn(normalized)) return true
        return WEAK_FINANCIAL_KEYWORD_REGEX.containsMatchIn(normalized) &&
            CURRENCY_MARKER_REGEX.containsMatchIn(text)
    }

    private fun redactFinancialNumbers(text: String): Pair<String, Int> {
        var current = text
        var count = 0

        // 3a. Account / card tails / IBAN / routing / CVV -> [hidden:account]
        val (afterIban, ibanCount) = replaceFullMatches(current, IBAN_REGEX, TOKEN_ACCOUNT)
        current = afterIban
        count += ibanCount

        val (afterMasked, maskedCount) = replaceFullMatches(current, MASKED_ACCOUNT_REGEX, TOKEN_ACCOUNT)
        current = afterMasked
        count += maskedCount

        val (afterLabeledAcct, acctCount) = replaceGroup1Matches(current, LABELED_ACCOUNT_REGEX, TOKEN_ACCOUNT)
        current = afterLabeledAcct
        count += acctCount

        // 3b. Monetary amounts and balances -> [hidden:amount]
        val (afterPrefixCurr, prefixCount) =
            replaceFullMatches(current, PREFIX_CURRENCY_AMOUNT_REGEX, TOKEN_AMOUNT)
        current = afterPrefixCurr
        count += prefixCount

        val (afterSuffixCurr, suffixCount) =
            replaceFullMatches(current, SUFFIX_CURRENCY_AMOUNT_REGEX, TOKEN_AMOUNT)
        current = afterSuffixCurr
        count += suffixCount

        val (afterBareAmt, bareCount) =
            replaceGroup1Matches(current, LABELED_BARE_AMOUNT_REGEX, TOKEN_AMOUNT) { start, end, str ->
                !looksLikeDateOrTimeToken(str, start, end)
            }
        current = afterBareAmt
        count += bareCount

        return current to count
    }

    private fun replaceFullMatches(
        text: String,
        regex: Regex,
        replacement: String,
    ): Pair<String, Int> {
        val protectedSpans = findPlaceholderSpans(text)
        var count = 0
        val out = StringBuilder(text.length)
        var cursor = 0
        for (match in regex.findAll(text)) {
            val start = match.range.first
            val end = match.range.last + 1
            if (start < cursor || overlapsAny(start, end, protectedSpans)) continue
            out.append(text, cursor, start)
            out.append(replacement)
            count++
            cursor = end
        }
        if (count == 0) return text to 0
        out.append(text, cursor, text.length)
        return out.toString() to count
    }

    private fun replaceGroup1Matches(
        text: String,
        regex: Regex,
        replacement: String,
        accept: (start: Int, end: Int, text: String) -> Boolean = { _, _, _ -> true },
    ): Pair<String, Int> {
        val protectedSpans = findPlaceholderSpans(text)
        var count = 0
        val out = StringBuilder(text.length)
        var cursor = 0
        for (match in regex.findAll(text)) {
            val g1 = match.groups[1] ?: continue
            val start = g1.range.first
            val end = g1.range.last + 1
            if (start < cursor || overlapsAny(start, end, protectedSpans)) continue
            if (!accept(start, end, text)) continue
            out.append(text, cursor, start)
            out.append(replacement)
            count++
            cursor = end
        }
        if (count == 0) return text to 0
        out.append(text, cursor, text.length)
        return out.toString() to count
    }

    // --- Pass 4: OTP / 2FA codes --------------------------------------------------------------

    private fun redactOtpCodes(text: String): Pair<String, Int> {
        val normalized = normalizeForKeywordMatch(text)
        val keywordRanges = ArrayList<IntRange>()
        for (m in OTP_KEYWORD_REGEX.findAll(normalized)) {
            keywordRanges += m.range
        }
        if (keywordRanges.isEmpty()) return text to 0

        val protectedSpans = findPlaceholderSpans(text)
        val matches = ArrayList<IntRange>()
        var kwIdx = 0
        for (candidate in OTP_CANDIDATE_REGEX.findAll(text)) {
            val start = candidate.range.first
            val end = candidate.range.last + 1
            if (overlapsAny(start, end, protectedSpans)) continue
            val token = candidate.value
            if (!isValidOtpToken(token, text, start, end)) continue

            // Two-pointer check over sorted keyword ranges: strictly O(keywords + candidates).
            while (kwIdx < keywordRanges.size && keywordRanges[kwIdx].last + 1 + OTP_KEYWORD_WINDOW_CHARS < start) {
                kwIdx++
            }
            var near = false
            var j = kwIdx
            while (j < keywordRanges.size) {
                val kw = keywordRanges[j]
                val kwStart = kw.first
                val kwEnd = kw.last + 1
                if (kwStart > end + OTP_KEYWORD_WINDOW_CHARS) break
                val distAfter = start - kwEnd
                val distBefore = kwStart - end
                if (
                    (start >= kwEnd && distAfter <= OTP_KEYWORD_WINDOW_CHARS) ||
                        (kwStart >= end && distBefore <= OTP_KEYWORD_WINDOW_CHARS)
                ) {
                    near = true
                    break
                }
                j++
            }
            if (near) {
                matches += start until end
            }
        }

        if (matches.isEmpty()) return text to 0
        val out = StringBuilder(text.length)
        var cursor = 0
        for (range in matches) {
            out.append(text, cursor, range.first)
            out.append(TOKEN_OTP_CODE)
            cursor = range.last + 1
        }
        out.append(text, cursor, text.length)
        return out.toString() to matches.size
    }

    private fun isValidOtpToken(token: String, text: String, start: Int, end: Int): Boolean {
        // Explicit Google format: G-123456.
        if (token.startsWith("G-")) {
            return end >= text.length || text[end] != '-'
        }
        // Hyphenated code format: 123-456 or 1234-5678 (must not be part of a longer phone/date chain).
        if ('-' in token) {
            val prevIsDash = start > 0 && text[start - 1] == '-'
            val nextIsDash = end < text.length && text[end] == '-'
            return !prevIsDash && !nextIsDash
        }
        // Pure digit code (4-8 digits in ASCII, Persian, or Arabic-Indic).
        var allDigits = true
        var hasUpperLetter = false
        var hasAsciiDigit = false
        for (ch in token) {
            if (digitValue(ch) >= 0) {
                if (ch in '0'..'9') hasAsciiDigit = true
            } else {
                allDigits = false
                if (ch in 'A'..'Z') hasUpperLetter = true
            }
        }
        if (allDigits) {
            if (looksLikeDateOrTimeToken(text, start, end)) return false
            // Avoid redacting segments of hyphenated phone numbers like 123-456-7890.
            if (start >= 2 && text[start - 1] == '-' && digitValue(text[start - 2]) >= 0) return false
            if (end + 1 < text.length && text[end] == '-' && digitValue(text[end + 1]) >= 0) return false
            return true
        }
        // 6-8 char uppercase alphanumeric code: must contain at least one letter AND one digit so
        // plain ALL-CAPS words like "WARNING" or "SECURITY" never false-positive.
        return token.length in 6..8 && hasUpperLetter && hasAsciiDigit
    }

    private fun looksLikeDateOrTimeToken(text: String, start: Int, end: Int): Boolean {
        val prev = if (start > 0) text[start - 1] else '\u0000'
        val next = if (end < text.length) text[end] else '\u0000'
        // Time component adjacent to colon with a digit on the other side (e.g. 14:30:00).
        if (prev == ':' && start >= 2 && digitValue(text[start - 2]) >= 0) return true
        if (next == ':' && end + 1 < text.length && digitValue(text[end + 1]) >= 0) return true
        // Date with slashes (e.g. 2026/12/08 or 12/08/2026).
        if (prev == '/' && start >= 2 && digitValue(text[start - 2]) >= 0) return true
        if (next == '/' && end + 1 < text.length && digitValue(text[end + 1]) >= 0) return true
        // ISO date year prefix: YYYY-MM-DD (4 digits followed by -DD-DD).
        if (
            end - start == 4 &&
                end + 5 < text.length &&
                text[end] == '-' &&
                digitValue(text[end + 1]) >= 0 &&
                digitValue(text[end + 2]) >= 0 &&
                text[end + 3] == '-' &&
                digitValue(text[end + 4]) >= 0 &&
                digitValue(text[end + 5]) >= 0
        ) {
            return true
        }
        return false
    }

    // --- Shared helpers -----------------------------------------------------------------------

    private fun findPlaceholderSpans(text: String): List<IntRange> {
        if (!text.contains("[hidden:")) return emptyList()
        val spans = ArrayList<IntRange>()
        for (m in PLACEHOLDER_REGEX.findAll(text)) {
            spans += m.range
        }
        return spans
    }

    private fun overlapsAny(start: Int, end: Int, spans: List<IntRange>): Boolean {
        for (span in spans) {
            if (span.first >= end) break
            if (start <= span.last && end > span.first) return true
        }
        return false
    }

    /**
     * Produces a 1-to-1 length-preserving normalized copy of [text] for multilingual keyword
     * matching so character indices match [text] identically.
     */
    private fun normalizeForKeywordMatch(text: String): String {
        val sb = StringBuilder(text.length)
        for (ch in text) {
            sb.append(
                when (ch) {
                    in 'A'..'Z' -> (ch.code + 32).toChar()
                    '\u0130' -> 'i' // Turkish dotted I
                    '\u011E' -> '\u011F' // Ğ -> ğ
                    '\u00DC' -> '\u00FC' // Ü -> ü
                    '\u015E' -> '\u015F' // Ş -> ş
                    '\u00D6' -> '\u00F6' // Ö -> ö
                    '\u00C7' -> '\u00E7' // Ç -> ç
                    '\u064A' -> '\u06CC' // Arabic yeh -> Persian yeh
                    '\u0643' -> '\u06A9' // Arabic kaf -> Persian kaf
                    '\u0623', '\u0625', '\u0622' -> '\u0627' // alef variants -> plain alef
                    '\u200C' -> ' ' // ZWNJ -> space
                    else -> ch
                }
            )
        }
        return sb.toString()
    }

    private fun digitValue(ch: Char): Int =
        when (ch) {
            in '0'..'9' -> ch - '0'
            in '\u06F0'..'\u06F9' -> ch - '\u06F0' // Persian digits ۰-۹
            in '\u0660'..'\u0669' -> ch - '\u0660' // Arabic-Indic digits ٠-٩
            else -> -1
        }
}
