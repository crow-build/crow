package crow.agent.android

import crow.agent.AgentClock
import crow.agent.HiddenItem
import crow.agent.SensitiveContentFilter
import crow.agent.SensitiveFilterMode
import crow.agent.SystemAgentClock
import crow.agent.TaintSources
import crow.runtime.ProcessHost
import crow.signals.Owner
import crow.signals.onCleanup
import crow.signals.runWithOwner
import crow.system.AssistInvocation
import crow.system.Assistant
import crow.system.ScreenSnapshot
import crow.system.assistant

/**
 * Redacted screen-context snapshot handed from [AndroidAssistantRelay.consume] to the app after
 * passing through [SensitiveContentFilter] (`RAVEN-R8.md` §4.3).
 *
 * All extracted text enters a raven run strictly as `Provenance.Untrusted` attributed to
 * [taintSource] (`"screen:<packageName>"`).
 *
 * @property packageName Foreground app package name captured by `AssistStructureExtractor`.
 * @property appLabel Human-readable app label (capped at 50 characters).
 * @property webUri Optional sanitized web URL (query, fragment, and credentials stripped).
 * @property text Visible screen text after [SensitiveContentFilter.filter].
 * @property capturedAtMillis Epoch timestamp in milliseconds when the snapshot was extracted.
 * @property hiddenItems Summary of sensitive items redacted by [SensitiveContentFilter] for
 *   privacy-receipt badges.
 */
public data class FilteredScreenSnapshot(
    public val packageName: String,
    public val appLabel: String,
    public val webUri: String? = null,
    public val text: String,
    public val capturedAtMillis: Long,
    public val hiddenItems: List<HiddenItem> = emptyList(),
) {
    /** Normalized taint attribution label (`"screen:<packageName>"`). */
    public val taintSource: String
        get() = TaintSources.screen(packageName)
}

/**
 * Single-use, 60-second in-memory buffer bridging [ProcessHost.assistant] into an app's assistant
 * deep-link flow (`RAVEN-R8.md` §4.3).
 *
 * Subscribes to [Assistant.onAssist] for the lifetime of [owner] (automatically unsubscribing and
 * clearing any buffered screen text when [owner] is disposed or [close] is called). Whenever an
 * [AssistInvocation] carries a [ScreenSnapshot]:
 * 1. Runs [SensitiveContentFilter.filter] immediately so raw 2FA codes, card numbers, money
 *    amounts, and credentials never sit in memory or reach any caller.
 * 2. Stores at most **one** redacted [FilteredScreenSnapshot] purely in memory (zero disk writes)
 *    under [AssistInvocation.token] for [ttlMillis] (default 60 seconds). Any newer invocation
 *    replaces or clears the previous slot.
 * 3. [consume] returns the snapshot at most once for its matching token while unexpired, removing
 *    it from memory immediately.
 *
 * @param assistant Process-scoped [Assistant] source (real Android bridge or `FakeAssistant`).
 * @param owner Reactive [Owner] governing subscription lifetime (typically [ProcessHost.owner]).
 * @param clock Clock used for TTL checks (inject a deterministic fake clock in tests).
 * @param filterMode Live supplier of [SensitiveFilterMode] (defaults to
 *   [SensitiveFilterMode.ExternalOnly]).
 * @param ttlMillis Lifetime of a buffered snapshot in milliseconds (default [DEFAULT_TTL_MILLIS]).
 */
public class AndroidAssistantRelay(
    assistant: Assistant,
    owner: Owner,
    private val clock: AgentClock = SystemAgentClock,
    private val filterMode: () -> SensitiveFilterMode = { SensitiveFilterMode.ExternalOnly },
    private val ttlMillis: Long = DEFAULT_TTL_MILLIS,
) : AutoCloseable {

    /** Creates an [AndroidAssistantRelay] bound to [process]'s [ProcessHost.assistant] and [ProcessHost.owner]. */
    public constructor(
        process: ProcessHost,
        clock: AgentClock = SystemAgentClock,
        filterMode: () -> SensitiveFilterMode = { SensitiveFilterMode.ExternalOnly },
        ttlMillis: Long = DEFAULT_TTL_MILLIS,
    ) : this(
        assistant = process.assistant,
        owner = process.owner,
        clock = clock,
        filterMode = filterMode,
        ttlMillis = ttlMillis,
    )

    init {
        require(ttlMillis > 0L) { "ttlMillis must be positive" }
    }

    private class BufferedEntry(
        val token: String,
        val snapshot: FilteredScreenSnapshot,
        val expiresAtMillis: Long,
    )

    private val lock = Any()
    private var buffered: BufferedEntry? = null
    private var unsubscribe: (() -> Unit)? = null

    @Volatile private var closed: Boolean = owner.isDisposed

    init {
        if (!closed) {
            unsubscribe = assistant.onAssist { invocation -> handleInvocation(invocation) }
            runWithOwner(owner) {
                onCleanup { close() }
            }
        }
    }

    /**
     * Reads and immediately removes the redacted [FilteredScreenSnapshot] buffered under [token],
     * or returns `null` when no entry matches [token], the entry was already consumed/discarded, or
     * [ttlMillis] has elapsed.
     */
    public fun consume(token: String): FilteredScreenSnapshot? {
        if (closed || token.isBlank()) return null
        val now = clock.nowMillis()
        synchronized(lock) {
            val entry = buffered ?: return null
            if (now >= entry.expiresAtMillis) {
                buffered = null
                return null
            }
            if (entry.token != token) return null
            buffered = null
            return entry.snapshot
        }
    }

    /**
     * Discards the buffered snapshot immediately (for example, when the person dismisses the screen
     * context chip). When [token] is `null`, clears any buffered entry; otherwise clears only if
     * the buffered entry matches [token].
     */
    public fun discard(token: String? = null) {
        synchronized(lock) {
            if (token == null || buffered?.token == token) {
                buffered = null
            }
        }
    }

    override fun close() {
        closed = true
        val unsub = unsubscribe
        unsubscribe = null
        unsub?.invoke()
        synchronized(lock) { buffered = null }
    }

    private fun handleInvocation(invocation: AssistInvocation) {
        if (closed) return
        val raw: ScreenSnapshot? = invocation.snapshot
        if (raw == null) {
            synchronized(lock) { buffered = null }
            return
        }
        val source = TaintSources.screen(raw.packageName)
        val filtered =
            SensitiveContentFilter.filter(
                text = raw.text,
                source = source,
                mode = filterMode(),
            )
        // A URL path can carry codes too (`/reset/123456`): it goes through the same filter.
        val filteredUri =
            raw.webUri?.let { SensitiveContentFilter.filter(text = it, source = source, mode = filterMode()) }
        val sanitized =
            FilteredScreenSnapshot(
                packageName = raw.packageName,
                appLabel = raw.appLabel,
                webUri = filteredUri?.text,
                text = filtered.text,
                capturedAtMillis = raw.capturedAtMillis,
                hiddenItems =
                    SensitiveContentFilter.mergeHiddenItems(
                        filtered.hiddenItems + filteredUri?.hiddenItems.orEmpty()
                    ),
            )
        val entry =
            BufferedEntry(
                token = invocation.token,
                snapshot = sanitized,
                expiresAtMillis = clock.nowMillis() + ttlMillis,
            )
        synchronized(lock) {
            if (!closed) {
                buffered = entry
            }
        }
    }

    public companion object {
        /** Default in-memory retention window for a captured screen snapshot: 60 seconds. */
        public const val DEFAULT_TTL_MILLIS: Long = 60_000L
    }
}
