package crow.agent.android

import android.Manifest
import crow.agent.Capability
import crow.agent.PhonePoolState
import crow.runtime.PermissionStatus
import crow.runtime.ProcessHost
import crow.signals.Disposable
import crow.signals.Equality
import crow.signals.Lane
import crow.signals.Owner
import crow.signals.Read
import crow.signals.Signal
import crow.signals.externalSignal
import crow.signals.renderEffect
import crow.signals.runWithOwner
import crow.system.Permissions
import crow.system.permissions

/**
 * Live [PhonePoolState] monitor backed by [Permissions] (`RAVEN-R8.md` §6.2, review decision 11).
 *
 * Intersects Android's live OS grants with [PhonePoolState.NO_OS_GATE]:
 * - Always granted ([PhonePoolState.NO_OS_GATE]): `WorkspaceRead`, `WorkspaceWrite`,
 *   `WorkspaceShell`, `Timers`, `ImageGeneration`, `Vault`, and `Intents`.
 * - Runtime permissions (observed via [Permissions.status]):
 *   - [Capability.Location]: `ACCESS_COARSE_LOCATION` or `ACCESS_FINE_LOCATION` is [PermissionStatus.Granted].
 *   - [Capability.Contacts]: `READ_CONTACTS` is [PermissionStatus.Granted].
 *   - [Capability.Calendar]: `READ_CALENDAR` is [PermissionStatus.Granted].
 * - **Extension point for special-access grants ([extraGrants]):** Capabilities gated by Android
 *   special-access settings or user toggles built in other R8 slices — notably
 *   [Capability.NotificationListener] (`SpecialAccess.NotificationListener`) and
 *   [Capability.ScreenContext] (`SpecialAccess.AssistantRole` + user toggle) — plug in here as
 *   `Capability -> Read<Boolean>` entries. Any change on those signals updates [state] reactively
 *   alongside runtime permissions.
 *
 * Pass `{ phonePool.state.peek() }` to [AgentHost] so [crow.agent.AgentRunner] reads live OS grants
 * before every tool call without disk caching or touching reactive graph tracking from `io`.
 *
 * Subscriptions attach to [owner] (typically [ProcessHost.owner]) and are released automatically
 * when [owner] is disposed or when [close] is called.
 *
 * @param permissions Process-scoped [Permissions] reader supplying runtime permission signals.
 * @param owner Reactive [Owner] governing this pool's subscription lifetime.
 * @param extraGrants Optional reactive `Capability -> Read<Boolean>` grants for special-access
 *   capabilities (such as `NotificationListener` and `ScreenContext`) joining the phone pool.
 */
public class AndroidPhonePool(
    permissions: Permissions,
    owner: Owner,
    extraGrants: Map<Capability, Read<Boolean>> = emptyMap(),
) : AutoCloseable {
    /** Creates an [AndroidPhonePool] bound to [process]'s [ProcessHost.permissions] and [ProcessHost.owner]. */
    public constructor(
        process: ProcessHost,
        extraGrants: Map<Capability, Read<Boolean>> = emptyMap(),
    ) : this(
        permissions = process.permissions,
        owner = process.owner,
        extraGrants = extraGrants,
    )

    private val coarseLocation: Read<PermissionStatus> =
        permissions.status(Manifest.permission.ACCESS_COARSE_LOCATION)
    private val fineLocation: Read<PermissionStatus> =
        permissions.status(Manifest.permission.ACCESS_FINE_LOCATION)
    private val contacts: Read<PermissionStatus> =
        permissions.status(Manifest.permission.READ_CONTACTS)
    private val calendar: Read<PermissionStatus> =
        permissions.status(Manifest.permission.READ_CALENDAR)

    // Snapshot to a stable list so iteration is deterministic and immune to caller map mutation.
    private val specialGrantEntries: List<Pair<Capability, Read<Boolean>>> = extraGrants.entries.map { it.toPair() }

    private val stateSignal: Signal<PhonePoolState> =
        externalSignal(
            initial = computeUntracked(),
            equality = Equality.Structural,
            lane = Lane.Immediate,
        )

    private var subscription: Disposable? = null

    /**
     * Reactive [PhonePoolState] updated whenever any runtime permission or `extraGrants` signal
     * changes. Safe to read via `.value` inside reactive scopes/effects and via `.peek()` from
     * background agent runs.
     */
    public val state: Read<PhonePoolState>
        get() = stateSignal

    init {
        if (!owner.isDisposed) {
            runWithOwner(owner) {
                subscription =
                    renderEffect(track = { computeTracked() }) { next, _ ->
                        if (stateSignal.peek() != next) {
                            stateSignal.value = next
                        }
                    }
            }
        }
    }

    override fun close() {
        subscription?.dispose()
        subscription = null
    }

    private fun computeTracked(): PhonePoolState =
        buildState(
            hasLocation =
                coarseLocation.value == PermissionStatus.Granted ||
                    fineLocation.value == PermissionStatus.Granted,
            hasContacts = contacts.value == PermissionStatus.Granted,
            hasCalendar = calendar.value == PermissionStatus.Granted,
            specialGrants = specialGrantEntries.mapNotNull { (cap, read) -> if (read.value) cap else null },
        )

    private fun computeUntracked(): PhonePoolState =
        buildState(
            hasLocation =
                coarseLocation.peek() == PermissionStatus.Granted ||
                    fineLocation.peek() == PermissionStatus.Granted,
            hasContacts = contacts.peek() == PermissionStatus.Granted,
            hasCalendar = calendar.peek() == PermissionStatus.Granted,
            specialGrants = specialGrantEntries.mapNotNull { (cap, read) -> if (read.peek()) cap else null },
        )

    private companion object {
        fun buildState(
            hasLocation: Boolean,
            hasContacts: Boolean,
            hasCalendar: Boolean,
            specialGrants: List<Capability>,
        ): PhonePoolState {
            val granted = LinkedHashSet<Capability>(PhonePoolState.NO_OS_GATE)
            if (hasLocation) granted += Capability.Location
            if (hasContacts) granted += Capability.Contacts
            if (hasCalendar) granted += Capability.Calendar
            // Special-access grants (e.g. NotificationListener, ScreenContext) join here.
            granted += specialGrants
            return PhonePoolState(granted = granted)
        }
    }
}
