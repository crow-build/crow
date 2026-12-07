package crow.agent.android

import android.Manifest
import crow.agent.AgentDirectory
import crow.agent.AgentIdentity
import crow.agent.AgentProfile
import crow.agent.AgentRunStatus
import crow.agent.AgentToolRegistry
import crow.agent.ApprovalKind
import crow.agent.CalendarBackend
import crow.agent.CalendarOutcome
import crow.agent.Capability
import crow.agent.CapabilityGrantState
import crow.agent.ContactSummary
import crow.agent.ContactsBackend
import crow.agent.ContactsOutcome
import crow.agent.DeviceDataTools
import crow.agent.FakeModelProvider
import crow.agent.GrantDuration
import crow.agent.InMemoryScopeStore
import crow.agent.InboxEvent
import crow.agent.LocationBackend
import crow.agent.LocationOutcome
import crow.agent.LocationPrecision
import crow.agent.ModelResponse
import crow.agent.ModelToolCall
import crow.agent.PhonePoolState
import crow.agent.TestAgentClock
import crow.runtime.PermissionStatus
import crow.runtime.TestProcessHost
import crow.runtime.reportPermissionResult
import crow.signals.SignalInspection
import crow.signals.effect
import crow.signals.externalSignal
import crow.signals.flush
import crow.signals.runWithOwner
import crow.signals.subscriberCount
import crow.system.FakePermissions
import crow.system.permissions
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Robolectric tests for [AndroidPhonePool] (`RAVEN-R8.md` §6.2, review decision 11):
 * live [PhonePoolState] derivation from runtime permissions + [PhonePoolState.NO_OS_GATE],
 * special-access extension point (`extraGrants`), live [AgentHost] integration, and zero
 * subscriber leaks on disposal.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AndroidPhonePoolTest {

    @Test
    fun updatesReactivelyWhenLocationContactsCalendarAndExtraGrantsChange() {
        TestProcessHost().use { process ->
            val perms = assertIs<FakePermissions>(process.permissions)
            val notificationListenerGranted = externalSignal(false)

            val pool =
                AndroidPhonePool(
                    process = process,
                    extraGrants = mapOf(Capability.NotificationListener to notificationListenerGranted),
                )
            try {
                // Starts with NO_OS_GATE only; OS-gated capabilities are absent.
                assertEquals(PhonePoolState.NO_OS_GATE, pool.state.peek().granted)
                assertFalse(Capability.Location in pool.state.peek())
                assertFalse(Capability.Contacts in pool.state.peek())
                assertFalse(Capability.Calendar in pool.state.peek())
                assertFalse(Capability.NotificationListener in pool.state.peek())

                val observed = ArrayList<Set<Capability>>()
                runWithOwner(process.owner) {
                    effect({ pool.state.value }) { next, _ -> observed += next.granted }
                }
                flush()
                assertEquals(listOf(PhonePoolState.NO_OS_GATE), observed)

                // Grant coarse location -> Location enters pool.
                process.reportPermissionResult(
                    mapOf(Manifest.permission.ACCESS_COARSE_LOCATION to PermissionStatus.Granted)
                )
                flush()
                assertTrue(Capability.Location in pool.state.peek())
                assertEquals(PhonePoolState.NO_OS_GATE + Capability.Location, observed.last())

                // Grant fine location too -> Location stays in pool without duplicate emission.
                val countBeforeFine = observed.size
                process.reportPermissionResult(
                    mapOf(Manifest.permission.ACCESS_FINE_LOCATION to PermissionStatus.Granted)
                )
                flush()
                assertEquals(countBeforeFine, observed.size)

                // Revoke coarse while fine remains granted -> Location still in pool.
                perms.setStatus(Manifest.permission.ACCESS_COARSE_LOCATION, PermissionStatus.Denied)
                flush()
                assertTrue(Capability.Location in pool.state.peek())

                // Revoke fine too -> Location leaves pool.
                perms.setStatus(Manifest.permission.ACCESS_FINE_LOCATION, PermissionStatus.PermanentlyDenied)
                flush()
                assertFalse(Capability.Location in pool.state.peek())

                // Grant Contacts and Calendar.
                process.reportPermissionResult(
                    mapOf(
                        Manifest.permission.READ_CONTACTS to PermissionStatus.Granted,
                        Manifest.permission.READ_CALENDAR to PermissionStatus.Granted,
                    )
                )
                flush()
                assertTrue(Capability.Contacts in pool.state.peek())
                assertTrue(Capability.Calendar in pool.state.peek())

                // Special-access extension point: NotificationListener joins and leaves reactively.
                notificationListenerGranted.value = true
                flush()
                assertTrue(Capability.NotificationListener in pool.state.peek())

                notificationListenerGranted.value = false
                flush()
                assertFalse(Capability.NotificationListener in pool.state.peek())
            } finally {
                pool.close()
            }
        }
    }

    @Test
    fun agentHostReadsLiveAndroidPhonePoolWhenPermissionIsGranted() {
        val root = Files.createTempDirectory("phone-pool-host").toFile().apply { deleteOnExit() }
        val dir = AgentDirectory(root)
        val profile =
            dir.create(
                AgentProfile(
                    id = "",
                    identity = AgentIdentity(name = "Huginn", avatar = "R", color = 0),
                    primary = true,
                )
            )
        val process = TestProcessHost()
        val pool = AndroidPhonePool(process)
        val scopes = InMemoryScopeStore(mapOf(profile.id to mapOf(Capability.Contacts to CapabilityGrantState.Allowed)))
        var searchCalls = 0
        val tools =
            DeviceDataTools(
                location =
                    object : LocationBackend {
                        override suspend fun currentLocation(precision: LocationPrecision): LocationOutcome =
                            LocationOutcome.Unavailable
                    },
                contacts =
                    object : ContactsBackend {
                        override suspend fun search(query: String, limit: Int): ContactsOutcome {
                            searchCalls++
                            return ContactsOutcome.Found(listOf(ContactSummary("Mom", phones = listOf("+15550100"))))
                        }
                    },
                calendar =
                    object : CalendarBackend {
                        override suspend fun listEvents(fromMillis: Long, toMillis: Long, limit: Int): CalendarOutcome =
                            CalendarOutcome.Found(emptyList())
                    },
            ).all()

        val provider =
            FakeModelProvider(
                listOf(
                    ModelResponse("", toolCalls = listOf(ModelToolCall("c1", "search_contacts", """{"query":"Mom"}"""))),
                    ModelResponse("Mom's number is +15550100."),
                )
            )
        val host =
            AgentHost(
                process = process,
                directory = dir,
                factory =
                    AgentRuntimeFactory {
                        AgentRuntimeConfig(
                            model = "test/m",
                            provider = provider,
                            tools = AgentToolRegistry(tools),
                        )
                    },
                scope = process.owner.coroutineScope,
                io = Dispatchers.IO,
                clock = TestAgentClock(),
                scopeStore = scopes,
                phonePool = { pool.state.peek() },
            )
        try {
            host.enqueue(profile.id, InboxEvent.UserMessage("u1", "Find Mom", createdAtMillis = 100L))
            awaitCondition { host.observe(profile.id).peek()?.status == AgentRunStatus.WaitingForApproval }
            val pending = assertNotNull(host.observe(profile.id).peek()?.pendingApproval)
            assertEquals(ApprovalKind.PhonePoolMissing, pending.kind)
            assertEquals(setOf(Capability.Contacts), pending.missingCapabilities)
            assertEquals(0, searchCalls)

            // Grant READ_CONTACTS -> AndroidPhonePool updates live -> resuming run executes search_contacts.
            process.reportPermissionResult(mapOf(Manifest.permission.READ_CONTACTS to PermissionStatus.Granted))
            flush()
            assertTrue(Capability.Contacts in pool.state.peek())

            host.enqueue(
                profile.id,
                InboxEvent.ApprovalDecision(
                    approvalId = pending.approvalId,
                    approved = true,
                    createdAtMillis = 200L,
                    grantDuration = GrantDuration.Once,
                ),
            )
            awaitCondition { host.observe(profile.id).peek()?.status == AgentRunStatus.Completed }
            assertEquals(1, searchCalls)
        } finally {
            host.close()
            pool.close()
            process.close()
        }
    }

    @OptIn(SignalInspection::class)
    @Test
    fun closingPoolOrDisposingOwnerLeavesZeroSubscribersOnUnderlyingSignals() {
        val process = TestProcessHost()
        val extra = externalSignal(false)
        val pool = AndroidPhonePool(process, extraGrants = mapOf(Capability.NotificationListener to extra))

        val coarse = process.permissions.status(Manifest.permission.ACCESS_COARSE_LOCATION)
        val fine = process.permissions.status(Manifest.permission.ACCESS_FINE_LOCATION)
        val contacts = process.permissions.status(Manifest.permission.READ_CONTACTS)
        val calendar = process.permissions.status(Manifest.permission.READ_CALENDAR)

        assertTrue(subscriberCount(coarse) > 0)
        assertTrue(subscriberCount(fine) > 0)
        assertTrue(subscriberCount(contacts) > 0)
        assertTrue(subscriberCount(calendar) > 0)
        assertTrue(subscriberCount(extra) > 0)

        pool.close()
        assertEquals(0, subscriberCount(coarse))
        assertEquals(0, subscriberCount(fine))
        assertEquals(0, subscriberCount(contacts))
        assertEquals(0, subscriberCount(calendar))
        assertEquals(0, subscriberCount(extra))
        process.close()

        // Also verify disposing process.owner cleans up even without explicit pool.close().
        val process2 = TestProcessHost()
        val extra2 = externalSignal(false)
        AndroidPhonePool(process2, extraGrants = mapOf(Capability.ScreenContext to extra2))
        assertTrue(subscriberCount(extra2) > 0)
        process2.close()
        assertEquals(0, subscriberCount(extra2))
    }

    private fun awaitCondition(timeoutMs: Long = 10_000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            flush()
            if (predicate()) return
            if (System.currentTimeMillis() >= deadline) {
                throw AssertionError("Condition not met within ${timeoutMs}ms")
            }
            Thread.sleep(10L)
        }
    }
}
