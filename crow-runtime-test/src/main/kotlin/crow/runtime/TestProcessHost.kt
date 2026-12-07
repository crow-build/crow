package crow.runtime

import crow.signals.Owner
import crow.signals.Read
import crow.signals.currentOwner
import crow.signals.detachedRoot
import crow.signals.externalSignal
import crow.signals.flush
import crow.signals.onCleanup
import crow.signals.runWithOwner

/**
 * Deterministic, controllable [ProcessHost] for pure-JVM and headless UI tests (APP-PROCESS.md §7).
 *
 * Construct directly in plain-JVM unit tests (`TestProcessHost().use { process -> ... }`) or pass
 * to `headless(processHost = process) { ... }` to test process-scoped state survival across warm
 * Activity recreation, app-wide foreground/background transitions, process memory pressure, and
 * fake capabilities installed via [put]. Always call [close] (or wrap in `use { }`) when the test
 * finishes so [owner] and any `AutoCloseable` capabilities are disposed.
 *
 * @param isDebug Initial value of [ProcessHost.isDebug].
 * @param isMainProcess Initial value of [ProcessHost.isMainProcess].
 * @param processName Value of [ProcessHost.processName].
 * @param initialForeground Initial value of [ProcessHost.isForeground].
 * @param dataDir Optional path returned by [ProcessHost.dataDir] for tests exercising persistence.
 */
public class TestProcessHost(
    isDebug: Boolean = true,
    isMainProcess: Boolean = true,
    override val processName: String = "crow.test",
    initialForeground: Boolean = true,
    override val dataDir: String? = null,
) : ProcessHost, AutoCloseable {
    private val lock = Any()
    private var debugFlag: Boolean = isDebug
    private var mainProcessFlag: Boolean = isMainProcess
    private val foregroundSignal = externalSignal(initialForeground)
    private val memoryListeners = ArrayList<(MemoryPressure) -> Unit>()
    private val capabilities = LinkedHashMap<ProcessKey<*>, Any>()

    /** The thread that built this host, where the test drives the reactive graph. */
    private val graphThread: Thread = Thread.currentThread()

    /** Capabilities first created off [graphThread]; closed by [close] after [owner]'s cleanups. */
    private val closeAfterOwner = ArrayList<AutoCloseable>()

    override val isDebug: Boolean
        get() = debugFlag

    override val isMainProcess: Boolean
        get() = mainProcessFlag

    override val isForeground: Read<Boolean>
        get() = foregroundSignal

    override val owner: Owner = detachedRoot {
        // detachedRoot always runs inside the newly created root Owner.
        currentOwner()!!
    }
        .also {
            it.coroutineScope // created eagerly, as AndroidProcessHost does (OWNER-SCOPE.md §3)
        }

    /** Updates [isDebug] for subsequent process startup / feature checks. */
    public fun setDebug(debug: Boolean) {
        debugFlag = debug
    }

    /** Updates [isMainProcess] for testing secondary-process behavior. */
    public fun setMainProcess(mainProcess: Boolean) {
        mainProcessFlag = mainProcess
    }

    /** Updates [isForeground] reactively to simulate app-wide foreground/background transitions. */
    public fun setForeground(foreground: Boolean) {
        foregroundSignal.value = foreground
    }

    /** Delivers a process-wide [MemoryPressure] event to all active subscribers. */
    public fun trimMemory(pressure: MemoryPressure) {
        val snapshot = synchronized(lock) { memoryListeners.toList() }
        for (listener in snapshot) listener(pressure)
    }

    /** Installs or replaces a test double under [key] before production code calls [getOrPut]. */
    public fun <T : Any> put(key: ProcessKey<T>, value: T) {
        synchronized(lock) { capabilities[key] = value }
    }

    override fun onMemoryPressure(handler: (MemoryPressure) -> Unit): () -> Unit {
        synchronized(lock) { memoryListeners += handler }
        val remove: () -> Unit = { synchronized(lock) { memoryListeners.remove(handler) } }
        if (currentOwner() != null) onCleanup(remove)
        return remove
    }

    @Suppress("UNCHECKED_CAST") // ProcessKey<T> binds the stored instance to T.
    override fun <T : Any> getOrPut(key: ProcessKey<T>, create: () -> T): T {
        synchronized(lock) {
            val existing = capabilities[key]
            if (existing != null) return existing as T
            val created =
                if (Thread.currentThread() === graphThread) {
                    runWithOwner(owner) {
                        val value = create()
                        if (value is AutoCloseable) onCleanup { value.close() }
                        value
                    }
                } else {
                    // The reactive runtime is confined to one thread: entering the owner from a
                    // worker would swap the owner the test thread is building UI under.
                    create().also { if (it is AutoCloseable) closeAfterOwner += it }
                }
            capabilities[key] = created
            return created
        }
    }

    @Suppress("UNCHECKED_CAST") // ProcessKey<T> binds the stored instance to T.
    override fun <T : Any> get(key: ProcessKey<T>): T? =
        synchronized(lock) { capabilities[key] as? T }

    /** Disposes [owner] (closing any `AutoCloseable` capabilities) and clears test state. */
    override fun close() {
        owner.dispose()
        try {
            // Cancelled jobs' finally blocks run now, in this test, not in the next one's first
            // flush.
            flush()
        } finally {
            val late =
                synchronized(lock) {
                    capabilities.clear()
                    memoryListeners.clear()
                    closeAfterOwner.toList().also { closeAfterOwner.clear() }
                }
            for (closeable in late) closeable.close()
        }
    }
}
