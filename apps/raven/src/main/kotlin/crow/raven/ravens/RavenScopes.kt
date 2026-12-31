package crow.raven.ravens

import crow.agent.AgentProfile
import crow.agent.Capability
import crow.agent.CapabilityGrantState
import crow.agent.ScopeMode
import crow.agent.ScopeStore
import crow.runtime.ProcessHost
import java.io.File

/**
 * Capability templates, active R7 capability list, and lazy migration helper for Raven
 * (`RAVEN-R7.md` §2).
 *
 * Existing ravens from R5/R6 without an entry in `files/raven/scopes.json`, as well as newly
 * created ravens under Simple mode, inherit these templates so existing workflows keep working
 * without surprise approval prompts. Under [ScopeMode.Strict], new ravens start with [ALL_ASK]
 * (every active capability explicitly recorded as [CapabilityGrantState.Ask] so lazy default
 * seeding via [ScopeStore.setAgentScopesIfAbsent] never overwrites them).
 */
internal object RavenScopes {
    /**
     * The capabilities shown in Raven's safety UI (`RAVEN-R7.md` §§2–3, plus R8's intents,
     * notifications, and runtime-permission device data). Reserved R8/R9 capabilities stay hidden
     * until tools register for them.
     */
    val ACTIVE_CAPABILITIES: List<Capability> =
        listOf(
            Capability.WorkspaceRead,
            Capability.WorkspaceWrite,
            Capability.WorkspaceShell,
            Capability.Timers,
            Capability.Intents,
            Capability.NotificationListener,
            Capability.ScreenContext,
            Capability.Location,
            Capability.Contacts,
            Capability.Calendar,
            Capability.WebSearch,
            Capability.ImageGeneration,
            Capability.Vault,
        )

    /** Strict-mode scope map: every active capability explicitly stored as [CapabilityGrantState.Ask]. */
    val ALL_ASK: Map<Capability, CapabilityGrantState> =
        ACTIVE_CAPABILITIES.associateWithTo(LinkedHashMap()) { CapabilityGrantState.Ask }

    /** Simple-mode default scopes for the primary raven (`sh` remains always-ask at runtime). */
    val PRIMARY_SIMPLE: Map<Capability, CapabilityGrantState> =
        linkedMapOf(
            Capability.WorkspaceRead to CapabilityGrantState.Allowed,
            Capability.WorkspaceWrite to CapabilityGrantState.Allowed,
            Capability.WorkspaceShell to CapabilityGrantState.Allowed,
            Capability.Timers to CapabilityGrantState.Allowed,
            // Each intent opens the other app's own screen to confirm; drafts in the person's
            // name and background launches ask anyway (RAVEN-R8.md §5).
            Capability.Intents to CapabilityGrantState.Allowed,
            // Notifications and device-data capabilities default to Ask for every template,
            // primary included (`RAVEN-R8.md` §3.2 gate 3, §6.1).
            Capability.NotificationListener to CapabilityGrantState.Ask,
            // Attaching the screen-text chip is the person's own act on the primary raven;
            // still gated by the default-off Settings switch and AssistantRole (`RAVEN-R8.md` §4.3).
            Capability.ScreenContext to CapabilityGrantState.Allowed,
            Capability.Location to CapabilityGrantState.Ask,
            Capability.Contacts to CapabilityGrantState.Ask,
            Capability.Calendar to CapabilityGrantState.Ask,
            // Each search spends the person's credits, so the first one says so and asks; "always"
            // is one tap away. Ravens made before this scope existed read as Ask too.
            Capability.WebSearch to CapabilityGrantState.Ask,
            Capability.ImageGeneration to CapabilityGrantState.Allowed,
            Capability.Vault to CapabilityGrantState.Ask,
        )

    /** Simple-mode default scopes for a general specialist raven. */
    val SPECIALIST_SIMPLE: Map<Capability, CapabilityGrantState> =
        linkedMapOf(
            Capability.WorkspaceRead to CapabilityGrantState.Allowed,
            Capability.WorkspaceWrite to CapabilityGrantState.Allowed,
            Capability.Timers to CapabilityGrantState.Allowed,
            Capability.ImageGeneration to CapabilityGrantState.Allowed,
            Capability.WorkspaceShell to CapabilityGrantState.Ask,
            Capability.Intents to CapabilityGrantState.Ask,
            Capability.NotificationListener to CapabilityGrantState.Ask,
            Capability.ScreenContext to CapabilityGrantState.Ask,
            Capability.Location to CapabilityGrantState.Ask,
            Capability.Contacts to CapabilityGrantState.Ask,
            Capability.Calendar to CapabilityGrantState.Ask,
            Capability.WebSearch to CapabilityGrantState.Ask,
            Capability.Vault to CapabilityGrantState.Ask,
        )

    /** Returns the Simple-mode default scope map for [profile]. */
    fun defaultFor(profile: AgentProfile): Map<Capability, CapabilityGrantState> =
        if (profile.primary) PRIMARY_SIMPLE else SPECIALIST_SIMPLE

    /** Returns the initial proposed scope map for a new raven under [mode]. */
    fun proposedFor(
        mode: ScopeMode,
        primary: Boolean = false,
    ): Map<Capability, CapabilityGrantState> =
        when (mode) {
            ScopeMode.Strict -> LinkedHashMap(ALL_ASK)
            ScopeMode.Simple -> LinkedHashMap(if (primary) PRIMARY_SIMPLE else SPECIALIST_SIMPLE)
        }

    /**
     * Seeds [scopeStore] with [defaultFor] for [profile] if [profile] has no persisted scopes yet,
     * atomically, so scopes the person sets at the same time are never overwritten.
     */
    fun ensureDefaults(scopeStore: ScopeStore, profile: AgentProfile) {
        scopeStore.setAgentScopesIfAbsent(profile.id, defaultFor(profile))
    }

    /** `files/raven/scopes.json`, or next to the ravens folder when the process has no data dir. */
    fun file(process: ProcessHost, ravens: Ravens): File =
        File(process.dataDir?.let { File(it, "raven") } ?: ravens.directory.root, "scopes.json")
}

/**
 * Delegating [ScopeStore] that ensures [profile]'s Simple defaults are seeded on the first access
 * on `Dispatchers.IO` inside `AgentRunner`, avoiding any race between raven creation and its first
 * tool call while keeping all `scopes.json` disk I/O off the UI thread.
 */
internal class EnsuringScopeStore(
    private val delegate: ScopeStore,
    private val profile: AgentProfile,
) : ScopeStore {
    @Volatile private var seeded: Boolean = false

    private fun ensureSeeded() {
        if (!seeded) {
            RavenScopes.ensureDefaults(delegate, profile)
            seeded = true
        }
    }

    override fun grantState(agentId: String, capability: Capability): CapabilityGrantState {
        if (agentId == profile.id) ensureSeeded()
        return delegate.grantState(agentId, capability)
    }

    override fun setGrantState(agentId: String, capability: Capability, state: CapabilityGrantState) {
        if (agentId == profile.id) ensureSeeded()
        delegate.setGrantState(agentId, capability, state)
    }

    override fun agentScopes(agentId: String): Map<Capability, CapabilityGrantState> {
        if (agentId == profile.id) ensureSeeded()
        return delegate.agentScopes(agentId)
    }

    override fun setAgentScopes(agentId: String, scopes: Map<Capability, CapabilityGrantState>) {
        if (agentId == profile.id) seeded = true
        delegate.setAgentScopes(agentId, scopes)
    }

    override fun setAgentScopesIfAbsent(
        agentId: String,
        scopes: Map<Capability, CapabilityGrantState>,
    ): Boolean {
        if (agentId == profile.id) seeded = true
        return delegate.setAgentScopesIfAbsent(agentId, scopes)
    }

    override fun deleteAgent(agentId: String) {
        delegate.deleteAgent(agentId)
    }
}
