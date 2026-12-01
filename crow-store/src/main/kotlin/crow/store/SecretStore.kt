package crow.store

import crow.signals.Crow
import crow.signals.Read
import crow.signals.Signal
import crow.signals.externalSignal
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable

/**
 * Small named secrets (API keys, tokens) kept encrypted at rest. Values are never logged.
 *
 * On Android (`ProcessHost.secrets` in `crow-ui`), entries are encrypted with AES-256-GCM under an
 * Android Keystore key and stored in `noBackupFilesDir` so they are excluded from cloud backup and
 * device transfer. Because hardware-backed keys cannot survive device transfers and can be
 * invalidated by OS or lock-screen resets, stored secrets can disappear at any time and callers
 * must handle `null` from [get] gracefully.
 *
 * Names must be non-blank; values may be any string (including empty).
 */
public interface SecretStore {
    /** Returns the secret stored under [name], or `null` if absent or unreadable. */
    public fun get(name: String): String?

    /**
     * Returns a reactive [Read] reporting whether a secret is currently stored under [name].
     *
     * Use this to drive UI state (such as "Saved" / "Not set" badges or API-key prompts) without
     * copying secret values into signals or hand-rolling presence flags that can drift from [put]
     * and [remove]. The returned signal never exposes the secret value, updates only when presence
     * actually changes, and stays in sync across every caller sharing this store.
     *
     * [put] and [remove] may run on any thread, so presence changes reach the signal on the graph
     * thread, in order, at the next flush.
     */
    public fun has(name: String): Read<Boolean>

    /**
     * Stores or replaces [value] under [name].
     *
     * @throws IllegalStateException if the secret couldn't be saved (the store is unchanged), so
     *   callers can tell the user instead of losing the value on the next launch.
     */
    public fun put(name: String, value: String)

    /**
     * Removes any secret stored under [name] (no-op if absent).
     *
     * @throws IllegalStateException if the removal couldn't be saved (the store is unchanged).
     */
    public fun remove(name: String)
}

/**
 * Thread-safe in-memory [SecretStore] for unit tests, previews, and non-Android hosts.
 *
 * Entries live only in process memory, are never written to disk, and are never exposed by
 * [toString].
 */
public class InMemorySecretStore : SecretStore {
    private val lock = Any()
    private val entries = HashMap<String, String>()
    private val presence = SecretPresence()

    override fun get(name: String): String? {
        requireNonBlankSecretName(name)
        return synchronized(lock) { entries[name] }
    }

    override fun has(name: String): Read<Boolean> {
        requireNonBlankSecretName(name)
        return synchronized(lock) { presence.observe(name, name in entries) }
    }

    override fun put(name: String, value: String) {
        requireNonBlankSecretName(name)
        synchronized(lock) {
            entries[name] = value
            presence.set(name, true)
        }
    }

    override fun remove(name: String) {
        requireNonBlankSecretName(name)
        synchronized(lock) {
            entries.remove(name)
            presence.set(name, false)
        }
    }

    override fun toString(): String = "InMemorySecretStore"
}

/**
 * Per-name reactive presence signals shared by [InMemorySecretStore] and [AndroidSecretStore].
 * Callers must hold their store's lock, so updates are queued in the order of the mutations.
 *
 * Signals aren't thread-safe, but secret stores are written from any thread (a worker saving a
 * token). So writes are never applied inline: each is queued onto the graph thread
 * ([Dispatchers.Crow]) and applied in the next flush.
 */
internal class SecretPresence {
    private val signals = HashMap<String, Signal<Boolean>>()

    fun observe(name: String, presentNow: Boolean): Read<Boolean> =
        signals.getOrPut(name) { externalSignal(presentNow) }

    fun set(name: String, present: Boolean) {
        val sig = signals[name] ?: return
        onGraphThread { if (sig.peek() != present) sig.set(present) }
    }

    fun syncAll(presentKeys: Set<String>) {
        for ((name, sig) in signals) {
            val present = name in presentKeys
            onGraphThread { if (sig.peek() != present) sig.set(present) }
        }
    }

    private fun onGraphThread(write: () -> Unit) {
        Dispatchers.Crow.dispatch(EmptyCoroutineContext, Runnable { write() })
    }
}

private fun requireNonBlankSecretName(name: String) {
    require(name.isNotBlank()) { "Secret name must not be blank" }
}
