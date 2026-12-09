package crow.genui

import crow.signals.Read
import crow.signals.Signal
import crow.signals.signal
import crow.signals.untrack

/**
 * The parts of a card's spec a surface shows apart from its nodes: version, title, fallback text,
 * root, and whether the stream has ended.
 */
public data class GenUiHeader(
    public val version: Int = GenUiSpec.SPEC_VERSION,
    public val title: String? = null,
    public val fallback: String = "",
    public val rootId: String = GenUiSpec.DEFAULT_ROOT,
    public val isClosed: Boolean = false,
    public val isTruncated: Boolean = false,
)

/**
 * One card as its spec streams in: a [GenUiStreamParser] whose results land in one signal per
 * node, so a line that adds or patches a node updates that node's view and nothing else.
 *
 * Create one per card (for a chat, per message and fence) and keep it while the card is on screen;
 * feed it with [setSource]. [store] holds the card's state; pass the person's saved edits as
 * [restoredEdits] to bring a card back as they left it.
 */
public class GenUiStreamState(
    public val catalog: GenUiCatalog,
    restoredEdits: Map<String, GenUiValue> = emptyMap(),
) {
    private val parser = GenUiStreamParser(catalog)
    private val nodes = HashMap<String, Signal<GenUiNode?>>()
    private val headerSignal = signal(GenUiHeader())
    private val parents = signal<Map<String, String>>(emptyMap())
    private val required = signal<Set<String>>(emptySet())
    private val missing = signal<Set<String>>(emptySet())

    /** The card's local state. */
    public val store: GenUiStateStore = GenUiStateStore().also { it.restore(restoredEdits) }

    /** The card's header, tracked by whoever reads it. */
    public val header: Read<GenUiHeader>
        get() = headerSignal

    /** The spec as parsed so far. Not reactive; read [header] or the nodes for that. */
    public val spec: GenUiSpec
        get() = parser.spec

    /** What the parser dropped so far, for logs and tests. */
    public val diagnostics: List<GenUiDiagnostic>
        get() = parser.diagnostics

    /**
     * Reads [text], the card's whole source so far (a fence's content as it grows); [isClosed]
     * once the fence has ended.
     */
    public fun setSource(text: String, isClosed: Boolean) {
        val update = parser.setSource(text, isClosed)
        if (update.isEmpty && headerSignal.peek().isClosed == parser.isClosed) return
        val spec = parser.spec
        if (update.reset) {
            for ((id, slot) in nodes) slot.value = spec.nodes[id]
        }
        for (id in update.nodeIds) nodeSlot(id).value = spec.nodes[id]
        val seeds = if (update.reset) spec.initialState.keys else update.statePaths
        for (path in seeds) spec.initialState[path]?.let { store.seed(path, it) }
        parents.value = parentsOf(spec)
        headerSignal.value =
            GenUiHeader(
                version = spec.version,
                title = spec.title,
                fallback = spec.fallback,
                rootId = spec.rootId,
                isClosed = parser.isClosed,
                isTruncated = parser.isTruncated,
            )
    }

    /** The node with [id] as it streams: `null` until its line arrives. */
    public fun node(id: String): Read<GenUiNode?> = nodeSlot(id)

    /**
     * The children of node [id] that render under it: those whose line has arrived, that aren't
     * already shown under an earlier parent, and that sit no deeper than [GenUiSpec.MAX_DEPTH].
     */
    public fun childrenOf(id: String): List<String> {
        val owner = parents.value
        val node = nodeSlot(id).value ?: return emptyList()
        return node.children.filter { owner[it] == id }
    }

    /** Whether [path] belongs to a required input left empty when the person last tried to send. */
    public fun isMissing(path: String): Boolean = path in missing.value

    /** Marks [path] as written by a required input, checked before a send. */
    public fun requirePath(path: String) {
        if (path !in required.peek()) required.value = required.peek() + path
    }

    /**
     * The required paths among [paths] that are still empty, which are then shown as missing.
     * Empty when the send can go ahead.
     */
    internal fun checkRequired(paths: List<String>): Set<String> {
        val needed = required.peek()
        // Only no answer counts as empty: a typed 0 or "no" is an answer.
        val empty =
            paths
                .filter { it in needed }
                .filter { path ->
                    when (val value = store.peek(path)) {
                        GenUiValue.Null -> true
                        is GenUiValue.Str -> value.value.isBlank()
                        else -> false
                    }
                }
                .toSet()
        missing.value = empty
        return empty
    }

    /** Clears the missing mark on [path] once the person fills it in. */
    internal fun clearMissing(path: String) {
        if (path in missing.peek()) missing.value = missing.peek() - path
    }

    /** Every signal this state owns, so tests can check a closed surface leaves no subscribers. */
    internal fun reactiveSources(): List<Read<*>> =
        listOf(headerSignal, parents, required, missing) + nodes.values + store.reactiveSources()

    private fun nodeSlot(id: String): Signal<GenUiNode?> =
        nodes.getOrPut(id) { untrack { signal<GenUiNode?>(parser.spec.nodes[id]) } }

    private companion object {
        // Child id to the parent it renders under, from the same walk as reachableIds.
        fun parentsOf(spec: GenUiSpec): Map<String, String> {
            val out = HashMap<String, String>()
            val seen = HashSet<String>()
            fun visit(id: String, depth: Int) {
                val node = spec.nodes[id] ?: return
                for (child in node.children) {
                    if (depth + 1 > GenUiSpec.MAX_DEPTH || child == spec.rootId) continue
                    if (!spec.nodes.containsKey(child) || !seen.add(child)) continue
                    out[child] = id
                    visit(child, depth + 1)
                }
            }
            if (spec.nodes.containsKey(spec.rootId)) {
                seen += spec.rootId
                visit(spec.rootId, 1)
            }
            return out
        }
    }
}
