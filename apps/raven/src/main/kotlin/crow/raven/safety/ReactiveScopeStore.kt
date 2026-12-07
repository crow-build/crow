package crow.raven.safety

import crow.agent.AgentProfile
import crow.agent.Capability
import crow.agent.CapabilityGrantState
import crow.agent.ScopeStore
import crow.raven.ravens.RavenScopes
import crow.signals.Read
import crow.signals.Signal
import crow.signals.signal
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Reactive wrapper over `crow-agent`'s pure-JVM [ScopeStore] (`RAVEN-R7.md` §§1–3).
 *
 * `crow-agent` intentionally has no `crow-signals` dependency. This adapter delegates every
 * [ScopeStore] call to [delegate], bumps [version] on [scope]'s thread whenever any write goes
 * through it (whether initiated by UI toggles, raven creation, `AgentRunner` `Always` grants,
 * default seeding, or `AgentHost.forget` deletion), and provides suspending / async helpers that
 * run every [delegate] disk read and write strictly on [io] (never on the UI thread).
 */
public class ReactiveScopeStore(
    /** Backing thread-safe durable [ScopeStore] (typically [crow.agent.FileScopeStore]). */
    public val delegate: ScopeStore,
    private val scope: CoroutineScope,
    /** Background dispatcher used for every [delegate] disk read and write (default [Dispatchers.IO]). */
    public val io: CoroutineContext = Dispatchers.IO,
) : ScopeStore {
    private val revision = AtomicLong(0L)
    private val _version: Signal<Long> = signal(0L)

    /**
     * Monotonically increasing revision bumped on [scope]'s thread after every mutation written
     * through this store. UI screens observe [version] and reload snapshots off the UI thread.
     */
    public val version: Read<Long>
        get() = _version

    override fun grantState(agentId: String, capability: Capability): CapabilityGrantState =
        delegate.grantState(agentId, capability)

    override fun setGrantState(agentId: String, capability: Capability, state: CapabilityGrantState) {
        delegate.setGrantState(agentId, capability, state)
        notifyChangedAsync()
    }

    override fun agentScopes(agentId: String): Map<Capability, CapabilityGrantState> =
        delegate.agentScopes(agentId)

    override fun setAgentScopes(agentId: String, scopes: Map<Capability, CapabilityGrantState>) {
        delegate.setAgentScopes(agentId, scopes)
        notifyChangedAsync()
    }

    override fun setAgentScopesIfAbsent(
        agentId: String,
        scopes: Map<Capability, CapabilityGrantState>,
    ): Boolean {
        val written = delegate.setAgentScopesIfAbsent(agentId, scopes)
        if (written) notifyChangedAsync()
        return written
    }

    override fun deleteAgent(agentId: String) {
        delegate.deleteAgent(agentId)
        notifyChangedAsync()
    }

    /** Loads durable scopes for every id in [agentIds] on [io]. */
    public suspend fun loadAll(
        agentIds: List<String>,
    ): Map<String, Map<Capability, CapabilityGrantState>> =
        withContext(io) {
            LinkedHashMap<String, Map<Capability, CapabilityGrantState>>(agentIds.size).apply {
                for (id in agentIds) {
                    put(id, delegate.agentScopes(id))
                }
            }
        }

    /** Loads durable scopes for [agentId] on [io]. */
    public suspend fun loadAgent(agentId: String): Map<Capability, CapabilityGrantState> =
        withContext(io) { delegate.agentScopes(agentId) }

    /**
     * Writes [state] for `(agentId, capability)` on [io] and bumps [version] on [scope]'s thread.
     */
    public fun setGrantStateAsync(
        agentId: String,
        capability: Capability,
        state: CapabilityGrantState,
        onDone: () -> Unit = {},
    ): Job =
        scope.launch {
            withContext(io) {
                delegate.setGrantState(agentId, capability, state)
            }
            bumpVersionOnScopeThread()
            onDone()
        }

    /**
     * Replaces all stored scopes for [agentId] with [scopes] on [io] and bumps [version] on
     * [scope]'s thread.
     */
    public suspend fun setAgentScopesSuspending(
        agentId: String,
        scopes: Map<Capability, CapabilityGrantState>,
    ) {
        withContext(io) {
            delegate.setAgentScopes(agentId, scopes)
        }
        notifyChangedAsync()
    }

    /**
     * Resets every non-primary (specialist) raven in [profiles] to [RavenScopes.ALL_ASK] on [io],
     * bumping [version] on [scope]'s thread and reporting the number of specialists reset to
     * [onDone].
     *
     * **Primary exclusion rationale (`RAVEN-R7.md` §2):** The primary raven is the person's
     * trusted front door for day-to-day chat, notes, timers, and images; resetting it alongside
     * specialists would trigger surprise prompts on routine front-door tasks. This bulk action
     * therefore resets specialists only, while the person can still toggle any individual primary
     * capability directly in "Who can do what".
     */
    public fun resetAllSpecialistsToAskAsync(
        profiles: List<AgentProfile>,
        onDone: (resetCount: Int) -> Unit = {},
    ): Job {
        val specialistIds = profiles.filter { !it.primary }.map { it.id }
        return scope.launch {
            if (specialistIds.isNotEmpty()) {
                withContext(io) {
                    for (id in specialistIds) {
                        delegate.setAgentScopes(id, RavenScopes.ALL_ASK)
                    }
                }
                bumpVersionOnScopeThread()
            }
            onDone(specialistIds.size)
        }
    }

    private fun notifyChangedAsync() {
        val next = revision.incrementAndGet()
        scope.launch {
            if (_version.peek() < next) _version.value = next
        }
    }

    private fun bumpVersionOnScopeThread() {
        val next = revision.incrementAndGet()
        if (_version.peek() < next) _version.value = next
    }
}
