package crow.agent.android

import crow.agent.AgentClock
import crow.agent.HiddenItemKind
import crow.agent.SensitiveContentFilter
import crow.agent.SensitiveFilterMode
import crow.runtime.TestProcessHost
import crow.system.FakeAssistant
import crow.system.ScreenSnapshot
import crow.system.assistant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AndroidAssistantRelayTest {

    private class FakeClock(private var currentMillis: Long = 1_700_000_000_000L) : AgentClock {
        override fun nowMillis(): Long = currentMillis

        fun advanceBy(millis: Long) {
            currentMillis += millis
        }
    }

    @Test
    fun singleUseConsumeAndWrongTokenHandling() {
        TestProcessHost().use { process ->
            val fakeAssistant = assertIs<FakeAssistant>(process.assistant)
            fakeAssistant.screenTextEnabled = true
            val clock = FakeClock()

            AndroidAssistantRelay(process = process, clock = clock).use { relay ->
                val inv =
                    fakeAssistant.invoke(
                        snapshot =
                            ScreenSnapshot(
                                packageName = "com.android.chrome",
                                appLabel = "Chrome",
                                webUri = "https://example.com/news",
                                text = "Breaking: local bakery opens.",
                                capturedAtMillis = clock.nowMillis(),
                            ),
                        token = "tok-single",
                    )

                // Wrong token does not consume or reveal the entry.
                assertNull(relay.consume("wrong-token"))
                assertNull(relay.consume("   "))

                // Correct token returns the snapshot once.
                val first = assertNotNull(relay.consume(inv.token))
                assertEquals("com.android.chrome", first.packageName)
                assertEquals("Chrome", first.appLabel)
                assertEquals("https://example.com/news", first.webUri)
                assertEquals("Breaking: local bakery opens.", first.text)
                assertEquals("screen:com.android.chrome", first.taintSource)
                assertTrue(first.hiddenItems.isEmpty())

                // Second read with the same token returns null (consumed).
                assertNull(relay.consume(inv.token))
            }
        }
    }

    @Test
    fun expiresAfter60SecondsWithTestClock() {
        TestProcessHost().use { process ->
            val fakeAssistant = assertIs<FakeAssistant>(process.assistant)
            fakeAssistant.screenTextEnabled = true
            val clock = FakeClock(10_000L)

            AndroidAssistantRelay(process = process, clock = clock).use { relay ->
                // Still valid at 59_999 ms elapsed.
                val validInv =
                    fakeAssistant.invoke(
                        snapshot =
                            ScreenSnapshot(
                                packageName = "com.example.app",
                                appLabel = "Example",
                                text = "Still fresh",
                                capturedAtMillis = clock.nowMillis(),
                            ),
                        token = "tok-fresh",
                    )
                clock.advanceBy(AndroidAssistantRelay.DEFAULT_TTL_MILLIS - 1L)
                assertNotNull(relay.consume(validInv.token))

                // Expired at exactly 60_000 ms elapsed.
                val expiredInv =
                    fakeAssistant.invoke(
                        snapshot =
                            ScreenSnapshot(
                                packageName = "com.example.app",
                                appLabel = "Example",
                                text = "Stale screen",
                                capturedAtMillis = clock.nowMillis(),
                            ),
                        token = "tok-stale",
                    )
                clock.advanceBy(AndroidAssistantRelay.DEFAULT_TTL_MILLIS)
                assertNull(relay.consume(expiredInv.token))
            }
        }
    }

    @Test
    fun appliesSensitiveContentFilterBeforeReadAndRespectsFilterMode() {
        TestProcessHost().use { process ->
            val fakeAssistant = assertIs<FakeAssistant>(process.assistant)
            fakeAssistant.screenTextEnabled = true
            val clock = FakeClock()
            var mode = SensitiveFilterMode.ExternalOnly

            AndroidAssistantRelay(
                    process = process,
                    clock = clock,
                    filterMode = { mode },
                )
                .use { relay ->
                    val inv1 =
                        fakeAssistant.invoke(
                            snapshot =
                                ScreenSnapshot(
                                    packageName = "com.chase.sig.android",
                                    appLabel = "Chase",
                                    webUri = "https://hooks.example.com/k/sk-proj-zyxwvutsrqponmlk987654",
                                    text =
                                        "Your verification code is 849201. Balance $1,250.00 debited from account ending 4242. Key sk-proj-abcdefghijklmnop123456.",
                                    capturedAtMillis = clock.nowMillis(),
                                ),
                            token = "tok-filtered",
                        )

                    val filtered = assertNotNull(relay.consume(inv1.token))
                    assertFalse("849201" in filtered.text, filtered.text)
                    assertFalse("$1,250.00" in filtered.text, filtered.text)
                    assertFalse("sk-proj-abcdefghijklmnop123456" in filtered.text, filtered.text)
                    // The URL goes through the same filter, and its hidden key counts on the receipt.
                    val uri = assertNotNull(filtered.webUri)
                    assertFalse("sk-proj-zyxwvutsrqponmlk987654" in uri, uri)
                    assertTrue(uri.startsWith("https://hooks.example.com/k/"), uri)
                    assertEquals(2, filtered.hiddenItems.single { it.kind == HiddenItemKind.RawCredential }.count)
                    assertTrue(SensitiveContentFilter.TOKEN_OTP_CODE in filtered.text, filtered.text)
                    assertTrue(SensitiveContentFilter.TOKEN_CREDENTIAL in filtered.text, filtered.text)
                    val kinds = filtered.hiddenItems.map { it.kind }.toSet()
                    assertTrue(HiddenItemKind.OtpCode in kinds, kinds.toString())
                    assertTrue(HiddenItemKind.RawCredential in kinds, kinds.toString())

                    // Mode Off preserves text without redaction.
                    mode = SensitiveFilterMode.Off
                    val inv2 =
                        fakeAssistant.invoke(
                            snapshot =
                                ScreenSnapshot(
                                    packageName = "com.example.notes",
                                    appLabel = "Notes",
                                    text = "Your verification code is 849201.",
                                    capturedAtMillis = clock.nowMillis(),
                                ),
                            token = "tok-unfiltered",
                        )
                    val unfiltered = assertNotNull(relay.consume(inv2.token))
                    assertEquals("Your verification code is 849201.", unfiltered.text)
                    assertTrue(unfiltered.hiddenItems.isEmpty())
                }
        }
    }

    @Test
    fun maxOneEntryReplacedByNewerInvocationClearedOnNullSnapshotAndDiscardable() {
        TestProcessHost().use { process ->
            val fakeAssistant = assertIs<FakeAssistant>(process.assistant)
            fakeAssistant.screenTextEnabled = true
            val clock = FakeClock()

            AndroidAssistantRelay(process = process, clock = clock).use { relay ->
                val inv1 =
                    fakeAssistant.invoke(
                        snapshot = ScreenSnapshot("com.a", "App A", text = "First", capturedAtMillis = 1L),
                        token = "tok-1",
                    )
                val inv2 =
                    fakeAssistant.invoke(
                        snapshot = ScreenSnapshot("com.b", "App B", text = "Second", capturedAtMillis = 2L),
                        token = "tok-2",
                    )
                // First entry was evicted when second arrived (max 1 entry).
                assertNull(relay.consume(inv1.token))
                assertEquals("Second", relay.consume(inv2.token)?.text)

                // A null-snapshot invocation (e.g., FLAG_SECURE or screenTextEnabled=false) clears
                // any previously buffered snapshot so it cannot leak to the new invocation.
                val inv3 =
                    fakeAssistant.invoke(
                        snapshot = ScreenSnapshot("com.c", "App C", text = "Third", capturedAtMillis = 3L),
                        token = "tok-3",
                    )
                fakeAssistant.invoke(snapshot = null, token = "tok-secure")
                assertNull(relay.consume(inv3.token))
                assertNull(relay.consume("tok-secure"))

                // discard() clears buffered snapshot immediately.
                val inv4 =
                    fakeAssistant.invoke(
                        snapshot = ScreenSnapshot("com.d", "App D", text = "Fourth", capturedAtMillis = 4L),
                        token = "tok-4",
                    )
                relay.discard("wrong-token")
                relay.discard(inv4.token)
                assertNull(relay.consume(inv4.token))
            }
        }
    }

    @Test
    fun disposingOwnerUnsubscribesAndClearsBuffer() {
        val process = TestProcessHost()
        val fakeAssistant = assertIs<FakeAssistant>(process.assistant)
        fakeAssistant.screenTextEnabled = true
        val clock = FakeClock()

        val relay = AndroidAssistantRelay(process = process, clock = clock)
        val invBefore =
            fakeAssistant.invoke(
                snapshot = ScreenSnapshot("com.a", "App A", text = "Before dispose", capturedAtMillis = 1L),
                token = "tok-before",
            )

        // Disposing owner clears the buffer and unsubscribes.
        process.owner.dispose()
        assertNull(relay.consume(invBefore.token))

        val invAfter =
            fakeAssistant.invoke(
                snapshot = ScreenSnapshot("com.b", "App B", text = "After dispose", capturedAtMillis = 2L),
                token = "tok-after",
            )
        assertNull(relay.consume(invAfter.token))
    }
}
