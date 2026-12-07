package crow.agent

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.measureTime

/**
 * Unit, property, and adversarial-performance tests for [SensitiveContentFilter] (`RAVEN-R8.md`
 * §2.1, review decision 4, §9.1).
 */
class SensitiveContentFilterTest {
    @Test
    fun englishPersianArabicAndTurkishOtpCodesAreHiddenWhileContextRemainsReadable() {
        val cases =
            listOf(
                Triple(
                    "Your Google verification code is 849201. Do not share this code.",
                    "849201",
                    "Your Google verification code is [hidden:2fa-code]. Do not share this code.",
                ),
                Triple(
                    "G-592841 is your Google verification code.",
                    "G-592841",
                    "[hidden:2fa-code] is your Google verification code.",
                ),
                Triple(
                    "Use passcode 123-456 to sign in.",
                    "123-456",
                    "Use passcode [hidden:2fa-code] to sign in.",
                ),
                Triple(
                    "WARNING: Your 2FA login code is AB39K7. DO NOT SHARE.",
                    "AB39K7",
                    "WARNING: Your 2FA login code is [hidden:2fa-code]. DO NOT SHARE.",
                ),
                Triple(
                    "کد تایید شما: ۸۴۹۲۰۱",
                    "۸۴۹۲۰۱",
                    "کد تایید شما: [hidden:2fa-code]",
                ),
                Triple(
                    "رمز یکبار مصرف بانکی: 482910",
                    "482910",
                    "رمز یکبار مصرف بانکی: [hidden:2fa-code]",
                ),
                Triple(
                    "رمز پویا برای خرید: 77112233",
                    "77112233",
                    "رمز پویا برای خرید: [hidden:2fa-code]",
                ),
                Triple(
                    "کد فعال‌سازی حساب شما 9182 است.",
                    "9182",
                    "کد فعال‌سازی حساب شما [hidden:2fa-code] است.",
                ),
                Triple(
                    "رمز التحقق الخاص بك هو ٦٥٤٣٢١ لا تشاركه.",
                    "٦٥٤٣٢١",
                    "رمز التحقق الخاص بك هو [hidden:2fa-code] لا تشاركه.",
                ),
                Triple(
                    "Doğrulama kodu: 441209",
                    "441209",
                    "Doğrulama kodu: [hidden:2fa-code]",
                ),
            )

        for ((input, secret, expected) in cases) {
            val result = SensitiveContentFilter.filter(input)
            assertEquals(expected, result.text, "Failed for input: $input")
            assertFalse(secret in result.text, "OTP leaked for input: $input")
            assertEquals(listOf(HiddenItem(HiddenItemKind.OtpCode, 1)), result.hiddenItems)
        }
    }

    @Test
    fun otpFilterIgnoresDatesTimesPhoneNumbersAndDistantNumbers() {
        val nearDate =
            "Your verification code is 849201, valid until 14:30 on 2026-12-08. Call 555-123-4567 for help."
        val res = SensitiveContentFilter.filter(nearDate)
        assertEquals(
            "Your verification code is [hidden:2fa-code], valid until 14:30 on 2026-12-08. Call 555-123-4567 for help.",
            res.text,
        )
        assertEquals(listOf(HiddenItem(HiddenItemKind.OtpCode, 1)), res.hiddenItems)

        // Numbers with no OTP keyword nearby are left intact.
        val orderText = "Your order #982341 will arrive at 14:30 on 2026-12-08 (ref 1733616000000)."
        val orderRes = SensitiveContentFilter.filter(orderText)
        assertEquals(orderText, orderRes.text)
        assertTrue(orderRes.hiddenItems.isEmpty())

        // A number more than 64 characters away from an OTP keyword is not redacted.
        val farText = "security code info: " + "a".repeat(70) + " 998877"
        val farRes = SensitiveContentFilter.filter(farText)
        assertEquals(farText, farRes.text)
        assertTrue(farRes.hiddenItems.isEmpty())
    }

    @Test
    fun luhnValidCardNumbersAreHiddenWhileInvalidAndUnboundedDigitSequencesStayIntact() {
        val validCards =
            listOf(
                "4111111111111111", // 16-digit Visa continuous
                "4111 1111 1111 1111", // space-separated
                "4111-1111-1111-1111", // dash-separated
                "3782 822463 10005", // 15-digit Amex 4-6-5
                "4242-4242-4242-4242", // Stripe test card
                "۴۱۱۱-۱۱۱۱-۱۱۱۱-۱۱۱۱", // Persian digits passing Luhn
            )
        for (card in validCards) {
            val input = "Please charge $card today."
            val res = SensitiveContentFilter.filter(input)
            assertEquals("Please charge [hidden:card-number] today.", res.text, "Card: $card")
            assertFalse(card in res.text)
            assertEquals(listOf(HiddenItem(HiddenItemKind.CardNumber, 1)), res.hiddenItems)
        }

        // Luhn-invalid (last digit flipped), 20-digit sequence, all-zero, and order ID / timestamp.
        val nonCards =
            listOf(
                "Order 4111-1111-1111-1112 shipped.", // fails Luhn
                "Tracking 41111111111111119999 arrived.", // 20 digits (not digit-bounded 13-19)
                "Zeros 0000000000000000 placeholder.", // all zeros
                "Order #123456789012 confirmed.", // 12 digits (too short)
                "Timestamp 1700000000000 logged.", // fails Luhn
                "List: 1 2 3 4 5 6 7 8 9 0 1 2 3 4 5 6", // single digits separated by spaces
            )
        for (text in nonCards) {
            val res = SensitiveContentFilter.filter(text)
            assertEquals(text, res.text, "Should not redact non-card: $text")
            assertTrue(res.hiddenItems.isEmpty(), "Expected no hidden items for: $text")
        }

        // A valid card immediately after another short number separated by space is still caught.
        val adjacent = "Order 12345 4111 1111 1111 1111 confirmed"
        val adjRes = SensitiveContentFilter.filter(adjacent)
        assertEquals("Order 12345 [hidden:card-number] confirmed", adjRes.text)
        assertEquals(listOf(HiddenItem(HiddenItemKind.CardNumber, 1)), adjRes.hiddenItems)
    }

    @Test
    fun bankAlertsHideAmountsBalancesAndAccountTailsWhileKeepingMessageReadable() {
        // Review decision 4 exact example.
        val rent = SensitiveContentFilter.filter("Rent \$1,850.00 debited from account 4242")
        assertEquals("Rent [hidden:amount] debited from account [hidden:account]", rent.text)
        assertEquals(listOf(HiddenItem(HiddenItemKind.MoneyAmount, 2)), rent.hiddenItems)

        val chase =
            SensitiveContentFilter.filter(
                "Chase Alert: \$450.00 debited from account ending 4242. Available balance \$3,120.00."
            )
        assertEquals(
            "Chase Alert: [hidden:amount] debited from account ending [hidden:account]. Available balance [hidden:amount].",
            chase.text,
        )
        assertFalse("450.00" in chase.text)
        assertFalse("4242" in chase.text)
        assertFalse("3,120.00" in chase.text)
        assertTrue("debited" in chase.text)
        assertTrue("Available balance" in chase.text)
        assertEquals(listOf(HiddenItem(HiddenItemKind.MoneyAmount, 3)), chase.hiddenItems)

        // Financial source hint triggers MoneyAmount even without explicit transaction phrase.
        val sourceOnly =
            SensitiveContentFilter.filter(
                text = "Coffee Shop \$6.75 on card ****9912",
                source = "notification:com.chase.sig.android",
            )
        assertEquals("Coffee Shop [hidden:amount] on card [hidden:account]", sourceOnly.text)
        assertEquals(listOf(HiddenItem(HiddenItemKind.MoneyAmount, 2)), sourceOnly.hiddenItems)

        // Casual non-financial text with a dollar amount and no bank source stays untouched.
        val casual = SensitiveContentFilter.filter("Lunch with Sam was \$12.50")
        assertEquals("Lunch with Sam was \$12.50", casual.text)
        assertTrue(casual.hiddenItems.isEmpty())

        // IBAN, routing number, and CVV.
        val banking =
            SensitiveContentFilter.filter(
                "Wire transfer to IBAN DE89370400440532013000 routing number 021000021 CVV 482 amount 900 EUR"
            )
        assertEquals(
            "Wire transfer to IBAN [hidden:account] routing number [hidden:account] CVV [hidden:account] amount [hidden:amount]",
            banking.text,
        )
        assertEquals(listOf(HiddenItem(HiddenItemKind.MoneyAmount, 4)), banking.hiddenItems)

        // Persian bank SMS.
        val persian =
            SensitiveContentFilter.filter(
                "برداشت ۵۰۰,۰۰۰ ریال از حساب ۱۲۳۴۵۶۷۸۹. مانده حساب: ۱۲,۵۰۰,۰۰۰ ریال"
            )
        assertEquals(
            "برداشت [hidden:amount] از حساب [hidden:account]. مانده حساب: [hidden:amount]",
            persian.text,
        )
        assertEquals(listOf(HiddenItem(HiddenItemKind.MoneyAmount, 3)), persian.hiddenItems)

        // Arabic bank SMS.
        val arabic =
            SensitiveContentFilter.filter(
                "تم سحب 500 SAR من حسابك المنتهي بـ 4242. الرصيد المتاح 3,200.50 SAR"
            )
        assertEquals(
            "تم سحب [hidden:amount] من حسابك المنتهي بـ [hidden:account]. الرصيد المتاح [hidden:amount]",
            arabic.text,
        )
        assertEquals(listOf(HiddenItem(HiddenItemKind.MoneyAmount, 3)), arabic.hiddenItems)
    }

    @Test
    fun pemPrivateKeysAndApiTokensAreRedacted() {
        val pem =
            """
            Config backup:
            -----BEGIN RSA PRIVATE KEY-----
            MIIEpAIBAAKCAQEAtokenBodyLine1
            MIIEpAIBAAKCAQEAtokenBodyLine2
            -----END RSA PRIVATE KEY-----
            Done.
            """.trimIndent()
        val pemRes = SensitiveContentFilter.filter(pem)
        assertEquals("Config backup:\n[hidden:credential]\nDone.", pemRes.text)
        assertEquals(listOf(HiddenItem(HiddenItemKind.RawCredential, 1)), pemRes.hiddenItems)

        val tokens =
            listOf(
                "sk-or-v1-1234567890abcdef12345678",
                "sk-proj-1234567890abcdef123456",
                "sk-ant-api03-1234567890abcdef12",
                "sk-1234567890abcdefghij",
                "ghp_1234567890abcdefghij1234567890",
                "github_pat_1234567890abcdefghij",
                "AIzaSyD1234567890abcdef123456789",
                "AKIAIOSFODNN7EXAMPLE",
                "xoxb-1234567890-1234567890-abcdef",
                "xoxp-1234567890-1234567890-abcdef",
            )
        for (tok in tokens) {
            val res = SensitiveContentFilter.filter("token=$tok;")
            assertEquals("token=[hidden:credential];", res.text, "Token: $tok")
            assertEquals(listOf(HiddenItem(HiddenItemKind.RawCredential, 1)), res.hiddenItems)
        }

        // Short tokens (< 20 chars) and tokens embedded inside identifiers do not false-positive.
        val benign = "task-12345678901234567890 and sk-short are fine."
        val benignRes = SensitiveContentFilter.filter(benign)
        assertEquals(benign, benignRes.text)
        assertTrue(benignRes.hiddenItems.isEmpty())
    }

    @Test
    fun offModeReturnsTextUntouched() {
        val sensitive = "Your verification code is 849201. Card 4111-1111-1111-1111. Key AKIAIOSFODNN7EXAMPLE."
        val res = SensitiveContentFilter.filter(sensitive, mode = SensitiveFilterMode.Off)
        assertEquals(sensitive, res.text)
        assertTrue(res.hiddenItems.isEmpty())
    }

    @Test
    fun propertyIdempotenceAcrossRandomMixedInputs() {
        val rng = Random(2026_12_08)
        val fragments =
            listOf(
                "Your verification code is 849201.",
                "G-123456 is your security code.",
                "کد تایید: ۹۸۷۶۵۴",
                "رمز التحقق 123-456",
                "Rent \$1,850.00 debited from account ending 4242. Available balance \$3,120.00.",
                "برداشت ۵۰۰,۰۰۰ ریال از حساب ۱۲۳۴۵۶۷۸۹.",
                "Card 4111 1111 1111 1111 charged.",
                "Order 4111-1111-1111-1112 confirmed at 14:30 on 2026-12-08.",
                "Key sk-or-v1-abcdef1234567890abcdef12",
                "-----BEGIN PRIVATE KEY-----\nABCDEF123456\n-----END PRIVATE KEY-----",
                "-----BEGIN RSA PRIVATE KEY-----\nunclosed header only",
                "Already [hidden:2fa-code] and [hidden:amount] and [hidden:account].",
                "Plain chat message hello world 42.",
                "WARNING DO NOT SHARE 99999999999999999999",
            )
        val sources = listOf(null, "notification:com.whatsapp", "notification:com.chase.sig.android")

        repeat(500) { seed ->
            val count = rng.nextInt(1, 7)
            val input = buildString {
                repeat(count) { i ->
                    if (i > 0) append(if (rng.nextBoolean()) "\n" else " ")
                    append(fragments[rng.nextInt(fragments.size)])
                }
            }
            val source = sources[rng.nextInt(sources.size)]
            val once = SensitiveContentFilter.filter(input, source = source)
            val twice = SensitiveContentFilter.filter(once.text, source = source)
            assertEquals(
                once.text,
                twice.text,
                "Filter was not idempotent on seed $seed (source=$source):\ninput=$input\nonce=${once.text}\ntwice=${twice.text}",
            )
            assertTrue(
                twice.hiddenItems.isEmpty(),
                "Second pass unexpectedly hid items on seed $seed: ${twice.hiddenItems}",
            )
        }
    }

    @Test
    fun adversarial100KbInputsRunInLinearTimeWithoutBacktracking() {
        val targetBytes = 100 * 1024
        val adversarialPayloads =
            listOf(
                // Unclosed PEM headers repeated to 100 KB.
                "-----BEGIN RSA PRIVATE KEY-----\n".repeat(targetBytes / 32 + 1),
                // Repeated digits + spaces to stress card-number scanning.
                "4 1 1 1 ".repeat(targetBytes / 8 + 1),
                // Repeated OTP keywords + near-miss digits.
                "verification code 123 123 ".repeat(targetBytes / 26 + 1),
                // Repeated financial keywords + punctuation/spaces.
                "account ending   balance   is   :   ".repeat(targetBytes / 36 + 1),
                // Repeated token prefixes just below threshold.
                "sk-123456789012345 ".repeat(targetBytes / 19 + 1),
                // Repeated masked symbols.
                "****----xxxx ".repeat(targetBytes / 13 + 1),
            )

        // Warm up JIT once on a tiny input so measurement reflects algorithm time.
        SensitiveContentFilter.filter("verification code 123456")

        for ((idx, payload) in adversarialPayloads.withIndex()) {
            assertTrue(payload.length >= targetBytes)
            val elapsed = measureTime {
                val res = SensitiveContentFilter.filter(payload, source = "notification:com.chase.sig.android")
                assertTrue(res.text.isNotEmpty())
            }
            assertTrue(
                elapsed.inWholeMilliseconds < 1_000L,
                "Adversarial 100 KB payload #$idx took ${elapsed.inWholeMilliseconds} ms (expected < 1000 ms)",
            )
        }
    }
}
