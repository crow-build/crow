package crow.agent.android

import crow.agent.AgentEvent
import crow.agent.AgentEventEntry
import crow.agent.AgentEventLog
import crow.agent.AgentInbox
import crow.agent.AgentRunner
import crow.agent.FileAgentEventLog
import crow.agent.FileAgentInbox
import crow.agent.InboxEntry
import crow.agent.InboxEvent
import java.io.File
import kotlinx.coroutines.Job

/**
 * One active or queued wake-up run tracked on an [AgentSlot].
 *
 * [runner] and [stoppedByUser] are coordinated under [AgentSlot.queueLock] so [AgentHost.stop] can
 * signal `requestStop()` without blocking or performing disk I/O on the caller thread.
 */
internal class ActiveRun(@Volatile var interactive: Boolean) {
    /**
     * The turn running this wake-up. Set under [AgentSlot.queueLock] right after the turn launches,
     * and only read under it (to cancel), so every reader sees it set. The turn itself gets this
     * object before it launches: it may start on another thread before `launch` even returns.
     */
    lateinit var job: Job

    @Volatile var runner: AgentRunner? = null
    @Volatile var stoppedByUser: Boolean = false
}

/**
 * Per-agent durable queue and lazy WAL/inbox holder (`RAVEN-R5C.md` §7, `RAVEN-R6.md` §1).
 *
 * Preserves `RavenLog`'s serial queue design verbatim:
 * - Every log/runner turn chains onto [tail] under [queueLock] (zero disk I/O on the caller thread)
 *   and runs on the host's `io` context.
 * - Run turns launch with `CoroutineStart.ATOMIC` and join `before` inside `NonCancellable`, so a
 *   turn cancelled while waiting still holds its place in the queue and never lets later work
 *   overlap with an earlier turn's final writes.
 * - Inbox writes serialize on [inboxTail] so mid-run steering events reach `inbox.wal` immediately
 *   on `io` without blocking behind an active run, while `close()` joins both [tail] and
 *   [inboxTail] before closing the underlying file handles.
 * - [closing] rejects new work immediately once `forget()` or host `close()` begins draining;
 *   [closed] flips to `true` when [close] executes on `io`.
 */
internal class AgentSlot(
    val agentId: String,
    val root: File,
    private val fsync: Boolean = true,
) {
    val queueLock: Any = Any()
    private val filesLock: Any = Any()

    /** Last turn queued on the log/runner serial chain; guarded by [queueLock]. */
    var tail: Job? = null

    /** Last turn queued on the inbox write chain; guarded by [queueLock]. */
    var inboxTail: Job? = null

    /** Pending and currently executing wake-up runs on this slot; guarded by [queueLock]. */
    val pendingRuns: ArrayList<ActiveRun> = ArrayList()

    /** Set immediately when `forget()` or host `close()` begins draining this slot. */
    @Volatile var closing: Boolean = false

    /** Set on `io` when [close] closes the underlying log and inbox files. */
    @Volatile var closed: Boolean = false
        private set

    /** Closing job if `forget()` has already started draining this slot; guarded by [queueLock]. */
    var closingJob: Job? = null

    private var events: FileAgentEventLog? = null
    private var inbox: BatchingInbox? = null

    /** Chains a log/runner turn after [tail] under [queueLock]. Performs zero disk I/O. */
    fun <J : Job> enqueueTurn(start: (before: Job?) -> J): J =
        synchronized(queueLock) { start(tail).also { tail = it } }

    /** Chains an inbox write turn after [inboxTail] under [queueLock]. Performs zero disk I/O. */
    fun <J : Job> enqueueInbox(start: (before: Job?) -> J): J =
        synchronized(queueLock) { start(inboxTail).also { inboxTail = it } }

    /** `true` if `events.wal` already exists on disk (avoiding creating empty WALs on probe). */
    fun hasEventLogFile(): Boolean = File(root, "events.wal").isFile

    /**
     * Reads all entries from `events.wal` if it exists on disk, reusing the open [FileAgentEventLog]
     * under [filesLock] so concurrent appends or closes never race with a second handle. Never
     * creates an empty WAL file. Call only on `io`.
     */
    fun readEventsIfPresent(): List<AgentEventEntry> =
        synchronized(filesLock) {
            if (closed) return emptyList()
            val open = events
            if (open != null) {
                open.readFrom(0L)
            } else {
                val wal = File(root, "events.wal")
                if (!wal.isFile) return emptyList()
                FileAgentEventLog(wal, fsync = fsync).use { it.readFrom(0L) }
            }
        }

    /**
     * Appends [event] to `events.wal` under [filesLock] when this slot is still open, so out-of-band
     * external-provider receipts (such as image generation inside an active tool call) never race
     * with [close] or deadlock on [tail]. Call only on `io`.
     */
    fun appendEventIfOpen(event: AgentEvent): Boolean =
        synchronized(filesLock) {
            if (closed) return false
            val log =
                events
                    ?: FileAgentEventLog(File(root, "events.wal"), fsync = fsync).also { events = it }
            log.append(event)
            true
        }

    /** Lazily opens `events.wal`; call only on the `io` context inside a queued turn. */
    fun events(): FileAgentEventLog =
        synchronized(filesLock) {
            check(!closed) { "Agent slot '$agentId' is closed" }
            events
                ?: FileAgentEventLog(File(root, "events.wal"), fsync = fsync).also { events = it }
        }

    /** Lazily opens `inbox/`; call only on the `io` context inside a queued turn. */
    fun inbox(): BatchingInbox =
        synchronized(filesLock) {
            check(!closed) { "Agent slot '$agentId' is closed" }
            inbox
                ?: BatchingInbox(FileAgentInbox(File(root, "inbox"), fsync = fsync)).also {
                    inbox = it
                }
        }

    /** Marks [closed] and closes any opened `events.wal` and `inbox/`; call only on `io`. */
    fun close() {
        synchronized(filesLock) {
            closed = true
            try {
                events?.close()
            } finally {
                events = null
                try {
                    inbox?.close()
                } finally {
                    inbox = null
                }
            }
        }
    }
}

/**
 * Synchronizes multi-event batch writes against [AgentInbox.pending] reads so an active
 * [AgentRunner]'s mid-run safe-point drain never observes a half-written batch (`RAVEN-R8.md` §4.3).
 */
internal class BatchingInbox(
    private val delegate: FileAgentInbox,
) : AgentInbox {
    private val batchLock: Any = Any()

    override fun enqueue(event: InboxEvent): Long =
        synchronized(batchLock) { delegate.enqueue(event) }

    /** Appends every event in [events] atomically with respect to [pending]. */
    fun enqueueAll(
        events: List<InboxEvent>,
        afterEach: ((InboxEvent) -> Unit)? = null,
    ) {
        synchronized(batchLock) {
            for (event in events) {
                delegate.enqueue(event)
                afterEach?.invoke(event)
            }
        }
    }

    override fun pending(): List<InboxEntry> = synchronized(batchLock) { delegate.pending() }

    override fun acknowledgeUpTo(seq: Long) {
        synchronized(batchLock) { delegate.acknowledgeUpTo(seq) }
    }

    override fun lastAckedSeq(): Long = synchronized(batchLock) { delegate.lastAckedSeq() }

    override fun close() {
        synchronized(batchLock) { delegate.close() }
    }
}

/**
 * [AgentEventLog] wrapper forwarding every durable [AgentEvent] to [observe] on the appending
 * thread (moved from `RavenReplies.ObservedLog`).
 */
internal class ObservedAgentLog(
    private val delegate: AgentEventLog,
    private val observe: (AgentEvent) -> Unit,
) : AgentEventLog by delegate {
    override fun append(event: AgentEvent): Long = delegate.append(event).also { observe(event) }
}
