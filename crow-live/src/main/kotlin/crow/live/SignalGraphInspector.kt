package crow.live

import crow.signals.Owner
import crow.signals.Read
import crow.signals.SignalInspection
import crow.signals.SignalInspector
import crow.signals.currentOwner
import crow.signals.currentSignalInspector
import crow.signals.dependenciesOf
import crow.signals.installSignalInspector
import crow.signals.nodeKindOf
import crow.signals.parentOwnerOf
import crow.signals.subscriberCount
import crow.signals.uninstallSignalInspector
import crow.signals.untrack
import crow.signals.versionOf

/** Snapshot entry for an active [Owner] in [SignalGraphSnapshot]. */
public data class InspectedOwner(
    public val id: Long,
    public val parentId: Long?,
    public val kind: String,
    public val isActive: Boolean,
    public val isDisposed: Boolean,
)

/**
 * Snapshot entry for a reactive node (`Signal`, `Derived`, `Resource`, `Effect`, `Reaction`,
 * `LocalGraph`).
 */
public data class InspectedNode(
    public val id: Long,
    public val ownerId: Long?,
    public val kind: String,
    public val label: String,
    public val valuePreview: String,
    public val subscriberCount: Int,
    public val version: Int,
)

/** Directed dependency edge (`fromId` source -> `toId` subscriber computation). */
public data class InspectedEdge(
    public val fromId: Long,
    public val toId: Long,
)

/** Point-in-time snapshot of the live reactive ownership and dependency graph. */
public data class SignalGraphSnapshot(
    public val enabled: Boolean,
    public val owners: List<InspectedOwner>,
    public val nodes: List<InspectedNode>,
    public val edges: List<InspectedEdge>,
) {
    /** Serializes this snapshot into the canonical `LiveProtocol` v2 JSON payload. */
    public fun toJson(): String = buildString {
        append("{\"enabled\":").append(enabled)
        append(",\"owners\":[")
        owners.forEachIndexed { i, o ->
            if (i > 0) append(',')
            append("{\"id\":").append(o.id)
            append(",\"parentId\":").append(o.parentId?.toString() ?: "null")
            append(",\"kind\":").append(quoteLiveJson(o.kind))
            append(",\"active\":").append(o.isActive)
            append(",\"disposed\":").append(o.isDisposed).append('}')
        }
        append("],\"nodes\":[")
        nodes.forEachIndexed { i, n ->
            if (i > 0) append(',')
            append("{\"id\":").append(n.id)
            append(",\"ownerId\":").append(n.ownerId?.toString() ?: "null")
            append(",\"kind\":").append(quoteLiveJson(n.kind))
            append(",\"label\":").append(quoteLiveJson(n.label))
            append(",\"value\":").append(quoteLiveJson(n.valuePreview))
            append(",\"subscribers\":").append(n.subscriberCount)
            append(",\"version\":").append(n.version).append('}')
        }
        append("],\"edges\":[")
        edges.forEachIndexed { i, e ->
            if (i > 0) append(',')
            append("{\"from\":").append(e.fromId).append(",\"to\":").append(e.toId).append('}')
        }
        append("]}")
    }
}

/** Single recorded event in a `.crow-trace` window. */
public data class TraceEvent(
    public val seq: Long,
    public val timestampMicros: Long,
    public val kind: String,
    public val nodeId: Long?,
    public val detail: String,
    public val durationMicros: Long = 0L,
    public val rounds: Int = 0,
    public val mask: Long = 0L,
)

/** Recorded `.crow-trace` event window returned by [SignalGraphInspector.captureTrace]. */
public data class SignalTrace(
    public val enabled: Boolean,
    public val capturedAtMicros: Long,
    public val events: List<TraceEvent>,
) {
    /** Serializes this trace window into canonical `.crow-trace` JSON format. */
    public fun toJson(): String = buildString {
        append("{\"format\":\"crow-trace\",\"version\":1,\"enabled\":").append(enabled)
        append(",\"capturedAtMicros\":").append(capturedAtMicros)
        append(",\"events\":[")
        events.forEachIndexed { i, ev ->
            if (i > 0) append(',')
            append("{\"seq\":").append(ev.seq)
            append(",\"tsUs\":").append(ev.timestampMicros)
            append(",\"kind\":").append(quoteLiveJson(ev.kind))
            append(",\"nodeId\":").append(ev.nodeId?.toString() ?: "null")
            append(",\"detail\":").append(quoteLiveJson(ev.detail))
            append(",\"durationUs\":").append(ev.durationMicros)
            append(",\"rounds\":").append(ev.rounds)
            append(",\"mask\":").append(ev.mask).append('}')
        }
        append("]}")
    }
}

/**
 * Devtools-side reactive graph tracker and `.crow-trace` recorder built on top of `crow-signals`'s
 * zero-hot-path [SignalInspector] hook (`TOOLING.md §3.2`).
 *
 * Lives strictly in devtools (`:crow-live`), keeping `:crow-signals` minimal in release builds.
 */
@OptIn(SignalInspection::class)
public object SignalGraphInspector {
    private var activeTracker: Tracker? = null

    /** `true` when [SignalGraphInspector] is currently installed on `crow-signals`. */
    public val isEnabled: Boolean
        get() = activeTracker != null && currentSignalInspector === activeTracker

    /** Enables live graph tracking and optional `.crow-trace` recording up to [maxTraceEvents]. */
    public fun enable(recordTrace: Boolean = false, maxTraceEvents: Int = 2048) {
        val existing = activeTracker
        if (existing != null && currentSignalInspector === existing) {
            existing.configureTrace(recordTrace, maxTraceEvents)
            return
        }
        // Ensure `crow.signals.Runtime` initializes its internal singleton signals (e.g.
        // `transitionPending`) before installing the tracker so they do not appear as unowned
        // app signals when inspection is enabled at process startup.
        currentOwner()
        val tracker = Tracker(recordTrace, maxTraceEvents)
        activeTracker = tracker
        installSignalInspector(tracker)
    }

    /** Uninstalls the inspector and clears all tracked node references and trace events. */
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

    /** Stops trace recording and returns the recorded [SignalTrace]. */
    public fun stopTrace(): SignalTrace {
        val current =
            activeTracker
                ?: return SignalTrace(enabled = false, capturedAtMicros = 0L, events = emptyList())
        val trace = current.snapshotTrace()
        current.configureTrace(false, current.maxTraceEvents)
        return trace
    }

    /** Captures the currently buffered `.crow-trace` window. */
    public fun captureTrace(): SignalTrace {
        val current =
            activeTracker
                ?: return SignalTrace(
                    enabled = isEnabled,
                    capturedAtMicros = 0L,
                    events = emptyList(),
                )
        return current.snapshotTrace()
    }

    /** Captures a live [SignalGraphSnapshot] of active owners, signals, deriveds, and edges. */
    public fun captureGraphSnapshot(filter: String? = null): SignalGraphSnapshot {
        val current =
            activeTracker
                ?: return SignalGraphSnapshot(
                    enabled = isEnabled,
                    owners = emptyList(),
                    nodes = emptyList(),
                    edges = emptyList(),
                )
        return current.snapshotGraph(filter)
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

        private val ownerRecs = HashMap<Owner, OwnerRec>()
        private val nodeRecs = HashMap<Any, NodeRec>()
        private val signalsByOwner = HashMap<Owner, ArrayList<Read<*>>>()
        private val traceBuffer = ArrayDeque<TraceEvent>()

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
            traceBuffer.clear()
        }

        private fun record(
            kind: String,
            nodeId: Long?,
            detail: String,
            durationMicros: Long = 0L,
            rounds: Int = 0,
            mask: Long = 0L,
        ) {
            if (!traceEnabled) return
            if (traceBuffer.size >= maxTraceEvents) traceBuffer.removeFirst()
            traceBuffer.addLast(
                TraceEvent(
                    seq = nextSeq++,
                    timestampMicros = nowMicros(),
                    kind = kind,
                    nodeId = nodeId,
                    detail = detail,
                    durationMicros = durationMicros,
                    rounds = rounds,
                    mask = mask,
                )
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
            nodeRecs[signal] = NodeRec(id, signal, nodeKindOf(signal), owner)
            if (owner != null) {
                signalsByOwner.getOrPut(owner) { ArrayList(2) }.add(signal)
            }
        }

        override fun onSignalWrite(signal: Read<*>, oldValue: Any?, newValue: Any?) {
            if (!traceEnabled) return
            record(
                kind = "signal_write",
                nodeId = nodeRecs[signal]?.id,
                detail = "${truncate(oldValue)} -> ${truncate(newValue)}",
            )
        }

        override fun onLocalGraphDirty(graph: Owner, mask: Long) {
            if (!traceEnabled) return
            val id = ensureOwner(graph).id
            record(
                kind = "local_graph_dirty",
                nodeId = id,
                detail = "mask=0x${mask.toString(16)}",
                mask = mask,
            )
        }

        override fun onFlushStart() {
            record(kind = "flush_start", nodeId = null, detail = "flush")
        }

        override fun onFlushEnd(rounds: Int, durationNanos: Long) {
            record(
                kind = "flush_end",
                nodeId = null,
                detail = "rounds=$rounds",
                durationMicros = durationNanos / 1_000L,
                rounds = rounds,
            )
        }

        fun snapshotTrace(): SignalTrace =
            SignalTrace(
                enabled = traceEnabled,
                capturedAtMicros = nowMicros(),
                events = traceBuffer.toList(),
            )

        fun snapshotGraph(filter: String?): SignalGraphSnapshot {
            val query = filter?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()

            val ownersOut = ArrayList<InspectedOwner>(ownerRecs.size)
            for (rec in ownerRecs.values) {
                if (rec.owner.isDisposed) continue
                val parentId = parentOwnerOf(rec.owner)?.let { ownerRecs[it]?.id }
                ownersOut.add(
                    InspectedOwner(
                        id = rec.id,
                        parentId = parentId,
                        kind = rec.kind,
                        isActive = rec.owner.isActive,
                        isDisposed = rec.owner.isDisposed,
                    )
                )
            }

            val nodesOut = ArrayList<InspectedNode>(nodeRecs.size)
            val matchedIds = HashSet<Long>()
            val readToId = HashMap<Read<*>, Long>()

            for (rec in nodeRecs.values) {
                val obj = rec.node
                if (obj is Owner && obj.isDisposed) continue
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
                if (obj is Read<*>) readToId[obj] = rec.id
                val inspected =
                    InspectedNode(
                        id = rec.id,
                        ownerId = ownerId,
                        kind = rec.kind,
                        label = label,
                        valuePreview = preview,
                        subscriberCount = subCount,
                        version = ver,
                    )
                if (
                    query == null ||
                        inspected.kind.lowercase().contains(query) ||
                        inspected.label.lowercase().contains(query) ||
                        inspected.valuePreview.lowercase().contains(query)
                ) {
                    nodesOut.add(inspected)
                    matchedIds.add(inspected.id)
                }
            }

            val edgesOut = ArrayList<InspectedEdge>()
            for (rec in nodeRecs.values) {
                val owner = rec.node as? Owner ?: continue
                if (owner.isDisposed) continue
                for (dep in dependenciesOf(owner)) {
                    val fromId = readToId[dep] ?: continue
                    if (query == null || fromId in matchedIds || rec.id in matchedIds) {
                        edgesOut.add(InspectedEdge(fromId = fromId, toId = rec.id))
                    }
                }
            }

            return SignalGraphSnapshot(
                enabled = true,
                owners = ownersOut.sortedBy { it.id },
                nodes = nodesOut.sortedBy { it.id },
                edges = edgesOut,
            )
        }
    }

    private fun truncate(value: Any?): String {
        val text = value?.toString() ?: "null"
        return if (text.length <= 120) text else text.substring(0, 117) + "..."
    }
}

internal fun quoteLiveJson(text: String): String =
    buildString(text.length + 2) {
        append('"')
        for (ch in text) {
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else ->
                    if (ch.code < 0x20) {
                        append("\\u")
                        val hex = ch.code.toString(16)
                        repeat(4 - hex.length) { append('0') }
                        append(hex)
                    } else {
                        append(ch)
                    }
            }
        }
        append('"')
    }
