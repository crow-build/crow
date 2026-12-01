package crow.inject

/**
 * Reentrant mutual-exclusion lock used by compiler-generated graphs for thread-safe double-checked
 * lazy initialization and deterministic disposal.
 */
public class InjectLock {
    private val monitor = Any()

    /** Executes [block] while holding this lock. */
    public fun <T> withLock(block: () -> T): T = synchronized(monitor, block)
}
