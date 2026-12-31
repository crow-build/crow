package crow.agent

import crow.schema.JsonParser
import crow.schema.JsonValue
import crow.schema.ParseResult
import java.io.File

/**
 * Capability taxonomy enforced across the device phone pool and per-agent scopes (`RAVEN-R7.md`
 * §2).
 *
 * Kept pure JVM without Android permission strings so host tools and tests can reason about
 * capability gating off-device. Active R7 tools declare [WorkspaceRead], [WorkspaceWrite],
 * [WorkspaceShell], [Timers], [ImageGeneration], or [Vault]; the remaining entries reserve stable
 * serialized names for R8/R9 platform capabilities.
 */
public enum class Capability {
    /** Reading and searching workspace files (`read`, `glob`, `grep`). */
    WorkspaceRead,

    /** Creating or modifying workspace files (`write`, `edit`). */
    WorkspaceWrite,

    /** Running the confined in-process workspace shell (`sh`; still always asks). */
    WorkspaceShell,

    /** Scheduling, listing, or cancelling durable timers (`set_timer`, `list_timers`, `cancel_timer`). */
    Timers,

    /** Generating images via an image model (`generate_image`). */
    ImageGeneration,

    /** Accessing vault items (item-scoped in addition to this capability). */
    Vault,

    /** Reading, triaging, and replying to notifications from allow-listed apps (`NotificationTools`). */
    NotificationListener,

    /** Reserved for R8 screen-context reading. */
    ScreenContext,

    /** Opening other apps' screens: clock, calendar, mail, share sheet, dialer, maps (`IntentTools`). */
    Intents,

    /** Reserved for R9 in-app browser automation. */
    Browser,

    /** Reading foreground device location (`DeviceDataTools` `get_location`). */
    Location,

    /** Searching device contacts (`DeviceDataTools` `search_contacts`). */
    Contacts,

    /** Listing calendar events (`DeviceDataTools` `list_calendar_events`). */
    Calendar,

    /** Reserved for R8 camera permission. */
    Camera,

    /** Reserved for R8 photos/media library permission. */
    Photos,

    /** Searching the web through the model provider, paid per search (`WebSearchTools`). */
    WebSearch,
}

/**
 * Duration chosen when approving a clean capability scope request (`RAVEN-R7.md` §2).
 *
 * Tainted runs and always-ask tools only ever allow [Once] (or denial); [ForThisTask] and [Always]
 * are refused by [AgentRunner] at the harness level.
 */
public enum class GrantDuration {
    /** Authorizes this single tool call only. */
    Once,

    /**
     * Authorizes the capability for the active run only, persisted as
     * [AgentEvent.CapabilityGranted] in the agent's event log so it survives crash/resume and
     * expires when the run finishes, stops, or fails. Never stored in [ScopeStore].
     */
    ForThisTask,

    /** Persists [CapabilityGrantState.Allowed] in [ScopeStore] for this agent across runs. */
    Always,
}

/**
 * Default scope policy mode applied when creating new agents (`RAVEN-R7.md` §2).
 *
 * Existing agents keep their configured scopes when the mode changes.
 */
public enum class ScopeMode {
    /** New agents start from role templates with common workspace/timer capabilities allowed. */
    Simple,

    /** Every new agent starts with all capabilities set to [CapabilityGrantState.Ask]. */
    Strict,
}

/**
 * Durable per-agent grant state for one [Capability] stored in [ScopeStore] (`RAVEN-R7.md` §2).
 *
 * Unset capabilities default to [Ask] (fail-closed).
 */
public enum class CapabilityGrantState {
    /** Agent may use this capability whenever it is in [PhonePoolState], subject to taint and always-ask rules. */
    Allowed,

    /** Tool stays visible to the model, and invoking it pauses with [ApprovalKind.ScopeGrant]. */
    Ask,

    /** Tool is omitted from `ModelRequest.tools` and refused immediately if invoked anyway. */
    Denied,
}

/**
 * Classifies why an [AgentRunner] paused for person approval (`RAVEN-R7.md` §§2, 4).
 */
public enum class ApprovalKind {
    /** Tainted side-effecting or destructive tool call requiring explicit person confirmation (`Once` only). */
    Action,

    /** Clean run invoking a capability currently set to [CapabilityGrantState.Ask] (`Once`, `ForThisTask`, or `Always`). */
    ScopeGrant,

    /** Tool requires a capability not currently present in the device's [PhonePoolState]. */
    PhonePoolMissing,

    /** Tool is always-ask (`AgentTool.requiresApproval` or `AgentScope.alwaysAskTools`); `Once` only. */
    AlwaysAsk,
}

/**
 * Live snapshot of capabilities currently available to the app at the device/OS level
 * (`RAVEN-R7.md` §2).
 *
 * Capabilities without an OS runtime gate ([NO_OS_GATE]) are granted by default; OS-backed R8/R9
 * capabilities enter [granted] only when the platform currently grants them.
 */
public data class PhonePoolState(
    /** Capabilities currently available in the phone pool. */
    val granted: Set<Capability> = NO_OS_GATE,
) {
    /** Returns `true` if [capability] is currently available in the phone pool. */
    public operator fun contains(capability: Capability): Boolean = capability in granted

    public companion object {
        /** Capabilities that require no Android runtime permission gate (`RAVEN-R7.md` §2). */
        public val NO_OS_GATE: Set<Capability> =
            setOf(
                Capability.WorkspaceRead,
                Capability.WorkspaceWrite,
                Capability.WorkspaceShell,
                Capability.Timers,
                Capability.ImageGeneration,
                Capability.Vault,
                Capability.Intents,
                Capability.WebSearch,
            )

        /** Default phone pool containing all [NO_OS_GATE] capabilities. */
        public val Default: PhonePoolState = PhonePoolState(NO_OS_GATE)
    }
}

/**
 * Thread-safe durable store of per-agent [CapabilityGrantState]s (`RAVEN-R7.md` §2).
 *
 * Read live by [AgentRunner] before every tool call so revoking a capability takes effect
 * immediately, even mid-run. Unset `(agentId, capability)` pairs return
 * [CapabilityGrantState.Ask].
 */
public interface ScopeStore {
    /** Returns the durable grant state of [capability] for [agentId], defaulting to [CapabilityGrantState.Ask]. */
    public fun grantState(agentId: String, capability: Capability): CapabilityGrantState

    /** Durably updates the grant state of [capability] for [agentId] to [state]. */
    public fun setGrantState(agentId: String, capability: Capability, state: CapabilityGrantState)

    /** Returns a snapshot of all explicitly stored capability states for [agentId]. */
    public fun agentScopes(agentId: String): Map<Capability, CapabilityGrantState>

    /** Replaces the entire stored capability map for [agentId] with [scopes]. */
    public fun setAgentScopes(agentId: String, scopes: Map<Capability, CapabilityGrantState>)

    /**
     * Stores [scopes] for [agentId] only if it has no stored scopes yet, atomically, and returns
     * `true` if it did. Seeding defaults goes through this so it can never overwrite scopes the
     * person set at the same moment (for example a Strict raven created while defaults are seeded).
     */
    public fun setAgentScopesIfAbsent(agentId: String, scopes: Map<Capability, CapabilityGrantState>): Boolean

    /** Removes every stored scope for [agentId] (for example when an agent is deleted). */
    public fun deleteAgent(agentId: String)
}

/** Pure-JVM thread-safe in-memory [ScopeStore] for fast unit and property tests. */
public class InMemoryScopeStore(
    initial: Map<String, Map<Capability, CapabilityGrantState>> = emptyMap(),
) : ScopeStore {
    private val lock = Any()
    private val agents =
        LinkedHashMap<String, LinkedHashMap<Capability, CapabilityGrantState>>().apply {
            for ((agentId, scopes) in initial) {
                require(agentId.isNotBlank()) { "Agent id must not be blank" }
                put(agentId, LinkedHashMap(scopes))
            }
        }

    override fun grantState(agentId: String, capability: Capability): CapabilityGrantState =
        synchronized(lock) { agents[agentId]?.get(capability) ?: CapabilityGrantState.Ask }

    override fun setGrantState(agentId: String, capability: Capability, state: CapabilityGrantState) {
        require(agentId.isNotBlank()) { "Agent id must not be blank" }
        synchronized(lock) {
            agents.getOrPut(agentId) { LinkedHashMap() }[capability] = state
        }
    }

    override fun agentScopes(agentId: String): Map<Capability, CapabilityGrantState> =
        synchronized(lock) { agents[agentId]?.toMap() ?: emptyMap() }

    override fun setAgentScopes(agentId: String, scopes: Map<Capability, CapabilityGrantState>) {
        require(agentId.isNotBlank()) { "Agent id must not be blank" }
        synchronized(lock) { agents[agentId] = LinkedHashMap(scopes) }
    }

    override fun setAgentScopesIfAbsent(
        agentId: String,
        scopes: Map<Capability, CapabilityGrantState>,
    ): Boolean {
        require(agentId.isNotBlank()) { "Agent id must not be blank" }
        return synchronized(lock) {
            if (agents[agentId].isNullOrEmpty()) {
                agents[agentId] = LinkedHashMap(scopes)
                true
            } else {
                false
            }
        }
    }

    override fun deleteAgent(agentId: String) {
        synchronized(lock) { agents.remove(agentId) }
    }
}

/**
 * Atomic JSON-backed [ScopeStore] persisted to [file] (`RAVEN-R7.md` §2).
 *
 * Loads lazily on first access (so constructing it on the UI thread performs zero disk I/O) and
 * commits every mutation via synced temporary file + atomic move ([writeAtomically]). A missing
 * file means no scopes (every capability defaults to [CapabilityGrantState.Ask]); an unparseable
 * one is copied to `<file>.corrupt` and treated the same; unknown capability names from newer
 * versions are ignored without failing load. A failed read throws and is retried on next access.
 *
 * Thread-safe for concurrent UI mutations and background [AgentRunner] reads.
 */
public class FileScopeStore(
    /** Backing JSON file (for example `files/raven/scopes.json`). */
    public val file: File,
) : ScopeStore {
    private val lock = Any()
    private var loaded: Boolean = false
    private val agents = LinkedHashMap<String, LinkedHashMap<Capability, CapabilityGrantState>>()

    override fun grantState(agentId: String, capability: Capability): CapabilityGrantState =
        synchronized(lock) {
            ensureLoadedLocked()
            agents[agentId]?.get(capability) ?: CapabilityGrantState.Ask
        }

    override fun setGrantState(agentId: String, capability: Capability, state: CapabilityGrantState) {
        require(agentId.isNotBlank()) { "Agent id must not be blank" }
        synchronized(lock) {
            ensureLoadedLocked()
            val map = agents.getOrPut(agentId) { LinkedHashMap() }
            if (map[capability] != state) {
                map[capability] = state
                persistLocked()
            }
        }
    }

    override fun agentScopes(agentId: String): Map<Capability, CapabilityGrantState> =
        synchronized(lock) {
            ensureLoadedLocked()
            agents[agentId]?.toMap() ?: emptyMap()
        }

    override fun setAgentScopes(agentId: String, scopes: Map<Capability, CapabilityGrantState>) {
        require(agentId.isNotBlank()) { "Agent id must not be blank" }
        synchronized(lock) {
            ensureLoadedLocked()
            val next = LinkedHashMap(scopes)
            if (agentId !in agents || agents[agentId] != next) {
                agents[agentId] = next
                persistLocked()
            }
        }
    }

    override fun setAgentScopesIfAbsent(
        agentId: String,
        scopes: Map<Capability, CapabilityGrantState>,
    ): Boolean {
        require(agentId.isNotBlank()) { "Agent id must not be blank" }
        return synchronized(lock) {
            ensureLoadedLocked()
            if (!agents[agentId].isNullOrEmpty()) return@synchronized false
            agents[agentId] = LinkedHashMap(scopes)
            persistLocked()
            true
        }
    }

    override fun deleteAgent(agentId: String) {
        synchronized(lock) {
            ensureLoadedLocked()
            if (agents.remove(agentId) != null) {
                persistLocked()
            }
        }
    }

    private fun ensureLoadedLocked() {
        if (loaded) return
        // An IOException propagates and leaves `loaded` false: starting empty after a failed read
        // would make the next write drop every other agent's scopes.
        val text = file.readTextOrEmpty()
        loaded = true
        if (text.isBlank()) return
        val root = (JsonParser.parse(text) as? ParseResult.Success)?.value as? JsonValue.Obj
        val agentsObj = root?.fields?.get("agents") as? JsonValue.Obj
        if (agentsObj == null) {
            // Unreadable: start from no scopes (every capability asks), and keep the bytes for
            // diagnosis because the next write replaces the file.
            file.copyTo(File(file.path + ".corrupt"), overwrite = true)
            return
        }
        for ((agentId, rawScopes) in agentsObj.fields) {
            if (agentId.isBlank()) continue
            val scopeObj = rawScopes as? JsonValue.Obj ?: continue
            val parsed = LinkedHashMap<Capability, CapabilityGrantState>()
            for ((capName, rawState) in scopeObj.fields) {
                val cap = Capability.entries.firstOrNull { it.name == capName } ?: continue
                val stateName = (rawState as? JsonValue.Str)?.value
                val state =
                    CapabilityGrantState.entries.firstOrNull { it.name == stateName }
                        ?: CapabilityGrantState.Ask
                parsed[cap] = state
            }
            agents[agentId] = parsed
        }
    }

    private fun persistLocked() {
        val agentsFields = LinkedHashMap<String, JsonValue>()
        for ((agentId, scopes) in agents) {
            val scopeFields = LinkedHashMap<String, JsonValue>()
            for ((cap, state) in scopes) {
                scopeFields[cap.name] = JsonValue.Str(state.name)
            }
            agentsFields[agentId] = JsonValue.Obj(scopeFields)
        }
        val root =
            JsonValue.Obj(
                linkedMapOf(
                    "version" to JsonValue.Number(FORMAT_VERSION.toString()),
                    "agents" to JsonValue.Obj(agentsFields),
                )
            )
        writeAtomically(file, root.toJsonString())
    }

    private companion object {
        const val FORMAT_VERSION: Int = 1
    }
}
