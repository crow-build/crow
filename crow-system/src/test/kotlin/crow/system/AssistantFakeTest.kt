package crow.system

import crow.runtime.TestProcessHost
import crow.signals.SignalInspection
import crow.signals.effect
import crow.signals.flush
import crow.signals.runWithOwner
import crow.signals.subscriberCount
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class AssistantFakeTest {

    @Test
    fun nonAndroidProcessHostAutoInstallsFakeAndSharesSpecialAccessSignal() {
        TestProcessHost().use { process ->
            val assistant = process.assistant
            val fake = assertIs<FakeAssistant>(assistant)
            assertSame(assistant, process.assistant)
            assertSame(assistant, process.get(AssistantProcessKey))
            assertSame(
                assistant.isDefaultAssistant,
                process.permissions.special(SpecialAccess.AssistantRole),
            )
            assertFalse(assistant.isDefaultAssistant.peek())
            assertFalse(assistant.screenTextEnabled)
            assertNull(assistant.deepLinkScheme)

            val log = ArrayList<Boolean>()
            runWithOwner(process.owner) {
                effect({ assistant.isDefaultAssistant.value }) { v, _ -> log += v }
            }
            flush()
            assertEquals(listOf(false), log)

            fake.setDefaultAssistant(true)
            flush()
            assertTrue(process.permissions.special(SpecialAccess.AssistantRole).peek())
            assertEquals(listOf(false, true), log)

            assertIs<FakePermissions>(process.permissions)
                .setSpecialAccess(SpecialAccess.AssistantRole, false)
            flush()
            assertFalse(assistant.isDefaultAssistant.peek())
            assertEquals(listOf(false, true, false), log)
        }

        // Pre-installed custom fake overrides lazy creation.
        TestProcessHost().use { process ->
            val custom = FakeAssistant(process).apply { setDefaultAssistant(true) }
            process.put(AssistantProcessKey, custom)
            assertSame(custom, process.assistant)
            assertTrue(process.assistant.isDefaultAssistant.peek())
        }
    }

    @Test
    fun screenTextOffByDefaultDropsSnapshotAndScreenTextOnDeliversCappedLabelAndDeepLink() {
        TestProcessHost().use { process ->
            val fake = assertIs<FakeAssistant>(process.assistant)
            fake.deepLinkScheme = "raven"
            val received = ArrayList<AssistInvocation>()
            val unsub = fake.onAssist { received += it }

            val rawSnapshot =
                ScreenSnapshot(
                    packageName = "com.android.chrome",
                    appLabel = "B".repeat(80),
                    webUri = "https://example.com/article",
                    text = "Recipe ingredients",
                    capturedAtMillis = 1_700_000_000_000L,
                )

            // Default: screenTextEnabled == false -> snapshot is dropped.
            val first = fake.invoke(snapshot = rawSnapshot, token = "tok-1")
            assertEquals("tok-1", first.token)
            assertNull(first.snapshot)
            assertEquals(listOf("raven://assistant?token=tok-1"), fake.openedDeepLinks)
            assertEquals(1, received.size)
            assertNull(received.single().snapshot)

            // Enable screen text -> snapshot delivered with appLabel capped at 50 chars.
            fake.screenTextEnabled = true
            val second = fake.invoke(snapshot = rawSnapshot, token = "tok-2")
            assertEquals("tok-2", second.token)
            val snap = assertNotNull(second.snapshot)
            assertEquals("com.android.chrome", snap.packageName)
            assertEquals(ScreenSnapshot.MAX_APP_LABEL_LENGTH, snap.appLabel.length)
            assertEquals("B".repeat(50), snap.appLabel)
            assertEquals("Recipe ingredients", snap.text)
            assertEquals(
                listOf("raven://assistant?token=tok-1", "raven://assistant?token=tok-2"),
                fake.openedDeepLinks,
            )

            // Idempotent unsubscribe stops further deliveries.
            unsub()
            unsub()
            fake.invoke(snapshot = rawSnapshot, token = "tok-3")
            assertEquals(2, received.size)
        }
    }

    @OptIn(SignalInspection::class)
    @Test
    fun disposingProcessOwnerLeavesZeroSubscribers() {
        val process = TestProcessHost()
        val isDefault = process.assistant.isDefaultAssistant
        val special = process.permissions.special(SpecialAccess.AssistantRole)
        assertSame(isDefault, special)

        runWithOwner(process.owner) {
            effect({ isDefault.value }) { _, _ -> }
        }
        flush()
        assertEquals(1, subscriberCount(isDefault))

        process.owner.dispose()

        assertEquals(0, subscriberCount(isDefault))
        assertEquals(0, subscriberCount(process.isForeground))
    }
}
