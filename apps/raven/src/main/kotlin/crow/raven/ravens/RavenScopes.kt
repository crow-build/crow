package crow.raven.ravens

import crow.agent.AgentProfile
import crow.agent.Capability
import crow.agent.CapabilityGrantState
import crow.agent.ScopeStore
import crow.runtime.ProcessHost
import java.io.File

/**
 * Simple-mode default capability templates and lazy migration helper for Raven (`RAVEN-R7.md` §2).
 *
 * Existing ravens from R5/R6 without an entry in `files/raven/scopes.json`, as well as newly
 * created ravens under Simple mode, inherit these templates so existing workflows keep working
 * without surprise approval prompts.
 */
internal object RavenScopes {
    /** Simple-mode default scopes for the primary raven (`sh` remains always-ask at runtime). */
    val PRIMARY_SIMPLE: Map<Capability, CapabilityGrantState> =
        linkedMapOf(
            Capability.WorkspaceRead to CapabilityGrantState.Allowed,
            Capability.WorkspaceWrite to CapabilityGrantState.Allowed,
            Capability.WorkspaceShell to CapabilityGrantState.Allowed,
            Capability.Timers to CapabilityGrantState.Allowed,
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
            Capability.Vault to CapabilityGrantState.Ask,
        )

    /** Returns the Simple-mode default scope map for [profile]. */
    fun defaultFor(profile: AgentProfile): Map<Capability, CapabilityGrantState> =
        if (profile.primary) PRIMARY_SIMPLE else SPECIALIST_SIMPLE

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
