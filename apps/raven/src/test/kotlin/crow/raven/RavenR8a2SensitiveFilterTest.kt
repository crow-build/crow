@file:OptIn(crow.signals.SignalInspection::class)

package crow.raven

import crow.agent.AgentDirectory
import crow.agent.AgentEvent
import crow.agent.FileAgentEventLog
import crow.agent.AgentIdentity
import crow.agent.AgentProfile
import crow.agent.FakeModelProvider
import crow.agent.HiddenItem
import crow.agent.HiddenItemKind
import crow.agent.InMemoryScopeStore
import crow.agent.InboxEvent
import crow.agent.ModelResponse
import crow.agent.ModelToolCall
import crow.agent.PrivacyReceipt
import crow.agent.SensitiveFilterMode
import crow.lens.LensTheme
import crow.raven.data.ChatSettings
import crow.raven.ravens.Ravens
import crow.raven.safety.PrivacyReceiptSheet
import crow.raven.safety.ReactiveScopeStore
import crow.raven.safety.ReceiptFormatter
import crow.raven.safety.SafetySettingsSection
import crow.runtime.TestProcessHost
import crow.signals.flush
import crow.signals.signal
import crow.signals.subscriberCount
import crow.store.InMemoryStoreBackend
import crow.store.ReactiveStore
import crow.ui.Column
import crow.ui.SheetDetent
import crow.ui.SheetState
import crow.ui.node.TextNode
import crow.ui.test.headless
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Raven slice R8a2 (`RAVEN-R8.md` review decision 11): the "Hide 2FA codes and money amounts"
 * switch drives the runner's [SensitiveFilterMode], and privacy receipts show what was hidden.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RavenR8a2SensitiveFilterTest {

    @Test
    fun theSwitchIsOnByDefaultPersistsAndMapsToTheRunnerMode() {
        val store = ReactiveStore(InMemoryStoreBackend())
        val settings = ChatSettings(store)
        assertTrue(settings.hideSensitive.peek())
        assertEquals(SensitiveFilterMode.ExternalOnly, settings.sensitiveFilterMode())

        settings.hideSensitive.value = false
        assertEquals(SensitiveFilterMode.Off, settings.sensitiveFilterMode())
        assertFalse(ChatSettings(store).hideSensitive.peek(), "the choice survives a restart")
    }

    @Test
    fun theSettingsSwitchFlipsTheSetting() {
        val dir = Files.createTempDirectory("raven-r8a2-settings").toFile().apply { deleteOnExit() }
        val process = TestProcessHost(dataDir = dir.absolutePath)
        val settings = ChatSettings(ReactiveStore(InMemoryStoreBackend()))
        val ravens = Ravens(AgentDirectory(File(dir, "ravens")))
        val scopes = ReactiveScopeStore(InMemoryScopeStore(), process.owner.coroutineScope, Dispatchers.IO)
        try {
            headless(widthDp = 411, heightDp = 891, density = 1f, processHost = process) {
                    LensTheme(dark = false) {
                        Column {
                            SafetySettingsSection(
                                settings = settings,
                                ravens = ravens,
                                reactiveScopes = scopes,
                                onOpenPermissions = {},
                            )
                        }
                    }
                }
                .use { app ->
                    app.settle()
                    app.find("In web pages and other outside text, before a model reads it")
                    // The row title has the same text; tap the switch, which carries it as its label.
                    val switch = app.findAll { it.contentDescription == "Hide 2FA codes and money amounts" }.single()
                    val tapSwitch = { app.tap((switch.left + switch.right) / 2, (switch.top + switch.bottom) / 2) }
                    tapSwitch()
                    app.settle()
                    assertFalse(settings.hideSensitive.peek())
                    tapSwitch()
                    app.settle()
                    assertTrue(settings.hideSensitive.peek())
                }
        } finally {
            process.close()
        }
    }

    @Test
    fun aCodeInAnOutsideNoteIsHiddenFromTheModelOnlyWhileTheSwitchIsOn() {
        val on = modelSeesNoteWith(hide = true)
        assertTrue("[hidden:2fa-code]" in on.payload, on.payload)
        assertFalse("849201" in on.payload, on.payload)
        assertEquals(listOf(HiddenItem(HiddenItemKind.OtpCode, 1)), on.receiptHidden)

        val off = modelSeesNoteWith(hide = false)
        assertTrue("849201" in off.payload, off.payload)
        assertFalse("[hidden:" in off.payload, off.payload)
        assertEquals(emptyList(), off.receiptHidden)
    }

    @Test
    fun theSummaryTakesTheLargestCountPerKindBecauseEachTurnResendsEarlierMessages() {
        val receipts =
            listOf(
                receipt(1, HiddenItem(HiddenItemKind.OtpCode, 1)),
                receipt(2, HiddenItem(HiddenItemKind.OtpCode, 1), HiddenItem(HiddenItemKind.MoneyAmount, 2)),
                receipt(3, HiddenItem(HiddenItemKind.OtpCode, 2), HiddenItem(HiddenItemKind.MoneyAmount, 1)),
                receipt(0, HiddenItem(HiddenItemKind.CardNumber, 1), provider = "tool"),
            )
        assertEquals(
            listOf(HiddenItem(HiddenItemKind.OtpCode, 2), HiddenItem(HiddenItemKind.MoneyAmount, 2)),
            ReceiptFormatter.summarize(receipts).hidden,
        )
        assertEquals(emptyList(), ReceiptFormatter.summarize(listOf(receipt(1))).hidden)
        assertEquals("1 2FA code hidden", ReceiptFormatter.hiddenLabel(HiddenItem(HiddenItemKind.OtpCode, 1)))
        assertEquals("3 money details hidden", ReceiptFormatter.hiddenLabel(HiddenItem(HiddenItemKind.MoneyAmount, 3)))
        assertEquals("2 card numbers hidden", ReceiptFormatter.hiddenLabel(HiddenItem(HiddenItemKind.CardNumber, 2)))
        assertEquals("1 credential hidden", ReceiptFormatter.hiddenLabel(HiddenItem(HiddenItemKind.RawCredential, 1)))
    }

    @Test
    fun theReceiptSheetShowsHiddenCountsOnceTheyLoadAndLeaksNothing() {
        val receipts = signal<List<PrivacyReceipt>>(emptyList())
        val loading = signal(true)
        val mounted = signal(true)
        val state = SheetState(detents = listOf(SheetDetent.Large))
        headless(widthDp = 411, heightDp = 891, density = 1f) {
                if (mounted.value) {
                    LensTheme(dark = true) {
                        PrivacyReceiptSheet(receipts = receipts, loading = loading, state = state, onDismiss = {})
                    }
                }
            }
            .use { app ->
                app.setReducedMotion(true)
                state.show(SheetDetent.Large)
                app.settle()
                assertNull(app.findOrNull("hidden"))

                receipts.value =
                    listOf(
                        receipt(1, HiddenItem(HiddenItemKind.OtpCode, 1)),
                        receipt(2, HiddenItem(HiddenItemKind.OtpCode, 1), HiddenItem(HiddenItemKind.MoneyAmount, 2)),
                    )
                loading.value = false
                app.settle()
                // Header badges plus the matching per-turn badges.
                assertEquals(3, app.findAll { (it as? TextNode)?.text?.toString() == "1 2FA code hidden" }.size)
                assertEquals(2, app.findAll { (it as? TextNode)?.text?.toString() == "2 money details hidden" }.size)

                mounted.value = false
                app.settle()
                assertEquals(0, subscriberCount(receipts))
                assertEquals(0, subscriberCount(loading))
            }
    }

    private class Seen(val payload: String, val receiptHidden: List<HiddenItem>)

    /** Runs one raven that reads a note holding a 2FA code; returns what the second model call saw. */
    private fun modelSeesNoteWith(hide: Boolean): Seen {
        val dir = Files.createTempDirectory("raven-r8a2").toFile().apply { deleteOnExit() }
        val process = TestProcessHost(dataDir = dir.absolutePath)
        val ravens = Ravens(AgentDirectory(File(dir, "ravens")))
        val primary =
            ravens.create(
                AgentProfile(
                    id = "",
                    identity = AgentIdentity("Huginn", Ravens.AVATARS.first(), Ravens.COLORS.first()),
                    primary = true,
                )
            )
        File(ravens.directory.home(primary.id).workspace, "memory/sms.md").apply {
            parentFile?.mkdirs()
            writeText("Your Google verification code is 849201. Do not share this code.")
        }
        val provider =
            FakeModelProvider(
                listOf(
                    ModelResponse(
                        text = "",
                        toolCalls = listOf(ModelToolCall("c1", "read", """{"path":"memory/sms.md"}""")),
                    ),
                    ModelResponse("Done."),
                )
            )
        val chat = TestChat(ravens = ravens, provider = provider, io = Dispatchers.IO, process = process, recoverOnStart = false)
        chat.settings.hideSensitive.value = hide
        val replies = assertNotNull(chat.ravenReplies)
        val payload: String
        try {
            replies.host.enqueue(
                agentId = primary.id,
                event = InboxEvent.UserMessage("u1", "Read my sms note", createdAtMillis = 100L),
            )
            awaitCondition { synchronized(provider.recordedRequests) { provider.recordedRequests.size } >= 2 }
            payload = provider.formatWirePayload(synchronized(provider.recordedRequests) { provider.recordedRequests[1] })
        } finally {
            replies.close()
            chat.close()
            process.close()
        }
        // The receipt is appended before the request goes out, so it is on disk by now.
        val wal = File(ravens.directory.home(primary.id).root, "events.wal")
        val receipts =
            FileAgentEventLog(wal, fsync = false).use { log ->
                log.readFrom(0L).mapNotNull { (it.event as? AgentEvent.PrivacyReceiptRecorded)?.receipt }
            }
        return Seen(payload, receipts.single { it.turnIndex == 2 }.hiddenItems)
    }

    private fun receipt(turn: Int, vararg hidden: HiddenItem, provider: String = "fake") =
        PrivacyReceipt(
            runId = "run",
            provider = provider,
            model = "m",
            destination = "fake://local",
            requestPayloadRedacted = """{"messages":[{"role":"user","content":"hi"}]}""",
            substitutedSecrets = emptyList(),
            timestampMillis = 1_000L + turn,
            turnIndex = turn,
            hiddenItems = hidden.toList(),
        )

    private fun awaitCondition(timeoutMs: Long = 10_000L, predicate: () -> Boolean) {
        awaitValue(timeoutMs) { if (predicate()) Unit else null }
    }

    private fun <T : Any> awaitValue(timeoutMs: Long = 10_000L, value: () -> T?): T {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            flush()
            value()?.let { return it }
            if (System.currentTimeMillis() >= deadline) throw AssertionError("Condition not met within ${timeoutMs}ms")
            Thread.sleep(10L)
        }
    }
}
