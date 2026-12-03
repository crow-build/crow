package crow.showcase.data

import crow.inject.App
import crow.inject.Inject
import crow.inject.KeyedScope
import crow.inject.ScopeKey
import crow.inject.Scoped
import crow.inject.StateHolder
import crow.signals.Signal
import crow.signals.signal

/** Reactive lifecycle counters and switchable key powering the `crow-inject` [StudioScope] demo. */
public class StudioScopeCounters {
    public val scopeKey: Signal<Int> = signal(1)
    public val created: Signal<Int> = signal(0)
    public val closed: Signal<Int> = signal(0)

    /** Bumps [scopeKey], causing `ScopeHost(StudioScope::class)` to tear down and recreate its scope. */
    public fun rotateKey() {
        scopeKey.value = scopeKey.peek() + 1
    }
}

/** Keyed child scope under [App] demonstrated in `DataDeviceStudio`. */
@KeyedScope(parent = App::class)
public object StudioScope

/** Supplies the reactive key for [StudioScope]; changing it disposes and rebuilds the scope. */
@ScopeKey(StudioScope::class)
public fun studioScopeKey(counters: StudioScopeCounters): Int = counters.scopeKey.value

/**
 * Scoped [StateHolder] created when `ScopeHost(StudioScope::class)` mounts or rotates its key, and
 * automatically cleared via [onCleared] when the scope unmounts or its key changes.
 */
@Inject
@Scoped(StudioScope::class)
public class LiveScopedService(private val counters: StudioScopeCounters) : StateHolder() {
    public val id: Int = (counters.created.peek() + 1).also { counters.created.value = it }
    public val key: Int = counters.scopeKey.peek()

    override fun onCleared() {
        counters.closed.value = counters.closed.peek() + 1
    }
}
