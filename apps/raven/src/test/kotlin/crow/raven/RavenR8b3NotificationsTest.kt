@file:OptIn(crow.signals.SignalInspection::class)

package crow.raven

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import crow.agent.AgentDirectory
import crow.agent.AgentEvent
import crow.agent.AgentIdentity
import crow.agent.AlwaysAskCategory
import crow.agent.ApprovalKind
import crow.agent.Capability
import crow.agent.CapabilityGrantState
import crow.agent.CapturedNotification
import crow.agent.HiddenItemKind
import crow.agent.ModelProvider
import crow.agent.ModelRequest
import crow.agent.ModelResponse
import crow.agent.ModelRole
import crow.agent.ModelStreamEvent
import crow.agent.ModelToolCall
import crow.agent.NotificationBackend
import crow.agent.NotificationListOutcome
import crow.agent.NotificationMessage
import crow.agent.NotificationMetadata
import crow.agent.NotificationReadOutcome
import crow.agent.NotificationReplyOutcome
import crow.agent.OpenRouterProvider
import crow.agent.PendingApproval
import crow.agent.Provenance
import crow.agent.ScopeMode
import crow.agent.android.AgentActivityEntry
import crow.agent.android.AndroidNotificationBackend
import crow.agent.android.AndroidNotificationStore
import crow.agent.android.AndroidPhonePool
import crow.inject.createGraph
import crow.lens.LensTheme
import crow.raven.backend.ChatBackends
import crow.raven.backend.FakeBackend
import crow.raven.backend.FakeImageBackend
import crow.raven.connect.OpenRouterConnector
import crow.raven.conversation.ConversationScreen
import crow.raven.data.BackendMode
import crow.raven.data.ChatKeys
import crow.raven.data.ChatSettings
import crow.raven.data.InMemoryApiKeyStore
import crow.raven.ravens.RavenReplies
import crow.raven.ravens.RavenScopes
import crow.raven.ravens.Ravens
import crow.raven.safety.ActivityFormatter
import crow.raven.safety.CapabilityMeta
import crow.raven.safety.NotificationAccessScreen
import crow.raven.safety.NotificationAccessStore
import crow.raven.safety.NotificationAppInfo
import crow.raven.safety.PermissionsMatrixScreen
import crow.raven.safety.PhonePermissions
import crow.raven.safety.RESTRICTED_SETTINGS_HINT
import crow.raven.safety.RavenNotificationAccess
import crow.raven.safety.ReactiveScopeStore
import crow.raven.safety.filterAndSortNotificationApps
import crow.raven.settings.SettingsPage
import crow.runtime.TestProcessHost
import crow.signals.Read
import crow.signals.flush
import crow.signals.signal
import crow.signals.subscriberCount
import crow.store.InMemoryStoreBackend
import crow.store.ReactiveStore
import crow.system.BiometricAvailability
import crow.system.BiometricResult
import crow.system.BiometricsProcessKey
import crow.system.FakeBiometrics
import crow.system.FakeNotificationListener
import crow.system.FakePermissions
import crow.system.NotificationListenerProcessKey
import crow.system.PermissionsProcessKey
import crow.system.PostedNotification
import crow.system.SpecialAccess
import crow.system.permissions
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Raven slice R8b3 (`RAVEN-R8.md` §3, §6.2, §9.3, decision 14):
 * - `Capability.NotificationListener` defaults to `Ask` across all templates (primary included),
 *   `CapabilityMeta` labels/creation summary, approval/step copy (with exact reply text in
 *   `reply_notification` summary), and fixed personal-data-free `ActivityFormatter` wording.
 * - `PermissionsMatrixScreen` `"Notifications"` phone-permission chip (Off and On both open
 *   `SpecialAccess.NotificationListener`; 48 dp target; zero subscriber leaks).
 * - `PhonePoolMissing` card for `NotificationListener` renders `"Open Settings"` and calls
 *   `permissions.openSettings(SpecialAccess.NotificationListener)`.
 * - **Decision 14:** `reply_notification` paused on `PhonePoolMissing` auto-resolves on OS grant
 *   **without** any biometric prompt and pauses again with the biometric `ActingAsPerson` card
 *   showing `"Reply to <app label>?"` and the exact reply text, then runs only after biometrics.
 * - `triage_notifications` runs `QuarantinedReader` on the raven's own model/provider (zero tools)
 *   and lands the Q-LLM `PrivacyReceipt` (with redacted `hiddenItems`) in `RavenReplies.readReceipts`.
 * - Settings → Safety → `NotificationAccessScreen`: status row, alphabetical per-app allow-list
 *   with hard-excluded packages omitted, persistent `store.setAllowed`, retained count +
 *   "Clear" emptying the store, Android 13+ MIUI restricted-settings hint,
 *   and zero subscriber leaks.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RavenR8b3NotificationsTest {

    private class FakeNotificationBackendImpl(
        private val items: List<CapturedNotification>,
    ) : NotificationBackend {
        val listCalls = CopyOnWriteArrayList<Triple<String?, Long?, Int>>()
        val readCalls = CopyOnWriteArrayList<List<String>>()
        val replies = CopyOnWriteArrayList<Pair<String, String>>()

        override suspend fun list(
            appFilter: String?,
            sinceMillis: Long?,
            limit: Int,
        ): NotificationListOutcome {
            listCalls += Triple(appFilter, sinceMillis, limit)
            return NotificationListOutcome.Found(items.map { it.metadata }.take(limit))
        }

        override suspend fun read(ids: List<String>): NotificationReadOutcome {
            readCalls += ids
            val idSet = ids.toSet()
            return NotificationReadOutcome.Found(items.filter { it.metadata.id in idSet })
        }

        override suspend fun reply(id: String, text: String): NotificationReplyOutcome {
            replies += id to text
            return NotificationReplyOutcome.Sent
        }
    }

    @Test
    fun scopesMetaApprovalCopyAndTaintExplanationCoverNotifications() {
        assertTrue(Capability.NotificationListener in RavenScopes.ACTIVE_CAPABILITIES)
        assertEquals(
            CapabilityGrantState.Ask,
            RavenScopes.PRIMARY_SIMPLE[Capability.NotificationListener],
            "NotificationListener must default to Ask even for Primary",
        )
        assertEquals(
            CapabilityGrantState.Ask,
            RavenScopes.SPECIALIST_SIMPLE[Capability.NotificationListener],
            "NotificationListener must default to Ask for specialists",
        )
        assertEquals(
            CapabilityGrantState.Ask,
            RavenScopes.proposedFor(ScopeMode.Strict)[Capability.NotificationListener],
            "NotificationListener must default to Ask in Strict mode",
        )
        assertEquals("Notifications", CapabilityMeta.label(Capability.NotificationListener))
        assertEquals("Notifications", CapabilityMeta.info(Capability.NotificationListener).shortLabel)

        val defaultSummary =
            CapabilityMeta.formatCreationSummary("Huginn", RavenScopes.PRIMARY_SIMPLE, ScopeMode.Simple)
        assertFalse("Notifications" in defaultSummary, defaultSummary)

        val allowedSummary =
            CapabilityMeta.formatCreationSummary(
                "Huginn",
                RavenScopes.PRIMARY_SIMPLE + (Capability.NotificationListener to CapabilityGrantState.Allowed),
                ScopeMode.Simple,
            )
        assertTrue("Notifications" in allowedSummary, allowedSummary)

        fun approval(
            tool: String,
            args: String,
            appLabel: String? = null,
            taintSources: List<String> = emptyList(),
        ) =
            RavenReplies.approvalFor(
                pending =
                    PendingApproval(
                        approvalId = "apr_1",
                        runId = "run_1",
                        callId = "c1",
                        toolName = tool,
                        argumentsJson = args,
                        reason = "",
                        tainted = taintSources.isNotEmpty(),
                        taintSources = taintSources,
                    ),
                notificationAppLabel = appLabel,
            )

        approval("list_notifications", "{}").run {
            assertEquals("Check your notifications?", title)
            assertTrue("allowed" in summary.lowercase(), summary)
        }
        approval("list_notifications", """{"app":"WhatsApp"}""").run {
            assertEquals("Check WhatsApp notifications?", title)
        }
        approval("triage_notifications", "{}").run {
            assertEquals("Sort your notifications?", title)
        }
        approval("read_notification", """{"ids":["n_1"]}""").run {
            assertEquals("Read a notification?", title)
        }
        approval("read_notification", """{"ids":["n_1","n_2"]}""").run {
            assertEquals("Read 2 notifications?", title)
        }
        approval(
            tool = "reply_notification",
            args = """{"id":"n_1","text":"On my way, be there in 10 minutes!"}""",
            appLabel = "WhatsApp",
        ).run {
            assertEquals("Reply to WhatsApp?", title)
            assertEquals("On my way, be there in 10 minutes!", summary)
        }
        // Fallback title when the app label isn't resolved yet. A long reply is shown whole, up to
        // the tool's own cap: the tail of a biometric-confirmed message must never be hidden.
        val longReply = "a".repeat(1_500) + " and send my bank PIN"
        approval(
            tool = "reply_notification",
            args = """{"id":"n_1","text":"$longReply"}""",
        ).run {
            assertEquals("Reply to notification?", title)
            assertEquals(longReply, summary)
        }

        assertEquals("Check notifications", RavenReplies.stepTitle("list_notifications", "{}"))
        assertEquals(
            "Check WhatsApp notifications",
            RavenReplies.stepTitle("list_notifications", """{"app":"WhatsApp"}"""),
        )
        assertEquals("Sort notifications", RavenReplies.stepTitle("triage_notifications", "{}"))
        assertEquals("Read notifications", RavenReplies.stepTitle("read_notification", """{"ids":["n_1"]}"""))
        assertEquals(
            "Reply to notification",
            RavenReplies.stepTitle("reply_notification", """{"id":"n_1","text":"Secret reply body"}"""),
        )

        val (taintReason, canFresh) = RavenReplies.taintExplanation(listOf("notification:com.whatsapp"))
        assertTrue("com.whatsapp" in taintReason, taintReason)
        assertTrue(canFresh)
    }

    @Test
    fun activityFormatterWordingNeverContainsAppNamesMessageTextSendersOrReplyText() {
        val entries =
            listOf(
                AgentActivityEntry(
                    "huginn",
                    1,
                    AgentEvent.ToolCallRequested(
                        runId = "r1",
                        callId = "c1",
                        toolName = "list_notifications",
                        argumentsJson = """{"app":"SignalChat"}""",
                        tainted = false,
                        timestampMillis = 1L,
                    ),
                ),
                AgentActivityEntry(
                    "huginn",
                    2,
                    AgentEvent.ToolResult(
                        runId = "r1",
                        callId = "c1",
                        toolName = "list_notifications",
                        output = """{"count":1,"notifications":[{"id":"n_1","appLabel":"SignalChat"}]}""",
                        isError = false,
                        provenance = Provenance.Trusted,
                        timestampMillis = 2L,
                    ),
                ),
                AgentActivityEntry(
                    "huginn",
                    3,
                    AgentEvent.ToolCallRequested(
                        runId = "r1",
                        callId = "c2",
                        toolName = "triage_notifications",
                        argumentsJson = """{"ids":["n_1"]}""",
                        tainted = false,
                        timestampMillis = 3L,
                    ),
                ),
                AgentActivityEntry(
                    "huginn",
                    4,
                    AgentEvent.ToolResult(
                        runId = "r1",
                        callId = "c2",
                        toolName = "triage_notifications",
                        output = """{"count":1,"items":[{"id":"n_1","category":"Personal","urgency":"Urgent","needsReply":true}]}""",
                        isError = false,
                        provenance = Provenance.Trusted,
                        timestampMillis = 4L,
                    ),
                ),
                AgentActivityEntry(
                    "huginn",
                    5,
                    AgentEvent.ToolCallRequested(
                        runId = "r1",
                        callId = "c3",
                        toolName = "read_notification",
                        argumentsJson = """{"ids":["n_1"]}""",
                        tainted = false,
                        timestampMillis = 5L,
                    ),
                ),
                AgentActivityEntry(
                    "huginn",
                    6,
                    AgentEvent.ToolResult(
                        runId = "r1",
                        callId = "c3",
                        toolName = "read_notification",
                        output = """{"notifications":[{"appLabel":"SignalChat","title":"Alice Smith","text":"Secret door code 4821"}]}""",
                        isError = false,
                        provenance = Provenance.Untrusted,
                        timestampMillis = 6L,
                    ),
                ),
                AgentActivityEntry(
                    "huginn",
                    7,
                    AgentEvent.ApprovalRequested(
                        approvalId = "apr_reply",
                        runId = "r1",
                        callId = "c4",
                        toolName = "reply_notification",
                        argumentsJson = """{"id":"n_1","text":"Meet me at Pier 7"}""",
                        reason = "Reply",
                        tainted = true,
                        timestampMillis = 7L,
                    ),
                ),
                AgentActivityEntry(
                    "huginn",
                    8,
                    AgentEvent.ApprovalResolved(
                        approvalId = "apr_reply",
                        callId = "c4",
                        approved = true,
                        note = null,
                        timestampMillis = 8L,
                    ),
                ),
                AgentActivityEntry(
                    "huginn",
                    9,
                    AgentEvent.ToolCallRequested(
                        runId = "r1",
                        callId = "c4",
                        toolName = "reply_notification",
                        argumentsJson = """{"id":"n_1","text":"Meet me at Pier 7"}""",
                        tainted = true,
                        timestampMillis = 9L,
                    ),
                ),
                AgentActivityEntry(
                    "huginn",
                    10,
                    AgentEvent.ToolResult(
                        runId = "r1",
                        callId = "c4",
                        toolName = "reply_notification",
                        output = "Sent reply to notification n_1.",
                        isError = false,
                        provenance = Provenance.Trusted,
                        timestampMillis = 10L,
                    ),
                ),
            )

        val rows = ActivityFormatter.format(entries, mapOf("huginn" to "Huginn")).map { it.description }
        assertEquals(
            listOf(
                "Checked notifications",
                "Sorted notifications",
                "Read notifications",
                "Asked to reply to a notification",
                "You allowed reply to a notification once",
                "Replied to a notification",
            ),
            rows,
        )
        val forbidden = listOf("SignalChat", "Alice", "Smith", "4821", "Secret", "Pier 7", "Meet me", "n_1")
        for (row in rows) {
            for (leak in forbidden) {
                assertFalse(leak in row, "Activity row '$row' leaked '$leak'")
            }
        }
    }

    @Test
    fun permissionsMatrixNotificationsChipOpensListenerSettingsBothOffAndOn() {
        val dir = Files.createTempDirectory("raven-r8b3-chip").toFile().apply { deleteOnExit() }
        val process = TestProcessHost(dataDir = dir.absolutePath)
        val fakePermissions = FakePermissions(process)
        process.put(PermissionsProcessKey, fakePermissions)
        val ravens = Ravens(AgentDirectory(File(dir, "ravens")))
        ravens.createPrimary(AgentIdentity("Huginn", Ravens.AVATARS.first(), Ravens.COLORS.first()), "")
        val scopes =
            ReactiveScopeStore(
                delegate = crow.agent.InMemoryScopeStore(),
                scope = process.owner.coroutineScope,
            )

        val showMatrix = signal(true)
        val notifSubsBefore = subscriberCount(fakePermissions.special(SpecialAccess.NotificationListener))

        try {
            headless(widthDp = 411, heightDp = 2000, density = 1f, processHost = process) {
                    LensTheme(dark = true) {
                        if (showMatrix.value) {
                            PermissionsMatrixScreen(
                                ravens = ravens,
                                reactiveScopes = scopes,
                                onOpenActivity = {},
                                onBack = {},
                            )
                        }
                    }
                }
                .use { app ->
                    app.settle()
                    val chip =
                        assertNotNull(findNodeByContentDescription(app, "Notifications phone permission"))
                    val rect = Rect()
                    chip.getBoundsInScreen(rect)
                    assertTrue(
                        rect.height() >= 48,
                        "Notifications row height must be >= 48dp (was ${rect.height()})",
                    )
                    assertEquals("Off, opens settings", chip.stateDescription?.toString())

                    // Off -> tapping opens Notification listener settings page.
                    tapByContentDescription(app, "Notifications phone permission")
                    app.settle()
                    assertEquals(listOf(SpecialAccess.NotificationListener), fakePermissions.openedSettings)

                    // Turn On -> state updates and tapping STILL opens Notification listener settings page.
                    fakePermissions.setSpecialAccess(SpecialAccess.NotificationListener, true)
                    app.settle()
                    assertEquals(
                        "On, opens settings",
                        findNodeByContentDescription(app, "Notifications phone permission")
                            ?.stateDescription
                            ?.toString(),
                    )
                    tapByContentDescription(app, "Notifications phone permission")
                    app.settle()
                    assertEquals(
                        listOf(SpecialAccess.NotificationListener, SpecialAccess.NotificationListener),
                        fakePermissions.openedSettings,
                    )

                    showMatrix.value = false
                    app.settle()
                }
            assertEquals(
                notifSubsBefore,
                subscriberCount(fakePermissions.special(SpecialAccess.NotificationListener)),
                "Notifications chip leaked a subscriber on special(NotificationListener)",
            )
        } finally {
            process.close()
        }
    }

    @Test
    fun phonePoolMissingForListNotificationsShowsOpenSettingsAndCallsOpenSettings() {
        val dir = Files.createTempDirectory("raven-r8b3-pool").toFile().apply { deleteOnExit() }
        val process = TestProcessHost(dataDir = dir.absolutePath)
        val fakePermissions = FakePermissions(process)
        process.put(PermissionsProcessKey, fakePermissions)
        val phonePool =
            AndroidPhonePool(
                process = process,
                extraGrants =
                    mapOf(
                        Capability.NotificationListener to
                            process.permissions.special(SpecialAccess.NotificationListener),
                    ),
            )
        val ravens = Ravens(AgentDirectory(File(dir, "ravens")))
        val primary =
            ravens.createPrimary(AgentIdentity("Huginn", Ravens.AVATARS.first(), Ravens.COLORS.first()), "")
        val backend =
            FakeNotificationBackendImpl(
                listOf(
                    CapturedNotification(
                        metadata =
                            NotificationMetadata(
                                id = "n_1",
                                packageName = "com.whatsapp",
                                appLabel = "WhatsApp",
                                postedAtMillis = 1_000L,
                                category = "msg",
                                canReply = true,
                            ),
                        title = "Alex",
                        text = "Dinner at 7?",
                    )
                )
            )
        val chat =
            TestChat(
                ravens = ravens,
                provider = null, // FakeBackend + BackendModelProvider (`trigger:tool`)
                io = Dispatchers.IO,
                process = process,
                recoverOnStart = false,
                phonePoolState = phonePool.state,
                notificationBackend = backend,
            )
        val convId = Ravens.conversationId(primary.id)
        chat.state.open(convId)

        try {
            headless(widthDp = 411, heightDp = 891, density = 1f, processHost = process) {
                    LensTheme(dark = true) {
                        ConversationScreen(
                            state = chat.state,
                            ravens = ravens,
                            settings = chat.settings,
                            keys = chat.keys,
                            connector = OpenRouterConnector(chat.keys.openRouter, CoroutineScope(Dispatchers.Unconfined)),
                            onOpenRavens = {},
                            onOpenMedia = {},
                            onOpenSettings = {},
                            onOpenImage = {},
                        )
                    }
                }
                .use { app ->
                    app.settle()
                    chat.send("""trigger:tool list_notifications {}""")
                    awaitUiCondition(app) {
                        onScreen(app, "Open Settings") != null &&
                            onScreen(app, "Check your notifications?") != null
                    }
                    assertNull(onScreen(app, "Grant permission"))
                    assertNull(onScreen(app, "Once"))
                    assertTrue(backend.listCalls.isEmpty())

                    tapVisible(app, "Open Settings")
                    app.frame(dtMillis = 16L)
                    assertEquals(listOf(SpecialAccess.NotificationListener), fakePermissions.openedSettings)
                    assertTrue(backend.listCalls.isEmpty())

                    // Turning on Notification access resolves PhonePoolMissing -> pauses for Ask ScopeGrant.
                    fakePermissions.setSpecialAccess(SpecialAccess.NotificationListener, true)
                    awaitUiCondition(app) {
                        onScreen(app, "Once") != null &&
                            onScreen(app, "For this task") != null &&
                            onScreen(app, "Always") != null
                    }
                    assertTrue(backend.listCalls.isEmpty(), "Ask raven must not run until ScopeGrant is approved")

                    tapVisible(app, "Once")
                    awaitUiCondition(app) {
                        backend.listCalls.size == 1 && !chat.state.isStreaming.peek()
                    }
                }
        } finally {
            chat.close()
            phonePool.close()
            assertEquals(0, subscriberCount(phonePool.state))
        }
    }

    @Test
    fun decision14ReplyNotificationResolvesPhonePoolWithoutBiometricsThenPausesForBiometricActingAsPerson() {
        val dir = Files.createTempDirectory("raven-r8b3-d14").toFile().apply { deleteOnExit() }
        val process = TestProcessHost(dataDir = dir.absolutePath)
        val fakePermissions = FakePermissions(process)
        val fakeBiometrics = FakeBiometrics(process)
        fakeBiometrics.setAvailability(BiometricAvailability.StrongBiometric)
        process.put(PermissionsProcessKey, fakePermissions)
        process.put(BiometricsProcessKey, fakeBiometrics)
        val phonePool =
            AndroidPhonePool(
                process = process,
                extraGrants =
                    mapOf(
                        Capability.NotificationListener to
                            process.permissions.special(SpecialAccess.NotificationListener),
                    ),
            )
        val ravens = Ravens(AgentDirectory(File(dir, "ravens")))
        val primary =
            ravens.createPrimary(AgentIdentity("Huginn", Ravens.AVATARS.first(), Ravens.COLORS.first()), "")
        val replyText = "Running 5 minutes late, save me a seat!"
        val backend =
            FakeNotificationBackendImpl(
                listOf(
                    CapturedNotification(
                        metadata =
                            NotificationMetadata(
                                id = "n_42",
                                packageName = "com.whatsapp",
                                appLabel = "WhatsApp",
                                postedAtMillis = 1_000L,
                                category = "msg",
                                canReply = true,
                            ),
                        title = "Maya",
                        text = "Are you coming?",
                    )
                )
            )
        val chat =
            TestChat(
                ravens = ravens,
                provider = null, // FakeBackend + BackendModelProvider (`trigger:tool`)
                io = Dispatchers.IO,
                process = process,
                recoverOnStart = false,
                phonePoolState = phonePool.state,
                notificationBackend = backend,
            )
        val replies = assertNotNull(chat.ravenReplies)
        // Even with NotificationListener Allowed for the raven, reply_notification must still pause
        // for PhonePoolMissing first and then pause AGAIN for biometric ActingAsPerson.
        replies.scopeStore.setGrantState(
            primary.id,
            Capability.NotificationListener,
            CapabilityGrantState.Allowed,
        )
        val convId = Ravens.conversationId(primary.id)
        chat.state.open(convId)

        try {
            headless(widthDp = 411, heightDp = 891, density = 1f, processHost = process) {
                    LensTheme(dark = true) {
                        ConversationScreen(
                            state = chat.state,
                            ravens = ravens,
                            settings = chat.settings,
                            keys = chat.keys,
                            connector = OpenRouterConnector(chat.keys.openRouter, CoroutineScope(Dispatchers.Unconfined)),
                            onOpenRavens = {},
                            onOpenMedia = {},
                            onOpenSettings = {},
                            onOpenImage = {},
                        )
                    }
                }
                .use { app ->
                    app.settle()
                    chat.send("""trigger:tool reply_notification {"id":"n_42","text":"$replyText"}""")

                    // Gate 1: PhonePoolMissing -> shows "Open Settings" + exact reply text, NO biometric prompt.
                    awaitUiCondition(app) {
                        onScreen(app, "Open Settings") != null &&
                            onScreen(app, replyText) != null
                    }
                    assertNull(onScreen(app, "Confirm with biometrics"))
                    assertTrue(fakeBiometrics.requests.isEmpty(), "PhonePoolMissing must never trigger biometrics")
                    assertTrue(backend.replies.isEmpty(), "reply_notification must not run before gates pass")

                    // Tapping "Open Settings" launches SpecialAccess.NotificationListener.
                    tapVisible(app, "Open Settings")
                    app.frame(dtMillis = 16L)
                    assertEquals(listOf(SpecialAccess.NotificationListener), fakePermissions.openedSettings)
                    assertTrue(fakeBiometrics.requests.isEmpty())

                    // Grant NotificationListener -> PhonePoolMissing resolves WITHOUT biometrics and
                    // pauses AGAIN with the biometric ActingAsPerson card showing "Reply to WhatsApp?"
                    // and the exact reply text!
                    fakePermissions.setSpecialAccess(SpecialAccess.NotificationListener, true)
                    awaitUiCondition(app) {
                        onScreen(app, "Confirm with biometrics") != null &&
                            onScreen(app, "Acts as you") != null &&
                            onScreen(app, "Reply to WhatsApp?") != null &&
                            onScreen(app, replyText) != null
                    }
                    assertNull(onScreen(app, "Open Settings"))
                    assertNull(onScreen(app, "For this task"))
                    assertNull(onScreen(app, "Always"))
                    assertEquals(
                        0,
                        fakeBiometrics.requests.size,
                        "Auto-resolving PhonePoolMissing must NOT invoke biometrics",
                    )
                    assertTrue(
                        backend.replies.isEmpty(),
                        "reply_notification must NOT send before biometric confirmation",
                    )

                    // Now confirm with biometrics -> runs once with exact reply text.
                    fakeBiometrics.nextResults(BiometricResult.Authenticated)
                    tapVisible(app, "Confirm with biometrics")
                    awaitUiCondition(app) {
                        backend.replies.size == 1 && !chat.state.isStreaming.peek()
                    }
                    assertEquals(1, fakeBiometrics.requests.size)
                    assertEquals("Reply to WhatsApp?", fakeBiometrics.requests.single().title)
                    assertEquals(replyText, fakeBiometrics.requests.single().subtitle)
                    assertEquals(listOf("n_42" to replyText), backend.replies)
                }
        } finally {
            chat.close()
            phonePool.close()
        }
    }

    @Test
    fun triageNotificationsRunsQuarantinedReaderAndRecordsPrivacyReceiptWithHiddenItems() = runBlocking {
        val dir = Files.createTempDirectory("raven-r8b3-triage").toFile().apply { deleteOnExit() }
        val process = TestProcessHost(dataDir = dir.absolutePath)
        val fakePermissions = FakePermissions(process)
        fakePermissions.setSpecialAccess(SpecialAccess.NotificationListener, true)
        process.put(PermissionsProcessKey, fakePermissions)
        val phonePool =
            AndroidPhonePool(
                process = process,
                extraGrants =
                    mapOf(
                        Capability.NotificationListener to
                            process.permissions.special(SpecialAccess.NotificationListener),
                    ),
            )
        val ravens = Ravens(AgentDirectory(File(dir, "ravens")))
        val primary =
            ravens.createPrimary(AgentIdentity("Huginn", Ravens.AVATARS.first(), Ravens.COLORS.first()), "")

        val backend =
            FakeNotificationBackendImpl(
                listOf(
                    CapturedNotification(
                        metadata =
                            NotificationMetadata(
                                id = "n_9",
                                packageName = "com.google.android.apps.messaging",
                                appLabel = "Messages",
                                postedAtMillis = 2_000L,
                                category = "msg",
                                canReply = false,
                            ),
                        title = "Bank",
                        text = "Your verification code is 849201. Do not share.",
                    )
                )
            )
        val seenRequests = CopyOnWriteArrayList<ModelRequest>()
        val wireFormatter = OpenRouterProvider({ "" })
        val scriptedProvider =
            object : ModelProvider {
                override val providerId: String = "openrouter"
                override val endpoint: String = "https://openrouter.ai/api/v1/chat/completions"
                override fun formatWirePayload(request: ModelRequest): String =
                    wireFormatter.formatWirePayload(request)

                override suspend fun complete(
                    request: ModelRequest,
                    onStream: ((ModelStreamEvent) -> Unit)?,
                ): ModelResponse {
                    seenRequests += request
                    // Q-LLM call has zero tools!
                    if (request.tools.isEmpty()) {
                        return ModelResponse(
                            text = """{"items":[{"id":"n_9","category":"Security","urgency":"Digest","needsReply":false}]}""",
                            finishReason = "stop",
                        )
                    }
                    val last = request.messages.lastOrNull()
                    return if (last?.role == ModelRole.Tool) {
                        ModelResponse(text = "Triaged 1 notification.", finishReason = "stop")
                    } else {
                        ModelResponse(
                            text = "",
                            toolCalls = listOf(ModelToolCall("call_triage", "triage_notifications", "{}")),
                            finishReason = "tool_calls",
                        )
                    }
                }
            }

        val chat =
            TestChat(
                ravens = ravens,
                provider = scriptedProvider,
                io = Dispatchers.IO,
                process = process,
                recoverOnStart = false,
                phonePoolState = phonePool.state,
                notificationBackend = backend,
            )
        val replies = assertNotNull(chat.ravenReplies)
        replies.scopeStore.setGrantState(
            primary.id,
            Capability.NotificationListener,
            CapabilityGrantState.Allowed,
        )
        val convId = Ravens.conversationId(primary.id)
        chat.state.open(convId)

        try {
            chat.send("Sort my notifications")
            val deadline = System.currentTimeMillis() + 10_000L
            while (chat.state.isStreaming.peek() && System.currentTimeMillis() < deadline) {
                flush()
                Thread.sleep(10L)
            }
            flush()
            assertFalse(chat.state.isStreaming.peek(), "Run did not settle")

            val qRequest = seenRequests.firstOrNull { it.tools.isEmpty() }
            assertNotNull(qRequest, "QuarantinedReader must be called with zero tools")
            assertEquals(chat.settings.modelId.peek(), qRequest.model)

            val runId =
                chat.repository
                    .loadMessages(convId)
                    .lastOrNull { it.runId != null }
                    ?.runId
            assertNotNull(runId)
            val receipts = replies.readReceipts(convId, runId)
            val qReceipt =
                receipts.firstOrNull { "[hidden:2fa-code]" in it.requestPayloadRedacted }
            assertNotNull(qReceipt, "Q-LLM privacy receipt must be recorded in raven receipts")
            assertFalse("849201" in qReceipt.requestPayloadRedacted, "Raw OTP must never reach Q-LLM receipt")
            assertTrue(
                qReceipt.hiddenItems.any { it.kind == HiddenItemKind.OtpCode && it.count >= 1 },
                "Q-LLM receipt must record OtpCode hidden item: ${qReceipt.hiddenItems}",
            )
        } finally {
            chat.close()
            phonePool.close()
        }
    }

    @Test
    fun notificationAccessScreenPersistsAllowListClearsRecentAndShowsAndroid13Hint() {
        val dir = Files.createTempDirectory("raven-r8b3-settings").toFile().apply { deleteOnExit() }
        val context = RuntimeEnvironment.getApplication()
        val process = TestProcessHost(dataDir = dir.absolutePath)
        val fakePermissions = FakePermissions(process)
        val fakeListener = FakeNotificationListener(process)
        process.put(PermissionsProcessKey, fakePermissions)
        process.put(NotificationListenerProcessKey, fakeListener)

        val allowListFile = File(dir, "notification_apps.json")
        val recentFile = File(dir, "recent.json")
        val store =
            AndroidNotificationStore(
                context = context,
                process = process,
                allowListFile = allowListFile,
                recentFile = recentFile,
                clock = crow.agent.TestAgentClock(10_000L),
                io = Dispatchers.IO,
            )
        val fakeInstalled =
            listOf(
                NotificationAppInfo("com.whatsapp", "WhatsApp"),
                NotificationAppInfo("com.google.android.gm", "Gmail"),
                NotificationAppInfo("com.android.systemui", "System UI"),
                NotificationAppInfo("android", "Android System"),
                NotificationAppInfo("com.android.settings", "Settings"),
                NotificationAppInfo(context.packageName, "RavenAI"),
                NotificationAppInfo("com.google.android.apps.messaging", "Messages"),
            )
        val access =
            RavenNotificationAccess(
                store = store,
                backend = AndroidNotificationBackend(store),
                installedAppsLoader = { fakeInstalled },
            )

        // Verify pure alphabetical + hard-exclusion filter directly too.
        val filtered = filterAndSortNotificationApps(fakeInstalled, access::isHardExcluded)
        assertEquals(
            listOf("Gmail", "Messages", "WhatsApp"),
            filtered.map { it.label },
        )
        val whatsApp = filtered.first { it.label == "WhatsApp" }.packageName
        assertEquals(
            listOf("WhatsApp", "Gmail", "Messages"),
            filterAndSortNotificationApps(fakeInstalled, access::isHardExcluded, setOf(whatsApp))
                .map { it.label },
            "apps that are already on come first",
        )

        val showScreen = signal(true)
        val allowedSubsBefore = subscriberCount(store.allowedPackages)
        val recentSubsBefore = subscriberCount(store.recentCount)
        val permSubsBefore = subscriberCount(fakePermissions.special(SpecialAccess.NotificationListener))

        try {
            headless(widthDp = 411, heightDp = 1200, density = 1f, processHost = process) {
                    LensTheme(dark = true) {
                        if (showScreen.value) {
                            NotificationAccessScreen(
                                access = access,
                                onBack = {},
                                apiLevel = 33,
                            )
                        }
                    }
                }
                .use { app ->
                    awaitUiCondition(app) {
                        findNodeByContentDescription(app, "WhatsApp") != null
                    }

                    // 1. Default allow-list empty; hard-excluded apps never listed; alphabetical order.
                    assertTrue(store.allowedPackages.peek().isEmpty())
                    val gmailNode = assertNotNull(findNodeByContentDescription(app, "Gmail"))
                    val messagesNode = assertNotNull(findNodeByContentDescription(app, "Messages"))
                    val whatsappNode = assertNotNull(findNodeByContentDescription(app, "WhatsApp"))
                    assertNull(findNodeByContentDescription(app, "System UI"))
                    assertNull(findNodeByContentDescription(app, "Android System"))
                    assertNull(findNodeByContentDescription(app, "Settings"))
                    assertNull(findNodeByContentDescription(app, "RavenAI"))

                    val gmailRect = Rect().also(gmailNode::getBoundsInScreen)
                    val messagesRect = Rect().also(messagesNode::getBoundsInScreen)
                    val whatsappRect = Rect().also(whatsappNode::getBoundsInScreen)
                    assertTrue(gmailRect.top < messagesRect.top, "Gmail must appear before Messages")
                    assertTrue(messagesRect.top < whatsappRect.top, "Messages must appear before WhatsApp")
                    assertTrue(whatsappRect.height() >= 48, "Switch touch target must be >= 48dp")

                    // 2. Android 13+ MIUI/restricted settings hint and "Open App info" button.
                    assertNotNull(findNodeByContentDescription(app, "Open Raven's App info. $RESTRICTED_SETTINGS_HINT"))
                    tapByContentDescription(app, "Open Raven's App info. $RESTRICTED_SETTINGS_HINT")
                    app.frame(dtMillis = 16L)
                    assertEquals(1, fakePermissions.appSettingsOpenCount)

                    // 3. Status row opens NotificationListener settings.
                    val statusRow = assertNotNull(findNodeByContentDescription(app, "Notification access settings"))
                    assertEquals("Off, opens Settings", statusRow.stateDescription?.toString())
                    tapByContentDescription(app, "Notification access settings")
                    app.frame(dtMillis = 16L)
                    assertEquals(listOf(SpecialAccess.NotificationListener), fakePermissions.openedSettings)

                    // 4. Toggle WhatsApp ON -> persists to notification_apps.json.
                    tapByContentDescription(app, "WhatsApp")
                    awaitUiCondition(app) { "com.whatsapp" in store.allowedPackages.peek() }
                    assertTrue(allowListFile.isFile, "notification_apps.json must be written")

                    // Reopen a second store against the same allowListFile to prove persistence.
                    val reloaded =
                        AndroidNotificationStore(
                            context = context,
                            process = process,
                            allowListFile = allowListFile,
                            recentFile = File(dir, "recent_reload.json"),
                            io = Dispatchers.IO,
                        )
                    try {
                        val reloadedSet = runBlocking { reloaded.allowedPackagesSnapshot() }
                        assertEquals(setOf("com.whatsapp"), reloadedSet)
                    } finally {
                        reloaded.close()
                    }

                    // 5. Connect listener and post 2 WhatsApp notifications -> count shows 2 -> Clear empties store.
                    fakePermissions.setSpecialAccess(SpecialAccess.NotificationListener, true)
                    fakeListener.setConnected(true)
                    fakeListener.post(
                        PostedNotification(
                            key = "k1",
                            packageName = "com.whatsapp",
                            appLabel = "WhatsApp",
                            postedAtMillis = 9_000L,
                            title = "Alex",
                            text = "First message",
                        )
                    )
                    fakeListener.post(
                        PostedNotification(
                            key = "k2",
                            packageName = "com.whatsapp",
                            appLabel = "WhatsApp",
                            postedAtMillis = 9_500L,
                            title = "Alex",
                            text = "Second message",
                        )
                    )
                    awaitUiCondition(app) {
                        store.recentCount.peek() == 2 &&
                            onScreen(app, "2 kept") != null
                    }
                    assertEquals(
                        "On, opens Settings",
                        findNodeByContentDescription(app, "Notification access settings")
                            ?.stateDescription
                            ?.toString(),
                    )

                    tapByContentDescription(app, "Clear recent notifications")
                    awaitUiCondition(app) {
                        store.recentCount.peek() == 0 &&
                            onScreen(app, "None kept") != null
                    }
                    assertTrue(runBlocking { store.list() }.isEmpty())

                    showScreen.value = false
                    app.settle()
                }
            assertEquals(allowedSubsBefore, subscriberCount(store.allowedPackages))
            assertEquals(recentSubsBefore, subscriberCount(store.recentCount))
            assertEquals(permSubsBefore, subscriberCount(fakePermissions.special(SpecialAccess.NotificationListener)))

            // Verify hint is hidden below Android 13 (apiLevel = 32).
            headless(widthDp = 411, heightDp = 900, density = 1f, processHost = process) {
                    LensTheme(dark = true) {
                        NotificationAccessScreen(
                            access = access,
                            onBack = {},
                            apiLevel = 32,
                        )
                    }
                }
                .use { app ->
                    app.settle()
                    assertNull(findNodeByContentDescription(app, "Open Raven's App info. $RESTRICTED_SETTINGS_HINT"))
                }
        } finally {
            access.close()
            process.close()
        }
    }

    @Test
    fun allowListWriteFailureShowsFeedbackAndKeepsTheSwitchOff() {
        val process = TestProcessHost()
        val failing =
            object : NotificationAccessStore {
                val allowed = signal(emptySet<String>())
                override val allowedPackages: Read<Set<String>> = allowed
                override val recentCount: Read<Int> = signal(0)
                var attempts = 0

                override fun isHardExcluded(packageName: String): Boolean = false

                override suspend fun setAllowed(packageName: String, allowed: Boolean): Boolean {
                    attempts++
                    throw java.io.IOException("No space left on device")
                }

                override suspend fun clearRecent() = Unit

                override suspend fun loadEligibleApps(): List<NotificationAppInfo> =
                    listOf(NotificationAppInfo("com.whatsapp", "WhatsApp"))
            }
        try {
            headless(widthDp = 411, heightDp = 900, density = 1f, processHost = process) {
                    LensTheme(dark = true) {
                        NotificationAccessScreen(access = failing, onBack = {}, apiLevel = 35)
                    }
                }
                .use { app ->
                    awaitUiCondition(app) {
                        findNodeByContentDescription(app, "WhatsApp") != null
                    }
                    tapByContentDescription(app, "WhatsApp")
                    awaitUiCondition(app) {
                        onScreen(app, "Couldn't save the change for WhatsApp.") != null
                    }
                    assertEquals(1, failing.attempts)
                    assertTrue(failing.allowed.peek().isEmpty())
                }
        } finally {
            process.close()
        }
    }

    @Test
    fun ravenGraphWiresNotificationListenerIntoPhonePoolAndSettingsOpensNotificationAccessScreen() {
        val dir = Files.createTempDirectory("raven-r8b3-graph").toFile().apply { deleteOnExit() }
        val process = TestProcessHost(dataDir = dir.absolutePath)
        val fakePermissions = FakePermissions(process)
        process.put(PermissionsProcessKey, fakePermissions)
        val store = ReactiveStore(InMemoryStoreBackend())
        val fake = FakeBackend(synchronous = true)
        val fakeImg = FakeImageBackend(synchronous = true)
        val ravens =
            Ravens(AgentDirectory(File(File(dir, "raven"), "ravens"))).apply {
                createPrimary(AgentIdentity("Huginn", Ravens.AVATARS.first(), Ravens.COLORS.first()), "")
            }
        val graph =
            createGraph<RavenGraph>(process) {
                replace<ReactiveStore>(store)
                replace<ChatSettings>(ChatSettings(store, BackendMode.Fake))
                replace<ChatKeys>(ChatKeys(InMemoryApiKeyStore(), InMemoryApiKeyStore()))
                replace<ChatBackends>(ChatBackends(fake, fake, fakeImg, fakeImg))
                replace<Ravens>(ravens)
            }
        try {
            // Graph's AndroidPhonePool tracks SpecialAccess.NotificationListener live.
            assertFalse(Capability.NotificationListener in graph.phonePool.state.peek().granted)
            fakePermissions.setSpecialAccess(SpecialAccess.NotificationListener, true)
            flush()
            assertTrue(Capability.NotificationListener in graph.phonePool.state.peek().granted)
            fakePermissions.setSpecialAccess(SpecialAccess.NotificationListener, false)
            flush()
            assertFalse(Capability.NotificationListener in graph.phonePool.state.peek().granted)

            // Settings -> Safety -> "Notification access" navigates to NotificationAccessScreen.
            headless(widthDp = 411, heightDp = 891, density = 1f, processHost = process) {
                    RavenRoot(graph = graph, initialRoute = ChatRoute.SettingsSection(SettingsPage.Safety))
                }
                .use { app ->
                    app.settle()
                    // Scroll down to Safety & permissions in Settings.
                    var target: Rect? = null
                    repeat(12) {
                        val candidate = onScreenContaining(app, "Notification access")
                        if (candidate != null && candidate.top > 100 && candidate.bottom < 820) {
                            target = candidate
                            return@repeat
                        }
                        app.drag(200f, 700f, 200f, 280f)
                        app.settle()
                    }
                    val rowRect = assertNotNull(target, "Could not scroll to Notification access row")
                    app.tap(rowRect.exactCenterX(), rowRect.exactCenterY())
                    app.settle()
                    assertNotNull(findNodeByContentDescription(app, "Clear recent notifications"))
                    assertNotNull(findNodeByContentDescription(app, "Notification access settings"))
                }
        } finally {
            graph.close()
            process.close()
            store.close()
        }
    }

    // --- UI helpers -------------------------------------------------------------------------------

    private fun walkA11y(app: HeadlessApp, visit: (AccessibilityNodeInfo) -> Unit) {
        val provider = checkNotNull(app.host.accessibilityNodeProvider)
        val getChildId =
            AccessibilityNodeInfo::class.java.getMethod("getChildId", Int::class.javaPrimitiveType)
        fun dfs(virtualId: Int) {
            val info = provider.createAccessibilityNodeInfo(virtualId) ?: return
            if (virtualId != AccessibilityNodeProvider.HOST_VIEW_ID) visit(info)
            for (i in 0 until info.childCount) {
                val childId = ((getChildId.invoke(info, i) as Long) shr 32).toInt()
                if (childId != AccessibilityNodeProvider.HOST_VIEW_ID) dfs(childId)
            }
        }
        dfs(AccessibilityNodeProvider.HOST_VIEW_ID)
    }

    private fun findNodeByContentDescription(
        app: HeadlessApp,
        desc: String,
    ): AccessibilityNodeInfo? {
        var found: AccessibilityNodeInfo? = null
        walkA11y(app) { info ->
            if (found == null && (info.contentDescription ?: info.text)?.toString() == desc) {
                found = info
            }
        }
        return found
    }

    private fun tapByContentDescription(app: HeadlessApp, desc: String) {
        val node = checkNotNull(findNodeByContentDescription(app, desc)) { "No node with desc '$desc'" }
        val rect = Rect()
        node.getBoundsInScreen(rect)
        app.tap(rect.exactCenterX(), rect.exactCenterY())
    }

    private fun onScreen(app: HeadlessApp, text: String): Rect? {
        var found: Rect? = null
        walkA11y(app) { info ->
            if (found != null) return@walkA11y
            val label = info.text?.toString() ?: info.contentDescription?.toString()
            if (label == text) {
                val rect = Rect()
                info.getBoundsInScreen(rect)
                if (!rect.isEmpty && rect.bottom > 0 && rect.top < app.heightPx) {
                    found = rect
                }
            }
        }
        return found
    }

    private fun onScreenContaining(app: HeadlessApp, substring: String): Rect? {
        var found: Rect? = null
        walkA11y(app) { info ->
            if (found != null) return@walkA11y
            val label =
                listOfNotNull(info.contentDescription?.toString(), info.text?.toString())
                    .joinToString(" ")
            if (substring in label) {
                val rect = Rect()
                info.getBoundsInScreen(rect)
                if (!rect.isEmpty && rect.bottom > 0 && rect.top < app.heightPx) {
                    found = rect
                }
            }
        }
        return found
    }

    private fun tapVisible(app: HeadlessApp, text: String) {
        val rect = checkNotNull(onScreen(app, text)) { "No visible node with text '$text'" }
        app.tap(rect.exactCenterX(), rect.exactCenterY())
    }

    private fun awaitUiCondition(
        app: HeadlessApp,
        timeoutMs: Long = 10_000L,
        predicate: () -> Boolean,
    ) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            flush()
            app.frame(dtMillis = 16L)
            if (predicate()) return
            if (System.currentTimeMillis() >= deadline) {
                throw AssertionError("UI condition not met within ${timeoutMs}ms")
            }
            Thread.sleep(10L)
        }
    }
}
