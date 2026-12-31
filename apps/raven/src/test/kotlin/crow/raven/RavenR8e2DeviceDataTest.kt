@file:OptIn(crow.signals.SignalInspection::class)

package crow.raven

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import crow.agent.AgentDirectory
import crow.agent.AgentEvent
import crow.agent.AgentIdentity
import crow.agent.ApprovalKind
import crow.agent.CalendarBackend
import crow.agent.CalendarEventSummary
import crow.agent.CalendarOutcome
import crow.agent.Capability
import crow.agent.CapabilityGrantState
import crow.agent.ContactSummary
import crow.agent.ContactsBackend
import crow.agent.ContactsOutcome
import crow.agent.DeviceLocation
import crow.agent.LocationBackend
import crow.agent.LocationOutcome
import crow.agent.LocationPrecision
import crow.agent.PendingApproval
import crow.agent.Provenance
import crow.agent.ScopeMode
import crow.agent.android.AgentActivityEntry
import crow.agent.android.AndroidPhonePool
import crow.lens.LensTheme
import crow.raven.connect.OpenRouterConnector
import crow.raven.conversation.ConversationScreen
import crow.raven.ravens.RavenReplies
import crow.raven.ravens.RavenScopes
import crow.raven.ravens.Ravens
import crow.raven.safety.ActivityFormatter
import crow.raven.safety.CapabilityMeta
import crow.raven.safety.PermissionsMatrixScreen
import crow.raven.safety.PhonePermissions
import crow.raven.safety.ReactiveScopeStore
import crow.runtime.PermissionStatus
import crow.runtime.TestProcessHost
import crow.signals.flush
import crow.signals.signal
import crow.signals.subscriberCount
import crow.system.FakePermissions
import crow.system.PermissionsProcessKey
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
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Raven slice R8e2 (`RAVEN-R8.md` §6): device-data tools (`get_location`, `search_contacts`,
 * `list_calendar_events`), `AndroidPhonePool` wiring, `PhonePoolMissing` Grant / Open app settings
 * flow with automatic resume, `PermissionsMatrixScreen` Phone permissions chips, and fixed
 * personal-data-free Activity log wording.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RavenR8e2DeviceDataTest {

    private class FakeLocation : LocationBackend {
        val calls = CopyOnWriteArrayList<LocationPrecision>()
        var next: LocationOutcome =
            LocationOutcome.Available(
                DeviceLocation(
                    latitude = 37.7749,
                    longitude = -122.4194,
                    accuracyMeters = 35f,
                    ageSeconds = 2L,
                    provider = "fused",
                )
            )

        override suspend fun currentLocation(precision: LocationPrecision): LocationOutcome {
            calls += precision
            return next
        }
    }

    private class FakeContacts : ContactsBackend {
        val calls = CopyOnWriteArrayList<Pair<String, Int>>()
        var next: ContactsOutcome =
            ContactsOutcome.Found(
                listOf(
                    ContactSummary(
                        displayName = "Sam Rivera",
                        phones = listOf("+1 555 0199"),
                        emails = listOf("sam@example.com"),
                    )
                )
            )

        override suspend fun search(query: String, limit: Int): ContactsOutcome {
            calls += query to limit
            return next
        }
    }

    private class FakeCalendar : CalendarBackend {
        val calls = CopyOnWriteArrayList<Triple<Long, Long, Int>>()
        var next: CalendarOutcome =
            CalendarOutcome.Found(
                listOf(
                    CalendarEventSummary(
                        id = "evt_1",
                        title = "Team Sync",
                        startIso = "2026-12-09T10:00:00Z",
                        endIso = "2026-12-09T10:30:00Z",
                        allDay = false,
                    )
                )
            )

        override suspend fun listEvents(fromMillis: Long, toMillis: Long, limit: Int): CalendarOutcome {
            calls += Triple(fromMillis, toMillis, limit)
            return next
        }
    }

    @Test
    fun scopesMetaAndApprovalCopyCoverLocationContactsAndCalendar() {
        for (cap in listOf(Capability.Location, Capability.Contacts, Capability.Calendar)) {
            assertTrue(cap in RavenScopes.ACTIVE_CAPABILITIES, "$cap must be active")
            assertEquals(CapabilityGrantState.Ask, RavenScopes.PRIMARY_SIMPLE[cap], "$cap primary default")
            assertEquals(CapabilityGrantState.Ask, RavenScopes.SPECIALIST_SIMPLE[cap], "$cap specialist default")
            assertEquals(CapabilityGrantState.Ask, RavenScopes.proposedFor(ScopeMode.Strict)[cap], "$cap strict default")
        }
        assertEquals("Location", CapabilityMeta.label(Capability.Location))
        assertEquals("Contacts", CapabilityMeta.label(Capability.Contacts))
        assertEquals("Calendar", CapabilityMeta.label(Capability.Calendar))
        assertEquals("Location", CapabilityMeta.info(Capability.Location).shortLabel)
        assertEquals("Contacts", CapabilityMeta.info(Capability.Contacts).shortLabel)
        assertEquals("Calendar", CapabilityMeta.info(Capability.Calendar).shortLabel)

        val defaultSummary =
            CapabilityMeta.formatCreationSummary("Huginn", RavenScopes.PRIMARY_SIMPLE, ScopeMode.Simple)
        assertFalse("Location" in defaultSummary, defaultSummary)
        assertFalse("Contacts" in defaultSummary, defaultSummary)
        assertFalse("Calendar" in defaultSummary, defaultSummary)

        val enabledSummary =
            CapabilityMeta.formatCreationSummary(
                "Huginn",
                RavenScopes.PRIMARY_SIMPLE +
                    mapOf(
                        Capability.Location to CapabilityGrantState.Allowed,
                        Capability.Contacts to CapabilityGrantState.Allowed,
                        Capability.Calendar to CapabilityGrantState.Allowed,
                    ),
                ScopeMode.Simple,
            )
        assertTrue("Location" in enabledSummary, enabledSummary)
        assertTrue("Contacts" in enabledSummary, enabledSummary)
        assertTrue("Calendar" in enabledSummary, enabledSummary)

        fun approval(tool: String, args: String) =
            RavenReplies.approvalFor(
                PendingApproval(
                    approvalId = "apr_1",
                    runId = "run_1",
                    callId = "c1",
                    toolName = tool,
                    argumentsJson = args,
                    reason = "",
                    tainted = false,
                )
            )

        approval("get_location", """{"precision":"approximate"}""").run {
            assertEquals("Check your location?", title)
            assertTrue("approximate" in summary, summary)
        }
        approval("get_location", """{"precision":"precise"}""").run {
            assertEquals("Check your location?", title)
            assertTrue("precise" in summary, summary)
        }
        approval("search_contacts", """{"query":"Sam"}""").run {
            assertEquals("Search contacts for “Sam”?", title)
            assertTrue("contacts" in summary.lowercase(), summary)
        }
        approval("list_calendar_events", """{"from":"2026-12-09","to":"2026-12-12"}""").run {
            assertEquals("Read your calendar for Dec 9–12?", title)
            assertTrue("event" in summary.lowercase(), summary)
        }
        assertEquals("Check location", RavenReplies.stepTitle("get_location", "{}"))
        assertEquals(
            "Search contacts for “Sam”",
            RavenReplies.stepTitle("search_contacts", """{"query":"Sam"}"""),
        )
        assertEquals(
            "Check calendar (Dec 9–12)",
            RavenReplies.stepTitle("list_calendar_events", """{"from":"2026-12-09","to":"2026-12-12"}"""),
        )
    }

    @Test
    fun activityLogWordingNeverIncludesContactsNumbersEmailsEventsOrCoordinates() {
        val entries =
            listOf(
                AgentActivityEntry(
                    "huginn",
                    1,
                    AgentEvent.ToolCallRequested(
                        runId = "r1",
                        callId = "c1",
                        toolName = "get_location",
                        argumentsJson = """{"precision":"precise"}""",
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
                        toolName = "get_location",
                        output = """{"latitude":37.7749,"longitude":-122.4194,"accuracyMeters":12.0}""",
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
                        toolName = "search_contacts",
                        argumentsJson = """{"query":"Sam Rivera"}""",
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
                        toolName = "search_contacts",
                        output = """{"contacts":[{"displayName":"Sam Rivera","phones":["+1 555 0199"],"emails":["sam@example.com"]}]}""",
                        isError = false,
                        provenance = Provenance.Untrusted,
                        timestampMillis = 4L,
                    ),
                ),
                AgentActivityEntry(
                    "huginn",
                    5,
                    AgentEvent.ToolCallRequested(
                        runId = "r1",
                        callId = "c3",
                        toolName = "list_calendar_events",
                        argumentsJson = """{"from":"2026-12-09","to":"2026-12-12"}""",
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
                        toolName = "list_calendar_events",
                        output = """{"events":[{"title":"Secret Dentist","location":"Clinic 4"}]}""",
                        isError = false,
                        provenance = Provenance.Untrusted,
                        timestampMillis = 6L,
                    ),
                ),
                AgentActivityEntry(
                    "huginn",
                    7,
                    AgentEvent.ApprovalRequested(
                        approvalId = "apr_c",
                        runId = "r1",
                        callId = "c2",
                        toolName = "search_contacts",
                        argumentsJson = """{"query":"Sam Rivera"}""",
                        reason = "Search contacts",
                        tainted = false,
                        timestampMillis = 7L,
                    ),
                ),
                AgentActivityEntry(
                    "huginn",
                    8,
                    AgentEvent.ApprovalResolved(
                        approvalId = "apr_c",
                        callId = "c2",
                        approved = true,
                        note = null,
                        timestampMillis = 8L,
                    ),
                ),
            )
        val rows = ActivityFormatter.format(entries, mapOf("huginn" to "Huginn")).map { it.description }
        assertEquals(
            listOf(
                "Checked your location",
                "Searched contacts",
                "Checked your calendar",
                "Asked to search contacts",
                "You allowed search contacts once",
            ),
            rows,
        )
        val forbidden = listOf("37.77", "-122.4", "Sam", "Rivera", "555", "example.com", "Dentist", "Clinic", "2026")
        for (row in rows) {
            for (secret in forbidden) {
                assertFalse(secret in row, "Activity row '$row' leaked '$secret'")
            }
        }
    }

    @Test
    fun phonePoolMissingCardGrantsAndTransitionsToScopeGrantForAskRaven() {
        val dir = Files.createTempDirectory("raven-r8e2-ask").toFile().apply { deleteOnExit() }
        val process = TestProcessHost(dataDir = dir.absolutePath)
        val fakePermissions = FakePermissions(process)
        process.put(PermissionsProcessKey, fakePermissions)
        val phonePool = AndroidPhonePool(process)
        val ravens = Ravens(AgentDirectory(File(dir, "ravens")))
        val primary =
            ravens.createPrimary(AgentIdentity("Huginn", Ravens.AVATARS.first(), Ravens.COLORS.first()), "")
        val location = FakeLocation()
        val contacts = FakeContacts()
        val calendar = FakeCalendar()
        val chat =
            TestChat(
                ravens = ravens,
                provider = null, // Uses FakeBackend + BackendModelProvider (`trigger:tool`).
                io = Dispatchers.IO,
                process = process,
                recoverOnStart = false,
                phonePoolState = phonePool.state,
                location = location,
                contacts = contacts,
                calendar = calendar,
            )
        val convId = Ravens.conversationId(primary.id)
        chat.state.open(convId)

        val showScreen = signal(true)
        val coarseSubsBefore = subscriberCount(fakePermissions.status(PhonePermissions.ACCESS_COARSE_LOCATION))
        try {
            headless(widthDp = 411, heightDp = 891, density = 1f, processHost = process) {
                    LensTheme(dark = true) {
                        if (showScreen.value) {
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
                }
                .use { app ->
                    app.settle()
                    // Configure TestAppHost so requesting Location grants coarse + fine together.
                    app.setPermission(
                        PhonePermissions.ACCESS_COARSE_LOCATION,
                        PermissionStatus.Denied,
                        onPromptResult = PermissionStatus.Granted,
                    )
                    app.setPermission(
                        PhonePermissions.ACCESS_FINE_LOCATION,
                        PermissionStatus.Denied,
                        onPromptResult = PermissionStatus.Granted,
                    )

                    chat.send("""trigger:tool get_location {"precision":"approximate"}""")
                    awaitUiCondition(app) {
                        onScreen(app, "Grant permission") != null &&
                            onScreen(app, "Check your location?") != null
                    }
                    // PhonePoolMissing card hides grant durations and keeps Deny; tool has NOT run.
                    assertNotNull(onScreen(app, "Deny"))
                    assertNull(onScreen(app, "Once"))
                    assertNull(onScreen(app, "For this task"))
                    assertNull(onScreen(app, "Always"))
                    assertTrue(location.calls.isEmpty(), "get_location must not run before OS permission is granted")

                    // Tapping "Grant permission" triggers coarse+fine request -> AndroidPhonePool
                    // gains Location -> RavenReplies auto-resolves PhonePoolMissing -> AgentRunner
                    // pauses AGAIN with ScopeGrant because Location defaults to Ask!
                    tapVisible(app, "Grant permission")
                    awaitUiCondition(app) {
                        onScreen(app, "Once") != null &&
                            onScreen(app, "For this task") != null &&
                            onScreen(app, "Always") != null
                    }
                    assertNull(onScreen(app, "Grant permission"))
                    assertTrue(
                        location.calls.isEmpty(),
                        "get_location must NOT run when only PhonePoolMissing resolved on an Ask raven",
                    )

                    // Approving the second (ScopeGrant) card runs get_location once and finishes.
                    tapVisible(app, "Once")
                    awaitUiCondition(app) {
                        location.calls.size == 1 && !chat.state.isStreaming.peek()
                    }
                    assertEquals(listOf(LocationPrecision.Approximate), location.calls)

                    // Unmount screen and verify zero leaked permission subscribers from ApprovalPrompt.
                    showScreen.value = false
                    app.settle()
                }
            assertEquals(
                coarseSubsBefore,
                subscriberCount(fakePermissions.status(PhonePermissions.ACCESS_COARSE_LOCATION)),
                "ApprovalPrompt leaked a subscriber on permissions.status",
            )
        } finally {
            chat.close()
            phonePool.close()
            assertEquals(0, subscriberCount(phonePool.state), "RavenReplies leaked a subscriber on phonePool.state")
        }
    }

    @Test
    fun phonePoolMissingCardTransitionsToOpenAppSettingsAndAutoRunsAllowedRaven() {
        val dir = Files.createTempDirectory("raven-r8e2-allowed").toFile().apply { deleteOnExit() }
        val process = TestProcessHost(dataDir = dir.absolutePath)
        val fakePermissions = FakePermissions(process)
        process.put(PermissionsProcessKey, fakePermissions)
        val phonePool = AndroidPhonePool(process)
        val ravens = Ravens(AgentDirectory(File(dir, "ravens")))
        val primary =
            ravens.createPrimary(AgentIdentity("Huginn", Ravens.AVATARS.first(), Ravens.COLORS.first()), "")
        val location = FakeLocation()
        val contacts = FakeContacts()
        val calendar = FakeCalendar()
        val chat =
            TestChat(
                ravens = ravens,
                provider = null, // Uses FakeBackend + BackendModelProvider (`trigger:tool`).
                io = Dispatchers.IO,
                process = process,
                recoverOnStart = false,
                phonePoolState = phonePool.state,
                location = location,
                contacts = contacts,
                calendar = calendar,
            )
        val replies = assertNotNull(chat.ravenReplies)
        // Pre-allow Contacts for this raven so granting the OS permission runs immediately.
        replies.scopeStore.setGrantState(primary.id, Capability.Contacts, CapabilityGrantState.Allowed)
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
                    // First tap returns PermanentlyDenied -> button switches to "Open app settings".
                    app.setPermission(
                        PhonePermissions.READ_CONTACTS,
                        PermissionStatus.Denied,
                        onPromptResult = PermissionStatus.PermanentlyDenied,
                    )

                    chat.send("""trigger:tool search_contacts {"query":"Sam"}""")
                    awaitUiCondition(app) {
                        onScreen(app, "Grant permission") != null &&
                            onScreen(app, "Search contacts for “Sam”?") != null
                    }
                    tapVisible(app, "Grant permission")
                    awaitUiCondition(app) { onScreen(app, "Open app settings") != null }
                    assertTrue(contacts.calls.isEmpty())

                    tapVisible(app, "Open app settings")
                    app.frame(dtMillis = 16L)
                    assertEquals(1, fakePermissions.appSettingsOpenCount)

                    // Simulate the person granting Contacts in Android App Settings and returning:
                    // AndroidPhonePool updates -> PhonePoolMissing auto-resolves -> Allowed raven
                    // runs search_contacts immediately with zero second approval card!
                    fakePermissions.setStatus(PhonePermissions.READ_CONTACTS, PermissionStatus.Granted)
                    awaitUiCondition(app) {
                        contacts.calls.size == 1 && !chat.state.isStreaming.peek()
                    }
                    assertEquals(listOf("Sam" to 10), contacts.calls)
                    assertNull(onScreen(app, "Once"))
                }
        } finally {
            chat.close()
            phonePool.close()
        }
    }

    @Test
    fun permissionsMatrixPhonePermissionsChipsRenderActAndLeakNoSubscribers() {
        val dir = Files.createTempDirectory("raven-r8e2-chips").toFile().apply { deleteOnExit() }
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
        val locSubsBefore = subscriberCount(fakePermissions.status(PhonePermissions.ACCESS_COARSE_LOCATION))
        val contactsSubsBefore = subscriberCount(fakePermissions.status(PhonePermissions.READ_CONTACTS))
        val calSubsBefore = subscriberCount(fakePermissions.status(PhonePermissions.READ_CALENDAR))

        try {
            headless(widthDp = 411, heightDp = 891, density = 1f, processHost = process) {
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
                    assertNotNull(onScreen(app, "Phone permissions"))
                    // All five OS-backed R8 capabilities show phone-permission chips.
                    assertNotNull(findNodeByContentDescription(app, "Notifications phone permission"))
                    assertNotNull(findNodeByContentDescription(app, "Assistant phone permission"))
                    assertNotNull(findNodeByContentDescription(app, "Location phone permission"))
                    assertNotNull(findNodeByContentDescription(app, "Contacts phone permission"))
                    assertNotNull(findNodeByContentDescription(app, "Calendar phone permission"))

                    // Verify 48 dp min touch targets and initial TalkBack state descriptions.
                    for (label in listOf("Location", "Contacts", "Calendar")) {
                        val node = assertNotNull(findNodeByContentDescription(app, "$label phone permission"))
                        val rect = Rect()
                        node.getBoundsInScreen(rect)
                        assertTrue(
                            rect.height() >= 48,
                            "$label phone permission chip height must be >= 48dp (was ${rect.height()})",
                        )
                        assertEquals("Off, tap to grant", node.stateDescription?.toString())
                    }

                    // Tapping Location chip while Off requests coarse + fine together. The person
                    // picks "Approximate" (Android grants coarse only), which still counts as On.
                    app.setPermission(
                        PhonePermissions.ACCESS_COARSE_LOCATION,
                        PermissionStatus.Denied,
                        onPromptResult = PermissionStatus.Granted,
                    )
                    app.setPermission(
                        PhonePermissions.ACCESS_FINE_LOCATION,
                        PermissionStatus.Denied,
                        onPromptResult = PermissionStatus.Denied,
                    )
                    tapByContentDescription(app, "Location phone permission")
                    app.settle()
                    assertEquals(
                        PermissionStatus.Granted,
                        fakePermissions.status(PhonePermissions.ACCESS_COARSE_LOCATION).peek(),
                    )
                    assertEquals(
                        PermissionStatus.Denied,
                        fakePermissions.status(PhonePermissions.ACCESS_FINE_LOCATION).peek(),
                    )
                    assertEquals(
                        "On, opens app settings",
                        findNodeByContentDescription(app, "Location phone permission")
                            ?.stateDescription
                            ?.toString(),
                    )

                    // Tapping Location chip while On opens App Settings.
                    tapByContentDescription(app, "Location phone permission")
                    app.settle()
                    assertEquals(1, fakePermissions.appSettingsOpenCount)

                    // PermanentlyDenied chip shows "Off, opens app settings" and opens App Settings on tap.
                    fakePermissions.setStatus(
                        PhonePermissions.READ_CALENDAR,
                        PermissionStatus.PermanentlyDenied,
                    )
                    app.settle()
                    assertEquals(
                        "Off, opens app settings",
                        findNodeByContentDescription(app, "Calendar phone permission")
                            ?.stateDescription
                            ?.toString(),
                    )
                    tapByContentDescription(app, "Calendar phone permission")
                    app.settle()
                    assertEquals(2, fakePermissions.appSettingsOpenCount)

                    // Unmount and assert zero leaked subscribers on permission signals.
                    showMatrix.value = false
                    app.settle()
                }
            assertEquals(
                locSubsBefore,
                subscriberCount(fakePermissions.status(PhonePermissions.ACCESS_COARSE_LOCATION)),
                "Phone permissions chips leaked Location subscriber",
            )
            assertEquals(
                contactsSubsBefore,
                subscriberCount(fakePermissions.status(PhonePermissions.READ_CONTACTS)),
                "Phone permissions chips leaked Contacts subscriber",
            )
            assertEquals(
                calSubsBefore,
                subscriberCount(fakePermissions.status(PhonePermissions.READ_CALENDAR)),
                "Phone permissions chips leaked Calendar subscriber",
            )
        } finally {
            process.close()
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
            if (found == null && info.contentDescription?.toString() == desc) {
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
