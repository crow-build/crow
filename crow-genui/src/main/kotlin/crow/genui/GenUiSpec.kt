package crow.genui

import crow.schema.JsonValue
import crow.schema.ParseResult

/**
 * One element of a generated card: a component from the app's catalog ([type]), its validated
 * [props], the ids of its [children] in order, an optional [visible] condition, and the actions its
 * events run ([on], such as `"click"`).
 *
 * Nodes refer to their children by id, so the model can stream a parent before its children and a
 * renderer can mount each child the moment its own line arrives.
 */
public data class GenUiNode(
    public val id: String,
    public val type: String,
    public val props: JsonValue.Obj = JsonValue.Obj(emptyMap()),
    public val children: List<String> = emptyList(),
    public val visible: GenUiExpr? = null,
    public val on: Map<String, GenUiAction> = emptyMap(),
) {
    /** This node as the JSON object a snapshot stores under its id. */
    public fun toJson(): JsonValue.Obj {
        val fields = LinkedHashMap<String, JsonValue>()
        fields["type"] = JsonValue.Str(type)
        if (props.fields.isNotEmpty()) fields["props"] = props
        if (children.isNotEmpty())
            fields["children"] = JsonValue.Arr(children.map { JsonValue.Str(it) })
        visible?.let { fields["visible"] = it.toJson() }
        if (on.isNotEmpty()) fields["on"] = JsonValue.Obj(on.mapValues { it.value.toJson() })
        return JsonValue.Obj(fields)
    }
}

/**
 * A complete generated card: what [GenUiStreamParser] has built so far, or what a snapshot holds.
 *
 * Immutable. [fallback] is the plain text that stands in for the card wherever it can't render: a
 * copied message, a notification preview, an app that doesn't know this [version].
 */
public data class GenUiSpec(
    public val version: Int = SPEC_VERSION,
    public val id: String? = null,
    public val title: String? = null,
    public val fallback: String = "",
    public val rootId: String = DEFAULT_ROOT,
    public val initialState: Map<String, GenUiValue> = emptyMap(),
    public val nodes: Map<String, GenUiNode> = emptyMap(),
) {
    /** Whether this app can render the spec: a supported [version] with its root node present. */
    public val isRenderable: Boolean
        get() = version == SPEC_VERSION && nodes.containsKey(rootId)

    /**
     * The ids a renderer mounts, in tree order from [rootId]: each node at most once (a second
     * parent naming it, or a cycle, is ignored), no deeper than [MAX_DEPTH], skipping children
     * whose own line hasn't arrived.
     */
    public fun reachableIds(): List<String> {
        val out = ArrayList<String>()
        val seen = HashSet<String>()
        fun visit(id: String, depth: Int) {
            if (depth > MAX_DEPTH) return
            val node = nodes[id] ?: return
            if (!seen.add(id)) return
            out += id
            for (child in node.children) visit(child, depth + 1)
        }
        visit(rootId, 1)
        return out
    }

    /**
     * The single-object JSON form of this spec, which [fromSnapshotJson] and [GenUiStreamParser]
     * read back to an equal spec.
     */
    public fun toSnapshotJson(): String {
        val fields = LinkedHashMap<String, JsonValue>()
        fields["v"] = JsonValue.Number.of(version)
        id?.let { fields["id"] = JsonValue.Str(it) }
        title?.let { fields["title"] = JsonValue.Str(it) }
        fields["fallback"] = JsonValue.Str(fallback)
        if (rootId != DEFAULT_ROOT) fields["root"] = JsonValue.Str(rootId)
        if (initialState.isNotEmpty())
            fields["state"] = JsonValue.Obj(initialState.mapValues { it.value.toJson() })
        fields["nodes"] = JsonValue.Obj(nodes.mapValues { it.value.toJson() })
        return JsonValue.Obj(fields).toJsonString()
    }

    public companion object {
        /** The spec version this library reads and writes. */
        public const val SPEC_VERSION: Int = 1

        /** The id of the root node when `meta` names none. */
        public const val DEFAULT_ROOT: String = "root"

        /** The most UTF-8 bytes one spec may take; parsing stops there. */
        public const val MAX_BYTES: Int = 32 * 1024

        /** The most nodes one spec may hold; later new nodes are dropped. */
        public const val MAX_NODES: Int = 80

        /** The deepest a node may sit below the root (the root is depth 1). */
        public const val MAX_DEPTH: Int = 10

        /** The most children one node may list. */
        public const val MAX_CHILDREN: Int = 40

        /** The most state paths one spec may set. */
        public const val MAX_STATE_KEYS: Int = 64

        /** The most UTF-8 bytes one state value may take, as JSON. */
        public const val MAX_STATE_VALUE_BYTES: Int = 2 * 1024

        /** The deepest JSON nesting one line may use. */
        public const val MAX_JSON_DEPTH: Int = 16

        /** The longest [title], in characters; longer titles are cut. */
        public const val MAX_TITLE: Int = 120

        /** The longest [fallback], in characters; longer text is cut. */
        public const val MAX_FALLBACK: Int = 2_000

        /** The fenced-code language that marks a generated card inside Markdown. */
        public const val FENCE_LANGUAGE: String = "crow-ui"

        /**
         * Reads a spec from its single-object JSON form, checking it like a streamed one: with a
         * [catalog], unknown components and invalid props are dropped. Fails only when the text
         * isn't a JSON object.
         */
        public fun fromSnapshotJson(
            json: String,
            catalog: GenUiCatalog? = null,
        ): ParseResult<GenUiSpec> = GenUiStreamParser(catalog).parseSnapshot(json)

        /**
         * Replaces every ```` ```crow-ui ```` block in [markdown] with its card's [fallback] text
         * (or removes it when the block has none), for places that show text only: Copy, a
         * notification, a search index.
         */
        public fun extractFallbackText(markdown: String): String {
            if (!markdown.contains(FENCE_LANGUAGE)) return markdown
            val out = StringBuilder()
            val body = StringBuilder()
            // The open fence's characters, and whether it is a card (other code blocks are kept
            // verbatim, including any "```crow-ui" line written inside them).
            var fence: String? = null
            var isCard = false
            for (line in markdown.splitToSequence('\n')) {
                val open = fence
                if (open == null) {
                    val match = OPENING.matchEntire(line.trimEnd('\r'))
                    if (match != null) {
                        fence = match.groupValues[1]
                        isCard = match.groupValues[2] == FENCE_LANGUAGE
                        body.setLength(0)
                        if (!isCard) out.append(line).append('\n')
                    } else {
                        out.append(line).append('\n')
                    }
                } else if (isClosingFence(line, open)) {
                    if (isCard) appendFallback(out, body) else out.append(line).append('\n')
                    fence = null
                } else if (isCard) {
                    body.append(line).append('\n')
                } else {
                    out.append(line).append('\n')
                }
            }
            if (fence != null && isCard) appendFallback(out, body)
            return out.removeSuffix("\n").toString().trimEnd()
        }

        private fun appendFallback(out: StringBuilder, body: CharSequence) {
            val parser = GenUiStreamParser()
            parser.append(body.toString())
            parser.close()
            val text = parser.spec.fallback.trim()
            if (text.isNotEmpty()) out.append(text).append('\n')
        }

        // A CommonMark fence: up to three spaces, three or more ` or ~, then the info string.
        private val OPENING = Regex("^ {0,3}(`{3,}|~{3,})[ \\t]*([^ \\t`]*)[^`]*$")

        private fun isClosingFence(line: String, open: String): Boolean {
            val trimmed = line.trimEnd('\r', ' ', '\t')
            val indent = trimmed.length - trimmed.trimStart(' ').length
            if (indent > 3) return false
            val rest = trimmed.substring(indent)
            return rest.length >= open.length && rest.all { it == open[0] }
        }
    }
}
