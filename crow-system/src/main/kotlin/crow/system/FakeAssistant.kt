package crow.system

import crow.runtime.ProcessHost
import crow.signals.Equality
import crow.signals.Lane
import crow.signals.Read
import crow.signals.externalSignal
import java.util.UUID

/**
 * Deterministic test double for [Assistant] (`SYSTEM.md` "Testing", `RAVEN-R8.md` §11).
 *
 * Automatically installed by [ProcessHost.assistant] on any non-Android [ProcessHost] (such as
 * `TestProcessHost`), and also constructible standalone (`FakeAssistant()`) or pre-installed via
 * `TestProcessHost.put(AssistantProcessKey, ...)`.
 *
 * Defaults:
 * - [isDefaultAssistant] defaults to `false` (and shares the same underlying process signal source
 *   as [FakePermissions]'s [SpecialAccess.AssistantRole] when bound to a [ProcessHost]).
 * - [screenTextEnabled] defaults to `false` (`RAVEN-R8.md` Decision 10C): calling [invoke] while
 *   `false` drops any supplied [ScreenSnapshot] and delivers `snapshot = null`.
 * - [deepLinkScheme] defaults to `null`; when non-blank, [invoke] records the generated
 *   `<scheme>://assistant?token=<id>` URI in [openedDeepLinks].
 *
 * @param process Optional [ProcessHost] to bind to so [isDefaultAssistant] stays in sync with
 *   `ProcessHost.permissions.special(SpecialAccess.AssistantRole)`.
 */
public class FakeAssistant(private val process: ProcessHost? = null) : Assistant, AutoCloseable {
    private val allowedSource: AssistantAllowedSource? = process?.assistantAllowedSource

    private val fallbackDefaultSignal =
        externalSignal(
            initial = false,
            equality = Equality.Structural,
            lane = Lane.Immediate,
        )

    private val lock = Any()
    private val listeners = LinkedHashSet<(AssistInvocation) -> Unit>()
    private val deepLinkHistory = ArrayList<String>()

    override val isDefaultAssistant: Read<Boolean>
        get() = allowedSource?.allowed ?: fallbackDefaultSignal

    @Volatile override var screenTextEnabled: Boolean = false

    @Volatile override var deepLinkScheme: String? = null

    /** Ordered snapshot of every `<scheme>://assistant?token=<id>` deep link built by [invoke]. */
    public val openedDeepLinks: List<String>
        get() = synchronized(lock) { deepLinkHistory.toList() }

    /**
     * Updates [isDefaultAssistant] (and the shared [SpecialAccess.AssistantRole] signal when bound
     * to a [ProcessHost]).
     */
    public fun setDefaultAssistant(isDefault: Boolean) {
        val src = allowedSource
        if (src != null) {
            src.set(isDefault)
        } else {
            fallbackDefaultSignal.value = isDefault
        }
    }

    /**
     * Simulates Android invoking the digital assistant.
     *
     * When [screenTextEnabled] is `false`, [snapshot] is ignored and the delivered
     * [AssistInvocation] carries `snapshot = null`. When [screenTextEnabled] is `true` and
     * [snapshot] is non-null, caps [ScreenSnapshot.appLabel] at
     * [ScreenSnapshot.MAX_APP_LABEL_LENGTH]. Records the generated deep link URI in
     * [openedDeepLinks] whenever [deepLinkScheme] is non-blank.
     */
    public fun invoke(
        snapshot: ScreenSnapshot? = null,
        token: String = UUID.randomUUID().toString(),
    ): AssistInvocation {
        val deliveredSnapshot =
            if (screenTextEnabled && snapshot != null) {
                snapshot.copy(appLabel = AssistStructureExtractor.capAppLabel(snapshot.appLabel))
            } else {
                null
            }
        val invocation = AssistInvocation(token = token, snapshot = deliveredSnapshot)
        val currentListeners = synchronized(lock) { listeners.toList() }
        for (listener in currentListeners) {
            listener(invocation)
        }
        val scheme = deepLinkScheme?.trim()?.takeIf { it.isNotEmpty() }
        if (scheme != null) {
            synchronized(lock) {
                deepLinkHistory += "$scheme://assistant?token=$token"
            }
        }
        return invocation
    }

    /** Clears [openedDeepLinks]. */
    public fun clearOpenedDeepLinks() {
        synchronized(lock) { deepLinkHistory.clear() }
    }

    override fun onAssist(listener: (AssistInvocation) -> Unit): () -> Unit {
        synchronized(lock) { listeners += listener }
        return { synchronized(lock) { listeners -= listener } }
    }

    override fun close() {
        synchronized(lock) { listeners.clear() }
    }
}
