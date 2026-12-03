package crow.live.android

import crow.signals.Owner
import crow.signals.Read
import crow.signals.SignalInspection
import crow.signals.SignalInspector
import crow.signals.currentSignalInspector
import crow.signals.dependenciesOf
import crow.signals.installSignalInspector
import crow.signals.nodeKindOf
import crow.signals.parentOwnerOf
import crow.signals.subscriberCount
import crow.signals.uninstallSignalInspector
import crow.signals.untrack
import crow.signals.versionOf

/**
 * Debug-only Android reactive graph snapshot and `.crow-trace` collector built on top of
 * `crow-signals`'s zero-hot-path [SignalInspector] hook (`TOOLING.md §3.2`).
 */
@OptIn(SignalInspection::class)
public object AndroidSignalGraphInspector {
    private var activeTracker: Tracker? = null

    /** `true` when this debug inspector is currently installed on `crow-signals`. */
    public val isEnabled: Boolean
        get() = activeTracker != null && currentSignalInspector === activeTracker

    /** Enables live reactive graph tracking and optional `.crow-trace` event recording. */
    public fun enable(recordTrace: Boolean = false, maxTraceEvents: Int = 2048) {
        val existing = activeTracker
        if (existing != null && currentSignalInspector === existing) {
            existing.configureTrace(recordTrace, maxTraceEvents)
            return
        }
        val tracker = Tracker(recordTrace, maxTraceEvents)
        activeTracker = tracker
        installSignalInspector(tracker)
    }

    /**
     * Uninstalls the inspector and clears all tracked node references and buffered trace events.
     */
    public fun disable() {
        val existing = activeTracker
        if (existing != null && currentSignalInspector === existing) {
            uninstallSignalInspector()
        }
        existing?.clear()
        activeTracker = null
    }

    /** Enables tracking (if needed) and starts a clean `.crow-trace` recording window. */
    public fun startTrace(maxEvents: Int = 2048) {
        val existing = activeTracker
        if (existing != null && currentSignalInspector === existing) {
            existing.clearTrace()
            existing.configureTrace(true, maxEvents)
        } else {
            enable(recordTrace = true, maxTraceEvents = maxEvents)
        }
    }

    /**
     * Captures a `LiveProtocol` v2 JSON snapshot of active owners, signals, deriveds, and edges.
     *
     * Turns tracking on if it was off, so the first capture is never an empty "disabled" answer;
     * the tracker only sees what is created after it is on, which is why `crow dev` builds turn it
     * on at process start ([CrowDevAgentStarter]).
     */
    public fun captureGraphJson(filter: String? = null): String {
        if (!isEnabled) enable()
        return checkNotNull(activeTracker).snapshotGraphJson(filter)
    }

    /** Captures the currently buffered `.crow-trace` JSON window. */
    public fun captureTraceJson(): String {
        val current =
            activeTracker
                ?: return """{"format":"crow-trace","version":1,"enabled":false,"capturedAtMicros":0,"events":[]}"""
        return current.snapshotTraceJson()
    }

    private class Tracker(
        private var traceEnabled: Boolean,
        var maxTraceEvents: Int,
    ) : SignalInspector {
        private val originNanos = System.nanoTime()
        private var nextId: Long = 1L
        private var nextSeq: Long = 1L

        private class OwnerRec(val id: Long, val owner: Owner, val kind: String)

        private class NodeRec(val id: Long, val node: Any, val kind: String, val owner: Owner?)

        /**
         * A signal created outside any owner: no disposal says when it's gone, so it's held weakly.
         */
        private class UnownedRec(val id: Long, val kind: String)

        private class TraceRec(
            val seq: Long,
            val tsUs: Long,
            val kind: String,
            val nodeId: Long?,
            val detail: String,
            val durationUs: Long = 0L,
            val rounds: Int = 0,
            val mask: Long = 0L,
        )

        private val ownerRecs = HashMap<Owner, OwnerRec>()
        private val nodeRecs = HashMap<Any, NodeRec>()
        private val signalsByOwner = HashMap<Owner, ArrayList<Read<*>>>()
        private val unowned = java.util.WeakHashMap<Read<*>, UnownedRec>()
        private val traceBuffer = ArrayDeque<TraceRec>()

        private fun nowMicros(): Long = (System.nanoTime() - originNanos) / 1_000L

        fun configureTrace(enabled: Boolean, maxEvents: Int) {
            traceEnabled = enabled
            maxTraceEvents = maxEvents.coerceAtLeast(1)
            while (traceBuffer.size > maxTraceEvents) traceBuffer.removeFirst()
        }

        fun clearTrace() {
            traceBuffer.clear()
        }

        fun clear() {
            ownerRecs.clear()
            nodeRecs.clear()
            signalsByOwner.clear()
            unowned.clear()
            traceBuffer.clear()
        }

        private fun record(
            kind: String,
            nodeId: Long?,
            detail: String,
            durationUs: Long = 0L,
            rounds: Int = 0,
            mask: Long = 0L,
        ) {
            if (!traceEnabled) return
            if (traceBuffer.size >= maxTraceEvents) traceBuffer.removeFirst()
            traceBuffer.addLast(
                TraceRec(nextSeq++, nowMicros(), kind, nodeId, detail, durationUs, rounds, mask)
            )
        }

        private fun ensureOwner(owner: Owner, parent: Owner? = parentOwnerOf(owner)): OwnerRec {
            ownerRecs[owner]?.let {
                return it
            }
            val id = nextId++
            val kind = nodeKindOf(owner)
            val rec = OwnerRec(id, owner, kind)
            ownerRecs[owner] = rec
            if (kind != "Scope" && kind != "LoadingBoundary") {
                nodeRecs[owner] = NodeRec(id, owner, kind, parent)
            }
            return rec
        }

        override fun onOwnerCreated(owner: Owner, parent: Owner?) {
            ensureOwner(owner, parent)
        }

        override fun onOwnerDisposed(owner: Owner) {
            ownerRecs.remove(owner)
            nodeRecs.remove(owner)
            val owned = signalsByOwner.remove(owner) ?: return
            for (sig in owned) nodeRecs.remove(sig)
        }

        override fun onSignalCreated(signal: Read<*>, owner: Owner?) {
            val id = nextId++
            if (owner == null) {
                unowned[signal] = UnownedRec(id, nodeKindOf(signal))
                return
            }
            nodeRecs[signal] = NodeRec(id, signal, nodeKindOf(signal), owner)
            signalsByOwner.getOrPut(owner) { ArrayList(2) }.add(signal)
        }

        override fun onSignalWrite(signal: Read<*>, oldValue: Any?, newValue: Any?) {
            if (!traceEnabled) return
            record(
                "signal_write",
                nodeRecs[signal]?.id ?: unowned[signal]?.id,
                "${truncate(oldValue)} -> ${truncate(newValue)}",
            )
        }

        override fun onLocalGraphDirty(graph: Owner, mask: Long) {
            if (!traceEnabled) return
            record(
                "local_graph_dirty",
                ensureOwner(graph).id,
                "mask=0x${mask.toString(16)}",
                mask = mask,
            )
        }

        override fun onFlushStart() {
            record("flush_start", null, "flush")
        }

        override fun onFlushEnd(rounds: Int, durationNanos: Long) {
            record(
                "flush_end",
                null,
                "rounds=$rounds",
                durationUs = durationNanos / 1_000L,
                rounds = rounds,
            )
        }

        fun snapshotTraceJson(): String = buildString {
            append("{\"format\":\"crow-trace\",\"version\":1,\"enabled\":").append(traceEnabled)
            append(",\"capturedAtMicros\":").append(nowMicros())
            append(",\"events\":[")
            traceBuffer.forEachIndexed { i, ev ->
                if (i > 0) append(',')
                append("{\"seq\":").append(ev.seq)
                append(",\"tsUs\":").append(ev.tsUs)
                append(",\"kind\":").append(quoteJson(ev.kind))
                append(",\"nodeId\":").append(ev.nodeId?.toString() ?: "null")
                append(",\"detail\":").append(quoteJson(ev.detail))
                append(",\"durationUs\":").append(ev.durationUs)
                append(",\"rounds\":").append(ev.rounds)
                append(",\"mask\":").append(ev.mask).append('}')
            }
            append("]}")
        }

        fun snapshotGraphJson(filter: String?): String {
            val query = filter?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()
            val readToId = HashMap<Read<*>, Long>()
            val matchedIds = HashSet<Long>()
            val ownersList = ownerRecs.values.filter { !it.owner.isDisposed }.sortedBy { it.id }

            return buildString {
                append("{\"enabled\":true,\"owners\":[")
                ownersList.forEachIndexed { idx, o ->
                    if (idx > 0) append(',')
                    val parentId = parentOwnerOf(o.owner)?.let { ownerRecs[it]?.id }
                    append("{\"id\":").append(o.id)
                    append(",\"parentId\":").append(parentId?.toString() ?: "null")
                    append(",\"kind\":").append(quoteJson(o.kind))
                    append(",\"active\":").append(o.owner.isActive)
                    append(",\"disposed\":").append(o.owner.isDisposed).append('}')
                }
                append("],\"nodes\":[")
                var emittedNodes = 0
                val live =
                    nodeRecs.values +
                        unowned.entries.map { (node, rec) -> NodeRec(rec.id, node, rec.kind, null) }
                for (rec in live.sortedBy { it.id }) {
                    val obj = rec.node
                    if (obj is Owner && obj.isDisposed) continue
                    if (obj is Read<*>) readToId[obj] = rec.id
                    val ownerId = rec.owner?.let { ownerRecs[it]?.id }
                    val subCount = if (obj is Read<*>) subscriberCount(obj) else 0
                    val ver = if (obj is Read<*>) versionOf(obj) else 0
                    val preview =
                        when (obj) {
                            is Read<*> ->
                                runCatching { truncate(untrack { obj.peek() }) }
                                    .getOrElse { "<${it::class.simpleName}>" }
                            else -> obj::class.simpleName ?: rec.kind
                        }
                    val label = "${rec.kind}#${rec.id}"
                    if (
                        query != null &&
                            !rec.kind.lowercase().contains(query) &&
                            !label.lowercase().contains(query) &&
                            !preview.lowercase().contains(query)
                    ) {
                        continue
                    }
                    matchedIds.add(rec.id)
                    if (emittedNodes++ > 0) append(',')
                    append("{\"id\":").append(rec.id)
                    append(",\"ownerId\":").append(ownerId?.toString() ?: "null")
                    append(",\"kind\":").append(quoteJson(rec.kind))
                    append(",\"label\":").append(quoteJson(label))
                    append(",\"value\":").append(quoteJson(preview))
                    append(",\"subscribers\":").append(subCount)
                    append(",\"version\":").append(ver).append('}')
                }
                append("],\"edges\":[")
                var emittedEdges = 0
                for (rec in nodeRecs.values) {
                    val owner = rec.node as? Owner ?: continue
                    if (owner.isDisposed) continue
                    for (dep in dependenciesOf(owner)) {
                        val fromId = readToId[dep] ?: continue
                        if (query == null || fromId in matchedIds || rec.id in matchedIds) {
                            if (emittedEdges++ > 0) append(',')
                            append("{\"from\":")
                                .append(fromId)
                                .append(",\"to\":")
                                .append(rec.id)
                                .append('}')
                        }
                    }
                }
                append("]}")
            }
        }
    }

    private fun truncate(value: Any?): String {
        val text = value?.toString() ?: "null"
        return if (text.length <= 120) text else text.substring(0, 117) + "..."
    }
}
