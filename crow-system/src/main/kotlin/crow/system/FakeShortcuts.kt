package crow.system

import crow.runtime.ProcessHost
import crow.runtime.onShortcutUsed
import crow.signals.Read
import crow.signals.Signal
import crow.signals.currentOwner
import crow.signals.effect
import crow.signals.externalSignal
import crow.signals.onCleanup
import crow.signals.runWithOwner

/**
 * Deterministic in-memory test double for [Shortcuts] (`SHORTCUTS.md` §7), attached automatically
 * by [ProcessHost.shortcuts] on non-Android [ProcessHost]s such as `TestProcessHost`.
 *
 * Tracks static (optional test seed), dynamic, pinned, pending-pin, and disabled shortcuts;
 * enforces configurable [maxDynamicCount] and simulated background rate limiting (deferring
 * [setDynamic] until [ProcessHost.isForeground] flips from `false` to `true`); records [usedIds];
 * and exposes [tap], [confirmPin], [rejectPin], [unpin], and [setPinSupported] for JVM tests.
 *
 * @param process Backing [ProcessHost] (supplies `owner`, `isForeground`, and `onShortcutUsed`).
 * @param maxShortcutCountPerActivity Total static + dynamic shortcut cap (defaults to
 *   [DEFAULT_MAX_SHORTCUT_COUNT]).
 * @param staticShortcuts Optional static shortcuts seeded to model `crow.jsonc` `android.shortcuts`
 *   reducing [maxDynamicCount].
 * @param initialPinSupported Initial value for [isPinSupported].
 */
public class FakeShortcuts(
    private val process: ProcessHost,
    maxShortcutCountPerActivity: Int = DEFAULT_MAX_SHORTCUT_COUNT,
    staticShortcuts: List<Shortcut> = emptyList(),
    initialPinSupported: Boolean = true,
) : Shortcuts {
    private val lock = Any()
    private var maxPerActivity: Int = maxShortcutCountPerActivity
    private var staticList: List<Shortcut> = emptyList()
    private var pinSupportedFlag: Boolean = initialPinSupported
    private var rateLimitedFlag: Boolean = false
    private val dynamicList = ArrayList<Shortcut>()
    private var pendingDynamic: List<Shortcut>? = null
    private val longLivedMap = LinkedHashMap<String, Shortcut>()
    private val pinnedMap = LinkedHashMap<String, Shortcut>()
    private val pendingPinMap = LinkedHashMap<String, Shortcut>()
    private val disabledMap = LinkedHashMap<String, String>()
    private val usedList = ArrayList<String>()
    private val openedDeepLinkList = ArrayList<String>()
    private val deepLinkListeners = ArrayList<(String) -> Unit>()
    private var dynamicSetCount: Int = 0
    private var dynamicPushCount: Int = 0
    private val pinnedIdsSignal: Signal<Set<String>> = externalSignal(emptySet())

    init {
        require(maxShortcutCountPerActivity >= 0) {
            "maxShortcutCountPerActivity must be non-negative: $maxShortcutCountPerActivity"
        }
        setStaticShortcuts(staticShortcuts)

        if (!process.owner.isDisposed) {
            var lastForeground = process.isForeground.peek()
            runWithOwner(process.owner) {
                process.onShortcutUsed { id -> reportUsed(id) }
                effect({ process.isForeground.value }) { fg, _ ->
                    val wasForeground = lastForeground
                    lastForeground = fg
                    if (fg && !wasForeground) {
                        flushDeferredOnForeground()
                    }
                }
            }
        }
    }

    override val maxDynamicCount: Int
        get() = synchronized(lock) { (maxPerActivity - staticList.size).coerceAtLeast(0) }

    override val isPinSupported: Boolean
        get() = synchronized(lock) { pinSupportedFlag }

    override val pinnedIds: Read<Set<String>>
        get() = pinnedIdsSignal

    /**
     * Currently configured static shortcuts seeded to model `crow.jsonc` `android.shortcuts` in
     * JVM tests.
     */
    public val staticShortcuts: List<Shortcut>
        get() = synchronized(lock) { staticList.toList() }

    /** Currently active dynamic shortcuts in normalized rank/declaration order. */
    public val dynamicShortcuts: List<Shortcut>
        get() = synchronized(lock) { dynamicList.toList() }

    /**
     * Long-lived conversation shortcuts retained in simulated cached storage (`longLived = true`)
     * even after eviction from [dynamicShortcuts], keyed by [Shortcut.id]. Evicted only via
     * [remove]`(ids, includeLongLived = true)`.
     */
    public val longLivedShortcuts: Map<String, Shortcut>
        get() = synchronized(lock) { LinkedHashMap(longLivedMap) }

    /** Currently pinned shortcuts keyed by [Shortcut.id] after [confirmPin]. */
    public val pinnedShortcuts: Map<String, Shortcut>
        get() = synchronized(lock) { LinkedHashMap(pinnedMap) }

    /** Pin requests awaiting [confirmPin] or [rejectPin], keyed by [Shortcut.id]. */
    public val pendingPins: Map<String, Shortcut>
        get() = synchronized(lock) { LinkedHashMap(pendingPinMap) }

    /** Disabled shortcut ids mapped to their disabled message from [disable]. */
    public val disabledShortcuts: Map<String, String>
        get() = synchronized(lock) { LinkedHashMap(disabledMap) }

    /** Chronological list of shortcut ids reported via [reportUsed], [tap], or `ProcessHost.reportShortcutUsed`. */
    public val usedIds: List<String>
        get() = synchronized(lock) { usedList.toList() }

    /** Chronological list of deep-link URIs opened by [tap]. */
    public val openedDeepLinks: List<String>
        get() = synchronized(lock) { openedDeepLinkList.toList() }

    /** Total number of times [setDynamic] was invoked; assert on this to prove zero redundant syncs. */
    public val setDynamicCallCount: Int
        get() = synchronized(lock) { dynamicSetCount }

    /** Total number of times [pushDynamic] was invoked. */
    public val pushDynamicCallCount: Int
        get() = synchronized(lock) { dynamicPushCount }

    /** Whether simulated background rate limiting is currently active via [setRateLimited]. */
    public val rateLimited: Boolean
        get() = synchronized(lock) { rateLimitedFlag }

    override fun setDynamic(shortcuts: List<Shortcut>): Boolean {
        val normalized = normalizeDynamicShortcuts(shortcuts, maxDynamicCount)
        return synchronized(lock) {
            dynamicSetCount++
            if (rateLimitedFlag) {
                pendingDynamic = normalized
                false
            } else {
                pendingDynamic = null
                applyNormalizedDynamicLocked(normalized)
                true
            }
        }
    }

    override fun pushDynamic(shortcut: Shortcut): Boolean =
        synchronized(lock) {
            dynamicPushCount++
            val budget = (maxPerActivity - staticList.size).coerceAtLeast(0)
            val merged =
                ArrayList<Shortcut>(dynamicList.size + 1).apply {
                    for (existing in dynamicList) {
                        if (existing.id != shortcut.id) add(existing)
                    }
                    add(shortcut)
                }
            val normalized =
                if (budget == 0) emptyList() else merged.sortedBy { it.rank }.take(budget)
            dynamicList.clear()
            dynamicList.addAll(normalized)
            if (shortcut.longLived) {
                longLivedMap[shortcut.id] = shortcut
            }
            disabledMap.remove(shortcut.id)
            true
        }

    override fun reportUsed(id: String) {
        require(id.isNotBlank()) { "Shortcut id must not be blank" }
        synchronized(lock) { usedList += id }
    }

    override fun requestPin(shortcut: Shortcut): ShortcutPinResult =
        synchronized(lock) {
            if (!pinSupportedFlag) return ShortcutPinResult.Unsupported
            if (shortcut.id in pinnedMap) return ShortcutPinResult.AlreadyPinned
            pendingPinMap[shortcut.id] = shortcut
            ShortcutPinResult.Requested
        }

    override fun disable(ids: List<String>, message: String) {
        require(message.isNotBlank()) { "Shortcut disabled message must not be blank" }
        if (ids.isEmpty()) return
        for (id in ids) {
            require(id.isNotBlank()) { "Shortcut id must not be blank" }
        }
        val idSet = ids.toSet()
        synchronized(lock) {
            dynamicList.removeAll { it.id in idSet }
            pendingDynamic = pendingDynamic?.filterNot { it.id in idSet }
            for (id in ids) {
                disabledMap[id] = message
            }
        }
    }

    override fun remove(ids: List<String>, includeLongLived: Boolean) {
        if (ids.isEmpty()) return
        for (id in ids) {
            require(id.isNotBlank()) { "Shortcut id must not be blank" }
        }
        val idSet = ids.toSet()
        synchronized(lock) {
            dynamicList.removeAll { it.id in idSet }
            pendingDynamic = pendingDynamic?.filterNot { it.id in idSet }
            if (includeLongLived) {
                for (id in ids) {
                    longLivedMap.remove(id)
                }
            }
        }
    }

    override fun removeAll() {
        synchronized(lock) {
            dynamicList.clear()
            pendingDynamic = null
        }
    }

    /**
     * Updates whether the simulated launcher supports pinned shortcuts. Call in tests to verify
     * graceful fallback UI when [requestPin] returns [ShortcutPinResult.Unsupported].
     */
    public fun setPinSupported(supported: Boolean) {
        synchronized(lock) { pinSupportedFlag = supported }
    }

    /**
     * Enables or disables simulated background rate limiting.
     *
     * While `true`, [setDynamic] defers the latest list and returns `false`. Transitioning
     * [ProcessHost.isForeground] from `false` to `true` lifts rate limiting and applies the latest
     * deferred list, matching Android's `ShortcutManager` behavior.
     */
    public fun setRateLimited(limited: Boolean) {
        synchronized(lock) { rateLimitedFlag = limited }
    }

    /**
     * Updates the simulated platform `getMaxShortcutCountPerActivity()` cap. Use in tests to
     * exercise tight launcher budgets and truncation boundaries.
     */
    public fun setMaxShortcutCount(max: Int) {
        require(max >= 0) { "maxShortcutCountPerActivity must be non-negative: $max" }
        synchronized(lock) { maxPerActivity = max }
    }

    /**
     * Replaces the seeded static shortcuts (validating unique ids) to test how static shortcuts
     * reduce [maxDynamicCount] and remain tappable via [tap].
     */
    public fun setStaticShortcuts(shortcuts: List<Shortcut>) {
        val seen = HashSet<String>(shortcuts.size)
        for (s in shortcuts) {
            require(seen.add(s.id)) { "Duplicate static shortcut id '${s.id}'" }
        }
        synchronized(lock) { staticList = shortcuts.toList() }
    }

    /**
     * Simulates the user confirming a pending pin request for [id], moving it into
     * [pinnedShortcuts] and updating [pinnedIds] reactively. Returns `false` if no pin request is
     * pending for [id].
     */
    public fun confirmPin(id: String): Boolean {
        val nextIds =
            synchronized(lock) {
                val shortcut = pendingPinMap.remove(id) ?: return false
                pinnedMap[id] = shortcut
                disabledMap.remove(id)
                pinnedMap.keys.toSet()
            }
        pinnedIdsSignal.value = nextIds
        return true
    }

    /**
     * Simulates the user dismissing a pending pin request for [id]. Returns `false` if no pin
     * request is pending for [id].
     */
    public fun rejectPin(id: String): Boolean =
        synchronized(lock) { pendingPinMap.remove(id) != null }

    /**
     * Simulates the user removing pinned shortcut [id] from the home screen, updating [pinnedIds]
     * reactively. Returns `false` if [id] was not pinned.
     */
    public fun unpin(id: String): Boolean {
        val nextIds =
            synchronized(lock) {
                pinnedMap.remove(id) ?: return false
                pinnedMap.keys.toSet()
            }
        pinnedIdsSignal.value = nextIds
        return true
    }

    /**
     * Subscribes to deep-link URIs opened by [tap]`(id)` (for example, to forward them into
     * `TestAppHost.openDeepLink`). Unsubscribes automatically on the current `Owner`'s cleanup when
     * called inside an owner.
     */
    public fun onDeepLink(listener: (String) -> Unit): () -> Unit {
        synchronized(lock) { deepLinkListeners += listener }
        val remove: () -> Unit = { synchronized(lock) { deepLinkListeners.remove(listener) } }
        if (currentOwner() != null) onCleanup(remove)
        return remove
    }

    /**
     * Simulates the user tapping shortcut [id] from the launcher menu or Home screen.
     *
     * If [id] is disabled via [disable], returns `null` without recording usage or firing deep
     * links. Otherwise records [id] in [usedIds], appends the encoded target URI to
     * [openedDeepLinks], notifies [onDeepLink] listeners, and returns the URI.
     *
     * @throws IllegalStateException if no static, dynamic, or pinned shortcut exists with [id].
     */
    public fun tap(id: String): String? {
        val (uri, listeners) =
            synchronized(lock) {
                val shortcut =
                    dynamicList.firstOrNull { it.id == id }
                        ?: pinnedMap[id]
                        ?: longLivedMap[id]
                        ?: staticList.firstOrNull { it.id == id }
                        ?: throw IllegalStateException("No shortcut with id '$id'")
                if (id in disabledMap) return null
                val resolved = shortcut.target.toUriString()
                usedList += id
                openedDeepLinkList += resolved
                resolved to deepLinkListeners.toList()
            }
        for (listener in listeners) listener(uri)
        return uri
    }

    private fun flushDeferredOnForeground() {
        synchronized(lock) {
            rateLimitedFlag = false
            val deferred = pendingDynamic ?: return
            pendingDynamic = null
            val budget = (maxPerActivity - staticList.size).coerceAtLeast(0)
            applyNormalizedDynamicLocked(deferred.take(budget))
        }
    }

    private fun applyNormalizedDynamicLocked(normalized: List<Shortcut>) {
        dynamicList.clear()
        dynamicList.addAll(normalized)
        for (shortcut in normalized) {
            if (shortcut.longLived) {
                longLivedMap[shortcut.id] = shortcut
            }
            disabledMap.remove(shortcut.id)
        }
    }

    /** Defaults for [FakeShortcuts] configuration in JVM tests. */
    public companion object {
        /** Default simulated platform `getMaxShortcutCountPerActivity()` budget (matches AOSP default). */
        public const val DEFAULT_MAX_SHORTCUT_COUNT: Int = 5
    }
}
