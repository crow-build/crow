package crow.agent

/**
 * Time source used by [AgentRunner], logs, inboxes, and privacy receipts so tests can run
 * deterministically without wall-clock sleeps.
 */
public interface AgentClock {
    /** Current epoch timestamp in milliseconds. */
    public fun nowMillis(): Long
}

/** Wall-clock [AgentClock] backed by [System.currentTimeMillis]. */
public object SystemAgentClock : AgentClock {
    override fun nowMillis(): Long = System.currentTimeMillis()
}

/** Controllable fake [AgentClock] for deterministic JVM agent tests and replay checks. */
public class TestAgentClock(initialMillis: Long = 1_700_000_000_000L) : AgentClock {
    private var currentMillis: Long = initialMillis

    override fun nowMillis(): Long = currentMillis

    /** Advances the clock by [deltaMillis] (must be non-negative) and returns the new timestamp. */
    public fun advanceBy(deltaMillis: Long): Long {
        require(deltaMillis >= 0L) { "deltaMillis must be >= 0: $deltaMillis" }
        currentMillis += deltaMillis
        return currentMillis
    }

    /** Sets the clock to an exact epoch [epochMillis]. */
    public fun set(epochMillis: Long) {
        currentMillis = epochMillis
    }
}
